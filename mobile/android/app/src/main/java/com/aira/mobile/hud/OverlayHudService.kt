package com.aira.mobile.hud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.aira.mobile.AiraOrchestrator
import com.aira.mobile.AiraRuntime
import com.aira.mobile.R
import com.aira.mobile.voice.SpeechEngine
import com.aira.mobile.voice.WakeWordService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Custom animated obsidian-glass floating HUD overlay (zero default Android Button widgets).
 * Supports reactive RMS orb animation, vertical drag positioning, live partial transcripts,
 * hands-free Live Talk turn-taking, and one-tap Screen Read.
 */
class OverlayHudService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var windowManager: WindowManager? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var rootView: LinearLayout? = null
    private var orbView: HudPulseOrbView? = null
    private var statusText: TextView? = null
    private var badgeView: TextView? = null
    private var replyText: TextView? = null
    private var liveChip: TextView? = null
    private var liveMode: Boolean = false
    private lateinit var orchestrator: AiraOrchestrator
    private lateinit var speech: SpeechEngine

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        orchestrator = AiraRuntime.orchestrator(this)
        speech = SpeechEngine(applicationContext)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createChannel()
        WakeWordService.sendAction(this, WakeWordService.ACTION_PAUSE_WAKE)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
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

    private fun promoteToForeground() {
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_aira_orb)
            .setContentTitle("AIRA HUD active")
            .setContentText("Tap × on the overlay to dismiss")
            .setOngoing(true)
            .setSilent(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            // Best-effort foreground promotion if mic permission not yet granted
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AIRA Overlay HUD",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun makePill(
        label: String,
        bgColor: String,
        strokeColor: String,
        textColor: String,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor(textColor))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(7), dp(12), dp(7))
        background = GradientDrawable().apply {
            setColor(Color.parseColor(bgColor))
            cornerRadius = dp(99).toFloat()
            setStroke(dp(1), Color.parseColor(strokeColor))
        }
        setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
            false
        }
        setOnClickListener { onClick() }
    }

    private fun showOverlay() {
        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#F2080D16"))
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1) + 1, Color.parseColor("#38BDF8"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            elevation = dp(12).toFloat()
            setPadding(dp(16), dp(12), dp(16), dp(14))
        }

        // Top header row (draggable vertically)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val orb = HudPulseOrbView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginEnd = dp(10)
            }
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(this).apply {
            text = "AIRA · Listening"
            setTextColor(Color.parseColor("#7DD3FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val badge = TextView(this).apply {
            text = ""
            visibility = View.GONE
            setTextColor(Color.parseColor("#34D399"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        titleCol.addView(title)
        titleCol.addView(badge)

        val closeBtn = TextView(this).apply {
            text = "×"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(2), dp(6), dp(2))
            setOnClickListener { stopSelf() }
        }

        header.addView(orb)
        header.addView(titleCol)
        header.addView(closeBtn)

        // Vertical drag support on the HUD header
        var initialY = 0
        var initialTouchY = 0f
        header.setOnTouchListener { _, event ->
            val lp = windowParams ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialY = lp.y
                    initialTouchY = event.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (initialTouchY - event.rawY).toInt()
                    lp.y = (initialY + dy).coerceIn(dp(24), resources.displayMetrics.heightPixels - dp(220))
                    rootView?.let { windowManager?.updateViewLayout(it, lp) }
                    true
                }
                else -> false
            }
        }

        val reply = TextView(this).apply {
            text = "Speak a command or tap Read Screen…"
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(10), 0, dp(12))
            setLineSpacing(dp(2).toFloat(), 1.0f)
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val listenPill = makePill("Listen", "#17324D", "#38BDF8", "#7DD3FC") {
            startVoiceCapture()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
        }

        val livePill = makePill("Live: Off", "#0F172A", "#243248", "#94A3B8") {
            liveMode = !liveMode
            updateLiveChip()
            if (liveMode) startVoiceCapture()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
        }

        val screenPill = makePill("Read Screen", "#0F172A", "#243248", "#E2E8F0") {
            handleCommand("what's on my screen?")
        }

        actionRow.addView(listenPill)
        actionRow.addView(livePill)
        actionRow.addView(screenPill)

        container.addView(header)
        container.addView(reply)
        container.addView(actionRow)

        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        windowManager?.addView(container, params)
        windowParams = params
        rootView = container
        orbView = orb
        statusText = title
        badgeView = badge
        replyText = reply
        liveChip = livePill
    }

    private fun updateLiveChip() {
        val chip = liveChip ?: return
        if (liveMode) {
            chip.text = "Live: On"
            chip.setTextColor(Color.parseColor("#34D399"))
            chip.background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D2F27"))
                cornerRadius = dp(99).toFloat()
                setStroke(dp(1), Color.parseColor("#34D399"))
            }
        } else {
            chip.text = "Live: Off"
            chip.setTextColor(Color.parseColor("#94A3B8"))
            chip.background = GradientDrawable().apply {
                setColor(Color.parseColor("#0F172A"))
                cornerRadius = dp(99).toFloat()
                setStroke(dp(1), Color.parseColor("#243248"))
            }
        }
    }

    private fun startVoiceCapture() {
        statusText?.text = "AIRA · Listening…"
        badgeView?.visibility = View.GONE
        orbView?.setMode(HudPulseOrbView.MODE_LISTENING)
        speech.listenOnce(
            onResult = { heard -> handleCommand(heard) },
            onError = { err ->
                statusText?.text = "AIRA · Ready"
                replyText?.text = err
                orbView?.setMode(HudPulseOrbView.MODE_STANDBY)
                orbView?.setAmplitude(0f)
            },
            onPartial = { partial ->
                replyText?.text = partial
            },
            onRms = { amp ->
                orbView?.setAmplitude(amp)
            }
        )
    }

    private fun handleCommand(text: String) {
        statusText?.text = text
        replyText?.text = "Thinking…"
        orbView?.setMode(HudPulseOrbView.MODE_THINKING)
        orbView?.setAmplitude(0.3f)
        scope.launch {
            val outcome = orchestrator.handlePromptDetailed(text)
            statusText?.text = "AIRA"
            if (!outcome.badge.isNullOrBlank()) {
                badgeView?.text = outcome.badge
                badgeView?.visibility = View.VISIBLE
            } else {
                badgeView?.visibility = View.GONE
            }
            replyText?.text = outcome.reply
            orbView?.setMode(HudPulseOrbView.MODE_SPEAKING)
            orbView?.setAmplitude(0.55f)
            speech.speak(outcome.reply) {
                orbView?.setMode(HudPulseOrbView.MODE_STANDBY)
                orbView?.setAmplitude(0f)
                if (liveMode && rootView != null) {
                    startVoiceCapture()
                }
            }
        }
    }

    override fun onDestroy() {
        liveMode = false
        scope.cancel()
        speech.destroy()
        if (orchestrator.permissions.wakeWordEnabled) {
            WakeWordService.sendAction(this, WakeWordService.ACTION_RESUME_WAKE)
        }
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

    private class HudPulseOrbView(context: Context) : View(context) {
        private var mode: Int = MODE_LISTENING
        private var amplitude: Float = 0f
        private var smoothed: Float = 0f
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        fun setMode(newMode: Int) {
            mode = newMode
            invalidate()
        }

        fun setAmplitude(level: Float) {
            amplitude = level.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            smoothed += (amplitude - smoothed) * 0.35f
            val cx = width / 2f
            val cy = height / 2f
            val maxR = minOf(width, height) / 2f

            val color = when (mode) {
                MODE_THINKING -> Color.parseColor("#818CF8")
                MODE_SPEAKING -> Color.parseColor("#34D399")
                MODE_LISTENING -> Color.parseColor("#38BDF8")
                else -> Color.parseColor("#38BDF8")
            }

            haloPaint.shader = RadialGradient(
                cx, cy, maxR,
                intArrayOf(Color.argb(120, Color.red(color), Color.green(color), Color.blue(color)), Color.TRANSPARENT),
                null,
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, maxR * (0.72f + smoothed * 0.28f), haloPaint)

            ringPaint.color = color
            canvas.drawCircle(cx, cy, maxR * (0.64f + smoothed * 0.14f), ringPaint)

            corePaint.color = color
            canvas.drawCircle(cx, cy, maxR * (0.34f + smoothed * 0.12f), corePaint)
            if (mode != MODE_STANDBY || smoothed > 0.02f) {
                postInvalidateDelayed(45L)
            }
        }

        companion object {
            const val MODE_STANDBY = 0
            const val MODE_LISTENING = 1
            const val MODE_THINKING = 2
            const val MODE_SPEAKING = 3
        }
    }

    companion object {
        const val EXTRA_COMMAND = "aira_initial_command"
        private const val CHANNEL_ID = "aira_hud_silent"
        private const val NOTIF_ID = 1002
    }
}
