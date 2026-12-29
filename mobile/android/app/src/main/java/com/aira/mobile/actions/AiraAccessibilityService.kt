package com.aira.mobile.actions

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.aira.mobile.AiraRuntime
import com.aira.mobile.voice.WakeWordService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import kotlin.math.roundToInt

data class ScreenSnapshot(
    val packageName: String,
    val appLabel: String,
    val texts: List<String>,
    val clickableLabels: List<String>,
    val focusedHint: String?
) {
    fun toCompactPromptText(maxChars: Int = 1400): String {
        val sb = StringBuilder()
        sb.append("Active app: ").append(appLabel.ifBlank { packageName }).append('\n')
        if (texts.isNotEmpty()) {
            sb.append("Visible text: ").append(texts.take(35).joinToString(" | ")).append('\n')
        }
        if (clickableLabels.isNotEmpty()) {
            sb.append("Buttons/controls: ").append(clickableLabels.take(20).joinToString(", ")).append('\n')
        }
        if (!focusedHint.isNullOrBlank()) {
            sb.append("Input field: ").append(focusedHint)
        }
        return sb.toString().trim().take(maxChars)
    }

    fun toSpokenSummary(): String {
        val app = appLabel.ifBlank { packageName.substringAfterLast('.') }.ifBlank { "this screen" }
        if (texts.isEmpty() && clickableLabels.isEmpty()) {
            return "You're in $app. I couldn't read any visible text nodes here."
        }
        val snippets = texts.take(6).joinToString(", ") { it.take(48) }
        val buttons = clickableLabels.take(5).joinToString(", ") { it.take(28) }
        return buildString {
            append("You're in ").append(app).append(". ")
            if (snippets.isNotEmpty()) append("Visible text: ").append(snippets).append(". ")
            if (buttons.isNotEmpty()) append("Controls: ").append(buttons).append('.')
        }.trim()
    }
}

/**
 * User-enabled Android Accessibility Service providing fast local UI control
 * (tap by label, scroll, smart auto-focus type, global navigation, offline UI reading)
 * and on-demand in-memory screenshots.
 */
class AiraAccessibilityService : AccessibilityService() {
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            AiraRuntime.logger(this).i("SERVICE", "AiraAccessibilityService connected — 24/7 watchdog active")
        } catch (_: Exception) {}
        watchdogScope.launch {
            while (isActive) {
                WakeWordService.ensureRunningIfEnabled(this@AiraAccessibilityService, "a11y_watchdog")
                delay(30_000L)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Strictly on-demand: AIRA never monitors or logs events in the background.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        watchdogScope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun captureUiSnapshot(maxNodes: Int = 350): ScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        val appLabel = try {
            if (pkg.isNotEmpty()) {
                val info = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(info).toString()
            } else ""
        } catch (_: Exception) {
            pkg.substringAfterLast('.')
        }

        val texts = LinkedHashSet<String>()
        val clickables = LinkedHashSet<String>()
        var focusedHint: String? = null

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < maxNodes) {
            val node = queue.removeFirst()
            visited++
            val excluded = AccessibilitySecurityPolicy.shouldExcludeNode(
                isVisible = node.isVisibleToUser,
                isPassword = node.isPassword,
                className = node.className?.toString(),
                viewIdResourceName = node.viewIdResourceName
            )
            if (excluded) {
                if (node.isVisibleToUser && !node.isPassword) {
                    for (i in 0 until node.childCount) {
                        node.getChild(i)?.let { queue.add(it) }
                    }
                }
                continue
            }

            val textVal = node.text?.toString()?.trim().orEmpty()
            val descVal = node.contentDescription?.toString()?.trim().orEmpty()
            val hintVal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString()?.trim().orEmpty()
            } else ""

            if (node.isEditable && focusedHint == null) {
                focusedHint = hintVal.ifBlank { descVal.ifBlank { textVal.ifBlank { "text input" } } }
            }

            val primaryLabel = when {
                textVal.isNotEmpty() -> textVal
                descVal.isNotEmpty() -> descVal
                else -> ""
            }
            if (primaryLabel.length in 2..140) {
                if (node.isClickable) {
                    clickables.add(primaryLabel)
                } else {
                    texts.add(primaryLabel)
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        return ScreenSnapshot(
            packageName = pkg,
            appLabel = appLabel,
            texts = texts.toList(),
            clickableLabels = clickables.toList(),
            focusedHint = focusedHint
        )
    }

    fun tapByText(query: String, maxNodes: Int = 400): String? {
        val root = rootInActiveWindow ?: return null
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return null

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        var bestNode: AccessibilityNodeInfo? = null
        var bestLabel = ""
        var bestScore = 0

        while (queue.isNotEmpty() && visited < maxNodes) {
            val node = queue.removeFirst()
            visited++
            if (AccessibilitySecurityPolicy.shouldExcludeNode(
                    isVisible = node.isVisibleToUser,
                    isPassword = node.isPassword,
                    className = node.className?.toString(),
                    viewIdResourceName = node.viewIdResourceName
                )
            ) {
                if (node.isVisibleToUser && !node.isPassword) {
                    for (i in 0 until node.childCount) {
                        node.getChild(i)?.let { queue.add(it) }
                    }
                }
                continue
            }
            val label = sequenceOf(node.text?.toString(), node.contentDescription?.toString())
                .filterNotNull()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
            if (label != null) {
                val low = label.lowercase()
                val score = when {
                    low == needle -> 100
                    low.startsWith(needle) -> 80
                    low.contains(needle) -> 60
                    else -> 0
                }
                if (score > bestScore) {
                    bestScore = score
                    bestNode = node
                    bestLabel = label
                    if (score == 100) break
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        val target = bestNode ?: return null
        var cursor: AccessibilityNodeInfo? = target
        while (cursor != null) {
            if (cursor.isClickable) {
                val ok = cursor.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (ok) return bestLabel
                break
            }
            cursor = cursor.parent
        }
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        return if (bounds.width() > 4 && bounds.height() > 4) {
            dispatchTap(bounds.centerX().toFloat(), bounds.centerY().toFloat())
            bestLabel
        } else {
            null
        }
    }

    fun typeIntoFocused(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && AccessibilitySecurityPolicy.shouldExcludeNode(
                isVisible = focused.isVisibleToUser,
                isPassword = focused.isPassword,
                className = focused.className?.toString(),
                viewIdResourceName = focused.viewIdResourceName
            )
        ) {
            return false
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (focused != null && focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return true
        }
        // Fallback: auto-locate the first visible non-password editable field on screen.
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        while (queue.isNotEmpty() && visited < 300) {
            val node = queue.removeFirst()
            visited++
            val excluded = AccessibilitySecurityPolicy.shouldExcludeNode(
                isVisible = node.isVisibleToUser,
                isPassword = node.isPassword,
                className = node.className?.toString(),
                viewIdResourceName = node.viewIdResourceName
            )
            if (!excluded && node.isEditable) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    return true
                }
            }
            if (node.isVisibleToUser && !node.isPassword) {
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it) }
                }
            }
        }
        return false
    }

    fun scroll(direction: String): Boolean {
        val metrics = resources.displayMetrics
        val path = Path()
        when (direction.lowercase()) {
            "up" -> {
                val x = metrics.widthPixels * 0.5f
                path.moveTo(x, metrics.heightPixels * 0.30f)
                path.lineTo(x, metrics.heightPixels * 0.78f)
            }
            "left" -> {
                val y = metrics.heightPixels * 0.5f
                path.moveTo(metrics.widthPixels * 0.82f, y)
                path.lineTo(metrics.widthPixels * 0.18f, y)
            }
            "right" -> {
                val y = metrics.heightPixels * 0.5f
                path.moveTo(metrics.widthPixels * 0.18f, y)
                path.lineTo(metrics.widthPixels * 0.82f, y)
            }
            else -> {
                val x = metrics.widthPixels * 0.5f
                path.moveTo(x, metrics.heightPixels * 0.78f)
                path.lineTo(x, metrics.heightPixels * 0.30f)
            }
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 260))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun dispatchTap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    fun performGlobal(actionName: String): Boolean = when (actionName.lowercase()) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "lock_screen" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        "screenshot" -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        else -> false
    }

    fun captureScreenJpegBase64(onResult: (base64: String?, width: Int, height: Int) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(null, 0, 0)
            return
        }
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hwBuffer = screenshot.hardwareBuffer
                    val colorSpace = screenshot.colorSpace
                    try {
                        val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                        if (hwBitmap == null) {
                            onResult(null, 0, 0)
                            return
                        }
                        val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        hwBitmap.recycle()
                        val maxW = 720
                        val scaled = if (swBitmap.width > maxW) {
                            val newH = (swBitmap.height.toFloat() * maxW / swBitmap.width).roundToInt()
                            Bitmap.createScaledBitmap(swBitmap, maxW, newH, true).also {
                                swBitmap.recycle()
                            }
                        } else {
                            swBitmap
                        }
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, 72, out)
                        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                        val w = scaled.width
                        val h = scaled.height
                        scaled.recycle()
                        onResult(b64, w, h)
                    } finally {
                        hwBuffer.close()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    onResult(null, 0, 0)
                }
            }
        )
    }

    companion object {
        @Volatile
        var instance: AiraAccessibilityService? = null
            private set
    }
}
