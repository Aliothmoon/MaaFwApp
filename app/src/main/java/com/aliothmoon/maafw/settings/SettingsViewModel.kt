package com.aliothmoon.maafw.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aliothmoon.maafw.BuildConfig
import com.aliothmoon.maafw.R
import com.aliothmoon.maafw.SystemApkInstaller
import com.aliothmoon.maafw.domain.ProjectMetadata
import com.aliothmoon.maafw.domain.RunMode
import com.aliothmoon.maafw.i18n.uiTextOf
import com.aliothmoon.maafw.config.ActiveSlotProvider
import com.aliothmoon.maafw.config.MultiSlotUserConfigurationStore
import com.aliothmoon.maafw.config.SlotListStore
import com.aliothmoon.maafw.privileged.PermissionGateway
import com.aliothmoon.maafw.privileged.RemoteServiceManager
import com.aliothmoon.maafw.project.ProjectRepository
import com.aliothmoon.maafw.project.ProjectState
import com.aliothmoon.maafw.runner.MultiRunCoordinator
import com.aliothmoon.maafw.runner.RunBusyRegistry
import com.aliothmoon.maafw.runner.isBusy
import com.aliothmoon.maafw.update.AndroidAbi
import com.aliothmoon.maafw.update.OkHttpUpdateDownloader
import com.aliothmoon.maafw.update.TransferRateMeter
import com.aliothmoon.maafw.update.UpdateCheckFailure
import com.aliothmoon.maafw.update.CdkVerification
import com.aliothmoon.maafw.update.CdkVerifyRequest
import com.aliothmoon.maafw.update.UpdateCheckRequest
import com.aliothmoon.maafw.update.UpdateCheckResult
import com.aliothmoon.maafw.update.UpdateDownloadResult
import com.aliothmoon.maafw.update.UpdateResolveRequest
import com.aliothmoon.maafw.update.UpdateResolveResult
import com.aliothmoon.maafw.update.UpdateService
import com.aliothmoon.maafw.update.UpdateSource
import com.aliothmoon.maafw.update.message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * 设置页的 Activity 作用域会话
 *
 * 后端与 app 级设置在这里；运行配置仍由 SessionViewModel 持有，避免两颗状态互相抢写。
 */
@OptIn(FlowPreview::class)
class SettingsViewModel(
    private val permissionGateway: PermissionGateway,
    private val appSettings: AppSettingsGateway,
    private val projectRepository: ProjectRepository,
    private val updateService: UpdateService,
    private val updateDownloader: OkHttpUpdateDownloader,
    private val apkInstaller: SystemApkInstaller,
    private val currentVersion: String = BuildConfig.VERSION_NAME,
    /** 按安装包自己的 ABI 更新，不按设备：装 universal 的不会被换成单 ABI 包 */
    private val abi: AndroidAbi = AndroidAbi.fromPackageAbi(BuildConfig.MAFW_PACKAGE_ABI),
    private val slotListStore: SlotListStore,
    /** 类型化注入：删虚拟屏要调 forgetSlot，接口上没有这个方法 */
    private val configurationStore: MultiSlotUserConfigurationStore,
    /** 删屏 / 关多开要把那一路的任务与进程收干净，与网格里那颗「停止」同一套语义 */
    private val multiRun: MultiRunCoordinator,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) : ViewModel() {

    private val updateOperation = MutableStateFlow(UpdatePanelState())

    private val effectChannel = Channel<SettingsEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsEffect> = effectChannel.receiveAsFlow()

    /** 只在 CAS 抢到 downloading 位后登记，取消不会误伤没抢到位的空跑协程 */
    private var downloadJob: Job? = null

    private var cdkJob: Job? = null

    /** 本进程里最近一次验成有效的 CDK 与结果 */
    private var verifiedCdk: Pair<String, CdkVerification.Valid>? = null

    init {
        viewModelScope.launch { startupUpdateCheck() }
        // 填完 CDK 停一会儿就验一次；进设置页那次由界面发 VerifyCdk
        viewModelScope.launch {
            appSettings.loaded.first { it }
            // 先防抖再滤空：反过来时输完 1 秒内清空，空串被滤掉，防抖照样吐出清空前那份去验
            appSettings.mirrorchyanCdk.drop(1).debounce(CDK_CHECK_DEBOUNCE_MS.milliseconds)
                .filter(String::isNotBlank).collect(::verifyCdk)
        }
    }

    private val updatePanel = combine(
        updateOperation,
        appSettings.updateChannel,
        appSettings.updateSource,
        appSettings.mirrorchyanCdk,
        appSettings.autoCheckUpdate,
    ) { operation, channel, source, cdk, autoCheck ->
        operation.copy(
            channel = channel,
            updateSource = source,
            mirrorchyanCdk = cdk,
            autoCheckUpdate = autoCheck,
        )
    }.combine(appSettings.autoDownloadUpdate) { base, autoDownload ->
        base.copy(autoDownloadUpdate = autoDownload)
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        permissionGateway.state,
        updatePanel,
        appSettings.pipOnHome,
        appSettings.runDurationLimitEnabled,
        appSettings.runDurationLimitMinutes,
    ) { remote, update, pipOnHome, durationLimitEnabled, durationLimitMinutes ->
        SettingsUiState(
            remoteAccess = remote,
            update = update,
            pipOnHome = pipOnHome,
            runDurationLimitEnabled = durationLimitEnabled,
            runDurationLimitMinutes = durationLimitMinutes,
        )
    }.combine(appSettings.uiScale) { base, uiScale ->
        base.copy(uiScale = uiScale)
    }.combine(appSettings.multiInstanceEnabled) { base, multiEnabled ->
        base.copy(multiInstanceEnabled = multiEnabled)
    }.combine(slotListStore.slots) { base, screens ->
        base.copy(virtualScreens = screens)
    }.combine(ActiveSlotProvider.flow) { base, slot ->
        base.copy(activeSlot = slot)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(),
    )

    fun onIntent(intent: SettingsIntent) {
        when (intent) {
            is SettingsIntent.SetBackend -> viewModelScope.launch {
                permissionGateway.setBackend(intent.backend)
            }

            // 下载过程中锁死更新设置：UI 已禁用控件，这里是写入口的二次校验（锁定两层惯例）
            is SettingsIntent.SetUpdateChannel -> viewModelScope.launch {
                if (updateSettingsLocked()) return@launch
                appSettings.setUpdateChannel(intent.channel)
            }

            is SettingsIntent.SetUpdateSource -> viewModelScope.launch {
                if (updateSettingsLocked()) return@launch
                appSettings.setUpdateSource(intent.source)
            }

            is SettingsIntent.SetMirrorchyanCdk -> viewModelScope.launch {
                if (updateSettingsLocked()) return@launch
                // 只多敲了首尾空白：落盘值不变、不会重验，清了状态就再也回不来
                if (intent.cdk.trim() == appSettings.mirrorchyanCdk.value) return@launch
                // 旧 CDK 的结果别挂在新输入旁边
                cdkJob?.cancel()
                updateOperation.update { it.copy(cdkStatus = CdkStatus.None) }
                appSettings.setMirrorchyanCdk(intent.cdk)
            }

            // 首页首帧就会发：设置可能还没读盘，rid 来自 PI 时 PI 也可能还在载，这时验就是空跑一趟
            SettingsIntent.VerifyCdk -> viewModelScope.launch {
                appSettings.loaded.first { it }
                if (BuildConfig.MAFW_MIRRORCHYAN_RID.isBlank()) {
                    projectRepository.state.first { it !is ProjectState.Loading }
                }
                appSettings.mirrorchyanCdk.value.takeIf(String::isNotBlank)?.let(::verifyCdk)
            }

            is SettingsIntent.SetAutoCheckUpdate -> viewModelScope.launch {
                if (updateSettingsLocked()) return@launch
                appSettings.setAutoCheckUpdate(intent.enabled)
            }

            is SettingsIntent.SetAutoDownloadUpdate -> viewModelScope.launch {
                if (updateSettingsLocked()) return@launch
                appSettings.setAutoDownloadUpdate(intent.enabled)
            }

            is SettingsIntent.SetMultiInstanceEnabled -> viewModelScope.launch {
                val wasEnabled = appSettings.multiInstanceEnabled.value
                // 单开那一轮还在跑就不能切多开：切过去后任务页读的是 session(0)，
                // 而任务实际跑在进程级那份运行件上，界面会显示「空闲」任务却还在动。
                // 键不再固定是 0（进程级那套用哨兵键），所以按「有任何一路在跑」判
                if (!wasEnabled && intent.enabled &&
                    RunBusyRegistry.allStates.value.values.any { it.phase.isBusy }
                ) {
                    effectChannel.trySend(
                        SettingsEffect.ShowMessage(uiTextOf(R.string.settings_multi_instance_busy)),
                    )
                    return@launch
                }
                // 多开必须是后台模式：前台模式只有一块应用内预览，几块屏同时跑没有宿主。
                // 与其等开跑时被前置检查一块块挡下，不如开的当下就把模式切过去
                if (intent.enabled && appSettings.runMode.value != RunMode.BACKGROUND) {
                    appSettings.setRunMode(RunMode.BACKGROUND)
                    effectChannel.trySend(
                        SettingsEffect.ShowMessage(uiTextOf(R.string.settings_multi_instance_switch_background)),
                    )
                }
                appSettings.setMultiInstanceEnabled(intent.enabled)
                // 关掉多开不是只关开关：底下还连着 1..N 号屏的进程，游戏还在里面跑，
                // 不收掉就成了界面看不见、内存照样占着的幽灵进程
                if (wasEnabled && !intent.enabled) {
                    val all = slotListStore.slots.first()
                    // 逐块按「收掉这一路」处理并等它收完：0 号也要收——关掉多开后任务页改读进程级那份，
                    // 0 号若在 session 里跑着就成了「界面空闲、游戏里还在动」；
                    // 而且不能先解绑再停，那样任务会被连着进程一起抽走
                    all.forEach { multiRun.stopSlotSuspend(it) }
                    ActiveSlotProvider.set(0)
                }
            }

            // 切屏只换「当前」，不动已连着的其它屏；连接仍由开始任务触发
            is SettingsIntent.SelectVirtualScreen -> viewModelScope.launch {
                if (!appSettings.multiInstanceEnabled.value) return@launch
                RemoteServiceManager.switchActive(intent.slot)
            }

            SettingsIntent.CreateVirtualScreen -> viewModelScope.launch {
                if (!appSettings.multiInstanceEnabled.value) return@launch
                val next = (uiState.value.virtualScreens.maxOrNull() ?: 0) + 1
                slotListStore.ensureSlot(next)
                // 先建端口再切过去：界面渲染这块屏时连接器已就绪，不会出现「点了没反应」
                RemoteServiceManager.portFor(next)
                RemoteServiceManager.switchActive(next)
            }

            SettingsIntent.DeleteVirtualScreen -> viewModelScope.launch {
                if (!appSettings.multiInstanceEnabled.value) return@launch
                // 只删编号最大的那块非主屏：主屏是上游本来就有的，不能删
                val target = uiState.value.virtualScreens.filter { it != 0 }.maxOrNull() ?: return@launch
                // 那块屏要是还在跑，光解绑连接等于把任务连人带屏一起抽走：先按「收掉这一路」停掉
                // （停任务 + 收进程），等它收完再落配置与编号，否则同号屏重建会读到半播状态
                multiRun.stopSlotSuspend(target)
                configurationStore.forgetSlot(target)
                slotListStore.dropSlot(target)
                if (ActiveSlotProvider.current == target) ActiveSlotProvider.set(0)
            }

            is SettingsIntent.SetPipOnHome -> viewModelScope.launch {
                appSettings.setPipOnHome(intent.enabled)
            }

            is SettingsIntent.SetRunDurationLimitEnabled -> viewModelScope.launch {
                appSettings.setRunDurationLimitEnabled(intent.enabled)
            }

            is SettingsIntent.SetRunDurationLimitMinutes -> viewModelScope.launch {
                appSettings.setRunDurationLimitMinutes(intent.minutes)
            }

            is SettingsIntent.SetUiScale -> viewModelScope.launch {
                appSettings.setUiScale(intent.scale)
            }

            SettingsIntent.CheckUpdate -> viewModelScope.launch { checkUpdate() }
            SettingsIntent.DownloadUpdate -> viewModelScope.launch { downloadUpdate() }
            SettingsIntent.CancelDownload -> downloadJob?.cancel()
            SettingsIntent.DismissUpdatePrompt -> updateOperation.update { it.copy(updatePrompt = null) }
            SettingsIntent.DismissUpdateError -> updateOperation.update { it.copy(errorPrompt = null) }
        }
    }

    /**
     * 启动自检：等设置读盘与 PI 就绪后查一次；VM 存活期内只跑这一回。
     * 不写 checkResult（首页不出现结果行）；已是最新弹 Toast（与手动检查同一句），失败照弹错误窗，
     * 发现新版本按自动下载开关走静默下载或弹「发现新版本」dialog
     *
     * 例外是「更新源缺少配置」：PI 不配更新源是合法选择，用户改不了，每次启动都弹只是噪音；手动检查照常报
     */
    private suspend fun startupUpdateCheck() {
        appSettings.loaded.first { it }
        if (!appSettings.autoCheckUpdate.value) return
        val metadata = projectRepository.state.filterIsInstance<ProjectState.Ready>()
            .first().definition.metadata
        if (updateOperation.value.checking || updateOperation.value.downloading) return
        updateOperation.update { it.copy(checking = true) }
        val result = updateService.check(
            UpdateCheckRequest(
                source = appSettings.updateSource.value,
                currentVersion = currentVersion,
                channel = appSettings.updateChannel.value,
                abi = abi,
                mirrorchyanRid = mirrorchyanRid(metadata),
                githubRepository = metadata.githubRepository,
            ),
        )
        val available = result as? UpdateCheckResult.UpdateAvailable
        if (available == null) {
            Timber.tag("UpdateCheck").w("startup check found no update: %s", result)
            val unconfigured = result is UpdateCheckResult.SourceFailed &&
                result.reason == UpdateCheckFailure.MISSING_CONFIGURATION
            updateOperation.update {
                it.copy(
                    checking = false,
                    errorPrompt = result.message()?.takeUnless { unconfigured }?.let(UpdateErrorPrompt::check),
                )
            }
            if (result is UpdateCheckResult.UpToDate) {
                effectChannel.trySend(SettingsEffect.ShowMessage(uiTextOf(R.string.settings_update_up_to_date)))
            }
            return
        }
        updateOperation.update { it.copy(checking = false, checkResult = result) }
        if (appSettings.autoDownloadUpdate.value) {
            downloadUpdate()
        } else {
            updateOperation.update { it.copy(updatePrompt = available) }
        }
    }

    private suspend fun checkUpdate() {
        if (updateOperation.value.checking || updateOperation.value.downloading) return
        updateOperation.update {
            it.copy(checking = true, checkResult = null, errorMessage = null, errorPrompt = null)
        }
        val metadata = projectMetadata()
        // checker 内部已把非取消异常吞成 SourceFailed，这里不需要再兜一层
        val result = updateService.check(
            UpdateCheckRequest(
                source = appSettings.updateSource.value,
                currentVersion = currentVersion,
                channel = appSettings.updateChannel.value,
                abi = abi,
                mirrorchyanRid = mirrorchyanRid(metadata),
                githubRepository = metadata?.githubRepository,
            ),
        )
        // 错误与更新走同一种呈现（弹窗），二者天然互斥：失败不可能同时是 UpdateAvailable
        updateOperation.update {
            it.copy(
                checking = false,
                checkResult = result,
                errorPrompt = result.message()?.let(UpdateErrorPrompt::check),
                updatePrompt = result as? UpdateCheckResult.UpdateAvailable,
            )
        }
        if (result is UpdateCheckResult.UpToDate) {
            effectChannel.trySend(SettingsEffect.ShowMessage(uiTextOf(R.string.settings_update_up_to_date)))
        }
    }

    /** CAS 占 downloading 位；连点与启动自检/手动并发抢不到位就静默放弃 */
    private fun claimDownload(): UpdateCheckResult.UpdateAvailable? {
        val current = updateOperation.value
        val requested = current.availableUpdate ?: return null
        if (current.checking || current.downloading) return null
        val claimed = current.copy(
            downloading = true,
            downloadedBytes = -1L,
            totalBytes = -1L,
            bytesPerSecond = -1L,
            errorMessage = null,
        )
        return if (updateOperation.compareAndSet(current, claimed)) requested else null
    }

    private fun updateSettingsLocked(): Boolean = updateOperation.value.downloading

    /** 定时看一眼已下载字节数：网络卡住时下载器不回调，靠这里速度才会掉下来 */
    private suspend fun sampleDownloadSpeed() {
        // 头一次进度回来之前没东西可量
        updateOperation.first { it.downloadedBytes >= 0 }
        val meter = TransferRateMeter()
        while (true) {
            val rate = meter.sample(clockMillis(), updateOperation.value.downloadedBytes)
            updateOperation.update { it.copy(bytesPerSecond = rate) }
            delay(SPEED_SAMPLE_INTERVAL_MS)
        }
    }

    private suspend fun downloadUpdate() {
        // 二次触发（连点、启动自检与手动并发）不上错，CAS 抢不到位就静默快速返回
        claimDownload() ?: return
        downloadJob = coroutineContext.job

        val source = appSettings.updateSource.value
        val cdk = appSettings.mirrorchyanCdk.value
        // Mirror酱 无 CDK 必然解析失败；发请求前就地拦下，
        // 免得用户对着一个网络错误猜原因（MirrorChyanUpdateClient.resolve 有同款类型化校验兜其它调用方）
        if (source == UpdateSource.MIRRORCHYAN && cdk.isBlank()) {
            updateOperation.update {
                it.copy(
                    downloading = false,
                    updatePrompt = null,
                    errorPrompt = UpdateErrorPrompt.download(UpdateCheckFailure.CDK_REQUIRED.message),
                )
            }
            return
        }

        updateOperation.update { it.copy(updatePrompt = null) }

        try {
            val metadata = projectMetadata()

            // 按所选更新源现场解析下载端点，CDK 只在这一步带上；
            // CDK 业务错误（7xxx）也只会在这里暴露，与检查错误同走弹窗
            val update = when (val resolved = updateService.resolve(
                UpdateResolveRequest(
                    source = source,
                    channel = appSettings.updateChannel.value,
                    abi = abi,
                    currentVersion = currentVersion,
                    mirrorchyanRid = mirrorchyanRid(metadata),
                    mirrorchyanCdk = cdk.takeIf(String::isNotBlank),
                    githubRepository = metadata?.githubRepository,
                ),
            )) {
                is UpdateResolveResult.Resolved -> resolved.update
                is UpdateResolveResult.Failed -> {
                    val message = resolved.message()
                        ?: uiTextOf(R.string.settings_update_no_downloadable_apk)
                    updateOperation.update {
                        it.copy(downloading = false, errorPrompt = UpdateErrorPrompt.download(message))
                    }
                    return
                }
            }

            val result = coroutineScope {
                val speedSampler = launch { sampleDownloadSpeed() }
                try {
                    updateDownloader.download(
                        update = update,
                        onProgress = { downloaded, total ->
                            updateOperation.update {
                                it.copy(downloadedBytes = downloaded, totalBytes = total)
                            }
                        },
                    )
                } finally {
                    speedSampler.cancel()
                }
            }
            when (result) {
                is UpdateDownloadResult.Downloaded -> install(result)
                is UpdateDownloadResult.Failed -> updateOperation.update {
                    it.copy(downloading = false, errorMessage = result.message())
                }
            }
        } catch (e: CancellationException) {
            // 用户主动中断：放开 downloading 位，不上任何错误
            updateOperation.update { it.copy(downloading = false) }
            throw e
        } catch (e: Exception) {
            Timber.e(e, "download update error")
            updateOperation.update {
                it.copy(downloading = false, errorMessage = uiTextOf(R.string.update_fail_unknown))
            }
        }
    }

    private suspend fun install(result: UpdateDownloadResult.Downloaded) {
        when (val installResult = apkInstaller.install(result.update.file)) {
            SystemApkInstaller.Result.Started -> updateOperation.update {
                it.copy(downloading = false)
            }

            is SystemApkInstaller.Result.Failed -> updateOperation.update {
                it.copy(downloading = false, errorMessage = installResult.message())
            }
        }
    }

    /**
     * 验一次 [cdk]；迟到的旧 CDK 结果丢掉，已验过有效的不因一次网络失败降级
     */
    private fun verifyCdk(cdk: String) {
        cdkJob?.cancel()
        // 这个包没配 Mirror酱 rid：验不了，不能说成「请检查网络」
        val rid = mirrorchyanRid(projectMetadata()) ?: run {
            updateOperation.update { it.copy(cdkStatus = CdkStatus.None) }
            return
        }
        updateOperation.update { it.copy(cdkStatus = CdkStatus.Checking) }
        cdkJob = viewModelScope.launch {
            val result = updateService.verifyCdk(
                CdkVerifyRequest(
                    cdk = cdk,
                    currentVersion = currentVersion,
                    abi = abi,
                    channel = appSettings.updateChannel.value,
                    mirrorchyanRid = rid,
                ),
            )
            if (appSettings.mirrorchyanCdk.value != cdk) {
                // 改 CDK 时先清状态再异步落盘：防抖赶在落盘前吐出旧值的话，这一轮是在清状态之后才置的「正在验证」，
                // 不复位就一直挂着。更新一轮的验证会先取消这一轮，走到这里的不会盖掉别人的 Checking
                updateOperation.update { if (it.cdkStatus is CdkStatus.Checking) it.copy(cdkStatus = CdkStatus.None) else it }
                return@launch
            }
            val shown = when (result) {
                is CdkVerification.Valid -> result.also { verifiedCdk = cdk to it }
                is CdkVerification.Rejected -> result.also { verifiedCdk = null }
                CdkVerification.Unverified -> verifiedCdk?.takeIf { it.first == cdk }?.second ?: result
            }
            updateOperation.update { it.copy(cdkStatus = CdkStatus.Done(shown)) }
        }
    }

    /** profile 钉的压过 PI 声明的：出包方知道自己发到哪个项目，PI 作者不一定知道 */
    private fun mirrorchyanRid(metadata: ProjectMetadata?): String? =
        BuildConfig.MAFW_MIRRORCHYAN_RID.takeIf(String::isNotBlank) ?: metadata?.mirrorchyanRid

    private fun projectMetadata(): ProjectMetadata? =
        (projectRepository.state.value as? ProjectState.Ready)?.definition?.metadata

    private companion object {
        const val CDK_CHECK_DEBOUNCE_MS = 1_000L
        const val SPEED_SAMPLE_INTERVAL_MS = 500L
    }
}
