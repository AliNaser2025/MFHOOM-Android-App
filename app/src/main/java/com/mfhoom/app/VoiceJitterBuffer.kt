package com.mfhoom.app

import java.util.PriorityQueue

data class JitterAudioFrame(
    val sequenceNumber: Int,
    val senderHash: Int,
    val timestampMs: Long,
    val encryptedPayload: ByteArray
) : Comparable<JitterAudioFrame> {
    override fun compareTo(other: JitterAudioFrame): Int {
        return sequenceNumber.compareTo(other.sequenceNumber)
    }
}

/**
 * Thread-safe adaptive jitter buffer:
 * - Ordered by sequenceNumber
 * - Buffers 3 frames (120ms) initially to absorb cellular jitter
 * - Deduplicates identical packets arriving from simultaneous LAN UDP + TLS-443 paths
 */
class VoiceJitterBuffer(private val prebufferFrames: Int = 3, private val maxBufferFrames: Int = 25) {

    private val queue = PriorityQueue<JitterAudioFrame>()
    private val recentSeqs = HashSet<Long>()
    private var hasPrimed = false
    private var lastPoppedSeq = -1

    @Synchronized
    fun push(frame: JitterAudioFrame): Boolean {
        val dedupKey = (frame.senderHash.toLong() shl 32) or (frame.sequenceNumber.toLong() and 0xFFFFFFFFL)
        if (recentSeqs.contains(dedupKey)) return false
        if (frame.sequenceNumber <= lastPoppedSeq && lastPoppedSeq - frame.sequenceNumber < 500) {
            return false // Too late / already played
        }

        if (recentSeqs.size > 300) {
            recentSeqs.clear()
        }
        recentSeqs.add(dedupKey)

        queue.offer(frame)
        while (queue.size > maxBufferFrames) {
            queue.poll()
        }
        if (!hasPrimed && queue.size >= prebufferFrames) {
            hasPrimed = true
        }
        return true
    }

    @Synchronized
    fun pop(): JitterAudioFrame? {
        if (!hasPrimed) {
            if (queue.size >= prebufferFrames) {
                hasPrimed = true
            } else {
                return null
            }
        }
        val frame = queue.poll()
        if (frame == null) {
            hasPrimed = false // Re-prime smoothly after gap
            return null
        }
        lastPoppedSeq = frame.sequenceNumber
        return frame
    }

    @Synchronized
    fun clear() {
        queue.clear()
        recentSeqs.clear()
        hasPrimed = false
        lastPoppedSeq = -1
    }
}
