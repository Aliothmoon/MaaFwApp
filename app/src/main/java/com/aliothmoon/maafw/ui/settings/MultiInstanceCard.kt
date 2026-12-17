package com.aliothmoon.maafw.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aliothmoon.maafw.R
import com.aliothmoon.maafw.privileged.PrivilegedServiceState
import com.aliothmoon.maafw.runner.SlotRunPhase
import com.aliothmoon.maafw.privileged.RemoteServiceManager
import com.aliothmoon.maafw.settings.SettingsIntent
import com.aliothmoon.maafw.settings.SettingsUiState
import com.aliothmoon.maafw.theme.MaaDesignTokens
import com.aliothmoon.maafw.theme.MaaIcons
import com.aliothmoon.maafw.ui.components.MaaOutlinedButton
import com.aliothmoon.maafw.ui.components.MaaSettingRow
import com.aliothmoon.maafw.ui.components.MaaSettingSwitchRow
import com.aliothmoon.maafw.ui.components.MaaSettingsSection

/**
 * 「多开（测试）」区块
 *
 * 一个总开关把所有多开能力收在它后面：关着的时候界面上只有这一行开关，
 * 与上游设置页一致，任何页面都看不出多开的存在。
 *
 * 打开后列出已建的虚拟屏：每块屏一个独立后台进程，各自一套运行配置。
 * 点某一行即切到那块屏（只切「当前」，不替用户连进程）。
 */
@Composable
fun MultiInstanceSection(
    settingsState: SettingsUiState,
    onSettingsIntent: (SettingsIntent) -> Unit,
    /** 每块屏此刻的任务阶段：行尾那格显示的是它，不是「切换」两个字 */
    slotPhases: Map<Int, SlotRunPhase> = emptyMap(),
) {
    MaaSettingsSection(title = stringResource(R.string.settings_multi_instance_title)) {
        MaaSettingSwitchRow(
            title = stringResource(R.string.settings_multi_instance_toggle),
            // 与「其他设置」那几行同一配方：行首一枚线框图标，多开用「层叠」表示多块屏并存
            icon = MaaIcons.Layers,
            checked = settingsState.multiInstanceEnabled,
            onCheckedChange = { enabled ->
                onSettingsIntent(SettingsIntent.SetMultiInstanceEnabled(enabled))
            },
        )
        if (settingsState.multiInstanceEnabled) {
            settingsState.virtualScreens.forEach { slot ->
                val state by RemoteServiceManager.portFor(slot).serviceState.collectAsStateWithLifecycle()
                VirtualScreenRow(
                    label = screenLabel(slot),
                    isPrimary = slot == 0,
                    state = state,
                    phase = slotPhases[slot] ?: SlotRunPhase.Idle,
                    isActive = settingsState.activeSlot == slot,
                    onClick = { onSettingsIntent(SettingsIntent.SelectVirtualScreen(slot)) },
                )
            }

            // 与上面各行同一左缘：section 自己已经有内边距，这里再加一层会把按钮推右
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = MaaDesignTokens.Spacing.sm),
                horizontalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.sm),
            ) {
                MaaOutlinedButton(onClick = { onSettingsIntent(SettingsIntent.CreateVirtualScreen) }) {
                    Text(stringResource(R.string.settings_multi_instance_create))
                }
                MaaOutlinedButton(
                    onClick = { onSettingsIntent(SettingsIntent.DeleteVirtualScreen) },
                    // 主屏不能删：只剩它一个的时候这个按钮就没意义
                    enabled = settingsState.virtualScreens.size > 1,
                ) {
                    Text(stringResource(R.string.settings_multi_instance_delete))
                }
            }
        }
    }
}

@Composable
private fun VirtualScreenRow(
    label: String,
    isPrimary: Boolean,
    state: PrivilegedServiceState,
    phase: SlotRunPhase,
    isActive: Boolean,
    onClick: () -> Unit,
) {
    val title = if (isPrimary) {
        stringResource(R.string.settings_multi_instance_screen_primary, label)
    } else {
        stringResource(R.string.settings_multi_instance_screen, label)
    }
    MaaSettingRow(
        title = title,
        // 一块屏一个显示器：与上面的总开关同一条图标栏，标题左缘对齐
        icon = MaaIcons.Resolution,
        description = stringResource(stateTextOf(state)),
        onClick = onClick,
        trailing = {
            // 行尾回答「这块屏现在是什么状态」：整行都能点，不必再用一个字提示「能切」
            val label = stringResource(phaseTextOf(phase))
            Text(
                text = if (isActive) {
                    stringResource(R.string.settings_multi_instance_state_current, label)
                } else {
                    label
                },
                style = MaterialTheme.typography.labelLarge,
                color = when {
                    phase == SlotRunPhase.Failed -> MaterialTheme.colorScheme.error
                    phase == SlotRunPhase.Running || phase == SlotRunPhase.Starting ->
                        MaterialTheme.colorScheme.primary

                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        },
    )
}

/** 任务阶段：空闲 / 启动中 / 运行中 / 已结束 / 失败 */
private fun phaseTextOf(phase: SlotRunPhase): Int = when (phase) {
    SlotRunPhase.Idle -> R.string.settings_multi_instance_state_idle
    SlotRunPhase.Starting -> R.string.settings_multi_instance_state_starting
    SlotRunPhase.Running -> R.string.settings_multi_instance_state_running
    SlotRunPhase.Finished -> R.string.settings_multi_instance_state_finished
    SlotRunPhase.Failed -> R.string.settings_multi_instance_state_failed
}

private fun stateTextOf(state: PrivilegedServiceState): Int = when (state) {
    PrivilegedServiceState.Connected -> R.string.settings_multi_instance_connected
    PrivilegedServiceState.Connecting -> R.string.settings_multi_instance_connecting
    PrivilegedServiceState.Died, PrivilegedServiceState.Error -> R.string.settings_multi_instance_broken
    PrivilegedServiceState.Disconnected -> R.string.settings_multi_instance_idle
}

/** 0 号是「一」，依此类推；超过十直接用数字，不硬凑中文 */
private fun screenLabel(slot: Int): String = when (slot + 1) {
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
