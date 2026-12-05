package com.openradar.core.data

import com.openradar.core.data.navigation.NavigationDataRepository
import com.openradar.core.data.offline.OfflineRegionPackMeta
import com.openradar.core.data.offline.OfflineRegionPackStore
import com.openradar.core.data.roads.RoadsAndCamerasProvider
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.MPS_TO_MPH
import com.openradar.core.engine.navigation.NavManeuverType
import com.openradar.core.engine.rally.RallySignKind
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NavigationAndOfflineStoreTests {

    @Test
    fun parseNominatimPhotonAndOsrmRoute_extractStepsAndRoundTripsCache() {
        val nomJson = """
            [
              {
                "place_id": 1001,
                "lat": "39.4614",
                "lon": "-82.5356",
                "name": "Hocking Hills State Park",
                "display_name": "Hocking Hills State Park, Logan, Hocking County, Ohio, United States"
              }
            ]
        """.trimIndent()
        val near = GeoPoint(39.9612, -82.9988)
        val nomPlaces = NavigationDataRepository.parseNominatimJson(nomJson, near)
        assertEquals(1, nomPlaces.size)
        assertEquals("Hocking Hills State Park", nomPlaces[0].name)
        assertTrue((nomPlaces[0].distanceMeters ?: 0.0) > 40_000.0)

        val photonJson = """
            {
              "features": [
                {
                  "geometry": { "coordinates": [-83.9185, 35.4664] },
                  "properties": { "osm_id": 222, "name": "Deals Gap", "city": "Robbinsville", "state": "NC" }
                }
              ]
            }
        """.trimIndent()
        val photonPlaces = NavigationDataRepository.parsePhotonJson(photonJson, near)
        assertEquals(1, photonPlaces.size)
        assertEquals("Deals Gap", photonPlaces[0].name)

        val osrmJson = """
            {
              "code": "Ok",
              "routes": [
                {
                  "distance": 1450.5,
                  "duration": 92.0,
                  "geometry": {
                    "type": "LineString",
                    "coordinates": [
                      [-83.0000, 39.9600],
                      [-83.0000, 39.9650],
                      [-82.9940, 39.9650]
                    ]
                  },
                  "legs": [
                    {
                      "steps": [
                        {
                          "name": "N High St",
                          "distance": 555.0,
                          "duration": 38.0,
                          "maneuver": { "type": "depart", "modifier": "straight", "location": [-83.0000, 39.9600] }
                        },
                        {
                          "name": "E Broad St",
                          "distance": 895.5,
                          "duration": 54.0,
                          "maneuver": { "type": "turn", "modifier": "right", "location": [-83.0000, 39.9650] }
                        },
                        {
                          "name": "E Broad St",
                          "distance": 0.0,
                          "duration": 0.0,
                          "maneuver": { "type": "arrive", "location": [-82.9940, 39.9650] }
                        }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val route = NavigationDataRepository.parseOsrmRouteJson(
            rawJson = osrmJson,
            fallbackDestination = GeoPoint(39.9650, -82.9940),
            destinationName = "Broad St",
        )
        assertNotNull(route)
        assertEquals(3, route!!.geometry.size)
        assertEquals(3, route.steps.size)
        assertEquals(NavManeuverType.RIGHT, route.steps[1].maneuver)
        assertEquals(1, route.steps[1].routePointIndex)
        assertEquals("Turn right onto E Broad St", route.steps[1].instruction)

        val tmpDir = Files.createTempDirectory("openradar_nav_cache").toFile()
        try {
            val repo = NavigationDataRepository(File(tmpDir, "route.json"))
            repo.saveCachedRoute(route)
            val loaded = repo.loadCachedRoute()
            assertNotNull(loaded)
            assertEquals(route.destinationName, loaded!!.destinationName)
            assertEquals(route.steps.size, loaded.steps.size)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun offlineRegionPackStore_downloadsPersistsAndServesOfflinePslAndRallyCorridor() {
        val overpassPayload = """
            {
              "elements": [
                {
                  "type": "way",
                  "id": 5001,
                  "tags": { "highway": "secondary", "name": "State Route 374", "maxspeed": "55 mph" },
                  "geometry": [
                    { "lat": 39.4600, "lon": -82.5350 },
                    { "lat": 39.4615, "lon": -82.5350 },
                    { "lat": 39.4630, "lon": -82.5365 }
                  ]
                },
                {
                  "type": "node",
                  "id": 9001,
                  "lat": 39.4615,
                  "lon": -82.5350,
                  "tags": { "highway": "stop" }
                },
                {
                  "type": "node",
                  "id": 9002,
                  "lat": 39.4628,
                  "lon": -82.5362,
                  "tags": { "railway": "level_crossing" }
                }
              ]
            }
        """.trimIndent()

        val fakeClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(overpassPayload.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val tmpDir = Files.createTempDirectory("openradar_offline_regions").toFile()
        try {
            val store = OfflineRegionPackStore(tmpDir, fakeClient)
            val center = GeoPoint(39.4614, -82.5356)
            val pack = store.downloadRoadAndRallyPack("hh1", "Hocking Hills", center, 10.0).getOrThrow()
            assertEquals(1, pack.roads.size)
            assertEquals(2, pack.signs.size)
            assertTrue(pack.signs.any { it.kind == RallySignKind.STOP_SIGN })
            assertTrue(pack.signs.any { it.kind == RallySignKind.RAIL_CROSSING })

            val bounds = OfflineRegionPackStore.computeBoundingBox(center, 10.0)
            store.upsertMeta(
                OfflineRegionPackMeta(
                    id = "hh1",
                    name = "Hocking Hills",
                    centerLat = center.lat,
                    centerLon = center.lon,
                    radiusMiles = 10.0,
                    minLat = bounds.minLat,
                    maxLat = bounds.maxLat,
                    minLon = bounds.minLon,
                    maxLon = bounds.maxLon,
                    hasRallyPack = true,
                    roadCount = pack.roads.size,
                    signCount = pack.signs.size,
                    rallyPackBytes = store.packFileSize("hh1"),
                ),
            )

            // Re-open fresh store instance from disk (simulating offline reboot!)
            val offlineStore = OfflineRegionPackStore(tmpDir)
            val roadsProvider = RoadsAndCamerasProvider(offlinePackStore = offlineStore)
            val matchedRoad = roadsProvider.queryRoadContext(GeoPoint(39.4615, -82.5350))
            assertNotNull("Expected offline road match with zero internet", matchedRoad)
            assertEquals("State Route 374", matchedRoad!!.streetName)
            assertEquals(55.0, matchedRoad.postedSpeedLimitMps!! * MPS_TO_MPH, 0.3)

            val corridor = offlineStore.queryCorridor(GeoPoint(39.4615, -82.5350), 1500.0)
            assertNotNull(corridor)
            assertEquals("Hocking Hills", corridor!!.first)
            assertEquals(1, corridor.second.size)
            assertEquals(2, corridor.third.size)

            offlineStore.deleteRegion("hh1")
            assertTrue(offlineStore.listRegions().isEmpty())
            assertNull(offlineStore.queryCorridor(GeoPoint(39.4615, -82.5350), 1500.0))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
