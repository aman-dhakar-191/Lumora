package com.aman.lumora.agent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * What agents can get of a video beyond one thumbnail: a contact sheet of frames with their times, and a short piece
 * of the file itself. Only ever called with items from [AgentMedia], so never Private Space or hidden albums.
 */
object AgentVideo {
    /** One frame on the sheet: its number (from 1) and where in the video it is. */
    class Frame(val number: Int, val atMs: Long)

    class Sheet(val jpeg: ByteArray, val frames: List<Frame>, val durationMs: Long, val exact: Boolean)

    /** Formats a time in a video: "0:07", "1:02:03", or "0:07.5" for short videos. */
    fun clock(ms: Long, tenths: Boolean = false): String {
        val totalTenths = ms / 100
        val s = totalTenths / 10
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        val base = if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
        return if (tenths) "$base.${totalTenths % 10}" else base
    }

    /** The times of [count] frames spread evenly over [fromMs, toMs), each in the middle of its slice. */
    fun frameTimes(fromMs: Long, toMs: Long, count: Int): List<Long> {
        val span = (toMs - fromMs).coerceAtLeast(1)
        return (0 until count).map { i -> fromMs + (span * (2 * i + 1)) / (2L * count) }
    }

    /** Columns for a sheet of [count] frames: 2x2 for 4, two rows otherwise. */
    fun columns(count: Int): Int = if (count <= 4) 2 else ceil(count / 2.0).toInt()

    /**
     * A JPEG contact sheet of [count] frames spread over [fromMs]..[toMs] (the whole video by default), each tile at
     * most [tileSide] px on its longest side and labelled with its number and time. Kept under [maxBytes].
     * Frames are exact while there is time ([budgetMs]); after that the nearest key frame is used and [Sheet.exact]
     * is false.
     */
    fun sheet(
        context: Context,
        item: AgentItem,
        count: Int,
        fromMs: Long?,
        toMs: Long?,
        tileSide: Int,
        maxBytes: Int,
        budgetMs: Long,
    ): Sheet {
        val started = System.currentTimeMillis()
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(context, item.uri)
            val duration = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?.takeIf { it > 0 } ?: item.durationMs
            require(duration > 0) { "Lumora can't tell how long this video is, so it can't pick frames." }
            val from = (fromMs ?: 0L).coerceIn(0L, duration - 1)
            val to = (toMs ?: duration).coerceIn(from + 1, duration)
            val times = frameTimes(from, to, count)

            var exact = true
            val bitmaps = times.map { t ->
                val late = System.currentTimeMillis() - started > budgetMs
                if (late) exact = false
                val option = if (late) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST
                frameAt(r, t * 1000, option, tileSide)
            }
            val first = bitmaps.firstOrNull { it != null }
                ?: throw IllegalStateException("Android couldn't read frames from this video.")

            val scale = tileSide.toFloat() / maxOf(first.width, first.height)
            val tileW = (first.width * scale).roundToInt().coerceAtLeast(1)
            val tileH = (first.height * scale).roundToInt().coerceAtLeast(1)
            val cols = columns(count)
            val rows = ceil(count / cols.toDouble()).toInt()
            val gap = 4
            val sheet = Bitmap.createBitmap(cols * tileW + (cols + 1) * gap, rows * tileH + (rows + 1) * gap, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(sheet)
            canvas.drawColor(Color.BLACK)
            val tenths = (to - from) < 20_000
            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (tileSide / 14f).coerceIn(14f, 30f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 0, 0, 0) }
            val missing = Paint().apply { color = Color.DKGRAY }
            bitmaps.forEachIndexed { i, b ->
                val x = gap + (i % cols) * (tileW + gap)
                val y = gap + (i / cols) * (tileH + gap)
                val cell = RectF(x.toFloat(), y.toFloat(), (x + tileW).toFloat(), (y + tileH).toFloat())
                if (b == null) {
                    canvas.drawRect(cell, missing)
                } else {
                    // Fit the frame inside its tile, keeping its shape.
                    val f = minOf(tileW.toFloat() / b.width, tileH.toFloat() / b.height)
                    val w = b.width * f
                    val h = b.height * f
                    val dst = RectF(cell.centerX() - w / 2, cell.centerY() - h / 2, cell.centerX() + w / 2, cell.centerY() + h / 2)
                    canvas.drawBitmap(b, null, dst, null)
                }
                val label = "${i + 1}  ${clock(times[i], tenths)}"
                val pad = text.textSize / 3
                val tw = text.measureText(label)
                val box = RectF(x + pad, y + pad, x + pad + tw + 2 * pad, y + pad + text.textSize + 1.4f * pad)
                canvas.drawRoundRect(box, pad, pad, pill)
                canvas.drawText(label, box.left + pad, box.bottom - pad * 0.9f - text.descent() / 2, text)
            }
            bitmaps.forEach { it?.recycle() }

            var quality = 82
            var bytes: ByteArray
            do {
                bytes = ByteArrayOutputStream().use { out ->
                    sheet.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    out.toByteArray()
                }
                quality -= 8
            } while (bytes.size > maxBytes && quality >= 34)
            sheet.recycle()
            if (bytes.size > maxBytes) throw IllegalStateException("The frame sheet came out too large; ask for fewer frames or size small.")
            return Sheet(bytes, times.mapIndexed { i, t -> Frame(i + 1, t) }, duration, exact)
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }

    private fun frameAt(r: MediaMetadataRetriever, timeUs: Long, option: Int, side: Int): Bitmap? = try {
        if (Build.VERSION.SDK_INT >= 27) {
            r.getScaledFrameAtTime(timeUs, option, side, side)
        } else {
            r.getFrameAtTime(timeUs, option)?.let { b ->
                val f = side.toFloat() / maxOf(b.width, b.height)
                if (f >= 1f) b else Bitmap.createScaledBitmap(b, (b.width * f).toInt().coerceAtLeast(1), (b.height * f).toInt().coerceAtLeast(1), true)
                    .also { if (it !== b) b.recycle() }
            }
        }
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------------------------------------ Clip

    class Clip(val bytes: ByteArray, val startMs: Long, val lengthMs: Long, val withSound: Boolean, val toTheEnd: Boolean)

    class Audio(val bytes: ByteArray, val startMs: Long, val lengthMs: Long, val toTheEnd: Boolean, val mimeType: String)

    /**
     * The video's sound track alone, from [fromMs] (to [toMs] if given), copied without re-encoding into an MP4 audio
     * file (.m4a for AAC), at most [maxBytes]. Null when the video has no sound.
     */
    fun audio(context: Context, item: AgentItem, fromMs: Long, toMs: Long?, maxBytes: Int): Audio? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, item.uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: return null
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            require(mime == MediaFormat.MIMETYPE_AUDIO_AAC || mime == MediaFormat.MIMETYPE_AUDIO_AMR_NB ||
                mime == MediaFormat.MIMETYPE_AUDIO_AMR_WB || (Build.VERSION.SDK_INT >= 29 && mime == MediaFormat.MIMETYPE_AUDIO_OPUS)) {
                "This video's sound is $mime, which Lumora can't copy into an audio file without converting it."
            }
            val budget = maxBytes - 8_000 - maxBytes / 50
            val buffer = ByteBuffer.allocate(maxInput(format))
            extractor.selectTrack(track)
            extractor.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val samples = ArrayList<Sample>()
            var used = 0L
            var startUs = -1L
            var endUs = 0L
            var reachedEnd = false
            val stopUs = toMs?.let { it * 1000 }
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) {
                    reachedEnd = true
                    break
                }
                val t = extractor.sampleTime
                if (t < fromMs * 1000 - 50_000) {
                    extractor.advance()
                    continue
                }
                if (startUs < 0) startUs = t
                if ((stopUs != null && t >= stopUs) || used + size > budget) {
                    endUs = t
                    break
                }
                val data = ByteArray(size)
                buffer.position(0)
                buffer.limit(size)
                buffer.get(data, 0, size)
                samples += Sample(data, t, extractor.sampleFlags)
                used += size
                endUs = t
                extractor.advance()
            }
            if (samples.isEmpty()) return null
            if (endUs <= samples.last().timeUs) endUs = samples.last().timeUs + 23_000
            val out = File.createTempFile("agent-audio", ".m4a", context.cacheDir)
            try {
                val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    val at = muxer.addTrack(format)
                    muxer.start()
                    val info = MediaCodec.BufferInfo()
                    for (s in samples) {
                        info.set(0, s.data.size, (s.timeUs - startUs).coerceAtLeast(0), MediaCodec.BUFFER_FLAG_KEY_FRAME)
                        muxer.writeSampleData(at, ByteBuffer.wrap(s.data), info)
                    }
                    muxer.stop()
                } finally {
                    try { muxer.release() } catch (_: Exception) {}
                }
                return Audio(out.readBytes(), startUs / 1000, (endUs - startUs) / 1000, reachedEnd, "audio/mp4")
            } finally {
                out.delete()
            }
        } finally {
            extractor.release()
        }
    }

    private class Sample(val data: ByteArray, val timeUs: Long, val flags: Int)

    /**
     * A piece of [item]'s file that fits in [maxBytes]: samples copied as they are (no re-encoding) from the key frame
     * at or before [fromMs], into a new MP4. With [sound], the audio of the same span is included.
     */
    fun clip(context: Context, item: AgentItem, fromMs: Long, toMs: Long?, sound: Boolean, maxBytes: Int): Clip {
        var budget = maxBytes - 8_000 - maxBytes / 100 // room for the MP4's own boxes
        repeat(3) {
            val c = clipOnce(context, item, fromMs, toMs, sound, budget)
            if (c.bytes.size <= maxBytes) return c
            budget = (budget * 0.8).toInt()
        }
        throw IllegalStateException("Lumora couldn't make a piece of this video small enough.")
    }

    private fun clipOnce(context: Context, item: AgentItem, fromMs: Long, toMs: Long?, sound: Boolean, budget: Int): Clip {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, item.uri, null)
            var videoTrack = -1
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (videoTrack < 0 && mime.startsWith("video/")) videoTrack = i
                if (audioTrack < 0 && mime.startsWith("audio/")) audioTrack = i
            }
            require(videoTrack >= 0) { "This file has no video track Lumora can read." }
            val videoFormat = extractor.getTrackFormat(videoTrack)
            val audioFormat = if (sound && audioTrack >= 0) extractor.getTrackFormat(audioTrack) else null
            val audioBytesPerSec = (audioFormat?.takeIf { it.containsKey(MediaFormat.KEY_BIT_RATE) }
                ?.getInteger(MediaFormat.KEY_BIT_RATE) ?: if (audioFormat != null) 128_000 else 0) / 8

            val buffer = ByteBuffer.allocate(maxInput(videoFormat, audioFormat))

            // Video: from the key frame at or before the start, until the budget (with the audio's share) runs out.
            extractor.selectTrack(videoTrack)
            extractor.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val video = ArrayList<Sample>()
            var used = 0L
            var startUs = -1L
            var endUs = 0L
            var reachedEnd = false
            val stopUs = toMs?.let { it * 1000 }
            while (true) {
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) {
                    reachedEnd = true
                    break
                }
                val t = extractor.sampleTime
                if (startUs < 0) startUs = t
                if (stopUs != null && t >= stopUs && video.isNotEmpty()) {
                    endUs = t
                    break
                }
                val audioShare = audioBytesPerSec * (t - startUs) / 1_000_000
                if (used + size + audioShare > budget) {
                    endUs = t
                    break
                }
                val data = ByteArray(size)
                buffer.position(0)
                buffer.limit(size)
                buffer.get(data, 0, size)
                video += Sample(data, t, extractor.sampleFlags)
                used += size
                endUs = t
                extractor.advance()
            }
            if (video.isEmpty()) {
                throw IllegalStateException(
                    "One frame of this video is already bigger than ${budget / 1000} KB, so no piece of it fits. " +
                        "Smaller videos, like ones saved from WhatsApp, work better.",
                )
            }
            if (endUs <= video.last().timeUs) endUs = video.last().timeUs + 33_000
            extractor.unselectTrack(videoTrack)

            val audio = ArrayList<Sample>()
            if (audioFormat != null) {
                extractor.selectTrack(audioTrack)
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                while (true) {
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    val t = extractor.sampleTime
                    if (t >= endUs) break
                    if (t >= startUs) {
                        val data = ByteArray(size)
                        buffer.position(0)
                        buffer.limit(size)
                        buffer.get(data, 0, size)
                        audio += Sample(data, t, extractor.sampleFlags)
                    }
                    extractor.advance()
                }
            }

            val out = File.createTempFile("agent-clip", ".mp4", context.cacheDir)
            try {
                val muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    rotation(context, item, videoFormat)?.let { muxer.setOrientationHint(it) }
                    val vt = muxer.addTrack(videoFormat)
                    val at = if (audio.isNotEmpty()) muxer.addTrack(audioFormat!!) else -1
                    muxer.start()
                    val info = MediaCodec.BufferInfo()
                    fun write(track: Int, s: Sample) {
                        val flags = if (s.flags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        info.set(0, s.data.size, (s.timeUs - startUs).coerceAtLeast(0), flags)
                        muxer.writeSampleData(track, ByteBuffer.wrap(s.data), info)
                    }
                    // Interleave the two tracks by time, but keep each track in the order it was read: video comes in
                    // decoding order, which isn't always time order.
                    var a = 0
                    for (s in video) {
                        while (a < audio.size && audio[a].timeUs <= s.timeUs) write(at, audio[a++])
                        write(vt, s)
                    }
                    while (a < audio.size) write(at, audio[a++])
                    muxer.stop()
                } finally {
                    try { muxer.release() } catch (_: Exception) {}
                }
                return Clip(out.readBytes(), startUs / 1000, (endUs - startUs) / 1000, audio.isNotEmpty(), reachedEnd)
            } finally {
                out.delete()
            }
        } finally {
            extractor.release()
        }
    }

    private fun maxInput(vararg formats: MediaFormat?): Int {
        var size = 2 * 1024 * 1024
        for (f in formats) {
            if (f != null && f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) size = maxOf(size, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
        }
        return size
    }

    private fun rotation(context: Context, item: AgentItem, format: MediaFormat): Int? {
        if (Build.VERSION.SDK_INT >= 23 && format.containsKey(MediaFormat.KEY_ROTATION)) return format.getInteger(MediaFormat.KEY_ROTATION)
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, item.uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()
        } catch (_: Exception) {
            null
        } finally {
            try { r.release() } catch (_: Exception) {}
        }
    }
}
