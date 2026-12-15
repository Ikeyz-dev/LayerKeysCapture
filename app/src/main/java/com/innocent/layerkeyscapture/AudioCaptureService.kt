package com.innocent.layerkeyscapture

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Captures other apps' playback audio (LayerKeys) via MediaProjection,
 * and optionally the microphone, into raw PCM files in the cache dir.
 * When "raw" is requested the mic uses AudioSource.UNPROCESSED (no AGC / noise
 * suppression / echo cancel) if the phone supports it.
 *
 * This foreground service also declares the "camera" type so the camera recording that
 * MainActivity owns keeps running while the app is in the background.
 */
class AudioCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.innocent.layerkeyscapture.START"
        const val ACTION_STOP = "com.innocent.layerkeyscapture.STOP"
        const val ACTION_REQUEST_STOP = "com.innocent.layerkeyscapture.REQUEST_STOP"
        const val SAMPLE_RATE = 44100

        @Volatile var audioStartNs = 0L
        @Volatile var micSourceName = "MIC"
        @Volatile var micRate = 44100
        @Volatile var micInfo = ""
        var onReady: (() -> Unit)? = null
        var onStopped: (() -> Unit)? = null
        var onError: ((String) -> Unit)? = null
        /** Fired when the user taps "Stop & save" in the notification. */
        var onStopRequested: (() -> Unit)? = null

        fun playbackFile(c: Context) = File(c.cacheDir, "playback.pcm")
        fun micFile(c: Context) = File(c.cacheDir, "mic.pcm")
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var playRec: AudioRecord? = null
    private var micRec: AudioRecord? = null
    private var oboe: OboeRecorder? = null
    private var playThread: Thread? = null
    private var micThread: Thread? = null
    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_STOP -> stop()
            ACTION_REQUEST_STOP -> {
                if (running) {
                    val cb = onStopRequested
                    if (cb != null) main.post { cb() } else stop()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun unprocessedSupported(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
    }

    @SuppressLint("MissingPermission", "InlinedApi")
    @Suppress("DEPRECATION")
    private fun start(intent: Intent) {
        val withMic = intent.getBooleanExtra("mic", false)
        val rawMic = intent.getBooleanExtra("raw", false)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("cap", "Recording", NotificationManager.IMPORTANCE_LOW)
        )

        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, AudioCaptureService::class.java).setAction(ACTION_REQUEST_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, "cap")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("LayerKeys Capture")
            .setContentText("Recording video + internal audio - tap to open")
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, "Stop & save", stopPi)
            .setOngoing(true)
            .build()
        try {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (withMic) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(1, notif, type)

            val code = intent.getIntExtra("code", 0)
            val data = intent.getParcelableExtra<Intent>("data")!!
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(code, data)
            proj.registerCallback(object : MediaProjection.Callback() {}, main)
            projection = proj

            val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
            val pr = AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(minBuf * 4)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
            if (pr.state != AudioRecord.STATE_INITIALIZED) error("Internal audio capture failed to start")
            playRec = pr

            var mr: AudioRecord? = null
            var ob: OboeRecorder? = null
            micRate = SAMPLE_RATE
            micInfo = ""
            if (withMic && rawMic) {
                // Preferred: Oboe/AAudio low-latency, unprocessed mic (what FL Studio "Native" uses)
                try {
                    val o = OboeRecorder()
                    val parts = o.nOpen().split(";", limit = 3)
                    if (parts[0] == "OK") {
                        micRate = parts[1].toIntOrNull() ?: SAMPLE_RATE
                        micInfo = parts[2]
                        micSourceName = "Oboe"
                        ob = o
                        oboe = o
                    } else {
                        micInfo = "Oboe failed (" + parts.getOrElse(2) { "?" } + "), using AudioRecord"
                    }
                } catch (t: Throwable) {
                    micInfo = "Oboe unavailable, using AudioRecord"
                }
            }
            if (withMic && ob == null) {
                val micMin = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val useRaw = rawMic && unprocessedSupported()
                val source = if (useRaw) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.MIC
                micSourceName = if (useRaw) "UNPROCESSED" else "MIC"
                if (micInfo.isEmpty() && rawMic) micInfo = "AudioRecord $micSourceName"
                mr = AudioRecord(
                    source, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, micMin * 4
                )
                if (mr.state != AudioRecord.STATE_INITIALIZED) error("Microphone failed to start")
                micRec = mr
            }

            running = true
            pr.startRecording()
            mr?.startRecording()
            ob?.nStart()
            audioStartNs = System.nanoTime()
            playThread = pump(pr, playbackFile(this))
            if (mr != null) micThread = pump(mr, micFile(this))
            if (ob != null) micThread = pumpOboe(ob, micFile(this))
            main.post { onReady?.invoke() }
        } catch (e: Exception) {
            running = false
            releaseAll()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            main.post { onError?.invoke(e.message ?: "Capture failed") }
        }
    }

    private fun pump(rec: AudioRecord, file: File): Thread = Thread {
        val buf = ByteArray(16384)
        try {
            BufferedOutputStream(FileOutputStream(file), 1 shl 16).use { out ->
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) out.write(buf, 0, n) else if (n < 0) break
                }
            }
        } catch (_: Exception) {
        }
    }.also { it.start() }

    private fun pumpOboe(o: OboeRecorder, file: File): Thread = Thread {
        val frames = 2048
        val sb = ShortArray(frames)
        val bb = ByteArray(frames * 2)
        try {
            BufferedOutputStream(FileOutputStream(file), 1 shl 16).use { out ->
                while (running) {
                    val n = o.nRead(sb, frames)
                    if (n < 0) break
                    for (i in 0 until n) {
                        bb[i * 2] = (sb[i].toInt() and 0xFF).toByte()
                        bb[i * 2 + 1] = ((sb[i].toInt() shr 8) and 0xFF).toByte()
                    }
                    if (n > 0) out.write(bb, 0, n * 2)
                }
            }
        } catch (_: Exception) {
        }
    }.also { it.start() }

    private fun stop() {
        running = false
        Thread {
            try { playThread?.join(2000) } catch (_: Exception) {}
            try { micThread?.join(2000) } catch (_: Exception) {}
            releaseAll()
            main.post {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                onStopped?.invoke()
            }
        }.start()
    }

    private fun releaseAll() {
        try { playRec?.stop() } catch (_: Exception) {}
        try { playRec?.release() } catch (_: Exception) {}
        try { micRec?.stop() } catch (_: Exception) {}
        try { micRec?.release() } catch (_: Exception) {}
        try { oboe?.nClose() } catch (_: Throwable) {}
        oboe = null
        try { projection?.stop() } catch (_: Exception) {}
        playRec = null; micRec = null; projection = null
    }
}
