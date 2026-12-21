package com.july.assistant.ui

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.july.assistant.MyPeople
import com.july.assistant.Profile
import com.july.assistant.Profiles
import com.july.assistant.ui.theme.ObsidianTint
import com.july.assistant.ui.theme.Sage
import com.july.assistant.ui.theme.TextMuted
import com.july.assistant.ui.theme.TextPrimary
import java.util.Locale

@Composable
fun PeopleScreen(modifier: Modifier = Modifier) {
    val profiles by Profiles.state.collectAsState()
    var friends by remember { mutableStateOf(MyPeople.entries()) }
    var editingFriend by remember { mutableStateOf<MyPeople.Entry?>(null) }
    var editingIndex by remember { mutableStateOf(-1) }
    var showFriendEditor by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Profile?>(null) }
    var showEditor by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            ScreenHeader(
                eyebrow = "People",
                title = "Who July knows",
                subtitle = "Nicknames find contacts for calls and WhatsApp. Emails let Gmail " +
                    "write the address for you."
            )
        }

        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Friends & Aliases",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                Text(
                    "Say the nickname; July looks up the exact saved contact.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted
                )
                if (friends.isEmpty()) {
                    Text(
                        "No friends saved yet. Add one so July understands how you say the name.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                }
                friends.forEachIndexed { index, entry ->
                    if (index > 0) SoftDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                entry.contactName,
                                style = MaterialTheme.typography.bodyLarge,
                                color = TextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (entry.aliases.isNotEmpty()) {
                                Text(
                                    "Say: " + entry.aliases.joinToString(" / "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextMuted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (!entry.email.isNullOrBlank()) {
                                Text(
                                    entry.email,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        GlassButton(
                            text = "Edit",
                            onClick = {
                                editingFriend = entry
                                editingIndex = index
                                showFriendEditor = true
                            },
                            primary = false
                        )
                        GlassButton(
                            text = "Delete",
                            onClick = {
                                val next = friends.toMutableList().apply { removeAt(index) }
                                friends = next
                                MyPeople.saveEntries(next)
                            },
                            primary = false,
                            danger = true
                        )
                    }
                }
                GlassButton(
                    text = "Add Friend / Alias",
                    onClick = {
                        editingFriend = null
                        editingIndex = -1
                        showFriendEditor = true
                    }
                )
            }
        }

        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LineIcon(JulyIcon.Lock, tint = Sage, modifier = Modifier.size(17.dp))
                    Text(
                        "Profiles",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                }
                Text(
                    "Encrypted on this phone. July never sends these values to any AI.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted
                )
                if (profiles.isEmpty()) {
                    Text(
                        "No profiles yet. Add one for the name, phone, email and address you " +
                            "use in forms.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                }
                profiles.forEachIndexed { index, profile ->
                    if (index > 0) SoftDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                profile.label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = TextPrimary,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                listOf(profile.name, profile.phone, profile.email, profile.address)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" · ")
                                    .ifBlank { "No values yet" },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (profile.extras.isNotEmpty()) {
                                Text(
                                    profile.extras.entries.joinToString(" · ") {
                                        "${it.key}: ${it.value}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        GlassButton(
                            text = "Edit",
                            onClick = {
                                editing = profile
                                showEditor = true
                            },
                            primary = false
                        )
                        GlassButton(
                            text = "Delete",
                            onClick = { Profiles.delete(profile.id) },
                            primary = false,
                            danger = true
                        )
                    }
                }
                GlassButton(
                    text = "Add profile",
                    onClick = {
                        editing = null
                        showEditor = true
                    }
                )
            }
        }

        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "How July resolves a name",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                ResolutionBullet {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = TextPrimary)) {
                        append("Clear match: ")
                    }
                    append("Says ")
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = Sage)) {
                        append("\"Arun\"")
                    }
                    append(" and proceeds.")
                }
                ResolutionBullet {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = TextPrimary)) {
                        append("Multiple matches: ")
                    }
                    append("Asks ")
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic, color = Sage)) {
                        append("\"Arun or Arjun?\"")
                    }
                    append(" and waits.")
                }
                ResolutionBullet {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold, color = TextPrimary)) {
                        append("Spelled out: ")
                    }
                    append("You spell ")
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = TextPrimary)) {
                        append("P-R-I-Y-A")
                    }
                    append(" → July joins the letters and confirms.")
                }
            }
        }
    }

    if (showFriendEditor) {
        FriendEditorDialog(
            initial = editingFriend,
            onDismiss = { showFriendEditor = false },
            onSave = { entry ->
                val next = friends.toMutableList()
                if (editingIndex in next.indices) next[editingIndex] = entry
                else next.add(entry)
                friends = next
                MyPeople.saveEntries(next)
                showFriendEditor = false
            }
        )
    }

    if (showEditor) {
        ProfileEditorDialog(
            initial = editing,
            onDismiss = { showEditor = false },
            onSave = {
                Profiles.save(it)
                showEditor = false
            }
        )
    }
}

@Composable
private fun ResolutionBullet(content: AnnotatedString.Builder.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
        verticalAlignment = Alignment.Top
    ) {
        LineIcon(
            JulyIcon.Check,
            tint = Sage,
            modifier = Modifier
                .padding(top = 3.dp)
                .size(14.dp)
        )
        Text(
            buildAnnotatedString(content),
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted
        )
    }
}

@Composable
private fun FriendEditorDialog(
    initial: MyPeople.Entry?,
    onDismiss: () -> Unit,
    onSave: (MyPeople.Entry) -> Unit
) {
    val context = LocalContext.current
    var aliases by remember {
        mutableStateOf(initial?.aliases?.joinToString(" / ").orEmpty())
    }
    var contactName by remember { mutableStateOf(initial?.contactName.orEmpty()) }
    var email by remember { mutableStateOf(initial?.email.orEmpty()) }
    val pickContact = rememberLauncherForActivityResult(
        ActivityResultContracts.PickContact()
    ) { uri: Uri? ->
        displayNameFromContactUri(context, uri)?.let { contactName = it }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsidianTint,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                if (initial == null) "Add Friend / Alias" else "Edit friend",
                color = TextPrimary
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = aliases,
                    onValueChange = { aliases = it },
                    label = { Text("Spoken Nicknames") },
                    placeholder = { Text("e.g. arun / arun kumar") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = contactName,
                    onValueChange = { contactName = it },
                    label = { Text("Exact Contact Name (for Calls & WhatsApp)") },
                    placeholder = { Text("e.g. Arun") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                GlassButton(
                    text = "Pick from contacts",
                    onClick = { pickContact.launch(null) },
                    primary = false,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Email Address (optional, for Gmail)") },
                    placeholder = { Text("e.g. arun@example.com") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Aliases can be separated by / or commas. July resolves the number " +
                        "from your phone's contacts; no number is stored here.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted
                )
            }
        },
        confirmButton = {
            GlassButton(
                text = "Save",
                onClick = {
                    val name = contactName.trim()
                    if (name.isEmpty()) return@GlassButton
                    val list = aliases.split('/', ',', ';')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinctBy { it.lowercase(Locale.US) }
                    onSave(
                        MyPeople.Entry(
                            contactName = name,
                            aliases = list,
                            email = email.trim().takeIf { it.contains('@') }
                        )
                    )
                }
            )
        },
        dismissButton = {
            GlassButton(
                text = "Cancel",
                onClick = onDismiss,
                primary = false
            )
        }
    )
}

@Composable
private fun ProfileEditorDialog(
    initial: Profile?,
    onDismiss: () -> Unit,
    onSave: (Profile) -> Unit
) {
    var label by remember { mutableStateOf(initial?.label ?: "") }
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var phone by remember { mutableStateOf(initial?.phone ?: "") }
    var email by remember { mutableStateOf(initial?.email ?: "") }
    var address by remember { mutableStateOf(initial?.address ?: "") }
    var extras by remember {
        mutableStateOf(
            initial?.extras?.entries?.joinToString("\n") { "${it.key}=${it.value}" } ?: ""
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsidianTint,
        shape = RoundedCornerShape(24.dp),
        title = {
            Text(
                if (initial == null) "New profile" else "Edit profile",
                color = TextPrimary
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Profile name (e.g. Meera, Office)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Full name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = phone,
                    onValueChange = { phone = it },
                    label = { Text("Phone") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Email") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it },
                    label = { Text("Address") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = extras,
                    onValueChange = { extras = it },
                    label = { Text("Extra fields (one per line: key=value)") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Stored encrypted with the Android Keystore. Never sent to an AI.",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted
                )
            }
        },
        confirmButton = {
            GlassButton(
                text = "Save",
                onClick = {
                    val map = LinkedHashMap<String, String>()
                    extras.lines().forEach { line ->
                        val parts = line.split('=', limit = 2)
                        if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                            map[parts[0].trim()] = parts[1].trim()
                        }
                    }
                    onSave(
                        (initial ?: Profile(label = label)).copy(
                            label = label.trim().ifBlank { "Profile" },
                            name = name.trim(),
                            phone = phone.trim(),
                            email = email.trim(),
                            address = address.trim(),
                            extras = map
                        )
                    )
                }
            )
        },
        dismissButton = {
            GlassButton(
                text = "Cancel",
                onClick = onDismiss,
                primary = false
            )
        }
    )
}

/** Reads the display name from a contact-picker result without storing anything. */
private fun displayNameFromContactUri(context: Context, uri: Uri?): String? {
    if (uri == null) return null
    return runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(ContactsContract.Contacts.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.trim() else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }
}
