package com.july.assistant

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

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

    fun waitForPackage(pkg: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (currentPackage() == pkg) return true
            Thread.sleep(150)
        }
        return false
    }

    fun waitForEditable(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            if (root != null && (focusedEditable(root) != null || findLastEditable(root) != null)) {
                return true
            }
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

    fun clickOnTextScrolling(
        target: String,
        maxScrolls: Int = 2,
        allowRisky: Boolean = false,
        onResult: (Boolean) -> Unit = {}
    ) {
        Thread {
            var found = false
            for (i in 0..maxScrolls) {
                if (clickOnText(target, allowRisky)) {
                    found = true
                    break
                }
                val root = rootInActiveWindow ?: break
                val list = findScrollable(root) ?: break
                if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break
                Thread.sleep(700)
            }
            if (!found) found = searchAndClick(target, allowRisky)
            Handler(Looper.getMainLooper()).post { onResult(found) }
        }.start()
    }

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

    /** Waits until the target app's window is actually on screen, then clicks. */
    fun clickOnTextAfterApp(
        pkg: String,
        target: String,
        timeoutMs: Long = 8000,
        allowRisky: Boolean = false,
        onResult: (Boolean) -> Unit = {}
    ) {
        Thread {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (currentPackage() == pkg) break
                Thread.sleep(200)
            }
            clickOnTextScrolling(target, allowRisky = allowRisky) { onResult(it) }
        }.start()
    }

    /** Click a button that has no text, e.g. the call screen's Answer/Decline. */
    fun clickOnDescriptionScrolling(keyword: String, tries: Int = 6, onResult: (Boolean) -> Unit = {}) {
        Thread {
            val ok = clickDescriptionBlocking(keyword, tries)
            Handler(Looper.getMainLooper()).post { onResult(ok) }
        }.start()
    }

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
            val root = rootInActiveWindow
            if (root != null) {
                val node = findNodeByViewId(root, "send")
                    ?: findNodeByDescription(root, "Send")
                    ?: findNodeByText(root, "Send")
                if (node != null) {
                    var n: AccessibilityNodeInfo? = node
                    while (n != null) {
                        if (n.isClickable) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        n = n.parent
                    }
                }
            }
            Thread.sleep(400)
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
        val root = rootInActiveWindow
        if (root == null) {
            Log.e(TAG, "Root window is null. Is the screen locked?")
            return false
        }

        Log.d(TAG, "Searching for '$targetText' in app: ${root.packageName}")
        val node = findNodeByText(root, targetText) ?: return false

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
        val pkg = root.packageName?.toString()
        val focused = focusedEditable(root)
        val decision = ActionPolicy.classifyType(
            pkg,
            focused?.let { isPasswordNode(it) } == true,
            screenTexts()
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
     * Used by the already-confirmed WhatsApp flow. It still refuses password
     * fields, but skips the "screen mentions money" check because a normal chat
     * may legitimately contain those words.
     */
    fun typeTextForced(text: String): Pair<Boolean, String> {
        val root = rootInActiveWindow ?: return false to "I cannot see the screen right now."
        val node = focusedEditable(root) ?: findLastEditable(root)
            ?: return false to "I could not find a text field on this screen."
        if (isPasswordNode(node)) return false to "I will not type into password fields."
        val ok = setText(node, text)
        return if (ok) true to "Typed." else false to "The text field refused the text."
    }

    fun typeText(text: String): Boolean = typeTextSafe(text).first

    fun isFocusedPasswordField(): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = focusedEditable(root) ?: return false
        return isPasswordNode(node)
    }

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
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectClickableTexts(root, candidates)
        val target = candidates.getOrNull(n - 1) ?: return false
        val text = target.text?.toString() ?: ""
        if (!allowRisky && ActionPolicy.isBlockedClickTarget(text)) return false
        var node: AccessibilityNodeInfo? = target
        while (node != null) {
            if (node.isClickable) return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            node = node.parent
        }
        return false
    }

    private fun collectClickableTexts(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        val t = node.text?.toString() ?: ""
        if (t.length in 15..160 && node.isVisibleToUser) out.add(node)
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            collectClickableTexts(c, out)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AssistantState.accessibilityConnected.value = true
        Log.d(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        AssistantState.accessibilityConnected.value = false
        super.onDestroy()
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
