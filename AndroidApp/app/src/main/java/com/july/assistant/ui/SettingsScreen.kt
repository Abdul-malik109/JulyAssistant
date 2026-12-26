package com.july.assistant.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.july.assistant.ui.theme.Sage
import com.july.assistant.ui.theme.TextMuted
import com.july.assistant.ui.theme.TextPrimary

enum class SettingsPage {
    HUB,
    AI_SLOTS,
    VISION_SAFETY,
    VOICE_SPEECH,
    VOICE_LIBRARY,
    BEHAVIOUR,
    APPS_DEFAULTS,
    PERMISSIONS,
    ABOUT_PRIVACY
}

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    accessibilityEnabled: Boolean,
    notificationAccess: Boolean,
    running: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onAllowSms: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    var pageName by rememberSaveable { mutableStateOf(SettingsPage.HUB.name) }
    val page = runCatching { SettingsPage.valueOf(pageName) }.getOrDefault(SettingsPage.HUB)
    val openVoiceReq by com.july.assistant.AssistantState.openVoiceLibraryRequest.collectAsState()
    androidx.compose.runtime.LaunchedEffect(openVoiceReq) {
        if (openVoiceReq > 0L) {
            pageName = SettingsPage.VOICE_LIBRARY.name
        }
    }

    BackHandler(enabled = page != SettingsPage.HUB) {
        pageName = SettingsPage.HUB.name
    }

    when (page) {
        SettingsPage.HUB -> SettingsHub(
            modifier = modifier,
            onOpen = { pageName = it.name }
        )
        SettingsPage.AI_SLOTS -> SettingsSubPage(
            modifier = modifier,
            title = "AI & Voice Slots",
            subtitle = "3-slot BYOK keys, models and live voice settings.",
            onBack = { pageName = SettingsPage.HUB.name }
        ) {
            item { BrainSlotCard() }
            item { SttSlotCard() }
            item { TtsSlotCard() }
            item { SlotHealthCard() }
            item { GeminiLiveCard() }
            item {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LineIcon(JulyIcon.Lock, tint = Sage, modifier = Modifier.size(16.dp))
                        Text(
                            "This screen is protected with FLAG_SECURE. Keys are encrypted " +
                                "on this phone and cannot be screenshotted or shown in Recents.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted
                        )
                    }
                }
            }
        }
        SettingsPage.VISION_SAFETY -> VisionSafetyPage(
            modifier = modifier,
            onBack = { pageName = SettingsPage.HUB.name }
        )
        SettingsPage.VOICE_SPEECH -> VoiceSpeechPage(
            modifier = modifier,
            onBack = { pageName = SettingsPage.HUB.name },
            onOpenVoiceLibrary = { pageName = SettingsPage.VOICE_LIBRARY.name }
        )
        SettingsPage.VOICE_LIBRARY -> VoiceLibraryScreen(
            modifier = modifier,
            onBack = { pageName = SettingsPage.HUB.name }
        )
        SettingsPage.BEHAVIOUR -> BehaviourPage(
            modifier = modifier,
            running = running,
            onBack = { pageName = SettingsPage.HUB.name },
            onStart = onStart,
            onStop = onStop
        )
        SettingsPage.APPS_DEFAULTS -> AppsDefaultsPage(
            modifier = modifier,
            onBack = { pageName = SettingsPage.HUB.name }
        )
        SettingsPage.PERMISSIONS -> PermissionsPage(
            modifier = modifier,
            accessibilityEnabled = accessibilityEnabled,
            notificationAccess = notificationAccess,
            onBack = { pageName = SettingsPage.HUB.name },
            onOpenAccessibility = onOpenAccessibility,
            onOpenNotificationAccess = onOpenNotificationAccess,
            onAllowSms = onAllowSms
        )
        SettingsPage.ABOUT_PRIVACY -> AboutPrivacyPage(
            modifier = modifier,
            onBack = { pageName = SettingsPage.HUB.name }
        )
    }
}

@Composable
private fun SettingsHub(
    modifier: Modifier,
    onOpen: (SettingsPage) -> Unit
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            ScreenHeader(
                eyebrow = "Settings",
                title = "Make July yours",
                subtitle = "Keys and personal details stay on this phone."
            )
        }
        item {
            GlassCard(contentPadding = PaddingValues(8.dp)) {
                HubRow(
                    icon = JulyIcon.Key,
                    title = "AI & Voice Slots",
                    subtitle = "BYOK keys, models, Test All 3 Slots, live model",
                    onClick = { onOpen(SettingsPage.AI_SLOTS) }
                )
                SoftDivider()
                HubRow(
                    icon = JulyIcon.Vision,
                    title = "Vision & Safety",
                    subtitle = "Jev co-processor and ActionPolicy protection",
                    onClick = { onOpen(SettingsPage.VISION_SAFETY) }
                )
                SoftDivider()
                HubRow(
                    icon = JulyIcon.Voice,
                    title = "Voice & Speech",
                    subtitle = "Moonshine, Groq Whisper, Sherpa-ONNX Piper TTS & Voice Library",
                    onClick = { onOpen(SettingsPage.VOICE_SPEECH) }
                )
                SoftDivider()
                HubRow(
                    icon = JulyIcon.Mic,
                    title = "Behaviour",
                    subtitle = "Wake word, replies, confirmations and service",
                    onClick = { onOpen(SettingsPage.BEHAVIOUR) }
                )
                SoftDivider()
                HubRow(
                    icon = JulyIcon.Apps,
                    title = "Apps & Defaults",
                    subtitle = "Music app and routing preferences",
                    onClick = { onOpen(SettingsPage.APPS_DEFAULTS) }
                )
                SoftDivider()
                HubRow(
                    icon = JulyIcon.Shield,
                    title = "Permissions & Service",
                    subtitle = "Accessibility, settings and runtime access",
                    onClick = { onOpen(SettingsPage.PERMISSIONS) }
                )
                SoftDivider()
                HubRow(
                    icon = JulyIcon.Info,
                    title = "About & Privacy",
                    subtitle = "Version, encryption and policy links",
                    onClick = { onOpen(SettingsPage.ABOUT_PRIVACY) }
                )
            }
        }
    }
}

@Composable
private fun HubRow(
    icon: JulyIcon,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    GlassRow(
        icon = icon,
        title = title,
        subtitle = subtitle,
        showChevron = true,
        onClick = onClick
    )
}

@Composable
fun SettingsSubPage(
    modifier: Modifier,
    title: String,
    subtitle: String,
    onBack: () -> Unit,
    content: LazyListScope.() -> Unit
) {
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(onClick = onBack)
                        .padding(horizontal = 8.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    LineIcon(JulyIcon.Back, tint = Sage, modifier = Modifier.size(17.dp))
                    Text(
                        "Settings",
                        style = MaterialTheme.typography.labelLarge,
                        color = Sage
                    )
                }
                Text(
                    title,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary
                )
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted
                )
            }
        }
        content()
    }
}

@Composable
fun ChoiceChips(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        options.forEach { (id, label) ->
            GlassButton(
                text = label,
                onClick = { onSelect(id) },
                primary = id == selected,
                modifier = Modifier
            )
        }
    }
}
