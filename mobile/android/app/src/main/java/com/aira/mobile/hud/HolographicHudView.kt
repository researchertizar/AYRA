package com.aira.mobile.hud

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Windowless, hardware-accelerated holographic HUD point uniting:
 * 1) JARVIS precision counter-rotating cyan (#38BDF8) & amber (#F59E0B) reticle ticks + arcs
 * 2) Organic multi-harmonic plasma wave ring undulating smoothly with live voice RMS
 * 3) Siri-inspired 96-point 3D Fibonacci spherical particle array rotating in perspective
 *
 * Completely transparent outside the radial bloom — ZERO rectangular window/card chrome.
 */
class HolographicHudOrbView(context: Context) : View(context) {
    private var mode: Int = MODE_LISTENING
    private var targetAmplitude: Float = 0.08f
    private var smoothedAmp: Float = 0.08f
    private var phase: Float = 0f
    private var lastFrameMs: Long = 0L

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val plasmaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val plasmaBloomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        maskFilter = BlurMaskFilter(12f, BlurMaskFilter.Blur.NORMAL)
    }
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val arcRect = RectF()
    private val wavePath = Path()

    // Precomputed 3D Fibonacci sphere coordinates (96 points) — zero GC allocations per frame
    private val sphereCount = 96
    private val sphereX = FloatArray(sphereCount)
    private val sphereY = FloatArray(sphereCount)
    private val sphereZ = FloatArray(sphereCount)

    init {
        setBackgroundColor(Color.TRANSPARENT)
        setLayerType(LAYER_TYPE_SOFTWARE, null) // enables crisp BlurMaskFilter glow on Android 16
        val goldenAngle = PI * (3.0 - sqrt(5.0))
        for (i in 0 until sphereCount) {
            val y = 1f - (i.toFloat() / (sphereCount - 1)) * 2f
            val radiusAtY = sqrt((1f - y * y).coerceAtLeast(0f))
            val theta = goldenAngle * i
            sphereX[i] = (cos(theta) * radiusAtY).toFloat()
            sphereY[i] = y
            sphereZ[i] = (sin(theta) * radiusAtY).toFloat()
        }
    }

    fun setMode(newMode: Int) {
        if (mode != newMode) {
            mode = newMode
            invalidate()
        }
    }

    fun setAmplitude(level: Float) {
        targetAmplitude = level.coerceIn(0f, 1f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()
        val dt = if (lastFrameMs == 0L) 0.016f else ((now - lastFrameMs).coerceIn(8L, 60L) / 1000f)
        lastFrameMs = now

        val speed = when (mode) {
            MODE_THINKING -> 2.7f
            MODE_SPEAKING -> 1.85f
            MODE_LISTENING -> 1.45f
            else -> 0.55f
        }
        phase += dt * speed

        val effectiveTarget = when (mode) {
            MODE_SPEAKING -> 0.45f + 0.25f * sin(phase * 3.8f)
            MODE_THINKING -> 0.34f + 0.12f * sin(phase * 2.5f)
            MODE_LISTENING -> targetAmplitude.coerceAtLeast(0.10f)
            else -> 0.06f + 0.03f * sin(phase * 1.4f)
        }
        smoothedAmp += (effectiveTarget - smoothedAmp) * 0.26f

        val cx = width / 2f
        val cy = height / 2f
        val maxR = minOf(width, height) * 0.46f
        val baseR = maxR * 0.62f

        val primaryColor = when (mode) {
            MODE_SPEAKING -> Color.rgb(52, 211, 153)   // Emerald-cyan
            MODE_THINKING -> Color.rgb(129, 140, 248)  // Plasma indigo
            MODE_LISTENING -> Color.rgb(56, 189, 248)  // Electric Arc cyan
            else -> Color.rgb(56, 189, 248)
        }
        val accentAmber = when (mode) {
            MODE_THINKING -> Color.rgb(245, 158, 11)   // JARVIS warm amber
            MODE_SPEAKING -> Color.rgb(56, 189, 248)
            else -> Color.rgb(245, 158, 11)
        }

        // 0) Deep radial holographic bloom (pure floating glow, zero box)
        val haloR = maxR * (0.95f + smoothedAmp * 0.18f)
        glowPaint.shader = RadialGradient(
            cx, cy, haloR,
            intArrayOf(
                Color.argb((115 + smoothedAmp * 65).toInt().coerceAtMost(210), Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor)),
                Color.argb(40, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, haloR, glowPaint)

        // 1) JARVIS outer precision tick ring (36 radial ticks rotating clockwise)
        val tickOuter = maxR * 0.94f
        val tickInnerBase = maxR * 0.87f
        val tickRot = phase * 0.24f
        ringPaint.strokeWidth = 2.0f
        for (i in 0 until 36) {
            val angle = tickRot + i * (2f * PI.toFloat() / 36f)
            val isMajor = i % 9 == 0
            val tickLen = if (isMajor) maxR * 0.10f else maxR * (0.04f + smoothedAmp * 0.03f)
            val rIn = tickInnerBase - (if (isMajor) 4f else 0f)
            val rOut = (rIn + tickLen).coerceAtMost(tickOuter + 4f)
            val color = if (isMajor) accentAmber else primaryColor
            val alpha = if (isMajor) 195 else (65 + (i % 3) * 30)
            ringPaint.color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawLine(
                cx + cos(angle) * rIn,
                cy + sin(angle) * rIn,
                cx + cos(angle) * rOut,
                cy + sin(angle) * rOut,
                ringPaint
            )
        }

        // 2) Counter-rotating segmented cyan + amber HUD arcs
        val deg = (phase * 57.2958f) % 360f
        val arcR1 = maxR * 0.80f
        arcRect.set(cx - arcR1, cy - arcR1, cx + arcR1, cy + arcR1)
        ringPaint.strokeWidth = 2.8f
        ringPaint.color = Color.argb(190, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor))
        canvas.drawArc(arcRect, deg, 88f, false, ringPaint)
        canvas.drawArc(arcRect, deg + 180f, 64f, false, ringPaint)

        val arcR2 = maxR * 0.72f
        arcRect.set(cx - arcR2, cy - arcR2, cx + arcR2, cy + arcR2)
        ringPaint.strokeWidth = 2.2f
        ringPaint.color = Color.argb(if (mode == MODE_THINKING) 220 else 155, Color.red(accentAmber), Color.green(accentAmber), Color.blue(accentAmber))
        canvas.drawArc(arcRect, -deg * 1.45f, 70f, false, ringPaint)
        canvas.drawArc(arcRect, -deg * 1.45f + 165f, 48f, false, ringPaint)

        // Subtle inner radar concentric hairlines
        ringPaint.strokeWidth = 1.0f
        ringPaint.color = Color.argb(65, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor))
        canvas.drawCircle(cx, cy, baseR * 0.82f, ringPaint)
        canvas.drawCircle(cx, cy, baseR * 0.56f, ringPaint)

        // 3) Organic multi-harmonic glowing plasma wave contour (reference webp style)
        wavePath.reset()
        val waveVerts = 96
        val waveAmp = baseR * (0.045f + smoothedAmp * 0.21f)
        for (i in 0..waveVerts) {
            val theta = (i.toFloat() / waveVerts) * (2f * PI.toFloat())
            val wobble =
                sin(theta * 3f + phase * 2.1f) * 0.52f +
                sin(theta * 5f - phase * 2.9f) * 0.31f +
                cos(theta * 7f + phase * 1.7f) * 0.17f
            val r = baseR + wobble * waveAmp
            val px = cx + cos(theta) * r
            val py = cy + sin(theta) * r
            if (i == 0) wavePath.moveTo(px, py) else wavePath.lineTo(px, py)
        }
        wavePath.close()

        plasmaBloomPaint.strokeWidth = 7.5f + smoothedAmp * 5f
        plasmaBloomPaint.color = Color.argb(145, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor))
        canvas.drawPath(wavePath, plasmaBloomPaint)

        plasmaPaint.strokeWidth = 2.8f + smoothedAmp * 1.4f
        plasmaPaint.color = Color.argb(245, 224, 248, 255)
        canvas.drawPath(wavePath, plasmaPaint)

        // 4) Siri 3D Fibonacci spherical particle waveform
        val rotY = phase * 0.72f
        val rotX = 0.35f + sin(phase * 0.5f) * 0.18f
        val cosY = cos(rotY)
        val sinY = sin(rotY)
        val cosX = cos(rotX)
        val sinX = sin(rotX)
        val sphereR = baseR * (0.64f + smoothedAmp * 0.24f)

        for (i in 0 until sphereCount) {
            val ox = sphereX[i]
            val oy = sphereY[i]
            val oz = sphereZ[i]

            // Radial ripple across sphere surface driven by live audio energy
            val ripple = 1f + sin(acos(oy.coerceIn(-1f, 1f)) * 5f - phase * 3.6f) * (0.04f + smoothedAmp * 0.18f)
            val rx = ox * ripple
            val ry = oy * ripple
            val rz = oz * ripple

            // Rotate Y then X
            val x1 = rx * cosY + rz * sinY
            val z1 = -rx * sinY + rz * cosY
            val y2 = ry * cosX - z1 * sinX
            val z2 = ry * sinX + z1 * cosX

            val depth = ((z2 + 1.25f) / 2.25f).coerceIn(0.15f, 1.0f)
            val persp = 0.72f + depth * 0.38f
            val sx = cx + x1 * sphereR * persp
            val sy = cy + y2 * sphereR * persp
            val dotR = (1.5f + depth * 2.6f + smoothedAmp * 1.2f).coerceAtLeast(1.2f)
            val pColor = if (i % 7 == 0) accentAmber else if (depth > 0.75f) Color.WHITE else primaryColor
            particlePaint.color = Color.argb((depth * 235f).toInt().coerceIn(35, 245), Color.red(pColor), Color.green(pColor), Color.blue(pColor))
            canvas.drawCircle(sx, sy, dotR, particlePaint)
        }

        // 5) Crisp incandescent pinpoint core
        val coreR = baseR * (0.14f + smoothedAmp * 0.08f)
        corePaint.shader = RadialGradient(
            cx, cy, coreR * 2.2f,
            intArrayOf(
                Color.WHITE,
                Color.argb(200, Color.red(primaryColor), Color.green(primaryColor), Color.blue(primaryColor)),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.42f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, coreR * 2.2f, corePaint)

        // Drive smooth ~50 fps animation loop while attached & visible
        if (windowVisibility == VISIBLE && isAttachedToWindow) {
            postInvalidateDelayed(20L)
        }
    }

    companion object {
        const val MODE_STANDBY = 0
        const val MODE_LISTENING = 1
        const val MODE_THINKING = 2
        const val MODE_SPEAKING = 3
    }
}
