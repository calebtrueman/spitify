package com.localfy.app.data.music

import java.io.File
import java.io.RandomAccessFile

/** Reads and checks a FLAC file's stream information (sample rate, bit depth, length). */
data class FlacInfo(val sampleRate: Int, val bits: Int, val durationMs: Long) {
    val label: String get() = "FLAC · $bits-bit · ${sampleRate / 1000.0} kHz"
    companion object {
        fun read(file: File, expectedDurationMs: Long = 0): FlacInfo = RandomAccessFile(file, "r").use { input ->
            check(input.length() > 42 && input.readInt() == 0x664C6143) { "The download is not a complete FLAC audio file." }
            var info: FlacInfo? = null
            var last = false
            while (!last) {
                val header = input.readInt()
                last = header < 0
                val type = (header ushr 24) and 0x7f
                val length = header and 0xffffff
                val offset = input.filePointer
                check(offset + length <= input.length()) { "The audio download is incomplete." }
                if (info == null) {
                    check(type == 0 && length == 34) { "The audio header is invalid." }
                    input.skipBytes(10)
                    val packed = input.readLong()
                    val rate = (packed ushr 44).toInt()
                    val bits = ((packed ushr 36) and 31).toInt() + 1
                    val samples = packed and 0xFFFFFFFFFL
                    check(rate > 0 && samples > 0) { "The audio file has no duration." }
                    info = FlacInfo(rate, bits, samples * 1000 / rate)
                }
                input.seek(offset + length)
            }
            check(input.filePointer < input.length()) { "The download contains no audio." }
            val result = checkNotNull(info)
            check(expectedDurationMs <= 0 || kotlin.math.abs(result.durationMs - expectedDurationMs) <= 5000) { "The song's length does not match. It was not added." }
            result
        }
    }
}
