package com.july.assistant

import android.os.Handler
import android.os.Looper
import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class JulyAccessibilityService : AccessibilityService() {

    fun clickOnTextScrolling(target: String, maxScrolls: Int = 12, onResult: (Boolean) -> Unit = {}) {
        Thread {
            var found = false
            for (i in 0..maxScrolls) {
                if (clickOnText(target)) { found = true; break }
                val root = rootInActiveWindow ?: break
                val list = findScrollable(root) ?: break
                if (!list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) break
                Thread.sleep(700)   // let the list settle
            }
            Handler(Looper.getMainLooper()).post { onResult(found) }
        }.start()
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
                val r = android.graphics.Rect()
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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d("JulyAccessibility", "Accessibility Service Connected!")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun clickOnText(targetText: String): Boolean {
        val root = rootInActiveWindow
        if (root == null) {
            Log.e("JulyAccessibility", "Root window is null. Is the screen locked?")
            return false
        }

        Log.d("JulyAccessibility", "Searching for '$targetText' in app: ${root.packageName}")

        val node = findNodeByText(root, targetText)

        if (node == null) {
            Log.e("JulyAccessibility", "Could not find '$targetText'.")
            return false
        }

        var clickableNode: AccessibilityNodeInfo? = node
        while (clickableNode != null) {
            val className = clickableNode.className?.toString() ?: ""

            if (clickableNode.isClickable) {
                // 🔑 FIX: Never click an ImageView (Profile Picture). Skip it and go to the parent!
                if (className.contains("ImageView")) {
                    Log.d("JulyAccessibility", "Skipping ImageView (Profile Pic). Going to parent chat row.")
                    clickableNode = clickableNode.parent
                    continue
                }

                Log.d("JulyAccessibility", "Clicking node. Class: $className, Text: ${clickableNode.text}")
                val success = clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                Log.d("JulyAccessibility", "Clicked '$targetText'. Success: $success")
                return success
            }
            clickableNode = clickableNode.parent
        }

        Log.e("JulyAccessibility", "Found '$targetText', but it cannot be clicked.")
        return false
    }

    // 🔑 FIX: Prioritize actual text over contentDescription to avoid matching the profile picture's label
    private fun findNodeByText(node: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
        val nodeText = node.text?.toString() ?: ""

        if (nodeText.contains(target, ignoreCase = true)) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeByText(child, target)
            if (found != null) return found
        }

        return null
    }

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val editTextNode = findEditText(root)

        if (editTextNode != null) {
            val arguments = android.os.Bundle()
            arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            editTextNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            Log.d("JulyAccessibility", "Typed text: $text")
            return true
        }
        Log.e("JulyAccessibility", "No text box found to type in.")
        return false
    }

    private fun findEditText(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findEditText(child)
            if (result != null) return result
        }
        return null
    }

    companion object {
        var instance: JulyAccessibilityService? = null
    }
}