package com.aira.mobile.hud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.aira.mobile.AiraOrchestrator
import com.aira.mobile.AiraRuntime
import com.aira.mobile.MainActivity
import com.aira.mobile.R
import com.aira.mobile.voice.SpeechEngine
import com.aira.mobile.voice.WakeWordService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Pure WINDOWLESS floating holographic HUD point (zero card, zero box, zero toolbar chrome).
 * Appears directly over any app when the user says "Hey AIRA" / "Hey AYRA" / "AIRAaaa".
 *
 * Gestures:
 * - Single tap orb: Listen / Interrupt speaking
 * - Double tap orb: Open full AIRA app
 * - Drag orb: Move anywhere on screen
 * - Quick flick down or long-press: Dissolve HUD and return to invisible 24/7 standby
 */
class OverlayHudService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var rootView: LinearLayout? = null
    private var orbView: HolographicHudOrbView? = null
    private var captionText: TextView? = null
    private var liveMode: Boolean = false
    private var autoDismiss: Boolean = true
    private var didFollowUpThisTurn: Boolean = false
    private var lastTapMs: Long = 0L
    private var activeCommandJob: Job? = null
    private lateinit var orchestrator: AiraOrchestrator
    private lateinit var speech: SpeechEngine

    private val autoDismissRunnable = Runnable {
        if (!liveMode && !speech.isSpeaking) {
            dissolveAndStop()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        orchestrator = AiraRuntime.orchestrator(this)
        speech = SpeechEngine(applicationContext)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        promoteToForeground()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        autoDismiss = intent?.getBooleanExtra(EXTRA_AUTO_DISMISS, true) ?: true
        if (rootView == null) {
            showWindowlessHud()
        } else {
            handler.removeCallbacks(autoDismissRunnable)
            rootView?.animate()?.alpha(1f)?.scaleX(1f)?.scaleY(1f)?.setDuration(180L)?.start()
        }

        val initialCommand = intent?.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
        if (initialCommand.isNotEmpty()) {
            didFollowUpThisTurn = false
            handleCommand(initialCommand)
        } else {
            didFollowUpThisTurn = false
            startVoiceCapture(isFollowUp = false)
        }
        return START_NOT_STICKY
    }

    private fun promoteToForeground() {
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_aira_orb)
            .setContentTitle("AIRA")
            .setContentText("Listening…")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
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
        } catch (_: Throwable) {}
    }

    private fun createChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "AIRA Holographic Point",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun showWindowlessHud() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.TRANSPARENT)
            alpha = 0f
            scaleX = 0.72f
            scaleY = 0.72f
        }

        val orb = HolographicHudOrbView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(168), dp(168))
        }

        // Floating borderless caption with crisp drop shadow (legible on light or dark apps, ZERO box!)
        val caption = TextView(this).apply {
            text = "Listening…"
            setTextColor(Color.parseColor("#E0F2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(14f, 0f, 3f, Color.argb(235, 0, 0, 0))
            setPadding(dp(8), dp(2), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(dp(260), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        container.addView(orb)
        container.addView(caption)

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startLpX = 0
        var startLpY = 0
        var dragging = false
        val longPressRunnable = Runnable {
            if (!dragging) dissolveAndStop()
        }

        orb.setOnTouchListener { _, event ->
            val lp = windowParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    handler.removeCallbacks(autoDismissRunnable)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startLpX = lp.x
                    startLpY = lp.y
                    dragging = false
                    handler.postDelayed(longPressRunnable, 650L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        handler.removeCallbacks(longPressRunnable)
                    }
                    if (dragging) {
                        lp.x = (startLpX + dx.toInt()).coerceIn(-dp(160), dp(160))
                        lp.y = (startLpY - dy.toInt()).coerceIn(dp(24), resources.displayMetrics.heightPixels - dp(200))
                        rootView?.let { windowManager?.updateViewLayout(it, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressRunnable)
                    val dy = event.rawY - downRawY
                    if (dragging) {
                        // Quick flick down dismisses the HUD point naturally
                        if (dy > dp(90)) {
                            dissolveAndStop()
                        }
                        return@setOnTouchListener true
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastTapMs < 310L) {
                        // Double tap opens full AIRA console
                        lastTapMs = 0L
                        startActivity(
                            Intent(this, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        )
                        dissolveAndStop()
                    } else {
                        lastTapMs = now
                        handler.postDelayed({
                            if (lastTapMs == now) {
                                handleSingleTap()
                            }
                        }, 315L)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(64)
            x = 0
        }
        windowManager?.addView(container, params)
        windowParams = params
        rootView = container
        orbView = orb
        captionText = caption

        container.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(260L)
            .start()
    }

    private fun handleSingleTap() {
        handler.removeCallbacks(autoDismissRunnable)
        if (speech.isSpeaking) {
            speech.stopSpeaking()
            orbView?.setMode(HolographicHudOrbView.MODE_STANDBY)
            captionText?.text = "Interrupted"
            scheduleAutoDismiss(2400L)
        } else {
            startVoiceCapture()
        }
    }

    private fun startVoiceCapture(isFollowUp: Boolean = false) {
        handler.removeCallbacks(autoDismissRunnable)
        captionText?.setTextColor(Color.parseColor("#E0F2FE"))
        captionText?.text = if (isFollowUp) "Anything else?" else "Listening…"
        orbView?.setMode(HolographicHudOrbView.MODE_LISTENING)
        speech.listenOnce(
            onResult = { heard ->
                didFollowUpThisTurn = isFollowUp
                handleCommand(heard)
            },
            onError = { err ->
                orbView?.setMode(HolographicHudOrbView.MODE_STANDBY)
                orbView?.setAmplitude(0f)
                captionText?.text = err.take(80)
                scheduleAutoDismiss(2800L)
            },
            onPartial = { partial ->
                captionText?.text = partial
            },
            onRms = { amp ->
                orbView?.setAmplitude(amp)
            },
            onSilentTimeout = if (isFollowUp) {
                { dissolveAndStop() }
            } else null
        )
    }

    private fun handleCommand(text: String) {
        handler.removeCallbacks(autoDismissRunnable)
        activeCommandJob?.cancel()
        speech.stopSpeaking()
        captionText?.setTextColor(Color.parseColor("#7DD3FC"))
        captionText?.text = text
        orbView?.setMode(HolographicHudOrbView.MODE_THINKING)
        orbView?.setAmplitude(0.35f)
        val allowFollowUp = orchestrator.permissions.conversationalFollowUp &&
            !text.lowercase().matches(Regex(".*\\b(?:stop|thanks|thank you|bye|goodbye|cancel|never mind|nevermind)\\b.*"))
        activeCommandJob = scope.launch {
            val outcome = orchestrator.handlePromptDetailed(text)
            captionText?.setTextColor(Color.parseColor("#F8FAFC"))
            captionText?.text = outcome.reply
            orbView?.setMode(HolographicHudOrbView.MODE_SPEAKING)
            orbView?.setAmplitude(0.55f)
            speech.speakWithBargeIn(
                rawText = outcome.reply,
                onStopOnly = {
                    orbView?.setMode(HolographicHudOrbView.MODE_STANDBY)
                    orbView?.setAmplitude(0f)
                    captionText?.text = "Paused."
                    scheduleAutoDismiss(2_200L)
                },
                onInterruptedListen = {
                    didFollowUpThisTurn = false
                    startVoiceCapture(isFollowUp = false)
                },
                onInlineCommand = { cmd ->
                    didFollowUpThisTurn = false
                    handleCommand(cmd)
                },
                onDone = {
                    orbView?.setMode(HolographicHudOrbView.MODE_STANDBY)
                    orbView?.setAmplitude(0f)
                    if (liveMode && rootView != null) {
                        startVoiceCapture(isFollowUp = true)
                    } else if (allowFollowUp && !didFollowUpThisTurn && rootView != null) {
                        didFollowUpThisTurn = true
                        startVoiceCapture(isFollowUp = true)
                    } else {
                        scheduleAutoDismiss(2_800L)
                    }
                }
            )
        }
    }

    private fun scheduleAutoDismiss(delayMs: Long) {
        if (!autoDismiss) return
        handler.removeCallbacks(autoDismissRunnable)
        handler.postDelayed(autoDismissRunnable, delayMs)
    }

    private fun dissolveAndStop() {
        handler.removeCallbacks(autoDismissRunnable)
        val view = rootView
        if (view != null) {
            view.animate()
                .alpha(0f)
                .scaleX(0.68f)
                .scaleY(0.68f)
                .setDuration(220L)
                .withEndAction { stopSelf() }
                .start()
        } else {
            stopSelf()
        }
    }

    override fun onDestroy() {
        liveMode = false
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        speech.destroy()
        val shouldResume = try {
            orchestrator.permissions.wakeWordEnabled
        } catch (_: Exception) { false }
        AiraRuntime.audioArbitrator.releaseForegroundCommand(shouldResumeWake = shouldResume)
        if (shouldResume) {
            WakeWordService.sendAction(this, WakeWordService.ACTION_RESUME_WAKE)
        }
        rootView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: IllegalArgumentException) {}
        }
        rootView = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_COMMAND = "aira_initial_command"
        const val EXTRA_AUTO_DISMISS = "aira_auto_dismiss"
        private const val CHANNEL_ID = "aira_hud_silent"
        private const val NOTIF_ID = 1002
    }
}
