package main

import (
	"bytes"
	"encoding/binary"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestFanOutSingleflightCacheDeduplicatesRequests(t *testing.T) {
	var upstreamHits atomic.Int32
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstreamHits.Add(1)
		time.Sleep(30 * time.Millisecond)
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ac":[{"hex":"a12345","flight":"TROOP1","lat":39.96,"lon":-83.00,"alt_baro":1800}]}`))
	}))
	defer upstream.Close()

	relay := NewRelayServer(upstream.URL+"/v2/lat/{lat}/lon/{lon}/dist/{dist}", 5*time.Second, upstream.Client())
	ts := httptest.NewServer(relay.Handler())
	defer ts.Close()

	// 12 concurrent drivers within the same 0.25-deg cell should trigger ONLY 1 upstream request!
	var wg sync.WaitGroup
	for i := 0; i < 12; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			resp, err := http.Get(ts.URL + "/v2/lat/39.9612/lon/-82.9988/dist/25")
			if err != nil {
				t.Errorf("req %d failed: %v", idx, err)
				return
			}
			defer resp.Body.Close()
			if resp.StatusCode != http.StatusOK {
				t.Errorf("req %d status=%d", idx, resp.StatusCode)
			}
		}(i)
	}
	wg.Wait()

	if hits := upstreamHits.Load(); hits != 1 {
		t.Fatalf("expected exactly 1 upstream fetch for 12 concurrent drivers, got %d", hits)
	}
}

func TestHealthAndWebSocketFrameHelpers(t *testing.T) {
	relay := NewRelayServer("", 5*time.Second, nil)
	req := httptest.NewRequest(http.MethodGet, "/health", nil)
	rec := httptest.NewRecorder()
	relay.Handler().ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("health status = %d", rec.Code)
	}

	// Verify RFC 6455 known test vector for Sec-WebSocket-Accept
	const rfcKey = "dGhlIHNhbXBsZSBub25jZQ=="
	const expectedAccept = "s3pPLMBiTxaQ9kYGzzhZRbK+xOo="
	if got := computeWebSocketAccept(rfcKey); got != expectedAccept {
		t.Fatalf("accept mismatch: got %q want %q", got, expectedAccept)
	}

	// Verify 16-bit extended length framing
	payload := bytes.Repeat([]byte("A"), 300)
	var buf bytes.Buffer
	if err := writeServerWsTextFrame(&buf, payload); err != nil {
		t.Fatalf("write frame: %v", err)
	}
	raw := buf.Bytes()
	if raw[0] != 0x81 || raw[1] != 126 || binary.BigEndian.Uint16(raw[2:4]) != 300 {
		t.Fatalf("unexpected frame header: %x", raw[:4])
	}
	if !bytes.Equal(raw[4:], payload) {
		t.Fatalf("payload mismatch")
	}
}
