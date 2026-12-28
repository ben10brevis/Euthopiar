package com.euthopiar.data.party

import android.os.SystemClock

/**
 * Estimates clock offset between a guest device and the host peer using
 * NTP-style round-trip samples so [PartySync.expectedPositionMs] stays accurate
 * without any central server.
 */
class PartyClock {
    @Volatile
    private var offsetMs: Long = 0L

    @Volatile
    private var bestRttMs: Long = Long.MAX_VALUE

    @Volatile
    var isSynced: Boolean = false
        private set

    fun reset() {
        offsetMs = 0L
        bestRttMs = Long.MAX_VALUE
        isSynced = false
    }

    fun markHost() {
        offsetMs = 0L
        bestRttMs = 0L
        isSynced = true
    }

    fun recordSample(clientSentElapsedMs: Long, hostNowUnixMs: Long, clientReceivedElapsedMs: Long = SystemClock.elapsedRealtime()) {
        val rtt = (clientReceivedElapsedMs - clientSentElapsedMs).coerceAtLeast(0L)
        if (rtt > 5_000L && isSynced) return
        val estimatedHostNow = hostNowUnixMs + rtt / 2L
        val sampleOffset = estimatedHostNow - System.currentTimeMillis()
        if (!isSynced || rtt <= bestRttMs) {
            offsetMs = sampleOffset
            bestRttMs = rtt
            isSynced = true
        } else {
            // Smooth gradual drift adjustments
            offsetMs = ((offsetMs * 3L) + sampleOffset) / 4L
        }
    }

    fun nowMs(): Long = System.currentTimeMillis() + offsetMs
}
