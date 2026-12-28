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
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import kotlin.math.roundToInt

/**
 * User-enabled Android Accessibility Service providing fast local UI control
 * (tap by label, scroll, type, global navigation) and on-demand in-memory screenshots.
 */
class AiraAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Strictly on-demand: AIRA never monitors or logs events in the background.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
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
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun scroll(direction: String): Boolean {
        val metrics = resources.displayMetrics
        val x = metrics.widthPixels * 0.5f
        val startY: Float
        val endY: Float
        if (direction.equals("up", ignoreCase = true)) {
            startY = metrics.heightPixels * 0.30f
            endY = metrics.heightPixels * 0.78f
        } else {
            startY = metrics.heightPixels * 0.78f
            endY = metrics.heightPixels * 0.30f
        }
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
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

    fun performGlobal(actionName: String): Boolean = when (actionName) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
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
