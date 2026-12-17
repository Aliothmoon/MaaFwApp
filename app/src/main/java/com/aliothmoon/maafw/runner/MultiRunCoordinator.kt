package com.aliothmoon.maafw.runner

import com.aliothmoon.maafw.config.ActiveSlotProvider
import com.aliothmoon.maafw.domain.RunConfigurationId
import com.aliothmoon.maafw.privileged.RemoteServiceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/** 一块屏在本次多开里的处境 */
enum class SlotRunPhase {
    /** 没跑过，或已停止 */
    Idle,
    Starting,
    Running,
    Finished,
    Failed,
}

/**
 * 多块虚拟屏一起跑的总控
 *
 * 界面勾选几块屏，按**点击顺序**逐块启动，块间隔 [START_INTERVAL_MS]：同一时刻拉起多个
 * 进程会让 Shizuku 的 newProcess 互相排队，间隔一下比一次全上更快也更稳。
 *
 * 每块屏跑完即断开它那一路（任务结束时用户不指望它还在后台占着虚拟屏），
 * 但**不**动其它还在跑的屏。
 *
 * 不开多开时这个类不会被用到：单块屏仍走上游 SessionViewModel 那条路。
 */
class MultiRunCoordinator(
    private val scope: CoroutineScope,
) {

    private val sessions = ConcurrentHashMap<Int, SlotRunSession>()
    private val watchers = ConcurrentHashMap<Int, Job>()

    /**
     * 只给界面贴面用的预览口
     *
     * 网格页一打开就要给每块屏一块面，但那时候还没开跑：若一律走 [session]，
     * 五套运行件（RunnerPort / 遥测 / 通知中心 / 帧率 / 看门狗钩子）会在看一眼网格时全建出来。
     * 这里只造预览本身；真正开跑时 [session] 会**沿用**同一个预览口，不会出现两条口抢一块面
     */
    private val previews = ConcurrentHashMap<Int, PreviewPort>()

    private val _phases = MutableStateFlow<Map<Int, SlotRunPhase>>(emptyMap())
    val phases: StateFlow<Map<Int, SlotRunPhase>> = _phases.asStateFlow()

    /** 界面里被勾上的屏，顺序即点击顺序 */
    private val _selection = MutableStateFlow<List<Int>>(emptyList())
    val selection: StateFlow<List<Int>> = _selection.asStateFlow()

    private var startJob: Job? = null

    /** 定时批量启动正在逐块投递：防止上一条定时没投完又叠一条 */
    private var batching = false

    /** 取某块屏的运行件；第一次取会组装它那套 RunnerPort / 预览 / 日志 / 通知 */
    fun session(slot: Int): SlotRunSession {
        sessions[slot]?.let { return it }
        // 预览口先于运行件建过（网格页贴过面）就沿用同一个：两套口各自攥一块面会互相顶掉
        val created = SlotRunSessionFactory.create(slot, previews[slot])
        previews.putIfAbsent(slot, created.previewPort)
        return sessions.putIfAbsent(slot, created) ?: created
    }

    /**
     * 某块屏的帧率流
     *
     * 还没组装过的那块屏返回一条恒为 null 的流：网格页先画出来、跑起来才有数，
     * 不能为了显示角标提前把整套路机器件组出来
     */
    fun fpsOf(slot: Int): StateFlow<Float?> = sessions[slot]?.fps ?: EMPTY_FPS

    /**
     * 勾选或取消一块屏
     *
     * @return 勾选后的顺序；界面用它渲染分段条与「开始」按钮的计数
     */
    fun toggleSelection(slot: Int): List<Int> {
        val next = _selection.value.toMutableList()
        if (!next.remove(slot)) next.add(slot)
        _selection.value = next
        return next
    }

    fun clearSelection() {
        _selection.value = emptyList()
    }

    /**
     * 没勾任何屏时只跑当前这块，与「点开始任务」的原意一致
     *
     * [onOutcome] 拿到每一块的结果：批量里没有逐块确认的环节，被前置检查挡下、
     * 或要弹确认的那几块得让界面说一句话，否则用户点了「开始」什么也看不到
     */
    fun startSelection(
        slots: List<Int> = _selection.value.ifEmpty { listOf(ActiveSlotProvider.current) },
        onOutcome: ((Int, RunLaunchResult) -> Unit)? = null,
    ) {
        if (startJob?.isActive == true) {
            Timber.i("multi-run already starting, ignore")
            return
        }
        val ordered = slots.distinct()
        startJob = scope.launch {
            ordered.forEachIndexed { index, slot ->
                if (index > 0) delay(START_INTERVAL_MS)
                val result = launchSlot(slot, RunTrigger.Batch)
                runCatching { onOutcome?.invoke(slot, result) }
            }
        }
    }

    /**
     * 定时用：按给定顺序逐块拉起，块间 [intervalMs]，返回每块屏的结局
     *
     * 每块屏跑它自己当前激活的配置（launcher 绑定的是该屏的配置库视图）；
     * 失败只影响自己这一块，调用方据此写触发日志
     */
    suspend fun startBatch(
        slots: List<Int>,
        trigger: RunTrigger,
        intervalMs: Long,
        /** 每块屏的配置；没给的屏跑自己当前激活的那份 */
        configurationIds: Map<Int, RunConfigurationId> = emptyMap(),
        /** 已置 startNow 的信号：定时这条路没有倒计时窗口，别再每块都等 30 秒 */
        signals: RunSignals = RunSignals(),
        whenBusy: WhenBusy = WhenBusy.Reject,
    ): Map<Int, SlotRunPhase> {
        if (batching) {
            Timber.i("multi-run batch already starting, ignore")
            return emptyMap()
        }
        batching = true
        try {
            val ordered = slots.distinct()
            val results = LinkedHashMap<Int, SlotRunPhase>()
            ordered.forEachIndexed { index, slot ->
                if (index > 0) delay(intervalMs)
                val result = launchSlot(slot, trigger, signals, whenBusy, configurationIds[slot])
                results[slot] = if (result is RunLaunchResult.Started) {
                    SlotRunPhase.Running
                } else {
                    SlotRunPhase.Failed
                }
            }
            return results
        } finally {
            batching = false
        }
    }

    private suspend fun launchSlot(
        slot: Int,
        trigger: RunTrigger,
        signals: RunSignals = RunSignals(),
        whenBusy: WhenBusy = WhenBusy.Reject,
        configurationId: RunConfigurationId? = null,
        acknowledged: Set<ConfirmToken> = emptySet(),
        startFromInstanceId: String? = null,
        requestId: RunRequestId? = null,
        steps: RunStepSink? = null,
        progress: RunProgress = RunProgress { _, _ -> },
    ): RunLaunchResult {
        val session = session(slot)
        _phases.update { it + (slot to SlotRunPhase.Starting) }
        // 批量开跑没有逐块确认的环节：用 Batch 触发，提醒性的前置检查照跑并记进日志，
        // 不会再因为「要不要继续」直接把这屏标成失败
        val result = session.launcher.launch(
            trigger,
            acknowledged = acknowledged,
            configurationId = configurationId,
            requestId = requestId,
            whenBusy = whenBusy,
            steps = steps,
            signals = signals,
            progress = progress,
            startFromInstanceId = startFromInstanceId,
        )
        if (result is RunLaunchResult.NeedsConfirmation) {
            // 不是失败，是等人点确认：回头真起来了会再走到下面那一步
            _phases.update { it + (slot to SlotRunPhase.Idle) }
            Timber.i("virtual screen %d awaits confirmation", slot)
            return result
        }
        if (result !is RunLaunchResult.Started) {
            _phases.update { it + (slot to SlotRunPhase.Failed) }
            Timber.w("virtual screen %d rejected: %s", slot, result)
            return result
        }
        _phases.update { it + (slot to SlotRunPhase.Running) }
        watchFinish(session)
        return result
    }

    /**
     * 任务页那颗「开始任务」：只拉**当前这一块**屏，走与批量同一条通道
     *
     * 结果原样回给调用方翻成 UI 消息（要确认的、被前置检查挡下的都在其中）；
     * 与批量一样，只影响自己这一路
     */
    suspend fun startSlot(
        slot: Int,
        trigger: RunTrigger,
        acknowledged: Set<ConfirmToken> = emptySet(),
        startFromInstanceId: String? = null,
    ): RunLaunchResult = launchSlot(
        slot = slot,
        trigger = trigger,
        acknowledged = acknowledged,
        startFromInstanceId = startFromInstanceId,
    )

    /**
     * 定时单屏用：参数与上游 `RunLauncher.launch` 一一对应
     *
     * 单屏定时不走进程级那份运行件：那份绑的是 0 号（或门面＝当前屏），
     * 规则指定了别的屏时会把任务跑到错的实例上，日志也落在错的记录器里
     */
    suspend fun launchOnSlot(
        slot: Int,
        trigger: RunTrigger,
        configurationId: RunConfigurationId? = null,
        requestId: RunRequestId? = null,
        whenBusy: WhenBusy = WhenBusy.Reject,
        steps: RunStepSink? = null,
        signals: RunSignals = RunSignals(),
        progress: RunProgress = RunProgress { _, _ -> },
    ): RunLaunchResult = launchSlot(
        slot = slot,
        trigger = trigger,
        signals = signals,
        whenBusy = whenBusy,
        configurationId = configurationId,
        requestId = requestId,
        steps = steps,
        progress = progress,
    )

    /** 跑完即断开这一路；只收自己那块屏，不影响其它仍在跑的 */
    private fun watchFinish(session: SlotRunSession) {
        watchers.remove(session.slot)?.cancel()
        watchers[session.slot] = scope.launch {
            session.runnerPort.state.first { !it.phase.isBusy }
            _phases.update { it + (session.slot to SlotRunPhase.Finished) }
            RemoteServiceManager.releaseSlot(session.slot)
            // session 留着不丢：它手上那张预览面还在网格页上贴着，丢了就等于把 Surface 丢给
            // 一个没人再调用的端口。下次启动复用同一套运行件，也省掉一次重组
            watchers.remove(session.slot)
        }
    }

    /**
     * 手动「停止」：只停这一路的任务
     *
     * 屏与游戏都留着——用户停任务往往是为了自己上手操作，或者过会儿再跑一遍。
     * 下次开始会原地接管这个已经在跑的游戏（不 force-stop），不用重走冷启动。
     * 收掉这一路只发生在「跑完」与「关闭目标应用」，见 [stopSlot]
     */
    fun stopTasksOnly(slot: Int) {
        watchers.remove(slot)?.cancel()
        val session = sessions[slot]
        if (session == null) {
            _phases.update { it + (slot to SlotRunPhase.Idle) }
            return
        }
        scope.launch {
            runCatching { session.runnerPort.stop() }
                .onFailure { Timber.w(it, "stop tasks of virtual screen %d failed", slot) }
            _phases.update { it + (slot to SlotRunPhase.Idle) }
        }
    }

    /** 收掉这一路：停任务 + 解绑收进程，虚拟屏随进程一起没 */
    fun stopSlot(slot: Int) {
        watchers.remove(slot)?.cancel()
        scope.launch { stopSlotSuspend(slot) }
    }

    /**
     * 收掉这一路并**等它收完**
     *
     * 调用方紧接着要动配置/编号（删屏、关多开、切前台模式）时必须用这一条：
     * 「先解绑、任务还在跑」的顺序会把正在跑的任务连人带屏抽走，日志也是一截
     */
    suspend fun stopSlotSuspend(slot: Int) {
        watchers.remove(slot)?.cancel()
        val session = sessions[slot]
        if (session != null) {
            runCatching { session.runnerPort.stop() }
                .onFailure { Timber.w(it, "stop virtual screen %d failed", slot) }
        }
        RemoteServiceManager.releaseSlot(slot)
        // session 不丢：与跑完自动收尾同一套处理——停完用户还要看这一路的日志、网格上还贴着它那张面
        _phases.update { it + (slot to SlotRunPhase.Idle) }
    }

    /** 停止本次多开拉起的全部任务；屏与游戏照旧留着，与逐块点「停止」同一套语义 */
    fun stopAll() {
        startJob?.cancel()
        startJob = null
        sessions.keys.toList().forEach(::stopTasksOnly)
    }

    fun phaseOf(slot: Int): SlotRunPhase = _phases.value[slot] ?: SlotRunPhase.Idle

    /** 已经组装过的那块屏；没有就返回 null，不顺手新建 */
    fun existingSession(slot: Int): SlotRunSession? = sessions[slot]

    /** 网格页要的现成预览口：已开跑就用它那一块，没开跑只造预览（不建整套运行件） */
    fun previewPortOf(slot: Int): PreviewPort =
        sessions[slot]?.previewPort ?: previews.computeIfAbsent(slot) { SlotRunSessionFactory.createPreviewPort(it) }

    /** 正在跑（含正在拉起）的屏，升序 */
    val runningSlots: List<Int>
        get() = _phases.value
            .filterValues { it == SlotRunPhase.Running || it == SlotRunPhase.Starting }
            .keys.sorted()

    private companion object {
        /** 按设计：连续启动之间隔 1 秒 */
        const val START_INTERVAL_MS = 1_000L

        /** 还没组装过的那块屏用的空帧率流 */
        val EMPTY_FPS: StateFlow<Float?> = MutableStateFlow(null)
    }
}
