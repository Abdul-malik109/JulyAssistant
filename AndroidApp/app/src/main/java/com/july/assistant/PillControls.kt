package com.july.assistant

import java.util.Locale

/** Power state toggled by the floating pill. */
enum class PillState { LIVE, PAUSED, SLEEP }

/** Pure helpers describing the floating pill's touch timing rules. */
object PillGesture {
    const val TAP_MAX_MS = 220L
    const val HOLD_MS = 220L
    const val DOUBLE_TAP_WINDOW_MS = 280L

    /** Single tap toggles LIVE <-> PAUSED, and SLEEP -> LIVE. */
    fun stateAfterSingleTap(state: PillState): PillState = when (state) {
        PillState.LIVE -> PillState.PAUSED
        PillState.PAUSED, PillState.SLEEP -> PillState.LIVE
    }

    fun stateAfterDoubleTap(): PillState = PillState.SLEEP

    fun isShortTap(durationMs: Long): Boolean = durationMs < TAP_MAX_MS

    fun isHold(durationMs: Long): Boolean = durationMs >= HOLD_MS

    fun isDoubleTap(firstTapUpAt: Long, secondTapDownAt: Long): Boolean =
        firstTapUpAt >= 0 && secondTapDownAt >= firstTapUpAt &&
            secondTapDownAt - firstTapUpAt <= DOUBLE_TAP_WINDOW_MS
}

sealed class PillGestureResult {
    data class StateChanged(val state: PillState) : PillGestureResult()
    object SingleTapPending : PillGestureResult()
    object PushToTalkDown : PillGestureResult()
    object PushToTalkUp : PillGestureResult()
    object None : PillGestureResult()
}

/**
 * JVM-testable pill gesture state machine. Timers (holding and the 280 ms
 * double-tap window) are driven by the caller, so the same logic powers the
 * overlay touch handler and the unit tests.
 */
class PillGestureMachine(initial: PillState = PillState.LIVE) {
    var state: PillState = initial
        private set
    var pttActive: Boolean = false
        private set
    var pendingSingleTap: Boolean = false
        private set

    private var downAt = -1L
    private var lastTapUpAt = -1L
    private var held = false
    private var dragging = false

    fun sync(state: PillState) {
        this.state = state
    }

    fun onDown(now: Long) {
        downAt = now
        held = false
        dragging = false
    }

    fun onDrag() {
        dragging = true
        held = false
    }

    /** Hold timer fired at [now]. Returns PushToTalkDown when the hold threshold passed. */
    fun onHold(now: Long): PillGestureResult {
        if (dragging || held || downAt < 0) return PillGestureResult.None
        if (now - downAt < PillGesture.HOLD_MS) return PillGestureResult.None
        held = true
        pttActive = true
        pendingSingleTap = false
        lastTapUpAt = -1L
        // Holding the pill is an explicit "listen now" request.
        state = PillState.LIVE
        return PillGestureResult.PushToTalkDown
    }

    /** ACTION_UP / ACTION_CANCEL at [now]. */
    fun onUp(now: Long): PillGestureResult {
        val startedAt = downAt
        val pressMs = if (startedAt >= 0) now - startedAt else 0L
        downAt = -1L
        if (dragging) {
            dragging = false
            return PillGestureResult.None
        }
        if (held) {
            held = false
            pttActive = false
            return PillGestureResult.PushToTalkUp
        }
        val isDouble = PillGesture.isDoubleTap(lastTapUpAt, startedAt)
        if (PillGesture.isShortTap(pressMs)) {
            if (isDouble) {
                pendingSingleTap = false
                lastTapUpAt = -1L
                state = PillGesture.stateAfterDoubleTap()
                return PillGestureResult.StateChanged(state)
            }
            pendingSingleTap = true
            lastTapUpAt = now
            return PillGestureResult.SingleTapPending
        }
        // Long press without the timer firing (event loop jitter): treat as PTT.
        if (PillGesture.isHold(pressMs)) {
            state = PillState.LIVE
            return PillGestureResult.PushToTalkDown
        }
        return PillGestureResult.None
    }

    /** Single-tap timer fired at [now]; resolves a pending tap once 280 ms elapsed. */
    fun onTapTimeout(now: Long): PillGestureResult {
        if (!pendingSingleTap) return PillGestureResult.None
        // A second finger is currently down: let its UP decide double-tap/PTT.
        if (downAt >= 0) return PillGestureResult.None
        val upAt = lastTapUpAt
        if (upAt >= 0 && now - upAt < PillGesture.DOUBLE_TAP_WINDOW_MS) {
            return PillGestureResult.None
        }
        pendingSingleTap = false
        lastTapUpAt = -1L
        state = PillGesture.stateAfterSingleTap(state)
        return PillGestureResult.StateChanged(state)
    }
}

/** Events that must silently auto-pause July until the user taps the pill. */
enum class AutoPauseTrigger {
    PHONE_CALL,
    WHATSAPP_CALL,
    CAMERA_RECORDING,
    VOICE_RECORDER
}

object AutoPausePolicy {
    /** Every trigger pauses silently and never auto-resumes on end. */
    fun stateFor(trigger: AutoPauseTrigger): PillState = PillState.PAUSED

    fun shouldSpeakConfirmation(trigger: AutoPauseTrigger): Boolean = false

    fun shouldAutoResumeOnEnd(trigger: AutoPauseTrigger): Boolean = false
}

/**
 * Tracks auto-pause lifecycle without timers. Ending a call or recording
 * deliberately leaves the state PAUSED so only a manual pill tap resumes July.
 */
class AutoPauseController {
    var state: PillState = PillState.LIVE
        private set
    var activeTrigger: AutoPauseTrigger? = null
        private set

    fun onTrigger(trigger: AutoPauseTrigger): PillState {
        activeTrigger = trigger
        state = AutoPausePolicy.stateFor(trigger)
        return state
    }

    fun onTriggerEnded(trigger: AutoPauseTrigger): PillState {
        if (activeTrigger == trigger) activeTrigger = null
        if (!AutoPausePolicy.shouldAutoResumeOnEnd(trigger)) return state
        return state
    }

    fun onManualPillTap(): PillState {
        state = PillGesture.stateAfterSingleTap(state)
        activeTrigger = null
        return state
    }
}

/** One visible child inside a WhatsApp search result row. */
data class WhatsAppRowCandidate(
    val text: String = "",
    val viewId: String = "",
    val contentDescription: String = ""
)

/** Extracted row title plus the node id it came from. */
data class WhatsAppRowTitle(val title: String, val viewId: String)

/** One visible WhatsApp search result row, with the metadata needed to filter it. */
data class WhatsAppSearchRow(
    val title: String,
    val subtitle: String = "",
    val viewId: String = "",
    val section: String = "",
    val isGroup: Boolean = false,
    val bounds: String = ""
)

/** Exact-row selection for WhatsApp search results (below the top 18%). */
object WhatsAppRowSelector {
    sealed class Selection {
        data class Exact(val index: Int) : Selection()
        data class Ambiguous(val indices: List<Int>) : Selection()
        object NoExact : Selection()
    }

    private val SECTION_HEADERS = setOf(
        "messages", "channels", "communities", "chats", "contacts on whatsapp",
        "contacts", "message requests", "updates"
    )

    private val IGNORED_SECTIONS = setOf(
        "messages", "channels", "communities", "message requests", "updates"
    )

    private val INVISIBLE_FORMAT = Regex("[\u200B\uFEFF\u200E\u200F]")
    private val PHOTO_PICTURE_SUFFIX = Regex("\\s+picture\\s*$", RegexOption.IGNORE_CASE)

    private const val CONTACT_NAME_ID = "conversations_row_contact_name"
    private const val CONTACT_PHOTO_ID = "contact_photo"
    private val NEVER_TITLE_IDS = setOf("single_msg_tv", "conversations_row_date")

    private fun idSuffix(viewId: String): String =
        viewId.substringAfterLast('/').trim().lowercase(Locale.US)

    /** Removes WhatsApp's zero-width formatting artifacts and trims whitespace. */
    fun cleanText(raw: String?): String =
        INVISIBLE_FORMAT.replace(raw.orEmpty(), "").trim()

    /**
     * Strips emojis, punctuation, invisible formatting chars, and repeated
     * whitespace so "Krishna 😊" and "  Krishna  " both normalise to "krishna".
     */
    fun normalizeTitle(raw: String): String {
        val cleaned = cleanText(raw)
        val letters = buildString {
            for (ch in cleaned) {
                if (ch.isLetterOrDigit() || ch.isWhitespace()) append(ch)
            }
        }
        return letters.trim().replace(Regex("\\s+"), " ").lowercase(Locale.US)
    }

    /**
     * Extracts the WhatsApp search row title. Always prefers the contact-name
     * node (`conversations_row_contact_name`), then the contact photo's
     * contentDescription with a trailing " picture" removed. Message previews
     * (`single_msg_tv`) and dates (`conversations_row_date`) are never titles.
     */
    fun extractTitle(candidates: List<WhatsAppRowCandidate>): WhatsAppRowTitle? {
        val byContactName = candidates.firstOrNull { c ->
            idSuffix(c.viewId) == CONTACT_NAME_ID && cleanText(c.text).isNotEmpty()
        }
        if (byContactName != null) {
            return WhatsAppRowTitle(cleanText(byContactName.text), byContactName.viewId)
        }
        val byPhotoDescription = candidates.firstOrNull { c ->
            idSuffix(c.viewId) == CONTACT_PHOTO_ID &&
                cleanPhotoDescription(c.contentDescription).isNotEmpty()
        }
        if (byPhotoDescription != null) {
            return WhatsAppRowTitle(
                cleanPhotoDescription(byPhotoDescription.contentDescription),
                byPhotoDescription.viewId
            )
        }
        val fallback = candidates.firstOrNull { c ->
            val title = cleanText(c.text)
            idSuffix(c.viewId) !in NEVER_TITLE_IDS &&
                title.isNotEmpty() &&
                !isSectionHeader(title)
        } ?: return null
        return WhatsAppRowTitle(cleanText(fallback.text), fallback.viewId)
    }

    private fun cleanPhotoDescription(raw: String?): String {
        val cleaned = cleanText(raw)
        return PHOTO_PICTURE_SUFFIX.replace(cleaned, "").trim()
    }

    fun isSectionHeader(text: String): Boolean =
        normalizeTitle(text) in SECTION_HEADERS

    fun isNoiseSection(section: String): Boolean =
        normalizeTitle(section) in IGNORED_SECTIONS

    /**
     * Group chats show participant lists in the subtitle (several commas), or
     * "You:" together with a participant list/group icon. A direct chat's
     * "You: <last message>" subtitle is not by itself a group.
     */
    fun isGroupRow(title: String, subtitle: String): Boolean {
        val sub = subtitle.lowercase(Locale.US)
        val commas = sub.count { it == ',' }
        if (commas >= 2) return true
        if (sub.contains("you:") && commas >= 1) return true
        return normalizeTitle(title).endsWith(" group") && sub.contains("you")
    }

    fun isEligible(row: WhatsAppSearchRow): Boolean {
        if (row.isGroup) return false
        if (row.title.isBlank()) return false
        if (isSectionHeader(row.title)) return false
        if (isNoiseSection(row.section)) return false
        if (isGroupRow(row.title, row.subtitle)) return false
        return true
    }

    fun eligibleRows(rows: List<WhatsAppSearchRow>): List<WhatsAppSearchRow> =
        rows.filter { isEligible(it) }

    /**
     * An exact normalised title match wins immediately, even when other rows
     * share the prefix (e.g. "Krishna" over "Krishna Kumar") or carry emojis.
     * Ambiguity only remains for two or more identical exact names.
     */
    fun selectRows(rows: List<WhatsAppSearchRow>, contactName: String): Selection {
        val wanted = normalizeTitle(contactName)
        if (wanted.isEmpty()) return Selection.NoExact
        val candidates = eligibleRows(rows)
        val exact = candidates.indices.filter {
            normalizeTitle(candidates[it].title) == wanted
        }
        return when {
            exact.size == 1 -> Selection.Exact(exact[0])
            exact.size > 1 -> Selection.Ambiguous(exact)
            else -> Selection.NoExact
        }
    }

    fun select(titles: List<String>, contactName: String): Selection =
        selectRows(titles.map { WhatsAppSearchRow(it) }, contactName)

    /** First eligible row whose title contains the name, last resort only. */
    fun bestPartialRowIndex(rows: List<WhatsAppSearchRow>, contactName: String): Int {
        val wanted = normalizeTitle(contactName)
        if (wanted.isEmpty()) return -1
        val candidates = eligibleRows(rows)
        return candidates.indexOfFirst { normalizeTitle(it.title).contains(wanted) }
    }

    fun bestPartialIndex(titles: List<String>, contactName: String): Int =
        bestPartialRowIndex(titles.map { WhatsAppSearchRow(it) }, contactName)

    /**
     * Recursive search for a contact row: finds a [containerSuffix] node that
     * contains a descendant [nameSuffix] node whose cleaned title matches
     * [contactName] exactly. Message previews (`single_msg_tv`) and row dates
     * (`conversations_row_date`) are never consulted because only [nameSuffix]
     * nodes are inspected.
     */
    fun <T> findRows(
        roots: List<T>,
        idSuffix: (T) -> String,
        textOf: (T) -> String,
        descriptionOf: (T) -> String,
        childrenOf: (T) -> List<T>,
        containerSuffix: String,
        nameSuffix: String,
        contactName: String
    ): List<MatchedWhatsAppRow<T>> {
        val wanted = normalizeTitle(contactName)
        if (wanted.isEmpty()) return emptyList()
        val results = mutableListOf<MatchedWhatsAppRow<T>>()
        val seen = mutableSetOf<T>()

        fun matchingName(node: T, depth: Int): String? {
            if (depth > 40) return null
            val suffix = idSuffix(node).substringAfterLast('/').lowercase(Locale.US)
            if (suffix == nameSuffix) {
                val candidate = cleanText(textOf(node)).ifEmpty {
                    cleanText(descriptionOf(node))
                }
                if (candidate.isNotEmpty() && normalizeTitle(candidate) == wanted) {
                    return candidate
                }
            }
            for (child in childrenOf(node)) {
                matchingName(child, depth + 1)?.let { return it }
            }
            return null
        }

        fun scan(node: T, depth: Int) {
            if (depth > 40) return
            val suffix = idSuffix(node).substringAfterLast('/').lowercase(Locale.US)
            if (suffix == containerSuffix) {
                val title = matchingName(node, 0)
                if (title != null && seen.add(node)) {
                    results.add(MatchedWhatsAppRow(node, title))
                }
            }
            for (child in childrenOf(node)) scan(child, depth + 1)
        }

        for (root in roots) scan(root, 0)
        return results
    }

    /** Search-result contact rows whose own contact-name node matches [contactName]. */
    fun <T> findContactResultRows(
        roots: List<T>,
        idSuffix: (T) -> String,
        textOf: (T) -> String,
        descriptionOf: (T) -> String,
        childrenOf: (T) -> List<T>,
        contactName: String
    ): List<MatchedWhatsAppRow<T>> = findRows(
        roots,
        idSuffix,
        textOf,
        descriptionOf,
        childrenOf,
        containerSuffix = "contact_row_container",
        nameSuffix = "conversations_row_contact_name",
        contactName = contactName
    )

    /** "Recent" search-screen chip contacts whose label matches [contactName]. */
    fun <T> findRecentContactRows(
        roots: List<T>,
        idSuffix: (T) -> String,
        textOf: (T) -> String,
        descriptionOf: (T) -> String,
        childrenOf: (T) -> List<T>,
        contactName: String
    ): List<MatchedWhatsAppRow<T>> = findRows(
        roots,
        idSuffix,
        textOf,
        descriptionOf,
        childrenOf,
        containerSuffix = "recent_container",
        nameSuffix = "recent_contact_name",
        contactName = contactName
    )
}

/** A matched WhatsApp container node and the contact title found inside it. */
data class MatchedWhatsAppRow<T>(val container: T, val title: String)

/** Detection rules for YouTube's full-screen Premium/promo upsell overlays. */
object YouTubePromoPolicy {
    val DISMISS_LABELS = listOf("Close", "No thanks", "Not now", "Dismiss", "Skip")

    private val STRONG_TEXTS = listOf(
        "try 1 month", "boss fights without ad breaks", "upgrade now for a levelled",
        "ad-free youtube", "premium benefits"
    )

    private val DISMISS_TEXTS = listOf("no thanks", "not now", "dismiss")

    fun looksLikePromo(
        texts: List<String>,
        searchVisible: Boolean,
        hasCloseButton: Boolean,
        hasDismissButton: Boolean
    ): Boolean {
        val joined = texts.joinToString(" ").lowercase(Locale.US)
        if (STRONG_TEXTS.any { joined.contains(it) }) return true
        if (DISMISS_TEXTS.any { joined.contains(it) }) return true
        if (hasDismissButton) return true
        if (!searchVisible && hasCloseButton) return true
        return !searchVisible && joined.contains("premium")
    }
}

/** Pure verification and Videos-tab navigation rules for a YouTube channel. */
object YouTubeChannelPage {
    private val TABS = setOf("home", "videos", "shorts", "playlists")

    fun isChannelPage(texts: List<String>, searchFieldPresent: Boolean): Boolean {
        if (searchFieldPresent) return false
        val lower = texts.map { it.trim().lowercase(Locale.US) }.filter { it.isNotEmpty() }
        if (lower.isEmpty()) return false
        if (lower.any { it == "subscribe" || it == "subscribed" }) return true
        if (lower.any { it.startsWith("@") || Regex("(^|\\s)@[a-z0-9._-]+").containsMatchIn(it) }) {
            return true
        }
        if (lower.any { it.contains("subscriber") }) return true
        if (lower.any { it in TABS }) return true
        return false
    }

    /**
     * Accessibility text alone, or a Jev confidence of at least 0.70, proves
     * the fresh tree is a channel profile and not stale search results.
     */
    fun arrivalConfirmed(
        texts: List<String>,
        searchFieldPresent: Boolean,
        jevConfidence: Double?
    ): Boolean {
        if (isChannelPage(texts, searchFieldPresent)) return true
        return jevConfidence != null && jevConfidence >= 0.70
    }

    /** The tab label to tap when the channel page shows a Videos tab. */
    fun videosTabText(texts: List<String>): String? = texts.firstOrNull {
        it.trim().equals("Videos", ignoreCase = true)
    }

    fun hasVideosTab(texts: List<String>): Boolean = videosTabText(texts) != null

    /** A visible channel tab candidate with its screen vertical bounds. */
    data class TabCandidate(val label: String, val top: Int, val bottom: Int) {
        val centerY: Int get() = (top + bottom) / 2
    }

    const val SUBSCRIBE_ABOVE_MARGIN = 20
    const val SUBSCRIBE_BELOW_MARGIN = 240

    /** Vertical band searched for the Videos tab, strictly below Subscribe. */
    fun videosTabBand(subscribeBottom: Int): IntRange =
        (subscribeBottom - SUBSCRIBE_ABOVE_MARGIN)..(subscribeBottom + SUBSCRIBE_BELOW_MARGIN)

    fun isInVideosTabBand(tab: TabCandidate, subscribeBottom: Int): Boolean =
        tab.centerY in videosTabBand(subscribeBottom)

    /**
     * Finds the "Videos" tab only inside the band directly below the
     * Subscribe/Subscribed button. Tabs elsewhere on the screen (Home feed
     * chips, Shorts shelves) are ignored so the full screen is never scanned.
     */
    fun videosTabBelowSubscribe(
        tabs: List<TabCandidate>,
        subscribeBottom: Int
    ): TabCandidate? {
        val inBand = tabs.filter { isInVideosTabBand(it, subscribeBottom) }
        val exact = inBand.firstOrNull {
            it.label.trim().equals("Videos", ignoreCase = true)
        }
        if (exact != null) return exact
        return inBand.firstOrNull {
            it.label.contains("Videos", ignoreCase = true)
        }
    }

    /** Normalized label used to recognize the exact "Videos" tab. */
    fun normalizeTabLabel(raw: String?): String =
        raw.orEmpty()
            .trim()
            .lowercase(Locale.US)
            .replace(Regex("\\s+"), " ")
            .trim(' ', '.', ',', ':', '!', '?')

    fun isExactVideosTabLabel(raw: String?): Boolean = normalizeTabLabel(raw) == "videos"

    private val CHANNEL_TAB_SIBLINGS = setOf(
        "home", "videos", "shorts", "playlists", "live", "posts", "about",
        "community", "channels", "store", "releases"
    )

    /**
     * A visible accessibility candidate for a channel's Videos tab. Unlike
     * [TabCandidate], it carries the full node context so the real tab row can
     * be preferred without restricting the search to a Subscribe-relative band.
     */
    data class VideosTabCandidate(
        val text: String,
        val contentDescription: String,
        val className: String,
        val viewId: String,
        val top: Int,
        val bottom: Int,
        val left: Int = 0,
        val right: Int = 0,
        val clickable: Boolean = false,
        val selected: Boolean = false,
        val inTabContainer: Boolean = false,
        val siblingLabels: List<String> = emptyList()
    ) {
        val exactText: Boolean
            get() = isExactVideosTabLabel(text)
        val exactDescription: Boolean
            get() = isExactVideosTabLabel(contentDescription)
        val exactLabel: Boolean
            get() = exactText || exactDescription
        val hasTabSiblings: Boolean
            get() = siblingLabels.any { normalizeTabLabel(it) in CHANNEL_TAB_SIBLINGS }

        /** Higher is a better real channel tab; non-exact labels never qualify. */
        fun score(subscribeBottom: Int?): Int {
            if (!exactLabel) return Int.MIN_VALUE
            var score = 100
            val id = viewId.lowercase(Locale.US)
            val cls = className.lowercase(Locale.US)
            if (id.contains("tabs_bar_text_tab_view") || id.contains("tabs_bar")) score += 80
            if (inTabContainer) score += 40
            if (hasTabSiblings) score += 45
            if (cls.contains("tab")) score += 35
            if (clickable) score += 25
            if (bottom > top && bottom - top in 20..180) score += 10
            if (subscribeBottom != null && top >= subscribeBottom - 20) score += 5
            return score
        }
    }

    /**
     * True only for a real channel tab-row node: tabs_bar_text_tab_view, a
     * real TabLayout/tabs_bar container, or the same horizontal band as
     * sibling channel tabs. A Home-body heading labeled "Videos" has none of
     * these and is rejected.
     */
    fun isRealChannelTab(candidate: VideosTabCandidate): Boolean {
        if (!candidate.exactLabel) return false
        val id = candidate.viewId.lowercase(Locale.US)
        val cls = candidate.className.lowercase(Locale.US)
        val idTab = id.contains("tabs_bar_text_tab_view") || id.contains("tabs_bar")
        val realContainer = candidate.inTabContainer &&
            (idTab || cls.contains("tab"))
        return idTab || realContainer || candidate.hasTabSiblings
    }

    /**
     * Picks the best exact "Videos" tab across the whole tree. Prefers a
     * clickable tab-row node (tabs_bar_text_tab_view / TabLayout / sibling row
     * with Home, Shorts, Playlists, Live or Posts) instead of rejecting nodes
     * outside the old Subscribe band. Non-tab body headings are rejected.
     */
    fun pickVideosTab(
        candidates: List<VideosTabCandidate>,
        subscribeBottom: Int?
    ): VideosTabCandidate? {
        val scored = candidates.filter { it.exactLabel && isRealChannelTab(it) }
        if (scored.isEmpty()) return null
        return scored.maxWithOrNull(
            compareBy<VideosTabCandidate> { it.score(subscribeBottom) }
                .thenBy { if (it.clickable) 1 else 0 }
                .thenBy { -kotlin.math.abs(it.top - (subscribeBottom ?: it.top)) }
        )
    }

    /**
     * A real Videos-list row starts below the tab bar and ends above the
     * bottom navigation bar. Using the row's top (not its center) keeps the
     * first upload visible when it sits high under the tab bar.
     */
    fun isVideosListRow(
        top: Int,
        bottom: Int,
        tabBarBottom: Int,
        bottomNavTop: Int
    ): Boolean = bottom > top && top >= tabBarBottom && bottom <= bottomNavTop

    /** Sort/filter chips on the Videos tab are navigation controls, not videos. */
    fun isVideosSortChip(label: String?): Boolean {
        val normalized = normalizeTabLabel(label)
        return normalized == "latest" || normalized == "popular" ||
            normalized == "oldest" || normalized == "recently uploaded" ||
            normalized == "sort by" || normalized.startsWith("sort ") ||
            normalized.endsWith(" latest")
    }

    /** Videos-tab-only sort chips that positively identify the Videos list. */
    fun isVideosSortEvidence(label: String?): Boolean {
        val normalized = normalizeTabLabel(label)
        return normalized == "latest" || normalized == "popular" ||
            normalized == "oldest"
    }

    fun isLatestSortChip(label: String?): Boolean =
        normalizeTabLabel(label) == "latest"

    /**
     * Hard gate after tapping Videos. Accepts either a selected real Videos
     * tab/container or visible Videos-only sort chips (Latest/Popular/Oldest)
     * with Home selection cleared. Never accepts a Home-body "Videos" heading.
     */
    fun isVideosTabVerified(
        candidates: List<VideosTabCandidate>,
        visibleLabels: List<String>,
        homeTabSelected: Boolean
    ): Boolean {
        val realTabs = candidates.filter { isRealChannelTab(it) }
        if (realTabs.any { it.selected }) return true
        val hasSortEvidence = visibleLabels.any { isVideosSortEvidence(it) }
        return hasSortEvidence && !homeTabSelected
    }

    /** Tap Latest only when the chip exists and is not already selected. */
    fun shouldTapLatestSort(visibleLabels: List<String>, latestSelected: Boolean): Boolean =
        visibleLabels.any { isLatestSortChip(it) } && !latestSelected
}
