package com.andrew.teleprompter

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.nio.ByteBuffer

/** Junta el video de la cámara con el audio del micrófono elegido y lo guarda en la Galería. */
object Merge {

    fun toGallery(ctx: Context, video: File, audio: File?, name: String): Uri? {
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/Teleprompter")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        try {
            val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("sin archivo")
            pfd.use {
                write(MediaMuxer(it.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4), video, audio)
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (x: Exception) {}
            return null
        }
    }

    private fun write(mux: MediaMuxer, video: File, audio: File?) {
        val rot = rotation(video)
        mux.setOrientationHint(rot)

        val vEx = MediaExtractor()
        vEx.setDataSource(video.absolutePath)
        var vTrack = -1
        for (i in 0 until vEx.trackCount) {
            val mime = vEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("video/")) { vTrack = i; break }
        }
        if (vTrack < 0) throw IllegalStateException("sin video")
        vEx.selectTrack(vTrack)
        val vOut = mux.addTrack(vEx.getTrackFormat(vTrack))

        var aEx: MediaExtractor? = null
        var aOut = -1
        if (audio != null && audio.exists() && audio.length() > 0) {
            try {
                val ex = MediaExtractor()
                ex.setDataSource(audio.absolutePath)
                if (ex.trackCount > 0) {
                    ex.selectTrack(0)
                    aOut = mux.addTrack(ex.getTrackFormat(0))
                    aEx = ex
                } else {
                    ex.release()
                }
            } catch (e: Exception) {
                aEx = null
            }
        }

        mux.start()
        copy(vEx, mux, vOut)
        val a = aEx
        if (a != null) copy(a, mux, aOut)
        mux.stop()
        mux.release()
        vEx.release()
        a?.release()
    }

    private fun rotation(f: File): Int {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            try { r.release() } catch (e: Exception) {}
        }
    }

    private fun copy(ex: MediaExtractor, mux: MediaMuxer, track: Int) {
        val buf = ByteBuffer.allocateDirect(4 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()
        while (true) {
            buf.clear()
            val n = ex.readSampleData(buf, 0)
            if (n < 0) break
            val key = (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
            info.set(0, n, ex.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            mux.writeSampleData(track, buf, info)
            if (!ex.advance()) break
        }
    }
}
