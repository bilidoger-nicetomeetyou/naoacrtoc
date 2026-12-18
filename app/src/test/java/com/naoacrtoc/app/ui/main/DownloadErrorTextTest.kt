package com.naoacrtoc.app.ui.main

import com.naoacrtoc.app.R
import com.naoacrtoc.app.speech.ModelDownloader
import org.junit.Assert.assertEquals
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
}
