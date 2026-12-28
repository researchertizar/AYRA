package com.aira.mobile.hud

import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.aira.mobile.AiraOrchestrator
import com.aira.mobile.voice.SpeechEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Floating JARVIS Cyan HUD overlay displayed over any running app when AIRA wakes.
 */
class OverlayHudService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var statusText: TextView? = null
    private var replyText: TextView? = null
    private lateinit var orchestrator: AiraOrchestrator
    private lateinit var speech: SpeechEngine

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        orchestrator = AiraOrchestrator(applicationContext)
        speech = SpeechEngine(applicationContext)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (rootView == null) showOverlay()
        val initialCommand = intent?.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
        if (initialCommand.isNotEmpty()) {
            handleCommand(initialCommand)
        } else {
            startVoiceCapture()
        }
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#E6091322"))
            cornerRadius = 42f
            setStroke(3, Color.parseColor("#22D3EE"))
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(42, 32, 42, 32)
        }
        val title = TextView(this).apply {
            text = "AIRA · Listening"
            setTextColor(Color.parseColor("#67E8F9"))
            textSize = 14f
        }
        val reply = TextView(this).apply {
            text = "Speak a command…"
            setTextColor(Color.parseColor("#F1F5F9"))
            textSize = 15f
            setPadding(0, 12, 0, 18)
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val micBtn = Button(this).apply {
            text = "Speak"
            setOnClickListener { startVoiceCapture() }
        }
        val closeBtn = Button(this).apply {
            text = "Close"
            setOnClickListener { stopSelf() }
        }
        row.addView(micBtn)
        row.addView(closeBtn)
        container.addView(title)
        container.addView(reply)
        container.addView(row)

        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 120
        }
        windowManager?.addView(container, params)
        rootView = container
        statusText = title
        replyText = reply
    }

    private fun startVoiceCapture() {
        statusText?.text = "AIRA · Listening…"
        speech.listenOnce(
            onResult = { heard -> handleCommand(heard) },
            onError = { err ->
                statusText?.text = "AIRA · Ready"
                replyText?.text = err
            }
        )
    }

    private fun handleCommand(text: String) {
        statusText?.text = "You: $text"
        replyText?.text = "Thinking…"
        scope.launch {
            val reply = orchestrator.handlePrompt(text)
            statusText?.text = "AIRA"
            replyText?.text = reply
            speech.speak(reply)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        speech.destroy()
        orchestrator.unloadLlm()
        rootView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: IllegalArgumentException) {
                // Already detached
            }
        }
        rootView = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_COMMAND = "aira_initial_command"
    }
}
