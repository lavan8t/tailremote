package com.tailremote.android.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.tailremote.android.data.AndroidRemoteAction
import com.tailremote.android.protocol.TailRemoteWireProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Low-latency real-time Accessibility touch & control injector.
 *
 * Uses Android's continuous `StrokeDescription(willContinue = true)` API so
 * touch-down fires IMMEDIATELY on mouseDown (zero waiting for finger lift!),
 * drags/scrolls follow the pointer LIVE, and mouseUp finishes cleanly.
 * Runs on a dedicated urgent-priority HandlerThread so it never stalls behind UI work.
 */
class TailRemoteAccessibilityService : AccessibilityService() {
    private var inputThread: HandlerThread? = null
    private var inputHandler: Handler? = null
    private val mainHandler by lazy { Handler(mainLooper) }

    private val lock = Any()
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var gestureInFlight = false
    private var pointerDown = false
    private var currentX = 0f
    private var currentY = 0f
    private var pendingX = 0f
    private var pendingY = 0f
    private var hasPendingMove = false
    private var pendingUp = false
    private var lastNormX = 0.5f
    private var lastNormY = 0.5f
    private var cachedW = 1080
    private var cachedH = 2400

    private val gestureCallback = object : GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            onGestureFinished(cancelled = false)
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            onGestureFinished(cancelled = true)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        refreshScreenSize()
        val ht = HandlerThread("TailRemote-Input", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        inputThread = ht
        inputHandler = Handler(ht.looper)
        instance = this
        _isEnabled.value = true
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshScreenSize()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun teardown() {
        if (instance === this) instance = null
        _isEnabled.value = false
        inputThread?.quitSafely()
        inputThread = null
        inputHandler = null
    }

    fun handleClientEvent(event: TailRemoteWireProtocol.ClientEvent) {
        when (event) {
            is TailRemoteWireProtocol.ClientEvent.MouseMove -> {
                lastNormX = event.x
                lastNormY = event.y
                val (px, py) = toScreenPx(event.x, event.y)
                synchronized(lock) {
                    if (!pointerDown) return
                    pendingX = px
                    pendingY = py
                    hasPendingMove = true
                    pumpGestureLocked()
                }
            }
            is TailRemoteWireProtocol.ClientEvent.MouseButton -> {
                lastNormX = event.x
                lastNormY = event.y
                val (px, py) = toScreenPx(event.x, event.y)
                if (event.button == TailRemoteWireProtocol.BUTTON_RIGHT) {
                    // Immediate right-click long-press on mouseDown (no waiting for lift)
                    if (event.isDown) dispatchLongPressImmediate(px, py)
                    return
                }
                if (event.isDown) {
                    synchronized(lock) {
                        pointerDown = true
                        currentX = px
                        currentY = py
                        pendingX = px
                        pendingY = py
                        hasPendingMove = false
                        pendingUp = false
                        activeStroke = null
                        // Fire touch-down IMMEDIATELY with willContinue = true!
                        val p = Path().apply { moveTo(px, py) }
                        val stroke = GestureDescription.StrokeDescription(p, 0L, 1L, true)
                        activeStroke = stroke
                        gestureInFlight = true
                        if (!dispatchNow(stroke)) {
                            activeStroke = null
                            gestureInFlight = false
                            pointerDown = false
                        }
                    }
                } else {
                    synchronized(lock) {
                        if (!pointerDown && !gestureInFlight) return
                        pointerDown = false
                        pendingX = px
                        pendingY = py
                        hasPendingMove = true
                        pendingUp = true
                        pumpGestureLocked()
                    }
                }
            }
            is TailRemoteWireProtocol.ClientEvent.Wheel -> {
                val (px, py) = toScreenPx(event.x ?: lastNormX, event.y ?: lastNormY)
                val scale = if (event.isPixel) 1.5f else 110f
                val endX = (px - event.dx * scale).coerceIn(8f, cachedW - 8f)
                val endY = (py - event.dy * scale).coerceIn(8f, cachedH - 8f)
                if (abs(endX - px) > 6f || abs(endY - py) > 6f) {
                    val p = Path().apply {
                        moveTo(px, py)
                        lineTo(endX, endY)
                    }
                    dispatchNow(GestureDescription.StrokeDescription(p, 0L, 85L, false))
                }
            }
            is TailRemoteWireProtocol.ClientEvent.Key -> {
                if (event.isDown) handleKeyCode(event.code)
            }
            is TailRemoteWireProtocol.ClientEvent.Text -> injectText(event.text)
            is TailRemoteWireProtocol.ClientEvent.Magnify -> Unit
        }
    }

    private fun onGestureFinished(cancelled: Boolean) {
        synchronized(lock) {
            gestureInFlight = false
            if (cancelled) {
                activeStroke = null
                pointerDown = false
                hasPendingMove = false
                pendingUp = false
                return
            }
            if (!pointerDown && !pendingUp) {
                activeStroke = null
                hasPendingMove = false
                return
            }
            pumpGestureLocked()
        }
    }

    private fun pumpGestureLocked() {
        if (gestureInFlight) return
        val prev = activeStroke ?: return
        if (!hasPendingMove && !pendingUp) return

        val nx = pendingX
        val ny = pendingY
        val finish = pendingUp
        hasPendingMove = false
        pendingUp = false

        val path = Path().apply {
            moveTo(currentX, currentY)
            if (abs(nx - currentX) > 0.5f || abs(ny - currentY) > 0.5f) {
                lineTo(nx, ny)
            }
        }
        currentX = nx
        currentY = ny

        val duration = if (finish) 1L else 8L
        val next = runCatching {
            prev.continueStroke(path, 0L, duration, !finish)
        }.getOrNull()

        if (next != null) {
            activeStroke = if (finish) null else next
            gestureInFlight = true
            if (!dispatchNow(next)) {
                activeStroke = null
                gestureInFlight = false
                pointerDown = false
            }
        } else {
            activeStroke = null
            pointerDown = false
        }
    }

    private fun dispatchLongPressImmediate(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 420L, false)
        dispatchNow(stroke)
    }

    private fun dispatchNow(stroke: GestureDescription.StrokeDescription): Boolean {
        val desc = GestureDescription.Builder().addStroke(stroke).build()
        val handler = inputHandler ?: mainHandler
        return runCatching { dispatchGesture(desc, gestureCallback, handler) }.getOrDefault(false)
    }

    fun performRemoteAction(action: AndroidRemoteAction) {
        when (action) {
            AndroidRemoteAction.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            AndroidRemoteAction.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            AndroidRemoteAction.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            AndroidRemoteAction.NOTIFICATIONS -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            AndroidRemoteAction.QUICK_SETTINGS -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            AndroidRemoteAction.POWER_DIALOG -> performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
            AndroidRemoteAction.LOCK -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        }
    }

    private fun handleKeyCode(code: String) {
        when (code) {
            "BrowserBack", "Escape" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "BrowserHome", "MetaLeft", "MetaRight" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "Backspace" -> deleteLastCharacter()
            "Enter", "NumpadEnter" -> performEnterOnFocused()
            "ArrowUp" -> dispatchCenterSwipe(0f, 360f)
            "ArrowDown" -> dispatchCenterSwipe(0f, -360f)
            "ArrowLeft" -> dispatchCenterSwipe(360f, 0f)
            "ArrowRight" -> dispatchCenterSwipe(-360f, 0f)
        }
    }

    private fun dispatchCenterSwipe(dx: Float, dy: Float) {
        val cx = cachedW / 2f
        val cy = cachedH / 2f
        val p = Path().apply {
            moveTo(cx, cy)
            lineTo((cx + dx).coerceIn(8f, cachedW - 8f), (cy + dy).coerceIn(8f, cachedH - 8f))
        }
        dispatchNow(GestureDescription.StrokeDescription(p, 0L, 120L, false))
    }

    private fun injectText(text: String) {
        if (text.isEmpty()) return
        mainHandler.post {
            val focused = findFocusedEditableNode()
            if (focused != null) {
                val existing = focused.text?.toString().orEmpty()
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        existing + text,
                    )
                }
                if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    return@post
                }
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("TailRemote", text))
                focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } else {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("TailRemote", text))
            }
        }
    }

    private fun deleteLastCharacter() {
        mainHandler.post {
            val focused = findFocusedEditableNode() ?: return@post
            val existing = focused.text?.toString().orEmpty()
            if (existing.isEmpty()) return@post
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    existing.dropLast(1),
                )
            }
            focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
    }

    private fun performEnterOnFocused() {
        mainHandler.post {
            val focused = findFocusedEditableNode() ?: return@post
            val handled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else {
                false
            }
            if (!handled) {
                val existing = focused.text?.toString().orEmpty()
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        "$existing\n",
                    )
                }
                if (!focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                    focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
        }
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val inputFocused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (inputFocused != null && inputFocused.isEditable) return inputFocused
        return findEditableRecursive(root, requireFocused = true)
            ?: findEditableRecursive(root, requireFocused = false)
    }

    private fun findEditableRecursive(node: AccessibilityNodeInfo?, requireFocused: Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && (!requireFocused || node.isFocused)) return node
        for (i in 0 until node.childCount) {
            val found = findEditableRecursive(node.getChild(i), requireFocused)
            if (found != null) return found
        }
        return null
    }

    private fun toScreenPx(nx: Float, ny: Float): Pair<Float, Float> =
        (nx.coerceIn(0f, 1f) * cachedW) to (ny.coerceIn(0f, 1f) * cachedH)

    private fun refreshScreenSize() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            cachedW = bounds.width().coerceAtLeast(1)
            cachedH = bounds.height().coerceAtLeast(1)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            cachedW = metrics.widthPixels.coerceAtLeast(1)
            cachedH = metrics.heightPixels.coerceAtLeast(1)
        }
    }

    companion object {
        @Volatile
        var instance: TailRemoteAccessibilityService? = null
            private set

        private val _isEnabled = MutableStateFlow(false)
        val isEnabled: StateFlow<Boolean> = _isEnabled.asStateFlow()
    }
}
