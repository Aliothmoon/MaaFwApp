package com.aliothmoon.maafw.runner

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import com.aliothmoon.maafw.ITextInputSink
import com.aliothmoon.maafw.config.MultiSlotUserConfigurationStore
import com.aliothmoon.maafw.config.UserConfigurationStore
import com.aliothmoon.maafw.config.passwordPlaintexts
import com.aliothmoon.maafw.domain.UserConfiguration
import com.aliothmoon.maafw.di.AppCoroutineScope
import com.aliothmoon.maafw.i18n.LocalizedTextRenderer
import com.aliothmoon.maafw.log.ProcessExitRecorder
import com.aliothmoon.maafw.notification.ExternalNotificationService
import com.aliothmoon.maafw.notification.NotificationCenter
import com.aliothmoon.maafw.notification.NotificationSettingsManager
import com.aliothmoon.maafw.notification.RunEventNotifier
import com.aliothmoon.maafw.overlay.OverlayController
import com.aliothmoon.maafw.privileged.PermissionGateway
import com.aliothmoon.maafw.privileged.PrivilegedServicePort
import com.aliothmoon.maafw.privileged.RemoteAccessPort
import com.aliothmoon.maafw.privileged.RemoteServiceManager
import com.aliothmoon.maafw.project.PiInstaller
import com.aliothmoon.maafw.project.ProjectRepository
import com.aliothmoon.maafw.project.ProjectSource
import com.aliothmoon.maafw.schedule.UnlockGestureStore
import com.aliothmoon.maafw.service.AccessibilityTextInputSink
import com.aliothmoon.maafw.settings.AppSettingsManager
import com.aliothmoon.maafw.telemetry.TelemetryController
import com.aliothmoon.maafw.telemetry.TelemetryHook
import com.aliothmoon.maafw.util.LauncherApps
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import org.koin.core.qualifier.named

/**
 * 一块虚拟屏的一整套运行件
 *
 * 每块屏都要有自己的 RunnerPort、预览端口、运行日志与 RunLauncher——它们全都
 * 绑着一条特权连接。共用一套的话，第二块屏开始跑时会把第一块屏的会话顶掉。
 *
 * 全局只读的那几样（项目仓库、设置、日志归档、通知渠道）继续共用单体；
 * 会写「当前运行」的（RunnerPort、日志记录器、通知中心）一律按屏新建。
 */
class SlotRunSession(
    val slot: Int,
    val runnerPort: RunnerPort,
    val previewPort: PreviewPort,
    val launcher: RunLauncher,
    val journal: RunLogRecorder,
    val notifications: NotificationCenter,
    val servicePort: PrivilegedServicePort,
    /** 本屏的游戏帧率；网格卡片上的角标读这一条 */
    val fps: kotlinx.coroutines.flow.StateFlow<Float?> = kotlinx.coroutines.flow.MutableStateFlow(null),
) {
    /** 这块屏是否正在跑 */
    val isRunning: Boolean
        get() = runnerPort.state.value.phase.isBusy
}

/**
 * 把多槽配置库裁成「只看某一块屏」的视图
 *
 * RunLauncher 通过 `data` 取当前配置；并行跑时「当前」由界面决定，
 * 不能让它跟着界面走，所以这里把读写的都是这一块屏自己的那份。
 */
class SlotScopedUserConfigurationStore(
    private val multi: MultiSlotUserConfigurationStore,
    private val slot: Int,
) : UserConfigurationStore {

    override val data: Flow<UserConfiguration> = multi.dataForSlot(slot)

    override suspend fun update(transform: (UserConfiguration) -> UserConfiguration): UserConfiguration =
        multi.updateSlot(slot, transform)
}

/**
 * 按虚拟屏号造 [SlotRunSession]
 *
 * 组装顺序照抄上游 [com.aliothmoon.maafw.di.runnerModule]：先 RunnerPort（文本输入口先给
 * 一个延迟取值），再 FocusDispatcher / 日志 / 通知，最后 RunLauncher。
 */
object SlotRunSessionFactory {

    /**
     * 只造一个预览口
     *
     * 网格页每格都要一块面，但那会儿还没开跑；走 [create] 会把整套运行件都建出来
     */
    fun createPreviewPort(slot: Int): PreviewPort {
        val koin = GlobalContext.get()
        val scope = koin.get<CoroutineScope>(named<AppCoroutineScope>())
        val settings = koin.get<AppSettingsManager>()
        return RemotePreviewPort(
            scope = scope,
            servicePort = RemoteServiceManager.portFor(slot),
            touchPreviewEnabled = settings.touchPreviewEnabled,
        )
    }

    fun create(slot: Int, previewPort: PreviewPort? = null): SlotRunSession {
        // Koin 在 Application.onCreate 里就启动了；这里不参与构造期解析，取全局实例即可
        val koin = GlobalContext.get()
        val context = koin.get<Context>()
        val settings = koin.get<AppSettingsManager>()
        val scope = koin.get<CoroutineScope>(named<AppCoroutineScope>())
        val renderText = koin.get<LocalizedTextRenderer>()::render
        val servicePort = RemoteServiceManager.portFor(slot)
        val configurationStore = SlotScopedUserConfigurationStore(koin.get(), slot)

        // 文本输入口与日志互为依赖（sink → journal → FocusDispatcher → RunnerPort），
        // 上游用取值函数打破环，这里照做
        lateinit var sinkRef: ITextInputSink

        val runnerPort = MaaFrameworkRunnerPort(
            installer = koin.get<PiInstaller>(),
            apkPath = context.applicationInfo.sourceDir,
            nativeLibraryDir = context.applicationInfo.nativeLibraryDir,
            runMode = settings.runMode::value,
            resolutionPreset = settings.resolutionPreset::value,
            debugMode = settings.debugMode::value,
            saveOnError = settings.saveOnError::value,
            scope = scope,
            servicePort = servicePort,
            textInputSink = { sinkRef },
            slot = slot,
        )

        val focusDispatcher = FocusDispatcher(
            projectRepository = koin.get<ProjectRepository>(),
            // 缓存帧按屏写：五块屏的序号都从 0 开始，共用目录会互相盖同名 png
            resolver = PrivilegedFocusContentResolver(
                source = koin.get<ProjectSource>(),
                servicePort = servicePort,
                slotIndex = slot,
            ),
            runnerPort = runnerPort,
            scope = scope,
        )

        val journal = RunLogRecorder(
            focusDispatcher = focusDispatcher,
            store = koin.get<RunSessionLogStore>(),
            renderText = renderText,
            includeDetails = settings.debugMode::value,
            scope = scope,
            slot = slot,
        )

        // 保活服务的通知要按「这一路」取状态句，登记进按屏索引
        RunJournalRegistry.register(slot, journal)

        sinkRef = AccessibilityTextInputSink(
            journal = journal,
            activeExecutionId = { runnerPort.state.value.activeExecution?.executionId },
        )

        // 下面这几样原先都是进程级单例，读的是门面（＝当前屏）。多开时后台屏的帧率、
        // 退出取证、遥测全落在当前屏身上，所以按屏各建一份
        val fpsWatcher = GameFpsWatcher(
            reader = RemoteGameFpsReader(servicePort),
            journal = journal,
            scope = scope,
        )
        val exitRecorder = ProcessExitRecorder(context, servicePort)
        val telemetry = TelemetryController(
            context = context,
            projectRepository = koin.get(),
            settings = settings,
            runnerPort = runnerPort,
            servicePort = servicePort,
            scope = scope,
            secrets = { configurationStore.data.first().passwordPlaintexts() },
        )

        val center = NotificationCenter(
            eventNotifier = RunEventNotifier(context, settings, slot),
            external = koin.get<ExternalNotificationService>(),
            settings = koin.get<NotificationSettingsManager>(),
            recorder = journal,
            renderText = renderText,
            servicePort = servicePort,
        )

        // 界面先建过预览口就沿用：不然网格上那块面挂在这条口上，运行件自己又造一条，
        // 两条口各自攥同一块 Surface，画面会互相顶掉
        val previewPort = previewPort ?: RemotePreviewPort(
            scope = scope,
            servicePort = servicePort,
            touchPreviewEnabled = settings.touchPreviewEnabled,
        )

        // 显示设置三项要问「这一路」的进程：智能分辨率与虚拟屏兼容档是进程级设置，
        // 共用一个探针等于五块屏都在问当前屏
        val hazardProbe = SystemDisplayHazardProbe(context, servicePort)

        val keyguardLocked = {
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }
        val blacklist = AppBlacklist(
            servicePort = servicePort,
            blacklist = settings.scheduleAppBlacklist::value,
            keyguardLocked = keyguardLocked,
            appLabel = { LauncherApps.label(context, it) ?: it },
        )

        lateinit var launcherRef: RunLauncher

        val launcher = RunLauncher(
            projectRepository = koin.get<ProjectRepository>(),
            configurationStore = configurationStore,
            runnerPort = runnerPort,
            prechecks = listOf(
                PrivilegedAccessPrecheck(koin.get<RemoteAccessPort>(), servicePort),
                AppBlacklistPrecheck(blacklist, servicePort),
                ForegroundModePrecheck,
                BackgroundModePrecheck(),
                DisplayHazardPrecheck(hazardProbe),
            ),
            hooks = listOf(
                CollapseAfterRunHook(
                    servicePort = servicePort,
                    // 调用时才取：此刻 launcher 还在构造
                    runQueued = { launcherRef.hasWaiters },
                    closeUi = {
                        withContext(Dispatchers.Main) {
                            context.getSystemService(ActivityManager::class.java)
                                ?.appTasks?.forEach { it.finishAndRemoveTask() }
                        }
                    },
                ),
                SessionLogHook(journal),
                TelemetryHook(telemetry),
                NotificationHook(center),
                PrivilegedConnectHook(servicePort),
                IdleProbeHook(servicePort, keyguardLocked),
                AutoSleepHook(servicePort),
                AppBlacklistHook(blacklist, afterCountdown = false),
                WakeUnlockHook(
                    servicePort = servicePort,
                    settings = settings,
                    gestures = koin.get<UnlockGestureStore>(),
                    keyguardLocked = keyguardLocked,
                    deviceSecure = {
                        context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
                    },
                ),
                ScreenSaverHook(settings, koin.get<RunScreenSaver>()),
                CloseTargetAppHook(servicePort, settings),
                CompletionScreenshotHook(center, servicePort),
                CountdownHook,
                AppBlacklistHook(blacklist, afterCountdown = true),
                OverlayClearHook { koin.get<OverlayController>().awaitPanelCleared() },
                KeepAliveHook(koin.get<RunKeepAlive>()),
                ScreenPowerOffHook(servicePort),
                GameFpsHook(fpsWatcher),
                DisplayHazardNoticeHook(hazardProbe, journal),
                WatchdogNoticeHook(
                    watchdogState = koin.get<PermissionGateway>().watchdogStateOf(slot),
                    servicePort = servicePort,
                    journal = journal,
                    scope = scope,
                    exitRecorder = exitRecorder,
                    notifications = center,
                ),
                RunDurationLimitHook(
                    settings = settings,
                    runnerPort = runnerPort,
                    scope = scope,
                ),
            ),
            runMode = settings.runMode::value,
            scope = scope,
            journal = journal,
            renderText = renderText,
        )

        launcherRef = launcher

        return SlotRunSession(
            slot = slot,
            runnerPort = runnerPort,
            previewPort = previewPort,
            launcher = launcher,
            journal = journal,
            notifications = center,
            servicePort = servicePort,
            fps = fpsWatcher.fps,
        )
    }
}
