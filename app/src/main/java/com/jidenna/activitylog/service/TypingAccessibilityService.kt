package com.jidenna.activitylog.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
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
 * Guards against false positives:
 *  - Scrolling suppresses the scan for a short cooldown (a recycled list
 *    row's text changing as you scroll looks identical to real typing).
 *  - A screen with more than a handful of text nodes is treated as a list,
 *    not a keypad, and skipped entirely.
 *  - Each node's on-screen position is part of its identity key, and a node
 *    is only ever compared against a COMPLETE previous pass, never against
 *    values written earlier in the same pass. Without this, several sibling
 *    buttons sharing no id and the same class (common in toolbars like a
 *    screenshot editor or a smart sidebar) could collide onto the same key
 *    and look like one field rapidly changing text as the scan walked past
 *    each of them in turn.
 *
 * Polling cadence for the content-changed fallback:
 *  - TYPE_WINDOW_CONTENT_CHANGED fires very frequently on some screens
 *    (chat "typing…" indicators, timestamps, read receipts) for reasons
 *    that have nothing to do with text entry. The old approach reset a
 *    single delayed check on every such event, so on a screen chatty
 *    enough to fire faster than the check's own delay, the check could be
 *    pushed back indefinitely and never actually run while you were
 *    actively typing. Instead: a check is scheduled once per burst
 *    (never re-armed by later events in the same burst), and while
 *    content keeps changing, checkFocusedField() re-schedules itself at a
 *    fixed cadence so sustained typing still gets sampled regularly,
 *    without ever starving.
 *
 * First-appearance text on custom (node-scan) fields:
 *  - The node-scan fallback (used for custom-drawn keypads that don't
 *    produce standard focus/text-changed events) used to only commit a
 *    field's text when it differed from a PREVIOUS snapshot of that same
 *    field. The very first time a field goes from empty/absent to having
 *    text, there is no previous snapshot yet, so that first entry was only
 *    used to seed the baseline and was never logged — it took a second
 *    edit to that same field before anything was captured. That's why
 *    typing right when you opened such a screen could be missed while
 *    typing further in on the same screen worked fine. Fixed by treating
 *    "no previous value" the same as "previous value was empty", so the
 *    first appearance of text is captured too. Trade-off: a screen that
 *    already shows real (non-typed) text the first time it's scanned —
 *    e.g. a pre-filled amount — will now also be logged once as "typed"
 *    the first time that screen is seen, since this service can't tell
 *    pre-filled content from freshly typed content on first sight.
 *
 * Apps that render their keypad with FLAG_SECURE or draw it on a canvas with
 * no accessible text (common in banking/fintech apps, by design, as
 * anti-fraud hardening) cannot be captured by this or any accessibility-based
 * approach, and this service does not attempt to work around that. The same
 * is true of input fields inside a WebView, or Jetpack Compose fields that
 * don't populate accessibility semantics — there is no node or event for
 * this service to read in either case.
 *
 * DEBUG_RAW_CAPTURE: diagnostic-only. Leave false.
 */
class TypingAccessibilityService : AccessibilityService() {

    companion object {
        private const val DEBUG_RAW_CAPTURE = false
        private const val SCROLL_COOLDOWN_MS = 1200L
        private const val MAX_TEXT_NODES_FOR_SCAN = 25
    }

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO)

    private var pendingPackage: String? = null
    private var pendingFieldKey: String? = null
    private var pendingText: String = ""

    private var baselineKey: String? = null
    private var baselineText: String = ""

    // Snapshot of text per node, as of the last COMPLETE scan pass per app.
    private val lastSeenText = mutableMapOf<String, String>()
    private val reportedNoTextApps = mutableSetOf<String>()

    private var lastScrollTime = 0L
    private var lastContentEventTime = 0L

    private val flushRunnable = Runnable { flush() }
    private val contentCheckRunnable = Runnable { checkFocusedField() }
    private val flushDelayMs = 1500L
    private val contentCheckDelayMs = 400L

    // How long after the last content-changed event we keep re-polling at
    // contentCheckDelayMs. A few multiples of the delay itself is enough to
    // ride out a burst of typing without polling forever once it stops.
    private val activePollWindowMs = contentCheckDelayMs * 3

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
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                lastScrollTime = System.currentTimeMillis()
                val pkg = event.packageName?.toString()
                if (pkg != null) clearSeenTextFor(pkg)
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                lastContentEventTime = System.currentTimeMillis()
                // Schedule a check only if one isn't already pending. Do
                // NOT remove+repost here — that's what caused starvation
                // on screens that fire this event faster than the delay.
                if (!handler.hasCallbacks(contentCheckRunnable)) {
                    handler.postDelayed(contentCheckRunnable, contentCheckDelayMs)
                }
            }
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString()
                if (pkg != pendingPackage) flush()
            }
        }
    }

    private fun clearSeenTextFor(pkg: String) {
        val prefix = "$pkg|"
        lastSeenText.keys.filter { it.startsWith(prefix) }.forEach { lastSeenText.remove(it) }
    }

    private fun checkFocusedField() {
        try {
            if (ownKeyboardIsShowing()) return
            if (System.currentTimeMillis() - lastScrollTime < SCROLL_COOLDOWN_MS) return

            val root = rootInActiveWindow ?: return
            val pkg = root.packageName?.toString() ?: return
            if (pkg == packageName) return

            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: findEditable(root)
            if (focused != null && focused.isEditable && !focused.isPassword) {
                handleField(pkg, focused, null, certainChange = true)
                return
            }

            val nodeCount = countTextNodes(root, 0, MAX_TEXT_NODES_FOR_SCAN + 1)
            if (nodeCount > MAX_TEXT_NODES_FOR_SCAN) return

            // Collect a complete snapshot for this pass first, then compare
            // it against the previous complete snapshot — never against
            // values being written earlier in this same pass.
            val snapshot = linkedMapOf<String, String>()
            collectTextNodes(pkg, root, snapshot)

            for ((key, text) in snapshot) {
                val prev = lastSeenText[key].orEmpty()
                // No previous snapshot (prev == "") is treated the same as
                // "previously empty" — a field's first appearance with text
                // is a capture-worthy change, not just a baseline to seed.
                if (prev != text) {
                    commitText(pkg, key, text)
                }
            }

            clearSeenTextFor(pkg)
            lastSeenText.putAll(snapshot)

            if (snapshot.isEmpty() && DEBUG_RAW_CAPTURE && pkg !in reportedNoTextApps) {
                reportedNoTextApps.add(pkg)
                logRawDebug(pkg, "no-text-nodes-anywhere-on-screen")
            }
        } catch (e: Exception) {
            // Window can vanish at any time; ignore.
        } finally {
            // Keep sampling at a fixed cadence while content is still
            // actively changing (sustained typing), rather than only
            // reacting to a single event burst. This never re-arms itself
            // indefinitely — it stops once activePollWindowMs passes with
            // no further content-changed events.
            if (System.currentTimeMillis() - lastContentEventTime < activePollWindowMs) {
                handler.postDelayed(contentCheckRunnable, contentCheckDelayMs)
            }
        }
    }

    private fun countTextNodes(node: AccessibilityNodeInfo?, depth: Int, cap: Int): Int {
        if (node == null || depth > 25) return 0
        var count = if (!node.text.isNullOrEmpty()) 1 else 0
        if (count >= cap) return count
        for (i in 0 until node.childCount) {
            count += countTextNodes(node.getChild(i), depth + 1, cap - count)
            if (count >= cap) return count
        }
        return count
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

    /** Collects every node's current text, keyed by id + class + on-screen
     *  position, so distinct sibling nodes never collide onto one key. */
    private fun collectTextNodes(
        pkg: String,
        node: AccessibilityNodeInfo?,
        out: MutableMap<String, String>,
        depth: Int = 0
    ) {
        if (node == null || depth > 25) return

        if (!node.isPassword) {
            val raw = node.text?.toString()
            if (!raw.isNullOrEmpty()) {
                val hint = node.hintText?.toString()
                val text = if (!hint.isNullOrEmpty() && raw == hint) "" else raw
                if (text.isNotEmpty()) {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    val key = "$pkg|${node.viewIdResourceName.orEmpty()}|${node.className}|" +
                        "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}"
                    out[key] = text
                }
            }
        }

        for (i in 0 until node.childCount) {
            collectTextNodes(pkg, node.getChild(i), out, depth + 1)
        }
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

        commitText(pkg, key, text)
    }

    /** Shared ending logic: decides whether this text/key update should
     *  start, extend, or flush the pending "typed" entry. */
    private fun commitText(pkg: String, key: String, text: String) {
        if (pkg == packageName) return
        if (ownKeyboardIsShowing()) return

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
