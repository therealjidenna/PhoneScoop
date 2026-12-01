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
 * (dialer, PIN pads, etc), and our own LoggingKeyboardService.
 *
 * DEBUG_RAW_CAPTURE (temporary): when true, any app whose field we can't
 * read normally (blank text, not editable, etc) gets a raw diagnostic entry
 * logged instead, type = "debug_raw", so we can see exactly what Android is
 * handing over for that app's custom keyboard. Set back to false once done.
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
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val pkg = event.packageName?.toString()
                if (DEBUG_RAW_CAPTURE && pkg != null && pkg != packageName && !ownKeyboardIsShowing()) {
                    logRawDebug(pkg, event.source, event, "clicked")
                }
                handler.removeCallbacks(contentCheckRunnable)
                handler.postDelayed(contentCheckRunnable, contentCheckDelayMs)
            }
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

            val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditable(root)

            if (node == null) {
                if (DEBUG_RAW_CAPTURE) logRawDebug(pkg, root, null, "no-editable-found")
                return
            }
            if (!node.isEditable || node.isPassword) {
                if (DEBUG_RAW_CAPTURE) logRawDebug(pkg, node, null, "found-but-not-editable")
                return
            }
            handleField(pkg, node, null, certainChange = true)
        } catch (e: Exception) {
            // Window can vanish at any time; ignore.
        }
    }

    private fun findEditable(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 12) return null
        if (node.isEditable && !node.isPassword) return node
        for (i in 0 until node.childCount) {
            val found = findEditable(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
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
            else if (DEBUG_RAW_CAPTURE) logRawDebug(pkg, source, event, "blank-text")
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

    /** Logs what Android actually gave us for a field we couldn't read normally,
     *  so we can see why (not editable, no text, hidden from accessibility, etc). */
    private fun logRawDebug(pkg: String, node: AccessibilityNodeInfo?, event: AccessibilityEvent?, reason: String) {
        val summary = buildString {
            append("reason=").append(reason)
            append(" class=").append((node?.className ?: event?.className)?.toString().orEmpty())
            append(" viewId=").append(node?.viewIdResourceName.orEmpty())
            append(" editable=").append(node?.isEditable)
            append(" important=").append(node?.isImportantForAccessibility)
            append(" visible=").append(node?.isVisibleToUser)
            append(" text='").append(node?.text).append("'")
            append(" hint='").append(node?.hintText).append("'")
            append(" eventText='").append(event?.text?.joinToString()).append("'")
        }
        scope.launch {
            AppDatabase.get(applicationContext).activityDao().insert(
                ActivityEntry(
                    type = "debug_raw",
                    source = pkg,
                    content = summary,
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
