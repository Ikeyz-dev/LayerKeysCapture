package com.innocent.layerkeyscapture

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Mixes the PCM files, encodes AAC, muxes with the camera video, saves to Movies/LayerKeys. */
object PostProcessor {
    private const val SR = AudioCaptureService.SAMPLE_RATE

    fun run(
        ctx: Context, video: File, playback: File, mic: File?,
        userOffsetMs: Int, videoStartNs: Long, audioStartNs: Long
    ) {
        val r = MediaMetadataRetriever()
        r.setDataSource(video.path)
        val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        r.release()

        // Positive delay = audio starts later than video; negative = trim the start of the audio.
        val delayUs = (audioStartNs - videoStartNs) / 1000L + userOffsetMs * 1000L
        val m4a = File(ctx.cacheDir, "audio.m4a").also { it.delete() }
        val finalFile = File(ctx.cacheDir, "final.mp4").also { it.delete() }

        val src = PcmSource(playback, mic, delayUs)
        try {
            encodeAudio(src, m4a, durMs * SR / 1000L)
        } finally {
            src.close()
        }
        mux(video, m4a, finalFile, rotation)
        save(ctx, finalFile)
        m4a.delete(); finalFile.delete()
    }

    private class PcmSource(playback: File, mic: File?, delayUs: Long) {
        private val pIn: InputStream = BufferedInputStream(FileInputStream(playback), 1 shl 16)
        private val mIn: InputStream? =
            if (mic != null && mic.exists()) BufferedInputStream(FileInputStream(mic), 1 shl 16) else null
        private var padFrames = if (delayUs > 0) delayUs * SR / 1_000_000L else 0L
        private var micBuf = ByteArray(8192)

        init {
            if (delayUs < 0) {
                val frames = (-delayUs) * SR / 1_000_000L
                skip(pIn, frames * 4)
                mIn?.let { skip(it, frames * 2) }
            }
        }

        private fun skip(s: InputStream, n: Long) {
            var left = n
            while (left > 0) {
                val k = s.skip(left)
                if (k <= 0) break
                left -= k
            }
        }

        private fun readFully(s: InputStream, b: ByteArray, len: Int): Int {
            var t = 0
            while (t < len) {
                val k = s.read(b, t, len - t)
                if (k <= 0) break
                t += k
            }
            return t
        }

        private fun s16(b: ByteArray, i: Int): Int =
            ((b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)).toShort().toInt()

        fun read(out: ByteArray, wanted: Int): Int {
            val len = wanted and 3.inv()
            if (len < 4) return -1
            if (padFrames > 0) {
                val f = minOf(padFrames, (len / 4).toLong()).toInt()
                java.util.Arrays.fill(out, 0, f * 4, 0)
                padFrames -= f
                return f * 4
            }
            var n = readFully(pIn, out, len)
            n = n and 3.inv()
            if (n <= 0) return -1
            val mic = mIn
            if (mic != null) {
                if (micBuf.size < n / 2) micBuf = ByteArray(n / 2)
                val m = readFully(mic, micBuf, n / 2)
                for (i in 0 until n / 4) {
                    if (i * 2 + 1 >= m) break
                    val ms = s16(micBuf, i * 2)
                    val l = (s16(out, i * 4) + ms).coerceIn(-32768, 32767)
                    val rr = (s16(out, i * 4 + 2) + ms).coerceIn(-32768, 32767)
                    out[i * 4] = (l and 0xFF).toByte()
                    out[i * 4 + 1] = ((l shr 8) and 0xFF).toByte()
                    out[i * 4 + 2] = (rr and 0xFF).toByte()
                    out[i * 4 + 3] = ((rr shr 8) and 0xFF).toByte()
                }
            }
            return n
        }

        fun close() {
            try { pIn.close() } catch (_: Exception) {}
            try { mIn?.close() } catch (_: Exception) {}
        }
    }

    private fun encodeAudio(src: PcmSource, outFile: File, maxFrames: Long) {
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SR, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val info = MediaCodec.BufferInfo()
        val tmp = ByteArray(8192)
        var track = -1
        var started = false
        var inDone = false
        var outDone = false
        var frames = 0L
        try {
            while (!outDone) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        buf.clear()
                        val pts = frames * 1_000_000L / SR
                        val left = ((maxFrames - frames) * 4).coerceAtLeast(0L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        val want = minOf(tmp.size, buf.remaining(), left)
                        val n = if (want >= 4) src.read(tmp, want) else -1
                        if (n <= 0) {
                            codec.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            buf.put(tmp, 0, n)
                            codec.queueInputBuffer(ii, 0, n, pts, 0)
                            frames += n / 4
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 10_000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    started = true
                } else if (oi >= 0) {
                    val ob = codec.getOutputBuffer(oi)!!
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    if (info.size > 0 && started) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        muxer.writeSampleData(track, ob, info)
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            try { if (started) muxer.stop() } catch (_: Exception) {}
            muxer.release()
            if (!started) outFile.delete()
        }
    }

    private fun findTrack(ex: MediaExtractor, prefix: String): Int {
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }

    private fun mux(video: File, audio: File, out: File, rotation: Int) {
        val vEx = MediaExtractor().apply { setDataSource(video.path) }
        val vTrack = findTrack(vEx, "video/")
        require(vTrack >= 0) { "No video track" }
        vEx.selectTrack(vTrack)

        var aEx: MediaExtractor? = null
        var aTrack = -1
        if (audio.exists() && audio.length() > 0) {
            aEx = MediaExtractor().apply { setDataSource(audio.path) }
            aTrack = findTrack(aEx, "audio/")
            if (aTrack >= 0) aEx.selectTrack(aTrack)
        }

        val muxer = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setOrientationHint(rotation)
        val vi = muxer.addTrack(vEx.getTrackFormat(vTrack))
        val ai = if (aEx != null && aTrack >= 0) muxer.addTrack(aEx.getTrackFormat(aTrack)) else -1
        muxer.start()
        copy(vEx, muxer, vi)
        if (aEx != null && ai >= 0) copy(aEx, muxer, ai)
        muxer.stop()
        muxer.release()
        vEx.release()
        aEx?.release()
    }

    private fun copy(ex: MediaExtractor, muxer: MediaMuxer, track: Int) {
        val buf = ByteBuffer.allocate(4 shl 20)
        val info = MediaCodec.BufferInfo()
        while (true) {
            buf.clear()
            val size = ex.readSampleData(buf, 0)
            if (size < 0) break
            val flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            info.set(0, size, ex.sampleTime, flags)
            muxer.writeSampleData(track, buf, info)
            ex.advance()
        }
    }

    private fun save(ctx: Context, file: File) {
        val name = "LayerKeys_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/LayerKeys")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)!!
        resolver.openOutputStream(uri)!!.use { o ->
            FileInputStream(file).use { it.copyTo(o) }
        }
        cv.clear()
        cv.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(uri, cv, null, null)
    }
}
