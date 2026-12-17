package com.todaylink.app.core

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * 录音：直接产出 16 kHz / 16 bit / 单声道的 WAV。
 *
 * 为什么不用 MediaRecorder 录 m4a：
 * whisper.cpp 只吃 16 kHz WAV，服务端如果收到 m4a 还得装 ffmpeg 转码 ——
 * 运行环境不保证安装 ffmpeg，多一个系统依赖就多一类线上问题。
 * 这边自己写 44 字节的 WAV 头，服务端拿到就能直接喂模型。
 *
 * 代价是体积：32 KB/s，60 秒约 1.9 MB，在语音条这个量级上可以接受。
 */
class WavRecorder {

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    private var out: FileOutputStream? = null
    private var target: File? = null

    @Volatile private var running = false
    @Volatile private var totalBytes = 0

    val isRunning: Boolean get() = running

    @SuppressLint("MissingPermission")
    fun start(file: File): Boolean {
        if (running) return false

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return false
        val bufferSize = maxOf(minBuffer * 2, 8192)

        // 用 MIC 不用 VOICE_RECOGNITION：后者在部分国产 ROM（vivo / 华为）上
        // 会初始化失败或被系统降噪链路吞掉，表现就是「按住没反应、录出空文件」。
        // whisper 对输入没那么挑，通用音源反而稳。
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        }.getOrNull() ?: return false

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return false
        }

        runCatching { file.parentFile?.mkdirs() }
        val stream = runCatching { FileOutputStream(file) }.getOrNull()
        if (stream == null) {
            runCatching { recorder.release() }
            return false
        }

        // 先写占位的 44 字节头，录完再回填真实长度
        runCatching { stream.write(ByteArray(HEADER_SIZE)) }

        target = file
        out = stream
        record = recorder
        totalBytes = 0
        running = true

        // 必须确认真的进入 RECORDING。原来只 runCatching 一下 startRecording()，
        // 失败也照样返回 true，worker 就一直读到 -1，最后交出一个 44 字节的空 WAV。
        val started = runCatching {
            recorder.startRecording()
            recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)
        if (!started) {
            running = false
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            runCatching { stream.close() }
            runCatching { file.delete() }
            record = null
            out = null
            target = null
            return false
        }

        worker = Thread({
            val buffer = ByteArray(bufferSize)
            while (running) {
                // 60 秒封顶：16k/16bit 单声道 60 秒约 1.9 MB，
                // 再长会撞服务端 3 MB 的上限，也会让识别等太久
                if (totalBytes >= MAX_DATA_BYTES) {
                    running = false
                    break
                }
                val read = runCatching { recorder.read(buffer, 0, buffer.size) }.getOrDefault(-1)
                if (read <= 0) continue
                val writable = minOf(read, MAX_DATA_BYTES - totalBytes)
                runCatching {
                    stream.write(buffer, 0, writable)
                    totalBytes += writable
                }
            }
        }, "wav-recorder").apply { start() }

        return true
    }

    /** 停止并回填文件头，返回时长（毫秒） */
    fun stop(): Long {
        if (!running) return 0L
        running = false

        runCatching { record?.stop() }
        runCatching { worker?.join(800) }
        runCatching { out?.flush(); out?.close() }
        runCatching { record?.release() }

        record = null
        worker = null
        out = null

        val file = target
        target = null
        val durationMs = totalBytes * 1000L / BYTES_PER_SECOND

        if (file != null && totalBytes > 0) {
            runCatching { writeHeader(file, totalBytes) }
        } else if (file != null) {
            runCatching { file.delete() }
        }

        return durationMs
    }

    fun cancel() {
        running = false
        runCatching { record?.stop() }
        runCatching { worker?.join(500) }
        runCatching { out?.close() }
        runCatching { record?.release() }
        record = null
        worker = null
        out = null
        target?.let { runCatching { it.delete() } }
        target = null
        totalBytes = 0
    }

    private fun writeHeader(file: File, dataBytes: Int) {
        if (dataBytes <= 0) return
        val header = ByteArray(HEADER_SIZE)
        val dataSize = dataBytes
        val riffSize = dataSize + 36

        fun putString(offset: Int, value: String) {
            value.toByteArray(Charsets.US_ASCII).copyInto(header, offset)
        }
        fun putIntLE(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
            header[offset + 2] = ((value shr 16) and 0xFF).toByte()
            header[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun putShortLE(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }

        putString(0, "RIFF")
        putIntLE(4, riffSize)
        putString(8, "WAVE")
        putString(12, "fmt ")
        putIntLE(16, 16)                       // fmt chunk size
        putShortLE(20, 1)                      // PCM
        putShortLE(22, CHANNELS)
        putIntLE(24, SAMPLE_RATE)
        putIntLE(28, BYTES_PER_SECOND)         // byte rate
        putShortLE(32, BLOCK_ALIGN)
        putShortLE(34, BITS_PER_SAMPLE)
        putString(36, "data")
        putIntLE(40, dataSize)

        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(0)
            raf.write(header)
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val CHANNELS = 1
        const val BITS_PER_SAMPLE = 16
        const val BYTES_PER_SECOND = SAMPLE_RATE * CHANNELS * BITS_PER_SAMPLE / 8
        private const val BLOCK_ALIGN = CHANNELS * BITS_PER_SAMPLE / 8
        private const val HEADER_SIZE = 44
        /** 最长 60 秒 */
        const val MAX_SECONDS = 60
        private const val MAX_DATA_BYTES = BYTES_PER_SECOND * MAX_SECONDS
    }
}
