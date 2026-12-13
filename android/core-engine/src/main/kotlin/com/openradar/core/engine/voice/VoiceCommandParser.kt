package com.openradar.core.engine.voice

import com.openradar.core.engine.model.GeoPoint
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

sealed interface VoiceCommand {
    data class Report(
        val reportTypeName: String, // Matches SabreReportType.name
        val isOpposite: Boolean = false,
    ) : VoiceCommand

    data object ConfirmNearestAlert : VoiceCommand
    data object DiscardNearestAlert : VoiceCommand
    data class NavigateTo(val query: String) : VoiceCommand
    data class NavigateToPoint(val destination: GeoPoint, val label: String) : VoiceCommand
    data object CancelNavigation : VoiceCommand
    data class SetRallyMode(val enabled: Boolean) : VoiceCommand
    data class SetMute(val muted: Boolean) : VoiceCommand
    data object LockoutBogey : VoiceCommand
    data class SetWeatherOverlay(val enabled: Boolean) : VoiceCommand
    data object RecenterMap : VoiceCommand
}

data class WakePhraseMatch(
    val matchedPhrase: String,
    val commandRemainder: String,
)

/**
 * Pure-Kotlin natural-language & deep-link voice command parser for custom hands-free
 * wake words ("Hey Radar", "Co-Pilot", etc.), Google Assistant, Android `geo:` /
 * `google.navigation:` intents, Android `SEARCH_ACTION`, and in-app voice mic input.
 */
object VoiceCommandParser {

    /**
     * Checks whether [rawInput] contains the configured custom [wakePhrase] (including common
     * phonetic ASR variations for default presets) and returns any trailing command text so
     * one-breath commands like "Hey Radar report hidden police" execute immediately.
     */
    fun matchWakePhrase(rawInput: String?, wakePhrase: String): WakePhraseMatch? {
        val text = rawInput?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val normalizedWake = normalizeTokens(wakePhrase)
        if (normalizedWake.isBlank()) return null

        val aliases = LinkedHashSet<String>()
        aliases.add(normalizedWake)
        when (normalizedWake) {
            "hey radar" -> {
                aliases.add("hey raider")
                aliases.add("a radar")
                aliases.add("hay radar")
                aliases.add("hey rader")
            }
            "co pilot", "copilot" -> {
                aliases.add("co pilot")
                aliases.add("copilot")
                aliases.add("hey co pilot")
                aliases.add("hey copilot")
            }
            "open radar", "openradar" -> {
                aliases.add("open radar")
                aliases.add("openradar")
                aliases.add("hey open radar")
            }
            "scout" -> {
                aliases.add("hey scout")
                aliases.add("scout")
            }
        }

        // Preserve original casing for destination names after the wake phrase by finding regex match
        for (alias in aliases.sortedByDescending { it.length }) {
            val pattern = alias.split(" ")
                .filter { it.isNotBlank() }
                .joinToString("[\\s,-]+") { Regex.escape(it) }
            val rx = Regex("\\b$pattern\\b[,:\\s]*", RegexOption.IGNORE_CASE)
            val m = rx.find(text)
            if (m != null) {
                val remainder = text.substring(m.range.last + 1).trim()
                return WakePhraseMatch(matchedPhrase = alias, commandRemainder = remainder)
            }
        }
        return null
    }

    private fun normalizeTokens(raw: String): String =
        raw.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    fun parse(rawInput: String?): VoiceCommand? {
        val original = rawInput?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val cleaned = stripWakeWrappers(original)
        if (cleaned.isBlank()) return null
        val lower = cleaned.lowercase(Locale.US)

        // 1. Navigation cancel (check before generic "stop" or "clear")
        if (lower.matches(Regex("^(cancel|stop|end|clear|abort)\\s+(nav|navigation|route|directions|guidance).*$"))) {
            return VoiceCommand.CancelNavigation
        }

        // 2. Explicit Navigation destination ("navigate to ...", "take me to ...", "directions to ...", "drive to ...")
        val navPrefixes = listOf(
            "navigate to ",
            "take me to ",
            "directions to ",
            "get directions to ",
            "drive to ",
            "route to ",
            "go to ",
            "head to ",
            "find route to ",
            "navigate 2 ",
            "take me 2 ",
            "directions 2 ",
            "drive 2 ",
            "route 2 ",
            "go 2 ",
            "head 2 ",
            "search for ",
            "where is ",
            "navigate ",
            "directions ",
        )
        for (prefix in navPrefixes) {
            if (lower.startsWith(prefix)) {
                val dest = cleaned.substring(prefix.length)
                    .trim()
                    .trimEnd('.', ',', '?', '!')
                    .replace(Regex("^(to|2)\\s+", RegexOption.IGNORE_CASE), "")
                    .trim()
                if (dest.isNotBlank()) return VoiceCommand.NavigateTo(dest)
            }
        }

        // 3. Explicit WzSabre Reports BEFORE weather/rally/mute toggles so "report bad weather" or
        // "report stopped car" is never hijacked by map-overlay or cancel toggles.
        parseReportCommand(lower, requireExplicitVerb = true)?.let { return it }

        // 4. WzSabre "Not There" / Discard votes (check before Confirm so "not still there" doesn't confirm!)
        val discardTriggers = listOf(
            "not there",
            "no longer there",
            "all clear",
            "thumbs down",
            "downvote",
            "down vote",
            "he's gone",
            "hes gone",
            "they're gone",
            "theyre gone",
            "cop is gone",
            "cop gone",
            "police gone",
            "police is gone",
            "accident cleared",
            "accident gone",
            "hazard cleared",
            "dismiss alert",
            "dismiss police",
            "clear alert",
            "no police",
            "no cop",
        )
        if (lower == "gone" || lower == "discard" || discardTriggers.any { lower.contains(it) }) {
            return VoiceCommand.DiscardNearestAlert
        }

        // 5. WzSabre "Confirm / Still There" votes
        val confirmTriggers = listOf(
            "still there",
            "thumbs up",
            "upvote",
            "up vote",
            "confirm police",
            "confirm alert",
            "confirm report",
            "confirm hazard",
            "confirm accident",
            "confirm cop",
            "he's there",
            "hes there",
            "they're there",
            "yes there",
        )
        if (lower == "confirm" || lower == "confirmed" || confirmTriggers.any { lower.contains(it) }) {
            return VoiceCommand.ConfirmNearestAlert
        }

        // 6. Rally Co-Pilot mode toggles
        if (containsWord(lower, "rally")) {
            val turnOff = containsAnyWord(lower, "off", "stop", "disable", "cancel")
            return VoiceCommand.SetRallyMode(enabled = !turnOff)
        }

        // 7. Weather radar overlay toggles (do NOT intercept "weather hazard" / "bad weather" reports)
        val isWeatherHazardPhrase = lower.contains("weather hazard") ||
            lower.contains("bad weather") ||
            lower.contains("severe weather") ||
            containsAnyWord(lower, "hazard", "fog", "flood", "flooding", "flooded", "ice", "icy", "snow", "hail", "blizzard")
        if (!isWeatherHazardPhrase &&
            (lower.contains("weather radar") ||
                lower.contains("weather overlay") ||
                lower.contains("weather layer") ||
                lower.contains("show weather") ||
                lower.contains("hide weather") ||
                lower.contains("weather on") ||
                lower.contains("weather off") ||
                lower.contains("toggle weather") ||
                containsWord(lower, "precipitation") ||
                lower == "weather")
        ) {
            val turnOff = containsAnyWord(lower, "off", "hide", "disable")
            return VoiceCommand.SetWeatherOverlay(enabled = !turnOff)
        }

        // 8. Detector lockout & mute controls
        if (lower.contains("lockout") || lower.contains("lock out") || lower.contains("mark false") || lower.contains("false alert")) {
            return VoiceCommand.LockoutBogey
        }
        if (lower == "unmute" || lower.contains("unmute") || lower.contains("sound on") || lower.contains("audio on")) {
            return VoiceCommand.SetMute(muted = false)
        }
        if (lower == "mute" || lower == "quiet" || lower == "silence" || lower.startsWith("mute ")) {
            return VoiceCommand.SetMute(muted = true)
        }

        // 9. Map recenter
        if (lower == "recenter" || lower.contains("recenter") || lower.contains("center map") || lower.contains("follow me")) {
            return VoiceCommand.RecenterMap
        }

        // 10. Direct (no-prefix!) WzSabre Outbound Reports:
        // Drivers tapping mic can say simply "accident", "police", "hidden cop", "pothole",
        // "stopped car on shoulder", "debris", "deer", "fog", "crash opposite side", etc.
        parseReportCommand(lower, requireExplicitVerb = false)?.let { return it }

        return null
    }

    /**
     * Picks the best ASR transcription from Android's N-best `RESULTS_RECOGNITION` list without
     * letting a low-ranked navigation guess hijack a clean top-ranked report or control command.
     */
    fun selectBestCandidate(matches: List<String>): String? {
        val cleaned = matches.map { it.trim() }.filter { it.isNotBlank() }
        if (cleaned.isEmpty()) return null
        val top = cleaned.first()
        val topLower = top.lowercase(Locale.US)
        val topParsed = parse(top)

        // If top candidate is already a navigation command (e.g., "navigate 2619..."), prefer an
        // N-best sibling that has a clean explicit "navigate to ..." phrasing.
        if (topParsed is VoiceCommand.NavigateTo ||
            topLower.startsWith("navigate ") ||
            topLower.startsWith("take me ") ||
            topLower.startsWith("directions ") ||
            topLower.startsWith("drive ") ||
            topLower.startsWith("route ") ||
            topLower.startsWith("go ")
        ) {
            val cleanExplicitNav = cleaned.firstOrNull { candidate ->
                val lc = candidate.lowercase(Locale.US)
                lc.startsWith("navigate to ") ||
                    lc.startsWith("take me to ") ||
                    lc.startsWith("directions to ") ||
                    lc.startsWith("drive to ") ||
                    lc.startsWith("route to ") ||
                    lc.startsWith("go to ")
            }
            if (cleanExplicitNav != null) return cleanExplicitNav
        }

        if (topParsed != null) return top

        // Top candidate didn't parse directly (e.g., clipped/misheard word) — check N-best alternatives
        return cleaned.firstOrNull { parse(it) != null } ?: top
    }

    /**
     * Guards fallback-to-navigation when [parse] returned `null` so unrecognized speech, clipped
     * report attempts ("report", "never mind"), or cabin noise NEVER silently wipe out an active
     * route or route the driver to an unrelated business (e.g., "Accident Spine & Rehab").
     */
    fun isSafeNavigationFallback(rawInput: String?, hasActiveNavigation: Boolean): Boolean {
        val clean = stripWakeWrappers(rawInput?.trim().orEmpty())
        if (clean.length < 3) return false
        // Never silently overwrite an active navigation route on an unrecognized utterance;
        // driver must use an explicit navigation verb ("navigate to ...", "take me to ...", etc.).
        if (hasActiveNavigation) return false

        val lower = normalizeTokens(clean)
        if (lower.length < 3) return false

        // Reject bare report/command verbs or conversational filler that are never real destinations
        if (lower in NON_NAV_FALLBACK_PHRASES) return false
        val firstWord = lower.substringBefore(' ')
        if (firstWord in NON_NAV_LEADING_VERBS) return false
        return true
    }

    /**
     * Parses `openradar://...`, `geo:...`, and `google.navigation:...` deep links from
     * Google Assistant App Actions, Android Shortcuts, or external map links.
     */
    fun parseDeepLink(uriString: String?): VoiceCommand? {
        val raw = uriString?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val lower = raw.lowercase(Locale.US)

        if (lower.startsWith("google.navigation:")) {
            val queryPart = raw.substringAfter("google.navigation:", "")
            val params = parseQueryParams(queryPart)
            val q = params["q"] ?: queryPart.removePrefix("q=")
            return parseGeoOrTextDestination(q)
        }

        if (lower.startsWith("geo:")) {
            val body = raw.substringAfter("geo:", "")
            val coordsPart = body.substringBefore("?")
            val queryPart = body.substringAfter("?", "")
            val params = parseQueryParams(queryPart)
            val q = params["q"]?.trim()
            val latLon = parseLatLon(coordsPart)
            if (latLon != null && latLon.isValid()) {
                val label = q?.takeIf { it.isNotBlank() && parseLatLon(it) == null } ?: "Voice Destination"
                return VoiceCommand.NavigateToPoint(latLon, label)
            }
            if (!q.isNullOrBlank()) {
                return parseGeoOrTextDestination(q)
            }
            return null
        }

        if (lower.startsWith("openradar://")) {
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            val host = (uri.host ?: "").lowercase(Locale.US)
            val params = parseQueryParams(uri.rawQuery.orEmpty())
            return when (host) {
                "voice", "command" -> {
                    val cmd = params["cmd"] ?: params["q"] ?: params["query"] ?: params["feature"]
                    parse(cmd)
                }
                "report" -> {
                    val typeParam = params["type"] ?: params["kind"]
                    val opp = params["opposite"].equals("true", ignoreCase = true)
                    if (!typeParam.isNullOrBlank()) {
                        val normalized = normalizeReportTypeName(typeParam)
                        VoiceCommand.Report(normalized, opp)
                    } else {
                        VoiceCommand.Report("POLICE_VISIBLE", opp)
                    }
                }
                "confirm" -> VoiceCommand.ConfirmNearestAlert
                "discard", "notthere", "not_there" -> VoiceCommand.DiscardNearestAlert
                "navigate", "nav" -> {
                    val q = params["q"] ?: params["destination"] ?: params["query"]
                    if (!q.isNullOrBlank()) parseGeoOrTextDestination(q) else null
                }
                "cancel_nav", "cancelnav" -> VoiceCommand.CancelNavigation
                "rally" -> VoiceCommand.SetRallyMode(!params["enabled"].equals("false", ignoreCase = true))
                "mute" -> VoiceCommand.SetMute(!params["muted"].equals("false", ignoreCase = true))
                "lockout" -> VoiceCommand.LockoutBogey
                "weather" -> VoiceCommand.SetWeatherOverlay(!params["enabled"].equals("false", ignoreCase = true))
                else -> parse(host.replace('_', ' ').replace('-', ' '))
            }
        }

        return null
    }

    private fun parseReportCommand(lower: String, requireExplicitVerb: Boolean): VoiceCommand.Report? {
        val explicitReportVerb = lower.startsWith("report ") ||
            lower.startsWith("port ") || // Common clipped ASR start of "report ..."
            lower.startsWith("a report ") ||
            lower.startsWith("mark ") ||
            lower.startsWith("log ") ||
            lower.startsWith("add ") ||
            lower.startsWith("new ") ||
            lower.startsWith("submit ") ||
            lower.startsWith("call in ") ||
            lower.startsWith("spotted ") ||
            lower.startsWith("i see ") ||
            lower.startsWith("there is ") ||
            lower.startsWith("there's ") ||
            lower.startsWith("theres ")

        if (requireExplicitVerb && !explicitReportVerb) return null

        val isOpposite = lower.contains("opposite") ||
            lower.contains("other side") ||
            lower.contains("oncoming") ||
            lower.contains("opposing") ||
            containsWord(lower, "across")

        val isHidden = containsAnyWord(lower, "hidden", "hiding", "concealed", "stealth", "unmarked", "undercover")

        val isPolice = containsAnyWord(
            lower,
            "police",
            "policing",
            "cop",
            "cops",
            "trooper",
            "troopers",
            "officer",
            "sheriff",
            "cruiser",
            "smokey",
            "popo",
        ) ||
            lower.contains("speed trap") ||
            lower.contains("state patrol") ||
            lower.contains("highway patrol") ||
            lower.contains("patrol car") ||
            lower.contains("radar trap") ||
            lower.contains("laser trap") ||
            lower.contains("po-po") ||
            lower.contains("five oh") ||
            lower.contains("5-0") ||
            (explicitReportVerb && containsWord(lower, "bear"))

        if (isPolice) {
            return VoiceCommand.Report(
                reportTypeName = if (isHidden) "POLICE_HIDING" else "POLICE_VISIBLE",
                isOpposite = isOpposite,
            )
        }

        // Bare "hidden" / "hiding" with an explicit report verb ("report hidden", "spotted hiding opposite side")
        if (explicitReportVerb && isHidden) {
            return VoiceCommand.Report(reportTypeName = "POLICE_HIDING", isOpposite = isOpposite)
        }

        val typeName = when {
            containsAnyWord(
                lower,
                "accident",
                "accidents",
                "crash",
                "crashed",
                "wreck",
                "wrecked",
                "collision",
                "pileup",
                "rollover",
            ) ||
                lower.contains("pile up") ||
                lower.contains("pile-up") ||
                lower.contains("fender bender") ||
                lower.contains("roll over") ||
                lower.contains("car fire") ||
                lower.contains("vehicle fire") ||
                lower.contains("truck fire") ||
                lower.contains("rear end") ->
                "ACCIDENT_MAJOR"

            containsAnyWord(lower, "stalled", "breakdown", "stranded") ||
                lower.contains("stopped car") ||
                lower.contains("stopped vehicle") ||
                lower.contains("stopped truck") ||
                lower.contains("car stopped") ||
                lower.contains("vehicle stopped") ||
                lower.contains("broken down") ||
                lower.contains("broke down") ||
                lower.contains("disabled car") ||
                lower.contains("disabled vehicle") ||
                lower.contains("flat tire") ||
                lower.contains("on shoulder") ||
                lower.contains("on the shoulder") ||
                (explicitReportVerb && containsAnyWord(lower, "stopped", "shoulder")) ||
                lower == "stopped car" ||
                lower == "shoulder" ->
                "STOPPED_SHOULDER"

            containsAnyWord(lower, "pothole", "potholes") ||
                lower.contains("pot hole") ||
                lower.contains("pot holes") ->
                "POTHOLE"

            containsAnyWord(lower, "roadkill", "deer", "moose", "elk", "carcass") ||
                lower.contains("road kill") ||
                lower.contains("dead animal") ||
                lower.contains("animal on") ||
                lower.contains("animal in") ||
                (explicitReportVerb && containsWord(lower, "animal")) ||
                lower == "animal" ->
                "ROADKILL"

            containsAnyWord(lower, "debris", "obstacle", "ladder", "mattress", "retread", "roadwork") ||
                lower.contains("object on") ||
                lower.contains("object in") ||
                lower.contains("tire on") ||
                lower.contains("tire in") ||
                lower.contains("blown tire") ||
                lower.contains("fallen tree") ||
                lower.contains("tree limb") ||
                lower.contains("tree in road") ||
                lower.contains("something in the road") ||
                lower.contains("work zone") ||
                lower.contains("road work") ||
                lower.contains("lane closed") ||
                lower.contains("lane closure") ||
                (explicitReportVerb && containsAnyWord(lower, "object", "tire", "construction", "branch")) ||
                lower == "object" ||
                lower == "construction" ->
                "OBJECT_ON_ROAD"

            containsAnyWord(
                lower,
                "fog",
                "flood",
                "flooding",
                "flooded",
                "hydroplane",
                "hydroplaning",
                "icy",
                "blizzard",
                "whiteout",
                "hail",
                "downpour",
                "hazard",
            ) ||
                lower.contains("weather hazard") ||
                lower.contains("bad weather") ||
                lower.contains("severe weather") ||
                lower.contains("black ice") ||
                lower.contains("slick road") ||
                lower.contains("slippery road") ||
                lower.contains("standing water") ||
                lower.contains("heavy rain") ||
                lower.contains("heavy snow") ||
                lower.contains("low visibility") ||
                (explicitReportVerb && containsAnyWord(lower, "weather", "ice", "snow", "rain", "slippery")) ->
                "WEATHER_HAZARD"

            else -> return null
        }
        return VoiceCommand.Report(reportTypeName = typeName, isOpposite = isOpposite)
    }

    private fun containsWord(lower: String, word: String): Boolean =
        Regex("\\b${Regex.escape(word)}\\b").containsMatchIn(lower)

    private fun containsAnyWord(lower: String, vararg words: String): Boolean =
        words.any { containsWord(lower, it) }

    private val NON_NAV_FALLBACK_PHRASES = setOf(
        "report", "mark", "log", "add", "alert", "warning", "cancel", "stop", "abort",
        "never mind", "nevermind", "forget it", "dismiss", "clear", "close", "exit", "back",
        "help", "sorry", "please", "thanks", "thank you", "hello", "hey", "what", "huh",
        "yes", "yeah", "nope", "okay", "test", "testing", "wait", "hold on", "never",
    )

    private val NON_NAV_LEADING_VERBS = setOf(
        "report", "mark", "log", "spotted", "confirm", "dismiss", "cancel", "stop", "nevermind",
    )

    private fun normalizeReportTypeName(raw: String): String {
        val u = raw.trim().uppercase(Locale.US)
        return when {
            u in setOf(
                "POLICE_VISIBLE", "POLICE_HIDING", "ACCIDENT_MAJOR",
                "STOPPED_SHOULDER", "OBJECT_ON_ROAD", "POTHOLE", "ROADKILL", "WEATHER_HAZARD",
            ) -> u
            u.contains("HID") -> "POLICE_HIDING"
            u.contains("POL") || u.contains("COP") -> "POLICE_VISIBLE"
            u.contains("ACC") || u.contains("CRASH") -> "ACCIDENT_MAJOR"
            u.contains("STOP") || u.contains("SHOULDER") -> "STOPPED_SHOULDER"
            u.contains("POT") -> "POTHOLE"
            u.contains("ANIMAL") || u.contains("KILL") -> "ROADKILL"
            u.contains("OBJ") || u.contains("DEBRIS") -> "OBJECT_ON_ROAD"
            else -> "WEATHER_HAZARD"
        }
    }

    private fun stripWakeWrappers(raw: String): String {
        var s = raw.trim()
        val leading = listOf(
            Regex("^(hey|ok|okay)\\s+(google|radar|raider|copilot|co[\\s-]pilot|scout)[,\\s]+", RegexOption.IGNORE_CASE),
            Regex("^(co[\\s-]pilot|copilot|scout)[,\\s]+", RegexOption.IGNORE_CASE),
            Regex("^open\\s+radar[,\\s]+", RegexOption.IGNORE_CASE),
            Regex("^openradar[,\\s]+", RegexOption.IGNORE_CASE),
            Regex("^please\\s+", RegexOption.IGNORE_CASE),
        )
        for (rx in leading) {
            s = s.replace(rx, "").trim()
        }
        val trailing = listOf(
            Regex("\\s+(in|on|with|using)\\s+open\\s*radar$", RegexOption.IGNORE_CASE),
            Regex("\\s+please$", RegexOption.IGNORE_CASE),
        )
        for (rx in trailing) {
            s = s.replace(rx, "").trim()
        }
        return s
    }

    private fun parseGeoOrTextDestination(raw: String): VoiceCommand? {
        val clean = raw.trim()
        if (clean.isBlank()) return null
        val parenLabel = clean.substringAfter("(", "").substringBefore(")", "").trim()
        val coordCandidate = clean.substringBefore("(").trim()
        val pt = parseLatLon(coordCandidate)
        if (pt != null && pt.isValid()) {
            return VoiceCommand.NavigateToPoint(pt, parenLabel.ifBlank { "Voice Destination" })
        }
        return VoiceCommand.NavigateTo(clean)
    }

    private fun parseLatLon(raw: String): GeoPoint? {
        val parts = raw.split(",")
        if (parts.size < 2) return null
        val lat = parts[0].trim().toDoubleOrNull() ?: return null
        val lon = parts[1].trim().toDoubleOrNull() ?: return null
        return GeoPoint(lat, lon).takeIf { it.isValid() }
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in rawQuery.split("&")) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = decodeUrl(pair.substring(0, eq)).lowercase(Locale.US)
            val v = decodeUrl(pair.substring(eq + 1))
            map[k] = v
        }
        return map
    }

    private fun decodeUrl(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
