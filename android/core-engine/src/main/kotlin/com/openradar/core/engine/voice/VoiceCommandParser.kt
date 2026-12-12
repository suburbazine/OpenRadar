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

        // 2. Navigation destination ("navigate to ...", "take me to ...", "directions to ...", "drive to ...")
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

        // 3. WzSabre "Not There" / Discard votes (check before Confirm so "not still there" doesn't confirm!)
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
            "dismiss alert",
            "dismiss police",
            "clear alert",
            "no police",
            "no cop",
        )
        if (lower == "gone" || lower == "discard" || discardTriggers.any { lower.contains(it) }) {
            return VoiceCommand.DiscardNearestAlert
        }

        // 4. WzSabre "Confirm / Still There" votes
        val confirmTriggers = listOf(
            "still there",
            "thumbs up",
            "upvote",
            "up vote",
            "confirm police",
            "confirm alert",
            "confirm report",
            "confirm hazard",
            "confirm cop",
            "he's there",
            "hes there",
            "they're there",
            "yes there",
        )
        if (lower == "confirm" || lower == "confirmed" || confirmTriggers.any { lower.contains(it) }) {
            return VoiceCommand.ConfirmNearestAlert
        }

        // 5. Rally Co-Pilot mode toggles
        if (lower.contains("rally")) {
            val turnOff = lower.contains("off") || lower.contains("stop") || lower.contains("disable") || lower.contains("cancel")
            return VoiceCommand.SetRallyMode(enabled = !turnOff)
        }

        // 6. Weather radar overlay toggles
        if (lower.contains("weather") || lower.contains("precipitation")) {
            val turnOff = lower.contains("off") || lower.contains("hide") || lower.contains("disable")
            return VoiceCommand.SetWeatherOverlay(enabled = !turnOff)
        }

        // 7. Detector lockout & mute controls
        if (lower.contains("lockout") || lower.contains("lock out") || lower.contains("mark false") || lower.contains("false alert")) {
            return VoiceCommand.LockoutBogey
        }
        if (lower == "unmute" || lower.contains("unmute") || lower.contains("sound on") || lower.contains("audio on")) {
            return VoiceCommand.SetMute(muted = false)
        }
        if (lower == "mute" || lower == "quiet" || lower == "silence" || lower.startsWith("mute ")) {
            return VoiceCommand.SetMute(muted = true)
        }

        // 8. Map recenter
        if (lower == "recenter" || lower.contains("recenter") || lower.contains("center map") || lower.contains("follow me")) {
            return VoiceCommand.RecenterMap
        }

        // 9. WzSabre Outbound Reports ("report police", "report hidden cop opposite side", "report pothole", ...)
        parseReportCommand(lower)?.let { return it }

        return null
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

    private fun parseReportCommand(lower: String): VoiceCommand.Report? {
        val explicitReportVerb = lower.startsWith("report ") ||
            lower.startsWith("mark ") ||
            lower.startsWith("log ") ||
            lower.startsWith("add ") ||
            lower.startsWith("spotted ") ||
            lower.startsWith("there is ") ||
            lower.startsWith("there's ") ||
            lower.startsWith("theres ")

        val isOpposite = lower.contains("opposite") ||
            lower.contains("other side") ||
            lower.contains("oncoming") ||
            lower.contains("opposing") ||
            lower.contains("across")

        val isHidden = lower.contains("hidden") ||
            lower.contains("hiding") ||
            lower.contains("concealed") ||
            lower.contains("stealth")

        val isPolice = lower.contains("police") ||
            lower.contains("cop") ||
            lower.contains("trooper") ||
            lower.contains("officer") ||
            lower.contains("speed trap") ||
            lower.contains("sheriff") ||
            lower.contains("state patrol") ||
            lower.contains("radar trap") ||
            lower.contains("laser trap")

        if (isPolice) {
            return VoiceCommand.Report(
                reportTypeName = if (isHidden) "POLICE_HIDING" else "POLICE_VISIBLE",
                isOpposite = isOpposite,
            )
        }

        if (!explicitReportVerb) return null

        val typeName = when {
            lower.contains("accident") || lower.contains("crash") || lower.contains("wreck") || lower.contains("collision") ->
                "ACCIDENT_MAJOR"
            lower.contains("stopped") || lower.contains("stalled") || lower.contains("shoulder") || lower.contains("broken down") ->
                "STOPPED_SHOULDER"
            lower.contains("pothole") || lower.contains("pot hole") ->
                "POTHOLE"
            lower.contains("animal") || lower.contains("deer") || lower.contains("roadkill") || lower.contains("road kill") ->
                "ROADKILL"
            lower.contains("object") || lower.contains("debris") || lower.contains("tire") || lower.contains("ladder") ->
                "OBJECT_ON_ROAD"
            lower.contains("weather") || lower.contains("fog") || lower.contains("flood") || lower.contains("ice") || lower.contains("snow") || lower.contains("hazard") ->
                "WEATHER_HAZARD"
            else -> return null
        }
        return VoiceCommand.Report(reportTypeName = typeName, isOpposite = isOpposite)
    }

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
