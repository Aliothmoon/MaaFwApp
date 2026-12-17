package com.aliothmoon.maafw.ui.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.aliothmoon.maafw.R
import com.aliothmoon.maafw.domain.ResolvedConfiguredTask
import com.aliothmoon.maafw.domain.TaskSpecialStep
import com.aliothmoon.maafw.theme.MaaDesignTokens
import com.aliothmoon.maafw.theme.MaaIcons
import com.aliothmoon.maafw.ui.components.MaaButton
import com.aliothmoon.maafw.ui.components.MaaCard
import com.aliothmoon.maafw.ui.components.MaaDescriptionPanel
import com.aliothmoon.maafw.ui.components.MaaMarkdown
import com.aliothmoon.maafw.ui.components.MaaModalSheet
import com.aliothmoon.maafw.ui.components.MaaSheetHeader
import com.aliothmoon.maafw.ui.components.MaaTimePickerDialog
import com.aliothmoon.maafw.ui.components.horizontalBleed
import com.aliothmoon.maafw.ui.components.maaClickable
import com.aliothmoon.maafw.ui.components.maaVerticalScrollbar
import java.time.LocalTime

/** 倒计时的合法区间；与盒子一致，上限 24 小时 */
private const val COUNTDOWN_MAX_SECONDS = 86_400
private const val COUNTDOWN_MIN_SECONDS = 1

/** 等待步骤在列表与标题上的展示名：倒计时给秒数，定时等待给时刻 */
@Composable
internal fun specialTaskLabel(step: TaskSpecialStep): String = when (step) {
    is TaskSpecialStep.Countdown -> stringResource(R.string.tasks_special_countdown_label, step.seconds)
    is TaskSpecialStep.WaitUntil -> stringResource(
        R.string.tasks_special_wait_until_label,
        "%02d:%02d".format(step.minuteOfDay / 60, step.minuteOfDay % 60),
    )
}

/**
 * 等待步骤的详情页：与 TaskOptionSheet 同一套骨架——标题、可折叠的任务说明、设置卡片、底部主按钮
 *
 * 改动即时写回（[onSetSpecial]），与其他任务里改了立刻生效的口径一致，不额外加「确定」
 */
@Composable
internal fun SpecialTaskSheet(
    task: ResolvedConfiguredTask,
    locked: Boolean,
    onSetSpecial: (TaskSpecialStep) -> Unit,
    onDismiss: () -> Unit,
    canRunFromHere: Boolean,
    onRunFromHere: () -> Unit,
    foregroundBlocked: Boolean = false,
) {
    val step = task.special ?: return
    MaaModalSheet(onDismiss = onDismiss) { sheetModifier ->
        Column(modifier = sheetModifier) {
            SpecialTaskContent(
                step = step,
                locked = locked,
                onSetSpecial = onSetSpecial,
                onClose = onDismiss,
                modifier = Modifier.weight(1f),
            )
            HorizontalDivider(
                thickness = MaaDesignTokens.Separator.thickness,
                color = MaterialTheme.colorScheme.outline,
            )
            MaaButton(
                onClick = onRunFromHere,
                enabled = canRunFromHere,
                colors = if (foregroundBlocked) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
                        contentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        top = MaaDesignTokens.Spacing.md,
                        bottom = MaaDesignTokens.Spacing.lg,
                    ),
            ) {
                Icon(
                    imageVector = MaaIcons.Play,
                    contentDescription = null,
                    modifier = Modifier.size(MaaDesignTokens.IconSize.md),
                )
                Spacer(Modifier.width(MaaDesignTokens.Spacing.xs))
                Text(stringResource(R.string.tasks_run_from_here))
            }
        }
    }
}

@Composable
private fun SpecialTaskContent(
    step: TaskSpecialStep,
    locked: Boolean,
    onSetSpecial: (TaskSpecialStep) -> Unit,
    modifier: Modifier = Modifier,
    onClose: () -> Unit,
) {
    val scrollState = rememberScrollState()
    val horizontalBleed = MaaDesignTokens.Spacing.lg
    var pickingTime by remember { mutableStateOf(false) }
    // 输入框自己留草稿：1~86400 之外的中间态（比如刚删空）不该立刻写回配置
    var secondsText by remember(step) {
        mutableStateOf((step as? TaskSpecialStep.Countdown)?.seconds?.toString().orEmpty())
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.sm),
    ) {
        MaaSheetHeader(title = specialTaskLabel(step), onClose = onClose)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .horizontalBleed(horizontalBleed)
                .maaVerticalScrollbar(scrollState)
                .verticalScroll(scrollState)
                .padding(horizontal = horizontalBleed)
                .padding(bottom = MaaDesignTokens.Spacing.md),
            verticalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.sm),
        ) {
            MaaCard(
                title = stringResource(R.string.tasks_description_title),
                collapsible = true,
                initiallyExpanded = false,
            ) {
                MaaDescriptionPanel {
                    MaaMarkdown(
                        text = when (step) {
                            is TaskSpecialStep.Countdown ->
                                stringResource(R.string.tasks_special_countdown_desc)

                            is TaskSpecialStep.WaitUntil ->
                                stringResource(R.string.tasks_special_wait_until_desc)
                        },
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            when (step) {
                is TaskSpecialStep.Countdown -> MaaCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.tasks_special_countdown_field),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = secondsText,
                            onValueChange = { input ->
                                val digits = input.filter { it.isDigit() }.take(5)
                                secondsText = digits
                                digits.toIntOrNull()?.let { value ->
                                    if (value in COUNTDOWN_MIN_SECONDS..COUNTDOWN_MAX_SECONDS) {
                                        onSetSpecial(TaskSpecialStep.Countdown(value))
                                    }
                                }
                            },
                            enabled = !locked,
                            singleLine = true,
                            suffix = { Text(stringResource(R.string.tasks_special_seconds_unit)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.width(140.dp),
                        )
                    }
                }

                is TaskSpecialStep.WaitUntil -> MaaCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.tasks_special_wait_until_field),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "%02d:%02d".format(step.minuteOfDay / 60, step.minuteOfDay % 60),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .maaClickable(enabled = !locked) { pickingTime = true }
                                .padding(horizontal = MaaDesignTokens.Spacing.xs),
                        )
                    }
                }
            }
        }
    }

    if (pickingTime) {
        val initial = (step as? TaskSpecialStep.WaitUntil)?.let {
            LocalTime.of(it.minuteOfDay / 60, it.minuteOfDay % 60)
        } ?: LocalTime.of(12, 0)
        MaaTimePickerDialog(
            initial = initial,
            onConfirm = { time ->
                onSetSpecial(TaskSpecialStep.WaitUntil(time.hour * 60 + time.minute))
                pickingTime = false
            },
            onDismiss = { pickingTime = false },
        )
    }
}
