package com.tightline.cam

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Builds the final clip from the pre-roll buffer files without re-encoding:
 * the tail of the previous buffer file (if needed) + the current one, cut so the clip
 * starts N seconds before the button press. Then saves it to Gallery → Movies/TightLine.
 */
object ClipSaver {

    data class Part(val file: File, val fromUs: Long)

    fun saveToGallery(ctx: Context, name: String, partsIn: List<Part>): String {
        var parts = partsIn.filter { it.file.exists() && it.file.length() > 0 }
        if (parts.isEmpty()) return "⚠ Nothing to save (buffer was empty)"
        if (parts.size == 2 && !sameAudio(parts[0].file, parts[1].file)) {
            parts = listOf(Part(parts[1].file, 0)) // mic changed between buffer files; keep the safe part
        }
        val cr = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/TightLine")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return "⚠ Couldn't create the video in the gallery"
        var note: String
        try {
            val pfd = cr.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("no file descriptor")
            pfd.use { join(parts, it.fileDescriptor) }
            note = "✓ Saved with pre-roll → Gallery/Movies/TightLine"
        } catch (e: Exception) {
            // Fallback: save the current buffer file as-is so the catch is never lost.
            try {
                cr.openOutputStream(uri, "wt")?.use { out -> parts.last().file.inputStream().use { it.copyTo(out) } }
                note = "✓ Saved (without trimming: ${e.message}) → Gallery/Movies/TightLine"
            } catch (e2: Exception) {
                cr.delete(uri, null, null)
                return "⚠ Saving failed: ${e2.message}"
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            cr.update(uri, done, null, null)
        }
        return note
    }

    private fun audioFormat(f: File): Pair<Int, Int>? {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(f.absolutePath)
            var r: Pair<Int, Int>? = null
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    r = Pair(fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                }
            }
            r
        } catch (e: Exception) { null } finally { ex.release() }
    }

    private fun sameAudio(a: File, b: File) = audioFormat(a) == audioFormat(b)

    private fun join(parts: List<Part>, out: FileDescriptor) {
        var muxer: MediaMuxer? = null
        val outTrack = HashMap<String, Int>()
        val buf = ByteBuffer.allocate(16 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()
        var offsetUs = 0L
        try {
            for (part in parts) {
                val ex = MediaExtractor()
                ex.setDataSource(part.file.absolutePath)
                val kindOf = HashMap<Int, String>()
                for (i in 0 until ex.trackCount) {
                    val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    val kind = when {
                        mime.startsWith("video/") -> "video"
                        mime.startsWith("audio/") -> "audio"
                        else -> null
                    } ?: continue
                    kindOf[i] = kind
                    ex.selectTrack(i)
                }
                if (muxer == null) {
                    val m = MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    for ((i, kind) in kindOf) {
                        val fmt = ex.getTrackFormat(i)
                        if (kind == "video" && fmt.containsKey(MediaFormat.KEY_ROTATION)) m.setOrientationHint(fmt.getInteger(MediaFormat.KEY_ROTATION))
                        outTrack[kind] = m.addTrack(fmt)
                    }
                    m.start()
                    muxer = m
                }
                ex.seekTo(part.fromUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var base = -1L
                var partLast = offsetUs
                while (true) {
                    val ti = ex.sampleTrackIndex
                    if (ti < 0) break
                    val kind = kindOf[ti]
                    val t = ex.sampleTime
                    if (kind == null) { ex.advance(); continue }
                    if (base < 0) {
                        if (kind != "video") { ex.advance(); continue } // start cleanly on a video keyframe
                        base = t
                    }
                    if (t < base) { ex.advance(); continue }
                    val target = outTrack[kind]
                    if (target == null) { ex.advance(); continue }
                    val size = ex.readSampleData(buf, 0)
                    if (size < 0) break
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = t - base + offsetUs
                    info.flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    muxer!!.writeSampleData(target, buf, info)
                    if (info.presentationTimeUs > partLast) partLast = info.presentationTimeUs
                    ex.advance()
                }
                ex.release()
                offsetUs = partLast + 33_000
            }
            muxer?.stop() // throws if nothing usable was written, which triggers the fallback
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
        }
    }
}
