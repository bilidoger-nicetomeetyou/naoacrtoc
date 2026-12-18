package com.naoacrtoc.app.ui.main

import com.naoacrtoc.app.R
import com.naoacrtoc.app.speech.ModelDownloader
import com.naoacrtoc.app.speech.ModelDownloads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadErrorTextTest {

    @Test
    fun `maps failure codes to limited localized resources`() {
        assertEquals(
            R.string.download_error_network,
            downloadErrorMessageRes(ModelDownloader.FailureKind.NETWORK.code),
        )
        for (kind in listOf(
            ModelDownloader.FailureKind.STORAGE,
            ModelDownloader.FailureKind.INSUFFICIENT_SPACE,
            ModelDownloader.FailureKind.IO,
        )) {
            assertEquals(
                R.string.download_error_storage,
                downloadErrorMessageRes(kind.code),
            )
        }
        assertEquals(
            R.string.download_error_checksum,
            downloadErrorMessageRes(ModelDownloader.FailureKind.CHECKSUM.code),
        )
        assertEquals(
            R.string.download_error_http,
            downloadErrorMessageRes(ModelDownloader.FailureKind.HTTP.code),
        )
        assertEquals(
            R.string.download_error_http,
            downloadErrorMessageRes(ModelDownloader.FailureKind.PROTOCOL.code),
        )
        assertEquals(
            R.string.download_error_canceled,
            downloadErrorMessageRes(ModelDownloader.FailureKind.CANCELED.code),
        )
        assertEquals(
            R.string.download_error_manifest,
            downloadErrorMessageRes(ModelDownloader.FailureKind.MANIFEST.code),
        )
    }

    @Test
    fun `unknown or missing codes fall back to generic error`() {
        assertEquals(R.string.download_error_other, downloadErrorMessageRes(null))
        assertEquals(
            R.string.download_error_other,
            downloadErrorMessageRes(ModelDownloader.FailureKind.UNKNOWN.code),
        )
        assertEquals(
            R.string.download_error_other,
            downloadErrorMessageRes("raw /absolute/path detail"),
        )
    }

    @Test
    fun `clear result statuses map to localized resources`() {
        assertEquals(
            R.string.download_clear_partial_done,
            downloadClearResultRes(ModelDownloads.ClearStatus.CLEARED),
        )
        assertEquals(
            R.string.download_clear_partial_nothing,
            downloadClearResultRes(ModelDownloads.ClearStatus.NOTHING),
        )
        assertEquals(
            R.string.download_clear_partial_busy,
            downloadClearResultRes(ModelDownloads.ClearStatus.BUSY),
        )
        assertEquals(
            R.string.download_clear_partial_unavailable,
            downloadClearResultRes(ModelDownloads.ClearStatus.UNAVAILABLE),
        )
        assertEquals(
            R.string.download_clear_partial_failed,
            downloadClearResultRes(ModelDownloads.ClearStatus.FAILED),
        )
        assertTrue(R.string.download_clear_partial_button > 0)
        assertTrue(R.string.download_clear_partial_confirm_title > 0)
        assertTrue(R.string.download_clear_partial_confirm_body > 0)
        assertTrue(R.string.download_clear_partial_confirm_action > 0)
        assertTrue(R.string.download_clear_partial_cancel > 0)
    }

    @Test
    fun `retry notice is shown only while running with bounded counts`() {
        assertTrue(R.string.download_retrying > 0)
        assertNull(downloadRetryNoticeArgs(ModelDownloads.State()))
        assertNull(downloadRetryNoticeArgs(ModelDownloads.State(running = true, retryCount = 0)))
        assertNull(downloadRetryNoticeArgs(ModelDownloads.State(running = false, retryCount = 1)))
        assertNull(
            downloadRetryNoticeArgs(
                ModelDownloads.State(running = true, retryCount = 1, maxRetries = 0),
            ),
        )
        assertEquals(
            1 to 2,
            downloadRetryNoticeArgs(ModelDownloads.State(running = true, retryCount = 1)),
        )
        assertEquals(
            2 to 2,
            downloadRetryNoticeArgs(ModelDownloads.State(running = true, retryCount = 2)),
        )
        assertEquals(
            2 to 2,
            downloadRetryNoticeArgs(ModelDownloads.State(running = true, retryCount = 99)),
        )
    }
}
