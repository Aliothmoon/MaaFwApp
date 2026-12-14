package com.aliothmoon.maafw.ui.logs

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.aliothmoon.maafw.R
import com.aliothmoon.maafw.log.LogExportService
import com.aliothmoon.maafw.theme.MaaDesignTokens
import com.aliothmoon.maafw.theme.OpaqueTheme
import com.aliothmoon.maafw.ui.components.MaaModalSheet
import com.aliothmoon.maafw.ui.components.MaaSheetHeader
import com.aliothmoon.maafw.ui.components.maaClickable
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.io.File

/**
 * 导出日志：sheet 显隐、SAF 选位置、分享 Intent、重复点击保护
 *
 * 必须无条件挂在调用方的组合顶层——`rememberLauncherForActivityResult` 的注册要稳定，
 * 跟着 sheet 的显隐一起装卸的话，回调回来时注册已经没了
 *
 * 反馈经 [onMessage] 交给调用方：提示该显示在哪（snackbar / toast）由承载它的那一层决定
 */
@Composable
fun LogExportController(
    visible: Boolean,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
    service: LogExportService = koinInject(),
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var pendingPaths by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    // 配置重建后继续确认同一批文件，不把分享 Intent 和全部 URI 塞进保存状态。
    var pendingConfirm by retain { mutableStateOf<PendingConfirm?>(null) }

    val chooserTitle = stringResource(R.string.log_export_title)
    val failedText = stringResource(R.string.log_export_failed)

    fun runExport(action: suspend () -> Unit) {
        busy = true
        scope.launch(start = UNDISPATCHED) {
            try {
                action()
            } finally {
                busy = false
            }
        }
    }

    fun onSaveResult(uri: Uri?) {
        if (pendingPaths.isEmpty()) return
        val files = pendingPaths.map(::File)
        // 即使调用方已取消，也立即把结果和暂存文件交给服务清理
        runExport {
            pendingPaths = arrayListOf()
            if (uri == null) {
                service.discard(files)
            } else {
                val name = service.exportTo(uri, files)
                onMessage(name?.let { resources.getString(R.string.log_export_saved, it) } ?: failedText)
            }
        }
    }
    val saveFileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(MIME_ZIP), ::onSaveResult)
    val saveFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), ::onSaveResult)

    fun launchExport(files: List<File>, shareIntent: Intent?) {
        try {
            if (shareIntent != null) {
                context.startActivity(Intent.createChooser(shareIntent, chooserTitle))
            } else {
                pendingPaths = ArrayList(files.map { it.absolutePath })
                if (files.size == 1) saveFileLauncher.launch(files.single().name)
                else saveFolderLauncher.launch(null)
            }
        } catch (_: ActivityNotFoundException) {
            pendingPaths = arrayListOf()
            scope.launch(start = UNDISPATCHED) { service.discard(files) }
            onMessage(if (shareIntent == null) resources.getString(R.string.config_picker_unavailable) else failedText)
        }
    }

    fun prepareExport(share: Boolean) {
        if (busy || pendingPaths.isNotEmpty() || pendingConfirm != null) return
        onDismiss()
        runExport {
            onMessage(resources.getString(R.string.log_export_running))
            val preparedShare = if (share) service.prepareShare() else null
            val batch = if (share) preparedShare?.batch else service.prepareSave()
            if (batch == null) {
                onMessage(failedText)
                return@runExport
            }
            val files = batch.files
            val oversized = batch.oversizedParts
            if (files.size == 1 && oversized.isEmpty()) {
                launchExport(files, preparedShare?.intent)
            } else {
                pendingConfirm = PendingConfirm(files, oversized, preparedShare?.intent)
            }
        }
    }

    fun resolveConfirmation(prompt: PendingConfirm, confirmed: Boolean) {
        if (pendingConfirm !== prompt) return
        pendingConfirm = null
        if (confirmed) launchExport(prompt.files, prompt.shareIntent)
        else scope.launch(start = UNDISPATCHED) { service.discard(prompt.files) }
    }

    pendingConfirm?.let { prompt ->
        val (files, oversized, shareIntent) = prompt
        val actionLabel = if (shareIntent != null) R.string.log_export_share else R.string.log_export_save
        val message = when {
            files.size == 1 -> stringResource(R.string.log_export_oversized_single, oversized.single())
            oversized.isEmpty() -> stringResource(R.string.log_export_parts, files.size)
            else -> stringResource(R.string.log_export_oversized_parts, files.size, oversized.joinToString("\n"))
        }
        val cancel = { resolveConfirmation(prompt, confirmed = false) }
        OpaqueTheme {
            AlertDialog(
                onDismissRequest = cancel,
                title = { Text(chooserTitle) },
                text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = {
                    TextButton(onClick = { resolveConfirmation(prompt, confirmed = true) }) {
                        Text(stringResource(actionLabel))
                    }
                },
                dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.dialog_cancel)) } },
            )
        }
    }

    if (!visible) return

    MaaModalSheet(onDismiss = onDismiss) { modifier ->
        Column(modifier = modifier) {
            MaaSheetHeader(title = chooserTitle, onClose = onDismiss)
            ExportAction(
                label = stringResource(R.string.log_export_share),
                icon = Icons.Outlined.Share,
                onClick = { prepareExport(share = true) },
            )
            ExportAction(
                label = stringResource(R.string.log_export_save),
                icon = Icons.Outlined.Save,
                onClick = { prepareExport(share = false) },
            )
        }
    }
}

private data class PendingConfirm(
    val files: List<File>,
    val oversizedParts: List<String>,
    val shareIntent: Intent?,
)

@Composable
private fun ExportAction(label: String, icon: ImageVector, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .maaClickable(onClick = onClick)
            .padding(vertical = MaaDesignTokens.Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(MaaDesignTokens.Spacing.md),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(MaaDesignTokens.IconSize.md),
        )
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
    }
}

private const val MIME_ZIP = "application/zip"
