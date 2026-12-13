package com.openradar.core.data

import com.openradar.core.data.sabre.SabreBatchAssembler
import com.openradar.core.data.sabre.SabreProtocol
import com.openradar.core.data.sabre.SabreReportType
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.model.ThreatKind
import com.openradar.core.engine.settings.AlertFilterSettings
import com.openradar.core.engine.threat.ThreatFusionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SabreProtocolTests {

    @Test
    fun discoveryHandshakeAndOutboundReportConfirmDiscardEncodeExactSabreV12Fields() {
        val discReq = SabreProtocol.encodeDiscoveryRequest()
        assertTrue(discReq.contains("\"protocol_version\":1"))
        assertTrue(discReq.contains("\"response_action\":\"${SabreProtocol.ACTION_HOST_DISCOVERY_RESPONSE}\""))

        val discRespJson = """
            {
              "id": "app.sabre.wzsabre",
              "name": "WzSabre",
              "package_name": "app.sabre.wzsabre",
              "version": "2.3",
              "supported_sources": [{"id": "waze", "name": "Waze"}],
              "request_action": "app.sabre.wzsabre.REQUEST",
              "report_action": "app.sabre.wzsabre.REPORT",
              "confirm_action": "app.sabre.wzsabre.CONFIRM",
              "discard_action": "app.sabre.wzsabre.DISCARD",
              "shutdown_action": "app.sabre.wzsabre.SHUTDOWN",
              "alternative_startup_activity": "app.sabre.wzsabre.AltStartupActivity",
              "unknown_future_field": true
            }
        """.trimIndent()
        val parsedDisc = SabreProtocol.parseDiscoveryResponse(discRespJson)
        assertNotNull(parsedDisc)
        assertEquals("WzSabre", parsedDisc!!.name)
        assertEquals("2.3", parsedDisc.version)
        assertEquals("app.sabre.wzsabre.REPORT", parsedDisc.reportAction)
        assertEquals("app.sabre.wzsabre.AltStartupActivity", parsedDisc.alternativeStartupActivity)
        assertEquals("waze", parsedDisc.supportedSources.first().id)

        val pos = GeoPoint(39.9612, -82.9988)
        val reportJson = SabreProtocol.encodeReportRequest(
            pos = pos,
            headingDeg = 85.5,
            altitudeMeters = 240.0,
            reportType = SabreReportType.POLICE_HIDING,
            isOpposite = false,
            timeDeltaSeconds = 0,
            test = false,
        )
        assertTrue(reportJson.contains("\"type\":\"POLICE_HIDING\""))
        assertTrue(reportJson.contains("\"heading_deg\":85.5"))
        assertTrue(reportJson.contains("\"altitude_m\":240.0"))
        assertTrue(reportJson.contains("\"is_opposite\":false"))
        assertTrue(reportJson.contains("\"time_delta_s\":0"))
        assertTrue(reportJson.contains("\"test\":false"))

        val confirmJson = SabreProtocol.encodeConfirmRequest(pos, "alert-123/xyz", test = false)
        assertTrue(confirmJson.contains("\"alert_id\":\"alert-123/xyz\""))
        assertTrue(confirmJson.contains("\"test\":false"))

        val discardJson = SabreProtocol.encodeDiscardRequest(pos, "alert-123/xyz", test = true)
        assertTrue(discardJson.contains("\"alert_id\":\"alert-123/xyz\""))
        assertTrue(discardJson.contains("\"test\":true"))
    }

    @Test
    fun multiBatchAssemblerReassemblesOutOfOrderBatchesAndMapsSpecTyposAndHeadings() {
        val assembler = SabreBatchAssembler()
        val nowMs = 1_760_000_000_000L
        val nowSec = (nowMs / 1000L) - 120L

        val batch1Json = """
            {
              "request_id": "req-42",
              "error_message": null,
              "response": {
                "n_batches": 2,
                "batch_id": 1,
                "alerts": [
                  {
                    "alert_source": "waze",
                    "alert_id": "alert-2/bbb",
                    "type": "HARARD_ON_ROAD_CAR_STOPPED",
                    "lat": 39.9700,
                    "lon": -82.9988,
                    "heading_deg": -720.0,
                    "street_name": "I-71 N",
                    "report_ts": $nowSec,
                    "confirm_ts": null
                  }
                ]
              }
            }
        """.trimIndent()

        val batch0Json = """
            {
              "request_id": "req-42",
              "error_message": null,
              "response": {
                "n_batches": 2,
                "batch_id": 0,
                "alerts": [
                  {
                    "alert_source": "waze",
                    "alert_id": "alert-1/aaa",
                    "type": "POLICE_HIDING",
                    "lat": 39.9680,
                    "lon": -82.9988,
                    "heading_deg": 180.0,
                    "street_name": "I-71 S",
                    "report_ts": $nowSec,
                    "confirm_ts": ${nowSec + 60},
                    "n_confirmations": 3,
                    "is_response_accepted": true
                  }
                ]
              }
            }
        """.trimIndent()

        // First arriving batch (1 of 2) waits for batch 0
        assertNull(assembler.onResponse(SabreProtocol.parseFetchResponse(batch1Json)!!, nowMs))

        // Second arriving batch (0 of 2) completes assembly atomically
        val assembled = assembler.onResponse(SabreProtocol.parseFetchResponse(batch0Json)!!, nowMs)
        assertNotNull(assembled)
        assertEquals(2, assembled!!.size)

        val cop = assembled.first { it.sabreAlertId == "alert-1/aaa" }
        assertEquals(ThreatKind.POLICE, cop.kind)
        assertTrue(cop.canVote)
        assertEquals(3, cop.confirmations)
        assertEquals(180.0, cop.headingDeg!!, 0.01)
        assertEquals((nowSec + 60) * 1000L, cop.timestampMs)

        val stopped = assembled.first { it.sabreAlertId == "alert-2/bbb" }
        assertEquals(ThreatKind.STOPPED_VEHICLE, stopped.kind)
        assertNull("Expected -720.0 heading to normalize to null", stopped.headingDeg)
        assertTrue("Missing is_response_accepted defaults to true per SABRE v1.1", stopped.canVote)

        // Verify ThreatFusionEngine preserves sabreAlertId & voting metadata and respects opposite-heading filter
        val driver = GeoPoint(39.9612, -82.9988)
        val threatsAllowOpp = ThreatFusionEngine.fuse(
            driverPos = driver,
            driverBearingDeg = 0.0,
            crowdsourced = assembled,
            filters = AlertFilterSettings(alertPoliceOpposite = true),
            nowMs = nowMs,
        )
        val fusedCop = threatsAllowOpp.first { it.sabreAlertId == "alert-1/aaa" }
        assertTrue(fusedCop.canVote)
        assertEquals(3, fusedCop.confirmations)
        assertTrue(fusedCop.subtitle.contains("Opp"))

        val threatsHideOpp = ThreatFusionEngine.fuse(
            driverPos = driver,
            driverBearingDeg = 0.0,
            crowdsourced = assembled,
            filters = AlertFilterSettings(alertPoliceOpposite = false),
            nowMs = nowMs,
        )
        assertFalse(threatsHideOpp.any { it.sabreAlertId == "alert-1/aaa" })
    }

    @Test
    fun parseFetchResponseToleratesNullDefaultedFieldsAndFloatTimestampsFromWzSabre() {
        val nowMs = 1_760_000_000_000L
        val reportSec = (nowMs / 1000L) - 90L
        val rawJson = """
            {
              "request_id": "req-nulls",
              "error_message": null,
              "response": {
                "n_batches": 1,
                "batch_id": 0,
                "alerts": [
                  {
                    "alert_source": null,
                    "alert_id": "wz-999",
                    "type": "ACCIDENT_MAJOR",
                    "lat": 33.5501,
                    "lon": -86.6502,
                    "heading_deg": null,
                    "street_name": "I-59 N",
                    "report_ts": $reportSec.0,
                    "confirm_ts": 0,
                    "n_confirmations": null,
                    "is_response_accepted": null,
                    "speed_limit": null
                  }
                ]
              }
            }
        """.trimIndent()

        val parsed = SabreProtocol.parseFetchResponse(rawJson)
        assertNotNull("Null defaulted fields from wzSabre must not drop the response", parsed)
        val assembler = SabreBatchAssembler()
        val alerts = assembler.onResponse(parsed!!, nowMs)
        assertNotNull(alerts)
        assertEquals(1, alerts!!.size)
        val acc = alerts.single()
        assertEquals(ThreatKind.ACCIDENT, acc.kind)
        assertEquals("wz-999", acc.sabreAlertId)
        assertNull(acc.headingDeg)
        assertEquals(reportSec * 1000L, acc.timestampMs)
    }
}
