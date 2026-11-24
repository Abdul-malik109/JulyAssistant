package com.july.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

object ContactsHelper {

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Resolves a spoken name or a raw phone number to a dialable number.
     * Returns null when there is no permission or no match.
     */
    fun lookup(context: Context, nameOrNumber: String): String? {
        val query = nameOrNumber.trim()
        if (query.isEmpty()) return null

        val digits = query.filter { it.isDigit() }
        val looksLikeNumber = digits.length >= 6 &&
            query.count { it.isDigit() } >= query.length - 3
        if (looksLikeNumber) {
            return query.replace(Regex("[^+0-9]"), "")
        }

        if (!hasPermission(context)) return null

        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection =
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR " +
                "${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        val args = arrayOf("%$query%", "%$digits%")

        return context.contentResolver.query(uri, projection, selection, args, null)?.use { c ->
            var fallback: String? = null
            while (c.moveToNext()) {
                val name = c.getString(0) ?: ""
                val number = c.getString(1) ?: continue
                val clean = number.replace(Regex("[^+0-9]"), "")
                if (name.equals(query, ignoreCase = true)) return clean
                if (fallback == null) fallback = clean
            }
            fallback
        }
    }
}
