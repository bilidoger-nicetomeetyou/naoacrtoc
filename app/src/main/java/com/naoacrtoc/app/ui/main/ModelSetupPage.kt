package com.naoacrtoc.app.ui.main

import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.naoacrtoc.app.R
import com.naoacrtoc.app.speech.ModelCatalog
import com.naoacrtoc.app.speech.ModelDownloads

/**
 * 首启模型下载页（ADR-022）。
 *
 * 正常发布包不内置 ASR/TTS 权重；用户确认后才联网，从 hf-mirror.com
 * 逐文件下载并校验 SHA-256。下载可中断续传，完成后自动进入主界面并
 * 预载引擎。此页不展示任何商业信息。
 */
@Composable
fun ModelSetupScreen(onInstalled: () -> Unit) {
    val ctx = LocalContext.current
    val state by ModelDownloads.state.collectAsState()
    var showClearConfirm by remember { mutableStateOf(false) }
    val pack = remember {
        runCatching { ModelCatalog.pack(ctx, ModelCatalog.BASE_PACK) }.getOrNull()
    }
    val totalBytes = pack?.totalBytes ?: state.totalBytes
    val totalLabel = if (totalBytes > 0) {
        Formatter.formatShortFileSize(ctx, totalBytes)
    } else {
        stringResource(R.string.setup_size_unknown)
    }

    LaunchedEffect(state.finished, state.packId, state.error) {
        if (state.finished &&
            state.packId == ModelCatalog.BASE_PACK &&
            state.error == null
        ) {
            onInstalled()
        }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .padding(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                stringResource(R.string.setup_title),
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                stringResource(R.string.setup_body, totalLabel),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (state.running) {
                val fraction = if (state.totalBytes > 0) {
                    (state.downloadedBytes.toFloat() / state.totalBytes).coerceIn(0f, 1f)
                } else {
                    0f
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(
                        R.string.setup_downloading,
                        Formatter.formatShortFileSize(ctx, state.downloadedBytes),
                        Formatter.formatShortFileSize(ctx, state.totalBytes),
                        (fraction * 100).toInt(),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (state.filesTotal > 0) {
                    Text(
                        stringResource(
                            R.string.setup_files,
                            state.filesDone,
                            state.filesTotal,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                downloadRetryNoticeArgs(state)?.let { (retry, max) ->
                    Text(
                        stringResource(R.string.download_retrying, retry, max),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                state.currentPath?.substringAfterLast('/')?.let { name ->
                    Text(
                        stringResource(R.string.setup_current, name),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = { ModelDownloads.cancel() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.download_cancel_button))
                }
            } else {
                if (state.packId == ModelCatalog.BASE_PACK && state.error != null) {
                    Text(
                        stringResource(downloadErrorMessageRes(state.error)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Button(
                    onClick = { ModelDownloads.start(ctx, ModelCatalog.BASE_PACK) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Text(
                        if (state.packId == ModelCatalog.BASE_PACK && state.error != null) {
                            stringResource(R.string.setup_retry)
                        } else {
                            stringResource(R.string.setup_download, totalLabel)
                        },
                    )
                }
                if (state.packId == ModelCatalog.BASE_PACK && state.error != null) {
                    TextButton(
                        onClick = { showClearConfirm = true },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(stringResource(R.string.download_clear_partial_button))
                    }
                }
            }

            Spacer(Modifier.height(2.dp))
            Text(
                stringResource(R.string.setup_source),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.setup_license),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.download_clear_partial_confirm_title)) },
            text = { Text(stringResource(R.string.download_clear_partial_confirm_body)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        val outcome = ModelDownloads.clearPartialDownloads(ctx, ModelCatalog.BASE_PACK)
                        Toast.makeText(
                            ctx,
                            clearPartialDownloadResultMessage(ctx, outcome),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                ) {
                    Text(stringResource(R.string.download_clear_partial_confirm_action))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.download_clear_partial_cancel))
                }
            },
        )
    }
}
