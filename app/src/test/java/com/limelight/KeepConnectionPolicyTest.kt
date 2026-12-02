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
        assertTrue(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 1, portFlags = httpPorts, errorCode = 0))
        assertTrue(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 7, portFlags = httpPorts, errorCode = 0))
        // The host is still tearing down the lost session.
        assertTrue(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 2, portFlags = 0, errorCode = 409))
        assertTrue(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 2, portFlags = 0, errorCode = 503))
        // First launch: show the error instead of looping.
        assertFalse(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 0, portFlags = httpPorts, errorCode = 0))
        assertFalse(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 0, portFlags = 0, errorCode = 503))
        // Not paired, app missing: retrying cannot help.
        assertFalse(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 3, portFlags = 0, errorCode = 0))
        assertFalse(KeepConnectionPolicy.shouldRetryStageFailure(attempt = 3, portFlags = 0, errorCode = 403))
    }

    @Test
    fun `retries use a fixed interval`() {
        assertEquals(2_000L, KeepConnectionPolicy.RETRY_DELAY_MS)
    }
}
