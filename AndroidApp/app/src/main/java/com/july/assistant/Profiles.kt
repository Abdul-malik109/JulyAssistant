package com.july.assistant

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Local, encrypted address book of the user's own details.
 *
 * Values here are NEVER sent to an LLM. The brain only ever receives the profile
 * *labels* ("Meera", "Office") so it can choose which profile to use. July fills
 * the real name/phone/email/address from this store on the device.
 */
data class Profile(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val name: String = "",
    val phone: String = "",
    val email: String = "",
    val address: String = "",
    val extras: Map<String, String> = emptyMap()
) {
    fun isEmpty(): Boolean =
        name.isBlank() && phone.isBlank() && email.isBlank() && address.isBlank() &&
            extras.values.all { it.isBlank() }

    /** Every non-empty value with a human label, for form matching. */
    fun fields(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        if (name.isNotBlank()) out += "name" to name
        if (phone.isNotBlank()) out += "phone" to phone
        if (email.isNotBlank()) out += "email" to email
        if (address.isNotBlank()) out += "address" to address
        extras.forEach { (k, v) -> if (v.isNotBlank()) out += k to v }
        return out
    }

    fun valueFor(key: String): String? {
        val k = key.lowercase(Locale.US)
        // Custom fields win, so "Company name" is not answered with the personal
        // name and "Office address" is not answered with the home address.
        extras.entries.firstOrNull {
            val field = it.key.lowercase(Locale.US)
            field.isNotBlank() && (field == k || k.contains(field) || field.contains(k))
        }?.let { return it.value.takeIf { v -> v.isNotBlank() } }

        if (k.contains("company") || k.contains("organisation") || k.contains("organization") ||
            k.contains("college") || k.contains("school")
        ) {
            return null
        }
        return when {
            k.contains("mail") -> email.takeIf { it.isNotBlank() }
            k.contains("phone") || k.contains("mobile") || k.contains("contact") ||
                k.contains("number") -> phone.takeIf { it.isNotBlank() }
            k.contains("address") || k.contains("place") || k.contains("city") ->
                address.takeIf { it.isNotBlank() }
            k.contains("name") -> name.takeIf { it.isNotBlank() }
            else -> null
        }
    }
}

object Profiles {

    private const val TAG = "JulyProfiles"
    private const val FILE = "july_profiles"
    private const val KEY = "profiles"
    private const val ALIAS = "july_profiles_key"

    private val _state = MutableStateFlow<List<Profile>>(emptyList())
    val state: StateFlow<List<Profile>> = _state

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        _state.value = load()
    }

    fun all(): List<Profile> {
        if (_state.value.isEmpty() && prefs != null) {
            val loaded = load()
            if (loaded.isNotEmpty()) _state.value = loaded
        }
        return _state.value
    }

    fun labels(): List<String> = all().map { it.label }.filter { it.isNotBlank() }

    fun save(profile: Profile): Profile {
        val clean = profile.copy(label = profile.label.trim().ifBlank { "Profile" })
        val next = all().toMutableList()
        val index = next.indexOfFirst { it.id == clean.id }
        if (index >= 0) next[index] = clean else next += clean
        _state.value = next
        persist(next)
        return clean
    }

    fun delete(id: String) {
        val next = all().filterNot { it.id == id }
        _state.value = next
        persist(next)
    }

    /** Resolves a spoken label ("use Meera", "the office one"). */
    fun find(spoken: String): List<Profile> {
        val text = spoken.trim()
        if (text.isEmpty()) return emptyList()
        return all()
            .map { p ->
                val best = listOf(p.label, p.name)
                    .filter { it.isNotBlank() }
                    .maxOfOrNull { Names.score(it, text) } ?: 0.0
                p to best
            }
            .filter { it.second >= Names.MATCH_THRESHOLD }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    /** The field value July would use, or null when this profile has nothing. */
    fun valueForField(profile: Profile, label: String): String? = profile.valueFor(label)

    private fun persist(list: List<Profile>) {
        val store = prefs ?: return
        runCatching {
            val arr = JSONArray()
            list.forEach { p ->
                val extras = JSONObject()
                p.extras.forEach { (k, v) -> extras.put(k, v) }
                arr.put(
                    JSONObject()
                        .put("id", p.id)
                        .put("label", p.label)
                        .put("name", p.name)
                        .put("phone", p.phone)
                        .put("email", p.email)
                        .put("address", p.address)
                        .put("extras", extras)
                )
            }
            val payload = SecretBox.encrypt(ALIAS, arr.toString())
            store.edit().putString(KEY, payload).apply()
        }.onFailure { Log.w(TAG, "Could not save profiles", it) }
    }

    private fun load(): List<Profile> {
        val store = prefs ?: return emptyList()
        val payload = store.getString(KEY, "") ?: ""
        if (payload.isEmpty()) return emptyList()
        return runCatching {
            val arr = JSONArray(SecretBox.decrypt(ALIAS, payload))
            val out = mutableListOf<Profile>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val extrasObj = o.optJSONObject("extras") ?: JSONObject()
                val extras = LinkedHashMap<String, String>()
                extrasObj.keys().forEach { k -> extras[k] = extrasObj.optString(k) }
                out += Profile(
                    id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                    label = o.optString("label"),
                    name = o.optString("name"),
                    phone = o.optString("phone"),
                    email = o.optString("email"),
                    address = o.optString("address"),
                    extras = extras
                )
            }
            out
        }.onFailure { Log.w(TAG, "Could not read profiles", it) }.getOrDefault(emptyList())
    }
}
