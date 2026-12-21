package com.openradar.core.engine

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MILE_TO_METERS
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.threat.CrowdsourcedAlertRecord
import com.openradar.core.engine.threat.ThreatFusionEngine
import com.openradar.core.engine.voice.VoiceCommand
import com.openradar.core.engine.voice.VoiceCommandParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandParserTests {

    @Test
    fun matchesCustomWakePhrasesAndPhoneticVariantsWithoutWakingOtherDevices() {
        val m1 = VoiceCommandParser.matchWakePhrase("Hey Radar, report hidden police opposite side", "Hey Radar")
        assertNotNull(m1)
        assertEquals("report hidden police opposite side", m1!!.commandRemainder)
        assertEquals(
            VoiceCommand.Report("POLICE_HIDING", isOpposite = true),
            VoiceCommandParser.parse(m1.commandRemainder),
        )

        // Common ASR phonetic slip: "hey raider"
        val m2 = VoiceCommandParser.matchWakePhrase("Hey Raider still there", "Hey Radar")
        assertNotNull(m2)
        assertEquals(VoiceCommand.ConfirmNearestAlert, VoiceCommandParser.parse(m2!!.commandRemainder))

        // Wake phrase alone opens listening window (empty remainder)
        val m3 = VoiceCommandParser.matchWakePhrase("Co-Pilot", "Co-Pilot")
        assertNotNull(m3)
        assertEquals("", m3!!.commandRemainder)

        // Custom user phrase
        val m4 = VoiceCommandParser.matchWakePhrase("Jarvis navigate to Hocking Hills", "Jarvis")
        assertNotNull(m4)
        assertEquals(VoiceCommand.NavigateTo("Hocking Hills"), VoiceCommandParser.parse(m4!!.commandRemainder))

        // "Hey Google" does NOT match "Hey Radar"
        assertNull(VoiceCommandParser.matchWakePhrase("Hey Google set a timer", "Hey Radar"))
    }

    @Test
    fun parsesReportConfirmDiscardNavigationAndControlCommands() {
        assertEquals(VoiceCommand.Report("POLICE_VISIBLE", false), VoiceCommandParser.parse("report police"))
        assertEquals(VoiceCommand.Report("POLICE_HIDING", false), VoiceCommandParser.parse("Hey Google report hidden cop in OpenRadar"))
        assertEquals(VoiceCommand.Report("POLICE_VISIBLE", true), VoiceCommandParser.parse("report speed trap opposite side"))
        assertEquals(VoiceCommand.Report("ACCIDENT_MAJOR", false), VoiceCommandParser.parse("report accident"))
        assertEquals(VoiceCommand.Report("STOPPED_SHOULDER", false), VoiceCommandParser.parse("report stopped car on shoulder"))
        assertEquals(VoiceCommand.Report("POTHOLE", false), VoiceCommandParser.parse("report pothole"))
        assertEquals(VoiceCommand.Report("OBJECT_ON_ROAD", false), VoiceCommandParser.parse("report debris on road"))
        assertEquals(VoiceCommand.Report("ROADKILL", false), VoiceCommandParser.parse("report deer"))

        assertEquals(VoiceCommand.ConfirmNearestAlert, VoiceCommandParser.parse("confirm"))
        assertEquals(VoiceCommand.ConfirmNearestAlert, VoiceCommandParser.parse("still there"))
        assertEquals(VoiceCommand.DiscardNearestAlert, VoiceCommandParser.parse("not there"))
        assertEquals(VoiceCommand.DiscardNearestAlert, VoiceCommandParser.parse("cop is gone"))
        assertEquals(VoiceCommand.DiscardNearestAlert, VoiceCommandParser.parse("all clear"))

        assertEquals(VoiceCommand.NavigateTo("Tail of the Dragon"), VoiceCommandParser.parse("navigate to Tail of the Dragon"))
        assertEquals(VoiceCommand.NavigateTo("Columbus Airport"), VoiceCommandParser.parse("take me to Columbus Airport"))
        assertEquals(VoiceCommand.NavigateTo("619 Oakwood Dr Starkville"), VoiceCommandParser.parse("navigate 2 619 Oakwood Dr Starkville"))
        assertEquals(VoiceCommand.NavigateTo("619 Oakwood Dr"), VoiceCommandParser.parse("navigate 619 Oakwood Dr."))
        assertEquals(VoiceCommand.NavigateTo("Moreland Storage"), VoiceCommandParser.parse("search for Moreland Storage"))
        assertEquals(VoiceCommand.CancelNavigation, VoiceCommandParser.parse("cancel navigation"))

        assertEquals(VoiceCommand.SetRallyMode(true), VoiceCommandParser.parse("rally mode on"))
        assertEquals(VoiceCommand.SetRallyMode(false), VoiceCommandParser.parse("stop rally"))
        assertEquals(VoiceCommand.SetMute(true), VoiceCommandParser.parse("mute radar"))
        assertEquals(VoiceCommand.SetMute(false), VoiceCommandParser.parse("unmute"))
        assertEquals(VoiceCommand.LockoutBogey, VoiceCommandParser.parse("lock out"))
        assertEquals(VoiceCommand.SetWeatherOverlay(true), VoiceCommandParser.parse("show weather"))
    }

    @Test
    fun parsesDirectNoPrefixReportsAndGuardsAgainstAccidentalNavigationHijack() {
        // Direct natural driver speech (no mandatory "report" prefix)
        assertEquals(VoiceCommand.Report("ACCIDENT_MAJOR", false), VoiceCommandParser.parse("accident"))
        assertEquals(VoiceCommand.Report("ACCIDENT_MAJOR", false), VoiceCommandParser.parse("car accident ahead"))
        assertEquals(VoiceCommand.Report("ACCIDENT_MAJOR", true), VoiceCommandParser.parse("wreck opposite side"))
        assertEquals(VoiceCommand.Report("ACCIDENT_MAJOR", false), VoiceCommandParser.parse("port accident"))
        assertEquals(VoiceCommand.Report("POLICE_VISIBLE", false), VoiceCommandParser.parse("police"))
        assertEquals(VoiceCommand.Report("POLICE_HIDING", true), VoiceCommandParser.parse("hidden cop other side"))
        assertEquals(VoiceCommand.Report("STOPPED_SHOULDER", false), VoiceCommandParser.parse("stopped car"))
        assertEquals(VoiceCommand.Report("STOPPED_SHOULDER", false), VoiceCommandParser.parse("car on the shoulder"))
        assertEquals(VoiceCommand.Report("POTHOLE", false), VoiceCommandParser.parse("pothole"))
        assertEquals(VoiceCommand.Report("OBJECT_ON_ROAD", false), VoiceCommandParser.parse("debris"))
        assertEquals(VoiceCommand.Report("OBJECT_ON_ROAD", false), VoiceCommandParser.parse("work zone"))
        assertEquals(VoiceCommand.Report("ROADKILL", false), VoiceCommandParser.parse("deer"))
        assertEquals(VoiceCommand.Report("WEATHER_HAZARD", false), VoiceCommandParser.parse("report bad weather"))
        assertEquals(VoiceCommand.Report("WEATHER_HAZARD", false), VoiceCommandParser.parse("weather hazard"))
        assertEquals(VoiceCommand.Report("WEATHER_HAZARD", false), VoiceCommandParser.parse("black ice"))
        assertEquals(VoiceCommand.Report("WEATHER_HAZARD", false), VoiceCommandParser.parse("dense fog"))

        // Explicit navigation still works even if destination contains a report word
        assertEquals(VoiceCommand.NavigateTo("Police Station"), VoiceCommandParser.parse("navigate to Police Station"))
        assertEquals(VoiceCommand.NavigateTo("Accident Maryland"), VoiceCommandParser.parse("take me to Accident Maryland"))

        // Word-boundary safety: substrings like "cop" inside "Copperhead" or "ice" inside "Office Depot" must NOT report
        assertNull(VoiceCommandParser.parse("Copperhead Road"))
        assertNull(VoiceCommandParser.parse("Office Depot"))

        // N-best selection: never let a low-ranked "go to ..." candidate hijack a clean report command
        assertEquals(
            "police",
            VoiceCommandParser.selectBestCandidate(listOf("police", "go to police")),
        )
        assertEquals(
            "navigate to 619 Oakwood Dr",
            VoiceCommandParser.selectBestCandidate(listOf("navigate 2619 Oakwood Dr", "navigate to 619 Oakwood Dr")),
        )

        // Safe navigation fallback guard:
        // Active route must NEVER be overwritten by unrecognized bare speech
        assertFalse(VoiceCommandParser.isSafeNavigationFallback("something garbled", hasActiveNavigation = true))
        // Bare command/report filler must NEVER trigger Google Places search
        assertFalse(VoiceCommandParser.isSafeNavigationFallback("report", hasActiveNavigation = false))
        assertFalse(VoiceCommandParser.isSafeNavigationFallback("never mind", hasActiveNavigation = false))
        assertFalse(VoiceCommandParser.isSafeNavigationFallback("cancel", hasActiveNavigation = false))
        // Genuine bare destination works when NOT already navigating
        assertTrue(VoiceCommandParser.isSafeNavigationFallback("619 Oakwood Dr Starkville", hasActiveNavigation = false))
        assertTrue(VoiceCommandParser.isSafeNavigationFallback("Buc-ee's", hasActiveNavigation = false))
    }

    @Test
    fun parsesOpenRadarGeoAndGoogleNavigationDeepLinks() {
        assertEquals(
            VoiceCommand.Report("POLICE_HIDING", true),
            VoiceCommandParser.parseDeepLink("openradar://report?type=POLICE_HIDING&opposite=true"),
        )
        assertEquals(VoiceCommand.ConfirmNearestAlert, VoiceCommandParser.parseDeepLink("openradar://confirm"))
        assertEquals(VoiceCommand.DiscardNearestAlert, VoiceCommandParser.parseDeepLink("openradar://discard"))
        assertEquals(
            VoiceCommand.Report("POLICE_VISIBLE", false),
            VoiceCommandParser.parseDeepLink("openradar://voice?feature=report%20police"),
        )

        val geoCmd = VoiceCommandParser.parseDeepLink("geo:39.4614,-82.5356?q=Hocking+Hills")
        assertTrue(geoCmd is VoiceCommand.NavigateToPoint)
        val geoNav = geoCmd as VoiceCommand.NavigateToPoint
        assertEquals("Hocking Hills", geoNav.label)
        assertEquals(39.4614, geoNav.destination.lat, 0.0001)

        assertEquals(
            VoiceCommand.NavigateTo("Downtown Columbus"),
            VoiceCommandParser.parseDeepLink("google.navigation:q=Downtown+Columbus"),
        )
    }

    @Test
    fun threatFusionShows360DegreeThreatsWhileParkedAtZeroMph() {
        val parkedPos = GeoPoint(39.9612, -82.9988)
        // Police report 2.5 miles due SOUTH while parked bearing defaults to 0 deg NORTH
        val southCop = CrowdsourcedAlertRecord(
            id = "south_cop",
            kind = ThreatKind.POLICE,
            position = parkedPos.offsetBy(2.5 * MILE_TO_METERS, 180.0),
            title = "Police South",
        )

        // While moving North at 60 mph, a cop 2.5 mi behind is filtered out
        val moving = ThreatFusionEngine.fuse(
            driverPos = parkedPos,
            driverBearingDeg = 0.0,
            crowdsourced = listOf(southCop),
            driverSpeedMph = 60.0,
        )
        assertFalse(moving.any { it.id == "cs_south_cop" })

        // While parked (0 mph), heading is unreliable so all 360-degree nearby threats remain visible
        val parked = ThreatFusionEngine.fuse(
            driverPos = parkedPos,
            driverBearingDeg = 0.0,
            crowdsourced = listOf(southCop),
            driverSpeedMph = 0.0,
        )
        assertTrue(parked.any { it.id == "cs_south_cop" })
    }
}
