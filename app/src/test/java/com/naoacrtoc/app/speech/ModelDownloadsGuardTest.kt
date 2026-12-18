package com.naoacrtoc.app.speech

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadsGuardTest {

    @Test
    fun `unexpected exception resets running and records unknown code`() = runBlocking {
        var state = ModelDownloads.State(
            running = true,
            packId = "base",
            currentPath = "llm/a.gguf",
        )
        var unexpected = 0

        guardDownloadJob(
            getState = { state },
            setState = { state = it },
            onCancelled = { error("must not be treated as cancellation") },
            onUnexpected = { unexpected++ },
        ) {
            throw IllegalStateException("secret /absolute/path detail")
        }

        assertEquals(1, unexpected)
        assertFalse(state.running)
        assertNull(state.currentPath)
        assertFalse(state.finished)
        assertEquals(ModelDownloader.FailureKind.UNKNOWN.code, state.error)
    }

    @Test
    fun `cancellation resets running records canceled and rethrows`() = runBlocking {
        var state = ModelDownloads.State(
            running = true,
            packId = "llm",
            currentPath = "llm/a.gguf",
        )
        var cancelled = 0
        var unexpected = 0
        var rethrown: Throwable? = null

        try {
            guardDownloadJob(
                getState = { state },
                setState = { state = it },
                onCancelled = { cancelled++ },
                onUnexpected = { unexpected++ },
            ) {
                throw CancellationException("cancel")
            }
        } catch (e: CancellationException) {
            rethrown = e
        }

        assertTrue(rethrown is CancellationException)
        assertEquals(1, cancelled)
        assertEquals(0, unexpected)
        assertFalse(state.running)
        assertNull(state.currentPath)
        assertFalse(state.finished)
        assertEquals(ModelDownloader.FailureKind.CANCELED.code, state.error)
    }

    @Test
    fun `normal return with stuck running state is repaired in finally`() = runBlocking {
        var state = ModelDownloads.State(
            running = true,
            packId = "base",
            currentPath = "llm/a.gguf",
        )

        guardDownloadJob(
            getState = { state },
            setState = { state = it },
        ) {
            // returns without clearing running
        }

        assertFalse(state.running)
        assertNull(state.currentPath)
        assertNull(state.error)
        assertFalse(state.finished)
    }

    @Test
    fun `completed state is not overwritten by finally`() = runBlocking {
        var state = ModelDownloads.State(
            running = true,
            packId = "base",
        )

        guardDownloadJob(
            getState = { state },
            setState = { state = it },
        ) {
            state = state.copy(
                running = false,
                currentPath = null,
                finished = true,
                error = null,
            )
        }

        assertFalse(state.running)
        assertTrue(state.finished)
        assertNull(state.error)
    }
}
