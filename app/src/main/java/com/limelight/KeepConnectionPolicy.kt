package com.limelight

import com.limelight.nvstream.jni.MoonBridge

/**
 * 连接保持：网络长时间丢包或断开时，不结束串流，按固定间隔一直重试连接主机，
 * 直到连上或用户取消。
 */
internal object KeepConnectionPolicy {
    /** Fixed delay between attempts; retries never back off. */
    const val RETRY_DELAY_MS = 2_000L

    /**
     * Whether a terminated stream should be retried. The host ending the app and
     * local decoder or protected-content failures are not network losses, so
     * retrying them cannot help.
     */
    fun shouldRetryTermination(errorCode: Int): Boolean =
        errorCode != MoonBridge.ML_ERROR_GRACEFUL_TERMINATION &&
            errorCode != MoonBridge.ML_ERROR_FRAME_CONVERSION &&
            errorCode != MoonBridge.ML_ERROR_PROTECTED_CONTENT

    /**
     * Whether a failed connection attempt should be retried. Only reconnects after a lost
     * stream qualify; a failing first launch shows its error as usual. Failures without
     * port flags (not paired, app missing, host-side errors) cannot be fixed by retrying.
     */
    fun shouldRetryStageFailure(attempt: Int, portFlags: Int): Boolean =
        attempt > 0 && portFlags != 0
}
