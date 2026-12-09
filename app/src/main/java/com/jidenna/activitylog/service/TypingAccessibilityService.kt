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
 * Captures typed text system-wide: Gboard, in-app keyboards (any app, via
 * normal text-changed events on a real EditText-style field), and custom
 * display-only keypads (dialer, PIN pads) for a small, explicit allowlist
 * of apps only (see GENERIC_KEYPAD_PACKAGES).
 *
 * For a known set of messaging apps, also tries to detect the conversation
 * / contact name shown on screen at the moment you send, and labels the
 * entry "To: <name> — <message>" so sent messages show who they went to,
 * matching NotifCaptureService's "From: <name> — <message>" for received
 * ones. Detection is best-effort: if no name can be found, the message is
 * still logged, just without the "To:" prefix.
 */
class TypingAccessibilityService : AccessibilityService() {

    companion object {
        private const val DEBUG_RAW_CAPTURE = false
        private const val SCROLL_COOLDOWN_MS = 1200L
        private const val MAX_TEXT_NODES_FOR_SCAN = 25

        // Apps confirmed to need the "no real input field" scan fallback.
        // Everything else only gets normal text-field capture.
        private val GENERIC_KEYPAD_PACKAGES = setOf(
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.dialer",
            "com.android.contacts",
            "com.google.android.contacts",
            "com.miui.contacts",
            "com.oneplus.dialer",
            "com.oppo.dialer",
            "com.coloros.phonemanager"
        )

        // Apps where we attempt to detect "who this was sent to" from the
        // on-screen conversation title. Restricted to known messaging apps
        // so a browser search bar, for instance, never gets a bogus "To:".
        private val MESSAGING_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.google.android.apps.messaging",
            "org.telegram.messenger",
            "com.facebook.orca",
            "com.instagram.android",
            "org.thoughtcrime.securesms"
        )

        // Known exact view IDs for the conversation/contact title, where we
        // know them. Apps not listed here fall back to a generic toolbar
        // title search instead.
        private val CONVERSATION_TITLE_IDS = mapOf(
            "com.whatsapp" to "com.whatsapp:id/conversation_contact_name",
            "com.whatsapp.w4b" to "com.whatsapp.w4b:id/conversation_contact_name"
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO)

    private var pendingPackage: String? = null
    private var pendingFieldKey: String? = null
    private var pendingText: String = ""

    private var baselineKey: String? = null
    private var baselineText: String = ""

    // Tracks last-seen text per node, keyed loosely, so we can tell a real
    // display-field change from a static button label. Only used for
    // GENERIC_KEYPAD_PACKAGES now.
    private val lastSeenText = mutableMapOf<String, String>()
    private val reportedNoTextApps = mutableSetOf<String>()

    private var lastScrollTime = 0L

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
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                lastScrollTime = System.currentTimeMillis()
                val pkg = event.packageName?.toString()
                if (pkg != null) clearSeenTextFor(pkg)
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

    private fun clearSeenTextFor(pkg: String) {
        val prefix = "$pkg|"
        lastSeenText.keys.filter { it.startsWith(prefix) }.forEach { lastSeenText.remove(it) }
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

            // No real EditText-style field. Only fall back to scanning every
            // text node for a small, confirmed allowlist of apps (dialer,
            // PIN-style keypads) — never for arbitrary third-party apps,
            // since ordinary navigation or live content updates look
            // identical to "typed text" from the accessibility API's view.
            if (pkg !in GENERIC_KEYPAD_PACKAGES) return
            if (System.currentTimeMillis() - lastScrollTime < SCROLL_COOLDOWN_MS) return

            val nodeCount = countTextNodes(root, 0, MAX_TEXT_NODES_FOR_SCAN + 1)
            if (nodeCount > MAX_TEXT_NODES_FOR_SCAN) return

            val foundAnyText = scanForTextChanges(pkg, root)
            if (!foundAnyText && DEBUG_RAW_CAPTURE && pkg !in reportedNoTextApps) {
                reportedNoTextApps.add(pkg)
                logRawDebug(pkg, "no-text-nodes-anywhere-on-screen")
            }
        } catch (e: Exception) {
            // Window can vanish at any time; ignore.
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

    /**
     * Walks every node on screen. For each one that exposes non-empty text,
     * compares it against what we last saw for that same node. If it changed,
     * treats it as newly "typed" text. Returns true if at least one text node
     * existed anywhere (used only to detect the hard no-accessible-text case).
     * Only called for GENERIC_KEYPAD_PACKAGES.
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

    /** Best-effort lookup of the conversation/contact name on screen, used
     *  to label sent messages as "To: <name>". Tries a known exact view ID
     *  first (confirmed for WhatsApp), then falls back to the first text
     *  found inside a Toolbar/ActionBar-like view for other messaging apps. */
    private fun findConversationTitle(pkg: String, root: AccessibilityNodeInfo): String? {
        CONVERSATION_TITLE_IDS[pkg]?.let { id ->
            val found = root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull()?.text?.toString()
            if (!found.isNullOrBlank()) return found
        }
        return findToolbarTitle(root, 0)
    }

    private fun findToolbarTitle(node: AccessibilityNodeInfo?, depth: Int): String? {
        if (node == null || depth > 15) return null
        val cls = node.className?.toString().orEmpty()
        if (cls.contains("Toolbar", ignoreCase = true) || cls.contains("ActionBar", ignoreCase = true)) {
            for (i in 0 until node.childCount) {
                val childText = node.getChild(i)?.text?.toString()
                if (!childText.isNullOrBlank()) return childText
            }
        }
        for (i in 0 until node.childCount) {
            val found = findToolbarTitle(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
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

        val finalContent = if (pkg in MESSAGING_PACKAGES) {
            val title = try {
                rootInActiveWindow?.let { findConversationTitle(pkg, it) }
            } catch (e: Exception) {
                null
            }
            if (!title.isNullOrBlank()) "To: $title — $text" else text
        } else {
            text
        }

        scope.launch {
            AppDatabase.get(applicationContext).activityDao().insert(
                ActivityEntry(
                    type = "typed",
                    source = pkg,
                    content = finalContent,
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
