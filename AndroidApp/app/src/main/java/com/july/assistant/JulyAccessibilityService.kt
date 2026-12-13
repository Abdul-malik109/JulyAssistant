package com.july.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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

    /** Clicks [node] or its nearest clickable ancestor, then falls back to a tap. */
    private fun tapNode(node: AccessibilityNodeInfo): Boolean {
        if (automationAborted()) return false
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
        if (!allowRisky && ActionPolicy.isBlockedClickTarget(target)) return false
        if (secretEntryDetected()) return false
        val root = rootInActiveWindow ?: return false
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
        if (!searchInAppBlocking(query)) return false
        // Results take a moment to render; then start actual playback rather
        // than resting on the search page.
        Thread.sleep(1500)
        return tapPlayableResultBlocking(query)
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
            val accessTexts = screenTexts(50).joinToString(" ").lowercase(Locale.US)
            val isRestricted = accessTexts.contains("restricted") ||
                accessTexts.contains("only people with access") ||
                accessTexts.contains("not shared")
            val isAlreadyPublic = !isRestricted && accessTexts.contains("anyone with the link")
            if (isAlreadyPublic) {
                val link = copyDriveLink()
                return if (!link.isNullOrBlank()) {
                    DriveShareOutcome(
                        DriveShareStatus.PUBLIC_COPIED,
                        "This file is already public; I copied the link for $label, sir.",
                        link
                    )
                } else {
                    DriveShareOutcome(
                        DriveShareStatus.OPENED_SHEET,
                        "$label is already public, sir."
                    )
                }
            }
            return DriveShareOutcome(
                DriveShareStatus.NEEDS_VISIBILITY_CHOICE,
                "This file is currently restricted, sir. Should I make it public so anyone with the link can view it, or keep it private?"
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
     * A small Aurora pill in the corner. It is an accessibility overlay, so it
     * needs no draw-over-other-apps permission and disappears completely when
     * July is idle. Tapping it asks the service to stop.
     */
    private fun updatePill(activity: String) {
        if (activity == "idle" || activity.isBlank()) {
            hidePill()
            return
        }
        val label = when (activity) {
            "listening" -> "Listening"
            "thinking" -> "Thinking"
            "speaking" -> "Speaking"
            "confirm" -> "Awaiting confirmation"
            "recorder" -> "Recorder Active"
            else -> activity.replaceFirstChar { it.uppercase() }
        }
        val view = pill ?: showPill() ?: return
        view.setMode(activity, label)
    }

    private fun showPill(): AuroraPillView? {
        val wm = getSystemService(WindowManager::class.java) ?: return null
        val view = AuroraPillView(this).apply {
            setOnClickListener {
                AssistantState.stopRequested.value =
                    AssistantState.stopRequested.value + 1
            }
        }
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

    /** Lets the user drag the pill; tap stops July; press-and-hold is push-to-talk. */
    private fun attachPillDrag(
        view: AuroraPillView,
        wm: WindowManager,
        params: WindowManager.LayoutParams
    ) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var pttHeld = false
        var holdRunnable: Runnable? = null
        fun sendAssistant(action: String) {
            runCatching {
                startService(
                    Intent(this, AssistantService::class.java)
                        .setAction(action)
                        .setPackage(packageName)
                )
            }.onFailure { Log.w(TAG, "Cannot send $action", it) }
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
                    holdRunnable?.let { mainHandler.removeCallbacks(it) }
                    // A brief tap still means "stop"; holding starts listening.
                    holdRunnable = Runnable {
                        if (!dragging) {
                            pttHeld = true
                            sendAssistant(AssistantService.ACTION_PTT_DOWN)
                        }
                    }.also { mainHandler.postDelayed(it, 220L) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && kotlin.math.hypot(dx, dy) > slop) {
                        dragging = true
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
                    when {
                        pttHeld -> {
                            pttHeld = false
                            sendAssistant(AssistantService.ACTION_PTT_UP)
                        }
                        !dragging -> v.performClick()
                        else -> AppSettings.update {
                            it.copy(pillX = params.x, pillY = params.y)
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
            AssistantState.activity.collect { updatePill(it) }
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
        private val bgColors = intArrayOf(
            0xEE10233F.toInt(), 0xEE2B6E8F.toInt(), 0xEE6C4AB6.toInt()
        )
        private var bgShader: Shader? = null
        private var label = "Listening"
        private var mode = "listening"

        init {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            isClickable = true
            contentDescription = "July status. Tap to stop."
        }

        fun setMode(mode: String, label: String) {
            val changed = this.label != label
            this.mode = mode
            this.label = label
            contentDescription = "July is $label. Tap to stop."
            if (changed) requestLayout()
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = dp(56) + textPaint.measureText(label).toInt() + dp(18)
            setMeasuredDimension(width, dp(46))
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            bgShader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(), bgColors, null, Shader.TileMode.CLAMP
            )
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val radius = h / 2f

            bgPaint.shader = bgShader
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, bgPaint)
            bgPaint.shader = null

            val cx = dp(28).toFloat()
            val cy = h / 2f
            val t = ((System.nanoTime() - startNs) / 1_000_000_000f) % 100f
            val level = AssistantState.audioLevel.value.coerceIn(0f, 1f)
            val pulse = when (mode) {
                "listening" -> level
                else -> 0.5f + 0.5f * sin(t * 2f * PI.toFloat()).toFloat()
            }
            val glow = dp(9 + (4 * pulse).toInt()).toFloat()
            corePaint.color = Color.argb(
                (90 + 120 * pulse).toInt().coerceIn(0, 255), 0x39, 0xD7, 0xFF
            )
            canvas.drawCircle(cx, cy, glow, corePaint)
            corePaint.color = Color.argb(230, 0xFF, 0xC4, 0x4D)
            canvas.drawCircle(cx, cy, dp(4).toFloat(), corePaint)

            val bars = 12
            for (i in 0 until bars) {
                val angle = (i.toFloat() / bars) * 2f * PI.toFloat()
                val inner = dp(10).toFloat()
                val len = dp(3 + (7 * pulse).toInt()).toFloat()
                barPaint.color = if (i % 2 == 0) 0xFF39D7FF.toInt() else 0xFFFFC44D.toInt()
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
