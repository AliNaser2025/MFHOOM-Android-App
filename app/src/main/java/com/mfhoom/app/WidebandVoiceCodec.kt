package com.mfhoom.app

import kotlin.math.sin

/**
 * 16kHz Wideband IMA-ADPCM Voice Codec:
 * Encodes 640 16-bit mono PCM samples (1,280 bytes = 40ms @ 16kHz) into
 * 324 bytes (4-byte predictor state header + 320 bytes of 4-bit ADPCM nibbles).
 * Output bandwidth: ~8.1 KB/s.
 */
object WidebandVoiceCodec {

    const val SAMPLE_RATE = 16000
    const val FRAME_SAMPLES = 640 // 40ms @ 16kHz
    const val ENCODED_FRAME_BYTES = 324 // 4-byte state + 320-byte ADPCM nibbles

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    class EncoderState {
        var predictor: Int = 0
        var index: Int = 0
    }

    fun encodeFrame(pcm: ShortArray, state: EncoderState): ByteArray {
        val sampleCount = pcm.size.coerceAtMost(FRAME_SAMPLES)
        val out = ByteArray(4 + (sampleCount / 2))

        // 4-byte state header so any packet can be decoded independently even with packet loss
        out[0] = (state.predictor and 0xFF).toByte()
        out[1] = ((state.predictor shr 8) and 0xFF).toByte()
        out[2] = (state.index and 0xFF).toByte()
        out[3] = 0

        var predictor = state.predictor
        var index = state.index
        var step = STEP_TABLE[index]

        var i = 0
        var outIdx = 4
        while (i + 1 < sampleCount && outIdx < out.size) {
            val n0 = encodeSample(pcm[i].toInt(), predictor, step, index)
            predictor = n0.first
            index = n0.second
            step = STEP_TABLE[index]
            val nibble0 = n0.third

            val n1 = encodeSample(pcm[i + 1].toInt(), predictor, step, index)
            predictor = n1.first
            index = n1.second
            step = STEP_TABLE[index]
            val nibble1 = n1.third

            out[outIdx++] = ((nibble0 and 0x0F) or ((nibble1 and 0x0F) shl 4)).toByte()
            i += 2
        }

        state.predictor = predictor
        state.index = index
        return out
    }

    fun decodeFrame(encoded: ByteArray): ShortArray {
        if (encoded.size < 4) return ShortArray(FRAME_SAMPLES)
        var predictor = ((encoded[1].toInt() shl 8) or (encoded[0].toInt() and 0xFF)).toShort().toInt()
        var index = (encoded[2].toInt() and 0xFF).coerceIn(0, STEP_TABLE.size - 1)
        var step = STEP_TABLE[index]

        val numDataBytes = encoded.size - 4
        val pcm = ShortArray(numDataBytes * 2)
        var outIdx = 0

        for (bIdx in 4 until encoded.size) {
            val b = encoded[bIdx].toInt() and 0xFF
            val nibble0 = b and 0x0F
            val nibble1 = (b shr 4) and 0x0F

            val d0 = decodeNibble(nibble0, predictor, step, index)
            predictor = d0.first
            index = d0.second
            step = STEP_TABLE[index]
            pcm[outIdx++] = predictor.toShort()

            val d1 = decodeNibble(nibble1, predictor, step, index)
            predictor = d1.first
            index = d1.second
            step = STEP_TABLE[index]
            pcm[outIdx++] = predictor.toShort()
        }
        return pcm
    }

    private fun encodeSample(sample: Int, prevPredictor: Int, step: Int, prevIndex: Int): Triple<Int, Int, Int> {
        var diff = sample - prevPredictor
        var nibble = 0
        if (diff < 0) {
            nibble = 8
            diff = -diff
        }

        var vpdiff = step shr 3
        var tempStep = step
        if (diff >= tempStep) {
            nibble = nibble or 4
            diff -= tempStep
            vpdiff += tempStep
        }
        tempStep = tempStep shr 1
        if (diff >= tempStep) {
            nibble = nibble or 2
            diff -= tempStep
            vpdiff += tempStep
        }
        tempStep = tempStep shr 1
        if (diff >= tempStep) {
            nibble = nibble or 1
            vpdiff += tempStep
        }

        var predictor = if ((nibble and 8) != 0) prevPredictor - vpdiff else prevPredictor + vpdiff
        predictor = predictor.coerceIn(-32768, 32767)
        val index = (prevIndex + INDEX_TABLE[nibble]).coerceIn(0, STEP_TABLE.size - 1)
        return Triple(predictor, index, nibble)
    }

    private fun decodeNibble(nibble: Int, prevPredictor: Int, step: Int, prevIndex: Int): Pair<Int, Int> {
        var vpdiff = step shr 3
        if ((nibble and 4) != 0) vpdiff += step
        if ((nibble and 2) != 0) vpdiff += step shr 1
        if ((nibble and 1) != 0) vpdiff += step shr 2

        var predictor = if ((nibble and 8) != 0) prevPredictor - vpdiff else prevPredictor + vpdiff
        predictor = predictor.coerceIn(-32768, 32767)
        val index = (prevIndex + INDEX_TABLE[nibble]).coerceIn(0, STEP_TABLE.size - 1)
        return Pair(predictor, index)
    }

    fun generateTestTone440Hz(sampleCount: Int = FRAME_SAMPLES * 25): ShortArray {
        val out = ShortArray(sampleCount)
        for (i in 0 until sampleCount) {
            out[i] = (sin(2.0 * Math.PI * 440.0 * i / SAMPLE_RATE) * 14000.0).toInt().toShort()
        }
        return out
    }
}
