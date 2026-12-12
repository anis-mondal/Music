package com.unshoo.pixelmusic.data.service

internal class PlaybackContinuityWatchdog(private val stallThresholdMs: Long) {
    private var mediaId: String? = null
    private var positionMs = 0L
    private var lastChangeAtMs: Long? = null
    private var lastRecoveryPositionMs: Long? = null

    fun shouldRecover(itemId: String?, position: Long, now: Long, watch: Boolean): Boolean {
        if (itemId != mediaId) {
            mediaId = itemId
            lastRecoveryPositionMs = null
            lastChangeAtMs = null
        }
        if (!watch || itemId == null) {
            lastChangeAtMs = null
            return false
        }
        if (position != positionMs || lastChangeAtMs == null) {
            positionMs = position
            lastChangeAtMs = now
            return false
        }
        if (lastRecoveryPositionMs == position || now - (lastChangeAtMs ?: now) < stallThresholdMs) {
            return false
        }
        lastRecoveryPositionMs = position
        return true
    }
}
