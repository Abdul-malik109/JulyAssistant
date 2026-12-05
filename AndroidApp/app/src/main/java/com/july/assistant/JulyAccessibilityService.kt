package com.july.assistant

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Hands and eyes for July.
 *
 * The service is deliberately conservative: it refuses password/credential
 * fields, refuses taps on payment labels, and refuses to type into an app that
 * ActionPolicy considers sensitive. AssistantService also checks the policy
 * before calling in here, so there are two independent layers.
 */
class JulyAccessibilityService : AccessibilityService() {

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
        for (i in 0..maxScrolls) {
            if (clickOnText(target, allowRisky)) return true
            val root = rootInActiveWindow ?: return false
            val list = findScrollable(root) ?: return false
            if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return false
            Thread.sleep(500)
        }
        return false
    }

    /** Click a button that has no text, e.g. the call screen's Answer/Decline. */
    fun clickDescriptionBlocking(keyword: String, tries: Int = 6): Boolean {
        for (i in 0 until tries) {
            val root = rootInActiveWindow
            if (root != null) {
                val node = findNodeByDescription(root, keyword) ?: findNodeByText(root, keyword)
                if (node != null) {
                    var n: AccessibilityNodeInfo? = node
                    while (n != null) {
                        if (n.isClickable) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        n = n.parent
                    }
                }
            }
            Thread.sleep(500)
        }
        return false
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
        return findNodeByViewId(root, "send")
            ?: findNodeByDescription(root, "Send")
            ?: findNodeByText(root, "Send")
    }

    private fun clickSendButtonOnce(): Boolean {
        val node = findSendButton(rootInActiveWindow) ?: return false
        var n: AccessibilityNodeInfo? = node
        while (n != null) {
            if (n.isClickable) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n = n.parent
        }
        return false
    }

    private fun findNodeByViewId(node: AccessibilityNodeInfo, contains: String): AccessibilityNodeInfo? {
        val id = node.viewIdResourceName ?: ""
        if (id.contains(contains, ignoreCase = true) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByViewId(child, contains)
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

        Log.d(TAG, "Searching for '$targetText' in app: ${root.packageName}")
        val node = findBestNode(root, targetText) ?: return false

        var clickableNode: AccessibilityNodeInfo? = node
        while (clickableNode != null) {
            val className = clickableNode.className?.toString() ?: ""
            if (clickableNode.isClickable) {
                // Never click an ImageView (profile picture). Climb to the chat row.
                if (className.contains("ImageView")) {
                    clickableNode = clickableNode.parent
                    continue
                }
                val success = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Log.d(TAG, "Clicked '$targetText'. Success: $success")
                return success
            }
            clickableNode = clickableNode.parent
        }
        Log.e(TAG, "Found '$targetText', but it cannot be clicked.")
        return false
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
        if (decision.risk == Risk.BLOCK) return false to decision.reason

        val node = focused ?: findLastEditable(root)
            ?: return false to "I could not find a text field on this screen."
        if (isPasswordNode(node)) {
            return false to "I will not type into password, PIN or OTP fields."
        }
        val ok = setText(node, text)
        return if (ok) true to "Typed." else false to "The text field refused the text."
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
        if (node.isEditable) return node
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

    // ------------------------------------------------------------------ global actions

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun scrollDown(): Boolean {
        val root = rootInActiveWindow ?: return false
        val list = findScrollable(root) ?: return false
        return list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
    }

    // ------------------------------------------------------------------ search result helpers

    fun clickNthResult(n: Int, allowRisky: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false
        val raw = mutableListOf<Pair<AccessibilityNodeInfo, Int>>()
        collectResultRows(root, raw)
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
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /**
     * A "result" is a text row in the page body, not the toolbar/tab bar. The
     * nearest clickable container is the link, so rows sharing one container
     * (title + snippet) collapse into a single result.
     */
    private fun collectResultRows(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<AccessibilityNodeInfo, Int>>
    ) {
        if (!node.isVisibleToUser) return
        val t = node.text?.toString()?.trim().orEmpty()
        if (t.length in 12..200 && !t.startsWith("http", ignoreCase = true)) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.top > 140 && r.width() > 0 && r.height() > 0) {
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
            collectResultRows(c, out)
        }
    }

    // ------------------------------------------------------------------ status pill

    private val pillScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pillJob: Job? = null
    private var pill: TextView? = null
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
            else -> activity.replaceFirstChar { it.uppercase() }
        }
        val view = pill ?: showPill() ?: return
        view.text = "●  $label"
        view.contentDescription = "July is $label. Tap to stop."
    }

    private fun showPill(): TextView? {
        val wm = getSystemService(WindowManager::class.java) ?: return null
        val view = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            val padH = dp(18)
            val padV = dp(9)
            setPadding(padH, padV, padH, padV)
            elevation = dp(8).toFloat()
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF10233F.toInt(), 0xFF2B6E8F.toInt(), 0xFF6C4AB6.toInt())
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0x66FFFFFF)
            }
            setOnClickListener {
                AssistantState.stopRequested.value =
                    AssistantState.stopRequested.value + 1
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(120)
        }
        return runCatching {
            wm.addView(view, params)
            pill = view
            pillParams = params
            view
        }.onFailure { Log.w(TAG, "Cannot show status pill", it) }.getOrNull()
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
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

    companion object {
        private const val TAG = "JulyAccessibility"
        @Volatile
        var instance: JulyAccessibilityService? = null
    }
}
