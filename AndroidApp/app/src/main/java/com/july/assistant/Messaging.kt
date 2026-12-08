package com.july.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telephony.SmsManager
import java.util.Locale

/**
 * Messaging adapters.
 *
 * Deep links are tried first (fast, reliable, and they land in the right chat),
 * then the service falls back to driving the app's own UI through Accessibility.
 * Adding a new app means adding one entry here and one adapter below.
 */
object Messaging {

    enum class Kind { WHATSAPP, SMS, TELEGRAM, INSTAGRAM, SIGNAL, MESSENGER, GENERIC }

    data class App(val spoken: String, val label: String, val pkg: String, val kind: Kind)

    private val KNOWN = listOf(
        App("whatsapp", "WhatsApp", "com.whatsapp", Kind.WHATSAPP),
        App("sms", "Messages", "com.google.android.apps.messaging", Kind.SMS),
        App("messages", "Messages", "com.google.android.apps.messaging", Kind.SMS),
        App("text", "Messages", "com.google.android.apps.messaging", Kind.SMS),
        App("telegram", "Telegram", "org.telegram.messenger", Kind.TELEGRAM),
        App("instagram", "Instagram", "com.instagram.android", Kind.INSTAGRAM),
        App("insta", "Instagram", "com.instagram.android", Kind.INSTAGRAM),
        App("signal", "Signal", "org.thoughtcrime.securesms", Kind.SIGNAL),
        App("messenger", "Messenger", "com.facebook.orca", Kind.MESSENGER)
    )

    /** Finds a messaging app by spoken name, including installed apps. */
    fun resolve(context: Context, spoken: String): App? {
        val key = spoken.trim().lowercase(Locale.US)
        if (key.isEmpty()) return null
        KNOWN.firstOrNull { key == it.spoken }?.let { if (installed(context, it.pkg)) return it }
        KNOWN.firstOrNull { key.contains(it.spoken) || it.spoken.contains(key) }?.let {
            if (installed(context, it.pkg)) return it
        }
        // Any other installed app whose name matches (Snapchat, Hike, ShareChat…).
        val pm = context.packageManager
        val match = runCatching {
            pm.getInstalledApplications(0).firstOrNull { info ->
                val label = pm.getApplicationLabel(info).toString().lowercase(Locale.US)
                label == key || (key.length >= 4 && label.contains(key))
            }
        }.getOrNull() ?: return null
        return App(key, pm.getApplicationLabel(match).toString(), match.packageName, Kind.GENERIC)
    }

    fun installed(context: Context, pkg: String): Boolean = runCatching {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    fun packageFor(context: Context, spokenApp: String): String? {
        val resolved = resolve(context, spokenApp)
        if (resolved != null) return resolved.pkg
        return when (spokenApp.trim().lowercase(Locale.US)) {
            "whatsapp" -> "com.whatsapp"
            "sms", "message", "messages", "text" -> null
            "instagram", "insta" -> "com.instagram.android"
            "telegram" -> "org.telegram.messenger"
            "snapchat" -> "com.snapchat.android"
            else -> null
        }
    }

    /**
     * Opens a WhatsApp chat directly from a normalised phone number.
     *
     * This is deliberately a phone-number deep link rather than a name search:
     * the contact is resolved locally first, so July never scrolls or searches
     * WhatsApp's chat list and can never tap the wrong person.
     */
    fun openWhatsAppChat(
        context: Context,
        number: String,
        message: String = ""
    ): Boolean {
        val digits = ContactsHelper.normalizeNumber(number)
        if (digits.length < 7) return false
        val base = "https://api.whatsapp.com/send?phone=$digits"
        val url = if (message.isBlank()) base else base + "&text=" + Uri.encode(message)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        for (pkg in WHATSAPP_PACKAGES) {
            if (!installed(context, pkg)) continue
            if (launch(context, Intent(intent).setPackage(pkg))) return true
        }
        return false
    }

    private val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")

    /**
     * Tries a direct deep link. Returns true when the app accepted it, so the
     * caller does not need to drive the UI.
     */
    fun openChat(
        context: Context,
        app: App,
        number: String,
        message: String
    ): Boolean {
        if (number.isBlank()) return false
        val digits = ContactsHelper.normalizeNumber(number)
        if (digits.length < 6) return false
        return when (app.kind) {
            Kind.WHATSAPP -> openWhatsAppChat(context, digits, message)
            Kind.SMS -> sendSms(context, digits, message)
            Kind.TELEGRAM -> launch(
                context,
                Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/+$digits"))
                    .setPackage("org.telegram.messenger")
            )
            else -> false
        }
    }

    private fun sendSms(context: Context, number: String, message: String): Boolean {
        val permission = android.Manifest.permission.SEND_SMS
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(context, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        return runCatching {
            val manager = context.getSystemService(SmsManager::class.java)
            val parts = manager.divideMessage(message)
            if (parts.size > 1) {
                manager.sendMultipartTextMessage(number, null, parts, null, null)
            } else {
                manager.sendTextMessage(number, null, message, null, null)
            }
            true
        }.getOrDefault(false)
    }

    private fun launch(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
}
