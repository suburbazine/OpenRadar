package com.openradar.core.data

import com.openradar.core.data.adsb.AdsbAircraftProvider
import com.openradar.core.data.adsb.AircraftOrbitTracker
import com.openradar.core.data.crowdsourced.CrowdsourcedAlertProvider
import com.openradar.core.data.roads.RoadsAndCamerasProvider
import com.openradar.core.data.weather.WeatherTileResolver
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.threat.ThreatFusionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdsbAndCrowdsourcedTests {

    @Test
    fun adsbV2ParserAndOrbitDetectionFlagsCirclingPatrolPlane() {
        val tracker = AircraftOrbitTracker()
        val baseTime = 1_700_000_000_000L
        val headings = listOf(0.0, 65.0, 130.0, 195.0, 260.0) // +260 deg turn over 32 seconds

        var lastTrack = AdsbAircraftProvider.parseAdsbV2Json("""{"ac":[]}""", baseTime, tracker).firstOrNull()
        headings.forEachIndexed { idx, hdg ->
            val payload = """
                {
                  "ac": [
                    {
                      "hex": "a98765",
                      "flight": "N912ST  ",
                      "r": "N912ST",
                      "lat": 39.9612,
                      "lon": -82.9988,
                      "alt_baro": 2100,
                      "gs": 92.5,
                      "track": $hdg,
                      "category": "A1"
                    }
                  ]
                }
            """.trimIndent()
            val tracks = AdsbAircraftProvider.parseAdsbV2Json(payload, baseTime + idx * 8_000L, tracker)
            assertEquals(1, tracks.size)
            lastTrack = tracks.first()
        }

        val finalTrack = lastTrack!!
        assertEquals("N912ST", finalTrack.callsign)
        assertEquals(2100, finalTrack.altitudeFeet)
        assertTrue("Expected aircraft to be flagged as orbiting", finalTrack.isOrbiting)
        assertTrue("Expected ThreatFusionEngine to classify circling low aircraft as patrol", ThreatFusionEngine.isLikelyPatrolAircraft(finalTrack))
    }

    @Test
    fun crowdsourcedParserHandlesGeoJsonAndAlertsArray() {
        val payload = """
            {
              "features": [
                {
                  "type": "Feature",
                  "id": "geo-1",
                  "geometry": { "type": "Point", "coordinates": [-82.991, 39.972] },
                  "properties": { "kind": "POLICE", "subtype": "POLICE_HIDING", "street": "I-71 N" }
                }
              ],
              "alerts": [
                {
                  "uuid": "wz-42",
                  "type": "HAZARD",
                  "subtype": "HAZARD_ON_SHOULDER_CAR_STOPPED",
                  "street": "I-70 E",
                  "location": { "x": -82.985, "y": 39.965 },
                  "confidence": 3,
                  "reliability": 8
                }
              ]
            }
        """.trimIndent()

        val alerts = CrowdsourcedAlertProvider.parseCrowdsourcedJson(payload)
        assertEquals(2, alerts.size)
        assertEquals(ThreatKind.POLICE, alerts[0].kind)
        assertTrue(alerts[0].title.contains("Police Hidden"))
        assertEquals(ThreatKind.STOPPED_VEHICLE, alerts[1].kind)
        assertTrue(alerts[1].title.contains("Stopped Vehicle"))
    }

    @Test
    fun rainViewerMetadataResolvesLatestTimestampAndOverpassParsesMaxspeed() {
        val rvJson = """
            {
              "host": "https://tilecache.rainviewer.com",
              "radar": {
                "past": [
                  { "time": 1700000100, "path": "/v2/radar/oldhash" },
                  { "time": 1700000700, "path": "/v2/radar/a1ce315ad3e2" }
                ]
              }
            }
        """.trimIndent()
        val resolvedNew = WeatherTileResolver.parseRainViewerLatestTileUrl(
            rvJson,
            "{host}{path}/256/{z}/{x}/{y}/2/1_1.png",
        )
        assertEquals("https://tilecache.rainviewer.com/v2/radar/a1ce315ad3e2/256/{z}/{x}/{y}/2/1_1.png", resolvedNew)

        val resolvedLegacy = WeatherTileResolver.parseRainViewerLatestTileUrl(
            rvJson,
            "https://tilecache.rainviewer.com/v2/radar/{ts}/256/{z}/{x}/{y}/2/1_1.png",
        )
        assertEquals("https://tilecache.rainviewer.com/v2/radar/a1ce315ad3e2/256/{z}/{x}/{y}/2/1_1.png", resolvedLegacy)

        val overpassJson = """
            {
              "elements": [
                {
                  "type": "way",
                  "center": { "lat": 39.9612, "lon": -82.9988 },
                  "tags": { "name": "Interstate 71", "maxspeed": "65 mph" }
                }
              ]
            }
        """.trimIndent()
        val road = RoadsAndCamerasProvider.parseOverpassRoadJson(overpassJson, GeoPoint(39.9612, -82.9988))
        assertNotNull(road)
        assertEquals("Interstate 71", road!!.streetName)
        assertEquals(65.0, road.postedSpeedLimitMps!! * MPS_TO_MPH, 0.2)
    }
}
