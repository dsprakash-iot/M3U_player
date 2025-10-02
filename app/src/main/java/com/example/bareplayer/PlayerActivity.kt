package com.example.bareplayer

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardened VLC player Activity for older Android TV devices (e.g., Amlogic S905x on Android 7.1.2)
 * Key goals:
 *  - Robustly attach/detach views to avoid native crashes on BACK
 *  - Disable direct rendering (DR) which is known to be fragile on some Amlogic builds
 *  - Single, idempotent release flow guarded by an AtomicBoolean
 *  - Graceful back handling that stops playback before finishing Activity
 */
class PlayerActivity : ComponentActivity() {

    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var root: FrameLayout
    private lateinit var progress: ProgressBar
    private lateinit var debugText: TextView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val released = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)

    private val mediaUrl: String by lazy {
        // Expecting the caller to set data = Uri.parse(url)
        intent?.data?.toString() ?: intent?.getStringExtra("url").orEmpty()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        makeImmersive()

        root = FrameLayout(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        videoLayout = VLCVideoLayout(this)
        progress = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.VISIBLE
        }
        debugText = TextView(this).apply {
            textSize = 12f
            alpha = 0.0f // set to 1f if you need on-screen debug
        }
        root.addView(videoLayout, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        root.addView(progress, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = android.view.Gravity.CENTER })
        root.addView(debugText, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.START; leftMargin = 16; topMargin = 16 })

        setContentView(root)

        // Intercept BACK and stop playback first
        onBackPressedDispatcher.addCallback(this) { handleBack() }

        initVlcAndPlay(mediaUrl)
    }

    override fun onResume() {
        super.onResume()
        // nothing special here; LibVLC doesn't need resume
    }

    override fun onPause() {
        super.onPause()
        // Avoid pausing/playing on TV BACK stack movements; rely on explicit stop on BACK
    }

    override fun onStop() {
        super.onStop()
        // If Activity is going away (e.g., user pressed HOME) ensure we stop to avoid callbacks on a destroyed surface
        safeStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        safeRelease()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Optional: allow DPAD center to toggle UI, Volume keys pass-through, BACK handled by callback
        return super.dispatchKeyEvent(event)
    }

    private fun initVlcAndPlay(url: String) {
        progress.visibility = View.VISIBLE

        // Options tuned for older Amlogic devices
        val options = arrayListOf(
            "-vv",
            "--aout=opensles",
            "--audio-time-stretch",
            "--network-caching=1200",
            "--file-caching=1200",
            "--live-caching=1200",
            "--rtsp-tcp",
            "--no-video-title-show",
            "--no-mediacodec-dr",       // critical: avoid fragile direct rendering on S905x/Android 7.x
            "--clock-jitter=0",
            "--clock-synchro=0"
        )

        libVlc = LibVLC(this, options)
        mediaPlayer = MediaPlayer(libVlc).apply {
            // Attach the layout (preferred API over manual vout to avoid detach timing bugs)
            attachViews(videoLayout, null, false, false)
            setEventListener { evt ->
                when (evt?.type) {
                    MediaPlayer.Event.Opening -> setDebug("Opening…")
                    MediaPlayer.Event.Buffering -> setDebug("Buffering ${evt.buffering}%")
                    MediaPlayer.Event.Playing -> {
                        progress.visibility = View.GONE
                        setDebug("Playing")
                    }
                    MediaPlayer.Event.Paused -> setDebug("Paused")
                    MediaPlayer.Event.Stopped -> setDebug("Stopped")
                    MediaPlayer.Event.EndReached -> {
                        setDebug("EndReached")
                        // Auto-close when stream ends
                        finishSafely()
                    }
                    MediaPlayer.Event.EncounteredError -> {
                        setDebug("Error")
                        toast("Playback error")
                        finishSafely()
                    }
                }
            }
        }

        if (url.isNullOrEmpty()) {
            toast("No media URL")
            finishSafely()
            return
        }

        val media = Media(libVlc, android.net.Uri.parse(url)).apply {
            // A few flags that help older devices
            setHWDecoderEnabled(true, false) // allow HW decoding; DR is disabled via option above
            addOption(":network-caching=1200")
            addOption(":file-caching=1200")
            addOption(":live-caching=1200")
            addOption(":rtsp-tcp")
            addOption(":clock-jitter=0")
            addOption(":clock-synchro=0")
        }
        mediaPlayer?.apply {
            mediaPlayer?.media = media
            media.release()
            try {
                play()
            } catch (t: Throwable) {
                setDebug("Start error: ${t.message}")
                toast("Start error")
                finishSafely()
            }
        }
    }

    private fun handleBack() {
        // Stop playback first to tear down native pipelines, then close the Activity
        safeStop()
        // Give LibVLC a short window to detach and settle; avoids native crashes on some firmware
        mainHandler.postDelayed({ finishSafely() }, 120)
    }

    private fun finishSafely() {
        if (Build.VERSION.SDK_INT >= 21) {
            finishAfterTransition()
        } else {
            finish()
        }
    }

    private fun safeStop() {
        if (stopped.compareAndSet(false, true)) {
            try {
                mediaPlayer?.stop()
            } catch (_: Throwable) {}
            try {
                mediaPlayer?.detachViews()
            } catch (_: Throwable) {}
        }
    }

    private fun safeRelease() {
        if (released.compareAndSet(false, true)) {
            // Ensure stopped first
            safeStop()
            try { mediaPlayer?.release() } catch (_: Throwable) {}
            mediaPlayer = null
            try { libVlc?.release() } catch (_: Throwable) {}
            libVlc = null
        }
    }

    @SuppressLint("InlinedApi")
    private fun makeImmersive() {
        // Use legacy flags for Android 7.1.2
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun setDebug(msg: String) {
        debugText.text = msg
    }

    private fun toast(msg: String) {
        try { android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show() } catch (_: Throwable) {}
    }
}