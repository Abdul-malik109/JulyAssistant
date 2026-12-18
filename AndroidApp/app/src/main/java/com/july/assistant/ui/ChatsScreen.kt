package com.july.assistant.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.july.assistant.AuditEntry
import com.july.assistant.AuditLog

@Composable
fun ChatsScreen(
    modifier: Modifier = Modifier,
    onShare: (String) -> Unit
) {
    val log by AuditLog.entries.collectAsState()
    var showActivity by remember { mutableStateOf(false) }
    val conversation = log.filter { it.kind == "heard" || it.kind == "july" }
    val shown = if (showActivity) log else conversation

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            ScreenHeader(
                eyebrow = "Conversation",
                title = "What you said, what July did",
                subtitle = "Saved only on this phone. Share or clear it whenever you like."
            )
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (showActivity) {
                    OutlinedButton(onClick = { showActivity = false }) { Text("Conversation") }
                } else {
                    androidx.compose.material3.Button(onClick = { }) { Text("Conversation") }
                }
                if (showActivity) {
                    androidx.compose.material3.Button(onClick = { }) { Text("Activity") }
                } else {
                    OutlinedButton(onClick = { showActivity = true }) { Text("Activity") }
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onShare(AuditLog.exportText()) }) {
                    Text("Share transcript")
                }
                TextButton(onClick = { AuditLog.clear() }) { Text("Clear all") }
            }
        }
        if (shown.isEmpty()) {
            item {
                SectionCard(title = "Nothing here yet") {
                    Text(
                        "Start listening on the Home screen and speak normally. " +
                            "Every recognised phrase and every reply appears here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            items(shown.reversed()) { entry ->
                if (showActivity) {
                    ActivityRow(entry)
                } else {
                    Bubble(entry)
                }
            }
        }
    }
}

@Composable
private fun Bubble(entry: AuditEntry) {
    val fromUser = entry.kind == "heard"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (fromUser) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomStart = if (fromUser) 18.dp else 4.dp,
                bottomEnd = if (fromUser) 4.dp else 18.dp
            ),
            color = if (fromUser) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth(0.86f)
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                Text(
                    if (fromUser) "You" else "July",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (fromUser) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.75f)
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    entry.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (fromUser) MaterialTheme.colorScheme.onPrimary
                    else MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun ActivityRow(entry: AuditEntry) {
    SectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                entry.kind.uppercase(),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = when (entry.kind) {
                    "blocked", "failed" -> MaterialTheme.colorScheme.error
                    "confirm" -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.secondary
                }
            )
            Text(
                java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                    .format(java.util.Date(entry.at)),
                modifier = Modifier.padding(start = 12.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        Text(
            entry.text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
