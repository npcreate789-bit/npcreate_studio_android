package com.npcreate.studio.receiver

import android.Manifest
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.View
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.npcreate.studio.receiver.databinding.ActivityMainBinding
import com.npcreate.studio.receiver.preview.PreviewBus
import com.npcreate.studio.receiver.preview.YuvToBitmap
import com.npcreate.studio.receiver.util.AppLogger

/**
 * Minimal start/stop UI for the receiver. The PC-side onboarding wizard
 * (and `am startservice` from adb) can also drive the service directly,
 * so this activity is primarily for tech-support smoke testing.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val mainHandler = Handler(Looper.getMainLooper())
    private val logSink: (String) -> Unit = { line ->
        mainHandler.post { appendLog(line) }
    }

    /** Off-main thread for the YUV→JPEG→Bitmap conversion (slow path). */
    private val previewWorker = HandlerThread("np-preview").also { it.start() }
    private val previewHandler = Handler(previewWorker.looper)
    private var lastBitmap: Bitmap? = null

    /** True while the immersive Live overlay is in front. Tap to exit. */
    @Volatile private var liveMode: Boolean = false

    private val statusTick = object : Runnable {
        override fun run() {
            renderPreviewIfNeeded()
            updateStatus()
            mainHandler.postDelayed(this, STATUS_PERIOD_MS)
        }
    }

    private fun renderPreviewIfNeeded() {
        val frame = PreviewBus.peek() ?: return
        previewHandler.post {
            val bmp = try {
                YuvToBitmap.convert(frame.i420, frame.width, frame.height)
            } catch (e: Throwable) {
                AppLogger.w("MainActivity", "preview convert failed: ${e.message}")
                null
            } ?: return@post
            mainHandler.post {
                if (!isFinishing && !isDestroyed) {
                    binding.ivPreview.setImageBitmap(bmp)
                    if (liveMode) binding.ivLive.setImageBitmap(bmp)
                    lastBitmap = bmp
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnStart.setOnClickListener { onStartClick() }
        binding.btnStop.setOnClickListener { onStopClick() }
        binding.btnLiveMode.setOnClickListener { enterLiveMode() }
        binding.liveOverlay.setOnClickListener { exitLiveMode() }
        binding.etHost.setText(ReceiverService.DEFAULT_HOST)
        binding.etPort.setText(ReceiverService.DEFAULT_PORT.toString())

        AppLogger.addListener(logSink)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF_PERM,
            )
        }
    }

    override fun onStart() {
        super.onStart()
        mainHandler.postDelayed(statusTick, STATUS_PERIOD_MS)
    }

    override fun onStop() {
        mainHandler.removeCallbacks(statusTick)
        super.onStop()
    }

    override fun onDestroy() {
        AppLogger.removeListener(logSink)
        previewWorker.quitSafely()
        super.onDestroy()
    }

    private fun onStartClick() {
        val host = binding.etHost.text.toString().ifBlank { ReceiverService.DEFAULT_HOST }
        val port = binding.etPort.text.toString().toIntOrNull() ?: ReceiverService.DEFAULT_PORT
        val intent = Intent(this, ReceiverService::class.java)
            .setAction(ReceiverService.ACTION_START)
            .putExtra(ReceiverService.EXTRA_HOST, host)
            .putExtra(ReceiverService.EXTRA_PORT, port)
        startForegroundService(intent)
        binding.btnStart.isEnabled = false
        binding.btnStop.isEnabled = true
        binding.tvStatus.setText(R.string.status_running)
    }

    private fun onStopClick() {
        val intent = Intent(this, ReceiverService::class.java).setAction(ReceiverService.ACTION_STOP)
        startService(intent)
        binding.btnStart.isEnabled = true
        binding.btnStop.isEnabled = false
        binding.tvStatus.setText(R.string.status_idle)
    }

    private fun updateStatus() {
        val frame = PreviewBus.peek()
        val totalSeen = PreviewBus.framesPublished()
        binding.tvStatus.text = if (frame == null) {
            getString(R.string.status_waiting)
        } else {
            getString(R.string.status_running_fmt, frame.width, frame.height, totalSeen)
        }
    }

    // ── live mode (fullscreen for TikTok Screen Share capture) ──────────

    private fun enterLiveMode() {
        if (liveMode) return
        liveMode = true
        AppLogger.i("MainActivity", "entering Live Mode (fullscreen for screen-share capture)")

        // Lock portrait so a rotation mid-stream can't flip the captured frame.
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        // Keep the screen on — TikTok Live's capture stops if the display sleeps.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Hide status + nav bars so the captured frame is pure video, no chrome.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        binding.svMain.visibility = View.GONE
        binding.liveOverlay.visibility = View.VISIBLE
        binding.liveOverlay.bringToFront()
        // Seed the overlay with the latest decoded bitmap so we don't show a
        // black frame for the first 200 ms before the next render tick runs.
        lastBitmap?.let { binding.ivLive.setImageBitmap(it) }
    }

    private fun exitLiveMode() {
        if (!liveMode) return
        liveMode = false
        AppLogger.i("MainActivity", "leaving Live Mode")

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            show(WindowInsetsCompat.Type.systemBars())
        }

        binding.liveOverlay.visibility = View.GONE
        binding.svMain.visibility = View.VISIBLE
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (liveMode) {
            exitLiveMode()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun appendLog(line: String) {
        val current = binding.tvLog.text
        val next = if (current.isNullOrEmpty()) line else "$current\n$line"
        val lines = next.lineSequence().toList()
        binding.tvLog.text = if (lines.size > MAX_LOG_LINES) {
            lines.takeLast(MAX_LOG_LINES).joinToString("\n")
        } else {
            next.toString()
        }
    }

    private companion object {
        const val REQ_NOTIF_PERM = 1001
        const val MAX_LOG_LINES = 200
        const val STATUS_PERIOD_MS = 500L
    }
}
