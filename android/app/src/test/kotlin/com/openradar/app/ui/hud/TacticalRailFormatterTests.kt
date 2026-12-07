package com.openradar.app.ui.hud

import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.MapThreat
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.model.ThreatSeverity
import com.openradar.core.radar.DetectorConnectionState
import com.openradar.core.radar.DetectorStatus
import com.openradar.core.radar.RadarBand
import com.openradar.core.radar.RadarBogey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TacticalRailFormatterTests {

    @Test
    fun compactGps_dropsVerbosePrefixesAndKeepsRate() {
        assertEquals("25Hz", TacticalRailFormatter.formatCompactGps(GpsHealthState.RACEBOX_LOCK, 25.0))
        assertEquals("RB", TacticalRailFormatter.formatCompactGps(GpsHealthState.RACEBOX_LOCK, 1.0))
        assertEquals("5Hz", TacticalRailFormatter.formatCompactGps(GpsHealthState.SYSTEM_LOCK, 5.0))
        assertEquals("GPS", TacticalRailFormatter.formatCompactGps(GpsHealthState.SYSTEM_LOCK, 1.0))
        assertEquals("...", TacticalRailFormatter.formatCompactGps(GpsHealthState.ACQUIRING, 0.0))
        assertEquals("--", TacticalRailFormatter.formatCompactGps(GpsHealthState.NO_FIX, 0.0))
    }

    @Test
    fun compactVoltage_formatsSingleDecimalAndOmitsWhenAbsent() {
        val connected = DetectorStatus(
            displayName = "Uniden BTM10",
            voltageVolts = 14.02,
            connectionState = DetectorConnectionState.CONNECTED,
        )
        assertEquals("14.0V", TacticalRailFormatter.formatCompactVoltage(connected))

        val standalone = DetectorStatus(
            displayName = "Standalone",
            voltageVolts = null,
            connectionState = DetectorConnectionState.DISCONNECTED,
        )
        assertNull(TacticalRailFormatter.formatCompactVoltage(standalone))
    }

    @Test
    fun compactRoad_condensesSemicolonHighwayLists() {
        assertEquals("I 20 · I 59", TacticalRailFormatter.formatCompactRoad("I 20; I 59; US 80"))
        assertEquals("I 20 · I 59", TacticalRailFormatter.formatCompactRoad("I 20; I 20; I 59"))
        assertEquals("Peachtree St", TacticalRailFormatter.formatCompactRoad("Peachtree St"))
        assertEquals("Turn right", TacticalRailFormatter.formatCompactRoad("", "Turn right"))
    }

    @Test
    fun compactDuration_condensesHoursAndMinutesWithoutSpaces() {
        assertEquals("5h27", TacticalRailFormatter.formatCompactDuration((5 * 60 + 27) * 60.0))
        assertEquals("2h", TacticalRailFormatter.formatCompactDuration(2 * 3600.0))
        assertEquals("42m", TacticalRailFormatter.formatCompactDuration(42 * 60.0))
        assertEquals("<1m", TacticalRailFormatter.formatCompactDuration(25.0))
        assertEquals("--", TacticalRailFormatter.formatCompactDuration(0.0))
    }

    @Test
    fun compactBogey_preservesExactThreeDecimalFrequencyWithoutGhzBloat() {
        val ka = RadarBogey(
            id = "ka1",
            band = RadarBand.KA,
            frequencyMhz = 34702.0,
            signalStrength = 6,
        )
        assertEquals("KA 34.702", TacticalRailFormatter.formatCompactBogey(ka))

        val kaPop = ka.copy(band = RadarBand.KA_POP)
        assertEquals("KA 34.702", TacticalRailFormatter.formatCompactBogey(kaPop))

        val laser = RadarBogey(
            id = "l1",
            band = RadarBand.LASER,
            frequencyMhz = null,
            signalStrength = 8,
            laserGunName = "DragonEye",
        )
        assertEquals("DragonEye", TacticalRailFormatter.formatCompactBogey(laser))
    }

    @Test
    fun compactThreatHelpers_shortenTitlesAndExtractMetaWithoutDistanceDuplication() {
        val policeAhead = MapThreat(
            id = "p0",
            kind = ThreatKind.POLICE,
            severity = ThreatSeverity.HIGH,
            position = GeoPoint(33.5, -86.8),
            title = "Police Ahead · I-20 W",
            subtitle = "2.1 mi ahead · 2👍",
            distanceMeters = 3380.0,
            confirmations = 2,
        )
        assertEquals("Police", TacticalRailFormatter.formatCompactThreatTitle(policeAhead))
        assertEquals("2👍", TacticalRailFormatter.formatCompactThreatMeta(policeAhead))

        val police = policeAhead.copy(
            id = "p1",
            title = "Police Hidden · US 80",
            subtitle = "0.8 mi ahead · Opp · 3👍",
            distanceMeters = 1287.0,
            confirmations = 3,
        )
        assertEquals("Hidden", TacticalRailFormatter.formatCompactThreatTitle(police))
        assertEquals("Opp · 3👍", TacticalRailFormatter.formatCompactThreatMeta(police))

        val cam = police.copy(
            kind = ThreatKind.CAMERA,
            title = "Speed Camera · Main St",
            subtitle = "0.5 mi ahead",
            confirmations = 0,
        )
        assertEquals("Speed Cam", TacticalRailFormatter.formatCompactThreatTitle(cam))
        assertEquals("", TacticalRailFormatter.formatCompactThreatMeta(cam))
        assertTrue(TacticalRailFormatter.formatCompactRisk(1.24) == "1.2")
    }
}
