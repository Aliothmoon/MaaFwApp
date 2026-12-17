package com.aliothmoon.maafw.ui.tasks

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.aliothmoon.maafw.R
import com.aliothmoon.maafw.runner.DisplayResolution
import com.aliothmoon.maafw.runner.SlotRunPhase
import com.aliothmoon.maafw.theme.MaaDesignTokens
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/**
 * 全部虚拟屏网格页
 *
 * 每格一块自己的 Surface 直接贴到**那一路**特权进程上：跑着的屏是活画面，没启动的黑着。
 * 点一格 = 把它排进本次要跑的队列（再点取消），底部「开始任务」按点选顺序逐块拉起。
 *
 * 卡片是「横画面 + 下面一块灰信息区」：画面按虚拟屏比例铺满，日志只留两行贴在下面，
 * 双列时两格并排，不需要横过来看。
 */
@Composable
fun VirtualScreenGrid(
    screens: List<Int>,
    /** 当前虚拟屏分辨率：格子按它的比例出画，与真机画面一致 */
    resolution: DisplayResolution?,
    selection: List<Int>,
    activeSlot: Int,
    phases: Map<Int, SlotRunPhase>,
    twoColumns: Boolean,
    showLog: Boolean,
    logsOf: (Int) -> Flow<List<String>>,
    /** 每块屏的实时帧率；没跑过的那块是 null，角标就不画 */
    fpsOf: (Int) -> StateFlow<Float?>,
    onAttachSurface: (Int, Surface) -> Unit,
    /** 带上摘下来的那块面：只摘自己那块，别把刚接手的另一处（主预览）误摘 */
    onDetachSurface: (Int, Surface?) -> Unit,
    onToggleSelection: (Int) -> Unit,
    /** 双击一格：切到那块屏并回常规界面 */
    onEnterScreen: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .statusBarsPadding()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.md),
        ) {
            // 少则一块、多则五块，直接按行摆：格子里的 Surface 要在组合期就位，
            // 懒加载会拖到滚动时才上屏，画面要空一帧
            screens.chunked(if (twoColumns) 2 else 1).forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.md),
                ) {
                    row.forEach { slot ->
                        ScreenTile(
                            slot = slot,
                            selected = slot in selection,
                            resolution = resolution,
                            showLog = showLog,
                            logsOf = logsOf,
                            fpsOf = fpsOf,
                            onAttachSurface = onAttachSurface,
                            onDetachSurface = onDetachSurface,
                            onToggle = { onToggleSelection(slot) },
                            onEnter = { onEnterScreen(slot) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (row.size == 1 && twoColumns) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

/** 一格：横画面 + 灰信息区（标题 + 两行日志） */
@Composable
private fun ScreenTile(
    slot: Int,
    selected: Boolean,
    resolution: DisplayResolution?,
    showLog: Boolean,
    logsOf: (Int) -> Flow<List<String>>,
    fpsOf: (Int) -> StateFlow<Float?>,
    onAttachSurface: (Int, Surface) -> Unit,
    onDetachSurface: (Int, Surface?) -> Unit,
    onToggle: () -> Unit,
    onEnter: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val attach = rememberUpdatedState(onAttachSurface)
    val detach = rememberUpdatedState(onDetachSurface)
    // 这一格自己交出去的那块面：解绑只认它，免得把别的宿主（主预览/全屏）刚接上的那块摘掉
    val attached = remember(slot) { mutableStateOf<Surface?>(null) }

    // 这一格从组合树里摘掉时把那块面还回去
    DisposableEffect(slot) {
        onDispose {
            val surface = attached.value
            attached.value = null
            if (surface != null) runCatching { detach.value(slot, surface) }
        }
    }

    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    // 单击多选、双击进入：两下手势由 detectTapGestures 按时序区分，
    // 与「全部实例」这一屏的原意一致（格子里只回答「这一路现在什么样」）
    Column(
        modifier = modifier
            .clip(shape)
            .background(scheme.surfaceVariant)
            .border(
                width = MaaDesignTokens.Border.selected,
                color = if (selected) scheme.primary else scheme.outlineVariant,
                shape = shape,
            )
            .pointerInput(slot) {
                detectTapGestures(onTap = { onToggle() }, onDoubleTap = { onEnter() })
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(resolution?.aspectRatio ?: DefaultAspectRatio)
                .background(Color.Black),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    SurfaceView(context).apply {
                        holder.addCallback(
                            object : SurfaceHolder.Callback {
                                override fun surfaceCreated(h: SurfaceHolder) {
                                    attached.value = h.surface
                                    runCatching { attach.value(slot, h.surface) }
                                }

                                override fun surfaceChanged(
                                    h: SurfaceHolder,
                                    format: Int,
                                    width: Int,
                                    height: Int,
                                ) = Unit

                                override fun surfaceDestroyed(h: SurfaceHolder) {
                                    val mine = attached.value
                                    attached.value = null
                                    if (mine === h.surface) runCatching { detach.value(slot, mine) }
                                }
                            },
                        )
                    }
                },
            )

            // 帧率角标：特权进程每秒报一次，只有真跑起来才有数
            val fps by fpsOf(slot).collectAsState()
            fps?.let { value ->
                Text(
                    text = "${value.roundToInt()} FPS",
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(MaaDesignTokens.Spacing.xs)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color(0x99000000))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                )
            }
        }

        Text(
            text = stringResource(R.string.settings_multi_instance_screen, tileLabel(slot)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = MaaDesignTokens.Spacing.sm,
                    vertical = MaaDesignTokens.Spacing.xs,
                ),
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) scheme.primary else scheme.onSurfaceVariant,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )

        if (showLog) {
            val lines by logsOf(slot).collectAsState(initial = emptyList())
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = MaaDesignTokens.Spacing.sm,
                        end = MaaDesignTokens.Spacing.sm,
                        bottom = MaaDesignTokens.Spacing.xs,
                    ),
                verticalArrangement = Arrangement.spacedBy(LOG_LINE_GAP),
            ) {
                // 固定两行：日志长短不一，行数一变整排格子跟着跳
                repeat(LOG_LINES) { index ->
                    Text(
                        text = lines.getOrElse(index) { "" },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private val LOG_LINE_GAP = 2.dp

/** 还不知道虚拟屏分辨率时按 16:9 占位，免得格子高度在拿到值那一刻跳一下 */
private const val DefaultAspectRatio = 16f / 9f

/** 与分段条、设置页同一套称呼 */
private fun tileLabel(slot: Int): String = when (slot + 1) {
    1 -> "一"
    2 -> "二"
    3 -> "三"
    4 -> "四"
    5 -> "五"
    6 -> "六"
    7 -> "七"
    8 -> "八"
    9 -> "九"
    10 -> "十"
    else -> (slot + 1).toString()
}

/** 卡片下方固定留给日志的行数 */
private const val LOG_LINES = 2
