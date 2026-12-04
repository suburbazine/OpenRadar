package com.openradar.core.engine

import com.openradar.core.engine.geojson.HudGeoJsonBuilder
import com.openradar.core.engine.kinematics.KinematicInterpolator
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.GpsHealthState
import com.openradar.core.engine.model.GpsSourceKind
import com.openradar.core.engine.model.LocationSample
import com.openradar.core.engine.model.MILE_TO_METERS
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KinematicInterpolatorTests {

    @Test
    fun smoothInterpolation_handlesHeadingWrapAroundShortestPath() {
        val interp = KinematicInterpolator()
        val t0 = 10_000_000_000L
        interp.onSample(
            LocationSample(
                position = GeoPoint(40.0, -83.0),
                speedMps = 25.0,
                bearingDeg = 355.0,
                hasBearing = true,
                accuracyM = 1.0,
                elapsedRealtimeNanos = t0,
                source = GpsSourceKind.RACEBOX_BLE,
                updateRateHz = 25.0,
            ),
            GpsHealthState.RACEBOX_LOCK,
        )
        // Turn clockwise across North to 5 degrees
        interp.onSample(
            LocationSample(
                position = GeoPoint(40.0001, -83.0),
                speedMps = 25.0,
                bearingDeg = 5.0,
                hasBearing = true,
                accuracyM = 1.0,
                elapsedRealtimeNanos = t0 + 40_000_000L,
                source = GpsSourceKind.RACEBOX_BLE,
                updateRateHz = 25.0,
            ),
            GpsHealthState.RACEBOX_LOCK,
        )

        val mid = interp.sampleAt(t0 + 56_000_000L)
        assertNotNull(mid)
        // Bearing must pass near North (355..360 or 0..5), NEVER swing south around 180 deg!
        val b = mid!!.bearingDeg
        assertTrue("Expected heading near North, got $b", b >= 354.5 || b <= 5.5)
    }

    @Test
    fun stationaryVehicle_holdsHeadingWithoutJitterSpin() {
        val interp = KinematicInterpolator()
        val t0 = 1_000_000_000L
        interp.onSample(
            LocationSample(
                position = GeoPoint(40.0, -83.0),
                speedMps = 18.0,
                bearingDeg = 120.0,
                hasBearing = true,
                accuracyM = 2.0,
                elapsedRealtimeNanos = t0,
                source = GpsSourceKind.SYSTEM_GPS,
                updateRateHz = 1.0,
            ),
            GpsHealthState.SYSTEM_LOCK,
        )
        // Stop at traffic light with wild bogus bearing 310 deg
        interp.onSample(
            LocationSample(
                position = GeoPoint(40.0, -83.0),
                speedMps = 0.2,
                bearingDeg = 310.0,
                hasBearing = true,
                accuracyM = 4.0,
                elapsedRealtimeNanos = t0 + 1_000_000_000L,
                source = GpsSourceKind.SYSTEM_GPS,
                updateRateHz = 1.0,
            ),
            GpsHealthState.SYSTEM_LOCK,
        )

        val pose = interp.sampleAt(t0 + 1_500_000_000L)!!
        assertTrue("Should hold 120 deg heading while stopped, got ${pose.bearingDeg}",
            kotlin.math.abs(pose.bearingDeg - 120.0) < 0.5)
    }

    @Test
    fun teleportJumpOver250m_snapsImmediately() {
        val interp = KinematicInterpolator(teleportSnapMeters = 250.0)
        val t0 = 1_000_000_000L
        interp.onSample(
            LocationSample(GeoPoint(40.0, -83.0), 20.0, 0.0, true, 2.0, 0.0, t0, GpsSourceKind.SYSTEM_GPS, 1.0),
            GpsHealthState.SYSTEM_LOCK,
        )
        val farPoint = GeoPoint(40.05, -83.0) // ~5.5 km away
        interp.onSample(
            LocationSample(farPoint, 20.0, 0.0, true, 2.0, 0.0, t0 + 1_000_000_000L, GpsSourceKind.SYSTEM_GPS, 1.0),
            GpsHealthState.SYSTEM_LOCK,
        )
        val pose = interp.sampleAt(t0 + 1_016_000_000L)!!
        assertTrue("Should snap close to farPoint", pose.position.distanceMetersTo(farPoint) < 15.0)
    }

    @Test
    fun geoJsonBuilders_produceValidDriverAndRingsCollections() {
        val interp = KinematicInterpolator()
        val t0 = 1_000_000_000L
        interp.onSample(
            LocationSample(GeoPoint(40.0, -83.0), 30.0, 90.0, true, 1.0, 0.0, t0, GpsSourceKind.RACEBOX_BLE, 25.0),
            GpsHealthState.RACEBOX_LOCK,
        )
        val pose = interp.sampleAt(t0 + 16_000_000L)!!
        val puck = HudGeoJsonBuilder.buildDriverPuckFeature(pose)
        val rings = HudGeoJsonBuilder.buildRangeRingsGeoJson(
            pose.position,
            listOf(0.5 * MILE_TO_METERS, 1.0 * MILE_TO_METERS),
            segments = 32,
        )
        assertTrue(puck.contains(""""type":"FeatureCollection""""))
        assertTrue(puck.contains(""""bearing":"""))
        assertTrue(rings.contains(""""LineString""""))
        assertTrue(rings.contains(""""ringIndex":1"""))
    }
}
