package com.innocent.layerkeyscapture

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.OrientationEventListener
import android.view.Surface
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private enum class S { IDLE, STARTING, RECORDING, STOPPING, PROCESSING }

    private var state = S.IDLE
    private lateinit var preview: PreviewView
    private lateinit var btnRec: Button
    private lateinit var btnFlip: Button
    private lateinit var swMic: SwitchCompat
    private lateinit var swWav: SwitchCompat
    private lateinit var swMedia: SwitchCompat
    private lateinit var txtStatus: TextView
    private lateinit var txtSync: TextView
    private lateinit var btnMinus: Button
    private lateinit var btnPlus: Button

    private var cameraProvider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var videoStartNs = 0L
    private var recStartMs = 0L
    private var videoDone = false
    private var audioDone = false
    private var micUsed = false
    private var wavUsed = false
    private var mediaUsed = false
    private var offsetMs = 0
    private val ui = Handler(Looper.getMainLooper())
    private val videoFile by lazy { File(cacheDir, "video.mp4") }
    private lateinit var orientation: OrientationEventListener

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
            if (r[Manifest.permission.CAMERA] == true && r[Manifest.permission.RECORD_AUDIO] == true) {
                startCamera()
            } else {
                toast("Camera and microphone permission are required")
            }
        }

    private val projLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                audioDone = false
                videoDone = false
                micUsed = swMic.isChecked
                wavUsed = swWav.isChecked
                mediaUsed = swMedia.isChecked
                val i = Intent(this, AudioCaptureService::class.java)
                    .setAction(AudioCaptureService.ACTION_START)
                    .putExtra("code", res.resultCode)
                    .putExtra("data", data)
                    .putExtra("mic", micUsed || wavUsed)
                    .putExtra("raw", wavUsed)
                ContextCompat.startForegroundService(this, i)
            } else {
                state = S.IDLE
                updateUi()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        preview = findViewById(R.id.preview)
        btnRec = findViewById(R.id.btnRec)
        btnFlip = findViewById(R.id.btnFlip)
        swMic = findViewById(R.id.swMic)
        swWav = findViewById(R.id.swWav)
        swMedia = findViewById(R.id.swMedia)
        txtStatus = findViewById(R.id.txtStatus)
        txtSync = findViewById(R.id.txtSync)
        btnMinus = findViewById(R.id.btnMinus)
        btnPlus = findViewById(R.id.btnPlus)

        val prefs = getSharedPreferences("p", Context.MODE_PRIVATE)
        offsetMs = prefs.getInt("offset", 0)
        swMic.isChecked = prefs.getBoolean("mic", false)
        swMic.setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("mic", c).apply() }
        swWav.isChecked = prefs.getBoolean("wav", false)
        swWav.setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("wav", c).apply() }
        swMedia.isChecked = prefs.getBoolean("media", false)
        swMedia.setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("media", c).apply() }
        btnMinus.setOnClickListener { offsetMs -= 20; prefs.edit().putInt("offset", offsetMs).apply(); updateUi() }
        btnPlus.setOnClickListener { offsetMs += 20; prefs.edit().putInt("offset", offsetMs).apply(); updateUi() }

        btnRec.setOnClickListener {
            when (state) {
                S.IDLE -> {
                    if (videoCapture == null) return@setOnClickListener
                    state = S.STARTING
                    updateUi()
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    projLauncher.launch(mpm.createScreenCaptureIntent())
                }
                S.RECORDING -> stopRecording()
                else -> {}
            }
        }
        btnFlip.setOnClickListener {
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK)
                CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
            bindCamera()
        }

        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val r = when (o) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                videoCapture?.targetRotation = r
            }
        }

        AudioCaptureService.onReady = { startVideo() }
        AudioCaptureService.onStopped = { audioDone = true; maybeProcess() }
        AudioCaptureService.onError = { msg ->
            toast(msg)
            state = S.IDLE
            updateUi()
        }

        updateUi()
        val need = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = need.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startCamera() else permLauncher.launch(need.toTypedArray())
    }

    override fun onStart() {
        super.onStart()
        orientation.enable()
    }

    override fun onStop() {
        super.onStop()
        orientation.disable()
    }

    override fun onDestroy() {
        super.onDestroy()
        AudioCaptureService.onReady = null
        AudioCaptureService.onStopped = null
        AudioCaptureService.onError = null
    }

    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            cameraProvider = f.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        if (state != S.IDLE) return
        provider.unbindAll()
        val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        val recorder = Recorder.Builder()
            .setQualitySelector(
                QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD))
            )
            .build()
        val vc = VideoCapture.withOutput(recorder)
        videoCapture = vc
        val sel = CameraSelector.Builder().requireLensFacing(lensFacing).build()
        try {
            provider.bindToLifecycle(this, sel, pv, vc)
        } catch (e: Exception) {
            toast("Camera error: ${e.message}")
        }
    }

    private fun startVideo() {
        val vc = videoCapture ?: return
        videoFile.delete()
        val opts = FileOutputOptions.Builder(videoFile).build()
        recording = vc.output.prepareRecording(this, opts)
            .start(ContextCompat.getMainExecutor(this)) { ev ->
                when (ev) {
                    is VideoRecordEvent.Start -> {
                        videoStartNs = System.nanoTime()
                        recStartMs = SystemClock.elapsedRealtime()
                        state = S.RECORDING
                        updateUi()
                        tick()
                    }
                    is VideoRecordEvent.Finalize -> {
                        if (ev.hasError()) toast("Video error code ${ev.error}")
                        videoDone = true
                        maybeProcess()
                    }
                    else -> {}
                }
            }
    }

    private fun stopRecording() {
        state = S.STOPPING
        updateUi()
        recording?.stop()
        recording = null
        startService(Intent(this, AudioCaptureService::class.java).setAction(AudioCaptureService.ACTION_STOP))
    }

    private fun maybeProcess() {
        if (!(videoDone && audioDone) || state == S.PROCESSING) return
        state = S.PROCESSING
        updateUi()
        val micPcm = AudioCaptureService.micFile(this)
        val mixMic = if (micUsed) micPcm else null
        val wavMic = if (wavUsed) micPcm else null
        val playback = AudioCaptureService.playbackFile(this)
        val vStart = videoStartNs
        val aStart = AudioCaptureService.audioStartNs
        val off = offsetMs
        Thread {
            try {
                val wavMsg = PostProcessor.run(this, videoFile, playback, mixMic, wavMic, mediaUsed, off, vStart, aStart)
                runOnUiThread { toast("Saved to Movies/LayerKeys" + wavMsg) }
            } catch (e: Exception) {
                runOnUiThread { toast("Failed: ${e.message}") }
            } finally {
                runOnUiThread { state = S.IDLE; updateUi() }
            }
        }.start()
    }

    private fun tick() {
        if (state != S.RECORDING) return
        val s = (SystemClock.elapsedRealtime() - recStartMs) / 1000
        txtStatus.text = "Recording  %d:%02d".format(s / 60, s % 60) +
            (if (wavUsed && AudioCaptureService.micInfo.isNotEmpty()) "\nMic: " + AudioCaptureService.micInfo else "")
        ui.postDelayed({ tick() }, 500)
    }

    private fun updateUi() {
        val idle = state == S.IDLE
        btnRec.isEnabled = state == S.IDLE || state == S.RECORDING
        btnRec.text = if (state == S.RECORDING) "STOP" else "REC"
        btnFlip.isEnabled = idle
        swMic.isEnabled = idle
        swWav.isEnabled = idle
        swMedia.isEnabled = idle
        btnMinus.isEnabled = idle
        btnPlus.isEnabled = idle
        txtSync.text = "Audio delay: %+d ms".format(offsetMs)
        txtStatus.text = when (state) {
            S.IDLE -> "Ready - start LayerKeys, then press REC"
            S.STARTING -> "Starting..."
            S.RECORDING -> txtStatus.text
            S.STOPPING -> "Stopping..."
            S.PROCESSING -> "Merging audio + video..."
        }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()
}
