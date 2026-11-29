package com.july.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.july.assistant.MyPeople
import com.july.assistant.Profile
import com.july.assistant.Profiles

@Composable
fun PeopleScreen(modifier: Modifier = Modifier) {
    val profiles by Profiles.state.collectAsState()
    var peopleText by remember { mutableStateOf(MyPeople.raw()) }
    var peopleSaved by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Profile?>(null) }
    var showEditor by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            ScreenHeader(
                eyebrow = "People",
                title = "Who July knows",
                subtitle = "Aliases teach July how you say a name. Profiles are your own details for forms."
            )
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
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                profile.label,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                listOf(profile.name, profile.phone, profile.email, profile.address)
                                    .filter { it.isNotBlank() }
                                    .joinToString(" · ")
                                    .ifBlank { "No values yet" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2
                            )
                            if (profile.extras.isNotEmpty()) {
                                Text(
                                    profile.extras.entries.joinToString(" · ") { "${it.key}: ${it.value}" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1
                                )
                            }
                        }
                        Row {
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
                title = "Name aliases",
                subtitle = "Left side: how the contact is saved. Right side: words you actually say."
            ) {
                OutlinedTextField(
                    value = peopleText,
                    onValueChange = {
                        peopleText = it
                        peopleSaved = false
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 140.dp),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    placeholder = { Text(MyPeople.HELP, style = MaterialTheme.typography.bodySmall) }
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        MyPeople.save(peopleText)
                        peopleSaved = true
                    }) { Text("Save aliases") }
                    if (peopleSaved) {
                        Text(
                            "Saved",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
                Text(
                    MyPeople.HELP,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        item {
            SectionCard(
                title = "How July resolves a name",
                subtitle = "July never guesses between two people."
            ) {
                listOf(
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
