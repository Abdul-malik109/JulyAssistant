package com.july.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Hands and eyes for July.
 *
 * The service is deliberately conservative: it refuses password/credential
 * fields, refuses taps on payment labels, and refuses to type into an app that
 * ActionPolicy considers sensitive. AssistantService also checks the policy
 * before calling in here, so there are two independent layers.
 */
class JulyAccessibilityService : AccessibilityService() {

    private var lastForegroundPackage: String? = null

    // ------------------------------------------------------------------ package access

    /**
     * Lets July interact with an app the user just asked it to open.
     * Payment/banking packages are never added.
     */
    fun allowPackage(pkg: String) {
        if (pkg.isBlank() || ActionPolicy.isSensitivePackage(pkg)) return
        val info = serviceInfo ?: return
        val names = info.packageNames?.toMutableSet() ?: mutableSetOf()
        if (names.add(pkg)) {
            info.packageNames = names.toTypedArray()
            serviceInfo = info
            Log.d(TAG, "Allowed accessibility for $pkg")
        }
    }

    fun currentPackage(): String? = rootInActiveWindow?.packageName?.toString()

    /**
     * Flattens the active window into interactive nodes for the diagnostic
     * flight recorder. This is a bounded, read-only dump: at most 120 visible
     * nodes, never any stored files or images.
     */
    fun diagnosticTree(): List<DiagnosticLogger.Node> {
        val root = rootInActiveWindow ?: return emptyList()
        // Keep the privacy gate accurate: the screen that is visible now is the
        // one whose text must be suppressed, even if the command began elsewhere.
        root.packageName?.toString()?.let { pkg ->
            DiagnosticLogger.current?.foregroundPackage = pkg
        }
        val out = mutableListOf<DiagnosticLogger.Node>()
        collectDiagnosticNodes(root, out, 0, parentClickable = false)
        return out.take(120)
    }

    private fun collectDiagnosticNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<DiagnosticLogger.Node>,
        depth: Int,
        parentClickable: Boolean
    ) {
        if (depth > 40 || out.size >= 120) return
        if (!node.isVisibleToUser) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val clickable = node.isClickable
        val interesting = text.isNotEmpty() || desc.isNotEmpty() ||
            clickable || node.isEditable || node.isScrollable || node.isCheckable
        if (interesting) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                out.add(
                    DiagnosticLogger.Node(
                        index = out.size,
                        className = node.className?.toString().orEmpty(),
                        viewId = node.viewIdResourceName,
                        text = text,
                        contentDescription = desc,
                        left = r.left,
                        top = r.top,
                        right = r.right,
                        bottom = r.bottom,
                        clickable = clickable,
                        checked = node.isChecked,
                        editable = node.isEditable,
                        scrollable = node.isScrollable,
                        parentClickable = parentClickable,
                        password = node.isPassword
                    )
                )
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectDiagnosticNodes(child, out, depth + 1, clickable)
        }
    }

    /**
     * Browsers render page content inside a virtual WebView tree that
     * findAccessibilityNodeInfosByText often cannot see. Their nodes also
     * advertise clickable but silently ignore ACTION_CLICK, so taps need a
     * coordinate gesture instead.
     */
    private fun isBrowserPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val p = pkg.lowercase()
        return p in BROWSER_PACKAGES || p.contains("chrome") || p.contains("browser")
    }

    private fun isWebViewNode(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString() ?: ""
        return cls.contains("WebView", ignoreCase = true)
    }

    /** Nearest clickable node at or above [node], used for gesture taps. */
    private fun nearestClickable(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 6) {
            if (n.isClickable) return n
            n = n.parent
            hops++
        }
        return node
    }

    /** Waits until the visible text stops changing, for multi-step commands. */
    fun waitForScreenSettle(timeoutMs: Long = 4000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = ""
        var stableSince = 0L
        while (System.currentTimeMillis() < deadline) {
            val signature = runCatching { screenTexts(30).joinToString("|") }.getOrDefault("")
            val now = System.currentTimeMillis()
            if (signature == last) {
                if (stableSince > 0 && now - stableSince >= 300) return true
            } else {
                last = signature
                stableSince = now
            }
            Thread.sleep(100)
        }
        return false
    }

    fun waitForPackage(pkg: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (currentPackage() == pkg) return true
            Thread.sleep(150)
        }
        return false
    }

    /** Waits for any of [pkgs], for apps with a separate work/Business package. */
    fun waitForPackageAny(pkgs: List<String>, timeoutMs: Long): Boolean {
        if (pkgs.isEmpty()) return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (currentPackage() in pkgs) return true
            Thread.sleep(150)
        }
        return false
    }

    /**
     * Visible text from the top third of the screen only. Used to confirm that
     * WhatsApp is showing the intended chat without matching message bubbles.
     */
    fun topScreenTexts(): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val metrics = resources.displayMetrics
        val cutoff = metrics.heightPixels * 0.38f
        val out = mutableListOf<String>()
        collectTopTexts(root, out, cutoff, 60)
        return out.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun collectTopTexts(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        cutoff: Float,
        max: Int
    ) {
        if (out.size >= max) return
        if (node.isVisibleToUser) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.top < cutoff) {
                node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
                node.contentDescription?.toString()?.takeIf { it.isNotBlank() && it.length > 2 }
                    ?.let { out.add(it) }
            }
        }
        for (i in 0 until node.childCount) {
            if (out.size >= max) return
            val child = node.getChild(i) ?: continue
            collectTopTexts(child, out, cutoff, max)
        }
    }

    /**
     * True when the chat header shows one of [names] or the last 10 digits of
     * the phone number. Status text such as "online" or "last seen" is ignored.
     */
    fun whatsAppChatMatches(names: List<String>, digits: String): Boolean {
        val texts = topScreenTexts()
        if (texts.isEmpty()) return false
        val wants = names.map { it.trim() }.filter { it.length > 1 }
        for (line in texts) {
            val low = line.lowercase()
            if (low == "online" || low.contains("last seen") || low.contains("typing")) continue
            if (wants.any { line.contains(it, ignoreCase = true) }) return true
        }
        val tail = digits.filter { it.isDigit() }.takeLast(10)
        if (tail.length >= 7) {
            val joined = texts.joinToString(" ").filter { it.isDigit() }
            if (joined.contains(tail)) return true
        }
        return false
    }

    // ------------------------------------------------------------------ screen reading

    fun screenTexts(maxLines: Int = 80): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<String>()
        collectTexts(root, out, maxLines)
        return out.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(maxLines)
    }

    fun readScreenTexts(maxLines: Int): List<String> =
        screenTexts(160)
            .filter { it.length in 15..160 && !it.contains("http", ignoreCase = true) }
            .take(maxLines)

    /**
     * One blocking JPEG frame of the current display, for the vision tool.
     * Android 11+ accessibility screenshot API; no extra permission dialog.
     * Scaled to at most [maxWidth] px so a 4 GB phone never holds a full-res
     * bitmap (and the upload stays small).
     */
    fun takeScreenshotJpeg(maxWidth: Int = 720, quality: Int = 70): ByteArray? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        var bytes: ByteArray? = null
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        val buffer = result.hardwareBuffer
                        try {
                            val full = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                            if (full != null) {
                                val scaled = if (full.width > maxWidth) {
                                    val h = (full.height.toLong() * maxWidth / full.width).toInt()
                                        .coerceAtLeast(1)
                                    Bitmap.createScaledBitmap(full, maxWidth, h, true)
                                } else {
                                    full
                                }
                                val out = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                                if (scaled !== full) scaled.recycle()
                                full.recycle()
                                bytes = out.toByteArray()
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Screenshot encode failed", e)
                        } finally {
                            runCatching { buffer.close() }
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "Screenshot failed: $errorCode")
                        latch.countDown()
                    }
                }
            )
            latch.await(2500, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "Screenshot request failed", e)
        }
        return bytes
    }

    // ------------------------------------------------------------------ screen safety facts

    /** Snapshot of everything ActionPolicy needs to judge the current screen. */
    data class ScreenFacts(
        val packageName: String?,
        val texts: List<String>,
        val hasPasswordField: Boolean,
        val digitButtons: Int
    )

    fun facts(): ScreenFacts {
        val root = rootInActiveWindow
        if (root == null) return ScreenFacts(currentPackage(), emptyList(), false, 0)
        val texts = mutableListOf<String>()
        collectTexts(root, texts, 120)
        var password = false
        var digits = 0
        scanSafety(root, { node -> if (isPasswordNode(node)) password = true }, { digits++ })
        return ScreenFacts(
            root.packageName?.toString(),
            texts.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            password,
            digits
        )
    }

    fun hasPasswordFieldOnScreen(): Boolean {
        val root = rootInActiveWindow ?: return false
        var password = false
        scanSafety(root, { node -> if (isPasswordNode(node)) password = true }, {})
        return password
    }

    fun digitButtonCount(): Int {
        val root = rootInActiveWindow ?: return 0
        var digits = 0
        scanSafety(root, {}, { digits++ })
        return digits
    }

    /** True when this screen asks for a PIN/OTP/password, including custom pads. */
    fun secretEntryDetected(): Boolean {
        val f = facts()
        return ActionPolicy.secretEntryScreen(f.texts, f.hasPasswordField, f.digitButtons)
    }

    private fun scanSafety(
        node: AccessibilityNodeInfo,
        onNode: (AccessibilityNodeInfo) -> Unit,
        onDigit: () -> Unit
    ) {
        if (!node.isVisibleToUser) return
        onNode(node)
        val label = node.text?.toString()?.trim()
            ?: node.contentDescription?.toString()?.trim()
            ?: ""
        if (label.length == 1 && label[0].isDigit() && node.isClickable) onDigit()
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            scanSafety(child, onNode, onDigit)
        }
    }

    private fun collectTexts(node: AccessibilityNodeInfo, out: MutableList<String>, max: Int) {
        if (out.size >= max) return
        if (node.isVisibleToUser) {
            node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            node.contentDescription?.toString()?.takeIf { it.isNotBlank() && it.length > 2 }?.let { out.add(it) }
        }
        for (i in 0 until node.childCount) {
            if (out.size >= max) return
            val child = node.getChild(i) ?: continue
            collectTexts(child, out, max)
        }
    }

    // ------------------------------------------------------------------ tapping

    /** Type the name in the app's search box, then click the result. */
    private fun searchAndClick(target: String, allowRisky: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val box = findFirstEditText(root) ?: return false
        if (!setText(box, target)) return false
        Thread.sleep(1500) // let results load
        val ok = clickOnText(target, allowRisky)
        // clear the search box so the app isn't left filtered
        try {
            rootInActiveWindow?.let { findFirstEditText(it) }?.let { setText(it, "") }
        } catch (_: Exception) {
        }
        return ok
    }

    fun searchAndClickBlocking(target: String, maxScrolls: Int = 2): Boolean {
        if (searchAndClick(target, allowRisky = true)) return true
        for (i in 0..maxScrolls) {
            val root = rootInActiveWindow ?: return false
            val list = findScrollable(root) ?: return false
            if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return false
            Thread.sleep(500)
            if (clickOnText(target, allowRisky = true)) return true
        }
        return false
    }

    /**
     * Opens an app's search tab (Instagram, YouTube…), types [query] into the
     * search field and submits it. Call from a worker thread.
     */
    fun searchInAppBlocking(query: String): Boolean {
        if (query.isBlank()) return false
        var root = rootInActiveWindow ?: return false
        // Instagram and similar apps only reveal the search field after the
        // bottom "Search and explore" tab is tapped.
        if (findFirstEditText(root) == null) {
            findSearchControl(root)?.let {
                tapNode(it)
                Thread.sleep(700)
            }
        }
        root = rootInActiveWindow ?: return false
        var box = focusedEditable(root) ?: findFirstEditText(root)
        if (box == null) {
            findSearchControl(root)?.let {
                tapNode(it)
                Thread.sleep(700)
            }
            root = rootInActiveWindow ?: return false
            box = focusedEditable(root) ?: findFirstEditText(root)
        }
        val firstBox = box ?: return false
        if (isPasswordNode(firstBox)) return false
        tapNode(firstBox)
        Thread.sleep(250)
        root = rootInActiveWindow ?: return false
        val field = focusedEditable(root) ?: findFirstEditText(root) ?: firstBox
        if (!setText(field, query)) return false
        Thread.sleep(500)
        var submitted = false
        if (Build.VERSION.SDK_INT >= 30) {
            // The real ACTION_IME_ENTER id is 0x01020054; pressing it tells the
            // focused editor to run its IME action (Echo's search, YouTube, etc.).
            submitted = field.performAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            )
        }
        if (!submitted) submitted = pressImeEnterKey()
        if (!submitted) {
            // Last resort: re-focus the editor so a keyboard "search" key exists.
            field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            submitted = pressImeEnterKey()
        }
        Thread.sleep(900)
        hideImeIfVisible()
        Thread.sleep(600)
        return true
    }

    /** Social app in-app search (Instagram/Facebook/Messenger). */
    fun searchInSocialAppBlocking(appName: String, query: String): Boolean {
        val started = SystemClock.elapsedRealtime()
        val ok = searchInAppBlocking(query)
        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "social_search",
            "$appName: $query",
            ok,
            "elapsed=${SystemClock.elapsedRealtime() - started}ms"
        )
        return ok
    }

    /**
     * Opens the messages/chats/DMs area of Instagram or Facebook, or the
     * Messenger inbox, and optionally searches inside messages for [query].
     */
    fun openSocialMessagesBlocking(appName: String, query: String? = null): Boolean {
        val diag = DiagnosticLogger.current
        val started = SystemClock.elapsedRealtime()
        val q = query?.trim().orEmpty()
        var opened = false
        if (appName.equals("Messenger", ignoreCase = true) ||
            currentPackage() == SocialAppAssistant.MESSENGER
        ) {
            opened = true
        } else {
            val labels = listOf(
                "Messages", "Direct messages", "DMs", "Chats", "Inbox",
                "Messenger", "Message"
            )
            for (label in labels) {
                if (clickDescriptionBlocking(label, tries = 2) ||
                    clickOnTextBlocking(label, maxScrolls = 0, allowRisky = true)
                ) {
                    opened = true
                    break
                }
            }
        }
        Thread.sleep(900)
        var searched = false
        if (opened && q.isNotEmpty()) {
            searched = searchInAppBlocking(q)
        }
        val hay = screenTexts().joinToString(" ").lowercase(Locale.US)
        val verified = opened && (
            appName.equals("Messenger", ignoreCase = true) ||
                currentPackage() == SocialAppAssistant.MESSENGER ||
                searched ||
                Regex("\\b(?:messages?|chats?|dms?|inbox|direct\\s+messages?)\\b")
                    .containsMatchIn(hay)
            )
        DiagnosticLogger.action(
            diag,
            "social_messages",
            if (q.isEmpty()) appName else "$appName: $q",
            verified,
            "opened=$opened searched=$searched elapsed=${SystemClock.elapsedRealtime() - started}ms"
        )
        return verified
    }

    /** Play Store search-only flow; never taps Install/Update/Buy. */
    fun searchPlayStoreBlocking(query: String): Boolean {
        val started = SystemClock.elapsedRealtime()
        val ok = searchInAppBlocking(query)
        val diag = DiagnosticLogger.current
        DiagnosticLogger.action(
            diag,
            "play_store_search",
            query,
            ok,
            "search-only; elapsed=${SystemClock.elapsedRealtime() - started}ms"
        )
        DiagnosticLogger.action(
            diag,
            "play_store_guard",
            "Install/Update/Buy",
            false,
            "never tapped automatically; search-only"
        )
        return ok
    }

    /** Swiggy/Zomato search-only flow; never taps cart/checkout/pay/order. */
    fun searchFoodAppBlocking(appName: String, query: String): Boolean {
        val started = SystemClock.elapsedRealtime()
        val ok = searchInAppBlocking(query)
        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "food_search",
            "$appName: $query",
            ok,
            "search-only; elapsed=${SystemClock.elapsedRealtime() - started}ms"
        )
        return ok
    }

    /** Chrome/Google in-app search used by Batch 3 browser search. */
    fun searchInBrowserAppBlocking(appName: String, query: String): Boolean {
        val started = SystemClock.elapsedRealtime()
        val ok = searchInAppBlocking(query)
        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "browser_search",
            "$appName: $query",
            ok,
            "elapsed=${SystemClock.elapsedRealtime() - started}ms"
        )
        return ok
    }

    /** Finds the main browser tab switcher button. */
    private fun openBrowserTabSwitcherBlocking(): Boolean {
        val labels = listOf(
            "Switch or close tabs", "Tab switcher", "Show tabs", "Open tabs",
            "Tabs", "All tabs"
        )
        for (label in labels) {
            if (clickDescriptionBlocking(label, tries = 2) ||
                clickOnTextBlocking(label, maxScrolls = 0, allowRisky = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun collectBrowserTabItems(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0
    ) {
        if (depth > 32) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = listOf(text, desc).filter { it.isNotEmpty() }.joinToString(" ")
            val low = label.lowercase(Locale.US)
            val excluded = low.contains("new tab") || low.contains("close tab") ||
                low.contains("menu") || low.contains("more options") ||
                low.contains("switch or close") || low.contains("tab switcher") ||
                low.contains("close all") || low.contains("incognito")
            if (!excluded && label.length in 2..120) {
                val clickable = nearestClickable(node)
                if (clickable != null && clickable.isClickable) {
                    val r = Rect()
                    clickable.getBoundsInScreen(r)
                    if (r.width() > 40 && r.height() > 30) out.add(clickable)
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectBrowserTabItems(child, out, depth + 1)
        }
    }

    private fun browserTabItems(): List<AccessibilityNodeInfo> {
        val root = rootInActiveWindow ?: return emptyList()
        val raw = mutableListOf<AccessibilityNodeInfo>()
        collectBrowserTabItems(root, raw)
        return raw.distinctBy {
            val r = Rect()
            it.getBoundsInScreen(r)
            "${r.left},${r.top},${r.right},${r.bottom}"
        }.sortedWith(compareBy({ it.let { n -> Rect().also { r -> n.getBoundsInScreen(r) }.top } },
            { it.let { n -> Rect().also { r -> n.getBoundsInScreen(r) }.left } }))
    }

    /**
     * Browser tab management for Chrome/Google: new, switch, next, previous
     * or close. Never touches history, cache, cookies or site data.
     */
    fun browserTabBlocking(action: String, target: String = "", index: Int = 0): Boolean {
        val diag = DiagnosticLogger.current
        val started = SystemClock.elapsedRealtime()
        val act = action.trim().lowercase(Locale.US)
        var ok = false
        var reason = ""
        when (act) {
            "new" -> {
                ok = clickDescriptionBlocking("New tab", tries = 2) ||
                    clickOnTextBlocking("New tab", maxScrolls = 0, allowRisky = true) ||
                    clickDescriptionBlocking("Open a new tab", tries = 1)
                if (!ok) {
                    // Chrome overflow menu fallback.
                    if (clickDescriptionBlocking("More options", tries = 2) ||
                        clickDescriptionBlocking("Menu", tries = 2)
                    ) {
                        Thread.sleep(500)
                        ok = clickOnTextBlocking("New tab", maxScrolls = 1, allowRisky = true) ||
                            clickDescriptionBlocking("New tab", tries = 2)
                    }
                }
                if (!ok) reason = "no New tab control found"
                if (ok) Thread.sleep(900)
            }
            "switch", "next", "previous" -> {
                if (openBrowserTabSwitcherBlocking()) {
                    Thread.sleep(800)
                    when (act) {
                        "switch" -> {
                            val root = rootInActiveWindow
                            var node: AccessibilityNodeInfo? = null
                            if (target.isNotBlank() && root != null) {
                                node = findNodeByText(root, target)
                                    ?: findNodeByDescriptionContains(root, target)
                                    ?: findNodeByText(root, target, exact = false)
                            }
                            if (node == null && index > 0) {
                                node = browserTabItems().getOrNull(index - 1)
                            }
                            if (node != null) {
                                ok = tapNode(node)
                                if (!ok) reason = "matched tab could not be tapped"
                            } else {
                                reason = "no tab matched target='$target' index=$index"
                            }
                        }
                        else -> {
                            val items = browserTabItems()
                            val pick = if (act == "next") {
                                items.getOrNull(1) ?: items.firstOrNull()
                            } else {
                                items.lastOrNull()
                            }
                            if (pick != null) {
                                ok = tapNode(pick)
                                if (!ok) reason = "tab item could not be tapped"
                            } else {
                                reason = "tab switcher showed no tabs"
                            }
                        }
                    }
                    if (ok) Thread.sleep(900)
                } else {
                    reason = "tab switcher button not found"
                }
            }
            "close" -> {
                if (openBrowserTabSwitcherBlocking()) {
                    Thread.sleep(800)
                    ok = clickDescriptionBlocking("Close tab", tries = 2) ||
                        clickOnTextBlocking("Close tab", maxScrolls = 0, allowRisky = true) ||
                        clickDescriptionBlocking("Close current tab", tries = 1)
                    if (!ok) {
                        val items = browserTabItems()
                        if (items.isNotEmpty() && clickDescriptionBlocking("Close", tries = 2)) {
                            ok = true
                        }
                    }
                    if (!ok) reason = "no Close tab control found"
                    if (ok) Thread.sleep(900)
                } else {
                    reason = "tab switcher button not found"
                }
            }
            else -> reason = "unsupported tab action: $act"
        }
        DiagnosticLogger.action(
            diag,
            "browser_tab",
            listOf(act, target, index.toString()).filter { it.isNotBlank() && it != "0" }
                .joinToString(" "),
            ok,
            if (ok) "elapsed=${SystemClock.elapsedRealtime() - started}ms"
            else "$reason elapsed=${SystemClock.elapsedRealtime() - started}ms"
        )
        return ok
    }

    // ------------------------------------------------------------------ AI apps

    enum class AiAskResult { ASKED, NEED_CONVERSATION_CHOICE, FAILED }

    /**
     * Types [query] into ChatGPT/Gemini/Claude and explicitly submits it.
     * Standalone and reliable: launch, locate/prompt input (Accessibility then
     * Jev bottom bar), SET_TEXT with clipboard-paste fallback, then Send arrow
     * with IME Enter only as the last resort.
     */
    private fun collectChatGptUiNodes(
        node: AccessibilityNodeInfo,
        refs: MutableList<AccessibilityNodeInfo>,
        infos: MutableList<ChatGptNewChatUi.NodeInfo>,
        depth: Int
    ) {
        if (depth > 60 || refs.size >= 600) return
        refs.add(node)
        infos.add(
            ChatGptNewChatUi.NodeInfo(
                viewIdResourceName = node.viewIdResourceName.orEmpty(),
                text = node.text?.toString().orEmpty(),
                contentDescription = node.contentDescription?.toString().orEmpty(),
                className = node.className?.toString().orEmpty(),
                clickable = node.isClickable,
                visible = node.isVisibleToUser,
                editable = node.isEditable
            )
        )
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectChatGptUiNodes(child, refs, infos, depth + 1)
        }
    }

    private fun chatGptScreenSnapshot(): Pair<List<AccessibilityNodeInfo>, List<ChatGptNewChatUi.NodeInfo>> {
        val root = rootInActiveWindow ?: return emptyList<AccessibilityNodeInfo>() to
            emptyList<ChatGptNewChatUi.NodeInfo>()
        val refs = mutableListOf<AccessibilityNodeInfo>()
        val infos = mutableListOf<ChatGptNewChatUi.NodeInfo>()
        runCatching { collectChatGptUiNodes(root, refs, infos, 0) }
        return refs to infos
    }

    /**
     * Waits for the fresh ChatGPT conversation composer to appear and stop
     * changing before the query is typed, so it can never land in the old chat.
     */
    private fun waitForChatGptFreshComposerBlocking(
        diag: DiagnosticLogger.CommandContext?,
        beforeSignature: String
    ): Boolean {
        val started = SystemClock.uptimeMillis()
        var lastSignature = ""
        var stableSince = started
        while (SystemClock.uptimeMillis() - started < 3_200L) {
            val now = SystemClock.uptimeMillis()
            val texts = screenTexts(40)
            val signature = texts.joinToString("|")
            if (signature != lastSignature) {
                lastSignature = signature
                stableSince = now
            }
            val root = rootInActiveWindow
            val field = root?.let { focusedEditable(it) ?: findFirstEditText(it) }
            val usable = field != null && !isPasswordNode(field) && !isCollapsedAiInput(field)
            val changed = signature != beforeSignature
            if (usable && now - started >= 650L &&
                (changed || now - started >= 1_600L) && now - stableSince >= 200L
            ) {
                DiagnosticLogger.action(
                    diag,
                    "chatgpt_new_chat_settled",
                    "composer",
                    true,
                    "elapsed=${now - started}ms changed=$changed"
                )
                return true
            }
            Thread.sleep(180)
        }
        DiagnosticLogger.action(
            diag,
            "chatgpt_new_chat_settled",
            "composer",
            false,
            "fresh composer did not settle within 3200ms; continuing with prompt scan"
        )
        return false
    }

    /**
     * Taps ChatGPT's New chat control. Handles both a direct top-bar compose /
     * New chat button and a drawer-first layout (sidebar/menu toggle first,
     * then New chat inside the drawer). Uses ACTION_CLICK on the node or its
     * clickable ancestor and falls back to dispatchGesture. Logs the matched
     * branch/node (or the miss) as chatgpt_new_chat.
     */
    private fun openChatGptNewChatBlocking(diag: DiagnosticLogger.CommandContext?): Boolean {
        val pkg = currentPackage()
        if (pkg != "com.openai.chatgpt") {
            DiagnosticLogger.action(
                diag,
                "chatgpt_new_chat",
                "New chat",
                false,
                "missed: foreground pkg=${pkg ?: "none"}"
            )
            return false
        }
        val beforeSignature = screenTexts(40).joinToString("|")
        val deadline = SystemClock.uptimeMillis() + 2_600L
        var sidebarTapped = false
        while (SystemClock.uptimeMillis() < deadline) {
            val (refs, infos) = chatGptScreenSnapshot()
            val direct = ChatGptNewChatUi.pick(infos, ChatGptNewChatUi.Kind.DIRECT_NEW_CHAT)
            if (direct != null && direct.index in refs.indices) {
                val node = refs[direct.index]
                var tapped = tapNode(node)
                var via = "ACTION_CLICK/ancestor"
                if (!tapped) {
                    tapped = gestureTap(node)
                    via = "dispatchGesture"
                }
                DiagnosticLogger.action(
                    diag,
                    "chatgpt_new_chat",
                    direct.label.ifBlank { "New chat" },
                    tapped,
                    "branch=${if (sidebarTapped) "drawer_new_chat" else "direct_button"} " +
                        "by=${direct.matchedBy} node=$via"
                )
                if (tapped) {
                    waitForChatGptFreshComposerBlocking(diag, beforeSignature)
                    return true
                }
            } else if (!sidebarTapped) {
                val sidebar = ChatGptNewChatUi.pick(infos, ChatGptNewChatUi.Kind.SIDEBAR_TOGGLE)
                if (sidebar != null && sidebar.index in refs.indices) {
                    val node = refs[sidebar.index]
                    var tapped = tapNode(node)
                    var via = "ACTION_CLICK/ancestor"
                    if (!tapped) {
                        tapped = gestureTap(node)
                        via = "dispatchGesture"
                    }
                    DiagnosticLogger.action(
                        diag,
                        "chatgpt_new_chat",
                        sidebar.label.ifBlank { "Sidebar" },
                        tapped,
                        "branch=sidebar_toggle by=${sidebar.matchedBy} node=$via " +
                            "then=poll drawer for New chat"
                    )
                    if (tapped) {
                        sidebarTapped = true
                        Thread.sleep(750)
                        continue
                    }
                }
            }
            Thread.sleep(180)
        }
        DiagnosticLogger.action(
            diag,
            "chatgpt_new_chat",
            "New chat",
            false,
            "missed: no direct New chat button" +
                if (sidebarTapped) " and no New chat inside opened drawer"
                else " and no sidebar/menu toggle found"
        )
        return false
    }

    // ------------------------------------------------------------------ Gemini new chat

    private fun collectGeminiUiNodes(
        node: AccessibilityNodeInfo,
        refs: MutableList<AccessibilityNodeInfo>,
        infos: MutableList<GeminiNewChatUi.NodeInfo>,
        depth: Int
    ) {
        if (depth > 60 || refs.size >= 700) return
        refs.add(node)
        val r = Rect()
        node.getBoundsInScreen(r)
        infos.add(
            GeminiNewChatUi.NodeInfo(
                viewIdResourceName = node.viewIdResourceName.orEmpty(),
                text = node.text?.toString().orEmpty(),
                contentDescription = node.contentDescription?.toString().orEmpty(),
                className = node.className?.toString().orEmpty(),
                clickable = node.isClickable,
                visible = node.isVisibleToUser,
                editable = node.isEditable,
                top = r.top,
                bottom = r.bottom,
                left = r.left,
                right = r.right
            )
        )
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectGeminiUiNodes(child, refs, infos, depth + 1)
        }
    }

    private fun geminiScreenSnapshot(): Pair<List<AccessibilityNodeInfo>, List<GeminiNewChatUi.NodeInfo>> {
        val root = rootInActiveWindow ?: return emptyList<AccessibilityNodeInfo>() to
            emptyList<GeminiNewChatUi.NodeInfo>()
        val refs = mutableListOf<AccessibilityNodeInfo>()
        val infos = mutableListOf<GeminiNewChatUi.NodeInfo>()
        runCatching { collectGeminiUiNodes(root, refs, infos, 0) }
        return refs to infos
    }

    /** Visible conversation text used to prove the old Gemini chat closed. */
    private fun geminiConversationTexts(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || out.size >= 80 || !node.isVisibleToUser) return
            val id = node.viewIdResourceName.orEmpty()
            if (id.endsWith("assistant_robin_user_message_text") ||
                id.endsWith("assistant_robin_text") ||
                id.contains("assistant_robin_message_stopped_message_divider_text")
            ) {
                val t = node.text?.toString()?.trim().orEmpty()
                if (t.length >= 2) out.add(t)
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return out
    }

    private fun tapGeminiControl(node: AccessibilityNodeInfo): Pair<String, Boolean> {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 6) {
            if (n.isClickable) {
                val ok = runCatching {
                    n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
                if (ok) return "action_click_ancestor" to true
            }
            n = n.parent
            hops++
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0 &&
            gestureAt(r.centerX().toFloat(), r.centerY().toFloat())
        ) {
            return "dispatch_gesture" to true
        }
        return "failed" to false
    }

    /**
     * Polls a fresh Gemini tree until the old conversation is gone and an
     * empty composer is present and stable. Never returns true on stale nodes.
     */
    private fun waitForGeminiFreshChatBlocking(
        beforeSignature: String,
        oldTexts: List<String>,
        geminiPackages: Set<String>
    ): Boolean {
        val started = SystemClock.uptimeMillis()
        var lastSignature = ""
        var stableSince = started
        while (SystemClock.uptimeMillis() - started < 3_400L) {
            val now = SystemClock.uptimeMillis()
            val root = rootInActiveWindow
            if (root != null && currentPackage() in geminiPackages) {
                val composer = findNodeByViewId(
                    root,
                    "assistant_robin_input_collapsed_text_half_sheet",
                    exactSuffix = true
                ) ?: findGeminiEditable(root)
                val composerOk = composer != null && !isPasswordNode(composer)
                val nowTexts = geminiConversationTexts(root)
                val oldStillVisible = if (oldTexts.isNotEmpty()) {
                    nowTexts.any { t -> oldTexts.any { o -> t == o || t.contains(o) || o.contains(t) } }
                } else {
                    nowTexts.isNotEmpty()
                }
                val texts = screenTexts(40)
                val signature = texts.joinToString("|")
                if (signature != lastSignature) {
                    lastSignature = signature
                    stableSince = now
                }
                val changed = signature != beforeSignature
                if (composerOk && !oldStillVisible &&
                    (changed || now - started >= 1_400L) &&
                    now - stableSince >= 180L
                ) {
                    return true
                }
            }
            Thread.sleep(160)
        }
        return false
    }

    /**
     * Gemini-only New chat: direct top-bar "New chat" first, then the
     * "Open sidebar" drawer toggle and the "New chat" row inside it. Verifies
     * the old chat closed and a fresh composer settled before returning.
     */
    private fun openGeminiNewChatBlocking(diag: DiagnosticLogger.CommandContext?): Boolean {
        val geminiPackages = aiForegroundPackages("Gemini")
        val pkg = currentPackage()
        if (pkg != null && pkg !in geminiPackages) {
            DiagnosticLogger.action(
                diag,
                "gemini_new_chat",
                "New chat",
                false,
                "missed: foreground pkg=$pkg expected=${geminiPackages.joinToString(",")}"
            )
            return false
        }
        val rootBefore = rootInActiveWindow
        val beforeSignature = screenTexts(40).joinToString("|")
        val oldTexts = rootBefore?.let { geminiConversationTexts(it) } ?: emptyList()
        val deadline = SystemClock.uptimeMillis() + 3_200L
        var sidebarTapped = false
        var directAttempts = 0
        var lastReason = "no direct New chat button"
        while (SystemClock.uptimeMillis() < deadline) {
            val (refs, infos) = geminiScreenSnapshot()
            val direct = GeminiNewChatUi.pick(infos, GeminiNewChatUi.Kind.DIRECT_NEW_CHAT)
            if (direct != null && direct.index in refs.indices && directAttempts < 2) {
                directAttempts++
                val node = refs[direct.index]
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val (via, tapped) = tapGeminiControl(node)
                DiagnosticLogger.action(
                    diag,
                    "gemini_new_chat",
                    direct.label.ifBlank { "New chat" },
                    tapped,
                    "branch=${if (sidebarTapped) "drawer_new_chat" else "direct_button"} " +
                        "by=${direct.matchedBy} bounds=${bounds.toShortString()} action=$via"
                )
                if (tapped) {
                    if (waitForGeminiFreshChatBlocking(beforeSignature, oldTexts, geminiPackages)) {
                        DiagnosticLogger.action(
                            diag,
                            "gemini_new_chat_settled",
                            "fresh_chat",
                            true,
                            "verified: old conversation closed, fresh composer settled"
                        )
                        return true
                    }
                    lastReason = "tap did not settle a fresh empty chat composer"
                }
            } else if (!sidebarTapped) {
                val sidebar = GeminiNewChatUi.pick(infos, GeminiNewChatUi.Kind.SIDEBAR_TOGGLE)
                if (sidebar != null && sidebar.index in refs.indices) {
                    val node = refs[sidebar.index]
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    val (via, tapped) = tapGeminiControl(node)
                    DiagnosticLogger.action(
                        diag,
                        "gemini_new_chat",
                        sidebar.label.ifBlank { "Open sidebar" },
                        tapped,
                        "branch=sidebar_toggle by=${sidebar.matchedBy} " +
                            "bounds=${bounds.toShortString()} action=$via then=poll drawer New chat"
                    )
                    if (tapped) {
                        sidebarTapped = true
                        Thread.sleep(720)
                        continue
                    }
                }
            }
            Thread.sleep(170)
        }
        DiagnosticLogger.action(
            diag,
            "gemini_new_chat_settled",
            "fresh_chat",
            false,
            "aborted: $lastReason; sidebarTapped=$sidebarTapped directAttempts=$directAttempts"
        )
        return false
    }

    private fun geminiRootHasQuery(root: AccessibilityNodeInfo, query: String): Boolean {
        findGeminiEditable(root)?.let { if (aiNodeHasQuery(it, query)) return true }
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        return edits.any { aiNodeHasQuery(it, query) }
    }

    private fun waitForGeminiQueryCleared(query: String, timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val root = rootInActiveWindow
            val stillPresent = root?.let { geminiRootHasQuery(it, query) } ?: false
            if (!stillPresent) return true
            if (SystemClock.uptimeMillis() >= deadline) return false
            Thread.sleep(160)
        }
    }

    private data class GeminiSendOutcome(
        val sendMatched: Boolean,
        val enabled: Boolean,
        val clicked: Boolean,
        val submitted: Boolean,
        val via: String
    )

    /**
     * Verifies the fresh composer still holds [query], finds the exact enabled
     * "Send" control, ACTION_CLICKs its clickable ancestor and falls back to a
     * center dispatchGesture if the click fails or the query does not clear.
     * Polls fresh roots so the same Send is never fired twice.
     */
    private fun geminiSendAndVerify(
        diag: DiagnosticLogger.CommandContext?,
        query: String,
        queryPresentBefore: Boolean
    ): GeminiSendOutcome {
        val findDeadline = SystemClock.uptimeMillis() + 1_500L
        var send: AccessibilityNodeInfo? = null
        while (SystemClock.uptimeMillis() < findDeadline) {
            val root = rootInActiveWindow
            send = root?.let { findExactDescriptionNode(it, "Send") }
            if (send != null) break
            Thread.sleep(170)
        }
        val before = rootInActiveWindow?.let { geminiRootHasQuery(it, query) } ?: false
        if (send == null) {
            DiagnosticLogger.action(
                diag,
                "gemini_send_check",
                "Send",
                false,
                "queryPresent=$queryPresentBefore/$before sendMatched=false enabled=false " +
                    "clicked=false submitted=false via=none"
            )
            return GeminiSendOutcome(false, false, false, false, "none")
        }
        var clickable: AccessibilityNodeInfo? = send
        var hops = 0
        while (clickable != null && hops < 6 && !clickable.isClickable) {
            clickable = clickable.parent
            hops++
        }
        val target = clickable ?: send
        val enabled = target.isEnabled
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        var clicked = false
        var via = "none"
        if (enabled && target.isClickable) {
            val actionClicked = runCatching {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            if (actionClicked) {
                clicked = true
                via = "action_click"
            }
        }
        var cleared = false
        if (clicked) {
            cleared = waitForGeminiQueryCleared(query, 1_600L)
            if (!cleared) {
                // ACTION_CLICK did not clear/submit: center-tap the fresh Send.
                val freshSend = rootInActiveWindow?.let { findExactDescriptionNode(it, "Send") }
                val freshBounds = Rect()
                freshSend?.getBoundsInScreen(freshBounds)
                if (freshBounds.width() > 0 && freshBounds.height() > 0 &&
                    gestureAt(freshBounds.centerX().toFloat(), freshBounds.centerY().toFloat())
                ) {
                    clicked = true
                    via += "+dispatch_gesture"
                    cleared = waitForGeminiQueryCleared(query, 1_900L)
                }
            }
        } else if (bounds.width() > 0 && bounds.height() > 0) {
            if (gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())) {
                clicked = true
                via = "dispatch_gesture"
                cleared = waitForGeminiQueryCleared(query, 1_900L)
            }
        }
        val afterQuery = rootInActiveWindow?.let { geminiRootHasQuery(it, query) } ?: false
        DiagnosticLogger.action(
            diag,
            "gemini_send_check",
            "Send",
            cleared,
            "queryPresent=$queryPresentBefore/$before sendMatched=true enabled=$enabled " +
                "bounds=${bounds.toShortString()} clicked=$clicked via=$via " +
                "queryStillVisible=$afterQuery submitted=$cleared"
        )
        if (cleared && bounds.width() > 0 && bounds.height() > 0) showTargetRing(bounds)
        return GeminiSendOutcome(true, enabled, clicked, cleared, via)
    }

    fun aiAskBlocking(appName: String, query: String, forceNewChat: Boolean): AiAskResult {
        if (query.isBlank()) return AiAskResult.FAILED
        val diag = DiagnosticLogger.current
        val pkg = aiPackageFor(appName)
        val foregroundPkgs = aiForegroundPackages(appName)
        val isGemini = appName.contains("gemini", ignoreCase = true) ||
            appName.contains("bard", ignoreCase = true) ||
            pkg == "com.google.android.apps.bard" ||
            "com.google.android.googlequicksearchbox" in foregroundPkgs
        if (!waitForAiForeground(appName, 300L) && pkg != null) {
            val launched = runCatching {
                val intent = packageManager.getLaunchIntentForPackage(pkg)
                if (intent == null) {
                    false
                } else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                    true
                }
            }.getOrDefault(false)
            DiagnosticLogger.action(
                diag, "ai_launch", appName, launched, "pkg=${pkg ?: "unknown"}"
            )
        }
        val foreground = waitForAiForeground(appName, 5_000)
        DiagnosticLogger.action(
            diag,
            "ai_foreground",
            appName,
            foreground,
            "pkg=${currentPackage() ?: "none"} expected=${foregroundPkgs.joinToString(",")}"
        )
        if (!foreground) return AiAskResult.FAILED
        Thread.sleep(800)
        if (forceNewChat) {
            val isChatGpt = !isGemini && (
                pkg == "com.openai.chatgpt" ||
                    appName.contains("chatgpt", ignoreCase = true) ||
                    appName.contains("chat gpt", ignoreCase = true) ||
                    appName.trim().equals("gpt", ignoreCase = true)
                )
            if (isChatGpt) {
                val newChat = openChatGptNewChatBlocking(diag)
                DiagnosticLogger.action(
                    diag,
                    "ai_new_chat",
                    appName,
                    newChat,
                    "requested via chatgpt direct-button/drawer flow"
                )
            } else if (isGemini) {
                val newChat = openGeminiNewChatBlocking(diag)
                DiagnosticLogger.action(
                    diag,
                    "ai_new_chat",
                    appName,
                    newChat,
                    "requested via gemini direct-button/drawer flow"
                )
                // Never silently type into the old chat when opening failed.
                if (!newChat) return AiAskResult.FAILED
            } else {
                val newChat = clickDescriptionBlocking("New chat", tries = 2) ||
                    clickOnTextBlocking("New chat", maxScrolls = 0, allowRisky = true) ||
                    clickDescriptionBlocking("New conversation", tries = 2) ||
                    clickOnTextBlocking("New conversation", maxScrolls = 0, allowRisky = true)
                DiagnosticLogger.action(diag, "ai_new_chat", appName, newChat)
                Thread.sleep(900)
            }
        }

        // ChatGPT can finish opening before its input renders, and Gemini's
        // half-sheet appears asynchronously: poll the editable input node.
        var root = rootInActiveWindow
        var field = pollAiInputField(isGemini, appName, 4_500)
        root = rootInActiveWindow
        DiagnosticLogger.action(
            diag,
            "ai_input_accessible",
            field?.let { describeAiNode(it) } ?: "none",
            field != null,
            "initial accessibility prompt scan"
        )
        logGeminiStep(
            diag,
            isGemini,
            "gemini_find_input",
            field?.let { describeAiNode(it) } ?: "none",
            field != null,
            "initial accessibility prompt scan"
        )
        var target: AccessibilityNodeInfo? = null
        if (field != null) {
            if (isPasswordNode(field)) return AiAskResult.FAILED
            if (isCollapsedAiInput(field)) {
                // Gemini's half-sheet shows a collapsed "Ask Gemini" / "Try @ for
                // more" EditText with no Send button until it is tapped open.
                target = expandGeminiCollapsedInput(diag, isGemini, field, appName)
                if (target == null) {
                    DiagnosticLogger.action(
                        diag,
                        "ai_input_expand",
                        describeAiNode(field),
                        false,
                        "collapsed input did not expand after 3 staged retries"
                    )
                    logGeminiStep(
                        diag,
                        isGemini,
                        "gemini_expand",
                        describeAiNode(field),
                        false,
                        "still collapsed after center tap, ACTION_CLICK + parent, half-sheet center tap"
                    )
                    if (isGemini) return AiAskResult.FAILED
                }
            } else {
                val clicked = field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!clicked) tapNode(field)
                field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                Thread.sleep(300)
                root = rootInActiveWindow
                target = root?.let { activeAiPrompt(it, appName) } ?: field
            }
        }

        // If not found (or no editable box after clicking), tap the collapsed
        // bottom input bar via Jev Box + dispatchGesture and wait 600 ms.
        val needJevTap = target == null ||
            (!target.isEditable && target.className?.toString()?.contains("EditText") != true)
        if (needJevTap) {
            val jevTap = JevBoxLocator.locateIfPresent(
                this,
                "message input text box at the bottom of the screen"
            )
            DiagnosticLogger.action(
                diag,
                "ai_input_jev",
                "message input text box at the bottom of the screen",
                jevTap,
                "dispatchGesture tap on collapsed bottom input bar"
            )
            if (jevTap) {
                Thread.sleep(600)
                root = rootInActiveWindow
                target = root?.let { activeAiPrompt(it, appName) } ?: target
            } else if (target == null && root != null) {
                tapAiBottomInputBar(root)
                Thread.sleep(600)
                root = rootInActiveWindow
                target = root?.let { activeAiPrompt(it, appName) }
            }
        }
        var inputTarget: AccessibilityNodeInfo? = target
        if (inputTarget == null) {
            DiagnosticLogger.action(
                diag, "ai_input_focus", "none", false,
                "no prompt input box found via Accessibility or Jev"
            )
            return AiAskResult.FAILED
        }
        if (isPasswordNode(inputTarget)) return AiAskResult.FAILED
        logGeminiStep(
            diag,
            isGemini,
            "gemini_type",
            describeAiNode(inputTarget),
            false,
            "entering query via ACTION_SET_TEXT with clipboard paste fallback"
        )
        var entered = if (isGemini) enterGeminiQuery(query) else enterAiQuery(inputTarget, query)
        if (!entered && !aiInputHasQuery(query)) {
            val freshTap = JevBoxLocator.locateIfPresent(
                this,
                "message input text box at the bottom of the screen"
            )
            DiagnosticLogger.action(
                diag, "ai_input_jev_retry",
                "message input text box at the bottom of the screen",
                freshTap, "retry after query did not land"
            )
            if (freshTap) {
                Thread.sleep(600)
                val fresh = rootInActiveWindow
                val focused = fresh?.let { activeAiPrompt(it, appName) }
                if (focused != null && !isPasswordNode(focused)) {
                    inputTarget = focused
                    entered = if (isGemini) {
                        enterGeminiQuery(query)
                    } else {
                        enterAiQuery(focused, query)
                    }
                }
            }
        }
        if (!entered && !aiInputHasQuery(query)) {
            DiagnosticLogger.action(
                diag, "ai_input_verify", "query", false,
                "query not visible in input box after SET_TEXT and PASTE"
            )
            return AiAskResult.FAILED
        }
        logGeminiStep(
            diag,
            isGemini,
            "gemini_type",
            describeAiNode(inputTarget),
            true,
            "query visible after ACTION_SET_TEXT/paste=$entered"
        )
        Thread.sleep(450)
        if (!aiInputHasQuery(query)) {
            DiagnosticLogger.action(
                diag, "ai_input_verify", "query", false,
                "query disappeared before submit"
            )
            return AiAskResult.FAILED
        }

        logGeminiStep(
            diag,
            isGemini,
            "gemini_send",
            "Send",
            false,
            if (isGemini) {
                "polling exact Send contentDescription for 1.5 s, clickable ancestor; IME Enter only if absent"
            } else {
                "tapping Send, then Jev fallback, then ACTION_IME_ENTER only if needed"
            }
        )
        var submitted = false
        if (isGemini) {
            // Re-fetch the fresh active tree: verify the query is present in
            // the fresh composer, then click exact enabled Send without double-send.
            val queryPresent = rootInActiveWindow?.let {
                geminiRootHasQuery(it, query)
            } ?: false
            val outcome = geminiSendAndVerify(diag, query, queryPresent)
            DiagnosticLogger.action(
                diag,
                "ai_send_button",
                "Send",
                outcome.clicked && outcome.submitted,
                "exact contentDescription=Send enabled=${outcome.enabled} " +
                    "clicked=${outcome.clicked} via=${outcome.via} " +
                    "submitted=${outcome.submitted}"
            )
            if (outcome.sendMatched) {
                submitted = outcome.submitted
            } else {
                // No "Send" node after ~1.5 s: IME Enter is the allowed fallback.
                submitted = submitViaImeEnter(diag, inputTarget, query)
            }
        } else {
            submitted = tapAiSendButton(rootInActiveWindow)
            if (!submitted || aiInputHasQuery(query)) {
                val jevSend = JevBoxLocator.locateIfPresent(
                    this,
                    "send or submit arrow button next to the message input box"
                )
                DiagnosticLogger.action(
                    diag,
                    "ai_send_jev",
                    "send or submit arrow button next to the message input box",
                    jevSend,
                    "visual fallback for Send arrow"
                )
                if (jevSend) {
                    Thread.sleep(350)
                    if (!aiInputHasQuery(query)) submitted = true
                }
                if (!submitted || aiInputHasQuery(query)) {
                    // IME Enter fallback ONLY when the text stays unsubmitted.
                    submitted = submitViaImeEnter(diag, inputTarget, query)
                }
            }
        }
        if (!submitted) {
            DiagnosticLogger.action(
                diag, "ai_send_verify", "Send", false,
                "query stayed in the input box after Send and IME Enter"
            )
            logGeminiStep(
                diag,
                isGemini,
                "gemini_send",
                "Send",
                false,
                "query stayed in the input box after Send and IME Enter"
            )
            return AiAskResult.FAILED
        }
        logGeminiStep(diag, isGemini, "gemini_send", "Send", true, "query submitted")
        Thread.sleep(900)
        hideImeIfVisible()
        return AiAskResult.ASKED
    }

    private fun logGeminiStep(
        diag: DiagnosticLogger.CommandContext?,
        isGemini: Boolean,
        kind: String,
        target: String,
        matched: Boolean,
        reason: String
    ) {
        if (!isGemini) return
        DiagnosticLogger.action(diag, kind, target, matched, reason)
    }

    /**
     * Expands Gemini's collapsed half-sheet input in three staged retries:
     * center dispatchGesture on the collapsed EditText, ACTION_CLICK on the
     * EditText and its clickable half-sheet parent, then a center tap on the
     * half-sheet itself. Each stage waits 750 ms and re-queries a fresh tree.
     */
    private fun expandGeminiCollapsedInput(
        diag: DiagnosticLogger.CommandContext?,
        isGemini: Boolean,
        collapsedField: AccessibilityNodeInfo,
        appName: String
    ): AccessibilityNodeInfo? {
        var expanded: AccessibilityNodeInfo? = null

        // Stage 1: dispatchGesture center tap on the collapsed EditText.
        val firstBounds = Rect()
        collapsedField.getBoundsInScreen(firstBounds)
        val centerTap = if (firstBounds.width() > 0 && firstBounds.height() > 0) {
            gestureAt(firstBounds.centerX().toFloat(), firstBounds.centerY().toFloat())
        } else false
        Thread.sleep(750)
        var fresh = rootInActiveWindow
        expanded = fresh?.let { freshAiPromptAfterExpand(it, appName) }
        logGeminiStep(
            diag,
            isGemini,
            "gemini_expand",
            "center_edit_text",
            expanded != null,
            "stage1 dispatchGesture=$centerTap bounds=${firstBounds.toShortString()} " +
                "expanded=${expanded?.let { describeAiNode(it) } ?: "none"}"
        )

        // Stage 2: ACTION_CLICK on the EditText AND its clickable parent.
        if (expanded == null) {
            fresh = rootInActiveWindow
            val edit = fresh?.let { findCollapsedGeminiNode(it) } ?: collapsedField
            val editClicked = edit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val parent = findClickableGeminiHalfSheetParent(edit, fresh)
            val parentClicked = parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            Thread.sleep(750)
            fresh = rootInActiveWindow
            expanded = fresh?.let { freshAiPromptAfterExpand(it, appName) }
            logGeminiStep(
                diag,
                isGemini,
                "gemini_expand",
                "action_click_edit_parent",
                expanded != null,
                "stage2 editClick=$editClicked parentClick=$parentClicked " +
                    "parent=${parent?.let { describeAiNode(it) } ?: "none"} " +
                    "expanded=${expanded?.let { describeAiNode(it) } ?: "none"}"
            )
        }

        // Stage 3: tap the center of assistant_robin_chat_input_half_sheet.
        if (expanded == null) {
            fresh = rootInActiveWindow
            val sheet = fresh?.let {
                findNodeByViewId(it, "assistant_robin_chat_input_half_sheet", exactSuffix = true)
                    ?: findNodeByViewId(it, "assistant_robin_chat_input_half_sheet")
            }
            val sheetBounds = Rect()
            sheet?.getBoundsInScreen(sheetBounds)
            val sheetTap = if (sheetBounds.width() > 0 && sheetBounds.height() > 0) {
                gestureAt(
                    sheetBounds.centerX().toFloat(),
                    sheetBounds.centerY().toFloat()
                )
            } else false
            Thread.sleep(750)
            fresh = rootInActiveWindow
            expanded = fresh?.let { freshAiPromptAfterExpand(it, appName) }
            logGeminiStep(
                diag,
                isGemini,
                "gemini_expand",
                "center_half_sheet",
                expanded != null,
                "stage3 dispatchGesture=$sheetTap bounds=${sheetBounds.toShortString()} " +
                    "expanded=${expanded?.let { describeAiNode(it) } ?: "none"}"
            )
        }

        DiagnosticLogger.action(
            diag,
            "ai_input_expand",
            describeAiNode(collapsedField),
            expanded != null,
            "staged expansion result=${expanded?.let { describeAiNode(it) } ?: "still collapsed"}"
        )
        return expanded
    }

    private fun findCollapsedGeminiNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var byId: AccessibilityNodeInfo? = null
        var byLabel: AccessibilityNodeInfo? = null
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || !node.isVisibleToUser) return
            val id = node.viewIdResourceName?.toString().orEmpty().lowercase(Locale.US)
            if (id.contains("collapsed")) {
                if (byId == null) byId = node
            } else if (node.isEditable && isCollapsedAiInput(node)) {
                if (byLabel == null) byLabel = node
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return byId ?: byLabel
    }

    private fun findClickableGeminiHalfSheetParent(
        node: AccessibilityNodeInfo,
        root: AccessibilityNodeInfo?
    ): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 6) {
            val id = current.viewIdResourceName?.toString().orEmpty()
            if (id.endsWith("assistant_robin_chat_input_half_sheet", ignoreCase = true) &&
                current.isClickable
            ) {
                return current
            }
            current = current.parent
            hops++
        }
        return root?.let {
            findNodeByViewId(it, "assistant_robin_chat_input_half_sheet", exactSuffix = true)
                ?: findNodeByViewId(it, "assistant_robin_chat_input_half_sheet")
        }
    }

    private fun activeAiPrompt(root: AccessibilityNodeInfo, appName: String): AccessibilityNodeInfo? =
        focusedEditable(root) ?: aiPromptField(root, appName)

    /** True for Gemini's collapsed half-sheet input before it expands. */
    private fun isCollapsedAiInput(node: AccessibilityNodeInfo): Boolean {
        val viewId = node.viewIdResourceName?.toString().orEmpty().lowercase(Locale.US)
        val text = node.text?.toString()?.trim().orEmpty().lowercase(Locale.US)
        val desc = node.contentDescription?.toString()?.trim().orEmpty().lowercase(Locale.US)
        val labels = listOf(text, desc).filter { it.isNotEmpty() }.joinToString(" ")
        val collapsedLabel = labels == "ask gemini" || labels == "try @ for more" ||
            labels == "try @ for more "
        if (viewId.contains("collapsed")) {
            // The expanded Compose input can keep the "collapsed" ViewId while
            // holding the typed query; only an empty/placeholder node is closed.
            return text.isEmpty() || collapsedLabel
        }
        if (!collapsedLabel) return false
        // Once the half-sheet expands the ViewId changes and the collapsed
        // half-sheet disappears; only treat the label as proof while it sits
        // on the collapsed/half-sheet node (or has no ViewId at all).
        return viewId.isEmpty() || viewId.contains("half_sheet")
    }

    /**
     * Taps the collapsed input with both ACTION_CLICK and a center
     * dispatchGesture so apps that ignore the accessibility click still expand.
     */
    private fun tapCollapsedAiInput(node: AccessibilityNodeInfo): Boolean {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        val gestured = if (bounds.width() > 0 && bounds.height() > 0) {
            gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        } else {
            val dm = resources.displayMetrics
            gestureAt(dm.widthPixels / 2f, dm.heightPixels * 0.9f)
        }
        return clicked || gestured
    }

    /** Fresh tree lookup for the newly focused, expanded (non-collapsed) input. */
    private fun freshAiPromptAfterExpand(
        root: AccessibilityNodeInfo,
        appName: String
    ): AccessibilityNodeInfo? {
        // The expanded Compose box can retain the collapsed EditText id while
        // gaining assistant_robin_chat_input_box; accept that as proof.
        val expandedMarker = findNodeByViewId(root, "assistant_robin_chat_input_box") != null
        // The half-sheet also moves from the very bottom up above the keyboard
        // after the collapsed input is tapped. Accept that lift as expansion
        // even when the EditText keeps its collapsed ViewId and placeholder
        // label (as seen in the flight log: [35,778][685,918] after Stage 1).
        val screenHeight = resources.displayMetrics.heightPixels
        val halfSheet = findNodeByViewId(
            root,
            "assistant_robin_chat_input_half_sheet",
            exactSuffix = true
        ) ?: findNodeByViewId(root, "assistant_robin_chat_input_half_sheet")
        val sheetBounds = Rect()
        halfSheet?.getBoundsInScreen(sheetBounds)
        val halfSheetLifted = GeminiExpandedInput.isLiftedHalfSheet(
            sheetBounds.top,
            sheetBounds.bottom,
            screenHeight
        )
        fun expanded(node: AccessibilityNodeInfo): Boolean {
            if (expandedMarker || halfSheetLifted) return true
            if (!isCollapsedAiInput(node)) return true
            val r = Rect()
            node.getBoundsInScreen(r)
            val aboveKeyboard = GeminiExpandedInput.isAboveKeyboard(
                r.top,
                r.bottom,
                screenHeight
            )
            return aboveKeyboard && (node.isEditable || node.isFocused)
        }
        focusedEditable(root)?.takeIf { expanded(it) }?.let { return it }
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        edits.firstOrNull {
            expanded(it) &&
                it.viewIdResourceName?.toString()?.contains("assistant_robin_input") == true
        }?.let { return it }
        edits.firstOrNull { expanded(it) }?.let { return it }
        return aiPromptField(root, appName)?.takeIf { expanded(it) }
    }

    private fun describeAiNode(node: AccessibilityNodeInfo): String {
        val r = Rect()
        node.getBoundsInScreen(r)
        val cls = node.className?.toString().orEmpty()
        val hint = node.hintText?.toString().orEmpty()
        return "class=$cls bounds=${r.toShortString()} editable=${node.isEditable} " +
            (if (hint.isNotEmpty()) "hint=$hint" else "")
    }

    /**
     * Gemini-only text entry: tap the collapsed half-sheet input, re-fetch a
     * fresh tree for the real editable node, try ACTION_SET_TEXT, verify the
     * text changed (300 ms later), then fall back to clipboard + ACTION_PASTE.
     * Every attempt logs the node view id/class/editable/focused and text.
     */
    private fun enterGeminiQuery(query: String): Boolean {
        val diag = DiagnosticLogger.current
        setClipboard(query)
        var root = rootInActiveWindow
        val collapsed = root?.let {
            findNodeByViewId(
                it,
                "assistant_robin_input_collapsed_text_half_sheet",
                exactSuffix = true
            )
        }
        if (collapsed != null) {
            DiagnosticLogger.action(
                diag,
                "gemini_input_tap_before",
                describeGeminiNode(collapsed),
                true,
                "tapping collapsed half-sheet input to focus/expand before typing"
            )
            collapsed.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            var tapped = collapsed.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!tapped) tapped = tapNode(collapsed)
            DiagnosticLogger.action(
                diag,
                "gemini_input_tap_after",
                describeGeminiNode(collapsed),
                tapped,
                "tap result=$tapped; re-fetching fresh root"
            )
            Thread.sleep(300)
        } else {
            DiagnosticLogger.action(
                diag,
                "gemini_input_tap_before",
                "none",
                false,
                "assistant_robin_input_collapsed_text_half_sheet not found; " +
                    "using focused/editable node"
            )
        }

        root = rootInActiveWindow
        var target = findGeminiEditable(root)
        if (target == null) {
            DiagnosticLogger.action(
                diag,
                "gemini_set_text_before",
                "none",
                false,
                "no editable input node after tapping collapsed input"
            )
            return false
        }
        if (isPasswordNode(target)) return false

        val beforeSet = target.text?.toString().orEmpty()
        DiagnosticLogger.action(
            diag,
            "gemini_set_text_before",
            describeGeminiNode(target),
            true,
            "before ACTION_SET_TEXT text='${beforeSet.take(80)}'"
        )
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val setResult = setText(target, query)
        Thread.sleep(300)
        root = rootInActiveWindow
        var fresh = findGeminiEditable(root)
        val afterSet = fresh?.text?.toString().orEmpty()
        var verified = fresh != null && aiNodeHasQuery(fresh, query)
        DiagnosticLogger.action(
            diag,
            "gemini_set_text_after",
            fresh?.let { describeGeminiNode(it) } ?: "none",
            verified,
            "ACTION_SET_TEXT result=$setResult before='${beforeSet.take(80)}' " +
                "after='${afterSet.take(80)}' queryVisible=$verified"
        )
        if (verified) return true

        // Clipboard paste fallback on the focused editable node.
        target = fresh ?: findGeminiEditable(root) ?: target
        val beforePaste = target.text?.toString().orEmpty()
        DiagnosticLogger.action(
            diag,
            "gemini_paste_before",
            describeGeminiNode(target),
            true,
            "before ACTION_PASTE text='${beforePaste.take(80)}' " +
                "clipboard='${query.take(80)}'"
        )
        target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        setClipboard(query)
        val pasted = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        Thread.sleep(300)
        root = rootInActiveWindow
        fresh = findGeminiEditable(root)
        val afterPaste = fresh?.text?.toString().orEmpty()
        verified = fresh != null && aiNodeHasQuery(fresh, query)
        DiagnosticLogger.action(
            diag,
            "gemini_paste_after",
            fresh?.let { describeGeminiNode(it) } ?: "none",
            verified,
            "ACTION_PASTE result=$pasted before='${beforePaste.take(80)}' " +
                "after='${afterPaste.take(80)}' queryVisible=$verified"
        )
        return verified
    }

    /** Prefers the focused editor, then the expanded Gemini chat input box. */
    private fun findGeminiEditable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        focusedEditable(root)?.let { return it }
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        edits.firstOrNull {
            val id = it.viewIdResourceName.orEmpty().lowercase(Locale.US)
            id.contains("assistant_robin_chat_input_box") ||
                id.contains("assistant_robin_input")
        }?.let { return it }
        return edits.firstOrNull() ?: findFirstEditText(root)
    }

    private fun describeGeminiNode(node: AccessibilityNodeInfo): String {
        val r = Rect()
        node.getBoundsInScreen(r)
        return "viewId=${node.viewIdResourceName ?: "none"} " +
            "className=${node.className?.toString() ?: "none"} " +
            "isEditable=${node.isEditable} isFocused=${node.isFocused} " +
            "text='${node.text?.toString()?.take(80).orEmpty()}' " +
            "hint='${node.hintText?.toString()?.take(40).orEmpty()}' " +
            "bounds=${r.toShortString()}"
    }

    private fun enterAiQuery(target: AccessibilityNodeInfo, query: String): Boolean {
        if (isPasswordNode(target)) return false
        val diag = DiagnosticLogger.current
        setClipboard(query)
        val active = runCatching {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull() ?: target
        active.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        active.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        DiagnosticLogger.action(
            diag, "ai_input_node", describeAiNode(active), true,
            "active input node focused; clipboard populated"
        )
        val setResult = setText(active, query)
        active.refresh()
        val verified = aiNodeHasQuery(active, query)
        DiagnosticLogger.action(
            diag,
            "ai_set_text",
            describeAiNode(active),
            setResult && verified,
            "ACTION_SET_TEXT result=$setResult queryVisible=$verified"
        )
        if (verified) return true
        // Compose/WebView inputs frequently ignore ACTION_SET_TEXT: paste now.
        val focused = runCatching {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull() ?: active
        focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        Thread.sleep(80)
        val pasted = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        DiagnosticLogger.action(
            diag,
            "ai_paste",
            describeAiNode(focused),
            pasted,
            "ACTION_PASTE result=$pasted"
        )
        Thread.sleep(200)
        val ok = aiInputHasQuery(query) || aiNodeHasQuery(focused, query)
        DiagnosticLogger.action(
            diag,
            "ai_paste_verify",
            describeAiNode(focused),
            ok,
            "queryVisibleAfterPaste=$ok"
        )
        return ok
    }

    private fun aiNodeHasQuery(node: AccessibilityNodeInfo, query: String): Boolean {
        val shown = node.text?.toString()?.trim().orEmpty()
        if (shown.isEmpty()) return false
        val hint = node.hintText?.toString()?.trim().orEmpty()
        if (hint.isNotEmpty() && shown.equals(hint, ignoreCase = true)) return false
        val wanted = query.trim()
        if (wanted.isEmpty()) return false
        if (shown.contains(wanted, ignoreCase = true)) return true
        val probe = wanted.take(12)
        return probe.length >= 3 && shown.contains(probe, ignoreCase = true)
    }

    private fun aiInputHasQuery(query: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = runCatching {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull()
        if (focused != null && aiNodeHasQuery(focused, query)) return true
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        if (edits.any { aiNodeHasQuery(it, query) }) return true
        return false
    }

    private val AI_HINT_WORDS = listOf(
        "Message", "Ask Gemini", "Ask ChatGPT", "Reply to Claude", "Prompt"
    )

    private fun aiPackageFor(appName: String): String? {
        val name = appName.trim().lowercase(Locale.US)
        return when {
            name.contains("chatgpt") || name.contains("gpt") -> "com.openai.chatgpt"
            name.contains("gemini") || name.contains("bard") -> "com.google.android.apps.bard"
            name.contains("claude") -> "com.anthropic.claude"
            name.contains("perplexity") -> "com.perplexity.ai"
            name.contains("copilot") -> "com.microsoft.copilot"
            else -> null
        }
    }

    /**
     * Packages that can be the real foreground window for an AI app. Gemini's
     * UI is hosted by the Google app (googlequicksearchbox) on many devices
     * even when the launcher entry resolves to com.google.android.apps.bard.
     */
    fun aiForegroundPackages(appName: String): Set<String> {
        val name = appName.trim().lowercase(Locale.US)
        return when {
            name.contains("gemini") || name.contains("bard") -> setOf(
                "com.google.android.googlequicksearchbox",
                "com.google.android.apps.bard",
                "com.google.android.apps.bard.debug"
            )
            name.contains("chatgpt") || name.contains("gpt") -> setOf("com.openai.chatgpt")
            name.contains("claude") -> setOf("com.anthropic.claude")
            name.contains("perplexity") -> setOf("com.perplexity.ai")
            name.contains("copilot") -> setOf("com.microsoft.copilot")
            else -> emptySet()
        }
    }

    /** Polls the foreground package every 250 ms for up to [timeoutMs]. */
    fun waitForAiForeground(appName: String, timeoutMs: Long = 5_000): Boolean {
        val pkgs = aiForegroundPackages(appName)
        val fallbackPkg = aiPackageFor(appName)
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val current = currentPackage()
            if (pkgs.isNotEmpty() && current in pkgs) return true
            if (pkgs.isEmpty() && fallbackPkg != null && current == fallbackPkg) return true
            if (SystemClock.uptimeMillis() >= deadline) return false
            Thread.sleep(250)
        }
    }

    /**
     * Polls every 250 ms for the editable prompt node: Gemini's half-sheet
     * EditText by id, or any visible isEditable node for ChatGPT and others.
     */
    private fun pollAiInputField(
        isGemini: Boolean,
        appName: String,
        timeoutMs: Long = 4_500
    ): AccessibilityNodeInfo? {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val root = rootInActiveWindow
            if (root != null) {
                if (isGemini) {
                    findNodeByViewId(
                        root,
                        "assistant_robin_input_collapsed_text_half_sheet",
                        exactSuffix = true
                    )?.takeIf { it.isEditable }?.let { return it }
                }
                focusedEditable(root)?.let { return it }
                findFirstEditText(root)?.let { return it }
                if (isGemini) {
                    aiPromptField(root, appName)?.let { return it }
                }
            }
            if (SystemClock.uptimeMillis() >= deadline) return null
            Thread.sleep(250)
        }
    }

    private fun aiPromptField(root: AccessibilityNodeInfo, appName: String): AccessibilityNodeInfo? {
        val fields = mutableListOf<AccessibilityNodeInfo>()
        val height = resources.displayMetrics.heightPixels
        collectAiPromptFields(root, fields, appName, height, 0)
        if (fields.isEmpty()) return null
        // The prompt box sits near the bottom; pick the lowest/bottom-most editor.
        return fields.maxByOrNull {
            val r = Rect()
            it.getBoundsInScreen(r)
            var score = r.centerY()
            if (it.isEditable) score += height
            if (r.centerY() > height * 0.55f) score += height / 2
            score
        }
    }

    private fun collectAiPromptFields(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        appName: String,
        height: Int,
        depth: Int
    ) {
        if (depth > 40 || out.size > 40) return
        if (node.isVisibleToUser) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val onScreen = r.width() > 0 && r.height() > 0
            if (onScreen && node.isEditable) {
                out.add(node)
            } else if (onScreen && r.centerY() > height * 0.45f) {
                val label = listOfNotNull(
                    node.contentDescription?.toString(),
                    node.hintText?.toString(),
                    node.text?.toString()
                ).joinToString(" ")
                val hint = AI_HINT_WORDS.any { label.contains(it, ignoreCase = true) } ||
                    (appName.isNotBlank() && label.contains("Ask ${appName.trim()}", ignoreCase = true))
                val isEdit = node.className?.toString()?.contains("EditText") == true
                if (hint && (node.isFocusable || node.isClickable || isEdit)) {
                    out.add(node)
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectAiPromptFields(child, out, appName, height, depth + 1)
        }
    }

    private fun tapAiBottomInputBar(root: AccessibilityNodeInfo) {
        val height = resources.displayMetrics.heightPixels
        val width = resources.displayMetrics.widthPixels
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectBottomClickables(root, candidates, height, 0)
        val target = candidates.minByOrNull { node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            kotlin.math.abs(r.centerY() - height * 0.93f).toInt()
        }
        val tapped = target?.let { tapNode(it) } == true
        if (!tapped) gestureAt(width / 2f, height * 0.92f)
    }

    private fun collectBottomClickables(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        height: Int,
        depth: Int
    ) {
        if (depth > 40 || out.size > 40) return
        if (node.isVisibleToUser) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0 && r.centerY() > height * 0.80f &&
                (node.isClickable || node.isFocusable)
            ) {
                out.add(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectBottomClickables(child, out, height, depth + 1)
        }
    }

    private fun aiConversationVisible(): Boolean {
        val root = rootInActiveWindow ?: return false
        return aiConversationVisible(root, 0)
    }

    private fun aiConversationVisible(node: AccessibilityNodeInfo, depth: Int): Boolean {
        if (depth > 40) return false
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            if (text.length >= 80) return true
            if (desc.contains("regenerate") || desc == "copy" ||
                desc.contains("good response") || desc.contains("bad response")
            ) return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (aiConversationVisible(child, depth + 1)) return true
        }
        return false
    }

    /** Last-resort IME Enter key action when no Send button is available. */
    private fun submitViaImeEnter(
        diag: DiagnosticLogger.CommandContext?,
        inputTarget: AccessibilityNodeInfo,
        query: String
    ): Boolean {
        val focused = runCatching {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        }.getOrNull() ?: inputTarget
        var ime = false
        if (!isPasswordNode(focused)) {
            focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            if (Build.VERSION.SDK_INT >= 30) {
                ime = focused.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                )
            }
        }
        if (!ime) ime = pressImeEnterKey()
        DiagnosticLogger.action(
            diag,
            "ai_send_ime_enter",
            describeAiNode(focused),
            ime,
            "IME Enter fallback because query stayed in input box"
        )
        if (!ime) return false
        Thread.sleep(500)
        return !aiInputHasQuery(query)
    }

    /**
     * Polls for the Gemini Send icon (contentDescription exactly "Send"),
     * walks up to its first clickable ancestor and invokes ACTION_CLICK.
     */
    private fun tapGeminiSendButtonExact(timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val root = rootInActiveWindow
            val send = root?.let { findExactDescriptionNode(it, "Send") }
            if (send != null) {
                var clickable: AccessibilityNodeInfo? = send
                var hops = 0
                while (clickable != null && hops < 6 && !clickable.isClickable) {
                    clickable = clickable.parent
                    hops++
                }
                val target = clickable ?: send
                var clicked = target.isClickable &&
                    target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val bounds = Rect()
                target.getBoundsInScreen(bounds)
                if (!clicked && bounds.width() > 0 && bounds.height() > 0) {
                    clicked = gestureAt(
                        bounds.centerX().toFloat(),
                        bounds.centerY().toFloat()
                    )
                }
                if (clicked) {
                    if (bounds.width() > 0 && bounds.height() > 0) {
                        showTargetRing(bounds)
                    }
                    return true
                }
            }
            if (SystemClock.uptimeMillis() >= deadline) return false
            Thread.sleep(250)
        }
    }

    private fun findExactDescriptionNode(
        node: AccessibilityNodeInfo,
        target: String
    ): AccessibilityNodeInfo? {
        if (!node.isVisibleToUser) return null
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.equals(target, ignoreCase = true)) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findExactDescriptionNode(child, target)?.let { return it }
        }
        return null
    }

    private fun tapAiSendButton(root: AccessibilityNodeInfo? = rootInActiveWindow): Boolean {
        val diag = DiagnosticLogger.current
        val r = root
        if (r == null) {
            DiagnosticLogger.action(diag, "ai_send_button", "none", false, "no active root")
            return false
        }
        val labels = listOf("Send prompt", "Send message", "Send", "Submit", "Up arrow")
        for (label in labels) {
            val node = findNodeByDescriptionContains(r, label)
                ?: findNodeByText(r, label)
            if (node != null) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val tapped = tapNode(node)
                DiagnosticLogger.action(
                    diag,
                    "ai_send_button",
                    label,
                    tapped,
                    "bounds=${bounds.toShortString()} tap=$tapped"
                )
                if (tapped) return true
            }
        }
        // Rightmost clickable icon beside/inside the input container.
        val dm = resources.displayMetrics
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectBottomClickables(r, candidates, dm.heightPixels, 0)
        val rightmost = candidates
            .filter { node ->
                val b = Rect()
                node.getBoundsInScreen(b)
                b.centerY() > dm.heightPixels * 0.62f &&
                    b.width() <= dp(120) && b.height() <= dp(120)
            }
            .maxByOrNull { node ->
                val b = Rect()
                node.getBoundsInScreen(b)
                b.right
            }
        if (rightmost == null) {
            DiagnosticLogger.action(
                diag, "ai_send_button", "rightmost", false, "no labeled or rightmost icon"
            )
            return false
        }
        val bounds = Rect()
        rightmost.getBoundsInScreen(bounds)
        val tapped = tapNode(rightmost)
        DiagnosticLogger.action(
            diag,
            "ai_send_button",
            "rightmost",
            tapped,
            "bounds=${bounds.toShortString()} tap=$tapped"
        )
        return tapped
    }

    /**
     * Hides the soft keyboard when it is still covering the lower half of the
     * screen after a search submit. Some IME windows swallow taps that land near
     * the result list, so the keyboard must be gone before July taps a row.
     */
    private fun hideImeIfVisible() {
        val imeVisible = runCatching {
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }.getOrDefault(false)
        if (!imeVisible) return
        runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
        Thread.sleep(320)
    }

    /**
     * Taps the IME window's Enter/Search key. Some apps (Echo Music) ignore
     * ACTION_SET_TEXT's editor action, so the keyboard's own key is the only
     * reliable way to submit a search.
     */
    private fun pressImeEnterKey(): Boolean {
        val labels = setOf(
            "search", "go", "done", "send", "enter", "next", "arrow", "→", "↵"
        )
        val imeWindows = runCatching { windows }.getOrDefault(emptyList())
        for (window in imeWindows) {
            if (window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val root = window.root ?: continue
            val key = findImeEnterNode(root, labels, 0) ?: continue
            if (tapNode(key)) return true
        }
        return false
    }

    private fun findImeEnterNode(
        node: AccessibilityNodeInfo,
        labels: Set<String>,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 16) return null
        val text = node.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
        val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
        val matches = text in labels || desc in labels ||
            text.startsWith("search") || desc.startsWith("search") ||
            text.startsWith("enter") || desc.startsWith("enter")
        if (matches && node.isVisibleToUser) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findImeEnterNode(child, labels, depth + 1)?.let { return it }
        }
        return null
    }

    /** Finds a clickable search tab, search icon or search field. */
    private fun findSearchControl(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        val found = mutableListOf<Pair<AccessibilityNodeInfo, Double>>()
        collectSearchControls(root, found, 0)
        return found.maxByOrNull { it.second }?.first
    }

    private fun collectSearchControls(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, Double>>,
        depth: Int
    ) {
        if (depth > 30) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = if (desc.isNotEmpty()) desc else text
            val low = label.lowercase(Locale.US)
            val excluded = low.contains("clear") || low.contains("voice") ||
                low.contains("close") || low.contains("cancel") ||
                low.contains("back") || low.contains("mic") ||
                low.contains("history") || low.contains("filter")
            if (!excluded && label.length in 3..60 && low.contains("search")) {
                var score = when {
                    low == "search" -> 90.0
                    low.contains("search and explore") -> 88.0
                    low.startsWith("search") -> 80.0
                    else -> 60.0
                }
                if (node.isEditable) score += 20.0
                if (node.isClickable) score += 12.0
                if (hasClickableAncestor(node)) score += 6.0
                if (text.contains("type to search", true)) score -= 15.0
                out.add(node to score)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectSearchControls(child, out, depth + 1)
        }
    }

    /** Calls [node] or its nearest clickable ancestor, then falls back to a tap. */
    private fun tapNode(node: AccessibilityNodeInfo): Boolean {
        if (automationAborted()) return false
        // Hard package guards: Play Store Install/Update/Buy and food
        // add-to-cart/checkout/pay/place-order are never tapped, even by
        // internal helpers that pass allowRisky=true.
        val pkg = rootInActiveWindow?.packageName?.toString()
        val labels = listOfNotNull(
            node.text?.toString(), node.contentDescription?.toString()
        ).map { it.trim() }.filter { it.isNotEmpty() }
        if (labels.any { ActionPolicy.isHardBlockedClick(pkg, it) }) {
            Log.w(TAG, "Hard guard refused tap on $pkg: $labels")
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "hard_click_guard",
                labels.joinToString(" | "),
                false,
                "pkg=${pkg ?: "unknown"} target is hard-blocked"
            )
            return false
        }
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 6) {
            if (n.isClickable) {
                if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    val r = Rect()
                    n.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) showTargetRing(r)
                    return true
                }
                break
            }
            n = n.parent
            hops++
        }
        return gestureTap(node)
    }

    private fun automationAborted(): Boolean =
        AutomationGuard.isAutomating && !AutomationGuard.shouldContinue()

    /** Answers an incoming call via the on-screen buttons or a swipe-up gesture. */
    fun answerIncomingCallBlocking(): Boolean {
        val labels = listOf("Answer", "Answer call", "Accept", "Accept call", "Attend", "Attend call")
        for (label in labels) {
            if (clickDescriptionBlocking(label, 1)) return true
            if (clickOnText(label, allowRisky = true)) return true
        }
        return swipeUpOnIncomingCall()
    }

    /** Declines or ends a call through the dialer's on-screen buttons. */
    fun declineCallBlocking(): Boolean {
        val labels = listOf(
            "Decline", "Decline call", "Reject", "Reject call",
            "End call", "End", "Hang up", "Disconnect"
        )
        for (label in labels) {
            if (clickDescriptionBlocking(label, 1)) return true
            if (clickOnText(label, allowRisky = true)) return true
        }
        return false
    }

    /** True when the OEM dual-SIM picker ("SIM 1" / "SIM 2" / "Call with") is open. */
    fun simPickerVisibleBlocking(): Boolean {
        val root = rootInActiveWindow ?: return false
        val labels = listOf("SIM 1", "SIM 2", "Call with", "Select SIM", "Choose SIM")
        return labels.any {
            findNodeByText(root, it) != null || findNodeByDescription(root, it) != null
        }
    }

    /** Picks a SIM slot in the OEM picker; 1 or 2. */
    fun chooseSimBlocking(sim: Int): Boolean {
        if (sim !in 1..2) return false
        for (label in listOf("SIM $sim", "SIM$sim", "Sim $sim")) {
            if (clickDescriptionBlocking(label, 2)) return true
            if (clickOnText(label, allowRisky = true)) return true
        }
        return false
    }

    /** Taps the dialer's Speaker/Speakerphone control when audio routing failed. */
    fun enableSpeakerFromUiBlocking(): Boolean {
        for (label in listOf("Speaker", "Speakerphone", "Speaker phone", "Loudspeaker")) {
            if (clickDescriptionBlocking(label, 2)) return true
            if (clickOnText(label, allowRisky = true)) return true
        }
        return false
    }

    /** Taps a visible Silence/Silent button on the incoming-call screen. */
    fun silenceRingerFromUiBlocking(): Boolean {
        for (label in listOf("Silence", "Silent", "Mute")) {
            if (clickDescriptionBlocking(label, 1)) return true
            if (clickOnText(label, allowRisky = true)) return true
        }
        return false
    }

    /** Swipe up from the bottom of the incoming-call screen, as a last resort. */
    private fun swipeUpOnIncomingCall(): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val path = Path().apply {
            moveTo(x, dm.heightPixels * 0.84f)
            lineTo(x, dm.heightPixels * 0.46f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 320)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatch(gesture)
    }

    /** Coordinates-based tap for WebView links and chips that ignore ACTION_CLICK. */
    private fun gestureTap(node: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        return gestureAt((r.left + r.right) / 2f, (r.top + r.bottom) / 2f)
    }

    /** Taps an exact screen coordinate. */
    private fun gestureAt(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        if (x <= 0f || y <= 0f) return false
        if (automationAborted()) return false
        DiagnosticLogger.current?.let {
            DiagnosticLogger.action(it, "dispatchGesture", x = x, y = y, matched = true)
        }
        lastInjectedGestureAt = System.currentTimeMillis()
        showTargetRing(Rect((x - dp(18)).toInt(), (y - dp(18)).toInt(),
            (x + dp(18)).toInt(), (y + dp(18)).toInt()))
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 70)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatch(gesture)
    }

    /**
     * All July-injected gestures go through here so the touch-abort listener can
     * tell them apart from a real finger on the screen.
     */
    private fun dispatch(gesture: GestureDescription): Boolean {
        lastInjectedGestureAt = System.currentTimeMillis()
        return super.dispatchGesture(gesture, null, null)
    }

    // ------------------------------------------------------------------ lasso ring

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastInjectedGestureAt = 0L
    private var ringView: TargetRingView? = null

    /**
     * Draws a short, non-touchable glowing ring around [rect] so the user can
     * see exactly what July is about to touch. Lasts 700 ms and then removes
     * itself; safe to call from any worker thread.
     */
    fun showTargetRing(rect: Rect) {
        if (rect.width() <= 0 || rect.height() <= 0) return
        mainHandler.post {
            val wm = getSystemService(WindowManager::class.java) ?: return@post
            val view = ringView ?: TargetRingView(this).also {
                ringView = it
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                )
                runCatching { wm.addView(it, params) }
            }
            view.show(rect, dp(700))
        }
    }

    /** Inner overlay view: one ring, one 700 ms pulse, no touch handling. */
    private inner class TargetRingView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#39D7FF")
        }
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#7FE9FF")
        }
        private var cx = 0f
        private var cy = 0f
        private var halfW = 0f
        private var halfH = 0f
        private var progress = 0f
        private var animator: ValueAnimator? = null

        fun show(rect: Rect, durationMs: Int) {
            cx = rect.exactCenterX()
            cy = rect.exactCenterY()
            halfW = (rect.width() / 2f).coerceAtLeast(dp(14).toFloat())
            halfH = (rect.height() / 2f).coerceAtLeast(dp(14).toFloat())
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = durationMs.toLong()
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val t = progress.coerceIn(0f, 1f)
            val alpha = ((1f - t) * 255).toInt().coerceIn(0, 255)
            val inflate = 1f + 0.12f * t
            val pad = dp(8).toFloat()
            val rect = RectF(
                cx - (halfW + pad) * inflate,
                cy - (halfH + pad) * inflate,
                cx + (halfW + pad) * inflate,
                cy + (halfH + pad) * inflate
            )
            val radius = dp(18).toFloat()
            paint.color = Color.argb(alpha, 0x39, 0xD7, 0xFF)
            paint.strokeWidth = dp(3).toFloat() * (1.15f - 0.25f * t)
            canvas.drawRoundRect(rect, radius, radius, paint)
            glow.color = Color.argb((alpha * 0.45f).toInt(), 0x7F, 0xE9, 0xFF)
            glow.strokeWidth = dp(8).toFloat() * (1f - t)
            canvas.drawRoundRect(rect, radius, radius, glow)
        }
    }

    /**
     * "Show me where <target> is": lassos the matching control without tapping
     * it. Returns the target's position description, or null if not found.
     */
    fun highlightOnScreen(target: String): String? {
        if (target.isBlank()) return null
        val root = rootInActiveWindow ?: return null
        val node = findLabelNode(root, target.trim(), 0) ?: return null
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return null
        showTargetRing(r)
        val dm = resources.displayMetrics
        val v = when {
            r.centerY() < dm.heightPixels * 0.33f -> "near the top"
            r.centerY() > dm.heightPixels * 0.66f -> "near the bottom"
            else -> "in the middle"
        }
        val h = when {
            r.centerX() < dm.widthPixels * 0.33f -> "on the left"
            r.centerX() > dm.widthPixels * 0.66f -> "on the right"
            else -> "in the centre"
        }
        return "$v of the screen, $h"
    }

    private fun findLabelNode(
        node: AccessibilityNodeInfo,
        target: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 34 || !node.isVisibleToUser) return null
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val matches = text.equals(target, ignoreCase = true) ||
            desc.equals(target, ignoreCase = true) ||
            (target.length >= 3 && (text.contains(target, ignoreCase = true) ||
                desc.contains(target, ignoreCase = true)))
        if (matches) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findLabelNode(child, target, depth + 1)?.let { return it }
        }
        return null
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Blocking variant, for use inside a worker thread (returns when done). */
    fun clickOnTextBlocking(
        target: String,
        maxScrolls: Int = 12,
        allowRisky: Boolean = false
    ): Boolean {
        val diag = DiagnosticLogger.current
        val before = diag?.let { diagnosticTree() }
        var result = false
        var reason = ""
        var scrolled = 0
        for (i in 0..maxScrolls) {
            if (clickOnText(target, allowRisky)) {
                result = true
                break
            }
            scrolled = i + 1
            val root = rootInActiveWindow ?: break
            val list = findScrollable(root) ?: break
            if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break
            Thread.sleep(500)
        }
        if (diag != null) {
            if (!result) reason = "no node matched after $scrolled scroll(s)"
            Thread.sleep(700)
            DiagnosticLogger.action(
                diag, "click_text", target, result, reason
            )
            DiagnosticLogger.uiTree(diag, "UI_TREE_BEFORE", before.orEmpty())
            DiagnosticLogger.uiTree(diag, "UI_TREE_AFTER", diagnosticTree())
        }
        return result
    }

    /** Click a button that has no text, e.g. the call screen's Answer/Decline. */
    fun clickDescriptionBlocking(keyword: String, tries: Int = 6): Boolean {
        val diag = DiagnosticLogger.current
        val before = diag?.let { diagnosticTree() }
        var result = false
        for (i in 0 until tries) {
            val root = rootInActiveWindow
            if (root != null) {
                val node = findNodeByDescription(root, keyword) ?: findNodeByText(root, keyword)
                if (node != null) {
                    if (tapNode(node)) {
                        result = true
                        break
                    }
                }
            }
            Thread.sleep(500)
        }
        if (diag != null) {
            Thread.sleep(700)
            DiagnosticLogger.action(
                diag,
                "click_description",
                keyword,
                result,
                if (result) "" else "no description matched after $tries tries"
            )
            DiagnosticLogger.uiTree(diag, "UI_TREE_BEFORE", before.orEmpty())
            DiagnosticLogger.uiTree(diag, "UI_TREE_AFTER", diagnosticTree())
        }
        return result
    }

    // ------------------------------------------------------------------ WhatsApp helpers

    /** WhatsApp's message box has the stable view id ...:id/entry. */
    fun waitForWhatsAppMessageBox(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            if (root != null && findNodeByViewId(root, "entry") != null) return true
            Thread.sleep(150)
        }
        return false
    }

    fun typeWhatsAppMessage(text: String): Pair<Boolean, String> {
        val root = rootInActiveWindow ?: return false to "WhatsApp is not on screen."
        val node = findNodeByViewId(root, "entry") ?: findLastEditable(root)
            ?: return false to "I could not find the message box."
        if (isPasswordNode(node)) return false to "I will not type into this field."
        val ok = setText(node, text)
        return if (ok) true to "Typed." else false to "WhatsApp refused the text."
    }

    fun clickSendButtonBlocking(tries: Int = 4): Boolean {
        for (i in 0 until tries) {
            if (findSendButton(rootInActiveWindow) != null) {
                return clickSendButtonOnce()
            }
            Thread.sleep(400)
        }
        return false
    }

    /** Waits for WhatsApp to finish attaching the message before Send appears. */
    fun waitForSendButton(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (findSendButton(rootInActiveWindow) != null) return true
            Thread.sleep(150)
        }
        return false
    }

    /** Waits until the typed message really shows in the input box. */
    fun waitForMessageText(expected: String, timeoutMs: Long): Boolean {
        val want = expected.trim()
        if (want.isEmpty()) return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            val entry = root?.let { findNodeByViewId(it, "entry") } ?: root?.let { findLastEditable(it) }
            val text = entry?.text?.toString()?.trim().orEmpty()
            if (text.contains(want, ignoreCase = true)) return true
            Thread.sleep(150)
        }
        return false
    }

    /**
     * WhatsApp sometimes shows first-run dialogs ("Disappearing messages",
     * notification prompts). Dismiss only well-known benign buttons, never
     * permission grants.
     */
    fun dismissWhatsAppDialogs(): Boolean {
        val root = rootInActiveWindow ?: return false
        val texts = mutableListOf<String>()
        collectTexts(root, texts, 60)
        val context = texts.joinToString(" ").lowercase()
        val looksLikeDialog = context.contains("disappearing") ||
            context.contains("stay connected") ||
            context.contains("message yourself")
        if (!looksLikeDialog) return false
        for (label in listOf("OK", "Got it", "GOT IT", "Not now", "NOT NOW")) {
            val node = findNodeByText(root, label, exact = true) ?: continue
            var n: AccessibilityNodeInfo? = node
            while (n != null) {
                if (n.isClickable) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                n = n.parent
            }
        }
        return false
    }

    private fun findSendButton(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        return findNodeByViewId(root, ":id/send", exactSuffix = true)
            ?: findNodeByDescription(root, "Send")
            ?: findNodeByText(root, "Send")
            ?: findNodeByViewId(root, "send")
    }

    private fun clickSendButtonOnce(): Boolean {
        val node = findSendButton(rootInActiveWindow) ?: return false
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 6) {
            if (n.isClickable) {
                if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                break
            }
            n = n.parent
            hops++
        }
        return gestureTap(n ?: node)
    }

    /** True once WhatsApp's input box has cleared after tapping Send. */
    fun waitForWhatsAppMessageCleared(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            val entry = root?.let { findNodeByViewId(it, ":id/entry", exactSuffix = true) }
                ?: root?.let { findNodeByViewId(it, "entry") }
                ?: root?.let { findLastEditable(it) }
            val text = entry?.text?.toString()?.trim().orEmpty()
            val hint = entry?.hintText?.toString()?.trim().orEmpty()
            if (entry != null && (text.isEmpty() || (hint.isNotEmpty() && text == hint))) {
                return true
            }
            Thread.sleep(150)
        }
        return false
    }

    /** Reads whatever is currently in WhatsApp's message box. */
    fun whatsAppMessageText(): String {
        val root = rootInActiveWindow ?: return ""
        val entry = findNodeByViewId(root, ":id/entry", exactSuffix = true)
            ?: findNodeByViewId(root, "entry")
            ?: findLastEditable(root)
            ?: return ""
        return entry.text?.toString()?.trim().orEmpty()
    }

    /**
     * Appends [extra] to the existing draft instead of replacing it. This is
     * the "also add ... to that message" path.
     */
    fun appendWhatsAppMessage(extra: String): Boolean {
        val addition = extra.trim()
        if (addition.isEmpty()) return false
        val existing = whatsAppMessageText()
        val combined = if (existing.isBlank()) addition else "$existing $addition".trim()
        val root = rootInActiveWindow ?: return false
        val node = findNodeByViewId(root, ":id/entry", exactSuffix = true)
            ?: findNodeByViewId(root, "entry")
            ?: findLastEditable(root)
            ?: return false
        if (isPasswordNode(node)) return false
        return setText(node, combined)
    }

    /** Clears the message box, writes [text] and leaves it for Send. */
    fun replaceWhatsAppMessage(text: String): Boolean {
        if (text.isBlank()) return false
        val root = rootInActiveWindow ?: return false
        val node = findNodeByViewId(root, ":id/entry", exactSuffix = true)
            ?: findNodeByViewId(root, "entry")
            ?: findLastEditable(root)
            ?: return false
        if (isPasswordNode(node)) return false
        setText(node, "")
        Thread.sleep(120)
        return setText(node, text)
    }

    /** True when WhatsApp (or WhatsApp Business) is the foreground app. */
    fun isWhatsAppForeground(): Boolean {
        val pkg = currentPackage() ?: return false
        return pkg == WHATSAPP_PACKAGE || pkg == WHATSAPP_BUSINESS_PACKAGE
    }

    enum class WhatsAppChatOpenResult { OPENED, AMBIGUOUS, NOT_FOUND }

    private val WHATSAPP_RECENT_MATCH_THRESHOLD = 0.95

    private data class WhatsAppRecentCandidate(
        val container: AccessibilityNodeInfo,
        val title: String,
        val score: Double
    )

    /**
     * If WhatsApp is already showing a conversation, leave it and return to the
     * Chats list. Back navigation is tried first; a clean relaunch is the
     * fallback so a stale chat can never hijack the next call/search.
     */
    private fun leaveWhatsAppChatIfNeeded() {
        val pkg = currentPackage()
        if (pkg != WHATSAPP_PACKAGE && pkg != WHATSAPP_BUSINESS_PACKAGE) return
        if (!whatsAppChatLoaded()) return
        val diag = DiagnosticLogger.current
        DiagnosticLogger.action(
            diag,
            "whatsapp_reset_chat",
            pkg,
            true,
            "already inside a WhatsApp chat; returning to the Chats list"
        )
        var onChats = false
        for (attempt in 0..1) {
            runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
            Thread.sleep(600)
            val now = currentPackage()
            if (now != WHATSAPP_PACKAGE && now != WHATSAPP_BUSINESS_PACKAGE) break
            if (!whatsAppChatLoaded()) {
                onChats = true
                break
            }
        }
        if (onChats) return
        val relaunchPkg =
            if (pkg == WHATSAPP_BUSINESS_PACKAGE) WHATSAPP_BUSINESS_PACKAGE else WHATSAPP_PACKAGE
        val intent = packageManager.getLaunchIntentForPackage(relaunchPkg)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            runCatching { startActivity(intent) }
            Thread.sleep(1200)
        }
        if (whatsAppChatLoaded()) {
            for (attempt in 0..1) {
                runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
                Thread.sleep(500)
                if (!whatsAppChatLoaded()) break
            }
        }
        DiagnosticLogger.action(
            diag,
            "whatsapp_reset_chat",
            relaunchPkg,
            !whatsAppChatLoaded(),
            "relaunched WhatsApp to the Chats list"
        )
    }

    /**
     * Opens WhatsApp's Search, types [contactName], then polls for up to
     * 4000 ms (fresh tree every 300 ms) until a contact result row or recent
     * contact chip matches the target. Message previews and dates are ignored.
     */
    fun openWhatsAppChatByNameBlocking(contactName: String): WhatsAppChatOpenResult {
        val name = contactName.trim()
        if (name.isEmpty()) return WhatsAppChatOpenResult.NOT_FOUND
        // A previous call/chat may have left us inside another conversation.
        // Return to WhatsApp's Chats list before searching for this contact.
        leaveWhatsAppChatIfNeeded()
        var root = rootInActiveWindow
        if (findFirstEditText(root) == null) {
            val opened = clickDescriptionBlocking("Search", tries = 3) ||
                clickOnTextBlocking("Search", maxScrolls = 0, allowRisky = true) ||
                root?.let { r ->
                    findNodeByViewId(r, "menuitem_search")
                        ?.let { tapNode(it) } == true
                } == true ||
                findSearchControl(root)?.let { tapNode(it) } == true
            if (!opened) {
                // Main WhatsApp screen exposes the search icon by view id.
                rootInActiveWindow?.let { r ->
                    findNodeByViewId(r, "search")
                        ?.let { tapNode(it) }
                }
            }
            Thread.sleep(600)
        }
        root = rootInActiveWindow ?: return WhatsAppChatOpenResult.NOT_FOUND

        // Recent chips are only a shortcut when the chip name is at least 95%
        // similar to the requested contact. Never tap a weaker recent chip.
        val recentCandidates = findWhatsAppRecentCandidates(root, name)
        val acceptedRecent = recentCandidates
            .filter { it.score >= WHATSAPP_RECENT_MATCH_THRESHOLD }
            .maxByOrNull { it.score }
        if (acceptedRecent != null) {
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "whatsapp_search_row",
                acceptedRecent.title,
                true,
                "recent_container accepted score=${formatSimilarity(acceptedRecent.score)} " +
                    "candidate=${acceptedRecent.title.take(60)} requested=${name.take(60)} " +
                    "bounds=${boundsOf(acceptedRecent.container)}"
            )
            if (tapWhatsAppContainer(acceptedRecent.container)) {
                Thread.sleep(1000)
                if (whatsAppChatLoaded()) return WhatsAppChatOpenResult.OPENED
                Thread.sleep(600)
                if (whatsAppChatLoaded()) return WhatsAppChatOpenResult.OPENED
            }
            root = rootInActiveWindow ?: return WhatsAppChatOpenResult.NOT_FOUND
        }

        var field = findNodeByViewId(root, "search_input", exactSuffix = true)
            ?: focusedEditable(root) ?: findFirstEditText(root)
            ?: findSearchControl(root)?.takeIf { it.isEditable || it.isFocusable }
            ?: return WhatsAppChatOpenResult.NOT_FOUND
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (!field.performAction(AccessibilityNodeInfo.ACTION_CLICK)) tapNode(field)
        Thread.sleep(250)
        root = rootInActiveWindow ?: return WhatsAppChatOpenResult.NOT_FOUND
        var target = findNodeByViewId(root, "search_input", exactSuffix = true)
            ?: focusedEditable(root) ?: findFirstEditText(root) ?: field
        val placeholder = "Ask Meta AI or Search"
        val current = target.text?.toString()?.trim().orEmpty()
        if (current.isNotEmpty() && !current.equals(placeholder, ignoreCase = true)) {
            // A previous search left text in the box: clear it first.
            val cleared = setText(target, "")
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "whatsapp_search_clear",
                current.take(40),
                cleared,
                "cleared stale WhatsApp search text before typing"
            )
            Thread.sleep(150)
            root = rootInActiveWindow ?: return WhatsAppChatOpenResult.NOT_FOUND
            target = findNodeByViewId(root, "search_input", exactSuffix = true)
                ?: focusedEditable(root) ?: findFirstEditText(root) ?: target
        }
        if (!setText(target, name)) {
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "whatsapp_search_type",
                name,
                false,
                "ACTION_SET_TEXT failed in WhatsApp search"
            )
            return WhatsAppChatOpenResult.NOT_FOUND
        }
        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "whatsapp_search_type",
            name,
            true,
            "typed resolved contact name into WhatsApp search"
        )

        // Wait 400-600 ms for the contact list to refresh, then poll only real
        // contact result rows (never recent_container chips).
        Thread.sleep(500)
        val deadline = SystemClock.uptimeMillis() + 4000L
        var matched: MatchedWhatsAppRow<AccessibilityNodeInfo>? = null
        var ambiguous = false
        var lastRoot: AccessibilityNodeInfo? = null
        while (true) {
            val fresh = rootInActiveWindow
            if (fresh != null) {
                lastRoot = fresh
                val contactMatches = findWhatsAppContactRows(fresh, name)
                if (contactMatches.size > 1) {
                    ambiguous = true
                    break
                }
                if (contactMatches.size == 1) {
                    matched = contactMatches.first()
                    break
                }
            }
            if (SystemClock.uptimeMillis() >= deadline) break
            Thread.sleep(300)
        }

        if (ambiguous) return WhatsAppChatOpenResult.AMBIGUOUS
        if (matched == null) {
            val failureRoot = rootInActiveWindow ?: lastRoot
            val height = resources.displayMetrics.heightPixels
            val rows = failureRoot?.let {
                collectWhatsAppRows(it, (height * 0.08f).toInt())
            }.orEmpty()
            logWhatsAppRowsSeen(rows, name)
            val detail = whatsAppFailureScanDetail(failureRoot)
            logWhatsAppFailure(
                name,
                rows,
                "no matching contact_row_container after 4000 ms | $detail"
            )
            return WhatsAppChatOpenResult.NOT_FOUND
        }

        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "whatsapp_search_row",
            matched.title,
            true,
            "matched container bounds=${boundsOf(matched.container)}"
        )
        if (!tapWhatsAppContainer(matched.container)) {
            logWhatsAppFailure(name, emptyList(), "matched row tap failed")
            return WhatsAppChatOpenResult.NOT_FOUND
        }
        Thread.sleep(1000)
        if (whatsAppChatLoaded()) return WhatsAppChatOpenResult.OPENED
        // Retry the matched container centre once if the chat is still loading.
        val bounds = Rect()
        matched.container.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0) {
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "whatsapp_row_retry",
                name,
                true,
                "chat not loaded after 1000 ms; retrying container center via dispatchGesture"
            )
            gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())
            Thread.sleep(1000)
            if (whatsAppChatLoaded()) return WhatsAppChatOpenResult.OPENED
        }
        logWhatsAppFailure(name, emptyList(), "chat screen did not load after row tap")
        return WhatsAppChatOpenResult.NOT_FOUND
    }

    private fun boundsOf(node: AccessibilityNodeInfo): String {
        val r = Rect()
        node.getBoundsInScreen(r)
        return r.toShortString()
    }

    private fun findWhatsAppContactRows(
        root: AccessibilityNodeInfo,
        contactName: String
    ): List<MatchedWhatsAppRow<AccessibilityNodeInfo>> =
        WhatsAppRowSelector.findContactResultRows(
            listOf(root),
            idSuffix = { it.viewIdResourceName.orEmpty() },
            textOf = { it.text?.toString().orEmpty() },
            descriptionOf = { it.contentDescription?.toString().orEmpty() },
            childrenOf = { node ->
                (0 until node.childCount).mapNotNull { node.getChild(it) }
            },
            contactName = contactName
        ).filter { it.container.isVisibleToUser }

    private fun findWhatsAppRecentRows(
        root: AccessibilityNodeInfo,
        contactName: String
    ): List<MatchedWhatsAppRow<AccessibilityNodeInfo>> =
        WhatsAppRowSelector.findRecentContactRows(
            listOf(root),
            idSuffix = { it.viewIdResourceName.orEmpty() },
            textOf = { it.text?.toString().orEmpty() },
            descriptionOf = { it.contentDescription?.toString().orEmpty() },
            childrenOf = { node ->
                (0 until node.childCount).mapNotNull { node.getChild(it) }
            },
            contactName = contactName
        ).filter { it.container.isVisibleToUser }

    /**
     * Every visible recent chip with its normalized similarity score. Each
     * candidate is logged (name, requested name, score) so the >= 95% decision
     * is auditable and weaker chips are explicitly skipped.
     */
    private fun findWhatsAppRecentCandidates(
        root: AccessibilityNodeInfo,
        contactName: String
    ): List<WhatsAppRecentCandidate> {
        val wanted = WhatsAppRowSelector.normalizeTitle(contactName)
        if (wanted.isEmpty()) return emptyList()
        val out = mutableListOf<WhatsAppRecentCandidate>()
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || !node.isVisibleToUser) return
            val suffix = node.viewIdResourceName.orEmpty()
                .substringAfterLast('/').lowercase(Locale.US)
            if (suffix == "recent_container") {
                val title = findRecentContactName(node, 0)
                if (title != null) {
                    val normalized = WhatsAppRowSelector.normalizeTitle(title)
                    val score = if (normalized.isEmpty()) 0.0 else similarity(wanted, normalized)
                    DiagnosticLogger.action(
                        DiagnosticLogger.current,
                        "whatsapp_recent_check",
                        title,
                        score >= WHATSAPP_RECENT_MATCH_THRESHOLD,
                        "candidate=${title.take(60)} requested=${contactName.take(60)} " +
                            "similarity=${formatSimilarity(score)} " +
                            "threshold=${formatSimilarity(WHATSAPP_RECENT_MATCH_THRESHOLD)} " +
                            "normalizedCandidate=$normalized " +
                            "normalizedRequested=$wanted bounds=${boundsOf(node)}"
                    )
                    out.add(WhatsAppRecentCandidate(node, title, score))
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return out
    }

    private fun findRecentContactName(
        node: AccessibilityNodeInfo,
        depth: Int
    ): String? {
        if (depth > 20) return null
        val suffix = node.viewIdResourceName.orEmpty()
            .substringAfterLast('/').lowercase(Locale.US)
        if (suffix == "recent_contact_name") {
            val text = node.text?.toString()?.trim().orEmpty()
                .ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
            if (text.isNotEmpty()) return text
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findRecentContactName(child, depth + 1)?.let { return it }
        }
        return null
    }

    private fun formatSimilarity(score: Double): String =
        String.format(Locale.US, "%.3f", score)

    /** ACTION_CLICK first, then a center dispatchGesture fallback. */
    private fun tapWhatsAppContainer(container: AccessibilityNodeInfo): Boolean {
        val bounds = Rect()
        container.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0) showTargetRing(bounds)
        if (container.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        return bounds.width() > 0 && bounds.height() > 0 &&
            gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())
    }

    private fun logWhatsAppRowsSeen(rows: List<CollectedWhatsAppRow>, contactName: String) {
        val diag = DiagnosticLogger.current
        if (rows.isEmpty()) {
            DiagnosticLogger.action(
                diag,
                "whatsapp_search_scan",
                contactName,
                false,
                "WhatsAppRowSelector saw 0 rows | ${whatsAppFailureScanDetail(rootInActiveWindow)}"
            )
            return
        }
        val wanted = WhatsAppRowSelector.normalizeTitle(contactName)
        for (row in rows) {
            val debug = "title=${row.row.title} | subtitle=${row.row.subtitle} | " +
                "viewId=${row.row.viewId} | section=${row.row.section} | " +
                "bounds=${row.row.bounds}"
            DiagnosticLogger.action(
                diag,
                "whatsapp_search_row",
                row.row.title,
                WhatsAppRowSelector.normalizeTitle(row.row.title) == wanted,
                debug
            )
        }
    }

    /** Diagnostic summary of visible WhatsApp row nodes (never silent). */
    private fun whatsAppFailureScanDetail(root: AccessibilityNodeInfo?): String {
        if (root == null) return "scan no active root"
        val containers = mutableListOf<String>()
        val names = mutableListOf<String>()
        val previews = mutableListOf<String>()
        val dates = mutableListOf<String>()
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40) return
            if (node.isVisibleToUser) {
                val suffix = node.viewIdResourceName.orEmpty()
                    .substringAfterLast('/').lowercase(Locale.US)
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val r = Rect()
                node.getBoundsInScreen(r)
                when (suffix) {
                    "contact_row_container" -> containers.add(r.toShortString())
                    "conversations_row_contact_name" ->
                        names.add("${text.ifEmpty { desc }}@${r.toShortString()}")
                    "single_msg_tv" -> previews.add(text.take(32))
                    "conversations_row_date" -> dates.add(text.take(24))
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return "scan contact_rows=${containers.take(8)} " +
            "contact_names=${names.take(8)} previews=${previews.take(4)} " +
            "dates=${dates.take(4)}"
    }

    /**
     * Taps the selected WhatsApp result row, waits 1000 ms, and confirms the
     * conversation screen loaded (entry box or toolbar call icons). If still on
     * the search screen it retries the row-center dispatchGesture tap once.
     */
    private fun tapAndVerifyWhatsAppRow(
        node: AccessibilityNodeInfo,
        contactName: String,
        rows: List<CollectedWhatsAppRow>
    ): Boolean {
        if (!tapWhatsAppRow(node)) {
            logWhatsAppFailure(contactName, rows, "row tap failed")
            return false
        }
        Thread.sleep(1000)
        if (whatsAppChatLoaded()) return true
        val container = whatsAppRowContainer(node)
        container.refresh()
        val bounds = Rect()
        container.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0) {
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "whatsapp_row_retry",
                contactName,
                true,
                "chat not loaded after 1000 ms; retrying row center via dispatchGesture"
            )
            gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())
            Thread.sleep(1000)
            if (whatsAppChatLoaded()) return true
        }
        logWhatsAppFailure(contactName, rows, "chat screen did not load")
        return false
    }

    /** True when WhatsApp's conversation input bar or call toolbar is visible. */
    private fun whatsAppChatLoaded(): Boolean {
        val root = rootInActiveWindow ?: return false
        if (findNodeByViewId(root, ":id/entry", exactSuffix = true) != null) return true
        if (findNodeByViewId(root, "entry") != null) return true
        val callLabels = listOf("Voice call", "Video call", "Audio call")
        return callLabels.any {
            findNodeByDescriptionContains(root, it) != null ||
                findNodeByDescription(root, it) != null
        }
    }

    private fun logWhatsAppFailure(
        contactName: String,
        rows: List<CollectedWhatsAppRow>,
        reason: String
    ) {
        val diag = DiagnosticLogger.current
        val visible = rows.joinToString(" ; ") {
            "${it.row.title} [${it.row.bounds}]"
        }.take(600)
        val detail = whatsAppFailureScanDetail(rootInActiveWindow)
        val shown = visible.ifEmpty { "(WhatsAppRowSelector saw no rows) $detail" }
        DiagnosticLogger.action(
            diag,
            "whatsapp_search_failure",
            contactName,
            false,
            "$reason | rows=$shown"
        )
    }

    /** Resolves the enclosing WhatsApp contact row container to tap. */
    private fun whatsAppRowContainer(node: AccessibilityNodeInfo): AccessibilityNodeInfo {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 6) {
            val id = n.viewIdResourceName.orEmpty().substringAfterLast('/')
            if (id == "contact_row_container") return n
            n = n.parent
            hops++
        }
        return node
    }

    private fun tapWhatsAppRow(node: AccessibilityNodeInfo): Boolean {
        val target = whatsAppRowContainer(node)
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0) showTargetRing(bounds)
        return tapNode(target) ||
            (bounds.width() > 0 && gestureAt(
                bounds.centerX().toFloat(), bounds.centerY().toFloat()
            ))
    }

    private data class CollectedWhatsAppRow(
        val row: WhatsAppSearchRow,
        val node: AccessibilityNodeInfo
    )

    private fun collectWhatsAppRows(
        root: AccessibilityNodeInfo,
        minTop: Int
    ): List<CollectedWhatsAppRow> {
        val out = mutableListOf<CollectedWhatsAppRow>()
        val section = arrayOf("")
        collectWhatsAppClickableRows(root, minTop, out, section, 0)
        if (out.isEmpty()) {
            // Some WhatsApp builds expose plain TextViews without a clickable
            // row container; fall back to text rows.
            section[0] = ""
            collectWhatsAppTextRows(root, minTop, out, section, 0)
        }
        return out
    }

    private fun collectWhatsAppClickableRows(
        node: AccessibilityNodeInfo,
        minTop: Int,
        out: MutableList<CollectedWhatsAppRow>,
        section: Array<String>,
        depth: Int
    ) {
        if (depth > 40 || out.size > 120) return
        if (!node.isVisibleToUser) return
        val r = Rect()
        node.getBoundsInScreen(r)
        val height = resources.displayMetrics.heightPixels
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() && !node.isClickable &&
            WhatsAppRowSelector.isSectionHeader(text)
        ) {
            section[0] = text
        }
        val clickableRow = node.isClickable && r.width() > 0 &&
            r.height() >= dp(44) && r.height() < height * 0.45f && r.top >= minTop
        if (clickableRow) {
            val candidates = mutableListOf<WhatsAppRowCandidate>()
            collectWhatsAppCandidates(node, candidates, 0)
            val extracted = WhatsAppRowSelector.extractTitle(candidates)
            if (extracted != null) {
                val titleNorm = WhatsAppRowSelector.normalizeTitle(extracted.title)
                val subtitle = candidates.mapNotNull { candidate ->
                    val t = WhatsAppRowSelector.cleanText(candidate.text)
                    t.takeIf {
                        it.isNotEmpty() && WhatsAppRowSelector.normalizeTitle(it) != titleNorm
                    }
                }.distinct().joinToString(" | ")
                val group = node.contentDescription?.toString()
                    ?.contains("group", ignoreCase = true) == true ||
                    WhatsAppRowSelector.isGroupRow(extracted.title, subtitle)
                out.add(
                    CollectedWhatsAppRow(
                        WhatsAppSearchRow(
                            title = extracted.title,
                            subtitle = subtitle,
                            viewId = extracted.viewId,
                            section = section[0],
                            isGroup = group,
                            bounds = r.toShortString()
                        ),
                        node
                    )
                )
                return
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectWhatsAppClickableRows(child, minTop, out, section, depth + 1)
        }
    }

    private fun collectWhatsAppCandidates(
        node: AccessibilityNodeInfo,
        out: MutableList<WhatsAppRowCandidate>,
        depth: Int
    ) {
        if (depth > 16 || out.size > 80) return
        if (!node.isVisibleToUser) return
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.isNotBlank() || desc.isNotBlank()) {
            out.add(
                WhatsAppRowCandidate(
                    text = text,
                    viewId = node.viewIdResourceName.orEmpty(),
                    contentDescription = desc
                )
            )
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectWhatsAppCandidates(child, out, depth + 1)
        }
    }

    private fun collectWhatsAppTextRows(
        node: AccessibilityNodeInfo,
        minTop: Int,
        out: MutableList<CollectedWhatsAppRow>,
        section: Array<String>,
        depth: Int
    ) {
        if (depth > 40 || out.size > 120) return
        if (!node.isVisibleToUser) return
        val r = Rect()
        node.getBoundsInScreen(r)
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val viewId = node.viewIdResourceName.orEmpty()
        val idSuffix = viewId.substringAfterLast('/').lowercase(Locale.US)
        val cls = node.className?.toString().orEmpty()
        if ((text.isNotBlank() || desc.isNotBlank()) && r.width() > 0 && r.height() > 0) {
            if (WhatsAppRowSelector.isSectionHeader(text)) {
                section[0] = text
            } else if (r.top >= minTop &&
                (cls.contains("TextView") || node.isClickable ||
                    idSuffix == "conversations_row_contact_name" ||
                    idSuffix == "contact_photo" ||
                    idSuffix == "single_msg_tv" ||
                    idSuffix == "conversations_row_date")
            ) {
                // extractTitle uses the contact name first, the contact photo
                // description second, and rejects single_msg_tv/date previews.
                val title = WhatsAppRowSelector.extractTitle(
                    listOf(
                        WhatsAppRowCandidate(
                            text = text,
                            viewId = viewId,
                            contentDescription = desc
                        )
                    )
                )
                if (title != null) {
                    out.add(
                        CollectedWhatsAppRow(
                            WhatsAppSearchRow(
                                title = title.title,
                                viewId = title.viewId,
                                section = section[0],
                                isGroup = node.contentDescription?.toString()
                                    ?.contains("group", ignoreCase = true) == true,
                                bounds = r.toShortString()
                            ),
                            node
                        )
                    )
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectWhatsAppTextRows(child, minTop, out, section, depth + 1)
        }
    }

    /**
     * Taps the chat toolbar's Voice/Audio or Video call button and accepts a
     * "Start voice/video call?" confirmation dialog when one appears.
     */
    fun startWhatsAppCallBlocking(video: Boolean): Boolean {
        val wanted = if (video) {
            listOf("Video call", "Video Call", "video call")
        } else {
            listOf("Voice call", "Voice Call", "Audio call", "Audio Call", "voice call", "audio call")
        }
        var tapped = false
        for (attempt in 0..3) {
            val root = rootInActiveWindow
            if (root != null) {
                val node = wanted.firstNotNullOfOrNull { findNodeByDescriptionContains(root, it) }
                    ?: wanted.firstNotNullOfOrNull { findNodeByDescription(root, it) }
                if (node != null) {
                    val bounds = Rect()
                    node.getBoundsInScreen(bounds)
                    if (bounds.width() > 0 && bounds.height() > 0) showTargetRing(bounds)
                    tapped = tapNode(node) || (bounds.width() > 0 && gestureAt(
                        bounds.centerX().toFloat(), bounds.centerY().toFloat()
                    ))
                    if (tapped) break
                }
            }
            // The chat toolbar may still be animating in after the deep link.
            Thread.sleep(700)
        }
        if (!tapped) {
            tapped = JevBoxLocator.locateIfPresent(
                this, if (video) "WhatsApp video call button" else "WhatsApp voice call button"
            )
            if (!tapped) return false
        }
        Thread.sleep(900)
        // Accept "Start voice call?" / "Start video call?" without touching
        // Cancel or any other dialog action.
        for (attempt in 0..3) {
            val root = rootInActiveWindow ?: break
            val texts = mutableListOf<String>()
            collectTexts(root, texts, 60)
            val joined = texts.joinToString(" ").lowercase(Locale.US)
            if (!joined.contains("start") || !joined.contains("call")) break
            val call = findNodeByText(root, "Call", exact = true)
                ?: findNodeByDescription(root, "Call")
            if (call != null) {
                if (tapNode(call)) return true
            }
            Thread.sleep(500)
        }
        return true
    }

    private fun findNodeByDescriptionContains(
        node: AccessibilityNodeInfo,
        needle: String
    ): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString().orEmpty()
        if (desc.contains(needle, ignoreCase = true) && node.isVisibleToUser) {
            return nearestClickable(node) ?: node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByDescriptionContains(child, needle)
            if (found != null) return found
        }
        return null
    }

    private fun findNodeByViewId(
        node: AccessibilityNodeInfo,
        contains: String,
        exactSuffix: Boolean = false
    ): AccessibilityNodeInfo? {
        val id = node.viewIdResourceName ?: ""
        val matched = if (exactSuffix) id.endsWith(contains, ignoreCase = true)
        else id.contains(contains, ignoreCase = true)
        if (matched && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByViewId(child, contains, exactSuffix)
            if (found != null) return found
        }
        return null
    }

    fun clickOnText(targetText: String, allowRisky: Boolean = false): Boolean {
        // Hard package guards ignore allowRisky entirely.
        val currentPkg = rootInActiveWindow?.packageName?.toString()
        if (ActionPolicy.isHardBlockedClick(currentPkg, targetText)) {
            Log.w(TAG, "Hard guard refused risky tap on $currentPkg: $targetText")
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "hard_click_guard",
                targetText,
                false,
                "pkg=${currentPkg ?: "unknown"} target is hard-blocked"
            )
            return false
        }
        if (!allowRisky && ActionPolicy.isBlockedClickTarget(targetText)) {
            Log.w(TAG, "Refused risky tap: $targetText")
            return false
        }
        // Hard stop on PIN / password / OTP screens, including custom digit pads.
        if (secretEntryDetected()) {
            Log.w(TAG, "Refused tap on a secret-entry screen: $targetText")
            return false
        }
        val root = rootInActiveWindow
        if (root == null) {
            Log.e(TAG, "Root window is null. Is the screen locked?")
            return false
        }

        val pkg = root.packageName?.toString()
        val browser = isBrowserPackage(pkg)
        Log.d(TAG, "Searching for '$targetText' in app: $pkg")
        val node = (if (browser) {
            findBrowserNode(root, targetText) ?: findBestNode(root, targetText)
        } else {
            findBestNode(root, targetText)
        }) ?: return false

        // WebView elements often report ACTION_CLICK as successful without
        // navigating. Tap their real coordinates first on browser pages.
        if (browser || isWebViewNode(node)) {
            val gestureTarget = nearestClickable(node)
            val bounds = Rect()
            gestureTarget.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0 && gestureTap(gestureTarget)) {
                Log.d(TAG, "Gesture-tapped '$targetText'.")
                return true
            }
        }

        var clickableNode: AccessibilityNodeInfo? = node
        while (clickableNode != null) {
            val className = clickableNode.className?.toString() ?: ""
            if (clickableNode.isClickable) {
                // Never click an ImageView (profile picture). Climb to the chat row.
                if (className.contains("ImageView")) {
                    clickableNode = clickableNode.parent
                    continue
                }
                if (clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    Log.d(TAG, "Clicked '$targetText'.")
                    return true
                }
                // WebView links and filter chips often advertise clickable but
                // ignore ACTION_CLICK. A coordinate tap on the same bounds works.
                break
            }
            clickableNode = clickableNode.parent
        }
        Log.d(TAG, "ACTION_CLICK failed for '$targetText'; trying a gesture tap.")
        return gestureTap(clickableNode ?: node)
    }

    /**
     * Clicks the visible search result or link that best matches [target].
     * Handles partial domains ("unsplash" matches "unsplash.com") and WebView
     * links that need a coordinate tap.
     */
    fun clickResultMatching(target: String, allowRisky: Boolean = false): Boolean {
        val want = target.trim().removePrefix("www.").lowercase()
        if (want.isEmpty()) return false
        if (ActionPolicy.isHardBlockedClick(rootInActiveWindow?.packageName?.toString(), target)) {
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "hard_click_guard",
                target,
                false,
                "clickResultMatching hard-blocked"
            )
            return false
        }
        if (!allowRisky && ActionPolicy.isBlockedClickTarget(target)) return false
        if (secretEntryDetected()) return false
        val root = rootInActiveWindow ?: return false
        if (ActionPolicy.isHardBlockedClick(root.packageName?.toString(), target)) return false
        val browser = isBrowserPackage(root.packageName?.toString())
        val minTop = if (browser) (resources.displayMetrics.heightPixels * 0.22f).toInt() else 0
        val found = mutableListOf<Pair<AccessibilityNodeInfo, Double>>()
        collectMatchingLinks(root, want, found, 0, minTop)
        val best = found.maxByOrNull { it.second }?.first ?: return false
        if (browser || isWebViewNode(best)) {
            val gestureTarget = nearestClickable(best)
            val bounds = Rect()
            gestureTarget.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0 && gestureTap(gestureTarget)) return true
        }
        return tapNode(best)
    }

    private fun collectMatchingLinks(
        node: AccessibilityNodeInfo,
        want: String,
        out: MutableList<Pair<AccessibilityNodeInfo, Double>>,
        depth: Int,
        minTop: Int = 0
    ) {
        if (depth > 35) return
        if (node.isVisibleToUser) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val hasBounds = r.width() > 0 && r.height() > 0
            // Skip the browser's tab strip, omnibox and search filters.
            if (hasBounds && r.top >= minTop) {
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val hay = listOf(text, desc).filter { it.isNotEmpty() }
                for (label in hay) {
                    val low = label.lowercase().removePrefix("www.")
                    if (low.contains(want)) {
                        var score = if (low == want) 100.0 else if (low.contains("$want.")) 92.0 else 80.0
                        if (node.isClickable) score += 10.0
                        if (hasClickableAncestor(node)) score += 6.0
                        if (label.startsWith("http", true)) score += 2.0
                        out.add(node to score)
                        break
                    }
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectMatchingLinks(child, want, out, depth + 1, minTop)
        }
    }

    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val found = mutableListOf<AccessibilityNodeInfo>()
        collectScrollable(root, found)
        return found
            .filter { it.isVisibleToUser }
            .filter {
                val c = it.className?.toString() ?: ""
                !c.contains("ViewPager") && !c.contains("HorizontalScrollView")
            }
            .maxByOrNull {
                val r = Rect()
                it.getBoundsInScreen(r)
                r.width() * r.height()
            }
    }

    private fun collectScrollable(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (node.isScrollable) out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectScrollable(child, out)
        }
    }

    // ------------------------------------------------------------------ text input

    /** Safe input used by the type_text tool. */
    fun typeTextSafe(text: String): Pair<Boolean, String> {
        val diag = DiagnosticLogger.current
        val before = diag?.let { diagnosticTree() }
        val root = rootInActiveWindow ?: return false to "I cannot see the screen right now."
        val focused = focusedEditable(root)
        val f = facts()
        val decision = ActionPolicy.classifyType(
            f.packageName,
            focused?.let { isPasswordNode(it) } == true,
            f.texts,
            f.digitButtons,
            f.hasPasswordField
        )
        if (decision.risk == Risk.BLOCK) {
            DiagnosticLogger.action(diag, "type_text", reason = decision.reason)
            return false to decision.reason
        }

        val node = focused ?: findLastEditable(root)
            ?: return false to "I could not find a text field on this screen."
        if (isPasswordNode(node)) {
            return false to "I will not type into password, PIN or OTP fields."
        }
        val ok = setText(node, text)
        val result = if (ok) true to "Typed." else false to "The text field refused the text."
        if (diag != null) {
            Thread.sleep(700)
            DiagnosticLogger.action(
                diag,
                "type_text",
                target = if (ok) "text field" else "text field refused",
                matched = ok,
                reason = if (ok) "" else result.second
            )
            DiagnosticLogger.uiTree(diag, "UI_TREE_BEFORE", before.orEmpty())
            DiagnosticLogger.uiTree(diag, "UI_TREE_AFTER", diagnosticTree())
        }
        return result
    }

    /**
     * WhatsApp message input. Refuses password fields, but skips the
     * "screen mentions money" check because a normal chat may legitimately
     * contain those words.
     */
    fun isFocusedPasswordField(): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = focusedEditable(root) ?: return false
        return isPasswordNode(node)
    }

    // ------------------------------------------------------------------ forms

    /** One visible form field. Passwords, PINs and OTP fields are flagged. */
    data class FormFieldInfo(
        val index: Int,
        val label: String,
        val hint: String,
        val filled: Boolean,
        val sensitive: Boolean
    )

    /**
     * Reads the editable fields on the current screen. Only labels are exposed;
     * entered values are reduced to "already filled" so nothing sensitive is
     * ever handed to the language model.
     */
    fun formFields(): List<FormFieldInfo> {
        val root = rootInActiveWindow ?: return emptyList()
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        return edits.mapIndexed { index, node ->
            val hint = node.hintText?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val id = node.viewIdResourceName
                ?.substringAfterLast('/')
                ?.replace('_', ' ')
                ?.trim()
                .orEmpty()
            val label = listOf(desc, hint, id)
                .firstOrNull { it.length > 1 && !it.equals("text", true) }
                .orEmpty()
            FormFieldInfo(
                index = index,
                label = label,
                hint = hint,
                filled = !node.text.isNullOrBlank(),
                sensitive = isPasswordNode(node)
            )
        }
    }

    /** Writes one value into the field at [index]; refuses secret fields. */
    fun fillFormField(index: Int, value: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        val node = edits.getOrNull(index) ?: return false
        if (isPasswordNode(node)) return false
        return setText(node, value)
    }

    /** Taps the first visible Submit/Send/Done-style button. */
    fun clickSubmitForm(): Boolean {
        for (word in SUBMIT_WORDS) {
            if (clickOnText(word, allowRisky = true)) return true
            if (clickDescriptionBlocking(word, 1)) return true
        }
        return false
    }

    private val SUBMIT_WORDS = listOf("Submit", "Send", "Done", "Finish", "Apply", "Register")

    private fun focusedEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        return if (focused != null && focused.isEditable) focused else null
    }

    private fun findFirstEditText(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findFirstEditText(child)
            if (result != null) return result
        }
        return null
    }

    private fun findLastEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val out = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, out)
        return out.lastOrNull()
    }

    private fun collectEditable(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (node.isEditable && node.isVisibleToUser) out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectEditable(child, out)
        }
    }

    private fun isPasswordNode(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword) return true
        val type = runCatching { node.inputType }.getOrDefault(0)
        val cls = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        if (cls != InputType.TYPE_CLASS_TEXT && cls != InputType.TYPE_CLASS_NUMBER) return false
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    // ------------------------------------------------------------------ tab / filter taps

    /**
     * Explicit tab or filter chips ("Images", "Videos", "News", "All",
     * "Shopping") sit around 14–22% of the screen in Chrome. The browser
     * result cutoff must not apply to them, so this finds a matching visible
     * label and taps its exact centre.
     */
    fun tapFilterTabBlocking(label: String, tries: Int = 3): Boolean {
        if (label.isBlank()) return false
        val want = label.trim().lowercase()
        val dm = resources.displayMetrics
        val height = dm.heightPixels
        for (attempt in 0 until tries) {
            val root = rootInActiveWindow
            if (root != null) {
                val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
                collectTabCandidates(root, want, candidates, 0, height)
                val best = candidates.maxByOrNull { it.second }?.first
                if (best != null) {
                    val target = nearestClickable(best)
                    val r = Rect()
                    target.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) {
                        // Google App and WebView chips frequently ignore ACTION_CLICK;
                        // tap exact screen coordinates first.
                        val ok = gestureAt(r.centerX().toFloat(), r.centerY().toFloat()) ||
                            (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                        if (ok) return true
                    }
                } else if (attempt == 1 && Build.VERSION.SDK_INT >= 24) {
                    // Reveal off-screen horizontal filter chips ("Images", "Videos"...).
                    val y = height * 0.22f
                    val path = Path().apply {
                        moveTo(dm.widthPixels * 0.85f, y)
                        lineTo(dm.widthPixels * 0.25f, y)
                    }
                    val stroke = GestureDescription.StrokeDescription(path, 0, 240)
                    runCatching {
                        dispatch(GestureDescription.Builder().addStroke(stroke).build())
                    }
                }
            }
            Thread.sleep(450)
        }
        return false
    }

    private fun collectTabCandidates(
        node: AccessibilityNodeInfo,
        want: String,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        depth: Int,
        height: Int
    ) {
        if (depth > 30) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            for (raw in listOf(text, desc)) {
                if (raw.isEmpty()) continue
                val low = raw.lowercase()
                if (low == want || (want.length >= 3 && low.startsWith(want))) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    // Tab/filter band: the upper strip only (Images chip lives
                    // near the top), never the status bar or lower page content.
                    // The Google app puts its chips just under the search box
                    // (~4-7% down), above Chrome's usual band, so the lower
                    // bound must not assume 8%.
                    if (r.width() > 0 && r.height() > 0 &&
                        r.top >= (height * 0.03f).toInt() &&
                        r.top < (height * 0.40f).toInt()
                    ) {
                        var score = if (low == want) 100 else 85
                        if (node.isClickable) score += 10
                        if (hasClickableAncestor(node)) score += 5
                        out.add(node to score)
                    }
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectTabCandidates(child, want, out, depth + 1, height)
        }
    }

    // ------------------------------------------------------------------ music helper

    /**
     * Searches inside a music app and taps the first playable result. The
     * browser-only top cutoff is disabled here because a song list starts
     * near the top of the screen.
     */
    @Suppress("UNUSED_PARAMETER")
    fun playInAppBlocking(query: String, app: String? = null): Boolean {
        // YouTube search results need their own long-title matching; every other
        // player (Echo Music, Spotify, YouTube Music, …) keeps the verified flow.
        if (isYouTubeVideoApp(app)) return playYouTubeBlocking(query)
        if (!searchInAppBlocking(query)) return false
        // Results take a moment to render; then start actual playback rather
        // than resting on the search page.
        Thread.sleep(1500)
        return tapPlayableResultBlocking(query)
    }

    /** Strictly the YouTube video app, never YouTube Music. */
    private fun isYouTubeVideoApp(app: String?): Boolean {
        val pkg = currentPackage()
        if (pkg == YOUTUBE_MUSIC_PACKAGE) return false
        if (pkg == YOUTUBE_PACKAGE) return true
        val label = app?.trim().orEmpty()
        return label.equals("youtube", ignoreCase = true) ||
            label.equals("youtube app", ignoreCase = true)
    }

    /**
     * YouTube-only playback: search, then pick a real video card using the
     * long-title / recency / episode rules in [MusicRouting]. This never runs
     * for Echo Music or other audio players.
     */
    private fun playYouTubeBlocking(rawQuery: String): Boolean {
        val spec = MusicRouting.parseYouTubeQuery(rawQuery)
        if (spec.searchQuery.isBlank()) return false
        dismissYouTubePromoBlocking()
        if (!searchInAppBlocking(spec.searchQuery)) return false
        Thread.sleep(1600)
        hideImeIfVisible()
        pauseMediaIfActive()

        var candidates = collectYouTubeCandidates(spec)
        if (candidates.isEmpty()) {
            scrollDown()
            Thread.sleep(900)
            candidates = collectYouTubeCandidates(spec)
        }
        val chosen = chooseYouTubeCandidate(spec, candidates)
        if (chosen == null) {
            DiagnosticLogger.action(
                DiagnosticLogger.current, "play_youtube", rawQuery, false,
                "no YouTube video card matched the request"
            )
            return false
        }

        val row = chosen.row
        row.refresh()
        val rowBounds = Rect()
        row.getBoundsInScreen(rowBounds)
        val titleBounds = Rect()
        chosen.node.getBoundsInScreen(titleBounds)
        if (rowBounds.width() > 0 && rowBounds.height() > 0) showTargetRing(rowBounds)

        var clicked = row.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked && titleBounds.width() > 0 && titleBounds.height() > 0) {
            clicked = gestureAt(
                titleBounds.centerX().toFloat(),
                titleBounds.centerY().toFloat()
            )
        }
        if (!clicked) return false

        Thread.sleep(1000)
        var playing = youtubePlaybackStarted()
        if (!playing && titleBounds.width() > 0 && titleBounds.height() > 0) {
            // Some cards open a watch page instead of playing; tap the title.
            gestureAt(titleBounds.centerX().toFloat(), titleBounds.centerY().toFloat())
            Thread.sleep(1200)
            playing = youtubePlaybackStarted()
        }
        DiagnosticLogger.action(
            DiagnosticLogger.current, "play_youtube", chosen.label, playing,
            if (playing) "YouTube playback active" else "no playback after tapping video"
        )
        return playing
    }

    private fun findExactLabelNodes(
        node: AccessibilityNodeInfo,
        labels: List<String>,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int = 0
    ) {
        if (depth > 40 || out.size > 40) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (labels.any {
                    text.equals(it, ignoreCase = true) || desc.equals(it, ignoreCase = true)
                }
            ) {
                out.add(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findExactLabelNodes(child, labels, out, depth + 1)
        }
    }

    private fun findExactLabelNode(
        node: AccessibilityNodeInfo?,
        labels: List<String>
    ): AccessibilityNodeInfo? {
        if (node == null) return null
        val out = mutableListOf<AccessibilityNodeInfo>()
        findExactLabelNodes(node, labels, out, 0)
        return out.firstOrNull()
    }

    /**
     * Dismisses YouTube's full-screen Premium/upsell promo overlay before the
     * search/channel flow. Taps Close / No thanks / Dismiss / Skip when found,
     * otherwise presses Back, then waits 600 ms for the overlay to clear.
     */
    private fun dismissYouTubePromoBlocking(): Boolean {
        val diag = DiagnosticLogger.current
        var dismissed = false
        for (attempt in 0..1) {
            val root = rootInActiveWindow ?: break
            val searchVisible = findNodeByViewId(root, "search_edit_text", exactSuffix = true) != null ||
                findNodeByViewId(root, "search_edit_text") != null ||
                findNodeByDescriptionContains(root, "Search") != null ||
                findNodeByText(root, "Search") != null
            val texts = mutableListOf<String>()
            collectTexts(root, texts, 160)
            val closeNode = findExactLabelNode(root, listOf("Close"))
            val dismissNode = findExactLabelNode(
                root,
                listOf("No thanks", "Not now", "Dismiss", "Skip")
            )
            val promo = YouTubePromoPolicy.looksLikePromo(
                texts = texts,
                searchVisible = searchVisible,
                hasCloseButton = closeNode != null,
                hasDismissButton = dismissNode != null
            )
            if (!promo) break
            val target = findExactLabelNode(root, YouTubePromoPolicy.DISMISS_LABELS)
            if (target != null) {
                val label = target.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: target.contentDescription?.toString()?.trim().orEmpty()
                val bounds = Rect()
                target.getBoundsInScreen(bounds)
                if (bounds.width() > 0 && bounds.height() > 0) showTargetRing(bounds)
                val tapped = tapNode(target) ||
                    (bounds.width() > 0 && gestureAt(
                        bounds.centerX().toFloat(), bounds.centerY().toFloat()
                    ))
                if (tapped) dismissed = true
                DiagnosticLogger.action(
                    diag,
                    "youtube_promo_dismiss",
                    label,
                    tapped,
                    "bounds=${bounds.toShortString()} attempt=$attempt"
                )
            } else {
                val backed = performGlobalAction(GLOBAL_ACTION_BACK)
                if (backed) dismissed = true
                DiagnosticLogger.action(
                    diag,
                    "youtube_promo_dismiss",
                    "back",
                    backed,
                    "no Close/No thanks/Dismiss button matched; used GLOBAL_ACTION_BACK"
                )
            }
            Thread.sleep(600)
        }
        return dismissed
    }

    /**
     * Searches YouTube and opens the matching Channel card, stopping on the
     * channel page. It never taps a video and never starts playback.
     */
    fun openYouTubeChannelBlocking(channel: String): Boolean {
        val name = channel.trim()
        if (name.isEmpty()) return false
        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "youtube_channel_command",
            name,
            true,
            "open channel page and switch to Videos tab"
        )
        // A full-screen Premium/upsell overlay can paint right after launch and
        // hides the search UI. Dismiss it before searching for the channel.
        dismissYouTubePromoBlocking()
        if (!searchInAppBlocking(name)) return false
        Thread.sleep(1600)
        hideImeIfVisible()

        var card = findYouTubeChannelCard(name)
        if (card == null) {
            // The Channels filter chip exposes the right card when videos
            // dominate the first result page.
            val clickedChip = clickOnTextBlocking("Channels", maxScrolls = 0, allowRisky = true) ||
                clickDescriptionBlocking("Channels", tries = 2)
            if (clickedChip) {
                Thread.sleep(1400)
                card = findYouTubeChannelCard(name)
            }
        }
        if (card == null) {
            scrollDown()
            Thread.sleep(900)
            card = findYouTubeChannelCard(name)
        }
        val target = card ?: return false
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return false
        showTargetRing(bounds)
        var clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked) {
            clicked = gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        }
        if (!clicked) return false
        // Wait for the channel page to paint, then always read a fresh root
        // instead of reusing the stale search-results tree.
        Thread.sleep(1500)
        waitForScreenSettle(2_000)
        var arrived = false
        for (attempt in 0..4) {
            if (youTubeChannelPageConfirmed(allowJev = attempt == 4)) {
                arrived = true
                break
            }
            Thread.sleep(300)
        }
        if (!arrived) return false
        // Channel page is open: navigate to the Videos tab, but never report
        // "couldn't find" just because the tab tap was imperfect.
        ensureYouTubeVideosTab()
        return true
    }

    /** Confirms a fresh YouTube channel page via Accessibility or Jev. */
    private fun youTubeChannelPageConfirmed(allowJev: Boolean = true): Boolean {
        val root = rootInActiveWindow ?: return false
        val searchPresent = findNodeByViewId(root, "search_edit_text", exactSuffix = true) != null ||
            findNodeByViewId(root, "search_edit_text") != null
        val texts = mutableListOf<String>()
        collectTexts(root, texts, 120)
        if (YouTubeChannelPage.isChannelPage(texts, searchPresent)) return true
        if (!allowJev) return false
        val jev = if (JevClient.configured()) {
            JevClient.score(
                "Is this a YouTube channel profile page?",
                takeScreenshotJpeg()
            )
        } else {
            null
        }
        return YouTubeChannelPage.arrivalConfirmed(texts, searchPresent, jev)
    }

    /**
     * Finds and activates the channel's Videos tab with a hard verification
     * gate. Only a real tab-row candidate (tabs_bar_text_tab_view / TabLayout /
     * same horizontal band as Home, Shorts, Playlists, Posts...) qualifies; a
     * Home-body heading "Videos" is rejected. Scrolls only the horizontal tab
     * strip (or back to the top if the tab row is off-screen), taps the
     * clickable tab/ancestor with a center dispatchGesture fallback, and
     * verifies selection or Videos-only sort chips before returning true.
     * On failure it logs youtube_videos_gate_aborted and returns false.
     */
    private fun ensureYouTubeVideosTab(): Boolean {
        val diag = DiagnosticLogger.current
        var subscribeBottom: Int? = null
        var hits: List<YouTubeVideosTabHit> = emptyList()
        var lastCandidate: YouTubeChannelPage.VideosTabCandidate? = null
        val maxAttempts = 4
        for (attempt in 0 until maxAttempts) {
            var hit: YouTubeVideosTabHit? = null
            // Wait for the channel header/tab row to finish laying out.
            for (poll in 0..4) {
                Thread.sleep(if (poll == 0) 300 else 420)
                val root = rootInActiveWindow
                subscribeBottom = root?.let { findYouTubeSubscribeBottom(it) }
                hits = root?.let { collectYouTubeVideosTabHits(it) } ?: emptyList()
                val chosen = YouTubeChannelPage.pickVideosTab(
                    hits.map { it.candidate },
                    subscribeBottom
                )
                hit = chosen?.let { c -> hits.firstOrNull { it.candidate == c } }
                if (hit != null) break
            }
            DiagnosticLogger.action(
                diag,
                "youtube_videos_tab_scan",
                if (subscribeBottom != null) "subscribeBottom=$subscribeBottom" else "no_subscribe",
                hit != null,
                if (hit != null) {
                    "candidates=${hits.size} picked=${describeYouTubeVideosTab(hit.candidate)}"
                } else {
                    "candidates=${hits.size} no real tab-row Videos candidate attempt=$attempt"
                }
            )
            if (hit == null) {
                // Videos may be off the horizontally scrolled tab strip, or
                // the page itself may be scrolled down. Never scroll the Home feed.
                if (attempt < maxAttempts - 1) {
                    revealYouTubeVideosTab()
                    Thread.sleep(520)
                }
                continue
            }
            val cand = hit.candidate
            lastCandidate = cand
            val bounds = Rect(cand.left, cand.top, cand.right, cand.bottom)
            if (bounds.width() > 0 && bounds.height() > 0) showTargetRing(bounds)
            if (cand.selected || youtubeVideosTabVerified(rootInActiveWindow)) {
                lastYouTubeVideosTabBottom = cand.bottom
                DiagnosticLogger.action(
                    diag,
                    "youtube_videos_tab_check",
                    describeYouTubeVideosTab(cand),
                    true,
                    "selectedBefore=true selectedAfter=true clickResult=already_selected " +
                        "verified=true attempt=$attempt"
                )
                return true
            }
            val target = nearestClickable(hit.node)
            val actionClick = runCatching {
                target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            var clickResult = if (actionClick) "action_click" else "action_click_failed"
            Thread.sleep(720)
            var selectedNow = awaitYouTubeVideosVerified(1_400)
            if (!selectedNow) {
                val gestureTap = bounds.width() > 0 && bounds.height() > 0 &&
                    gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())
                clickResult += if (gestureTap) "+gesture_tap" else "+gesture_tap_failed"
                Thread.sleep(450)
                selectedNow = awaitYouTubeVideosVerified(1_800)
            }
            DiagnosticLogger.action(
                diag,
                "youtube_videos_tab_check",
                describeYouTubeVideosTab(cand),
                selectedNow,
                "selectedBefore=${cand.selected} selectedAfter=$selectedNow " +
                    "clickResult=$clickResult verified=$selectedNow attempt=$attempt"
            )
            if (selectedNow) {
                val freshTab = rootInActiveWindow?.let { freshRoot ->
                    val freshHits = collectYouTubeVideosTabHits(freshRoot)
                    val freshChosen = YouTubeChannelPage.pickVideosTab(
                        freshHits.map { it.candidate },
                        findYouTubeSubscribeBottom(freshRoot)
                    )
                    freshHits.firstOrNull { it.candidate == freshChosen }?.candidate
                }
                lastYouTubeVideosTabBottom = freshTab?.bottom ?: cand.bottom
                return true
            }
            if (attempt < maxAttempts - 1) {
                // Retry with a fresh tree, nudging only the tab strip / top.
                revealYouTubeVideosTab()
                Thread.sleep(450)
            }
        }
        lastYouTubeVideosTabBottom = 0
        DiagnosticLogger.action(
            diag,
            "youtube_videos_gate_aborted",
            lastCandidate?.let { describeYouTubeVideosTab(it) } ?: "candidate=none",
            false,
            "hard gate: Videos tab not positively verified after $maxAttempts attempts; " +
                "refusing to scroll Home or play a Home-feed video"
        )
        return false
    }

    /** Polls fresh roots until the Videos tab hard gate positively passes. */
    private fun awaitYouTubeVideosVerified(timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val root = rootInActiveWindow
            if (root != null && youtubeVideosTabVerified(root)) return true
            if (SystemClock.uptimeMillis() >= deadline) return false
            Thread.sleep(220)
        }
    }

    /** Visible sort-chip labels around the Videos tab header/list. */
    private fun collectYouTubeSortLabels(root: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || out.size >= 20 || !node.isVisibleToUser) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (YouTubeChannelPage.isVideosSortChip(text)) out.add(text)
            if (YouTubeChannelPage.isVideosSortChip(desc)) out.add(desc)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return out.distinct()
    }

    /** Finds the exact Latest sort chip node when it is visible. */
    private fun findYouTubeLatestSortNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || found != null || !node.isVisibleToUser) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            if (YouTubeChannelPage.isLatestSortChip(text) ||
                YouTubeChannelPage.isLatestSortChip(desc)
            ) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    found = node
                    return
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return found
    }

    /**
     * True when a real channel tab-row node for [label] reports selected /
     * checked. Bottom-nav "Home" buttons have no tab-row signal and are ignored.
     */
    private fun isChannelTabSelected(root: AccessibilityNodeInfo, label: String): Boolean {
        val want = YouTubeChannelPage.normalizeTabLabel(label)
        var found = false
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || found || !node.isVisibleToUser) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val cls = node.className?.toString().orEmpty()
            val id = node.viewIdResourceName.orEmpty()
            val labelMatch = YouTubeChannelPage.normalizeTabLabel(text) == want ||
                YouTubeChannelPage.normalizeTabLabel(desc) == want
            if (labelMatch) {
                val idTab = id.contains("tabs_bar", ignoreCase = true)
                val clsTab = cls.contains("TabLayout", ignoreCase = true) ||
                    cls.contains("tab", ignoreCase = true)
                val siblings = siblingLabels(node)
                val channelSiblings = siblings
                    .map { YouTubeChannelPage.normalizeTabLabel(it) }
                    .filter { it in CHANNEL_TAB_LABELS && it != want }
                    .distinct()
                val hasSib = channelSiblings.size >= 2
                if ((idTab || clsTab || hasSib) &&
                    (isNodeSelectionActive(node) || hasSelectedTabAncestor(node))
                ) {
                    found = true
                    return
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return found
    }

    private val CHANNEL_TAB_LABELS = setOf(
        "home", "videos", "shorts", "live", "playlists", "posts", "community",
        "podcasts", "about", "channels", "store", "releases"
    )

    /**
     * Hard-gate verification of the active Videos tab: a selected real Videos
     * tab/container, OR Videos-only sort chips (Latest/Popular/Oldest) visible
     * with Home-only selection cleared.
     */
    private fun youtubeVideosTabVerified(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val hits = collectYouTubeVideosTabHits(root)
        val sortLabels = collectYouTubeSortLabels(root)
        val homeSelected = isChannelTabSelected(root, "Home")
        return YouTubeChannelPage.isVideosTabVerified(
            hits.map { it.candidate },
            sortLabels,
            homeSelected
        )
    }

    /**
     * Reveals off-screen Videos tab. Scrolls only the horizontal tab strip
     * when it is visible; if the page is scrolled down and the tab row is not
     * visible, scrolls back to the top. Never scrolls the Home feed down.
     */
    private fun revealYouTubeVideosTab(): Boolean {
        val root = rootInActiveWindow ?: return false
        val anchor = findYouTubeTabStripNode(root)
        if (anchor != null) {
            val r = Rect()
            anchor.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                val y = r.centerY().toFloat()
                val dm = resources.displayMetrics
                val fromX = dm.widthPixels * 0.84f
                val toX = dm.widthPixels * 0.16f
                val path = Path().apply {
                    moveTo(fromX, y)
                    lineTo(toX, y)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0, 260)
                val dispatched = runCatching {
                    dispatch(GestureDescription.Builder().addStroke(stroke).build())
                }.getOrDefault(false)
                DiagnosticLogger.action(
                    DiagnosticLogger.current,
                    "youtube_videos_tab_scroll",
                    "horizontal tab strip",
                    dispatched,
                    "bounds=${r.toShortString()} fromX=$fromX toX=$toX y=$y"
                )
                if (dispatched) return true
            }
        }
        // Tab row off-screen: move the page back up to the channel header.
        val scrolled = scrollUp()
        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "youtube_videos_tab_scroll",
            "back_to_top",
            scrolled,
            "no visible tab strip; scrolled page up to reveal channel tabs"
        )
        return scrolled
    }

    private fun findYouTubeTabStripNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || found != null || !node.isVisibleToUser) return
            val id = node.viewIdResourceName.orEmpty()
            val cls = node.className?.toString().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val isTabNode = id.contains("tabs_bar", ignoreCase = true) ||
                cls.contains("TabLayout", ignoreCase = true) ||
                YouTubeChannelPage.normalizeTabLabel(text) in CHANNEL_TAB_LABELS &&
                    siblingLabels(node).any {
                        YouTubeChannelPage.normalizeTabLabel(it) in CHANNEL_TAB_LABELS
                    } ||
                YouTubeChannelPage.normalizeTabLabel(desc) in CHANNEL_TAB_LABELS &&
                    siblingLabels(node).any {
                        YouTubeChannelPage.normalizeTabLabel(it) in CHANNEL_TAB_LABELS
                    }
            if (isTabNode) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0 && r.height() <= dp(180)) {
                    found = node
                    return
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return found
    }

    private fun describeYouTubeVideosTab(
        cand: YouTubeChannelPage.VideosTabCandidate
    ): String =
        "text='${cand.text}' desc='${cand.contentDescription}' " +
            "bounds=[${cand.left},${cand.top}][${cand.right},${cand.bottom}] " +
            "id=${cand.viewId} cls=${cand.className} clickable=${cand.clickable} " +
            "selected=${cand.selected} tabRow=${cand.inTabContainer || cand.hasTabSiblings}"

    private data class YouTubeVideosTabHit(
        val candidate: YouTubeChannelPage.VideosTabCandidate,
        val node: AccessibilityNodeInfo
    )

    /** Bottom y of the visible Subscribe/Subscribed button on a channel page. */
    private fun findYouTubeSubscribeBottom(root: AccessibilityNodeInfo): Int? {
        var bestTop = Int.MAX_VALUE
        var bottom: Int? = null
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || !node.isVisibleToUser) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = "$text $desc"
            if (Regex("\\b(?:subscribe|subscribed)\\b", RegexOption.IGNORE_CASE)
                    .containsMatchIn(label)
            ) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0 && r.top < bestTop) {
                    bestTop = r.top
                    bottom = r.bottom
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return bottom
    }

    /** Collects every visible exact "Videos" label anywhere in the fresh tree. */
    private fun collectYouTubeVideosTabHits(
        root: AccessibilityNodeInfo
    ): List<YouTubeVideosTabHit> {
        val out = mutableListOf<YouTubeVideosTabHit>()
        collectYouTubeVideosTabHits(root, out, 0, inTabContainer = false)
        return out
    }

    private fun collectYouTubeVideosTabHits(
        node: AccessibilityNodeInfo,
        out: MutableList<YouTubeVideosTabHit>,
        depth: Int,
        inTabContainer: Boolean
    ) {
        if (depth > 40 || out.size >= 40 || !node.isVisibleToUser) return
        val cls = node.className?.toString().orEmpty()
        val id = node.viewIdResourceName.orEmpty()
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val container = inTabContainer ||
            cls.contains("TabLayout", ignoreCase = true) ||
            id.contains("tabs_bar", ignoreCase = true)
        if (YouTubeChannelPage.isExactVideosTabLabel(text) ||
            YouTubeChannelPage.isExactVideosTabLabel(desc)
        ) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0) {
                val selected = isNodeSelectionActive(node) ||
                    hasSelectedTabAncestor(node)
                out.add(
                    YouTubeVideosTabHit(
                        YouTubeChannelPage.VideosTabCandidate(
                            text = text,
                            contentDescription = desc,
                            className = cls,
                            viewId = id,
                            top = r.top,
                            bottom = r.bottom,
                            left = r.left,
                            right = r.right,
                            clickable = node.isClickable,
                            selected = selected,
                            inTabContainer = container,
                            siblingLabels = siblingLabels(node)
                        ),
                        node
                    )
                )
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectYouTubeVideosTabHits(child, out, depth + 1, container)
        }
    }

    /**
     * Labels of siblings in the same horizontal band as [node]. A body heading
     * sitting in a vertical list has no same-band channel siblings, while the
     * channel tab row (Home / Videos / Shorts / Playlists / Posts...) does.
     */
    private fun siblingLabels(node: AccessibilityNodeInfo): List<String> {
        val parent = node.parent ?: return emptyList()
        val nodeRect = Rect()
        node.getBoundsInScreen(nodeRect)
        if (nodeRect.height() <= 0 || nodeRect.height() > dp(180)) return emptyList()
        val labels = mutableListOf<String>()
        val count = minOf(parent.childCount, 16)
        for (i in 0 until count) {
            val sib = parent.getChild(i) ?: continue
            if (sib === node || !sib.isVisibleToUser) continue
            val r = Rect()
            sib.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0 || r.height() > dp(180)) continue
            val sameBand = kotlin.math.abs(r.centerY() - nodeRect.centerY()) <=
                maxOf(dp(24), minOf(nodeRect.height(), r.height()) / 2)
            if (!sameBand) continue
            val t = sib.text?.toString()?.trim().orEmpty()
            val d = sib.contentDescription?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) labels.add(t)
            if (d.isNotEmpty()) labels.add(d)
        }
        return labels
    }

    /** True when this node or any visible descendant exposes selected/checked. */
    private fun isNodeSelectionActive(
        node: AccessibilityNodeInfo,
        depth: Int = 0
    ): Boolean {
        if (depth > 12 || !node.isVisibleToUser) return false
        if (node.isSelected || node.isChecked) return true
        val state = if (Build.VERSION.SDK_INT >= 30) {
            node.stateDescription?.toString().orEmpty()
        } else {
            ""
        }
        val label = "${node.text?.toString().orEmpty()} " +
            "${node.contentDescription?.toString().orEmpty()}"
        if (state.contains("selected", ignoreCase = true) ||
            state.contains("checked", ignoreCase = true) ||
            label.contains("selected", ignoreCase = true)
        ) {
            return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (isNodeSelectionActive(child, depth + 1)) return true
        }
        return false
    }

    /** Selection may live on the clickable tab ancestor of the text label. */
    private fun hasSelectedTabAncestor(node: AccessibilityNodeInfo): Boolean {
        var p = node.parent
        var hops = 0
        while (p != null && hops < 4) {
            if (p.isSelected || p.isChecked) return true
            val state = if (Build.VERSION.SDK_INT >= 30) {
                p.stateDescription?.toString().orEmpty()
            } else {
                ""
            }
            if (state.contains("selected", ignoreCase = true) ||
                state.contains("checked", ignoreCase = true)
            ) {
                return true
            }
            p = p.parent
            hops++
        }
        return false
    }

    private fun youtubeVideosTabSelected(): Boolean {
        val root = rootInActiveWindow ?: return false
        return youtubeVideosTabSelected(root)
    }

    private fun youtubeVideosTabSelected(root: AccessibilityNodeInfo): Boolean =
        youtubeVideosTabVerified(root)

    private fun findYouTubeChannelCard(channel: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val height = resources.displayMetrics.heightPixels
        val minTop = (height * 0.22f).toInt()
        val found = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectYouTubeChannelCards(root, channel, found, 0, minTop, height)
        if (found.isEmpty()) return null
        return found.minByOrNull { it.second }?.first
    }

    private fun collectYouTubeChannelCards(
        node: AccessibilityNodeInfo,
        channel: String,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        depth: Int,
        minTop: Int,
        maxBottom: Int
    ) {
        if (depth > 40 || !node.isVisibleToUser) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val screenW = resources.displayMetrics.widthPixels
        val plausibleCard = depth > 0 &&
            bounds.width() > 0 && bounds.height() > 0 &&
            bounds.height() < maxBottom * 0.35f &&
            bounds.width() < screenW * 0.98f
        if (plausibleCard && bounds.centerY() in minTop..maxBottom) {
            val texts = mutableListOf<String>()
            collectTexts(node, texts, 24)
            val joined = texts.joinToString(" ").lowercase(Locale.US)
            val desc = node.contentDescription?.toString()?.lowercase(Locale.US).orEmpty()
            val haystack = "$joined $desc"
            val namesChannel = haystack.contains(channel.lowercase(Locale.US))
            val looksChannel = haystack.contains("subscriber") ||
                haystack.contains("@") || haystack.contains(" channel")
            val hasVideoDuration = Regex("\\b\\d{1,2}:\\d{2}\\b").containsMatchIn(haystack) ||
                haystack.contains(" views")
            if (namesChannel && looksChannel && !hasVideoDuration) {
                val row = nearestClickable(node) ?: node
                val rowBounds = Rect()
                row.getBoundsInScreen(rowBounds)
                if (rowBounds.width() > 0 && rowBounds.height() > 0 &&
                    rowBounds.height() < maxBottom * 0.35f
                ) {
                    out.add(row to rowBounds.centerY())
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectYouTubeChannelCards(child, channel, out, depth + 1, minTop, maxBottom)
        }
    }

    @Volatile
    private var lastYouTubeVideosTabBottom: Int = 0

    /**
     * Opens the channel exactly like the working "go to channel" path, verifies
     * the Videos tab is active, waits for the list to settle, then taps the
     * topmost real video row below the tab bar and above the bottom nav.
     */
    fun openYouTubeChannelRecentBlocking(channel: String): Boolean {
        val diag = DiagnosticLogger.current
        DiagnosticLogger.action(
            diag,
            "youtube_channel_command",
            channel,
            true,
            "recent=true; open channel, gate Videos tab, tap latest upload"
        )
        // Promo dismissal, channel search/card tap and channel page arrival.
        if (!openYouTubeChannelBlocking(channel)) return false
        // Hard gate: never scroll or tap the Home feed. Verify the Videos tab
        // is actually active (selected real tab or Videos-only sort chips).
        if (!youtubeVideosTabVerified(rootInActiveWindow)) {
            val switched = ensureYouTubeVideosTab()
            val active = switched || youtubeVideosTabVerified(rootInActiveWindow)
            DiagnosticLogger.action(
                diag,
                "youtube_videos_tab_check",
                if (active) "verified_before_recent" else "not_verified_before_recent",
                active,
                "selectedBefore=false selectedAfter=$active " +
                    "clickResult=retry_ensure verified=$active"
            )
            if (!active) {
                lastYouTubeVideosTabBottom = 0
                DiagnosticLogger.action(
                    diag,
                    "youtube_videos_gate_aborted",
                    "channel=$channel",
                    false,
                    "Videos tab unconfirmed after channel open; refusing to scroll Home " +
                        "or tap Home-feed rows"
                )
                return false
            }
        } else {
            DiagnosticLogger.action(
                diag,
                "youtube_videos_tab_check",
                "verified_after_channel_open",
                true,
                "selectedAfter=true clickResult=already_selected verified=true"
            )
        }
        // Let the Videos list finish laying out below the tab row.
        Thread.sleep(800)
        // Sort chip: if a visible Latest chip is not already selected, tap it.
        val sortRoot = rootInActiveWindow
        val sortLabels = sortRoot?.let { collectYouTubeSortLabels(it) } ?: emptyList()
        var latestNode = sortRoot?.let { findYouTubeLatestSortNode(it) }
        var latestSelected = latestNode?.let {
            isNodeSelectionActive(it) || hasSelectedTabAncestor(it)
        } ?: false
        var sortTapped = false
        var sortVia = "none"
        if (latestNode != null &&
            YouTubeChannelPage.shouldTapLatestSort(sortLabels, latestSelected)
        ) {
            val r = Rect()
            latestNode.getBoundsInScreen(r)
            val target = nearestClickable(latestNode)
            val clicked = runCatching {
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }.getOrDefault(false)
            if (clicked) {
                sortTapped = true
                sortVia = "action_click"
            } else if (r.width() > 0 && r.height() > 0 &&
                gestureAt(r.centerX().toFloat(), r.centerY().toFloat())
            ) {
                sortTapped = true
                sortVia = "dispatch_gesture"
            }
            Thread.sleep(650)
            val freshRoot = rootInActiveWindow
            latestNode = freshRoot?.let { findYouTubeLatestSortNode(it) }
            latestSelected = latestNode?.let {
                isNodeSelectionActive(it) || hasSelectedTabAncestor(it)
            } ?: false
            if (!latestSelected && r.width() > 0 && r.height() > 0 &&
                sortVia != "dispatch_gesture" &&
                gestureAt(r.centerX().toFloat(), r.centerY().toFloat())
            ) {
                sortTapped = true
                sortVia += "+dispatch_gesture"
                Thread.sleep(550)
                latestNode = rootInActiveWindow?.let { findYouTubeLatestSortNode(it) }
                latestSelected = latestNode?.let {
                    isNodeSelectionActive(it) || hasSelectedTabAncestor(it)
                } ?: false
            }
        }
        DiagnosticLogger.action(
            diag,
            "youtube_recent_sort_check",
            "Latest",
            !sortLabels.any { YouTubeChannelPage.isLatestSortChip(it) } || latestSelected,
            "labels=$sortLabels latestFound=${latestNode != null} " +
                "selectedBefore=${!YouTubeChannelPage.shouldTapLatestSort(sortLabels, latestSelected)} " +
                "tapped=$sortTapped via=$sortVia selectedAfter=$latestSelected"
        )
        val beforeSignature = youtubeScreenSignature()
        var row = firstYouTubeVideoRow()
        var attempts = 0
        while (row == null && attempts < 4) {
            Thread.sleep(400)
            row = firstYouTubeVideoRow()
            attempts++
        }
        if (row == null) {
            // At most one small nudge scroll to bring a row inside the
            // Videos list band; never repeatedly scroll the feed.
            val dm = resources.displayMetrics
            val path = Path().apply {
                moveTo(dm.widthPixels * 0.5f, dm.heightPixels * 0.68f)
                lineTo(dm.widthPixels * 0.5f, dm.heightPixels * 0.56f)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, 180)
            val nudged = runCatching {
                dispatch(GestureDescription.Builder().addStroke(stroke).build())
            }.getOrDefault(false)
            if (nudged) {
                Thread.sleep(700)
                row = firstYouTubeVideoRow()
            }
            DiagnosticLogger.action(
                diag,
                "youtube_recent_sort_check",
                "row_nudge",
                row != null,
                "one small nudge after gate passed; nudged=$nudged rowFound=${row != null}"
            )
        }
        if (row == null) {
            DiagnosticLogger.action(
                diag,
                "youtube_recent_video_tap",
                "no_video_row",
                false,
                "bounds=[] text='' desc='' clickResult=none verified=false"
            )
            return false
        }
        val bounds = Rect()
        row.getBoundsInScreen(bounds)
        val description = describeYouTubeVideoRow(row, bounds)
        if (bounds.width() > 0 && bounds.height() > 0) showTargetRing(bounds)
        var clickResult = ""
        var verified = false
        val target = nearestClickable(row)
        val actionClick = runCatching {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        clickResult = if (actionClick) "action_click" else "action_click_failed"
        if (actionClick) {
            verified = awaitYouTubeRecentPlayback(timeoutMs = 2_500)
        }
        if (!verified) {
            // ACTION_CLICK did not navigate/play: tap the row center instead.
            val gestureTap = bounds.width() > 0 && bounds.height() > 0 &&
                gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())
            clickResult += if (gestureTap) "+gesture_tap" else "+gesture_tap_failed"
            verified = awaitYouTubeRecentPlayback(timeoutMs = 3_500)
        }
        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "youtube_recent_video_tap",
            description,
            verified,
            "clickResult=$clickResult verified=$verified " +
                "beforeSignature='${beforeSignature.take(90)}' " +
                "afterSignature='${youtubeScreenSignature().take(90)}'"
        )
        return verified
    }

    private fun describeYouTubeVideoRow(row: AccessibilityNodeInfo, bounds: Rect): String {
        val text = row.text?.toString()?.trim().orEmpty().replace('\n', ' ')
        val desc = row.contentDescription?.toString()?.trim().orEmpty().replace('\n', ' ')
        return "bounds=[${bounds.left},${bounds.top}][${bounds.right},${bounds.bottom}] " +
            "text='${text.take(160)}' desc='${desc.take(160)}'"
    }

    /** Visible text/description signature used to detect the watch page change. */
    private fun youtubeScreenSignature(): String {
        val root = rootInActiveWindow ?: return ""
        val texts = mutableListOf<String>()
        collectTexts(root, texts, 40)
        return texts.joinToString("|")
    }

    /**
     * Verifies the tap really navigated to YouTube's player (or the channel tab
     * row went away and playback controls/audio became active), so a still-live
     * inline preview on the Videos tab is not mistaken for success.
     */
    private fun awaitYouTubeRecentPlayback(
        timeoutMs: Long = 3_000
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val root = rootInActiveWindow
            if (root != null) {
                if (youtubeWatchScreenVisible(root)) return true
                val tabsActive = youtubeVideosTabSelected(root)
                val audioActive = getSystemService(AudioManager::class.java)
                    ?.isMusicActive == true
                if (!tabsActive &&
                    (audioActive || hasYouTubePlayerControl(root, 0))
                ) {
                    return true
                }
            }
            if (System.currentTimeMillis() >= deadline) return false
            Thread.sleep(300)
        }
    }

    private fun youtubeWatchScreenVisible(root: AccessibilityNodeInfo, depth: Int = 0): Boolean {
        if (depth > 24) return false
        val id = root.viewIdResourceName.orEmpty()
        val desc = root.contentDescription?.toString()?.trim().orEmpty()
        if (id.contains("watch_player") ||
            id.contains("player_control_play_pause_replay_button") ||
            desc.equals("Video player", ignoreCase = true) ||
            desc.equals("Minimise", ignoreCase = true) ||
            desc.equals("Minimize", ignoreCase = true)
        ) {
            return true
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            if (youtubeWatchScreenVisible(child, depth + 1)) return true
        }
        return false
    }

    private fun firstYouTubeVideoRow(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val height = resources.displayMetrics.heightPixels
        // Start directly below the active Videos tab bar (not at a hard 30%
        // screen fraction, which skipped the top video on the log's tree).
        val tabBottom = lastYouTubeVideosTabBottom.takeIf { it > 0 }
            ?: currentYouTubeVideosTabBottom(root)
            ?: (height * 0.15f).toInt()
        val minTop = tabBottom + dp(2)
        // Never cross into the bottom navigation bar.
        val bottomNavTop = youtubeBottomNavigationTop(root)
        val maxBottom = minOf(height, bottomNavTop)
        if (maxBottom <= minTop) return null
        val found = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectYouTubeVideoRows(root, found, 0, minTop, maxBottom)
        return found.minByOrNull { it.second }?.first
    }

    private fun currentYouTubeVideosTabBottom(root: AccessibilityNodeInfo): Int? {
        val hits = collectYouTubeVideosTabHits(root)
        val chosen = YouTubeChannelPage.pickVideosTab(
            hits.map { it.candidate },
            findYouTubeSubscribeBottom(root)
        )
        return hits.firstOrNull { it.candidate == chosen }?.candidate?.bottom
    }

    private fun youtubeBottomNavigationTop(root: AccessibilityNodeInfo): Int {
        val height = resources.displayMetrics.heightPixels
        var best = height
        fun scan(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || !node.isVisibleToUser) return
            val label = (node.contentDescription ?: node.text)?.toString()
                ?.trim()?.lowercase(Locale.US).orEmpty()
            if (label in youtubeBottomNavLabels) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.top > height * 0.72f && r.top < best) best = r.top
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                scan(child, depth + 1)
            }
        }
        scan(root, 0)
        return if (best < height) best else (height * 0.94f).toInt()
    }

    private fun collectYouTubeVideoRows(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        depth: Int,
        minTop: Int,
        maxBottom: Int
    ) {
        if (depth > 40 || !node.isVisibleToUser) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val maxHeight = (maxBottom * 0.45f).toInt()
        val insideVideosList = YouTubeChannelPage.isVideosListRow(
            bounds.top,
            bounds.bottom,
            minTop,
            maxBottom
        )
        val candidatesRow = node.isClickable && bounds.width() > 0 &&
            bounds.height() >= dp(56) && bounds.height() <= maxHeight &&
            insideVideosList
        if (candidatesRow && youtubeRowHasMetadata(node) &&
            !youtubeRowIsAd(node) && !youtubeRowIsShorts(node)
        ) {
            val texts = youtubeRowTexts(node)
            val skipRow = texts.any { t ->
                YouTubeChannelPage.isVideosSortChip(t) ||
                    t.endsWith(" latest") ||
                    t == "sort by" || t.startsWith("sort ") ||
                    t == "subscribe" || t == "subscribed" ||
                    t.startsWith("subscribe") || t.startsWith("subscribed") ||
                    t == "videos" || t == "home" || t == "shorts" ||
                    t == "playlists" || t == "channel" ||
                    t.startsWith("channel ")
            }
            if (!skipRow) out.add(node to bounds.top)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectYouTubeVideoRows(child, out, depth + 1, minTop, maxBottom)
        }
    }

    private val youtubeBottomNavLabels = setOf(
        "home", "shorts", "create", "you", "subscriptions", "library"
    )

    // ------------------------------------------------------------------ Maps

    enum class MapsStep { READY, LOCATION_OFF, NEED_START, LOCATION_TIMEOUT, FAILED }

    /**
     * True while Location permission is granted and a provider is on. Used
     * only for diagnostics; the actual fix wait also polls last-known fixes.
     */
    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /** True when the system Location master toggle is on (no permission needed). */
    fun deviceLocationEnabled(): Boolean {
        val manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { manager.isLocationEnabled }.getOrDefault(false)
        } else {
            runCatching {
                manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) ||
                    manager.isProviderEnabled(LocationManager.PASSIVE_PROVIDER)
            }.getOrDefault(false)
        }
    }

    /**
     * Checks the real system Location state: runtime permission plus the
     * master Location toggle (LocationManager.isLocationEnabled on API 28+,
     * provider fallback on older releases). Logs maps_location_state.
     */
    fun locationStatus(): MapsAssistant.LocationStatus {
        val permission = hasLocationPermission()
        val manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val enabled = if (manager == null) false else deviceLocationEnabled()
        val providers = if (manager == null) emptyList() else listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
        ).filter { p -> runCatching { manager.isProviderEnabled(p) }.getOrDefault(false) }
        val status = MapsAssistant.locationStatus(permission, enabled)
        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "maps_location_state",
            status.name.lowercase(Locale.US),
            status == MapsAssistant.LocationStatus.ON,
            "permission=$permission enabled=$enabled " +
                "providers=${providers.joinToString(",").ifEmpty { "none" }} " +
                "source=LocationManager api=${Build.VERSION.SDK_INT}"
        )
        return status
    }

    private fun formatCurrentLocation(location: Location): String {
        val lat = String.format(Locale.US, "%.6f", location.latitude)
        val lon = String.format(Locale.US, "%.6f", location.longitude)
        return "$lat,$lon"
    }

    /**
     * Waits up to [timeoutMs] (5 seconds by default) for a GPS/network fix.
     * Uses the freshest last-known fix first, then listens for live updates
     * with progressive retries. Logs maps_gps_wait, maps_default_origin and
     * maps_gps_timeout. Returns "lat,lng" or null on timeout/permission denial.
     */
    fun currentLocationBlocking(timeoutMs: Long = MapsAssistant.GPS_TIMEOUT_MS): String? {
        val diag = DiagnosticLogger.current
        val started = SystemClock.elapsedRealtime()
        val manager = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val status = locationStatus()
        if (manager == null || status != MapsAssistant.LocationStatus.ON) {
            DiagnosticLogger.action(
                diag,
                "maps_gps_wait",
                "current location",
                false,
                "location status=${status.name.lowercase(Locale.US)} " +
                    "manager=${manager != null}"
            )
            DiagnosticLogger.action(
                diag,
                "maps_gps_timeout",
                "current location",
                false,
                "location unavailable: status=${status.name.lowercase(Locale.US)}"
            )
            return null
        }
        val providers = (
            listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            ) + runCatching { manager.getProviders(true).toList() }.getOrDefault(emptyList())
            ).distinct().filter { p ->
            runCatching { manager.isProviderEnabled(p) }.getOrDefault(false)
        }
        fun lastKnown(): Location? = providers.mapNotNull { p ->
            runCatching { manager.getLastKnownLocation(p) }.getOrNull()
        }.maxByOrNull { it.time }

        var best: Location? = lastKnown()
        if (best != null) {
            val formatted = formatCurrentLocation(best!!)
            val elapsed = SystemClock.elapsedRealtime() - started
            DiagnosticLogger.action(
                diag,
                "maps_gps_wait",
                "current location",
                true,
                "last known fix elapsed=${elapsed}ms"
            )
            DiagnosticLogger.action(
                diag,
                "maps_default_origin",
                formatted,
                true,
                "origin missing; using last known current location"
            )
            return formatted
        }

        val latch = CountDownLatch(1)
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (best == null || location.time >= (best?.time ?: 0L)) {
                    best = location
                    latch.countDown()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

            override fun onProviderEnabled(provider: String) {}

            override fun onProviderDisabled(provider: String) {}
        }
        var registered = 0
        for (provider in providers) {
            runCatching {
                manager.requestLocationUpdates(
                    provider, 0L, 0f, listener, Looper.getMainLooper()
                )
                registered++
            }
        }
        var attempts = 0
        try {
            while (best == null) {
                val elapsed = SystemClock.elapsedRealtime() - started
                if (MapsAssistant.gpsTimedOut(elapsed, timeoutMs)) break
                val remaining = (timeoutMs - elapsed).coerceAtLeast(1L)
                val wait = minOf(MapsAssistant.gpsRetryDelayMs(attempts), remaining)
                val gotUpdate = latch.await(wait, TimeUnit.MILLISECONDS)
                if (gotUpdate && best != null) break
                lastKnown()?.let { fix ->
                    if (best == null) {
                        best = fix
                        latch.countDown()
                    }
                }
                attempts++
            }
        } finally {
            runCatching { manager.removeUpdates(listener) }
        }
        val elapsed = SystemClock.elapsedRealtime() - started
        val fix = best
        if (fix != null) {
            val formatted = formatCurrentLocation(fix)
            DiagnosticLogger.action(
                diag,
                "maps_gps_wait",
                "current location",
                true,
                "elapsed=${elapsed}ms attempts=$attempts providers=$registered"
            )
            DiagnosticLogger.action(
                diag,
                "maps_default_origin",
                formatted,
                true,
                "origin missing; using live current location"
            )
            return formatted
        }
        DiagnosticLogger.action(
            diag,
            "maps_gps_wait",
            "current location",
            false,
            "elapsed=${elapsed}ms attempts=$attempts providers=$registered"
        )
        DiagnosticLogger.action(
            diag,
            "maps_gps_timeout",
            "current location",
            false,
            "no GPS/network fix within ${timeoutMs}ms"
        )
        return null
    }

    /**
     * Opens directions for [destination] from the current Maps screen. A
     * missing origin defaults to the phone's current location (waits up to
     * 5 seconds for GPS). Returns LOCATION_TIMEOUT/LOCATION_OFF/NEED_START
     * instead of pretending navigation started.
     */
    fun mapsDirectionsBlocking(destination: String, origin: String? = null): MapsStep {
        val startPoint = if (MapsAssistant.needsCurrentLocation(origin)) {
            if (locationStatus() != MapsAssistant.LocationStatus.ON) {
                return MapsStep.LOCATION_OFF
            }
            currentLocationBlocking() ?: return MapsStep.LOCATION_TIMEOUT
        } else {
            origin!!.trim()
        }
        Thread.sleep(1400)
        if (MapsAssistant.isLocationOff(screenTexts())) return MapsStep.LOCATION_OFF
        var tapped = tapMapsDirections()
        if (!tapped) {
            // The geo: deep link can land on a plain map; search the place first.
            if (searchInAppBlocking(destination)) {
                Thread.sleep(1800)
                hideImeIfVisible()
            }
            tapped = tapMapsDirections()
        }
        if (!tapped) return MapsStep.FAILED
        Thread.sleep(1400)
        val texts = screenTexts()
        if (MapsAssistant.isLocationOff(texts)) return MapsStep.LOCATION_OFF
        if (mapsStartFieldEmpty()) {
            // Missing origin defaults to current location (or the user's
            // explicit origin); fill it instead of asking for a start point.
            val filled = mapsFillStartAndDirectionsBlocking(startPoint)
            return when (filled) {
                MapsStep.READY -> MapsStep.READY
                MapsStep.LOCATION_OFF -> MapsStep.LOCATION_OFF
                else -> if (mapsStartFieldEmpty()) MapsStep.NEED_START else MapsStep.FAILED
            }
        }
        return MapsStep.READY
    }

    /** Fills the start point and taps Directions. */
    fun mapsFillStartAndDirectionsBlocking(start: String): MapsStep {
        val root = rootInActiveWindow ?: return MapsStep.FAILED
        val field = findMapsStartField(root) ?: findFirstEditText(root)
            ?: return MapsStep.FAILED
        if (!setText(field, start)) return MapsStep.FAILED
        Thread.sleep(900)
        // Choose the first suggestion when Maps offers one.
        clickOnTextBlocking(start, maxScrolls = 0, allowRisky = true)
        Thread.sleep(1200)
        if (!tapMapsDirections()) return MapsStep.FAILED
        Thread.sleep(1400)
        val texts = screenTexts()
        if (MapsAssistant.isLocationOff(texts)) return MapsStep.LOCATION_OFF
        return MapsStep.READY
    }

    private fun tapMapsDirections(): Boolean {
        val root = rootInActiveWindow ?: return false
        val labels = listOf("Directions", "Start directions", "Start navigation", "Navigate")
        for (label in labels) {
            val node = findNodeByDescriptionContains(root, label)
                ?: findNodeByText(root, label)
            if (node != null && tapNode(node)) return true
        }
        return false
    }

    private fun mapsStartFieldEmpty(): Boolean {
        val root = rootInActiveWindow ?: return false
        val fields = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, fields)
        return fields.any { node ->
            val text = node.text?.toString()?.trim().orEmpty()
            val joined = "$text ${node.hintText?.toString().orEmpty()} " +
                "${node.contentDescription?.toString().orEmpty()}"
            text.isEmpty() && MapsAssistant.needsStartPoint(listOf(joined))
        }
    }

    private fun findMapsStartField(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val fields = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, fields)
        return fields.firstOrNull { node ->
            val joined = "${node.text?.toString().orEmpty()} " +
                "${node.hintText?.toString().orEmpty()} " +
                "${node.contentDescription?.toString().orEmpty()}"
            MapsAssistant.needsStartPoint(listOf(joined))
        }
    }

    // ------------------------------------------------------------------ Camera

    /**
     * Selects Photo/Video mode and flips the lens only when the switch button
     * names the requested side. Never taps the shutter.
     */
    fun cameraPrepareBlocking(mode: String?, lens: String?): Boolean {
        Thread.sleep(1200)
        var selected = true
        // Switch Photo/Video first: some OEM cameras reset to Photo when the
        // lens is flipped before the mode change.
        when (mode) {
            "video" -> selected = selectCameraMode("Video") && cameraModeSelected("Video")
            "photo" -> selected = selectCameraMode("Photo") && cameraModeSelected("Photo")
        }
        // Only flip the lens after Video (or Photo) mode is verified.
        when (lens) {
            "front" -> tapCameraLensSwitch(FRONT_LENS_LABELS)
            "back" -> tapCameraLensSwitch(BACK_LENS_LABELS)
        }
        // Flipping the lens must not leave the preview back on Photo mode.
        if (mode == "video" && lens != null) {
            if (!cameraModeSelected("Video")) {
                selected = selectCameraMode("Video") && cameraModeSelected("Video")
            }
        }
        return if (mode == "video") selected && cameraModeSelected("Video") else selected
    }

    /**
     * Opens/verifies Camera Video mode without ever tapping Record. Samsung's
     * carousel is tapped by exact VIDEO button text at its centre coordinate
     * (never blind swipes, never the gallery/quick-view or shutter buttons).
     * Only after "Video, Mode" is verified does it flip the lens and re-verify.
     */
    fun prepareCameraVideoBlocking(front: Boolean): Boolean {
        Thread.sleep(1200)
        var ok = selectCameraMode("Video") && cameraModeSelected("Video")
        if (!ok) {
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "camera_video_mode",
                "Video",
                false,
                "Video mode could not be verified before lens flip"
            )
            return false
        }
        // Verified Video: switch lens only when switch_camera_button names
        // the requested target ("Switch to front camera" / "Switch to rear camera").
        val lensLabels = if (front) FRONT_LENS_LABELS else BACK_LENS_LABELS
        tapCameraLensSwitch(lensLabels)
        // Lens flip can reset the mode; re-verify Video before returning ready.
        if (!cameraModeSelected("Video")) {
            ok = selectCameraMode("Video") && cameraModeSelected("Video")
        }
        if (!ok) {
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                if (front) "camera_front_lens" else "camera_back_lens",
                if (front) "front" else "back",
                false,
                "Video mode was lost after switching lens"
            )
            return false
        }
        DiagnosticLogger.action(
            DiagnosticLogger.current,
            "camera_video_mode",
            if (front) "Video + front" else "Video + back",
            true,
            "Video mode verified; Record not tapped; pausing silently"
        )
        return true
    }

    private fun isExcludedCameraModeNode(node: AccessibilityNodeInfo): Boolean {
        val suffix = node.viewIdResourceName.orEmpty().substringAfterLast('/')
        if (suffix == "quick_view_button" || suffix == "normal_center_button") {
            return true
        }
        val desc = node.contentDescription?.toString().orEmpty()
        return desc.contains("View pictures and videos", ignoreCase = true) ||
            desc.contains("picture", ignoreCase = true) && desc.contains("video", ignoreCase = true)
    }

    private fun isSamsungCameraRoot(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        return findNodeByViewId(root, "shooting_mode_list", exactSuffix = true) != null ||
            findNodeByViewId(root, "shooting_mode_item_button", exactSuffix = true) != null ||
            currentPackage() == "com.sec.android.app.camera"
    }

    private fun selectSamsungModeBlocking(buttonText: String, modeName: String): Boolean {
        // Up to 3 fresh-tree attempts; wait 900 ms for the carousel animation
        // to settle after each exact-button centre tap. No blind swipes.
        for (attempt in 0 until 3) {
            val root = rootInActiveWindow
            if (cameraModeSelected(modeName, root)) return true
            if (root == null) break
            val button = findNodeByViewIdAndText(
                root,
                "shooting_mode_item_button",
                buttonText
            )?.takeIf { !isExcludedCameraModeNode(it) }
            if (button == null) {
                // Exact mode button not visible on this tree; wait briefly for
                // the carousel to render, never swipe blindly or tap fallbacks.
                Thread.sleep(300)
                continue
            }
            val bounds = Rect()
            button.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0) {
                showTargetRing(bounds)
                val gestured = gestureAt(
                    bounds.centerX().toFloat(),
                    bounds.centerY().toFloat()
                )
                if (!gestured) button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } else {
                button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            Thread.sleep(900)
        }
        return cameraModeSelected(modeName)
    }

    /**
     * Selects Video/Photo mode. On Samsung Camera only the exact
     * shooting_mode_item_button (VIDEO/PHOTO) is tapped; gallery quick-view,
     * shutter and blind carousel gestures are never used. Other OEM cameras
     * keep the accessibility/Jev fallback.
     */
    private fun selectCameraMode(name: String): Boolean {
        if (cameraModeSelected(name)) return true
        val initialRoot = rootInActiveWindow
        val samsung = isSamsungCameraRoot(initialRoot) ||
            findNodeByViewIdAndText(initialRoot, "shooting_mode_item_button", name.uppercase(Locale.US)) != null
        if (samsung) {
            return selectSamsungModeBlocking(name.uppercase(Locale.US), name)
        }
        val clicked = clickDescriptionBlocking(name, tries = 2) ||
            clickOnTextBlocking(name, maxScrolls = 0, allowRisky = true)
        Thread.sleep(700)
        if (clicked && cameraModeSelected(name)) return true
        // Some cameras label the mode buttons in ALL CAPS.
        if (clickOnTextBlocking(name.uppercase(Locale.US), maxScrolls = 0, allowRisky = true)) {
            Thread.sleep(700)
            if (cameraModeSelected(name)) return true
        }
        val jev = JevBoxLocator.locateIfPresent(
            this,
            "$name mode tab button near bottom of camera screen"
        )
        Thread.sleep(1000)
        return jev || cameraModeSelected(name)
    }

    private fun findNodeByViewIdAndText(
        root: AccessibilityNodeInfo?,
        idSuffix: String,
        text: String
    ): AccessibilityNodeInfo? {
        if (root == null) return null
        val id = root.viewIdResourceName?.toString().orEmpty()
        if (id.substringAfterLast('/') == idSuffix &&
            root.text?.toString()?.trim().equals(text, ignoreCase = true) &&
            root.isVisibleToUser
        ) {
            return root
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            findNodeByViewIdAndText(child, idSuffix, text)?.let { return it }
        }
        return null
    }

    /**
     * True when the camera's Video/Photo tab reports itself selected.
     * Samsung's active mode is exposed on shooting_mode_list's description
     * ("Photo, Mode" / "Video, Mode").
     */
    private fun cameraModeSelected(
        name: String,
        root: AccessibilityNodeInfo? = rootInActiveWindow
    ): Boolean {
        if (root == null) return false
        val samsungMode = findNodeByViewId(root, "shooting_mode_list", exactSuffix = true)
            ?.contentDescription?.toString()?.trim()
        if (!samsungMode.isNullOrEmpty()) {
            return samsungMode.startsWith(name, ignoreCase = true)
        }
        if (name.equals("Video", ignoreCase = true)) {
            val center = findNodeByViewId(root, "normal_center_button", exactSuffix = true)
                ?.contentDescription?.toString()?.trim()
            if (center.equals("Start recording", ignoreCase = true)) return true
            if (cameraVideoShutterVisible(root)) return true
        }
        return cameraModeNodeSelected(root, name)
    }

    /** Strict Video-mode evidence; never treat a Photo shutter as a record button. */
    private fun cameraVideoShutterVisible(root: AccessibilityNodeInfo): Boolean {
        val labels = listOf(
            "Record video", "Start video", "Start recording", "Video shutter",
            "Capture video"
        )
        return labels.any {
            findNodeByDescriptionContains(root, it) != null || findNodeByText(root, it) != null
        }
    }

    private fun cameraModeNodeSelected(node: AccessibilityNodeInfo, name: String): Boolean {
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = if (text.isNotEmpty()) text else desc
            if (label.equals(name, ignoreCase = true) ||
                desc.contains(name, ignoreCase = true)
            ) {
                val state = listOf(text, desc).joinToString(" ").lowercase(Locale.US)
                if (node.isSelected || state.contains("selected") ||
                    state.contains("checked") || state.contains("active")
                ) {
                    return true
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (cameraModeNodeSelected(child, name)) return true
        }
        return false
    }

    private fun tapCameraLensSwitch(labels: List<String>) {
        val root = rootInActiveWindow ?: return
        val wantedFront = labels === FRONT_LENS_LABELS
        val byId = findNodeByViewId(root, "switch_camera_button", exactSuffix = true)
        val node: AccessibilityNodeInfo? = if (byId != null) {
            val desc = byId.contentDescription?.toString().orEmpty()
            val matches = if (wantedFront) {
                desc.contains("front", ignoreCase = true)
            } else {
                desc.contains("rear", ignoreCase = true) ||
                    desc.contains("back", ignoreCase = true)
            }
            // The switch button names its target ("Switch to front camera" /
            // "Switch to rear camera"). If it names the other lens we are
            // already on the requested side; never tap blindly.
            if (matches) byId else null
        } else {
            // Non-Samsung fallback: description/text labels, excluding the
            // gallery thumbnail and shutter buttons explicitly.
            (labels.firstNotNullOfOrNull { findNodeByDescriptionContains(root, it) }
                ?: labels.firstNotNullOfOrNull { findNodeByText(root, it) })
                ?.takeIf { !isExcludedCameraModeNode(it) }
        }
        if (node == null) return
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return
        showTargetRing(bounds)
        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked) {
            gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat())
        }
        // 900 ms settle before re-verifying "Video, Mode".
        Thread.sleep(900)
    }

    /**
     * Legacy entry point kept for callers: prepares Camera Video mode (and the
     * front lens when requested) and NEVER taps the Record shutter. The user
     * records manually after July silently pauses.
     */
    fun startCameraRecordingBlocking(front: Boolean): Boolean =
        prepareCameraVideoBlocking(front)

    private fun ensureCameraVideoMode() {
        // A visible record button is not proof of Video mode: Photo screens
        // expose a photo shutter too. Verify the selected Video tab instead.
        if (cameraModeSelected("Video")) return
        selectCameraMode("Video")
        Thread.sleep(700)
    }

    private fun findCameraRecordButton(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val labels = listOf(
            "Record", "Start video", "Start recording", "Record video",
            "Shutter", "Capture video", "Video shutter"
        )
        for (label in labels) {
            findNodeByDescriptionContains(root, label)?.let { return it }
            findNodeByDescription(root, label)?.let { return it }
        }
        // Some cameras expose only "Stop" after recording starts; a "Shutter"
        // view id is the last safe hook before using Jev.
        val id = findNodeByViewId(root, "shutter_button")
            ?: findNodeByViewId(root, "video_shutter_button")
        return id
    }

    private data class YouTubeCandidate(
        val node: AccessibilityNodeInfo,
        val label: String,
        val top: Int,
        val row: AccessibilityNodeInfo,
        val hasMetadata: Boolean
    )

    private fun collectYouTubeCandidates(
        spec: MusicRouting.YouTubeSearchSpec
    ): List<YouTubeCandidate> {
        val root = rootInActiveWindow ?: return emptyList()
        val height = resources.displayMetrics.heightPixels
        val minTop = (height * 0.22f).toInt()
        val found = mutableListOf<YouTubeCandidate>()
        collectYouTubeCandidateNodes(root, found, 0, minTop, height)
        // One candidate per video row, preferring the longest label (title).
        return found
            .groupBy { it.rowBoundsKey() }
            .values
            .mapNotNull { group -> group.maxByOrNull { it.label.length } }
            .filter { candidate ->
                if (spec.wantsRecent) candidate.hasMetadata
                else MusicRouting.youtubeTitleMatches(spec, candidate.label)
            }
            .sortedBy { it.top }
    }

    private fun chooseYouTubeCandidate(
        spec: MusicRouting.YouTubeSearchSpec,
        candidates: List<YouTubeCandidate>
    ): YouTubeCandidate? {
        if (candidates.isEmpty()) return null
        // Recent/latest: the first playable video card after the channel header.
        if (spec.wantsRecent) return candidates.first()
        return candidates.firstOrNull {
            MusicRouting.youtubeTitleMatches(spec, it.label)
        }
    }

    private fun collectYouTubeCandidateNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<YouTubeCandidate>,
        depth: Int,
        minTop: Int,
        height: Int
    ) {
        if (depth > 36 || !node.isVisibleToUser) return
        val cls = node.className?.toString().orEmpty()
        if (!cls.contains("EditText", ignoreCase = true)) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = text.ifEmpty { desc }
            val low = label.lowercase(Locale.US)
            if (label.length in 3..300 && low !in YOUTUBE_SKIP_LABELS &&
                !low.startsWith("sponsored") && !low.startsWith("shorts")
            ) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0 && r.top >= minTop) {
                    val row = youtubeRowFor(node, height)
                    if (row != null) {
                        val rowRect = Rect()
                        row.getBoundsInScreen(rowRect)
                        if (rowRect.width() > 0 && rowRect.height() > 0 &&
                            rowRect.width() >= rowRect.height() &&
                            rowRect.height() >= dp(56) &&
                            !youtubeRowIsAd(row) && !youtubeRowIsShorts(row)
                        ) {
                            out.add(
                                YouTubeCandidate(
                                    node = node,
                                    label = label,
                                    top = r.top,
                                    row = row,
                                    hasMetadata = youtubeRowHasMetadata(row)
                                )
                            )
                        }
                    }
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectYouTubeCandidateNodes(child, out, depth + 1, minTop, height)
        }
    }

    private fun YouTubeCandidate.rowBoundsKey(): String {
        val r = Rect()
        row.getBoundsInScreen(r)
        return "${r.left},${r.top},${r.right},${r.bottom}"
    }

    /** Nearest clickable ancestor that is still a single card, not the list. */
    private fun youtubeRowFor(
        node: AccessibilityNodeInfo,
        height: Int
    ): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        val maxHeight = (height * 0.45f).toInt()
        while (n != null && hops < 7) {
            if (n.isClickable) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.height() in 1..maxHeight) return n
            }
            n = n.parent
            hops++
        }
        return null
    }

    private fun youtubeRowTexts(row: AccessibilityNodeInfo): List<String> {
        val out = mutableListOf<String>()
        collectShortTexts(row, out, 0)
        return out.map { it.trim().lowercase(Locale.US) }
    }

    private fun collectShortTexts(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        depth: Int
    ) {
        if (depth > 5 || out.size >= 20) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectShortTexts(child, out, depth + 1)
        }
    }

    private fun youtubeRowIsAd(row: AccessibilityNodeInfo): Boolean {
        val texts = youtubeRowTexts(row)
        return texts.any { it == "ad" || it == "ads" || it == "sponsored" ||
            it.startsWith("sponsored ") }
    }

    private fun youtubeRowIsShorts(row: AccessibilityNodeInfo): Boolean {
        val texts = youtubeRowTexts(row)
        return texts.any { it == "shorts" || it.startsWith("shorts ") }
    }

    /** A video card has a duration or a view/age line; channel headers do not. */
    private fun youtubeRowHasMetadata(row: AccessibilityNodeInfo): Boolean {
        val texts = youtubeRowTexts(row)
        val duration = Regex("\\b\\d{1,2}:\\d{2}\\b")
        return texts.any { text ->
            duration.containsMatchIn(text) ||
                text.contains(" view") || text.contains(" views") ||
                text.endsWith(" ago") || text.contains(" watching")
        }
    }

    private fun youtubePlaybackStarted(): Boolean {
        if (getSystemService(AudioManager::class.java)?.isMusicActive == true) return true
        val root = rootInActiveWindow ?: return false
        return hasYouTubePlayerControl(root, 0)
    }

    private fun hasYouTubePlayerControl(
        node: AccessibilityNodeInfo,
        depth: Int
    ): Boolean {
        if (depth > 24) return false
        val label = (node.contentDescription ?: node.text)?.toString()
            ?.trim()?.lowercase(Locale.US).orEmpty()
        if (label == "pause video" || label == "seek slider" || label == "minimize" ||
            label.startsWith("pause video")
        ) {
            return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (hasYouTubePlayerControl(child, depth + 1)) return true
        }
        return false
    }

    /**
     * Taps the matching track/video on an already-loaded search results screen
     * and ensures audio playback actually starts. It deliberately never taps an
     * arbitrary first row: a wrong track is worse than an honest failure.
     */
    fun tapPlayableResultBlocking(query: String): Boolean {
        // In case the search flow left the keyboard up, clear it before tapping.
        hideImeIfVisible()
        // If Echo/YouTube already auto-played a different first result during
        // the search, pause it so the requested title is what the user hears.
        pauseMediaIfActive()
        var tapped = tapQueryMatchedResult(query)
        if (!tapped) {
            scrollDown()
            Thread.sleep(900)
            tapped = tapQueryMatchedResult(query)
        }
        if (!tapped) {
            DiagnosticLogger.action(
                DiagnosticLogger.current, "play_matched_track", query, false,
                "no result title matched all query words"
            )
            return false
        }
        Thread.sleep(1100)
        val am = getSystemService(AudioManager::class.java)
        if (am == null || !am.isMusicActive) {
            // The matched row may open an album/track page instead of playing.
            val played = clickDescriptionBlocking("Play", tries = 2) ||
                clickOnTextBlocking("Play", maxScrolls = 0, allowRisky = true) ||
                clickOnTextBlocking("Play all", maxScrolls = 1, allowRisky = true) ||
                clickDescriptionBlocking("Play all", tries = 2) ||
                clickOnTextBlocking("Shuffle", maxScrolls = 0, allowRisky = true)
            if (!played) ensureMediaPlayingBlocking()
        }
        val playing = getSystemService(AudioManager::class.java)?.isMusicActive == true
        DiagnosticLogger.action(
            DiagnosticLogger.current, "play_matched_track", query, playing,
            if (playing) "audio active" else "no audio after tapping the matched row"
        )
        return playing
    }

    /** Sends a media pause when audio is active, then waits briefly. */
    private fun pauseMediaIfActive() {
        val am = getSystemService(AudioManager::class.java) ?: return
        if (!am.isMusicActive) return
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
        }
        Thread.sleep(350)
    }

    /**
     * Opens the user's playlists and returns the visible names. It does not
     * auto-play when there are several, so the caller can ask which one.
     */
    fun probePlaylistsBlocking(): Pair<Boolean, List<String>> {
        if (!ensurePlaylistsScreen()) return false to emptyList()
        var names = collectPlaylistCards(requireCount = true).map { it.first }
        if (names.isEmpty()) {
            names = collectPlaylistCards(requireCount = false).map { it.first }
        }
        if (names.isEmpty()) {
            scrollDown()
            Thread.sleep(900)
            names = collectPlaylistCards(requireCount = false).map { it.first }
        }
        return false to names
    }

    /** Opens one named playlist and starts its Play/Shuffle control. */
    fun openPlaylistBlocking(name: String): Boolean {
        if (name.isBlank()) return false
        ensurePlaylistsScreen()
        Thread.sleep(700)
        var card = findPlaylistCard(name)
        if (card == null) {
            scrollDown()
            Thread.sleep(800)
            card = findPlaylistCard(name)
        }
        val target = card ?: return false
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return false
        if (!gestureAt(bounds.centerX().toFloat(), bounds.centerY().toFloat()) &&
            !tapNode(target)
        ) {
            return false
        }
        Thread.sleep(1600)
        // Echo's playlist page shows "Play", "Shuffle" and a song list.
        var played = clickOnTextBlocking("Play", maxScrolls = 0, allowRisky = true) ||
            clickDescriptionBlocking("Play", tries = 2) ||
            clickOnTextBlocking("Play all", maxScrolls = 1, allowRisky = true) ||
            clickDescriptionBlocking("Play all", tries = 2) ||
            clickOnTextBlocking("Shuffle", maxScrolls = 0, allowRisky = true)
        if (!played) {
            val rows = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
            val root = rootInActiveWindow
            if (root != null) {
                collectPlayableRows(
                    root, rows, 0, (resources.displayMetrics.heightPixels * 0.20f).toInt(),
                    MUSIC_SKIP_LABELS.toList()
                )
            }
            val first = rows.minByOrNull { it.second }?.first
            if (first != null) {
                val cr = Rect()
                first.getBoundsInScreen(cr)
                if (cr.width() > 0 && cr.height() > 0) {
                    played = gestureAt(cr.centerX().toFloat(), cr.centerY().toFloat())
                    if (!played) {
                        val row = rowClickable(first, cr)
                        played = row?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                    }
                }
            }
        }
        Thread.sleep(1200)
        if (getSystemService(AudioManager::class.java)?.isMusicActive != true) {
            ensureMediaPlayingBlocking()
        }
        return getSystemService(AudioManager::class.java)?.isMusicActive == true || played
    }

    /**
     * Reaches Library → Playlists. Echo exposes bottom tabs only through
     * contentDescription ("Library"), and its Library opens on Playlists.
     */
    private fun ensurePlaylistsScreen(): Boolean {
        repeat(3) { attempt ->
            if (playlistsScreenVisible()) return true
            if (!clickDescriptionBlocking("Library", tries = 1)) {
                clickOnText("Library", allowRisky = true)
            }
            Thread.sleep(1100)
            if (playlistsScreenVisible()) return true
            // If Library remembered another tab, switch to Playlists.
            if (findPlaylistHeader() != null) {
                clickOnText("Playlists", allowRisky = true)
                Thread.sleep(1000)
            }
            if (playlistsScreenVisible()) return true
            if (attempt < 2) Thread.sleep(900)
        }
        return playlistsScreenVisible()
    }

    private fun playlistsScreenVisible(): Boolean {
        if (findPlaylistHeader() == null) return false
        return collectPlaylistCards(requireCount = true).isNotEmpty() ||
            collectPlaylistCards(requireCount = false).isNotEmpty()
    }

    /** Returns the playlist section header (the vertical one, not the tab). */
    private fun findPlaylistHeader(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectLabelNodes(root, "playlists", candidates, 0)
        return candidates.maxByOrNull {
            val r = Rect()
            it.getBoundsInScreen(r)
            r.bottom
        }
    }

    private fun collectLabelNodes(
        node: AccessibilityNodeInfo,
        label: String,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 36 || out.size >= 40) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            if (text == label || desc == label) out.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectLabelNodes(child, label, out, depth + 1)
        }
    }

    private fun findPlaylistCard(name: String): AccessibilityNodeInfo? {
        val cards = collectPlaylistCards(requireCount = true)
            .ifEmpty { collectPlaylistCards(requireCount = false) }
        return cards.firstOrNull { PlaylistMatch.matches(name, it.first) }?.second
    }

    /**
     * Collects playlist cards on the Library screen. A card is a clickable
     * container below the "Playlists" header whose text includes a title and
     * (on Echo) an "N songs" subtitle, which keeps artists/song rows out.
     */
    private fun collectPlaylistCards(
        requireCount: Boolean
    ): List<Pair<String, AccessibilityNodeInfo>> {
        val root = rootInActiveWindow ?: return emptyList()
        val minTop = playlistContentTop()
        val out = mutableListOf<Pair<String, AccessibilityNodeInfo>>()
        collectPlaylistCards(root, out, 0, minTop, requireCount)
        return out
            .distinctBy { it.first.lowercase(Locale.US) }
            .take(40)
    }

    /** Content begins under the "Playlists" section header. */
    private fun playlistContentTop(): Int {
        val header = findPlaylistHeader()
        if (header != null) {
            val r = Rect()
            header.getBoundsInScreen(r)
            if (r.height() > 0) return r.bottom
        }
        return (resources.displayMetrics.heightPixels * 0.14f).toInt()
    }

    private fun collectPlaylistCards(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<String, AccessibilityNodeInfo>>,
        depth: Int,
        minTop: Int,
        requireCount: Boolean
    ) {
        if (depth > 36 || out.size >= 120) return
        if (node.isVisibleToUser && node.isClickable) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val screenHeight = resources.displayMetrics.heightPixels
            if (r.width() > 0 && r.height() > 0 &&
                r.top >= minTop && r.height() < screenHeight * 0.48f
            ) {
                val labels = mutableListOf<String>()
                val counts = mutableListOf<String>()
                collectCardText(node, labels, counts, 0)
                val title = labels.firstOrNull { isPlaylistTitle(it) }
                if (title != null) {
                    val hasCount = counts.any { PLAYLIST_COUNT_RE.containsMatchIn(it) }
                    if (!requireCount || hasCount) out.add(title to node)
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectPlaylistCards(child, out, depth + 1, minTop, requireCount)
        }
    }

    private fun collectCardText(
        node: AccessibilityNodeInfo,
        labels: MutableList<String>,
        counts: MutableList<String>,
        depth: Int
    ) {
        if (depth > 8) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            for (value in listOf(text, desc)) {
                if (value.isBlank()) continue
                if (PLAYLIST_COUNT_RE.containsMatchIn(value)) counts.add(value)
                else labels.add(value)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectCardText(child, labels, counts, depth + 1)
        }
    }

    private fun isPlaylistTitle(label: String): Boolean {
        val low = label.lowercase(Locale.US)
        if (label.length !in 2..60) return false
        if (low in PLAYLIST_SKIP_LABELS) return false
        if (low.startsWith("playlist by") || low.startsWith("made by")) return false
        if (PLAYLIST_COUNT_RE.containsMatchIn(label)) return false
        return true
    }

    private fun tapQueryMatchedResult(query: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val height = resources.displayMetrics.heightPixels
        val minTop = (height * 0.18f).toInt()
        val queryTokens = tokenize(query)
        if (queryTokens.isEmpty()) return false
        // Prefer the real results section. Search suggestions above it also echo
        // the query ("god mode", "god mode begins") but only fill the search
        // box, so tap them and nothing plays.
        val anchor = findResultsAnchor(root, height)
        val effectiveMin = maxOf(minTop, anchor ?: minTop)
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectQueryMatches(root, queryTokens, query, candidates, 0, effectiveMin)
        val target = candidates.minByOrNull { it.second }?.first ?: return false
        val r = Rect()
        target.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        // Tap the matched label itself, never the centre of a clickable list
        // container: that centre can land between two songs (and play nothing).
        if (gestureAt(r.centerX().toFloat(), r.centerY().toFloat())) return true
        val row = rowClickable(target, r)
        if (row != null && row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /**
     * Returns the nearest clickable ancestor that is still row-sized. A list or
     * RecyclerView also reports itself clickable, but its centre falls between
     * two rows, so it must never be used as a tap target.
     */
    private fun rowClickable(
        node: AccessibilityNodeInfo,
        labelRect: Rect
    ): AccessibilityNodeInfo? {
        val maxHeight = maxOf(labelRect.height() * 3, dp(140))
        if (node.isClickable) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.height() <= maxHeight) return node
        }
        var parent = node.parent
        var hops = 0
        while (parent != null && hops < 8) {
            if (parent.isClickable) {
                val r = Rect()
                parent.getBoundsInScreen(r)
                return parent.takeIf { r.height() <= maxHeight }
            }
            parent = parent.parent
            hops++
        }
        return null
    }

    /** Top of the first "Top result"/"Songs"/"Videos"… header, if visible. */
    private fun findResultsAnchor(root: AccessibilityNodeInfo, height: Int): Int? {
        val headers = setOf(
            "top result", "songs", "videos", "albums", "artists", "playlists",
            "results", "search results", "songs and videos", "filters"
        )
        val found = mutableListOf<Int>()
        collectAnchorNodes(root, headers, found, 0, height)
        return found.minOrNull()
    }

    private fun collectAnchorNodes(
        node: AccessibilityNodeInfo,
        headers: Set<String>,
        out: MutableList<Int>,
        depth: Int,
        height: Int
    ) {
        if (depth > 32 || !node.isVisibleToUser) return
        val label = (node.text ?: node.contentDescription)?.toString()
            ?.trim()?.lowercase(Locale.US).orEmpty()
        if (label in headers) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0 &&
                r.top > height * 0.18f && r.top < height * 0.85f
            ) {
                out.add(r.top)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectAnchorNodes(child, headers, out, depth + 1, height)
        }
    }

    private fun collectQueryMatches(
        node: AccessibilityNodeInfo,
        queryTokens: List<String>,
        query: String,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        depth: Int,
        minTop: Int
    ) {
        if (depth > 34 || !node.isVisibleToUser) return
        val cls = node.className?.toString().orEmpty()
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (!cls.contains("EditText", ignoreCase = true)) {
            for (label in listOf(text, desc)) {
                val low = label.lowercase(Locale.US)
                if (low in MUSIC_SKIP_LABELS ||
                    low.startsWith("album ") || low.startsWith("artist ") ||
                    low.startsWith("search ")
                ) {
                    continue
                }
                if (label.length !in 2..400) continue
                // The suggestion row that simply repeats the query is not a track.
                if (label.equals(query.trim(), ignoreCase = true)) continue
                if (!titleMatches(label, queryTokens)) continue
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() <= 0 || r.height() <= 0 || r.top < minTop) continue
                // A merged/container node can span several rows; its centre is
                // exactly the "between two songs" dead zone we must avoid.
                if (r.height() > resources.displayMetrics.heightPixels * 0.20f) continue
                // Keep the label node; the caller taps its centre and only uses
                // a row-sized clickable ancestor, never a whole list container.
                out.add(node to r.top)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectQueryMatches(child, queryTokens, query, out, depth + 1, minTop)
        }
    }

    private fun tokenize(text: String): List<String> =
        text.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9 ]"), " ")
            .split(' ')
            .filter { it.length >= 2 && it !in MUSIC_STOPWORDS }
            .distinct()

    /**
     * Conservative title match: every meaningful query word must appear in the
     * result label. This prevents "play the one" from matching an unrelated
     * track that merely contains "the", and "god mode" from matching a header.
     */
    private fun titleMatches(label: String, queryTokens: List<String>): Boolean {
        if (queryTokens.isEmpty()) return false
        val labelTokens = tokenize(label).toSet()
        if (labelTokens.isEmpty()) return false
        val hits = queryTokens.count { token ->
            labelTokens.any { it == token || it.startsWith(token) || token.startsWith(it) }
        }
        return hits == queryTokens.size
    }

    /** Sends KEYCODE_MEDIA_PLAY when no media is active on the device. */
    fun ensureMediaPlayingBlocking(): Boolean {
        val am = getSystemService(AudioManager::class.java) ?: return false
        if (am.isMusicActive) return true
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)
        val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY)
        return runCatching {
            am.dispatchMediaKeyEvent(down)
            am.dispatchMediaKeyEvent(up)
            true
        }.getOrDefault(false)
    }

    /**
     * Taps the first playable video/song row below the header band. Filter
     * chips, Shorts, Channels and the search box itself are skipped so July
     * lands on a real track.
     */
    private fun tapFirstPlayableResultBlocking(): Boolean {
        val root = rootInActiveWindow ?: return false
        val height = resources.displayMetrics.heightPixels
        val minTop = (height * 0.18f).toInt()
        val banned = listOf(
            "filter", "shorts", "channels", "search", "voice search",
            "explore", "home", "library", "subscriptions", "all",
            "videos", "songs", "albums", "artists", "playlists",
            "unwatched", "watched", "recently uploaded", "live"
        )
        val rows = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectPlayableRows(root, rows, 0, minTop, banned)
        val target = rows
            .distinctBy {
                val r = Rect()
                it.first.getBoundsInScreen(r)
                "${r.left},${r.top},${r.right},${r.bottom}"
            }
            .filter { it.second >= minTop }
            .minByOrNull { it.second }
            ?.first ?: return false
        val clickable = nearestClickable(target)
        val bounds = Rect()
        clickable.getBoundsInScreen(bounds)
        if (bounds.width() > 0 && bounds.height() > 0 && gestureAt(
                bounds.centerX().toFloat(),
                bounds.centerY().toFloat()
            )
        ) {
            return true
        }
        return clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
            gestureTap(clickable)
    }

    private fun collectPlayableRows(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        depth: Int,
        minTop: Int,
        banned: List<String>
    ) {
        if (depth > 32 || !node.isVisibleToUser) return
        val cls = node.className?.toString().orEmpty()
        if (!cls.contains("EditText", ignoreCase = true)) {
            val labels = listOfNotNull(
                node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            )
            for (label in labels) {
                val low = label.lowercase()
                if (label.length !in 4..400) continue
                if (banned.any { low == it || low.startsWith("$it ") }) continue
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() <= 0 || r.height() <= 0 || r.top < minTop) continue
                out.add(node to r.top)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectPlayableRows(child, out, depth + 1, minTop, banned)
        }
    }

    // ------------------------------------------------------------------ voice recorder

    /**
     * Taps the record/start button in a voice-recorder app. [start] false taps
     * the same toggle (or a visible Stop button) to end the recording.
     */
    fun toggleRecorderBlocking(start: Boolean): Boolean {
        val labels = if (start) {
            listOf("Record", "Start recording", "Start", "recording", "Record audio")
        } else {
            listOf("Stop", "Stop recording", "Pause", "Finish", "Done", "Save")
        }
        for (label in labels) {
            if (clickDescriptionBlocking(label, tries = 2)) return true
            if (clickOnTextBlocking(label, maxScrolls = 0, allowRisky = true)) return true
        }
        return false
    }

    /** Taps the first matching recorder control (pause/resume etc.). */
    fun recorderTapLabelsBlocking(labels: List<String>): Boolean {
        for (label in labels) {
            if (clickDescriptionBlocking(label, tries = 2)) return true
            if (clickOnTextBlocking(label, maxScrolls = 0, allowRisky = true)) return true
        }
        return false
    }

    /**
     * Taps Save/Done/checkmark. If a filename dialog appears, types [fileName]
     * and confirms. Returns true when the save was accepted.
     */
    fun recorderSaveBlocking(fileName: String?): Boolean {
        // 1. Stop or pause an active recording so Save is accepted.
        val stopped = recorderTapLabelsBlocking(
            listOf("Stop", "Stop recording", "Pause", "Pause recording", "Finish")
        )
        if (stopped) Thread.sleep(600)
        // 2. Tap Save/Done/checkmark.
        var saved = recorderTapLabelsBlocking(
            listOf("Save recording", "Save", "Done", "Confirm")
        ) || clickDescriptionBlocking("check", tries = 2) ||
            clickDescriptionBlocking("Save", tries = 2) ||
            clickDescriptionBlocking("Done", tries = 2)
        Thread.sleep(700)
        val root = rootInActiveWindow
        val field = root?.let { findFirstEditText(it) }
        if (field != null && !fileName.isNullOrBlank()) {
            tapNode(field)
            Thread.sleep(250)
            setText(field, fileName)
            Thread.sleep(400)
            saved = recorderTapLabelsBlocking(listOf("Save", "OK", "Done", "Confirm")) || saved
            Thread.sleep(500)
        }
        return saved || stopped
    }

    /** Opens the recordings list/tab in the recorder app if not already there. */
    fun recorderShowListBlocking(): Boolean {
        val root = rootInActiveWindow
        if (root != null && looksLikeRecorderList(root)) {
            return true
        }
        val shown = recorderTapLabelsBlocking(
            listOf("Recordings", "My recordings", "Saved", "List", "Library", "All recordings")
        )
        if (shown) {
            Thread.sleep(900)
            return true
        }
        // Only go Back if a capture control (Record/Pause/Stop) is active.
        val hasCaptureControls = root != null && (
            findNodeByText(root, "Stop") != null ||
                findNodeByDescription(root, "Stop") != null ||
                findNodeByText(root, "Pause") != null ||
                findNodeByDescription(root, "Pause") != null ||
                findNodeByDescription(root, "Record") != null
            )
        if (hasCaptureControls) {
            pressBack()
            Thread.sleep(900)
        }
        return rootInActiveWindow != null
    }

    private fun looksLikeRecorderList(root: AccessibilityNodeInfo): Boolean {
        val texts = mutableListOf<String>()
        collectTexts(root, texts, 40)
        val joined = texts.joinToString(" ").lowercase(Locale.US)
        val hasActiveCapture = findNodeByDescription(root, "Pause recording") != null ||
            findNodeByText(root, "Stop recording") != null
        if (hasActiveCapture) return false
        return joined.contains("all") || joined.contains("recordings") ||
            joined.contains("category") || joined.contains("categories") ||
            Regex("\\b\\d{1,2}:\\d{2}\\b").containsMatchIn(joined)
    }

    /** Opens the list and plays the most recent (top) recording. */
    fun recorderPlayRecentBlocking(): Boolean {
        recorderShowListBlocking()
        Thread.sleep(900)
        if (clickNthResult(1, allowRisky = true, browserCutoff = false)) return true
        val root = rootInActiveWindow ?: return false
        val dm = resources.displayMetrics
        val minTop = (dm.heightPixels * 0.22f).toInt()
        val item = firstRecordingRow(root, minTop)
        return item != null && tapNode(item)
    }

    /** Deletes or favorites a recording, optionally one matching [targetName]. */
    fun recorderModifyBlocking(delete: Boolean, targetName: String?): Boolean {
        recorderShowListBlocking()
        Thread.sleep(800)
        val dm = resources.displayMetrics
        val minTop = (dm.heightPixels * 0.22f).toInt()
        var root = rootInActiveWindow ?: return false
        var named: AccessibilityNodeInfo? = null
        val wanted = targetName?.trim().orEmpty()
        if (wanted.isNotEmpty()) {
            for (attempt in 0..4) {
                named = findRecordingByName(root, wanted, minTop)
                if (named != null || attempt == 4) break
                scrollDown()
                Thread.sleep(450)
                root = rootInActiveWindow ?: return false
            }
            // If the user named a specific recording and it was not found, never
            // delete an arbitrary row.
            if (named == null) return false
        }
        val target = named ?: firstRecordingRow(root, minTop) ?: return false
        val r = Rect()
        target.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        val label = if (delete) "Delete" else "Favorite"

        // Long-press the row itself (never a top-right toolbar/category icon).
        var acted = false
        if (longPressAt(r.centerX().toFloat(), r.centerY().toFloat(), 650)) {
            Thread.sleep(500)
            acted = clickOnTextBlocking(label, maxScrolls = 1, allowRisky = true) ||
                clickDescriptionBlocking(label, tries = 2) ||
                clickOnTextBlocking(if (delete) "Remove" else "Star", maxScrolls = 1, allowRisky = true)
        }
        if (!acted) {
            val overflow = findInlineOverflow(root, r, dm.widthPixels, minTop)
            if (overflow != null && tapNode(overflow)) {
                Thread.sleep(500)
                acted = clickOnTextBlocking(label, maxScrolls = 1, allowRisky = true) ||
                    clickDescriptionBlocking(label, tries = 2)
            }
        }
        if (delete && acted) {
            Thread.sleep(500)
            confirmDeleteDialog()
        }
        return acted
    }

    /**
     * Opens the recorder's category pill (usually "All") and either creates a
     * new category with [categoryName] or selects an existing one.
     */
    fun recorderCategoryBlocking(categoryName: String, create: Boolean): Boolean {
        val name = categoryName.trim()
        if (name.isEmpty()) return false
        recorderShowListBlocking()
        Thread.sleep(700)
        val opened = clickOnTextBlocking("All", maxScrolls = 2, allowRisky = true) ||
            clickDescriptionBlocking("All", tries = 2) ||
            clickDescriptionBlocking("Category", tries = 2) ||
            clickDescriptionBlocking("Categories", tries = 2) ||
            clickDescriptionBlocking("Filter", tries = 2)
        if (!opened) return false
        Thread.sleep(700)
        if (create) {
            val add = clickOnTextBlocking("Add category", maxScrolls = 2, allowRisky = true) ||
                clickOnTextBlocking("New category", maxScrolls = 2, allowRisky = true) ||
                clickOnTextBlocking("Create category", maxScrolls = 2, allowRisky = true) ||
                clickDescriptionBlocking("Add category", tries = 2) ||
                clickDescriptionBlocking("New category", tries = 2) ||
                clickDescriptionBlocking("Add", tries = 2)
            if (!add) return false
            Thread.sleep(700)
            val typed = setFocusedFieldTextBlocking(name, allowPasswordField = false) ||
                (rootInActiveWindow?.let { findFirstEditText(it) }?.let { field ->
                    tapNode(field)
                    Thread.sleep(250)
                    setText(field, name)
                } == true)
            if (!typed) return false
            Thread.sleep(400)
            return clickOnTextBlocking("Save", maxScrolls = 0, allowRisky = true) ||
                clickOnTextBlocking("Create", maxScrolls = 0, allowRisky = true) ||
                clickOnTextBlocking("Add", maxScrolls = 0, allowRisky = true) ||
                clickOnTextBlocking("OK", maxScrolls = 0, allowRisky = true) ||
                clickOnTextBlocking("Done", maxScrolls = 0, allowRisky = true) ||
                clickDescriptionBlocking("Save", tries = 2) ||
                clickDescriptionBlocking("check", tries = 2)
        }
        return clickOnTextBlocking(name, maxScrolls = 3, allowRisky = true) ||
            clickDescriptionBlocking(name, tries = 3)
    }

    /** Deletes every visible recording via multi-select or row-by-row long-press. */
    fun recorderDeleteAllBlocking(): Int {
        recorderShowListBlocking()
        Thread.sleep(900)
        val dm = resources.displayMetrics
        val minTop = (dm.heightPixels * 0.22f).toInt()
        val firstRoot = rootInActiveWindow ?: return 0
        val first = firstRecordingRow(firstRoot, minTop) ?: return 0
        val fr = Rect()
        first.getBoundsInScreen(fr)
        if (fr.width() <= 0 || fr.height() <= 0) return 0
        if (longPressAt(fr.centerX().toFloat(), fr.centerY().toFloat(), 650)) {
            Thread.sleep(500)
            val selectedAll = clickOnTextBlocking("Select all", maxScrolls = 0, allowRisky = true) ||
                clickDescriptionBlocking("Select all", tries = 2) ||
                clickOnTextBlocking("All", maxScrolls = 0, allowRisky = true)
            if (selectedAll) {
                Thread.sleep(400)
                val deleted = clickOnTextBlocking("Delete", maxScrolls = 0, allowRisky = true) ||
                    clickDescriptionBlocking("Delete", tries = 2) ||
                    clickOnTextBlocking("Remove", maxScrolls = 0, allowRisky = true)
                if (deleted) {
                    Thread.sleep(500)
                    confirmDeleteDialog()
                    return 1
                }
            } else {
                val deleted = clickOnTextBlocking("Delete", maxScrolls = 0, allowRisky = true) ||
                    clickDescriptionBlocking("Delete", tries = 2) ||
                    clickOnTextBlocking("Remove", maxScrolls = 0, allowRisky = true)
                if (deleted) {
                    Thread.sleep(450)
                    confirmDeleteDialog()
                }
            }
        }
        var deleted = 0
        repeat(20) {
            val root = rootInActiveWindow ?: return deleted
            val target = firstRecordingRow(root, minTop) ?: return deleted
            val r = Rect()
            target.getBoundsInScreen(r)
            if (r.width() <= 0 || r.height() <= 0) return deleted
            if (!longPressAt(r.centerX().toFloat(), r.centerY().toFloat(), 650)) return deleted
            Thread.sleep(500)
            val removed = clickOnTextBlocking("Delete", maxScrolls = 1, allowRisky = true) ||
                clickDescriptionBlocking("Delete", tries = 2) ||
                clickOnTextBlocking("Remove", maxScrolls = 1, allowRisky = true)
            if (!removed) return deleted
            Thread.sleep(400)
            confirmDeleteDialog()
            deleted++
            Thread.sleep(600)
        }
        return deleted
    }

    private fun confirmDeleteDialog() {
        for (label in listOf("Delete", "Move to trash", "Move to Trash", "Move to Recycle bin", "Remove", "OK")) {
            if (clickOnTextBlocking(label, maxScrolls = 0, allowRisky = true)) return
        }
        clickDescriptionBlocking("Delete", tries = 1)
    }

    private fun findRecordingByName(
        node: AccessibilityNodeInfo,
        targetName: String,
        minTop: Int,
        depth: Int = 0
    ): AccessibilityNodeInfo? {
        if (depth > 34 || !node.isVisibleToUser) return null
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        for (label in listOf(text, desc)) {
            val low = label.lowercase(Locale.US)
            if (label.isNotEmpty() && low !in RECORDER_SKIP_LABELS &&
                (low.contains(targetName.lowercase(Locale.US)) || closeMatch(targetName, label))
            ) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.top >= minTop && r.width() > 0 && r.height() > 0) {
                    return nearestClickable(node)
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findRecordingByName(child, targetName, minTop, depth + 1)
            if (found != null) return found
        }
        return null
    }

    /** First actual recording row below [minTop], skipping category chips/toolbars. */
    private fun firstRecordingRow(root: AccessibilityNodeInfo?, minTop: Int): AccessibilityNodeInfo? {
        if (root == null) return null
        val minHeight = dp(44)
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectRecordingRows(root, candidates, 0, minTop, minHeight)
        return candidates.minByOrNull { it.second }?.first
    }

    private fun collectRecordingRows(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        depth: Int,
        minTop: Int,
        minHeight: Int
    ) {
        if (depth > 32 || !node.isVisibleToUser) return
        val cls = node.className?.toString().orEmpty()
        if (!cls.contains("EditText", ignoreCase = true)) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = text.ifEmpty { desc }
            val low = label.lowercase(Locale.US)
            if (label.length in 3..140 && low !in RECORDER_SKIP_LABELS &&
                !low.startsWith("add ") && !low.startsWith("create ") &&
                !low.startsWith("category")
            ) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0 && r.top >= minTop) {
                    val clickable = nearestClickable(node)
                    val cr = Rect()
                    clickable.getBoundsInScreen(cr)
                    if (cr.height() >= minHeight && cr.top >= minTop) {
                        out.add(clickable to cr.top)
                    }
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectRecordingRows(child, out, depth + 1, minTop, minHeight)
        }
    }

    private fun findInlineOverflow(
        node: AccessibilityNodeInfo,
        row: Rect,
        screenWidth: Int,
        minTop: Int
    ): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString().orEmpty().lowercase()
        val text = node.text?.toString().orEmpty().lowercase()
        if (node.isVisibleToUser &&
            (desc.contains("more option") || desc.contains("more actions") ||
                text == "more options" || desc == "more")
        ) {
            val r = Rect()
            node.getBoundsInScreen(r)
            val inSafeZone = r.left > (screenWidth * 0.75f).toInt() &&
                r.top >= minTop &&
                r.centerY() in row.top..row.bottom
            if (inSafeZone) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findInlineOverflow(child, row, screenWidth, minTop)
            if (found != null) return found
        }
        return null
    }

    /** First clickable row below [minTop], used for recorder list items. */
    private fun firstItemBelow(root: AccessibilityNodeInfo?, minTop: Int): AccessibilityNodeInfo? {
        if (root == null) return null
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectRowsBelow(root, candidates, 0, minTop)
        return candidates.minByOrNull { it.second }?.first
    }

    private fun collectRowsBelow(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        depth: Int,
        minTop: Int
    ) {
        if (depth > 32 || !node.isVisibleToUser) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (text.length in 3..120 || desc.length in 3..120) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0 && r.top >= minTop) {
                var clickable: AccessibilityNodeInfo? = node
                var hops = 0
                while (clickable != null && !clickable.isClickable && hops < 8) {
                    clickable = clickable.parent
                    hops++
                }
                if (clickable != null && clickable.isClickable) out.add(clickable to r.top)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectRowsBelow(child, out, depth + 1, minTop)
        }
    }

    // ------------------------------------------------------------------ Google Drive

    private fun nodeContaining(
        node: AccessibilityNodeInfo,
        needle: String,
        depth: Int = 0
    ): AccessibilityNodeInfo? {
        if (depth > 40) return null
        if (node.isVisibleToUser) {
            val text = node.text?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            if (text.contains(needle, true) || desc.contains(needle, true)) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = nodeContaining(child, needle, depth + 1)
            if (found != null) return found
        }
        return null
    }

    /** Opens Drive's account sheet and taps the best matching name/email. */
    fun driveSwitchAccountBlocking(accountHint: String): Boolean {
        val hint = accountHint.trim()
        if (hint.isEmpty()) return false
        var opened = false
        for (label in listOf("Account", "Signed in", "Google Account", "Profile", "avatar")) {
            val root = rootInActiveWindow ?: continue
            val node = findNodeByDescription(root, label) ?: findNodeByText(root, label)
            if (node != null && tapNode(node)) {
                opened = true
                break
            }
        }
        if (!opened) {
            // Fall back to the top-right corner, where Drive places the avatar.
            val w = resources.displayMetrics.widthPixels
            val h = resources.displayMetrics.heightPixels
            gestureAt((w * 0.92f), (h * 0.08f))
        }
        Thread.sleep(1200)
        // With many accounts signed in, the picker scrolls. Score every visible
        // candidate and pick the strongest fuzzy match.
        for (attempt in 0..4) {
            val root = rootInActiveWindow
            if (root != null) {
                val match = findBestAccountNode(root, hint)
                if (match != null && tapNode(match)) return true
            }
            if (attempt == 4) break
            val list = root?.let { findScrollable(it) }
            val scrolled = list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true ||
                swipeAccountSheetUp()
            if (!scrolled) {
                Thread.sleep(500)
            }
            Thread.sleep(650)
        }
        return false
    }

    /** Finds the highest-scoring visible account row matching [hint]. */
    private fun findBestAccountNode(
        root: AccessibilityNodeInfo,
        hint: String
    ): AccessibilityNodeInfo? {
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Double>>()
        collectAccountCandidates(root, hint, candidates, 0)
        return candidates.maxByOrNull { it.second }?.first
    }

    private fun collectAccountCandidates(
        node: AccessibilityNodeInfo,
        hint: String,
        out: MutableList<Pair<AccessibilityNodeInfo, Double>>,
        depth: Int
    ) {
        if (depth > 40 || !node.isVisibleToUser) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        for (label in listOf(text, desc)) {
            if (label.isEmpty()) continue
            val s = DriveAccounts.score(hint, label)
            if (s > 0.0) {
                val emailBonus = if (label.contains("@")) 0.05 else 0.0
                out.add(nearestClickable(node) to (s + emailBonus))
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectAccountCandidates(child, hint, out, depth + 1)
        }
    }

    /** Swipes the account sheet up to reveal lower accounts. */
    private fun swipeAccountSheetUp(): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val path = Path().apply {
            moveTo(x, dm.heightPixels * 0.65f)
            lineTo(x, dm.heightPixels * 0.32f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 280)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatch(gesture)
    }

    enum class DriveShareStatus {
        PUBLIC_COPIED, OPENED_SHEET, NEEDS_VISIBILITY_CHOICE, FAILED
    }

    data class DriveShareOutcome(
        val status: DriveShareStatus,
        val message: String,
        val link: String? = null
    )

    /**
     * Searches Drive (or uses the currently open file when [query] is blank)
     * and opens its share / manage-access sheet.
     *
     * When [makePublic] is `null`, checks whether the file is already shared with
     * "Anyone with the link": if so, copies the link and returns [DriveShareStatus.PUBLIC_COPIED];
     * if it is "Restricted", pauses and returns [DriveShareStatus.NEEDS_VISIBILITY_CHOICE].
     */
    fun driveSearchAndShareBlocking(query: String, makePublic: Boolean?): DriveShareOutcome {
        val label = query.ifBlank { "the open file" }
        var shareOpened = false
        if (query.isNotBlank()) {
            if (!searchInAppBlocking(query)) {
                return DriveShareOutcome(DriveShareStatus.FAILED, "I couldn't search Drive, sir.")
            }
            val dm = resources.displayMetrics
            var row: AccessibilityNodeInfo? = null
            // Poll for Drive's async search results before touching anything else.
            val deadline = System.currentTimeMillis() + 3_500L
            while (System.currentTimeMillis() < deadline) {
                val root = rootInActiveWindow
                row = root?.let { findFileRowIgnoringSearch(it, query, dm.heightPixels) }
                if (row != null) break
                Thread.sleep(250)
            }
            val root = rootInActiveWindow
            if (row != null && root != null) {
                val rr = Rect()
                row.getBoundsInScreen(rr)
                val overflow = findInlineOverflow(
                    root, rr, dm.widthPixels, (dm.heightPixels * 0.10f).toInt()
                )
                if (overflow != null && tapNode(overflow)) {
                    Thread.sleep(700)
                    shareOpened = clickOnTextBlocking("Manage access", maxScrolls = 1, allowRisky = true) ||
                        clickOnTextBlocking("Share", maxScrolls = 1, allowRisky = true)
                } else if (tapNode(row)) {
                    Thread.sleep(1500)
                }
            } else {
                if (!clickNthResult(1, allowRisky = true, browserCutoff = false)) {
                    return DriveShareOutcome(
                        DriveShareStatus.FAILED,
                        "I couldn't find $label in Drive, sir."
                    )
                }
                Thread.sleep(1500)
            }
        }
        if (!shareOpened) {
            shareOpened = clickDescriptionBlocking("Share", tries = 2) ||
                clickOnTextBlocking("Share", maxScrolls = 0, allowRisky = true)
        }
        if (!shareOpened) {
            val moreOpened = clickDescriptionBlocking("More actions", tries = 3) ||
                clickDescriptionBlocking("More options", tries = 2) ||
                clickOnTextBlocking("More", maxScrolls = 0, allowRisky = true)
            if (!moreOpened) {
                return DriveShareOutcome(
                    DriveShareStatus.FAILED,
                    "I couldn't open the file menu in Drive, sir."
                )
            }
            Thread.sleep(600)
            shareOpened = clickOnTextBlocking("Manage access", maxScrolls = 1, allowRisky = true) ||
                clickOnTextBlocking("Share", maxScrolls = 1, allowRisky = true)
        }
        if (!shareOpened) {
            return DriveShareOutcome(
                DriveShareStatus.FAILED,
                "I couldn't open the sharing settings, sir."
            )
        }
        Thread.sleep(1200)
        // Enter Manage access if Drive landed on the basic Share dialog.
        val texts = screenTexts(50).joinToString(" ").lowercase(Locale.US)
        if (!texts.contains("anyone with the link") && !texts.contains("restricted")) {
            if (clickOnTextBlocking("Manage access", maxScrolls = 1, allowRisky = true) ||
                clickDescriptionBlocking("Manage access", tries = 1)
            ) {
                Thread.sleep(900)
            }
        }
        if (makePublic == null) {
            // Never change sharing behind the user's back: even when the file
            // already looks public, ask for an explicit public/private choice.
            return DriveShareOutcome(
                DriveShareStatus.NEEDS_VISIBILITY_CHOICE,
                "Should I make $label public or keep it private before sharing, sir?"
            )
        }
        return driveFinishShareBlocking(makePublic, label)
    }

    /** Completes an already-open Drive Share / Manage access sheet. */
    fun driveFinishShareBlocking(makePublic: Boolean, label: String = "this file"): DriveShareOutcome {
        if (!makePublic) {
            val link = copyDriveLink()
            return if (!link.isNullOrBlank()) {
                DriveShareOutcome(
                    DriveShareStatus.PUBLIC_COPIED,
                    "Kept $label private and copied its link, sir.",
                    link
                )
            } else {
                DriveShareOutcome(
                    DriveShareStatus.OPENED_SHEET,
                    "Sharing options are open for $label, sir."
                )
            }
        }
        clickOnTextBlocking("Restricted", maxScrolls = 0, allowRisky = true) ||
            clickOnTextBlocking("Private", maxScrolls = 0, allowRisky = true) ||
            clickOnTextBlocking("Change", maxScrolls = 1, allowRisky = true)
        Thread.sleep(700)
        val anyone = clickOnTextBlocking(
            "Anyone with the link", maxScrolls = 2, allowRisky = true
        )
        if (!anyone) {
            return DriveShareOutcome(
                DriveShareStatus.FAILED,
                "I couldn't switch the link to public, sir."
            )
        }
        Thread.sleep(1200)
        val link = copyDriveLink()
        return if (!link.isNullOrBlank()) {
            DriveShareOutcome(
                DriveShareStatus.PUBLIC_COPIED,
                "I copied the public link for $label, sir.",
                link
            )
        } else {
            DriveShareOutcome(
                DriveShareStatus.OPENED_SHEET,
                "$label is now public, but I couldn't copy the link, sir."
            )
        }
    }

    private fun copyDriveLink(): String? {
        clickOnTextBlocking("Copy link", maxScrolls = 1, allowRisky = true) ||
            clickDescriptionBlocking("Copy link", tries = 2) ||
            clickDescriptionBlocking("Link", tries = 2)
        Thread.sleep(500)
        return clipboardText()?.takeIf { it.isNotBlank() }
    }

    /** Finds a search-result row whose text matches [query], skipping the search box. */
    private fun findFileRowIgnoringSearch(
        node: AccessibilityNodeInfo,
        query: String,
        screenHeight: Int,
        depth: Int = 0
    ): AccessibilityNodeInfo? {
        if (depth > 36 || !node.isVisibleToUser) return null
        val cls = node.className?.toString().orEmpty()
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val looksLikeSearch = cls.contains("EditText", ignoreCase = true) ||
            desc.contains("search", ignoreCase = true)
        if (!looksLikeSearch && (text.contains(query, true) || desc.contains(query, true))) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0 && r.top >= (screenHeight * 0.22f).toInt()) {
                return nearestClickable(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFileRowIgnoringSearch(child, query, screenHeight, depth + 1)
            if (found != null) return found
        }
        return null
    }

    /**
     * Shares a local file to [contact] on WhatsApp. Assumes a File Manager app
     * is already open: searches for the filename, opens Share, picks WhatsApp,
     * finds the contact and taps Send. Returns true only when the share sheet
     * for WhatsApp was reached and a send was attempted.
     */
    fun shareLocalFileBlocking(fileName: String, contact: String): Boolean {
        val name = fileName.trim()
        if (name.isEmpty()) return false
        // Open the file manager's search.
        val searchOpened = clickDescriptionBlocking("Search", tries = 2) ||
            clickOnTextBlocking("Search", maxScrolls = 0, allowRisky = true) ||
            clickDescriptionBlocking("Search files", tries = 2) ||
            clickDescriptionBlocking("Search in files", tries = 2)
        if (!searchOpened) return false
        Thread.sleep(600)
        val typed = setFocusedFieldTextBlocking(name, allowPasswordField = false) ||
            (rootInActiveWindow?.let { findFirstEditText(it) }?.let { field ->
                tapNode(field)
                Thread.sleep(250)
                setText(field, name)
            } == true)
        if (!typed) return false
        Thread.sleep(1200)
        val dm = resources.displayMetrics
        val minTop = (dm.heightPixels * 0.12f).toInt()
        val root = rootInActiveWindow ?: return false
        val result = findFileResultNode(root, name, minTop) ?: return false
        val r = Rect()
        result.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        // A long-press exposes Share in most OEM file managers; fall back to a tap.
        val longPressed = longPressAt(r.centerX().toFloat(), r.centerY().toFloat(), 650)
        Thread.sleep(600)
        var shareOpened = clickOnTextBlocking("Share", maxScrolls = 1, allowRisky = true) ||
            clickDescriptionBlocking("Share", tries = 2)
        if (!shareOpened && !longPressed) {
            tapNode(nearestClickable(result))
            Thread.sleep(700)
            shareOpened = clickOnTextBlocking("Share", maxScrolls = 1, allowRisky = true) ||
                clickDescriptionBlocking("Share", tries = 2)
        }
        if (!shareOpened) return false
        Thread.sleep(800)
        // Choose WhatsApp from the share sheet.
        val waOpened = clickOnTextBlocking("WhatsApp", maxScrolls = 1, allowRisky = true) ||
            clickOnTextBlocking("WhatsApp Business", maxScrolls = 0, allowRisky = true)
        if (!waOpened) return false
        Thread.sleep(1800)
        // WhatsApp's contact picker: search for the contact and open the chat.
        val searchContact = clickDescriptionBlocking("Search", tries = 2) ||
            clickOnTextBlocking("Search", maxScrolls = 0, allowRisky = true)
        if (searchContact) {
            Thread.sleep(500)
            setFocusedFieldTextBlocking(contact, allowPasswordField = false) ||
                (rootInActiveWindow?.let { findFirstEditText(it) }?.let { field ->
                    tapNode(field)
                    Thread.sleep(250)
                    setText(field, contact)
                } == true)
            Thread.sleep(1200)
        }
        val chat = findContactNode(contact)
        if (chat != null) {
            tapNode(chat)
            Thread.sleep(1200)
        }
        // Send the attachment (paper-plane / Send).
        return clickDescriptionBlocking("Send", tries = 3) ||
            clickOnTextBlocking("Send", maxScrolls = 0, allowRisky = true) ||
            clickDescriptionBlocking("Send attachment", tries = 2)
    }

    /** Finds a search-result row whose label matches [fileName]. */
    private fun findFileResultNode(
        node: AccessibilityNodeInfo,
        fileName: String,
        minTop: Int,
        depth: Int = 0
    ): AccessibilityNodeInfo? {
        if (depth > 36 || !node.isVisibleToUser) return null
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val label = if (text.isNotBlank()) text else desc
        if (label.length in 2..200 &&
            (label.contains(fileName, true) || fileName.contains(label, true))
        ) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0 && r.top >= minTop) {
                return nearestClickable(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFileResultNode(child, fileName, minTop, depth + 1)
            if (found != null) return found
        }
        return null
    }

    /** Finds a WhatsApp contact row matching [contact] inside the picker. */
    private fun findContactNode(contact: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val want = contact.trim().lowercase(Locale.US)
        if (want.isEmpty()) return null
        return findContactNodeInner(root, want, 0)
    }

    private fun findContactNodeInner(
        node: AccessibilityNodeInfo,
        want: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > 36 || !node.isVisibleToUser) return null
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        for (label in listOf(text, desc)) {
            val low = label.lowercase(Locale.US)
            if (low.isNotEmpty() && (low == want || low.contains(want))) {
                return nearestClickable(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findContactNodeInner(child, want, depth + 1)
            if (found != null) return found
        }
        return null
    }

    fun clipboardText(): String? {
        val cm = getSystemService(ClipboardManager::class.java) ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        return clip.getItemAt(0).coerceToText(this)?.toString()
    }

    fun setClipboard(text: String) {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText("July", text))
    }

    // ------------------------------------------------------------------ Gmail

    data class GmailRowInfo(val sender: String, val subject: String, val snippet: String)

    private fun findNodeByIdSuffix(
        node: AccessibilityNodeInfo,
        suffix: String,
        depth: Int = 0
    ): AccessibilityNodeInfo? {
        if (depth > 40) return null
        if (node.isVisibleToUser) {
            val id = node.viewIdResourceName
            if (id != null && id.endsWith(":id/$suffix", ignoreCase = true)) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findNodeByIdSuffix(child, suffix, depth + 1)?.let { return it }
        }
        return null
    }

    data class GmailSwitchOutcome(
        val switched: Boolean,
        val alreadyActive: Boolean = false,
        val accountLabel: String = ""
    )

    private val GMAIL_ACCOUNT_NOISE = setOf(
        "gmail", "inbox", "primary", "promotions", "social", "updates", "forums",
        "starred", "snoozed", "important", "sent", "drafts", "all mail", "spam",
        "trash", "categories", "search in mail", "google", "account",
        "switch account", "add another account", "manage your google account",
        "manage accounts on this device", "privacy policy", "terms of service",
        "help & feedback", "settings", "compose", "menu"
    )

    /** Opens Gmail's account sheet and selects the best matching account. */
    fun gmailSwitchAccountBlocking(accountHint: String): Boolean {
        val outcome = gmailSwitchAccountOutcomeBlocking(accountHint)
        return outcome.switched || outcome.alreadyActive
    }

    /**
     * Opens Gmail's account picker, recognises when the requested account is
     * already active at the top, and only taps a row when a switch is needed.
     */
    fun gmailSwitchAccountOutcomeBlocking(accountHint: String): GmailSwitchOutcome {
        val hint = EmailHelper.normalizeAccountHint(accountHint).trim()
        if (hint.isEmpty()) return GmailSwitchOutcome(false)
        ensureGmailForeground()
        val avatarLabel = gmailAvatarAccountLabel()
        if (!tapGmailAvatar()) return GmailSwitchOutcome(false)
        // The Google account dialog needs a moment to render.
        Thread.sleep(800)

        val openedRoot = rootInActiveWindow
        if (openedRoot != null) {
            var headerLabels = gmailActiveAccountLabels(openedRoot)
            if (headerLabels.isEmpty()) {
                // Some devices need a little longer to paint the account rows.
                Thread.sleep(500)
                rootInActiveWindow?.let { headerLabels = gmailActiveAccountLabels(it) }
            }
            val activeLabels = if (avatarLabel.isBlank()) {
                headerLabels
            } else {
                (listOf(avatarLabel) + headerLabels).distinctBy { it.lowercase(Locale.US) }
            }
            if (GmailAccountMatch.matches(hint, activeLabels)) {
                val label = activeAccountSpokenLabel(activeLabels, hint)
                // Already active: close the picker without tapping any row.
                performGlobalAction(GLOBAL_ACTION_BACK)
                Thread.sleep(400)
                return GmailSwitchOutcome(true, alreadyActive = true, accountLabel = label)
            }
        }

        for (attempt in 0..4) {
            val root = rootInActiveWindow
            if (root != null) {
                val match = findBestAccountNode(root, hint)
                if (match != null) {
                    val label = nodeLabel(match)
                    if (tapNode(match)) {
                        // The inbox repaints after the account changes; let it
                        // finish before the next command step taps anything.
                        Thread.sleep(1200)
                        waitForScreenSettle(2_000)
                        return GmailSwitchOutcome(true, accountLabel = label.ifBlank { hint })
                    }
                }
            }
            if (attempt == 4) break
            val list = root?.let { findScrollable(it) }
            val scrolled = list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true ||
                swipeAccountSheetUp()
            if (!scrolled) Thread.sleep(500)
            Thread.sleep(650)
        }
        // Do not leave the picker covering the inbox for the next command.
        performGlobalAction(GLOBAL_ACTION_BACK)
        Thread.sleep(350)
        return GmailSwitchOutcome(false)
    }

    /** Name/address shown by the avatar before the picker opens, if any. */
    private fun gmailAvatarAccountLabel(): String {
        val root = rootInActiveWindow ?: return ""
        val dm = resources.displayMetrics
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Double>>()
        collectGmailAvatarCandidates(root, candidates, dm.widthPixels, dm.heightPixels, 0)
        val best = candidates.maxByOrNull { it.second }?.first ?: return ""
        val label = listOf(
            best.contentDescription?.toString().orEmpty(),
            best.text?.toString().orEmpty()
        ).firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val low = label.lowercase(Locale.US)
        return if (low == "account" || low == "account profile photo" ||
            low == "signed in as" || low == "google account"
        ) "" else label
    }

    /**
     * Account lines rendered in the top header of the picker (above the
     * "Manage your Google Account" button). The top-most account row is the
     * currently active account.
     */
    private fun gmailActiveAccountLabels(root: AccessibilityNodeInfo): List<String> {
        val dm = resources.displayMetrics
        var cutoff = (dm.heightPixels * 0.34f).toInt()
        val manage = findNodeByText(root, "Manage your Google Account")
        if (manage != null) {
            val r = Rect()
            manage.getBoundsInScreen(r)
            if (r.top > dm.heightPixels * 0.05f) cutoff = minOf(cutoff, r.top)
        }
        val out = mutableListOf<String>()
        collectGmailHeaderLabels(root, out, cutoff, 0)
        if (out.isEmpty()) {
            // Some OEM pickers put "Manage…" above the active row. Fall back to
            // the top-most account-looking line in the upper screen.
            val any = mutableListOf<Pair<String, Int>>()
            collectGmailAccountLines(root, any, 0)
            any.sortBy { it.second }
            any.firstOrNull()?.let { out.add(it.first) }
        }
        return out.distinctBy { it.lowercase(Locale.US) }
    }

    private fun collectGmailHeaderLabels(
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        cutoff: Int,
        depth: Int
    ) {
        if (depth > 40 || !node.isVisibleToUser) return
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0 && r.centerY() in 0 until cutoff) {
            accountLabelOf(node)?.let { out.add(it) }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectGmailHeaderLabels(child, out, cutoff, depth + 1)
        }
    }

    private fun collectGmailAccountLines(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<String, Int>>,
        depth: Int
    ) {
        if (depth > 40 || !node.isVisibleToUser) return
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) {
            accountLabelOf(node)?.let { out.add(it to r.centerY()) }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectGmailAccountLines(child, out, depth + 1)
        }
    }

    private fun accountLabelOf(node: AccessibilityNodeInfo): String? {
        val raw = listOf(
            node.text?.toString().orEmpty(),
            node.contentDescription?.toString().orEmpty()
        ).map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        if (raw.length !in 3..120) return null
        val low = raw.lowercase(Locale.US)
        if (low in GMAIL_ACCOUNT_NOISE) return null
        if (low.startsWith("search")) return null
        if (low.contains("manage your google account")) return null
        // Account labels carry an address or a full name; skip single controls.
        if (!raw.contains('@') && raw.count { it.isLetter() } < 3) return null
        return raw
    }

    private fun activeAccountSpokenLabel(labels: List<String>, fallback: String): String =
        labels.firstOrNull { it.contains('@') }
            ?: labels.firstOrNull { it.isNotBlank() }
            ?: fallback

    private fun nodeLabel(node: AccessibilityNodeInfo): String {
        val own = listOf(
            node.text?.toString().orEmpty(),
            node.contentDescription?.toString().orEmpty()
        ).map { it.trim() }.firstOrNull { it.isNotEmpty() }
        if (own != null) return own
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val label = nodeLabel(child)
            if (label.isNotBlank()) return label
        }
        return ""
    }

    /** Waits briefly for Gmail, launching it when another app is in front. */
    private fun ensureGmailForeground(): Boolean {
        if (currentPackage() == GMAIL_PACKAGE) return true
        val launched = runCatching {
            val intent = packageManager.getLaunchIntentForPackage(GMAIL_PACKAGE) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        }.getOrDefault(false)
        if (launched) {
            allowPackage(GMAIL_PACKAGE)
            waitForPackage(GMAIL_PACKAGE, 1_500)
            waitForScreenSettle(1_500)
        }
        return currentPackage() == GMAIL_PACKAGE
    }

    /**
     * Taps Gmail's profile avatar. Gmail exposes it as an "Account" or
     * "Signed in as" description; when that is missing, the top-right corner
     * (x > 78 % width, y < 14 % height) is the avatar's home.
     */
    private fun tapGmailAvatar(): Boolean {
        val root = rootInActiveWindow ?: return false
        val dm = resources.displayMetrics
        val candidates = mutableListOf<Pair<AccessibilityNodeInfo, Double>>()
        collectGmailAvatarCandidates(root, candidates, dm.widthPixels, dm.heightPixels, 0)
        val best = candidates.maxByOrNull { it.second }?.first
        if (best != null && tapNode(best)) return true
        for (label in listOf(
            "Account profile photo", "Signed in as", "Account", "Google Account"
        )) {
            val node = findNodeByDescription(root, label)
            if (node != null && tapNode(node)) return true
        }
        return gestureAt(dm.widthPixels * 0.93f, dm.heightPixels * 0.07f)
    }

    private fun collectGmailAvatarCandidates(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, Double>>,
        screenWidth: Int,
        screenHeight: Int,
        depth: Int
    ) {
        if (depth > 30 || !node.isVisibleToUser) return
        val desc = node.contentDescription?.toString().orEmpty()
        val text = node.text?.toString().orEmpty()
        val label = (desc + " " + text).lowercase(Locale.US)
        if (label.isNotBlank()) {
            val named = label.contains("account") ||
                label.contains("signed in") ||
                label.contains("profile photo")
            if (named) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    var score = 0.5
                    if (r.centerX() > screenWidth * 0.78f) score += 0.9
                    if (r.centerY() < screenHeight * 0.14f) score += 0.9
                    if (label.contains("signed in")) score += 0.4
                    if (node.isClickable || hasClickableAncestor(node)) score += 0.2
                    out.add(node to score)
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectGmailAvatarCandidates(child, out, screenWidth, screenHeight, depth + 1)
        }
    }

    /**
     * Returns to Gmail's inbox/search surface. An open thread has no Compose
     * button, so a few Back presses are safe and avoid typing into a message.
     */
    fun gmailEnsureInboxBlocking(): Boolean {
        if (!ensureGmailForeground()) return false
        repeat(4) {
            val root = rootInActiveWindow
            if (root != null && gmailInboxVisible(root)) return true
            pressBack()
            Thread.sleep(700)
        }
        val root = rootInActiveWindow ?: return false
        return gmailInboxVisible(root)
    }

    private fun gmailInboxVisible(root: AccessibilityNodeInfo): Boolean {
        if (gmailThreadVisible(root)) return false
        return findNodeByDescription(root, "Search in mail") != null ||
            findNodeByText(root, "Search in mail") != null ||
            gmailRowsOnScreen().isNotEmpty() ||
            findFirstEditText(root) != null
    }

    /** An open message shows Reply/Reply all and no mailbox search bar. */
    private fun gmailThreadVisible(root: AccessibilityNodeInfo): Boolean =
        findNodeByDescription(root, "Reply") != null ||
            findNodeByText(root, "Reply all") != null ||
            findNodeByIdSuffix(root, "reply_button") != null

    /** Opens Gmail's search box and runs [query] (e.g. "is:unread"). */
    fun gmailSearchBlocking(query: String): Boolean {
        if (!gmailEnsureInboxBlocking()) return false
        var opened = clickDescriptionBlocking("Search in mail", tries = 2) ||
            clickDescriptionBlocking("Search in inbox", tries = 2) ||
            clickOnTextBlocking("Search in mail", maxScrolls = 0, allowRisky = true) ||
            clickOnTextBlocking("Search", maxScrolls = 0, allowRisky = true)
        if (!opened) {
            // Already on a search-results screen: reuse its visible search field.
            val existing = rootInActiveWindow?.let { findFirstEditText(it) }
            if (existing == null) return false
        }
        Thread.sleep(650)

        // The search field can take a moment to appear; poll instead of
        // assuming the first frame is ready.
        var field: AccessibilityNodeInfo? = null
        val deadline = System.currentTimeMillis() + 1_500
        while (System.currentTimeMillis() < deadline && field == null) {
            val root = rootInActiveWindow
            field = root?.let { focusedEditable(it) ?: findFirstEditText(it) }
            if (field == null) Thread.sleep(150)
        }
        val first = field ?: return false
        if (isPasswordNode(first)) return false
        tapNode(first)
        Thread.sleep(250)
        val root = rootInActiveWindow
        val focused = root?.let { focusedEditable(it) ?: findFirstEditText(it) } ?: first
        if (!setText(focused, query)) return false
        Thread.sleep(500)

        // Gmail needs the IME action, and some builds only react to the
        // keyboard's Enter/Search key. Try both, matching KEYCODE_ENTER.
        var submitted = false
        if (Build.VERSION.SDK_INT >= 30) {
            submitted = focused.performAction(
                AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
            )
        }
        if (!submitted) submitted = pressImeEnterKey()
        if (!submitted) {
            focused.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            submitted = pressImeEnterKey()
        }
        // Committing with Enter is harmless when the search already ran and is
        // essential on builds whose Search key is not exposed as an IME node.
        pressImeEnterKey()
        Thread.sleep(300)
        hideImeIfVisible()
        return waitForGmailResults(1_800)
    }

    /**
     * Waits for search results to render. "No results" / "Nothing in" counts as
     * a finished, empty result; an empty screen before then means Gmail is
     * still loading, so keep polling rather than failing early.
     */
    private fun waitForGmailResults(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (gmailRowsOnScreen().isNotEmpty()) return true
            if (gmailShowsNoResults()) return true
            Thread.sleep(300)
        }
        return gmailRowsOnScreen().isNotEmpty()
    }

    private fun gmailShowsNoResults(): Boolean {
        val text = runCatching { screenTexts(40).joinToString(" ") }
            .getOrDefault("")
            .lowercase(Locale.US)
        return text.contains("no results") ||
            text.contains("nothing in") ||
            text.contains("no messages") ||
            text.contains("no mail")
    }

    /**
     * Reads unread rows until the list ends or [maxItems] is reached. Two
     * consecutive scrolls with no new row means the end; the caps keep a large
     * inbox from stalling a 4 GB phone.
     */
    fun gmailCollectUnreadBlocking(
        maxItems: Int = 100,
        maxScrolls: Int = 15
    ): List<GmailRowInfo> {
        val found = LinkedHashMap<String, GmailRowInfo>()
        var zeroStreak = 0
        var scrolls = 0
        while (found.size < maxItems && scrolls <= maxScrolls) {
            var added = 0
            for (row in gmailRowsOnScreen()) {
                val key = (row.sender + "|" + row.subject).lowercase(Locale.US)
                if (key == "|") continue
                if (found.putIfAbsent(key, row) == null) added++
                if (found.size >= maxItems) break
            }
            if (added == 0) zeroStreak++ else zeroStreak = 0
            if (found.size >= maxItems || zeroStreak >= 2 || scrolls >= maxScrolls) break

            val list = rootInActiveWindow?.let { findScrollable(it) } ?: break
            if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break
            scrolls++
            Thread.sleep(750)
        }
        return found.values.toList()
    }

    private fun gmailRowsOnScreen(): List<GmailRowInfo> {
        val root = rootInActiveWindow ?: return emptyList()
        val subjects = mutableListOf<AccessibilityNodeInfo>()
        collectNodesByIdSuffix(root, "subject", subjects, 0)
        if (subjects.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, GmailRowInfo>()
        for (subjectNode in subjects) {
            val subject = subjectNode.text?.toString()?.trim().orEmpty()
            if (subject.isEmpty()) continue
            var sender = ""
            var snippet = ""
            var ancestor: AccessibilityNodeInfo? = subjectNode
            var depth = 0
            while (ancestor != null && depth < 6) {
                val parent = ancestor.parent
                ancestor = parent
                depth++
                if (parent == null) break
                val senderNode = findNodeByIdSuffix(parent, "senders")
                if (senderNode != null) {
                    sender = senderNode.text?.toString()?.trim().orEmpty()
                    snippet = findNodeByIdSuffix(parent, "snippet")
                        ?.text?.toString()?.trim().orEmpty()
                    break
                }
            }
            if (sender.isEmpty()) {
                val desc = ancestor?.contentDescription?.toString().orEmpty()
                if (desc.isNotEmpty()) {
                    val parts = desc.split(',', '·').map { it.trim() }.filter { it.isNotEmpty() }
                    sender = parts.firstOrNull { !it.equals(subject, true) }
                        ?.removePrefix("Unread")?.trim().orEmpty()
                }
            }
            val key = (sender + "|" + subject).lowercase(Locale.US)
            out.putIfAbsent(key, GmailRowInfo(sender, subject, snippet))
        }
        return out.values.toList()
    }

    private fun collectNodesByIdSuffix(
        node: AccessibilityNodeInfo,
        suffix: String,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 40 || !node.isVisibleToUser) return
        val id = node.viewIdResourceName
        if (id != null && id.endsWith(":id/$suffix", ignoreCase = true)) out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectNodesByIdSuffix(child, suffix, out, depth + 1)
        }
    }

    /** Taps the visible row whose subject matches [hint] best. */
    fun gmailOpenMessageBlocking(hint: String): Boolean {
        val subjects = mutableListOf<AccessibilityNodeInfo>()
        rootInActiveWindow?.let { collectNodesByIdSuffix(it, "subject", subjects, 0) }
        val best = subjects.maxByOrNull {
            Names.score(it.text?.toString().orEmpty(), hint)
        }
        val bestText = best?.text?.toString()?.trim().orEmpty()
        if (best != null && bestText.isNotEmpty() &&
            Names.score(bestText, hint) >= Names.MATCH_THRESHOLD
        ) {
            if (tapNode(nearestClickable(best))) {
                Thread.sleep(1200)
                return true
            }
        }
        if (clickOnTextBlocking(hint, maxScrolls = 3, allowRisky = true)) {
            Thread.sleep(1200)
            return true
        }
        return false
    }

    private fun fillGmailField(hints: List<String>, value: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        val node = edits.firstOrNull { n ->
            val id = n.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.US).orEmpty()
            val hint = n.hintText?.toString()?.lowercase(Locale.US).orEmpty()
            val desc = n.contentDescription?.toString()?.lowercase(Locale.US).orEmpty()
            hints.any { h ->
                id.contains(h) || hint.contains(h) || desc.contains(h)
            }
        } ?: return false
        tapNode(node)
        Thread.sleep(250)
        return setText(node, value)
    }

    /**
     * Finds Gmail's To field. Other editable fields on the compose screen are
     * Subject and the body, so PeopleKit / :id/to / a "To" hint win.
     */
    private fun findGmailToField(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        for (node in edits) {
            val id = node.viewIdResourceName?.lowercase(Locale.US).orEmpty()
            val hint = node.hintText?.toString()?.lowercase(Locale.US).orEmpty()
            val desc = node.contentDescription?.toString()?.lowercase(Locale.US).orEmpty()
            var score = 0
            if (id.contains("peoplekit")) score += 100
            if (id.endsWith("/to") || id.contains(":id/to")) score += 80
            if (Regex("\\bto\\b").containsMatchIn(hint) || Regex("\\bto\\b").containsMatchIn(desc)) {
                score += 60
            }
            val cls = node.className?.toString().orEmpty()
            if (cls.contains("MultiAutoComplete", true)) score += 20
            if (score > bestScore) {
                bestScore = score
                best = node
            }
        }
        return best
    }

    private fun commitGmailToChip(field: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT >= 30) {
            field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        pressImeEnterKey()
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        pressImeEnterKey()
    }

    /** True when the address is a committed chip or still visible in To. */
    private fun gmailToFieldHasRecipient(recipient: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val addr = recipient.trim().lowercase(Locale.US)
        val local = addr.substringBefore('@')
        val field = findGmailToField(root)
        val fieldText = listOf(
            field?.text?.toString().orEmpty(),
            field?.contentDescription?.toString().orEmpty()
        ).joinToString(" ").lowercase(Locale.US)
        if (fieldText.contains(addr)) return true
        if (local.length >= 4 && fieldText.contains(local)) return true
        val dm = resources.displayMetrics
        return gmailRecipientInHeader(root, addr, local, dm.heightPixels, 0)
    }

    private fun gmailRecipientInHeader(
        node: AccessibilityNodeInfo,
        addr: String,
        local: String,
        screenHeight: Int,
        depth: Int
    ): Boolean {
        if (depth > 34 || !node.isVisibleToUser) return false
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0 && r.centerY() < screenHeight * 0.45f) {
            val label = (node.text?.toString().orEmpty() + " " +
                node.contentDescription?.toString().orEmpty()).lowercase(Locale.US)
            if (label.contains(addr)) return true
            if (local.length >= 4 && label.contains(local)) return true
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (gmailRecipientInHeader(child, addr, local, screenHeight, depth + 1)) return true
        }
        return false
    }

    private fun tapGmailRecipientSuggestion(recipient: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val addr = recipient.trim().lowercase(Locale.US)
        val local = addr.substringBefore('@')
        val dm = resources.displayMetrics
        val found = mutableListOf<AccessibilityNodeInfo>()
        collectGmailSuggestion(root, addr, local, dm.heightPixels, found, 0)
        return found.firstOrNull()?.let { tapNode(nearestClickable(it)) } == true
    }

    private fun collectGmailSuggestion(
        node: AccessibilityNodeInfo,
        addr: String,
        local: String,
        screenHeight: Int,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 34 || !node.isVisibleToUser || out.isNotEmpty()) return
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0 && r.centerY() < screenHeight * 0.55f &&
            node.className?.toString()?.contains("EditText", true) != true
        ) {
            val label = (node.text?.toString().orEmpty() + " " +
                node.contentDescription?.toString().orEmpty()).lowercase(Locale.US)
            if (label.contains(addr) || (local.length >= 4 && label.contains(local))) {
                out.add(node)
                return
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectGmailSuggestion(child, addr, local, screenHeight, out, depth + 1)
        }
    }

    /**
     * Focuses To, sets the address, and commits the recipient chip. Nothing
     * below runs until the address is actually visible, which was the cause of
     * empty To fields after an account switch.
     */
    private fun fillGmailToField(recipient: String): Boolean {
        var root = rootInActiveWindow ?: return false
        val field = findGmailToField(root) ?: return false
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        tapNode(field)
        Thread.sleep(300)
        root = rootInActiveWindow ?: return false
        val focused = findGmailToField(root) ?: field
        if (!setText(focused, recipient)) return false
        Thread.sleep(500)
        commitGmailToChip(focused)
        Thread.sleep(600)
        if (!gmailToFieldHasRecipient(recipient)) {
            if (tapGmailRecipientSuggestion(recipient)) Thread.sleep(600)
        }
        return gmailToFieldHasRecipient(recipient)
    }

    /** Taps Compose through its view id first, then its label. */
    private fun tapGmailCompose(): Boolean {
        val root = rootInActiveWindow
        val idNode = root?.let { findNodeByIdSuffix(it, "compose_button") }
        if (idNode != null && tapNode(idNode)) return true
        return clickDescriptionBlocking("Compose", tries = 3) ||
            clickOnTextBlocking("Compose", maxScrolls = 0, allowRisky = true)
    }

    /**
     * Taps Compose, fills To / Subject / Body and leaves the draft on screen.
     * Send is deliberately never touched.
     */
    fun gmailComposeDraftBlocking(to: String, subject: String, body: String): Boolean {
        // After an account switch the inbox can still be repainting, and an
        // open thread has no Compose button.
        if (!gmailEnsureInboxBlocking()) return false
        if (!tapGmailCompose()) return false
        Thread.sleep(1_500)

        val toOk = fillGmailToField(to)
        if (!toOk) return false
        Thread.sleep(300)

        var ok = true
        if (subject.isNotBlank()) {
            ok = fillGmailField(listOf("subject"), subject)
            Thread.sleep(400)
        }
        if (body.isNotBlank()) {
            val wrote = fillGmailField(listOf("compose email", "message", "body"), body)
            if (!wrote) {
                // Some Gmail versions leave the body unnamed: use the last field.
                val root = rootInActiveWindow
                if (root != null) {
                    val edits = mutableListOf<AccessibilityNodeInfo>()
                    collectEditable(root, edits)
                    val last = edits.lastOrNull()
                    if (last != null) {
                        tapNode(last)
                        Thread.sleep(250)
                        if (setText(last, body)) ok = true
                    }
                }
            } else {
                ok = true
            }
        }
        Thread.sleep(400)
        hideImeIfVisible()
        return ok && gmailToFieldHasRecipient(to)
    }

    /**
     * Verifies the compose screen opened by a `mailto:` intent already has the
     * To, Subject and Body fields, and fills any OEM-blanked field through
     * Accessibility as a backup. Send is never touched.
     */
    fun gmailEnsureComposeDraftBlocking(to: String, subject: String, body: String): Boolean {
        val deadline = System.currentTimeMillis() + 4_000L
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            if (root != null && gmailComposeVisible(root)) break
            Thread.sleep(200)
        }
        Thread.sleep(300)
        val root = rootInActiveWindow ?: return false
        if (!gmailComposeVisible(root)) return false

        var ok = true
        if (!gmailToFieldHasRecipient(to)) {
            ok = fillGmailToField(to)
            Thread.sleep(300)
        }
        if (subject.isNotBlank() && !gmailFieldHasValue(subject)) {
            if (!fillGmailField(listOf("subject"), subject)) ok = false
            Thread.sleep(350)
        }
        if (body.isNotBlank() && !gmailFieldHasValue(body)) {
            val wrote = fillGmailField(listOf("compose email", "message", "body"), body)
            if (!wrote) {
                val current = rootInActiveWindow
                if (current != null) {
                    val edits = mutableListOf<AccessibilityNodeInfo>()
                    collectEditable(current, edits)
                    val last = edits.lastOrNull()
                    if (last != null) {
                        tapNode(last)
                        Thread.sleep(250)
                        if (!setText(last, body)) ok = false
                    } else {
                        ok = false
                    }
                } else {
                    ok = false
                }
            }
        }
        Thread.sleep(400)
        hideImeIfVisible()
        return ok && gmailToFieldHasRecipient(to)
    }

    /** True when the screen has a compose Subject field or Send action. */
    private fun gmailComposeVisible(root: AccessibilityNodeInfo): Boolean {
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        if (edits.isEmpty()) return false
        val hasSubjectField = edits.any { node ->
            val hint = node.hintText?.toString()?.lowercase(Locale.US).orEmpty()
            val id = node.viewIdResourceName?.lowercase(Locale.US).orEmpty()
            hint.contains("subject") || id.contains("subject") || id.endsWith("/to")
        }
        return hasSubjectField || findNodeByDescription(root, "Send") != null
    }

    /** True when any editable already contains [value] (mailto: prefill). */
    private fun gmailFieldHasValue(value: String): Boolean {
        if (value.isBlank()) return true
        val root = rootInActiveWindow ?: return false
        val edits = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, edits)
        val needle = value.trim().take(40).lowercase(Locale.US)
        return edits.any { node ->
            node.text?.toString().orEmpty().lowercase(Locale.US).contains(needle)
        }
    }

    /** Taps Reply in an open message and types [body]; never taps Send. */
    fun gmailReplyDraftBlocking(body: String): Boolean {
        val opened = clickDescriptionBlocking("Reply", tries = 3) ||
            clickOnTextBlocking("Reply", maxScrolls = 0, allowRisky = true) ||
            clickDescriptionBlocking("Reply all", tries = 1)
        if (!opened) return false
        Thread.sleep(1400)
        var typed = fillGmailField(listOf("compose email", "message", "body"), body)
        if (!typed) {
            val root = rootInActiveWindow
            if (root != null) {
                val edits = mutableListOf<AccessibilityNodeInfo>()
                collectEditable(root, edits)
                val last = edits.lastOrNull()
                if (last != null) {
                    tapNode(last)
                    Thread.sleep(250)
                    typed = setText(last, body)
                }
            }
        }
        Thread.sleep(400)
        hideImeIfVisible()
        return typed
    }

    // ------------------------------------------------------------------ timer / image

    /** Dismisses a ringing or running timer/stopwatch using its on-screen controls. */
    fun dismissTimerBlocking(): Boolean {
        val labels = listOf(
            "Dismiss", "Dismiss timer", "Cancel", "Cancel timer",
            "Delete", "Delete timer", "Stop", "Reset", "Clear", "Close", "Discard"
        )
        if (tryTimerControls(labels)) return true
        // Some OEM clocks hide Reset/Cancel until the running timer is paused.
        if (clickOnText("Pause", allowRisky = true) || clickDescriptionBlocking("Pause", 1)) {
            Thread.sleep(450)
            if (tryTimerControls(labels)) return true
        }
        return false
    }

    private fun tryTimerControls(labels: List<String>): Boolean {
        for (label in labels) {
            if (clickOnText(label, allowRisky = true)) return true
            val root = rootInActiveWindow
            val descNode = root?.let { findNodeByDescription(it, label) }
            if (descNode != null && tapNode(descNode)) return true
        }
        val root = rootInActiveWindow ?: return false
        for (idHint in listOf("delete", "cancel", "reset", "dismiss", "stop", "close")) {
            val node = findNodeByViewId(root, idHint) ?: continue
            if (tapNode(node)) return true
        }
        return false
    }

    /**
     * Deletes timer cards from the Clock app's Timers screen. With
     * [deleteAll] every visible timer is removed; otherwise only the card whose
     * remaining time matches [seconds] (within ten percent) is touched, so other
     * running timers are left alone.
     *
     * Assumes the Clock app is already on the Timers list.
     */
    fun deleteTimersBlocking(seconds: Int?, deleteAll: Boolean): Int {
        val dm = resources.displayMetrics
        val minTop = (dm.heightPixels * 0.18f).toInt()
        if (!deleteAll) {
            if (seconds == null || seconds <= 0) return 0
            val root = rootInActiveWindow ?: return 0
            val row = findTimerRowByDuration(root, seconds, minTop) ?: return 0
            return if (deleteTimerRow(row)) 1 else 0
        }
        var deleted = 0
        repeat(12) {
            val root = rootInActiveWindow ?: return deleted
            val row = findTimerRows(root, minTop).firstOrNull() ?: return deleted
            if (!deleteTimerRow(row)) return deleted
            deleted++
            Thread.sleep(650)
        }
        return deleted
    }

    private val TIMER_CLOCK_TEXT = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?$")

    private fun findTimerRows(root: AccessibilityNodeInfo, minTop: Int): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        collectTimerRows(root, found, 0, minTop)
        return found.distinctBy {
            val r = Rect()
            it.getBoundsInScreen(r)
            "${r.left},${r.top},${r.right},${r.bottom}"
        }.sortedBy {
            val r = Rect()
            it.getBoundsInScreen(r)
            r.top
        }
    }

    private fun collectTimerRows(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
        minTop: Int
    ) {
        if (depth > 32 || !node.isVisibleToUser) return
        val label = (node.text?.toString() ?: node.contentDescription?.toString().orEmpty()).trim()
        if (TIMER_CLOCK_TEXT.matches(label)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.top >= minTop && r.width() > 0 && r.height() > 0) {
                out.add(nearestClickable(node))
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectTimerRows(child, out, depth + 1, minTop)
        }
    }

    private fun findTimerRowByDuration(
        root: AccessibilityNodeInfo,
        seconds: Int,
        minTop: Int
    ): AccessibilityNodeInfo? {
        val tolerance = maxOf(120, seconds / 10)
        return findTimerRows(root, minTop).firstOrNull { row ->
            val value = timerRowSeconds(row)
            value != null && kotlin.math.abs(value - seconds) <= tolerance
        }
    }

    private fun timerRowSeconds(row: AccessibilityNodeInfo): Int? {
        var label = (row.text?.toString() ?: row.contentDescription?.toString().orEmpty()).trim()
        if (!TIMER_CLOCK_TEXT.matches(label)) {
            label = findClockLabelIn(row) ?: return null
        }
        val parts = label.split(':').mapNotNull { it.toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun findClockLabelIn(node: AccessibilityNodeInfo): String? {
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val text = (child.text?.toString() ?: child.contentDescription?.toString().orEmpty()).trim()
            if (TIMER_CLOCK_TEXT.matches(text)) return text
            findClockLabelIn(child)?.let { return it }
        }
        return null
    }

    private fun deleteTimerRow(row: AccessibilityNodeInfo): Boolean {
        val labels = listOf(
            "Delete", "Delete timer", "Cancel", "Cancel timer",
            "Dismiss", "Dismiss timer", "Reset", "Remove", "Clear"
        )
        for (label in labels) {
            val node = findNodeByDescription(row, label) ?: findNodeByText(row, label)
            if (node != null && tapNode(node)) {
                Thread.sleep(450)
                confirmDeleteDialog()
                return true
            }
        }
        // The delete icon may sit just outside the clickable card bounds.
        val r = Rect()
        row.getBoundsInScreen(r)
        val root = rootInActiveWindow
        if (root != null && r.width() > 0 && r.height() > 0) {
            for (label in labels) {
                val node = findNodeByDescription(root, label) ?: continue
                val nr = Rect()
                node.getBoundsInScreen(nr)
                val near = nr.centerY() in (r.top - dp(24))..(r.bottom + dp(24)) &&
                    nr.centerX() in (r.left - dp(24))..(r.right + dp(24))
                if (near && tapNode(node)) {
                    Thread.sleep(450)
                    confirmDeleteDialog()
                    return true
                }
            }
        }
        if (tapNode(row)) {
            Thread.sleep(450)
            if (tryTimerControls(labels)) {
                Thread.sleep(350)
                confirmDeleteDialog()
                return true
            }
        }
        return false
    }

    /**
     * Deletes one named alarm or every visible alarm. Assumes the Clock app is
     * already on the alarm list. Loops up to 12 times, supporting long-press
     * multi-select ("Select all" + "Delete") and Edit-alarm screens.
     */
    fun deleteAlarmsBlocking(label: String?, deleteAll: Boolean): Int {
        val dm = resources.displayMetrics
        val minTop = (dm.heightPixels * 0.18f).toInt()
        val maxPasses = if (deleteAll) 12 else 1
        if (!deleteAll && !label.isNullOrBlank()) {
            val root = rootInActiveWindow ?: return 0
            val row = findAlarmRowByLabel(root, label, minTop) ?: return 0
            return if (deleteAlarmRow(row)) 1 else 0
        }
        // Fast path: long-press the first alarm card for OEM multi-select.
        val initialRoot = rootInActiveWindow
        val firstCard = initialRoot?.let { findAlarmRows(it, minTop).firstOrNull() }
        if (firstCard != null) {
            val fr = Rect()
            firstCard.getBoundsInScreen(fr)
            if (fr.width() > 0 && fr.height() > 0 &&
                longPressAt((fr.left + fr.width() * 0.35f), fr.centerY().toFloat(), 650)
            ) {
                Thread.sleep(500)
                val selectedAll = clickOnTextBlocking("Select all", maxScrolls = 0, allowRisky = true) ||
                    clickDescriptionBlocking("Select all", tries = 2)
                if (selectedAll) {
                    Thread.sleep(400)
                    val deletedAll = tapDeleteControl()
                    if (deletedAll) {
                        Thread.sleep(400)
                        confirmDeleteDialog()
                        val remaining = rootInActiveWindow?.let { findAlarmRows(it, minTop).size } ?: 0
                        return if (remaining == 0) 1 else 1
                    }
                } else if (tapDeleteControl()) {
                    Thread.sleep(400)
                    confirmDeleteDialog()
                }
            }
        }
        var deleted = 0
        repeat(maxPasses) {
            val root = rootInActiveWindow ?: return deleted
            var removed = tapDeleteControl()
            if (!removed) {
                val row = findAlarmRows(root, minTop).firstOrNull() ?: return deleted
                removed = deleteAlarmRow(row)
            }
            if (!removed) return deleted
            deleted++
            Thread.sleep(700)
        }
        return deleted
    }

    private fun tapDeleteControl(): Boolean =
        clickOnTextBlocking("Delete", maxScrolls = 1, allowRisky = true) ||
            clickOnTextBlocking("Delete alarm", maxScrolls = 1, allowRisky = true) ||
            clickDescriptionBlocking("Delete", tries = 1) ||
            clickDescriptionBlocking("Delete alarm", tries = 1) ||
            clickOnTextBlocking("Remove", maxScrolls = 0, allowRisky = true)

    /** Expands or opens one alarm card (avoiding its Switch), then taps Delete. */
    private fun deleteAlarmRow(row: AccessibilityNodeInfo): Boolean {
        val r = Rect()
        row.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) return false
        // Tap the left/middle of the card so we don't accidentally flip the Switch.
        if (!gestureAt(r.left + r.width() * 0.35f, r.centerY().toFloat())) {
            tapNode(nearestClickable(row))
        }
        Thread.sleep(600)
        if (tapDeleteControl()) {
            Thread.sleep(400)
            confirmDeleteDialog()
            return true
        }
        val more = clickDescriptionBlocking("More options", tries = 1)
        if (more) {
            Thread.sleep(400)
            if (tapDeleteControl()) {
                Thread.sleep(400)
                confirmDeleteDialog()
                return true
            }
        }
        // If tapping opened an Edit/Time dialog without a Delete button, back out.
        val hay = screenTexts(25).joinToString(" ").lowercase(Locale.US)
        if (hay.contains("save") || hay.contains("cancel") || hay.contains("ringtone")) {
            pressBack()
            Thread.sleep(400)
        }
        return false
    }

    private fun findAlarmRowByLabel(
        root: AccessibilityNodeInfo,
        label: String,
        minTop: Int
    ): AccessibilityNodeInfo? {
        val node = nodeContaining(root, label) ?: findNodeByText(root, label) ?: return null
        val r = Rect()
        node.getBoundsInScreen(r)
        return if (r.top >= minTop) nearestClickable(node) else null
    }

    private fun findAlarmRows(root: AccessibilityNodeInfo, minTop: Int): List<AccessibilityNodeInfo> {
        val out = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectAlarmRows(root, out, 0, minTop, dp(48))
        return out.distinctBy {
            val r = Rect()
            it.first.getBoundsInScreen(r)
            "${r.left},${r.top},${r.right},${r.bottom}"
        }.sortedBy { it.second }.map { it.first }
    }

    private fun collectAlarmRows(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        depth: Int,
        minTop: Int,
        minHeight: Int
    ) {
        if (depth > 32 || !node.isVisibleToUser) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val label = text.ifEmpty { desc }
        val low = label.lowercase(Locale.US)
        val isTab = low in setOf("alarm", "alarms", "clock", "world clock", "timer", "timers", "stopwatch", "bedtime")
        if (!isTab && (ALARM_TIME_RE.containsMatchIn(label) || label.length in 4..80)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.top >= minTop && r.width() > 0 && r.height() > 0) {
                val card = nearestClickable(node)
                val cr = Rect()
                card.getBoundsInScreen(cr)
                if (cr.top >= minTop && cr.height() >= minHeight &&
                    ALARM_TIME_RE.containsMatchIn(label)
                ) {
                    out.add(card to cr.top)
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectAlarmRows(child, out, depth + 1, minTop, minHeight)
        }
    }

    /** Closes the notification shade / Quick Settings panel 400 ms after a change. */
    fun dismissNotificationShadeAfter(delayMs: Long = 400) {
        if (delayMs > 0) Thread.sleep(delayMs)
        val dismissed = if (Build.VERSION.SDK_INT >= 31) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        } else {
            false
        }
        if (!dismissed) performGlobalAction(GLOBAL_ACTION_BACK)
    }

    /**
     * Long-presses the main visible Chrome image, then taps "Download image"
     * and confirms any duplicate-file prompt.
     */
    fun downloadImageBlocking(): Pair<Boolean, String> {
        val root = rootInActiveWindow ?: return false to "I can't see the page, sir."
        val dm = resources.displayMetrics
        val image = findMainImage(root, dm.widthPixels, dm.heightPixels)
            ?: return false to "I couldn't find an image to download, sir."
        val r = Rect()
        image.getBoundsInScreen(r)
        if (r.width() <= 0 || r.height() <= 0) {
            return false to "I couldn't find an image to download, sir."
        }
        if (!longPressAt(r.centerX().toFloat(), r.centerY().toFloat(), 650)) {
            return false to "I couldn't open the image menu, sir."
        }
        Thread.sleep(600)
        val tapped = clickOnTextBlocking("Download image", maxScrolls = 0, allowRisky = true) ||
            clickDescriptionBlocking("Download image", tries = 2) ||
            clickOnTextBlocking("Download", maxScrolls = 0, allowRisky = true)
        if (!tapped) return false to "I couldn't find the download option, sir."
        Thread.sleep(500)
        // The long-press share/context sheet lingers; close it with Back.
        runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
        Thread.sleep(300)
        return true to "Image downloaded, sir."
    }

    /** Largest visible node that looks like the article/main image. */
    private fun findMainImage(
        root: AccessibilityNodeInfo,
        screenWidth: Int,
        screenHeight: Int
    ): AccessibilityNodeInfo? {
        val found = mutableListOf<AccessibilityNodeInfo>()
        collectLargeImages(root, found, 0, screenWidth, screenHeight)
        return found.maxByOrNull {
            val r = Rect()
            it.getBoundsInScreen(r)
            r.width().toLong() * r.height()
        }
    }

    private fun collectLargeImages(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int,
        screenWidth: Int,
        screenHeight: Int
    ) {
        if (depth > 32 || !node.isVisibleToUser) return
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.width() > screenWidth * 0.4f && r.height() > screenHeight * 0.2f) {
            val cls = node.className?.toString().orEmpty()
            val desc = node.contentDescription?.toString().orEmpty()
            val text = node.text?.toString().orEmpty()
            if (cls.contains("ImageView", ignoreCase = true) ||
                desc.contains("image", ignoreCase = true) ||
                (text.isEmpty() && node.childCount == 0)
            ) {
                out.add(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectLargeImages(child, out, depth + 1, screenWidth, screenHeight)
        }
    }

    /** Holds a coordinate for [durationMs] (long-press). */
    private fun longPressAt(x: Float, y: Float, durationMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        if (x <= 0f || y <= 0f) return false
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatch(gesture)
    }

    // ------------------------------------------------------------------ global actions

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /** Opens one Android Settings screen by action string. */
    fun openSettings(action: String): Boolean {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { startActivity(intent); true }.getOrDefault(false)
    }

    /** Takes the platform screenshot through the accessibility global action. */
    fun takeScreenshotNow(): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        return performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
    }

    /** Taps the centre of a Jev-normalised box. */
    fun tapNormalizedBox(top: Float, bottom: Float, left: Float, right: Float): Boolean {
        val dm = resources.displayMetrics
        val cx = ((left + right) / 2f) * dm.widthPixels
        val cy = ((top + bottom) / 2f) * dm.heightPixels
        return gestureAt(cx, cy)
    }

    /** Taps absolute screen pixels (used when Jev returns pixel bounds). */
    fun tapPixelPoint(x: Float, y: Float): Boolean = gestureAt(x, y)

    fun openQuickSettingsPanel(): Boolean =
        performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    /**
     * Toggles a labelled Settings switch (Wi-Fi, Bluetooth, Location, etc.).
     * Verifies the checked state when the node exposes it.
     */
    fun toggleSettingSwitchBlocking(
        label: String,
        targetOn: Boolean,
        tries: Int = 6
    ): Boolean {
        val wanted = label.trim()
        if (wanted.isEmpty()) return false
        for (attempt in 0 until tries) {
            val root = rootInActiveWindow
            if (root != null) {
                val node = findNodeByText(root, wanted) ?: findNodeByDescription(root, wanted)
                if (node != null) {
                    val checkable = checkableFor(node)
                    if (checkable != null && checkable.isChecked == targetOn) return true
                    if (tapNode(nearestClickable(node))) {
                        Thread.sleep(450)
                        if (checkable == null) return true
                        val afterRoot = rootInActiveWindow
                        val after = afterRoot?.let {
                            findNodeByText(it, wanted) ?: findNodeByDescription(it, wanted)
                        }
                        val state = after?.let { checkableFor(it) }
                        if (state == null || state.isChecked == targetOn) return true
                    }
                }
            }
            Thread.sleep(350)
        }
        return false
    }

    /**
     * Root-cause fix for OEM Settings rows: the Switch/CheckBox often has
     * isClickable=false while its parent row is clickable. This finds the row
     * that actually owns a CompoundButton, reads its state, and taps the row.
     * Header titles with no checkable widget are never treated as switches.
     */
    fun toggleSettingsSwitch(targetLabels: List<String>, desiredState: Boolean): Boolean {
        val diag = DiagnosticLogger.current
        val before = diag?.let { diagnosticTree() }
        val result = toggleSettingsSwitchInternal(targetLabels, desiredState)
        if (diag != null) {
            Thread.sleep(700)
            DiagnosticLogger.action(
                diag,
                "toggleSettingsSwitch",
                targetLabels.joinToString(" / "),
                result,
                if (result) "" else "switch did not reach $desiredState"
            )
            DiagnosticLogger.uiTree(diag, "UI_TREE_BEFORE", before.orEmpty())
            DiagnosticLogger.uiTree(diag, "UI_TREE_AFTER", diagnosticTree())
        }
        return result
    }

    private fun toggleSettingsSwitchInternal(
        targetLabels: List<String>,
        desiredState: Boolean
    ): Boolean {
        val labels = targetLabels.map { it.trim() }.filter { it.isNotEmpty() }
        if (labels.isEmpty()) return false
        val minTop = (resources.displayMetrics.heightPixels * 0.14f).toInt()
        repeat(4) { attempt ->
            val root = rootInActiveWindow
            if (root != null) {
                for (label in labels) {
                    val labelNode = findSwitchLabelNode(root, label, minTop) ?: continue
                    val row = findSwitchRow(labelNode) ?: continue
                    val before = findCheckableIn(row) ?: continue
                    if (before.isChecked == desiredState) return true
                    val tapTarget = if (row.isClickable) row else before
                    val r = Rect()
                    tapTarget.getBoundsInScreen(r)
                    if (r.width() <= 0 || r.height() <= 0) continue
                    val clicked = (tapTarget.isClickable &&
                        tapTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)) ||
                        gestureAt(r.centerX().toFloat(), r.centerY().toFloat()) ||
                        tapNode(tapTarget)
                    if (!clicked) continue
                    Thread.sleep(700)
                    val afterRoot = rootInActiveWindow
                    val afterLabel = afterRoot?.let { findSwitchLabelNode(it, label, minTop) }
                    val after = afterLabel?.let { findCheckableIn(findSwitchRow(it) ?: it) }
                    if (after != null && after.isChecked == desiredState) return true
                }
            }
            if (attempt < 3) {
                scrollDown()
                Thread.sleep(400)
            }
        }
        return false
    }

    private fun findSwitchLabelNode(
        root: AccessibilityNodeInfo,
        label: String,
        minTop: Int
    ): AccessibilityNodeInfo? {
        val matches = mutableListOf<AccessibilityNodeInfo>()
        collectMatchingNodes(root, label, matches, 0)
        return matches.firstOrNull { node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            r.top >= minTop && r.width() > 0 && r.height() > 0 &&
                findSwitchRow(node)?.let { findCheckableIn(it) != null } == true
        }
    }

    private fun collectMatchingNodes(
        node: AccessibilityNodeInfo,
        target: String,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 32 || !node.isVisibleToUser) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (text.equals(target, true) || desc.equals(target, true) ||
            text.contains(target, true) || desc.contains(target, true)
        ) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectMatchingNodes(child, target, out, depth + 1)
        }
    }

    /** Walks up to the ancestor that owns the row's CompoundButton. */
    private fun findSwitchRow(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 6) {
            if (findCheckableIn(current) != null) return current
            current = current.parent
            hops++
        }
        return nearestClickable(node)
    }

    private fun findCheckableIn(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val found = mutableListOf<AccessibilityNodeInfo>()
        collectCheckable(node, found, 0)
        return found.firstOrNull()
    }

    private fun checkableFor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 5) {
            if (n.isCheckable) return n
            n = n.parent
            hops++
        }
        val found = mutableListOf<AccessibilityNodeInfo>()
        collectCheckable(node, found, 0)
        return found.firstOrNull()
    }

    private fun collectCheckable(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 6) return
        if (node.isCheckable) out.add(node)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectCheckable(child, out, depth + 1)
        }
    }

    /**
     * Expands Quick Settings / Control Center, finds one of the labelled tiles,
     * switches it to [targetOn] when specified (skipping the tap if it is
     * already in that state), and optionally closes the shade afterwards.
     */
    fun quickSettingsTileBlocking(
        labels: List<String>,
        targetOn: Boolean? = null,
        pages: Int = 3,
        dismissAfter: Boolean = true
    ): Boolean {
        if (!performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)) {
            openControlCenterSwipe()
        }
        Thread.sleep(900)
        var found = searchQsPages(labels, targetOn, pages)
        if (!found) {
            // Split Control Center (Xiaomi HyperOS/MIUI): swipe down from the top-right.
            openControlCenterSwipe()
            Thread.sleep(800)
            found = searchQsPages(labels, targetOn, pages)
        }
        if (dismissAfter) {
            Thread.sleep(350)
            dismissNotificationShadeAfter(0)
        }
        return found
    }

    private fun searchQsPages(
        labels: List<String>,
        targetOn: Boolean?,
        pages: Int
    ): Boolean {
        for (page in 0..pages) {
            val root = rootInActiveWindow
            if (root != null) {
                for (label in labels) {
                    val node = findNodeByText(root, label)
                        ?: findNodeByDescription(root, label)
                        ?: continue
                    val state = qsTileState(node)
                    if (targetOn != null && state == targetOn) {
                        return true
                    }
                    if (tapNode(nearestClickable(node))) return true
                }
            }
            if (page < pages) swipeQuickSettingsPage()
            Thread.sleep(500)
        }
        return false
    }

    private fun qsTileState(node: AccessibilityNodeInfo): Boolean? {
        checkableFor(node)?.let { return it.isChecked }
        var cur: AccessibilityNodeInfo? = node
        var hops = 0
        while (cur != null && hops < 4) {
            if (Build.VERSION.SDK_INT >= 30) {
                val sd = cur.stateDescription?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                if (sd in setOf("on", "active", "enabled", "checked")) return true
                if (sd in setOf("off", "inactive", "disabled", "not checked")) return false
            }
            val desc = cur.contentDescription?.toString()?.lowercase(Locale.US).orEmpty()
            if (Regex("\\b(on|active|enabled)\\b").containsMatchIn(desc) && !desc.contains("off")) {
                return true
            }
            if (Regex("\\b(off|inactive|disabled)\\b").containsMatchIn(desc)) {
                return false
            }
            if (cur.isSelected) return true
            cur = cur.parent
            hops++
        }
        return null
    }

    private fun openControlCenterSwipe() {
        if (Build.VERSION.SDK_INT < 24) return
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.82f
        val path = Path().apply {
            moveTo(x, 12f)
            lineTo(x, dm.heightPixels * 0.48f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 260)
        runCatching {
            dispatch(GestureDescription.Builder().addStroke(stroke).build())
        }
    }

    private fun swipeQuickSettingsPage() {
        if (Build.VERSION.SDK_INT < 24) return
        val dm = resources.displayMetrics
        val y = dm.heightPixels * 0.28f
        val path = Path().apply {
            moveTo(dm.widthPixels * 0.82f, y)
            lineTo(dm.widthPixels * 0.18f, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 260)
        runCatching {
            dispatch(GestureDescription.Builder().addStroke(stroke).build())
        }
    }

    /** Sets a visible SeekBar (brightness, volume) to [percent] via accessibility. */
    fun setSeekBarBlocking(percent: Int, label: String? = null): Boolean {
        val root = rootInActiveWindow ?: return false
        val bars = mutableListOf<AccessibilityNodeInfo>()
        collectSeekBars(root, bars, 0)
        if (bars.isEmpty()) return false
        val bar = if (label.isNullOrBlank()) {
            bars.maxByOrNull { val r = Rect(); it.getBoundsInScreen(r); r.width() }
        } else {
            val anchor = findNodeByText(root, label) ?: findNodeByDescription(root, label)
            val ar = Rect()
            anchor?.getBoundsInScreen(ar)
            bars.minByOrNull {
                val r = Rect(); it.getBoundsInScreen(r)
                if (anchor == null) 0 else kotlin.math.abs(r.centerY() - ar.centerY())
            }
        } ?: return false
        val args = Bundle().apply {
            putFloat(
                AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,
                percent.coerceIn(0, 100).toFloat()
            )
        }
        return bar.performAction(
            android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
            args
        )
    }

    private fun collectSeekBars(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (depth > 30) return
        val cls = node.className?.toString().orEmpty()
        if (node.isVisibleToUser &&
            (cls.contains("SeekBar", true) || cls.contains("Slider", true))
        ) {
            out.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectSeekBars(child, out, depth + 1)
        }
    }

    /**
     * Writes text into the focused Settings field after the caller has run the
     * ActionPolicy Settings-only check. Never used for banking or login fields.
     */
    fun setFocusedFieldTextBlocking(text: String, allowPasswordField: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false
        val field = focusedEditable(root) ?: findFirstEditText(root) ?: return false
        if (isPasswordNode(field) && !allowPasswordField) return false
        return setText(field, text)
    }

    /**
     * Targets the Hotspot Password field specifically (never overwriting the
     * network SSID field when multiple inputs exist), types [password], and
     * taps Save/OK/Done/check.
     */
    fun setHotspotPasswordBlocking(password: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val editables = mutableListOf<AccessibilityNodeInfo>()
        collectEditable(root, editables)
        if (editables.isEmpty()) return false
        val field = editables.firstOrNull { isPasswordNode(it) }
            ?: editables.firstOrNull { ed ->
                val hint = (if (Build.VERSION.SDK_INT >= 26) ed.hintText?.toString() else null).orEmpty()
                val desc = ed.contentDescription?.toString().orEmpty()
                hint.contains("password", true) || desc.contains("password", true)
            }
            ?: if (editables.size >= 2) editables.last() else editables.first()
        tapNode(field)
        Thread.sleep(250)
        if (!setText(field, password)) return false
        Thread.sleep(350)
        val saved = listOf("Save", "SAVE", "OK", "Done", "Apply").any {
            clickOnTextBlocking(it, maxScrolls = 0, allowRisky = true)
        } || clickDescriptionBlocking("Save", tries = 2) ||
            clickDescriptionBlocking("Done", tries = 1) ||
            clickDescriptionBlocking("Confirm", tries = 1) ||
            clickDescriptionBlocking("check", tries = 2)
        return saved
    }

    fun scrollDown(): Boolean {
        val root = rootInActiveWindow ?: return false
        val list = findScrollable(root) ?: return false
        val ok = list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        DiagnosticLogger.current?.let { DiagnosticLogger.action(it, "scroll_down", matched = ok) }
        return ok
    }

    fun scrollUp(): Boolean {
        val root = rootInActiveWindow
        val list = root?.let { findScrollable(it) }
        if (list != null && list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            DiagnosticLogger.current?.let { DiagnosticLogger.action(it, "scroll_up", matched = true) }
            return true
        }
        // WebViews often ignore the action; swipe down to move the page up.
        if (Build.VERSION.SDK_INT < 24) return false
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val path = Path().apply {
            moveTo(x, dm.heightPixels * 0.30f)
            lineTo(x, dm.heightPixels * 0.75f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 320)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatch(gesture)
    }

    /**
     * Opens the recents overview, waits for it to render, then taps "Clear all"
     * (Pixel) or "Close all" (Samsung/others). Falls back to swiping cards away
     * one by one when the OEM overview has no clear-all button.
     */
    fun clearRecentAppsBlocking(appNames: List<String>? = null): Pair<Boolean, String> {
        if (!performGlobalAction(GLOBAL_ACTION_RECENTS)) {
            return false to "I couldn't open the recent apps, sir."
        }
        Thread.sleep(750)
        val names = appNames?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (names.isNotEmpty()) {
            val closed = mutableListOf<String>()
            val missed = mutableListOf<String>()
            for (name in names) {
                if (dismissRecentApp(name)) closed.add(name) else missed.add(name)
                Thread.sleep(500)
            }
            goHome()
            return when {
                closed.isEmpty() ->
                    false to "I couldn't find ${missed.joinToString(" and ")} in recent apps, sir."
                missed.isEmpty() ->
                    true to "Closed ${closed.joinToString(" and ")} from recent apps, sir."
                else ->
                    true to "Closed ${closed.joinToString(" and ")}; I couldn't find " +
                        "${missed.joinToString(" and ")}, sir."
            }
        }
        for (label in CLEAR_RECENTS_WORDS) {
            if (clickOnText(label, allowRisky = true)) {
                Thread.sleep(500)
                return true to "Recent apps cleared, sir."
            }
            if (clickDescriptionBlocking(label, 1)) {
                Thread.sleep(500)
                return true to "Recent apps cleared, sir."
            }
        }
        val swiped = dismissRecentCards()
        goHome()
        return if (swiped) true to "Recent apps dismissed, sir."
        else false to "I couldn't find anything to clear, sir."
    }

    /** Finds the overview card whose title matches [appName] and swipes it away. */
    private fun dismissRecentApp(appName: String): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val want = appName.trim()
        if (want.isEmpty()) return false
        val height = resources.displayMetrics.heightPixels
        // Look for the card, scrolling the carousel horizontally if needed.
        for (attempt in 0..4) {
            val root = rootInActiveWindow ?: return false
            val node = nodeContaining(root, want)
                ?: findNodeByText(root, want)
                ?: findNodeByDescription(root, want)
            if (node != null) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    val x = r.centerX().toFloat()
                    val path = Path().apply {
                        moveTo(x, height * 0.55f)
                        lineTo(x, height * 0.08f)
                    }
                    val stroke = GestureDescription.StrokeDescription(path, 0, 200)
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    return dispatch(gesture)
                }
            }
            if (attempt == 4) break
            val list = root.let { findScrollable(it) }
            val scrolled = list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true ||
                swipeRecentsCarousel()
            if (!scrolled) return false
            Thread.sleep(400)
        }
        return false
    }

    /** Swipes the recents carousel left to reveal older cards. */
    private fun swipeRecentsCarousel(): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val dm = resources.displayMetrics
        val y = dm.heightPixels * 0.5f
        val path = Path().apply {
            moveTo(dm.widthPixels * 0.82f, y)
            lineTo(dm.widthPixels * 0.18f, y)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, 260)
        return runCatching {
            dispatch(GestureDescription.Builder().addStroke(stroke).build())
        }.getOrDefault(false)
    }

    /** Swipes recent cards up one at a time, as a fallback for OEM launchers. */
    private fun dismissRecentCards(times: Int = 4): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val startY = dm.heightPixels * 0.62f
        val endY = dm.heightPixels * 0.12f
        var any = false
        repeat(times) {
            val path = Path().apply {
                moveTo(x, startY)
                lineTo(x, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, 260)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            if (dispatch(gesture)) {
                any = true
                Thread.sleep(420)
            }
        }
        return any
    }

    // ------------------------------------------------------------------ search result helpers

    fun clickNthResult(
        n: Int,
        allowRisky: Boolean = false,
        browserCutoff: Boolean = true
    ): Boolean {
        val root = rootInActiveWindow ?: return false
        val browser = isBrowserPackage(root.packageName?.toString())
        val minTop = if (browserCutoff && browser) {
            (resources.displayMetrics.heightPixels * 0.22f).toInt()
        } else {
            0
        }
        val raw = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectResultRows(root, raw, minTop)
        val rows = raw
            .distinctBy {
                val r = Rect()
                it.first.getBoundsInScreen(r)
                "${r.left},${r.top},${r.right},${r.bottom}"
            }
            .sortedBy { it.second }
        val target = rows.getOrNull(n - 1)?.first ?: return false
        val text = target.text?.toString() ?: ""
        val currentPkg = root.packageName?.toString()
        if (ActionPolicy.isHardBlockedClick(currentPkg, text)) {
            DiagnosticLogger.action(
                DiagnosticLogger.current,
                "hard_click_guard",
                text,
                false,
                "clickNthResult hard-blocked pkg=${currentPkg ?: "unknown"}"
            )
            return false
        }
        if (!allowRisky && ActionPolicy.isBlockedClickTarget(text)) return false
        if (browser || isWebViewNode(target)) {
            val gestureTarget = nearestClickable(target)
            val bounds = Rect()
            gestureTarget.getBoundsInScreen(bounds)
            if (bounds.width() > 0 && bounds.height() > 0 && gestureTap(gestureTarget)) return true
        }
        if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        return gestureTap(nearestClickable(target))
    }

    /**
     * A "result" is a text row in the page body, not the toolbar/tab bar. The
     * nearest clickable container is the link, so rows sharing one container
     * (title + snippet) collapse into a single result.
     */
    private fun collectResultRows(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>,
        minTop: Int = 0
    ) {
        if (!node.isVisibleToUser) return
        val t = node.text?.toString()?.trim().orEmpty()
        if (t.length in 12..200 && !t.startsWith("http", ignoreCase = true)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.top >= minTop && r.width() > 0 && r.height() > 0) {
                var clickable: AccessibilityNodeInfo? = node
                var hops = 0
                while (clickable != null && !clickable.isClickable && hops < 6) {
                    clickable = clickable.parent
                    hops++
                }
                if (clickable != null && clickable.isClickable) out.add(clickable to r.top)
            }
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            collectResultRows(c, out, minTop)
        }
    }

    // ------------------------------------------------------------------ status pill

    private val pillScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pillJob: Job? = null
    private var pill: AuroraPillView? = null
    private var pillParams: WindowManager.LayoutParams? = null

    /**
     * Persistent Aurora pill: visible while July's service is running. It shows
     * LIVE/PAUSED/SLEEP plus activity labels; the pill itself is the manual
     * LIVE/PAUSED/SLEEP control.
     */
    private fun updatePill(activity: String) {
        val running = AssistantState.serviceRunning.value
        if (!running) {
            hidePill()
            return
        }
        val pillState = AssistantState.pillState.value
        val mode: String
        val label: String
        when (pillState) {
            PillState.PAUSED -> {
                mode = "paused"
                label = "PAUSED"
            }
            PillState.SLEEP -> {
                mode = "sleep"
                label = "SLEEP"
            }
            PillState.LIVE -> {
                mode = when (activity) {
                    "idle", "listening", "" -> "live"
                    else -> activity
                }
                label = when (activity) {
                    "listening", "idle", "" -> "LIVE"
                    "thinking" -> "Thinking"
                    "speaking" -> "Speaking"
                    "confirm" -> "Awaiting confirmation"
                    "recorder" -> "Recorder Active"
                    "in_call" -> "In Call"
                    "incoming" -> "Incoming Call"
                    else -> activity.replaceFirstChar { it.uppercase() }
                }
            }
        }
        val view = pill ?: showPill() ?: return
        view.setMode(mode, label)
    }

    private fun showPill(): AuroraPillView? {
        val wm = getSystemService(WindowManager::class.java) ?: return null
        val view = AuroraPillView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // NOT_FOCUSABLE keeps the keyboard focus in the app; the pill is
            // deliberately touchable so the user can drag it away from keys.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            val saved = AppSettings.state.value
            x = if (saved.pillX >= 0) saved.pillX else 0
            y = if (saved.pillY >= 0) saved.pillY else dp(120)
        }
        attachPillDrag(view, wm, params)
        return runCatching {
            wm.addView(view, params)
            pill = view
            pillParams = params
            view
        }.onFailure { Log.w(TAG, "Cannot show status pill", it) }.getOrNull()
    }

    /**
     * Drag moves the pill. Single tap (<220 ms, no second tap within 280 ms)
     * toggles LIVE/PAUSED; double tap enters SLEEP; press-and-hold is PTT.
     */
    private fun attachPillDrag(
        view: AuroraPillView,
        wm: WindowManager,
        params: WindowManager.LayoutParams
    ) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val machine = PillGestureMachine(AssistantState.pillState.value)
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var pttHeld = false
        var holdRunnable: Runnable? = null
        var pendingTapRunnable: Runnable? = null
        fun sendAssistant(action: String) {
            runCatching {
                startService(
                    Intent(this, AssistantService::class.java)
                        .setAction(action)
                        .setPackage(packageName)
                )
            }.onFailure { Log.w(TAG, "Cannot send $action", it) }
        }
        fun schedulePendingTap(delayMs: Long) {
            pendingTapRunnable?.let { mainHandler.removeCallbacks(it) }
            val runnable = Runnable {
                pendingTapRunnable = null
                val outcome = machine.onTapTimeout(SystemClock.uptimeMillis())
                if (outcome is PillGestureResult.StateChanged) {
                    sendAssistant(AssistantService.ACTION_PILL_SINGLE_TAP)
                } else if (machine.pendingSingleTap) {
                    schedulePendingTap(60L)
                }
            }
            pendingTapRunnable = runnable
            mainHandler.postDelayed(runnable, delayMs)
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    pttHeld = false
                    machine.sync(AssistantState.pillState.value)
                    machine.onDown(event.eventTime)
                    holdRunnable?.let { mainHandler.removeCallbacks(it) }
                    holdRunnable = Runnable {
                        if (!dragging &&
                            machine.onHold(SystemClock.uptimeMillis()) == PillGestureResult.PushToTalkDown
                        ) {
                            pttHeld = true
                            pendingTapRunnable?.let { mainHandler.removeCallbacks(it) }
                            pendingTapRunnable = null
                            sendAssistant(AssistantService.ACTION_PTT_DOWN)
                        }
                    }.also { mainHandler.postDelayed(it, PillGesture.HOLD_MS) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && kotlin.math.hypot(dx, dy) > slop) {
                        dragging = true
                        machine.onDrag()
                        if (!pttHeld) holdRunnable?.let { mainHandler.removeCallbacks(it) }
                    }
                    if (dragging && !pttHeld) {
                        val dm = resources.displayMetrics
                        val maxX = ((dm.widthPixels - v.width) / 2).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - v.height).coerceAtLeast(0)
                        params.x = (startX + dx).toInt().coerceIn(-maxX, maxX)
                        params.y = (startY - dy).toInt().coerceIn(0, maxY)
                        runCatching { wm.updateViewLayout(v, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    holdRunnable?.let { mainHandler.removeCallbacks(it) }
                    holdRunnable = null
                    val now = SystemClock.uptimeMillis()
                    val wasDragging = dragging
                    if (pttHeld) {
                        pttHeld = false
                        machine.onUp(now)
                        sendAssistant(AssistantService.ACTION_PTT_UP)
                    } else if (wasDragging) {
                        dragging = false
                        machine.onUp(now)
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            AppSettings.update {
                                it.copy(pillX = params.x, pillY = params.y)
                            }
                        }
                    } else {
                        when (val result = machine.onUp(now)) {
                            is PillGestureResult.StateChanged -> {
                                pendingTapRunnable?.let { mainHandler.removeCallbacks(it) }
                                pendingTapRunnable = null
                                sendAssistant(AssistantService.ACTION_PILL_DOUBLE_TAP)
                            }
                            PillGestureResult.PushToTalkDown -> {
                                sendAssistant(AssistantService.ACTION_PTT_DOWN)
                                sendAssistant(AssistantService.ACTION_PTT_UP)
                            }
                            PillGestureResult.PushToTalkUp ->
                                sendAssistant(AssistantService.ACTION_PTT_UP)
                            PillGestureResult.SingleTapPending ->
                                schedulePendingTap(PillGesture.DOUBLE_TAP_WINDOW_MS)
                            PillGestureResult.None -> Unit
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun hidePill() {
        val view = pill ?: return
        val wm = getSystemService(WindowManager::class.java)
        runCatching { wm?.removeView(view) }
        pill = null
        pillParams = null
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AssistantState.accessibilityConnected.value = true
        Log.d(TAG, "Accessibility service connected")
        pillJob?.cancel()
        pillJob = pillScope.launch {
            launch { AssistantState.activity.collect { updatePill(it) } }
            launch { AssistantState.pillState.collect { updatePill(AssistantState.activity.value) } }
            launch { AssistantState.serviceRunning.collect { updatePill(AssistantState.activity.value) } }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        if (type == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) {
            // A real finger on the glass takes over: stop July's multi-step loop.
            // Ignore the touch of our own injected gesture (it fires this too).
            if (System.currentTimeMillis() - lastInjectedGestureAt > 450) {
                AutomationGuard.onUserTouch()
            }
            return
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return
        if (pkg != lastForegroundPackage) {
            lastForegroundPackage = pkg
            onForegroundPackage?.invoke(pkg)
        }
    }
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        AssistantState.accessibilityConnected.value = false
        pillJob?.cancel()
        pillJob = null
        pillScope.cancel()
        hidePill()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ ranked matching

    /**
     * Picks the best visible match instead of the first one in tree order.
     * Exact text beats a prefix, which beats a substring, which beats a fuzzy
     * match. Clickable nodes and real list rows get a bonus; status-bar and
     * notification-shade rows are pushed down.
     */
    private fun findBestNode(root: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
        val found = mutableListOf<Pair<AccessibilityNodeInfo, Double>>()
        collectScored(root, target, found, 0)
        return found.maxByOrNull { it.second }?.first
    }

    /**
     * Browser/WebView variant: walks the entire virtual tree (not only nodes
     * Android marks "visible") and only trusts nodes with real on-screen
     * bounds. That is what makes "switch to images" and links work in Chrome.
     */
    private fun findBrowserNode(root: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
        val found = mutableListOf<Pair<AccessibilityNodeInfo, Double>>()
        collectBrowserMatches(root, target, found, 0)
        return found.maxByOrNull { it.second }?.first
    }

    private fun collectBrowserMatches(
        node: AccessibilityNodeInfo,
        target: String,
        out: MutableList<Pair<AccessibilityNodeInfo, Double>>,
        depth: Int
    ) {
        if (depth > 60) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        var best = 0.0
        if (text.isNotEmpty()) best = maxOf(best, scoreMatch(target, text))
        if (desc.isNotEmpty()) best = maxOf(best, scoreMatch(target, desc) * 0.95)
        if (best > 0) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 0 && r.height() > 0 && r.bottom > 0) {
                var score = best
                if (node.isClickable) score += 4.0
                if (hasClickableAncestor(node)) score += 2.0
                out.add(node to score)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectBrowserMatches(child, target, out, depth + 1)
        }
    }

    private fun collectScored(
        node: AccessibilityNodeInfo,
        target: String,
        out: MutableList<Pair<AccessibilityNodeInfo, Double>>,
        depth: Int
    ) {
        if (depth > 40) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            var best = 0.0
            if (text.isNotEmpty()) best = maxOf(best, scoreMatch(target, text))
            if (desc.isNotEmpty()) best = maxOf(best, scoreMatch(target, desc) * 0.95)
            if (best > 0) {
                var score = best
                if (node.isClickable) score += 4.0
                if (hasClickableAncestor(node)) score += 2.0
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.top < 110) score -= 30.0
                if (r.width() == 0 || r.height() == 0) score -= 40.0
                out.add(node to score)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectScored(child, target, out, depth + 1)
        }
    }

    private fun scoreMatch(target: String, screenText: String): Double {
        val t = target.trim()
        val s = screenText.trim()
        if (t.isEmpty() || s.isEmpty()) return 0.0
        return when {
            s.equals(t, ignoreCase = true) -> 100.0
            s.startsWith(t, ignoreCase = true) -> 92.0
            s.contains(t, ignoreCase = true) -> 85.0
            closeMatch(t, s) -> 70.0
            else -> 0.0
        }
    }

    private fun hasClickableAncestor(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node.parent
        var hops = 0
        while (n != null && hops < 5) {
            if (n.isClickable) return true
            n = n.parent
            hops++
        }
        return false
    }

    // ------------------------------------------------------------------ node matching

    // Match order: exact text > partial text > fuzzy (misheard names) > description.
    private fun findNodeByText(node: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? =
        findNodeByText(node, target, exact = true)
            ?: findNodeByText(node, target, exact = false)
            ?: findNodeByText(node, target, exact = null)
            ?: findNodeByDescription(node, target)

    private fun findNodeByText(
        node: AccessibilityNodeInfo,
        target: String,
        exact: Boolean?
    ): AccessibilityNodeInfo? {
        val isImageView = node.className?.toString()?.contains("ImageView") == true
        val nodeText = node.text?.toString() ?: ""
        val hit = when (exact) {
            true -> nodeText.equals(target, ignoreCase = true)
            false -> nodeText.contains(target, ignoreCase = true)
            null -> closeMatch(target, nodeText)
        }
        if (hit && !isImageView) return node

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByText(child, target, exact)
            if (found != null) return found
        }
        return null
    }

    private fun findNodeByDescription(node: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
        val desc = node.contentDescription?.toString() ?: ""
        if (desc.equals(target, ignoreCase = true) || desc.contains(target, ignoreCase = true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByDescription(child, target)
            if (found != null) return found
        }
        return null
    }

    // Fuzzy matching survives misheard names such as "Krishna SRM".
    private fun closeMatch(target: String, screenText: String): Boolean {
        val tWords = target.lowercase().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tWords.isEmpty()) return false
        val sWords = screenText.lowercase().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (sWords.isEmpty()) return false
        return tWords.all { tw -> sWords.any { sw -> wordsSimilar(tw, sw) } }
    }

    private fun wordsSimilar(a: String, b: String): Boolean {
        if (a.length <= 2 || b.length <= 2) return a == b
        if (a == b) return true
        return similarity(stripVowels(a), stripVowels(b)) >= 0.65
    }

    private fun stripVowels(w: String) = w.filter { c -> c !in "aeiou" }

    private fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return 1.0 - levenshtein(a, b).toDouble() / maxOf(a.length, b.length)
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            dp[i][j] = minOf(dp[i - 1][j] + 1, dp[i][j - 1] + 1, dp[i - 1][j - 1] + cost)
        }
        return dp[a.length][b.length]
    }

    /**
     * Hardware-accelerated Aurora status pill. It only exists while July is
     * active, so the animation loop stops as soon as the pill is removed.
     */
    private inner class AuroraPillView(context: Context) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            strokeWidth = dp(2).toFloat()
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = resources.displayMetrics.scaledDensity * 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        private val startNs = System.nanoTime()
        private val liveColors = intArrayOf(
            0xEE10233F.toInt(), 0xEE2B6E8F.toInt(), 0xEE6C4AB6.toInt()
        )
        private val pausedColors = intArrayOf(
            0xEE3A2508.toInt(), 0xEE8A5A12.toInt(), 0xEEB8741A.toInt()
        )
        private val sleepColors = intArrayOf(
            0xEE15181D.toInt(), 0xEE242A32.toInt(), 0xEE353C46.toInt()
        )
        private var bgColors = liveColors
        private var bgShader: Shader? = null
        private var label = "LIVE"
        private var mode = "live"

        init {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isClickable = true
            contentDescription = "July is LIVE. Tap to pause, double tap to sleep."
        }

        fun setMode(mode: String, label: String) {
            val changed = this.label != label
            val newColors = when (mode) {
                "paused" -> pausedColors
                "sleep" -> sleepColors
                else -> liveColors
            }
            if (this.mode != mode) bgShader = null
            this.mode = mode
            bgColors = newColors
            this.label = label
            contentDescription = when (mode) {
                "paused" -> "July is PAUSED. Tap to resume."
                "sleep" -> "July is in SLEEP. Tap to resume."
                else -> "July is $label. Tap to pause, double tap to sleep."
            }
            if (changed) requestLayout()
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = dp(56) + textPaint.measureText(label).toInt() + dp(18)
            setMeasuredDimension(width, dp(46))
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            bgShader = null
        }

        private fun ensureShader(w: Float, h: Float): Shader {
            val existing = bgShader ?: return LinearGradient(
                0f, 0f, w, h, bgColors, null, Shader.TileMode.CLAMP
            ).also { bgShader = it }
            return existing
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val radius = h / 2f

            bgPaint.shader = ensureShader(w, h)
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, bgPaint)
            bgPaint.shader = null

            val cx = dp(28).toFloat()
            val cy = h / 2f
            val t = ((System.nanoTime() - startNs) / 1_000_000_000f) % 100f
            val level = AssistantState.audioLevel.value.coerceIn(0f, 1f)
            val pulse = when (mode) {
                "live", "listening" -> level
                "paused" -> 0.25f
                "sleep" -> 0.10f
                else -> 0.5f + 0.5f * sin(t * 2f * PI.toFloat()).toFloat()
            }
            val glow = dp(9 + (4 * pulse).toInt()).toFloat()
            val r: Int
            val g: Int
            val b: Int
            when (mode) {
                "paused" -> {
                    r = 0xFF; g = 0xB0; b = 0x3A
                }
                "sleep" -> {
                    r = 0x9A; g = 0xA0; b = 0xAA
                }
                else -> {
                    r = 0x39; g = 0xD7; b = 0xFF
                }
            }
            corePaint.color = Color.argb(
                (90 + 120 * pulse).toInt().coerceIn(0, 255), r, g, b
            )
            canvas.drawCircle(cx, cy, glow, corePaint)
            corePaint.color = if (mode == "sleep") {
                Color.argb(210, 0x9A, 0xA0, 0xAA)
            } else {
                Color.argb(230, 0xFF, 0xC4, 0x4D)
            }
            canvas.drawCircle(cx, cy, dp(4).toFloat(), corePaint)

            val bars = 12
            for (i in 0 until bars) {
                val angle = (i.toFloat() / bars) * 2f * PI.toFloat()
                val inner = dp(10).toFloat()
                val len = dp(3 + (7 * pulse).toInt()).toFloat()
                barPaint.color = when (mode) {
                    "paused" -> if (i % 2 == 0) 0xFFFFC44D.toInt() else 0xFFB8741A.toInt()
                    "sleep" -> if (i % 2 == 0) 0xFF9AA0AA.toInt() else 0xFF5A626D.toInt()
                    else -> if (i % 2 == 0) 0xFF39D7FF.toInt() else 0xFFFFC44D.toInt()
                }
                val sx = cx + cos(angle) * inner
                val sy = cy + sin(angle) * inner
                val ex = cx + cos(angle) * (inner + len)
                val ey = cy + sin(angle) * (inner + len)
                canvas.drawLine(sx, sy, ex, ey, barPaint)
            }

            val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(label, dp(46).toFloat(), baseline, textPaint)
            postInvalidateOnAnimation()
        }
    }

    companion object {
        private const val TAG = "JulyAccessibility"
        private const val GMAIL_PACKAGE = "com.google.android.gm"
        private val CLEAR_RECENTS_WORDS = listOf("Clear all", "Close all", "Clear")
        private val ALARM_TIME_RE = Regex("\\b\\d{1,2}[:.]\\d{2}\\b")
        private val MUSIC_SKIP_LABELS = setOf(
            "album", "artist", "albums", "artists", "songs", "videos",
            "all", "shorts", "playlists", "channels", "filters",
            "unwatched", "watched", "recently uploaded", "live"
        )
        private val MUSIC_STOPWORDS = setOf(
            "the", "a", "an", "my", "me", "please", "play", "song", "songs",
            "track", "music", "audio", "video", "on", "in", "by", "of", "and",
            "for", "from", "this", "that"
        )
        private const val YOUTUBE_PACKAGE = "com.google.android.youtube"
        private const val YOUTUBE_MUSIC_PACKAGE = "com.google.android.apps.youtube.music"
        private const val WHATSAPP_PACKAGE = "com.whatsapp"
        private const val WHATSAPP_BUSINESS_PACKAGE = "com.whatsapp.w4b"
        private val FRONT_LENS_LABELS = listOf(
            "Switch to front camera", "Switch to front", "Front camera",
            "Flip camera", "Switch camera", "Swap camera"
        )
        private val BACK_LENS_LABELS = listOf(
            "Switch to rear camera", "Switch to back camera", "Switch to rear",
            "Switch to back", "Rear camera", "Back camera"
        )
        private val YOUTUBE_SKIP_LABELS = setOf(
            "shorts", "channels", "sponsored", "ad", "ads", "search", "filters",
            "filter", "all", "videos", "playlists", "live", "uploads", "home",
            "youtube", "refine", "sort by", "subscribe", "subscribed", "views",
            "subscribers", "people also watched", "latest", "recent", "watch later",
            "share", "save", "download", "more", "play", "pause"
        )
        private val PLAYLIST_SKIP_LABELS = setOf(
            "home", "search", "library", "playlists", "playlist", "songs", "albums",
            "artists", "folders", "downloads", "downloaded", "favorites", "favourites",
            "recent", "recently played", "play all", "shuffle", "shuffle play",
            "create playlist", "new playlist", "more", "settings", "back", "menu",
            "all", "videos", "shorts", "channels", "explore", "subscriptions"
        )
        private val PLAYLIST_COUNT_RE = Regex("\\b\\d+\\s+songs?\\b", RegexOption.IGNORE_CASE)
        private val RECORDER_SKIP_LABELS = setOf(
            "all", "add", "create", "category", "categories", "recordings",
            "my recordings", "saved", "list", "library", "search", "more options",
            "settings", "record", "voice recorder", "recorder", "pause", "stop"
        )
        private val BROWSER_PACKAGES = setOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.chrome.canary",
            "com.google.android.googlequicksearchbox",
            "org.mozilla.firefox",
            "com.microsoft.emmx",
            "com.brave.browser",
            "com.sec.android.app.sbrowser",
            "com.opera.browser",
            "com.duckduckgo.mobile.android",
            "com.android.webview"
        )
        @Volatile
        var instance: JulyAccessibilityService? = null

        /** Called on the accessibility thread when the foreground app changes. */
        @Volatile
        var onForegroundPackage: ((String?) -> Unit)? = null
    }
}

/**
 * Geometry checks for Gemini's collapsed bottom input bar versus the expanded
 * half-sheet that rises above the keyboard once the input is tapped.
 */
object GeminiExpandedInput {

    /** An expanded half-sheet's bottom stays above this fraction of screen height. */
    private const val ABOVE_KEYBOARD_BOTTOM_FRACTION = 0.72f

    /** True when a node's vertical bounds sit above the keyboard region. */
    fun isAboveKeyboard(top: Int, bottom: Int, screenHeight: Int): Boolean {
        if (screenHeight <= 0 || top < 0 || bottom <= top) return false
        return bottom <= screenHeight * ABOVE_KEYBOARD_BOTTOM_FRACTION
    }

    /**
     * True when the half-sheet container has moved up from the bottom edge
     * into the expanded position (flight log: [35,778][685,918] on 720x1600)
     * rather than hugging the bottom of the screen.
     */
    fun isLiftedHalfSheet(top: Int, bottom: Int, screenHeight: Int): Boolean {
        if (screenHeight <= 0 || top < 0 || bottom <= top) return false
        val centerY = (top + bottom) / 2f
        return centerY <= screenHeight * 0.65f ||
            bottom <= screenHeight * ABOVE_KEYBOARD_BOTTOM_FRACTION
    }
}
