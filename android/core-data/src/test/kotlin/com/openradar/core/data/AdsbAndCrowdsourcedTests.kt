package com.openradar.core.data

import com.openradar.core.data.adsb.AdsbAircraftProvider
import com.openradar.core.data.adsb.AircraftOrbitTracker
import com.openradar.core.data.crowdsourced.CrowdsourcedAlertProvider
import com.openradar.core.data.overpass.OverpassElementDto
import com.openradar.core.data.overpass.OverpassGeomPtDto
import com.openradar.core.data.overpass.OverpassResponseDto
import com.openradar.core.data.pmtiles.MvtTileDecoder
import com.openradar.core.data.roads.RoadsAndCamerasProvider
import com.openradar.core.data.weather.WeatherTileResolver
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.threat.ThreatFusionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        assertFalse(road.isEstimatedDefault)
    }

    @Test
    fun overpassMs25DividedTrunkInfers65MphStatutoryFallbackAndIgnoresServiceWays() {
        val driver = GeoPoint(32.60756, -89.69690)
        val ms25Payload = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 9999001,
                  "center": { "lat": 32.60758, "lon": -89.69688 },
                  "tags": { "highway": "service", "name": "Farm Driveway" }
                },
                {
                  "type": "way",
                  "id": 9999002,
                  "center": { "lat": 32.60770, "lon": -89.69680 },
                  "tags": { "highway": "unclassified", "name": "Old Carthage Rd" }
                },
                {
                  "type": "way",
                  "id": 13647503,
                  "center": { "lat": 32.62510, "lon": -89.69690 },
                  "tags": {
                    "highway": "trunk",
                    "expressway": "yes",
                    "oneway": "yes",
                    "lanes": "2",
                    "ref": "MS 25",
                    "tiger:reviewed": "no"
                  }
                }
              ]
            }
        """.trimIndent()

        val road = RoadsAndCamerasProvider.parseOverpassRoadJson(ms25Payload, driver)
        assertNotNull(road)
        assertEquals("MS 25", road!!.streetName)
        assertEquals(65.0, road.postedSpeedLimitMps!! * MPS_TO_MPH, 0.2)
        assertTrue(road.isEstimatedDefault)
    }

    @Test
    fun overpassCloserUntaggedCrossRoadNeverOverwritesExplicitHighwayMaxSpeed() {
        val driver = GeoPoint(32.3500, -89.5000)
        val dto = OverpassResponseDto(
            elements = listOf(
                OverpassElementDto(
                    type = "way",
                    id = 101L,
                    center = OverpassGeomPtDto(lat = 32.3672, lon = -89.5000), // ~1.9 km midpoint
                    tags = mapOf(
                        "highway" to "motorway",
                        "name" to "Interstate 20",
                        "maxspeed" to "70 mph",
                    ),
                ),
                OverpassElementDto(
                    type = "way",
                    id = 102L,
                    center = OverpassGeomPtDto(lat = 32.3502, lon = -89.5000), // ~22 m midpoint
                    tags = mapOf(
                        "highway" to "residential",
                        "name" to "Oak Lane",
                    ),
                ),
                OverpassElementDto(
                    type = "way",
                    id = 103L,
                    center = OverpassGeomPtDto(lat = 32.35002, lon = -89.5000), // ~2 m midpoint
                    tags = mapOf(
                        "highway" to "service",
                        "name" to "Rest Area Access",
                    ),
                ),
            ),
        )

        val road = RoadsAndCamerasProvider.parseOverpassRoadDto(dto, driver)
        assertNotNull(road)
        assertEquals("Interstate 20", road!!.streetName)
        assertEquals(70.0, road.postedSpeedLimitMps!! * MPS_TO_MPH, 0.2)
        assertFalse(road.isEstimatedDefault)
    }

    @Test
    fun overpassExactPolylinePrefersRoadDirectlyUnderVehicleOverParallelHighway() {
        val driver = GeoPoint(32.35000, -89.50000)
        val dto = OverpassResponseDto(
            elements = listOf(
                OverpassElementDto(
                    type = "way",
                    id = 201L,
                    // Parallel interstate ~35 m east of driver
                    geometry = listOf(
                        OverpassGeomPtDto(32.34500, -89.49963),
                        OverpassGeomPtDto(32.35500, -89.49963),
                    ),
                    tags = mapOf(
                        "highway" to "motorway",
                        "ref" to "I 20",
                        "maxspeed" to "70 mph",
                    ),
                ),
                OverpassElementDto(
                    type = "way",
                    id = 202L,
                    // Residential street passing 2 m from driver
                    geometry = listOf(
                        OverpassGeomPtDto(32.34900, -89.49998),
                        OverpassGeomPtDto(32.35100, -89.49998),
                    ),
                    tags = mapOf(
                        "highway" to "residential",
                        "name" to "Maple St",
                    ),
                ),
            ),
        )

        val road = RoadsAndCamerasProvider.parseOverpassRoadDto(dto, driver)
        assertNotNull(road)
        assertEquals("Maple St", road!!.streetName)
        assertEquals(25.0, road.postedSpeedLimitMps!! * MPS_TO_MPH, 0.2)
        assertTrue(road.isEstimatedDefault)
    }

    @Test
    fun statutoryDefaultsAndOsmMaxSpeedHelpersCoverRoadClasses() {
        assertEquals(70.0, MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "motorway", "ref" to "I 59"))!! * MPS_TO_MPH, 0.2)
        assertEquals(65.0, MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "trunk", "expressway" to "yes"))!! * MPS_TO_MPH, 0.2)
        assertEquals(55.0, MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "trunk"))!! * MPS_TO_MPH, 0.2)
        assertEquals(55.0, MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "primary"))!! * MPS_TO_MPH, 0.2)
        assertEquals(45.0, MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "secondary"))!! * MPS_TO_MPH, 0.2)
        assertEquals(35.0, MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "tertiary"))!! * MPS_TO_MPH, 0.2)
        assertEquals(25.0, MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "residential"))!! * MPS_TO_MPH, 0.2)
        assertNull(MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "service")))
        assertNull(MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "track")))
        assertEquals(70.0, MvtTileDecoder.parseOsmMaxSpeedMps("US:interstate")!! * MPS_TO_MPH, 0.2)
        assertEquals(
            65.0,
            MvtTileDecoder.parseExplicitMaxSpeedMps(mapOf("oneway" to "yes", "maxspeed:forward" to "65 mph"))!! * MPS_TO_MPH,
            0.2,
        )
        // Urban 4-lane one-way trunk without expressway=yes must NOT guess 65 mph!
        assertEquals(
            55.0,
            MvtTileDecoder.inferStatutorySpeedLimitMps(mapOf("highway" to "trunk", "oneway" to "yes", "lanes" to "4"))!! * MPS_TO_MPH,
            0.2,
        )
        assertEquals(
            45.0,
            MvtTileDecoder.inferStatutorySpeedLimitMps(
                mapOf("highway" to "trunk", "oneway" to "yes", "lanes" to "4", "sidewalk" to "both"),
            )!! * MPS_TO_MPH,
            0.2,
        )
    }

    @Test
    fun overpassOffRoadDriftDoesNotHijackToDistantTrunkOrPerpendicularHighway() {
        val origin = GeoPoint(35.78800, -83.55400)
        // North-South local 35 mph parkway 26 m east of drifted GPS position
        val parkwayPts = listOf(
            origin.offsetBy(26.0, 90.0).offsetBy(-120.0, 0.0),
            origin.offsetBy(26.0, 90.0).offsetBy(120.0, 0.0),
        )
        // North-South untagged trunk expressway 48 m west of drifted GPS position
        val trunkPts = listOf(
            origin.offsetBy(48.0, 270.0).offsetBy(-150.0, 0.0),
            origin.offsetBy(48.0, 270.0).offsetBy(150.0, 0.0),
        )
        // Far motorway 120 m away (must be excluded by 55 m exact-geometry snap cap)
        val farMotorwayPts = listOf(
            origin.offsetBy(120.0, 270.0).offsetBy(-200.0, 0.0),
            origin.offsetBy(120.0, 270.0).offsetBy(200.0, 0.0),
        )

        val dto = OverpassResponseDto(
            elements = listOf(
                OverpassElementDto(
                    type = "way",
                    id = 301L,
                    geometry = farMotorwayPts.map { OverpassGeomPtDto(it.lat, it.lon) },
                    tags = mapOf("highway" to "motorway", "ref" to "I 40", "maxspeed" to "70 mph"),
                ),
                OverpassElementDto(
                    type = "way",
                    id = 302L,
                    geometry = trunkPts.map { OverpassGeomPtDto(it.lat, it.lon) },
                    tags = mapOf("highway" to "trunk", "expressway" to "yes", "ref" to "US 441"),
                ),
                OverpassElementDto(
                    type = "way",
                    id = 303L,
                    geometry = parkwayPts.map { OverpassGeomPtDto(it.lat, it.lon) },
                    tags = mapOf("highway" to "secondary", "name" to "Parkway", "maxspeed" to "35 mph"),
                ),
            ),
        )

        val driftedMatch = RoadsAndCamerasProvider.parseOverpassRoadDto(
            response = dto,
            driverPos = origin,
            headingDeg = 0.0,
        )
        assertNotNull(driftedMatch)
        assertEquals("Parkway", driftedMatch!!.streetName)
        assertEquals(35.0, driftedMatch.postedSpeedLimitMps!! * MPS_TO_MPH, 0.2)
        assertFalse(driftedMatch.isEstimatedDefault)

        // Deep in a large parking lot > 55 m from every exact road -> returns null instead of grabbing distant highway
        val parkingLotPos = origin.offsetBy(90.0, 90.0)
        assertNull(
            RoadsAndCamerasProvider.parseOverpassRoadDto(
                response = dto,
                driverPos = parkingLotPos,
                headingDeg = null,
            ),
        )

        // Overpass heading alignment: driving East on Oak St (3 m away) under N-S Interstate (8 m away) picks Oak St!
        val oakEastPts = listOf(
            origin.offsetBy(3.0, 0.0).offsetBy(-100.0, 90.0),
            origin.offsetBy(3.0, 0.0).offsetBy(100.0, 90.0),
        )
        val interstateNorthPts = listOf(
            origin.offsetBy(8.0, 90.0).offsetBy(-150.0, 0.0),
            origin.offsetBy(8.0, 90.0).offsetBy(150.0, 0.0),
        )
        val overpassDto = OverpassResponseDto(
            elements = listOf(
                OverpassElementDto(
                    type = "way",
                    id = 401L,
                    geometry = interstateNorthPts.map { OverpassGeomPtDto(it.lat, it.lon) },
                    tags = mapOf("highway" to "motorway", "ref" to "I 40", "maxspeed" to "70 mph"),
                ),
                OverpassElementDto(
                    type = "way",
                    id = 402L,
                    geometry = oakEastPts.map { OverpassGeomPtDto(it.lat, it.lon) },
                    tags = mapOf("highway" to "tertiary", "name" to "Oak St", "maxspeed" to "35 mph"),
                ),
            ),
        )
        val underpassMatch = RoadsAndCamerasProvider.parseOverpassRoadDto(
            response = overpassDto,
            driverPos = origin,
            headingDeg = 90.0, // Heading East along Oak St
        )
        assertNotNull(underpassMatch)
        assertEquals("Oak St", underpassMatch!!.streetName)
        assertEquals(35.0, underpassMatch.postedSpeedLimitMps!! * MPS_TO_MPH, 0.2)
    }
}
