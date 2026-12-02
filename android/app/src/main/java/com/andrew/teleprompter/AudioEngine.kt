package com.andrew.teleprompter

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Graba el audio con el micrófono que se le pida (por ejemplo el receptor USB del Boya),
 * mide el nivel en vivo y lo codifica a AAC en un archivo .m4a mientras se graba la toma.
 */
class AudioEngine {
    @Volatile var level = 0.0
    @Volatile var routedName = ""
    @Volatile var routedExternal = false

    private var rec: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    private var rate = 48000

    @Volatile private var wantEncode = false
    @Volatile private var encFile: File? = null
    @Volatile private var lastOk = false
    private var encDone: CountDownLatch? = null
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var samples = 0L
    private val info = MediaCodec.BufferInfo()

    @SuppressLint("MissingPermission")
    fun start(device: AudioDeviceInfo?): Boolean {
        stop()
        for (r in intArrayOf(48000, 44100, 16000)) {
            try {
                val min = AudioRecord.getMinBufferSize(r, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (min <= 0) continue
                val ar = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(r)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(min * 4, 16384))
                    .build()
                if (ar.state != AudioRecord.STATE_INITIALIZED) {
                    ar.release()
                    continue
                }
                if (device != null) ar.setPreferredDevice(device)
                ar.startRecording()
                rec = ar
                rate = r
                break
            } catch (e: Exception) {
                // probar la siguiente frecuencia
            }
        }
        val ar = rec ?: return false
        running = true
        val t = Thread { loop(ar) }
        t.priority = Thread.MAX_PRIORITY
        thread = t
        t.start()
        return true
    }

    fun stop() {
        running = false
        try { thread?.join(2000) } catch (e: Exception) {}
        thread = null
        rec = null
        level = 0.0
    }

    /** Empieza a guardar el audio en [f]. */
    fun beginRecording(f: File) {
        f.delete()
        encFile = f
        lastOk = false
        encDone = CountDownLatch(1)
        wantEncode = true
    }

    /** Termina de guardar. Llamar desde un hilo de fondo: espera a que el archivo quede cerrado. */
    fun endRecording(): Boolean {
        if (!wantEncode) return false
        wantEncode = false
        val done = encDone?.await(6, TimeUnit.SECONDS) ?: false
        return done && lastOk
    }

    private fun describe(d: AudioDeviceInfo?): String {
        if (d == null) return "desconocido"
        return when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "teléfono"
            else -> d.productName.toString().ifBlank { "externo" }
        }
    }

    private fun loop(ar: AudioRecord) {
        val buf = ShortArray(2048)
        var lastRoute = 0L
        while (running) {
            val n = ar.read(buf, 0, buf.size)
            if (n <= 0) continue
            var peak = 0
            for (i in 0 until n) {
                val v = abs(buf[i].toInt())
                if (v > peak) peak = v
            }
            level = peak / 32768.0
            val now = System.currentTimeMillis()
            if (now - lastRoute > 1000) {
                lastRoute = now
                val d = ar.routedDevice
                routedName = describe(d)
                routedExternal = d != null && d.type != AudioDeviceInfo.TYPE_BUILTIN_MIC
            }
            if (wantEncode && codec == null) beginEncoder()
            if (codec != null) {
                feed(buf, n, false)
                if (!wantEncode) {
                    feed(buf, 0, true)
                    finishEncoder()
                }
            }
        }
        if (codec != null) {
            feed(buf, 0, true)
            finishEncoder()
        }
        try { ar.stop() } catch (e: Exception) {}
        ar.release()
    }

    private fun beginEncoder() {
        val f = encFile ?: return
        try {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1)
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 160000)
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
            codec = c
            muxer = MediaMuxer(f.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            track = -1
            samples = 0
        } catch (e: Exception) {
            codec = null
            muxer = null
            wantEncode = false
            encDone?.countDown()
        }
    }

    private fun feed(pcm: ShortArray, n: Int, eos: Boolean) {
        val c = codec ?: return
        var off = 0
        var sentEos = false
        var guard = 0
        while ((off < n || (eos && !sentEos)) && guard < 500) {
            guard++
            val idx = c.dequeueInputBuffer(10000)
            if (idx >= 0) {
                val ib = c.getInputBuffer(idx)
                if (ib == null) {
                    c.queueInputBuffer(idx, 0, 0, 0, 0)
                    continue
                }
                ib.clear()
                ib.order(ByteOrder.nativeOrder())
                val pts = samples * 1_000_000L / rate
                if (eos) {
                    c.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    sentEos = true
                } else {
                    val cnt = minOf(ib.remaining() / 2, n - off)
                    ib.asShortBuffer().put(pcm, off, cnt)
                    c.queueInputBuffer(idx, 0, cnt * 2, pts, 0)
                    off += cnt
                    samples += cnt
                }
            }
            drain(false)
        }
    }

    private fun drain(untilEos: Boolean) {
        val c = codec ?: return
        val m = muxer ?: return
        var tries = 0
        while (true) {
            val o = c.dequeueOutputBuffer(info, if (untilEos) 10000 else 0)
            if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!untilEos) return
                tries++
                if (tries > 300) return
                continue
            }
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (track < 0) {
                    track = m.addTrack(c.outputFormat)
                    m.start()
                }
                continue
            }
            if (o < 0) continue
            val ob = c.getOutputBuffer(o)
            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
            if (ob != null && info.size > 0 && track >= 0) {
                ob.position(info.offset)
                ob.limit(info.offset + info.size)
                m.writeSampleData(track, ob, info)
            }
            c.releaseOutputBuffer(o, false)
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
        }
    }

    private fun finishEncoder() {
        drain(true)
        try { codec?.stop() } catch (e: Exception) {}
        try { codec?.release() } catch (e: Exception) {}
        codec = null
        var ok = false
        try {
            if (track >= 0) {
                muxer?.stop()
                ok = true
            }
        } catch (e: Exception) {}
        try { muxer?.release() } catch (e: Exception) {}
        muxer = null
        lastOk = ok
        encDone?.countDown()
    }
}
