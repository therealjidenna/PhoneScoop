package com.jidenna.activitylog.service

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jidenna.activitylog.data.ActivityEntry
import com.jidenna.activitylog.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Captures typed text system-wide: Gboard, in-app keyboards, custom keypads
 * (dialer, PIN pads, display-only keypads), and our own LoggingKeyboardService.
 *
 * Latest fix: some custom keypads show what you typed in a plain TextView
 * (not a real EditText), so isEditable is always false there. The old
 * fallback only looked for isEditable nodes and found nothing on those
 * screens. Now, when no true input field exists, we watch every text node
 * on screen and log whichever one's text actually changes — static labels
 * (button digits) never change so they're harmless noise-wise.
 *
 * DEBUG_RAW_CAPTURE: when true, logs a "debug_raw" entry for any app screen
 * where literally no node exposes any text at all to accessibility — that's
 * the one case nothing can fix (canvas-drawn digits with no accessible text).
 * Leave this false unless diagnosing a specific app.
 */
class TypingAccessibilityService : AccessibilityService() {

    companion object {
        private const val DEBUG_RAW_CAPTURE = true
    }

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO)

    private var pendingPackage: String? = null
    private var pendingFieldKey: String? = null
    private var pendingText: String = ""

    private var baselineKey: String? = null
    private var baselineText: String = ""

    // Tracks last-seen text per node, keyed loosely, so we can tell a real
    // display-field change from a static button label.
    private val lastSeenText = mutableMapOf<String, String>()
    private val reportedNoTextApps = mutableSetOf<String>()

    private val flushRunnable = Runnable { flush() }
    private val contentCheckRunnable = Runnable { checkFocusedField() }
    private val flushDelayMs = 1500L
    private val contentCheckDelayMs = 400L

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val pkg = event.packageName?.toString() ?: return
                handleField(pkg, event.source, event, certainChange = true)
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                val pkg = event.packageName?.toString() ?: return
                handleField(pkg, event.source, event, certainChange = false)
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                handler.removeCallbacks(contentCheckRunnable)
                handler.postDelayed(contentCheckRunnable, contentCheckDelayMs)
            }
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString()
                if (pkg != pendingPackage) flush()
            }
        }
    }

    private fun checkFocusedField() {
        try {
            if (ownKeyboardIsShowing()) return
            val root = rootInActiveWindow ?: return
            val pkg = root.packageName?.toString() ?: return
            if (pkg == packageName) return

            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditable(root)
            if (focused != null && focused.isEditable && !focused.isPassword) {
                handleField(pkg, focused, null, certainChange = true)
                return
            }

            // No real EditText-style field: watch every text node for a change.
            val foundAnyText = scanForTextChanges(pkg, root)
            if (!foundAnyText && DEBUG_RAW_CAPTURE && pkg !in reportedNoTextApps) {
                reportedNoTextApps.add(pkg)
                logRawDebug(pkg, "no-text-nodes-anywhere-on-screen")
            }
        } catch (e: Exception) {
            // Window can vanish at any time; ignore.
        }
    }

    private fun findEditable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 20) return null
        if (node.isEditable && !node.isPassword) return node
        for (i in 0 until node.childCount) {
            val found = findEditable(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }

    /**
     * Walks every node on screen. For each one that exposes non-empty text,
     * compares it against what we last saw for that same node. If it changed,
     * treats it as newly "typed" text. Returns true if at least one text node
     * existed anywhere (used only to detect the hard no-accessible-text case).
     */
    private fun scanForTextChanges(pkg: String, node: AccessibilityNodeInfo?, depth: Int = 0): Boolean {
        if (node == null || depth > 25) return false
        var foundAny = false

        if (!node.isPassword) {
            val raw = node.text?.toString()
            if (!raw.isNullOrEmpty()) {
                val hint = node.hintText?.toString()
                val text = if (!hint.isNullOrEmpty() && raw == hint) "" else raw
                if (text.isNotEmpty()) {
                    foundAny = true
                    val key = "$pkg|${node.viewIdResourceName.orEmpty()}|${node.className}|${node.childCount}"
                    val prev = lastSeenText[key]
                    if (prev != null && prev != text) {
                        handleField(pkg, node, null, certainChange = true)
                    }
                    lastSeenText[key] = text

                    if (DEBUG_RAW_CAPTURE) {
                        logRawDebug(pkg, "scan: class=${node.className} viewId=${node.viewIdResourceName} text='$text'")
                    }
                }
            }
        }

        for (i in 0 until node.childCount) {
            if (scanForTextChanges(pkg, node.getChild(i), depth + 1)) foundAny = true
        }
        return foundAny
    }

    private fun handleField(
        pkg: String,
        source: AccessibilityNodeInfo?,
        event: AccessibilityEvent?,
        certainChange: Boolean
    ) {
        if (pkg == packageName) return
        if (ownKeyboardIsShowing()) return
        if (source?.isPassword == true) return

        val text = readText(source, event)
        val key = fieldKey(pkg, source, event)

        if (certainChange) {
            baselineKey = key
            baselineText = text
        } else {
            if (key != baselineKey) {
                baselineKey = key
                baselineText = text
                return
            }
            if (text == baselineText) return
            baselineText = text
        }

        if (text.isBlank()) {
            if (key == pendingFieldKey) flush()
            return
        }

        if (key == pendingFieldKey && text == pendingText) return

        if (pendingFieldKey != null && key != pendingFieldKey) flush()
        if (pendingText.isNotEmpty() && !isContinuation(pendingText, text)) flush()

        pendingPackage = pkg
        pendingFieldKey = key
        pendingText = text

        handler.removeCallbacks(flushRunnable)
        handler.postDelayed(flushRunnable, flushDelayMs)
    }

    private fun readText(source: AccessibilityNodeInfo?, event: AccessibilityEvent?): String {
        if (source?.isShowingHintText == true) return ""
        val hint = source?.hintText?.toString()

        var text = source?.text?.toString().orEmpty()
        if (text.isEmpty() && event != null) {
            if (source == null || event.addedCount > 0) {
                text = event.text?.joinToString("").orEmpty()
            }
        }
        if (!hint.isNullOrEmpty() && text == hint) return ""
        return text
    }

    private fun fieldKey(pkg: String, source: AccessibilityNodeInfo?, event: AccessibilityEvent?): String {
        val id = source?.viewIdResourceName.orEmpty()
        val cls = (source?.className ?: event?.className)?.toString().orEmpty()
        return "$pkg|$id|$cls"
    }

    private fun isContinuation(old: String, new: String): Boolean {
        val max = minOf(old.length, new.length)
        var prefix = 0
        while (prefix < max && old[prefix] == new[prefix]) prefix++
        var suffix = 0
        while (suffix < max - prefix &&
            old[old.length - 1 - suffix] == new[new.length - 1 - suffix]
        ) suffix++
        val allowedDifference = maxOf(3, max / 4)
        return prefix + suffix >= max - allowedDifference
    }

    private fun ownKeyboardIsShowing(): Boolean {
        return try {
            val windowList = windows ?: return false
            windowList.any { w ->
                w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    w.root?.packageName?.toString() == packageName
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun logRawDebug(pkg: String, reason: String) {
        scope.launch {
            AppDatabase.get(applicationContext).activityDao().insert(
                ActivityEntry(
                    type = "debug_raw",
                    source = pkg,
                    content = reason,
                    timestamp = System.currentTimeMillis()
                )
            )
        }
    }

    private fun flush() {
        handler.removeCallbacks(flushRunnable)
        val text = pendingText.trim()
        val pkg = pendingPackage
        pendingText = ""
        pendingPackage = null
        pendingFieldKey = null
        if (text.isBlank() || pkg == null) return

        scope.launch {
            AppDatabase.get(applicationContext).activityDao().insert(
                ActivityEntry(
                    type = "typed",
                    source = pkg,
                    content = text,
                    timestamp = System.currentTimeMillis()
                )
            )
        }
    }

    override fun onInterrupt() {
        flush()
    }

    override fun onDestroy() {
        flush()
        super.onDestroy()
    }
}
