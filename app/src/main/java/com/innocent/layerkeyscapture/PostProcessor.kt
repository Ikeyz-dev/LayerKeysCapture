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
import java.io.BufferedOutputStream
import java.io.FileOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteOrder
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Mixes the PCM files, encodes AAC, muxes with the camera video, saves to Movies/LayerKeys. */
object PostProcessor {
    private const val SR = AudioCaptureService.SAMPLE_RATE

    fun run(
        ctx: Context, video: File, playback: File, mic: File?, wavMic: File?, mediaWav: Boolean,
        userOffsetMs: Int, videoStartNs: Long, audioStartNs: Long
    ): String {
        val r = MediaMetadataRetriever()
        r.setDataSource(video.path)
        val durMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        r.release()

        // Positive delay = audio starts later than video; negative = trim the start of the audio.
        val delayUs = (audioStartNs - videoStartNs) / 1000L + userOffsetMs * 1000L
        val m4a = File(ctx.cacheDir, "audio.m4a").also { it.delete() }
        val finalFile = File(ctx.cacheDir, "final.mp4").also { it.delete() }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val micRate = AudioCaptureService.micRate
        var mixMic = mic
        var resampled: File? = null
        if (mic != null && mic.exists() && micRate != SR) {
            resampled = File(ctx.cacheDir, "mic_44k.pcm").also { it.delete() }
            resampleMono(mic, resampled, micRate, SR)
            mixMic = resampled
        }
        val src = PcmSource(playback, mixMic, delayUs)
        try {
            encodeAudio(src, m4a, durMs * SR / 1000L)
        } finally {
            src.close()
        }
        mux(video, m4a, finalFile, rotation)
        save(ctx, finalFile, stamp)
        m4a.delete(); finalFile.delete(); resampled?.delete()

        var msg = ""
        if (wavMic != null) {
            msg += try {
                // Aligned to video frame 0 using the capture start delta only (no playback-delay tweak).
                saveWav(ctx, wavMic, stamp, (audioStartNs - videoStartNs) / 1000L, durMs, micRate, 1, "mic")
                " + raw mic WAV (" + AudioCaptureService.micInfo + ")"
            } catch (e: Exception) {
                " (mic WAV failed: ${e.message})"
            }
        }
        if (mediaWav) {
            msg += try {
                // Same alignment as the audio inside the video (includes the audio delay setting).
                saveWav(ctx, playback, stamp, delayUs, durMs, SR, 2, "media")
                " + media WAV"
            } catch (e: Exception) {
                " (media WAV failed: ${e.message})"
            }
        }
        return if (msg.isEmpty()) "" else "$msg in Music/LayerKeys"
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

    private fun save(ctx: Context, file: File, stamp: String) {
        val name = "LayerKeys_$stamp.mp4"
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

    /** Writes raw 16-bit PCM (mono or stereo) as a plain uncompressed WAV, trimmed/padded to match video start. */
    private fun saveWav(
        ctx: Context, pcm: File, stamp: String, delayUs: Long, durMs: Long, rate: Int, ch: Int, suffix: String
    ) {
        val bpf = 2 * ch  // bytes per frame
        val totalFrames = pcm.length() / bpf
        val padWanted = if (delayUs > 0) delayUs * rate / 1_000_000L else 0L
        val skipFrames = if (delayUs < 0) (-delayUs) * rate / 1_000_000L else 0L
        val avail = (totalFrames - skipFrames).coerceAtLeast(0L)
        var frames = padWanted + avail
        val maxFrames = durMs * rate / 1000L
        if (maxFrames > 0 && frames > maxFrames) frames = maxFrames
        val padOut = minOf(padWanted, frames)
        val micOut = frames - padOut
        require(frames > 0) { "empty recording" }
        val dataLen = frames * bpf

        val name = "LayerKeys_${stamp}_$suffix.wav"
        val cv = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/x-wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/LayerKeys")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cv)!!
        try {
            resolver.openOutputStream(uri)!!.use { o ->
                val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                h.put("RIFF".toByteArray()); h.putInt((36 + dataLen).toInt())
                h.put("WAVE".toByteArray()); h.put("fmt ".toByteArray())
                h.putInt(16); h.putShort(1); h.putShort(ch.toShort())   // PCM, channels
                h.putInt(rate); h.putInt(rate * bpf)                    // rate, byte rate
                h.putShort(bpf.toShort()); h.putShort(16)               // block align, bits
                h.put("data".toByteArray()); h.putInt(dataLen.toInt())
                o.write(h.array())

                val zeros = ByteArray(16384)
                var padBytes = padOut * bpf
                while (padBytes > 0) {
                    val n = minOf(padBytes, zeros.size.toLong()).toInt()
                    o.write(zeros, 0, n); padBytes -= n
                }
                FileInputStream(pcm).use { ins ->
                    var toSkip = skipFrames * bpf
                    while (toSkip > 0) {
                        val k = ins.skip(toSkip)
                        if (k <= 0) break
                        toSkip -= k
                    }
                    val buf = ByteArray(65536)
                    var left = micOut * bpf
                    while (left > 0) {
                        val n = ins.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                        if (n <= 0) break
                        o.write(buf, 0, n); left -= n
                    }
                }
            }
            cv.clear()
            cv.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, cv, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    /** Streaming linear-interpolation resampler for mono 16-bit little-endian PCM files. */
    private fun resampleMono(inF: File, outF: File, rateIn: Int, rateOut: Int) {
        BufferedInputStream(FileInputStream(inF), 1 shl 16).use { ins ->
            BufferedOutputStream(FileOutputStream(outF), 1 shl 16).use { outs ->
                val end = Int.MIN_VALUE
                fun next(): Int {
                    val lo = ins.read()
                    val hi = ins.read()
                    return if (hi < 0) end else ((lo or (hi shl 8)).toShort().toInt())
                }
                var s0 = next()
                var s1 = next()
                if (s0 == end || s1 == end) return
                var k = 0L
                var pos = 0.0
                val step = rateIn.toDouble() / rateOut
                while (true) {
                    val target = pos.toLong()
                    while (k < target) {
                        s0 = s1
                        s1 = next()
                        k++
                        if (s1 == end) return
                    }
                    val frac = pos - target
                    val v = (s0 + (s1 - s0) * frac).toInt().coerceIn(-32768, 32767)
                    outs.write(v and 0xFF)
                    outs.write((v shr 8) and 0xFF)
                    pos += step
                }
            }
        }
    }
}
