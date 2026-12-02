package com.limelight

import com.limelight.nvstream.jni.MoonBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepConnectionPolicyTest {
    @Test
    fun `network losses are retried`() {
        assertTrue(KeepConnectionPolicy.shouldRetryTermination(MoonBridge.ML_ERROR_NO_VIDEO_TRAFFIC))
        assertTrue(KeepConnectionPolicy.shouldRetryTermination(MoonBridge.ML_ERROR_NO_VIDEO_FRAME))
        assertTrue(KeepConnectionPolicy.shouldRetryTermination(MoonBridge.ML_ERROR_UNEXPECTED_EARLY_TERMINATION))
        assertTrue(KeepConnectionPolicy.shouldRetryTermination(-1))
    }

    @Test
    fun `host exit and local failures are not retried`() {
        assertFalse(KeepConnectionPolicy.shouldRetryTermination(MoonBridge.ML_ERROR_GRACEFUL_TERMINATION))
        assertFalse(KeepConnectionPolicy.shouldRetryTermination(MoonBridge.ML_ERROR_FRAME_CONVERSION))
        assertFalse(KeepConnectionPolicy.shouldRetryTermination(MoonBridge.ML_ERROR_PROTECTED_CONTENT))
    }

    @Test
    fun `only network failures during a reconnect are retried`() {
        val httpPorts = MoonBridge.ML_PORT_FLAG_TCP_47984 or MoonBridge.ML_PORT_FLAG_TCP_47989
        assertTrue(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 1, portFlags = httpPorts))
        assertTrue(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 7, portFlags = httpPorts))
        // First launch: show the error instead of looping.
        assertFalse(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 0, portFlags = httpPorts))
        // Not paired, app missing, host errors: retrying cannot help.
        assertFalse(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 3, portFlags = 0))
    }

    @Test
    fun `retries use a fixed interval`() {
        assertEquals(2_000L, KeepConnectionPolicy.RETRY_DELAY_MS)
    }
}
