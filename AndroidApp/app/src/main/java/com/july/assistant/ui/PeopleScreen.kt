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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.july.assistant.MyPeople
import com.july.assistant.Profile
import com.july.assistant.Profiles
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
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 28.dp),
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
            SectionCard(
                title = "Friends & nicknames",
                subtitle = "Say the nickname; July looks up the exact saved contact."
            ) {
                if (friends.isEmpty()) {
                    Text(
                        "No friends saved yet. Add one so July understands how you say " +
                            "the name.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                friends.forEachIndexed { index, entry ->
                    if (index > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                entry.contactName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (entry.aliases.isNotEmpty()) {
                                Text(
                                    "Say: " + entry.aliases.joinToString(" / "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (!entry.email.isNullOrBlank()) {
                                Text(
                                    entry.email,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        Row(Modifier.padding(start = 8.dp)) {
                            TextButton(onClick = {
                                editingFriend = entry
                                editingIndex = index
                                showFriendEditor = true
                            }) { Text("Edit") }
                            TextButton(onClick = {
                                val next = friends.toMutableList().apply { removeAt(index) }
                                friends = next
                                MyPeople.saveEntries(next)
                            }) { Text("Delete") }
                        }
                    }
                }
                Button(
                    onClick = {
                        editingFriend = null
                        editingIndex = -1
                        showFriendEditor = true
                    },
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Add Friend / Alias") }
            }
        }

        item {
            SectionCard(
                title = "Profiles",
                subtitle = "Encrypted on this phone. July never sends these values to any AI."
            ) {
                if (profiles.isEmpty()) {
                    Text(
                        "No profiles yet. Add one for the name, phone, email and address you " +
                            "use in forms.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                profiles.forEach { profile ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                profile.label,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                listOf(profile.name, profile.phone, profile.email, profile.address)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" • ")
                                    .ifBlank { "No values yet" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (profile.extras.isNotEmpty()) {
                                Text(
                                    profile.extras.entries.joinToString(" • ") { "${it.key}: ${it.value}" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        Row(Modifier.padding(start = 8.dp)) {
                            TextButton(onClick = {
                                editing = profile
                                showEditor = true
                            }) { Text("Edit") }
                            TextButton(onClick = { Profiles.delete(profile.id) }) { Text("Delete") }
                        }
                    }
                }
                Button(
                    onClick = {
                        editing = null
                        showEditor = true
                    },
                    shape = RoundedCornerShape(16.dp)
                ) { Text("Add profile") }
            }
        }

        item {
            SectionCard(
                title = "How July resolves a name",
                subtitle = "July never guesses between two people."
            ) {
                listOf(
                    "Friend nicknames are checked first, then Android Contacts.",
                    "One clear match → announces and proceeds.",
                    "Several matches → asks \"which one?\" with the names.",
                    "You spell K R I S H N A → July joins the letters and confirms.",
                    "No match → tells you instead of dialling a stranger."
                ).forEach {
                    Text("•  $it", style = MaterialTheme.typography.bodySmall)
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
        title = { Text(if (initial == null) "Add Friend / Alias" else "Edit friend") },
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
                    placeholder = { Text("e.g. kissah / krishna") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = contactName,
                    onValueChange = { contactName = it },
                    label = { Text("Exact Contact Name (for Calls & WhatsApp)") },
                    placeholder = { Text("e.g. Krishna") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = { pickContact.launch(null) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Pick from contacts") }
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Email Address (optional, for Gmail)") },
                    placeholder = { Text("e.g. hiridikadersh@gmail.com") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Aliases can be separated by / or commas. July resolves the number " +
                        "from your phone's contacts; no number is stored here.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val name = contactName.trim()
                    if (name.isEmpty()) return@Button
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
            ) { Text("Save") }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text("Cancel") }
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
        title = { Text(if (initial == null) "New profile" else "Edit profile") },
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
                    label = { Text("Profile name (e.g. Drew, Office)") },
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
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(onClick = {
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
            }) { Text("Save") }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text("Cancel") }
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
