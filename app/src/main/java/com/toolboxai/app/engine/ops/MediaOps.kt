package com.toolboxai.app.engine.ops

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.toolboxai.app.engine.Capability
import com.toolboxai.app.engine.FileIO
import com.toolboxai.app.engine.OpContext
import com.toolboxai.app.engine.OperationException
import com.toolboxai.app.engine.SupportLevel
import com.toolboxai.app.engine.Value
import com.toolboxai.app.engine.oFiles
import com.toolboxai.app.engine.oTable
import com.toolboxai.app.engine.op
import com.toolboxai.app.engine.pChoice
import com.toolboxai.app.engine.pFile
import com.toolboxai.app.engine.pFiles
import com.toolboxai.app.engine.pImages
import com.toolboxai.app.engine.pNum
import com.toolboxai.app.engine.pText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** AndroidX Media3 Transformer wrapper (hardware codecs; output is MP4/M4A). */
@OptIn(UnstableApi::class)
object Transcoder {
    data class Spec(
        val startMs: Long? = null, val endMs: Long? = null, val removeVideo: Boolean = false, val removeAudio: Boolean = false,
        val height: Int? = null, val videoBitrate: Int? = null, val videoMime: String? = MimeTypes.VIDEO_H264,
    )

    suspend fun run(ctx: OpContext, input: Uri, output: File, spec: Spec) = withContext(Dispatchers.Main) {
        val item = MediaItem.Builder().setUri(input).apply {
            if (spec.startMs != null || spec.endMs != null) setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder().apply {
                    spec.startMs?.let { setStartPositionMs(it) }; spec.endMs?.let { setEndPositionMs(it) }
                }.build())
        }.build()
        val effects = if (spec.height != null) Effects(emptyList(), listOf(Presentation.createForHeight(spec.height))) else Effects.EMPTY
        val edited = EditedMediaItem.Builder(item).setRemoveVideo(spec.removeVideo).setRemoveAudio(spec.removeAudio).setEffects(effects).build()
        val done = CompletableDeferred<Unit>()
        val builder = Transformer.Builder(ctx.app).setAudioMimeType(MimeTypes.AUDIO_AAC)
        if (!spec.removeVideo && spec.videoMime != null) builder.setVideoMimeType(spec.videoMime)
        spec.videoBitrate?.let { br ->
            builder.setEncoderFactory(DefaultEncoderFactory.Builder(ctx.app)
                .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(br).build()).build())
        }
        val t = builder.addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) { done.complete(Unit) }
            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                done.completeExceptionally(OperationException("Media processing failed: ${exportException.errorCodeName}", exportException))
            }
        }).build()
        t.start(edited, output.absolutePath)
        val holder = ProgressHolder()
        try {
            while (!done.isCompleted) {
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) ctx.progress(holder.progress / 100f)
                delay(300)
            }
            done.await()
        } catch (e: CancellationException) {
            t.cancel(); output.delete(); throw e
        }
    }
}

/** MediaCodec-based audio decoding to 16-bit PCM, WAV writing and AAC/Opus encoding. */
object AudioCodec {
    data class Pcm(val file: File, val sampleRate: Int, val channels: Int)

    fun decodeToPcm(ctx: Context, uri: Uri, out: File, onProgress: (Float) -> Unit = {}): Pcm {
        val ex = MediaExtractor(); ex.setDataSource(ctx, uri, null)
        val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?: run { ex.release(); throw OperationException("No audio track found") }
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val duration = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0); codec.start()
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val info = MediaCodec.BufferInfo(); var inEos = false; var outEos = false
        out.outputStream().buffered().use { os ->
            while (!outEos) {
                if (!inEos) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                        else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> codec.outputFormat.let { rate = it.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = it.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }
                    o >= 0 -> {
                        val buf = codec.getOutputBuffer(o)!!; val bytes = ByteArray(info.size); buf.position(info.offset); buf.get(bytes); os.write(bytes)
                        if (duration > 0) onProgress((info.presentationTimeUs.toFloat() / duration).coerceIn(0f, 1f))
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
                    }
                }
            }
        }
        codec.stop(); codec.release(); ex.release()
        return Pcm(out, rate, ch)
    }

    fun writeWav(pcm: Pcm, out: File, gain: Double = 1.0) {
        val dataLen = pcm.file.length()
        RandomAccessFile(out, "rw").use { raf ->
            raf.setLength(0)
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt((36 + dataLen).toInt()).put("WAVE".toByteArray()).put("fmt ".toByteArray()).putInt(16).putShort(1)
                .putShort(pcm.channels.toShort()).putInt(pcm.sampleRate).putInt(pcm.sampleRate * pcm.channels * 2).putShort((pcm.channels * 2).toShort()).putShort(16)
                .put("data".toByteArray()).putInt(dataLen.toInt())
            raf.write(h.array())
            pcm.file.inputStream().buffered().use { s ->
                val b = ByteArray(1 shl 16)
                while (true) {
                    val n = s.read(b); if (n < 0) break
                    if (gain != 1.0) applyGain(b, n, gain)
                    raf.write(b, 0, n)
                }
            }
        }
    }

    fun peak(pcm: Pcm): Int {
        var peak = 0
        pcm.file.inputStream().buffered().use { s ->
            val b = ByteArray(1 shl 16)
            while (true) { val n = s.read(b); if (n < 0) break; var i = 0; while (i + 1 < n) { val v = abs(((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)).toShort().toInt()); if (v > peak) peak = v; i += 2 } }
        }
        return peak
    }

    private fun applyGain(b: ByteArray, n: Int, gain: Double) {
        var i = 0
        while (i + 1 < n) {
            val v = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xff)).toShort().toInt()
            val s = (v * gain).toInt().coerceIn(-32768, 32767)
            b[i] = (s and 0xff).toByte(); b[i + 1] = (s shr 8).toByte(); i += 2
        }
    }

    /** Encode PCM to AAC (.m4a) or Opus (.ogg, Android 10+). */
    fun encode(pcm: Pcm, out: File, mime: String, bitrate: Int, gain: Double = 1.0, onProgress: (Float) -> Unit = {}) {
        val (muxFmt, rate) = when (mime) {
            MediaFormat.MIMETYPE_AUDIO_OPUS -> {
                if (Build.VERSION.SDK_INT < 29) throw OperationException("Opus/OGG encoding needs Android 10 or newer")
                MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG to 48000
            }
            else -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4 to pcm.sampleRate
        }
        if (rate != pcm.sampleRate) throw OperationException("Opus requires 48 kHz input; this file is ${pcm.sampleRate} Hz. Convert to AAC instead.")
        val fmt = MediaFormat.createAudioFormat(mime, rate, pcm.channels).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 16)
        }
        val codec = MediaCodec.createEncoderByType(mime); codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); codec.start()
        val muxer = MediaMuxer(out.absolutePath, muxFmt); var trackIdx = -1; var started = false
        val total = pcm.file.length().coerceAtLeast(1); var read = 0L; var pts = 0L
        val bytesPerSec = pcm.sampleRate * pcm.channels * 2
        val info = MediaCodec.BufferInfo(); var inEos = false; var outEos = false
        pcm.file.inputStream().buffered().use { s ->
            while (!outEos) {
                if (!inEos) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!; buf.clear()
                        val chunk = ByteArray(minOf(buf.capacity(), 8192)); val n = s.read(chunk)
                        if (n <= 0) { codec.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true }
                        else { if (gain != 1.0) applyGain(chunk, n, gain); buf.put(chunk, 0, n); codec.queueInputBuffer(i, 0, n, pts, 0); read += n; pts = read * 1_000_000L / bytesPerSec; onProgress(read.toFloat() / total) }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { trackIdx = muxer.addTrack(codec.outputFormat); muxer.start(); started = true }
                    o >= 0 -> {
                        val buf = codec.getOutputBuffer(o)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && started) muxer.writeSampleData(trackIdx, buf, info)
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
                    }
                }
            }
        }
        codec.stop(); codec.release(); if (started) muxer.stop(); muxer.release()
    }
}

/** Minimal ID3v2.3 writer for MP3 title/artist/album/year/track/genre and front-cover art. */
object Id3 {
    fun write(src: ByteArray, tags: Map<String, String>, cover: ByteArray?, coverMime: String = "image/jpeg"): ByteArray {
        val audio = stripId3(src)
        val frames = java.io.ByteArrayOutputStream()
        fun frame(id: String, body: ByteArray) { frames.write(id.toByteArray()); frames.write(ByteBuffer.allocate(4).putInt(body.size).array()); frames.write(byteArrayOf(0, 0)); frames.write(body) }
        tags.filterValues { it.isNotBlank() }.forEach { (id, v) -> frame(id, byteArrayOf(1) + "\uFEFF$v".toByteArray(Charsets.UTF_16LE)) }
        if (cover != null) frame("APIC", byteArrayOf(0) + coverMime.toByteArray() + byteArrayOf(0, 3, 0) + cover)
        val body = frames.toByteArray()
        val size = body.size
        val syncsafe = byteArrayOf(((size shr 21) and 0x7f).toByte(), ((size shr 14) and 0x7f).toByte(), ((size shr 7) and 0x7f).toByte(), (size and 0x7f).toByte())
        return "ID3".toByteArray() + byteArrayOf(3, 0, 0) + syncsafe + body + audio
    }

    fun stripId3(b: ByteArray): ByteArray {
        if (b.size < 10 || b[0] != 'I'.code.toByte() || b[1] != 'D'.code.toByte() || b[2] != '3'.code.toByte()) return b
        val size = ((b[6].toInt() and 0x7f) shl 21) or ((b[7].toInt() and 0x7f) shl 14) or ((b[8].toInt() and 0x7f) shl 7) or (b[9].toInt() and 0x7f)
        val footer = if (b[5].toInt() and 0x10 != 0) 10 else 0
        return b.copyOfRange((10 + size + footer).coerceAtMost(b.size), b.size)
    }
}

private fun parseClock(s: String): Long? {
    if (s.isBlank()) return null
    val parts = s.trim().split(':').map { it.toDoubleOrNull() ?: throw OperationException("Times look like 1:23 or 0:01:23.5") }
    val sec = parts.fold(0.0) { acc, v -> acc * 60 + v }
    return (sec * 1000).toLong()
}

private suspend fun OpContext.mediaBatch(files: List<Uri>, block: suspend (Uri, String, Int) -> Uri): Value.Files {
    require(Capability.READ_FILES)
    if (files.isEmpty()) throw OperationException("Select at least one file")
    if (files.size > limits.maxFiles) throw OperationException("At most ${limits.maxFiles} files per run")
    return Value.Files(files.mapIndexed { i, u ->
        val info = FileIO.info(app, u)
        if (info.size > limits.maxFileBytes) throw OperationException("${info.name} is larger than the size limit")
        block(u, FileIO.baseName(info.name), i)
    })
}

@OptIn(UnstableApi::class)
object MediaOps {
    private const val SOURCE_NOTE = "Works on files you select from your device. It does not download from streaming services or bypass DRM."

    val all = listOf(
        op("video.convert", "Convert video", "Media", "Re-encode to MP4 (H.264/H.265 + AAC). $SOURCE_NOTE",
            listOf(pFiles("files", "Videos", listOf("video/")), pChoice("codec", listOf("H.264", "H.265 (smaller, newer devices)"), "Video codec")),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true,
            support = SupportLevel.PARTIAL, supportNote = "Output is MP4 only. MKV/WEBM/MOV inputs are supported when the device has the decoder.") { a ->
            mapOf("files" to mediaBatch(a.files("files")) { u, base, _ ->
                val f = outputs.file("$base.mp4")
                Transcoder.run(this, u, f, Transcoder.Spec(videoMime = if (a.text("codec").startsWith("H.265")) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264))
                outputs.uriOf(f)
            })
        },
        op("video.compress", "Compress video", "Media", "Lower resolution and bitrate. $SOURCE_NOTE",
            listOf(pFiles("files", "Videos", listOf("video/")), pChoice("resolution", listOf("720", "480", "1080", "360", "keep"), "Height (p)"),
                pChoice("quality", listOf("balanced", "small", "high"), "Quality")),
            listOf(oFiles(), oTable("report", "Report")), setOf(Capability.READ_FILES), heavy = true) { a ->
            val rows = mutableListOf<List<String>>()
            val files = mediaBatch(a.files("files")) { u, base, _ ->
                val h = a.text("resolution").toIntOrNull()
                val br = when (a.text("quality")) { "small" -> 1_000_000; "high" -> 5_000_000; else -> 2_500_000 } * (h ?: 720) / 720
                val f = outputs.file("${base}_compressed.mp4")
                Transcoder.run(this, u, f, Transcoder.Spec(height = h, videoBitrate = br))
                rows += listOf(base, "${FileIO.info(app, u).size / 1_048_576} MB", "${f.length() / 1_048_576} MB")
                outputs.uriOf(f)
            }
            mapOf("files" to files, "report" to Value.Table(listOf("File", "Before", "After"), rows))
        },
        op("video.resize", "Change video resolution", "Media", "Scale video to a target height",
            listOf(pFiles("files", "Videos", listOf("video/")), pChoice("height", listOf("1080", "720", "480", "360", "240"), "Height (p)")),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            mapOf("files" to mediaBatch(a.files("files")) { u, base, _ ->
                val f = outputs.file("${base}_${a.text("height")}p.mp4"); Transcoder.run(this, u, f, Transcoder.Spec(height = a.int("height"))); outputs.uriOf(f)
            })
        },
        op("video.trim", "Trim video", "Media", "Keep the part between two times (m:ss)",
            listOf(pFile("file", "Video", listOf("video/")), pText("start", "Start (m:ss)", default = "0:00"), pText("end", "End (m:ss, blank = to end)", required = false)),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            mapOf("files" to mediaBatch(listOf(a.file("file"))) { u, base, _ ->
                val f = outputs.file("${base}_trimmed.mp4"); Transcoder.run(this, u, f, Transcoder.Spec(startMs = parseClock(a.text("start")), endMs = parseClock(a.text("end")))); outputs.uriOf(f)
            })
        },
        op("media.extract_audio", "Extract audio", "Media", "Save the audio track of a local video as AAC (.m4a). $SOURCE_NOTE",
            listOf(pFiles("files", "Videos", listOf("video/"))), listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            mapOf("files" to mediaBatch(a.files("files")) { u, base, _ -> val f = outputs.file("$base.m4a"); Transcoder.run(this, u, f, Transcoder.Spec(removeVideo = true)); outputs.uriOf(f) })
        },
        op("audio.convert", "Convert audio", "Media", "Convert to WAV, AAC (.m4a) or Opus (.ogg). MP3/FLAC input is supported; MP3/FLAC output is not yet.",
            listOf(pFiles("files", "Audio files", listOf("audio/", "video/")), pChoice("format", listOf("m4a (AAC)", "wav", "ogg (Opus)"), "Format"),
                pChoice("bitrate", listOf("192", "128", "256", "96", "320"), "Bitrate (kbps)")),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true,
            support = SupportLevel.PARTIAL, supportNote = "Android has no built-in MP3 encoder and no licence-compatible maintained one is bundled; FLAC encoding is planned.") { a ->
            mapOf("files" to mediaBatch(a.files("files")) { u, base, _ ->
                val pcm = AudioCodec.decodeToPcm(app, u, File(outputs.dir, ".tmp_${System.nanoTime()}.pcm")) { progress(it * 0.5f) }
                try {
                    when {
                        a.text("format") == "wav" -> outputs.file("$base.wav").also { AudioCodec.writeWav(pcm, it) }
                        a.text("format").startsWith("ogg") -> outputs.file("$base.ogg").also { AudioCodec.encode(pcm, it, MediaFormat.MIMETYPE_AUDIO_OPUS, a.int("bitrate") * 1000) { p -> progress(0.5f + p / 2) } }
                        else -> outputs.file("$base.m4a").also { AudioCodec.encode(pcm, it, MediaFormat.MIMETYPE_AUDIO_AAC, a.int("bitrate") * 1000) { p -> progress(0.5f + p / 2) } }
                    }.let { outputs.uriOf(it) }
                } finally { pcm.file.delete() }
            })
        },
        op("audio.trim", "Trim audio", "Media", "Cut a section of an audio file (saved as .m4a)",
            listOf(pFile("file", "Audio", listOf("audio/")), pText("start", "Start (m:ss)", default = "0:00"), pText("end", "End (m:ss)", required = false)),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            mapOf("files" to mediaBatch(listOf(a.file("file"))) { u, base, _ ->
                val f = outputs.file("${base}_trimmed.m4a"); Transcoder.run(this, u, f, Transcoder.Spec(startMs = parseClock(a.text("start")), endMs = parseClock(a.text("end")), removeVideo = true)); outputs.uriOf(f)
            })
        },
        op("audio.normalize", "Normalize volume", "Media", "Peak-normalise so the loudest sample reaches the target level",
            listOf(pFiles("files", "Audio files", listOf("audio/")), pNum("target", "Target peak (dBFS)", default = "-1", min = -20.0, max = 0.0), pChoice("format", listOf("m4a (AAC)", "wav"), "Output")),
            listOf(oFiles(), oTable("report", "Gain applied")), setOf(Capability.READ_FILES), heavy = true,
            support = SupportLevel.PARTIAL, supportNote = "Peak normalisation, not perceived loudness (LUFS).") { a ->
            val rows = mutableListOf<List<String>>()
            val files = mediaBatch(a.files("files")) { u, base, _ ->
                val pcm = AudioCodec.decodeToPcm(app, u, File(outputs.dir, ".tmp_${System.nanoTime()}.pcm")) { progress(it * 0.4f) }
                try {
                    val peak = AudioCodec.peak(pcm).coerceAtLeast(1)
                    val gain = 32767 * Math.pow(10.0, a.num("target") / 20) / peak
                    rows += listOf(base, "%+.1f dB".format(20 * Math.log10(gain)))
                    if (a.text("format") == "wav") outputs.file("${base}_normalized.wav").also { AudioCodec.writeWav(pcm, it, gain) }.let { outputs.uriOf(it) }
                    else outputs.file("${base}_normalized.m4a").also { AudioCodec.encode(pcm, it, MediaFormat.MIMETYPE_AUDIO_AAC, 192_000, gain) { p -> progress(0.4f + p * 0.6f) } }.let { outputs.uriOf(it) }
                } finally { pcm.file.delete() }
            }
            mapOf("files" to files, "report" to Value.Table(listOf("File", "Gain"), rows))
        },
        op("media.metadata", "Media information", "Media", "Duration, codec, resolution, bitrate and tags",
            listOf(pFile("file", "Audio or video")), listOf(oTable()), setOf(Capability.READ_FILES)) { a ->
            require(Capability.READ_FILES)
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(app, a.file("file"))
                val keys = listOf(
                    "Duration" to MediaMetadataRetriever.METADATA_KEY_DURATION, "MIME type" to MediaMetadataRetriever.METADATA_KEY_MIMETYPE,
                    "Bitrate" to MediaMetadataRetriever.METADATA_KEY_BITRATE, "Width" to MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH,
                    "Height" to MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "Rotation" to MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION,
                    "Title" to MediaMetadataRetriever.METADATA_KEY_TITLE, "Artist" to MediaMetadataRetriever.METADATA_KEY_ARTIST,
                    "Album" to MediaMetadataRetriever.METADATA_KEY_ALBUM, "Year" to MediaMetadataRetriever.METADATA_KEY_YEAR,
                    "Genre" to MediaMetadataRetriever.METADATA_KEY_GENRE, "Track" to MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER,
                    "Date" to MediaMetadataRetriever.METADATA_KEY_DATE, "Location" to MediaMetadataRetriever.METADATA_KEY_LOCATION)
                val rows = keys.mapNotNull { (label, k) -> r.extractMetadata(k)?.let { v ->
                    listOf(label, when (label) { "Duration" -> v.toLongOrNull()?.let { ms -> "%d:%02d.%d".format(ms / 60000, ms / 1000 % 60, ms / 100 % 10) } ?: v; "Bitrate" -> "${(v.toLongOrNull() ?: 0) / 1000} kbps"; else -> v })
                } } + listOf(listOf("Size", "${FileIO.info(app, a.file("file")).size / 1024} KB"), listOf("Embedded artwork", if (r.embeddedPicture != null) "yes" else "no"))
                mapOf("table" to Value.Table(listOf("Property", "Value"), rows))
            } finally { r.release() }
        },
        op("video.thumbnail", "Video thumbnails", "Media", "Grab frames at evenly spaced times",
            listOf(pFile("file", "Video", listOf("video/")), pNum("count", "Number of frames", default = "4", min = 1.0, max = 30.0), pNum("width", "Width (px)", default = "640", min = 64.0, max = 3840.0)),
            listOf(oFiles()), setOf(Capability.READ_FILES), heavy = true) { a ->
            require(Capability.READ_FILES)
            val r = MediaMetadataRetriever(); val out = mutableListOf<Uri>()
            try {
                r.setDataSource(app, a.file("file"))
                val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                val n = a.int("count"); val base = FileIO.baseName(FileIO.info(app, a.file("file")).name)
                for (i in 0 until n) {
                    val tUs = dur * 1000 * (i + 1) / (n + 1)
                    val frame = r.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                    val w = a.int("width"); val scaled = Bitmap.createScaledBitmap(frame, w, (w.toLong() * frame.height / frame.width).toInt().coerceAtLeast(1), true)
                    out += ImageIO.save(this, scaled, "${base}_${tUs / 1_000_000}s", "jpg", 88)
                    progress((i + 1f) / n)
                }
            } finally { r.release() }
            mapOf("files" to Value.Files(out))
        },
        op("audio.edit_tags", "Edit MP3 tags & artwork", "Media", "Write title, artist, album, year, track, genre and cover art (ID3v2.3) to a copy of an MP3",
            listOf(pFile("file", "MP3 file", listOf("audio/mpeg")), pText("title", "Title", required = false), pText("artist", "Artist", required = false),
                pText("album", "Album", required = false), pText("year", "Year", required = false), pText("track", "Track", required = false),
                pText("genre", "Genre", required = false), pImages("cover", "Cover image (optional)").copy(required = false)),
            listOf(oFiles()), setOf(Capability.READ_FILES),
            support = SupportLevel.PARTIAL, supportNote = "MP3 only. Replaces existing ID3v2 tags; M4A/FLAC/OGG tag editing is planned.") { a ->
            require(Capability.READ_FILES)
            val u = a.file("file"); val info = FileIO.info(app, u)
            if (FileIO.extension(info.name) != "mp3") throw OperationException("Tag editing currently supports MP3 files only")
            val bytes = FileIO.readBytes(app, u, limits.maxFileBytes)
            val cover = a.files("cover").firstOrNull()?.let { c ->
                val bmp = ImageIO.scaleToFit(ImageIO.decode(app, c, 1200), 1000, 1000)
                java.io.ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
            }
            val tagged = Id3.write(bytes, linkedMapOf("TIT2" to a.text("title"), "TPE1" to a.text("artist"), "TALB" to a.text("album"),
                "TYER" to a.text("year"), "TRCK" to a.text("track"), "TCON" to a.text("genre")), cover)
            mapOf("files" to Value.Files(listOf(outputs.write(info.name) { it.write(tagged) })))
        },
    )
}
