package main

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"math"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	defaultListenAddr = "127.0.0.1:8092"
	defaultUpstream   = "https://api.adsb.lol/v2/lat/{lat}/lon/{lon}/dist/{dist}"
	wsMagicGUID       = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
)

type cacheEntry struct {
	payload   []byte
	fetchedAt time.Time
}

type RelayServer struct {
	upstreamTemplate string
	ttl              time.Duration
	httpClient       *http.Client

	mu        sync.RWMutex
	cache     map[string]cacheEntry
	inflight  map[string]chan struct{}
	wsClients int64
}

func NewRelayServer(upstreamTemplate string, ttl time.Duration, client *http.Client) *RelayServer {
	if upstreamTemplate == "" {
		upstreamTemplate = defaultUpstream
	}
	if ttl <= 0 {
		ttl = 5 * time.Second
	}
	if client == nil {
		client = &http.Client{Timeout: 8 * time.Second}
	}
	return &RelayServer{
		upstreamTemplate: upstreamTemplate,
		ttl:              ttl,
		httpClient:       client,
		cache:            make(map[string]cacheEntry),
		inflight:         make(map[string]chan struct{}),
	}
}

// quantizeCell snaps driver lat/lon onto a ~0.25-degree grid (~15 nm) so nearby OpenRadar
// clients share a single cached upstream ADS-B fetch instead of hammering upstream servers.
func quantizeCell(lat, lon float64, distNm int) (string, float64, float64, int) {
	qLat := math.Round(lat*4.0) / 4.0
	qLon := math.Round(lon*4.0) / 4.0
	if distNm < 10 {
		distNm = 10
	}
	if distNm > 100 {
		distNm = 100
	}
	// Expand quantized radius slightly to guarantee full coverage of every driver in the cell
	qDist := ((distNm + 14) / 15) * 15
	key := fmt.Sprintf("%.2f:%.2f:%d", qLat, qLon, qDist)
	return key, qLat, qLon, qDist
}

func (s *RelayServer) FetchArea(lat, lon float64, distNm int) ([]byte, error) {
	key, qLat, qLon, qDist := quantizeCell(lat, lon, distNm)

	for {
		s.mu.RLock()
		entry, ok := s.cache[key]
		if ok && time.Since(entry.fetchedAt) < s.ttl {
			s.mu.RUnlock()
			return entry.payload, nil
		}
		waitCh, busy := s.inflight[key]
		s.mu.RUnlock()

		if busy {
			<-waitCh
			continue
		}

		// Acquire singleflight ownership for this cell
		s.mu.Lock()
		if entry, ok := s.cache[key]; ok && time.Since(entry.fetchedAt) < s.ttl {
			s.mu.Unlock()
			return entry.payload, nil
		}
		if waitCh, busy := s.inflight[key]; busy {
			s.mu.Unlock()
			<-waitCh
			continue
		}
		done := make(chan struct{})
		s.inflight[key] = done
		s.mu.Unlock()

		payload, err := s.fetchUpstream(qLat, qLon, qDist)

		s.mu.Lock()
		if err == nil {
			s.cache[key] = cacheEntry{payload: payload, fetchedAt: time.Now()}
			// Opportunistic prune if cache grows large
			if len(s.cache) > 512 {
				cutoff := time.Now().Add(-s.ttl * 6)
				for k, v := range s.cache {
					if v.fetchedAt.Before(cutoff) {
						delete(s.cache, k)
					}
				}
			}
		}
		delete(s.inflight, key)
		close(done)
		s.mu.Unlock()

		if err != nil {
			// Return stale entry if available during transient upstream blip
			s.mu.RLock()
			stale, hasStale := s.cache[key]
			s.mu.RUnlock()
			if hasStale && time.Since(stale.fetchedAt) < 30*time.Second {
				return stale.payload, nil
			}
			return nil, err
		}
		return payload, nil
	}
}

func (s *RelayServer) fetchUpstream(lat, lon float64, distNm int) ([]byte, error) {
	u := strings.ReplaceAll(s.upstreamTemplate, "{lat}", fmt.Sprintf("%.4f", lat))
	u = strings.ReplaceAll(u, "{lon}", fmt.Sprintf("%.4f", lon))
	u = strings.ReplaceAll(u, "{dist}", strconv.Itoa(distNm))
	u = strings.ReplaceAll(u, "{distNm}", strconv.Itoa(distNm))

	req, err := http.NewRequest(http.MethodGet, u, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "OpenRadar-ADSB-Relay/1.0")
	resp, err := s.httpClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("upstream status %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 4<<20))
}

func (s *RelayServer) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/health", s.handleHealth)
	mux.HandleFunc("/v2/", s.handleV2Point)
	mux.HandleFunc("/ws", s.handleWebSocket)
	return withCORS(mux)
}

func withCORS(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Access-Control-Allow-Origin", "*")
		w.Header().Set("Access-Control-Allow-Methods", "GET, OPTIONS")
		w.Header().Set("Access-Control-Allow-Headers", "Content-Type")
		if r.Method == http.MethodOptions {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func (s *RelayServer) handleHealth(w http.ResponseWriter, r *http.Request) {
	s.mu.RLock()
	cells := len(s.cache)
	ws := s.wsClients
	s.mu.RUnlock()
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"ok":          true,
		"cachedCells": cells,
		"wsClients":   ws,
		"ttlSeconds":  int(s.ttl.Seconds()),
	})
}

// handleV2Point supports `/v2/lat/{lat}/lon/{lon}/dist/{dist}` (adsb.lol / airplanes.live drop-in compatible).
func (s *RelayServer) handleV2Point(w http.ResponseWriter, r *http.Request) {
	parts := strings.Split(strings.Trim(r.URL.Path, "/"), "/")
	if len(parts) != 7 || parts[0] != "v2" || parts[1] != "lat" || parts[3] != "lon" || parts[5] != "dist" {
		http.Error(w, "expected /v2/lat/{lat}/lon/{lon}/dist/{dist}", http.StatusBadRequest)
		return
	}
	lat, err1 := strconv.ParseFloat(parts[2], 64)
	lon, err2 := strconv.ParseFloat(parts[4], 64)
	dist, err3 := strconv.Atoi(parts[6])
	if err1 != nil || err2 != nil || err3 != nil || lat < -90 || lat > 90 || lon < -180 || lon > 180 {
		http.Error(w, "invalid coordinates or dist", http.StatusBadRequest)
		return
	}

	data, err := s.FetchArea(lat, lon, dist)
	if err != nil {
		http.Error(w, "upstream unavailable: "+err.Error(), http.StatusBadGateway)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", fmt.Sprintf("public, max-age=%d", int(s.ttl.Seconds())))
	_, _ = w.Write(data)
}

// handleWebSocket provides a zero-dependency RFC 6455 WebSocket push stream for OpenRadar clients.
// Connect: wss://data.yourdomain.com/adsb/ws?lat=39.96&lon=-83.00&dist=25
func (s *RelayServer) handleWebSocket(w http.ResponseWriter, r *http.Request) {
	if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		http.Error(w, "websocket upgrade required", http.StatusUpgradeRequired)
		return
	}
	key := strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key"))
	if key == "" {
		http.Error(w, "missing Sec-WebSocket-Key", http.StatusBadRequest)
		return
	}
	lat, _ := strconv.ParseFloat(r.URL.Query().Get("lat"), 64)
	lon, _ := strconv.ParseFloat(r.URL.Query().Get("lon"), 64)
	dist, err := strconv.Atoi(r.URL.Query().Get("dist"))
	if err != nil || dist <= 0 {
		dist = 25
	}

	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "hijacking unsupported", http.StatusInternalServerError)
		return
	}
	conn, rw, err := hj.Hijack()
	if err != nil {
		return
	}
	defer conn.Close()

	accept := computeWebSocketAccept(key)
	_, _ = rw.WriteString(
		"HTTP/1.1 101 Switching Protocols\r\n" +
			"Upgrade: websocket\r\n" +
			"Connection: Upgrade\r\n" +
			"Sec-WebSocket-Accept: " + accept + "\r\n\r\n",
	)
	if err := rw.Flush(); err != nil {
		return
	}

	s.mu.Lock()
	s.wsClients++
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		s.wsClients--
		s.mu.Unlock()
	}()

	// Optional client position updates via JSON text messages: {"lat":...,"lon":...,"dist":25}
	var posMu sync.RWMutex
	curLat, curLon, curDist := lat, lon, dist
	closed := make(chan struct{})

	go func() {
		defer close(closed)
		for {
			opcode, msg, err := readClientWsFrame(rw.Reader)
			if err != nil || opcode == 0x8 {
				return
			}
			if opcode == 0x1 && len(msg) > 0 {
				var upd struct {
					Lat  float64 `json:"lat"`
					Lon  float64 `json:"lon"`
					Dist int     `json:"dist"`
				}
				if json.Unmarshal(msg, &upd) == nil && upd.Lat != 0 && upd.Lon != 0 {
					posMu.Lock()
					curLat, curLon = upd.Lat, upd.Lon
					if upd.Dist > 0 {
						curDist = upd.Dist
					}
					posMu.Unlock()
				}
			}
		}
	}()

	pushOnce := func() error {
		posMu.RLock()
		la, lo, di := curLat, curLon, curDist
		posMu.RUnlock()
		if la == 0 && lo == 0 {
			return nil
		}
		payload, err := s.FetchArea(la, lo, di)
		if err != nil {
			return nil
		}
		_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		return writeServerWsTextFrame(conn, payload)
	}

	if err := pushOnce(); err != nil {
		return
	}
	ticker := time.NewTicker(s.ttl)
	defer ticker.Stop()

	for {
		select {
		case <-closed:
			return
		case <-ticker.C:
			if err := pushOnce(); err != nil {
				return
			}
		}
	}
}

func computeWebSocketAccept(secKey string) string {
	h := sha1.New()
	_, _ = h.Write([]byte(secKey + wsMagicGUID))
	return base64.StdEncoding.EncodeToString(h.Sum(nil))
}

func writeServerWsTextFrame(w io.Writer, payload []byte) error {
	header := make([]byte, 0, 10)
	header = append(header, 0x81) // FIN=1, opcode=text(1)
	n := len(payload)
	switch {
	case n <= 125:
		header = append(header, byte(n))
	case n <= 65535:
		header = append(header, 126, byte(n>>8), byte(n))
	default:
		header = append(header, 127)
		var lenBuf [8]byte
		binary.BigEndian.PutUint64(lenBuf[:], uint64(n))
		header = append(header, lenBuf[:]...)
	}
	if _, err := w.Write(header); err != nil {
		return err
	}
	_, err := w.Write(payload)
	return err
}

func readClientWsFrame(r *bufio.Reader) (byte, []byte, error) {
	b1, err := r.ReadByte()
	if err != nil {
		return 0, nil, err
	}
	b2, err := r.ReadByte()
	if err != nil {
		return 0, nil, err
	}
	opcode := b1 & 0x0F
	masked := (b2 & 0x80) != 0
	length := uint64(b2 & 0x7F)
	switch length {
	case 126:
		var ext [2]byte
		if _, err := io.ReadFull(r, ext[:]); err != nil {
			return 0, nil, err
		}
		length = uint64(binary.BigEndian.Uint16(ext[:]))
	case 127:
		var ext [8]byte
		if _, err := io.ReadFull(r, ext[:]); err != nil {
			return 0, nil, err
		}
		length = binary.BigEndian.Uint64(ext[:])
	}
	if length > 64*1024 {
		return 0, nil, fmt.Errorf("frame too large")
	}
	var maskKey [4]byte
	if masked {
		if _, err := io.ReadFull(r, maskKey[:]); err != nil {
			return 0, nil, err
		}
	}
	payload := make([]byte, length)
	if _, err := io.ReadFull(r, payload); err != nil {
		return 0, nil, err
	}
	if masked {
		for i := range payload {
			payload[i] ^= maskKey[i%4]
		}
	}
	return opcode, payload, nil
}

func main() {
	addr := os.Getenv("LISTEN_ADDR")
	if addr == "" {
		addr = defaultListenAddr
	}
	upstream := os.Getenv("UPSTREAM_URL_TEMPLATE")
	ttlSec := 5
	if v := os.Getenv("POLL_INTERVAL_SEC"); v != "" {
		if parsed, err := strconv.Atoi(v); err == nil && parsed >= 2 {
			ttlSec = parsed
		}
	}
	relay := NewRelayServer(upstream, time.Duration(ttlSec)*time.Second, nil)
	srv := &http.Server{
		Addr:              addr,
		Handler:           relay.Handler(),
		ReadHeaderTimeout: 5 * time.Second,
	}
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		log.Fatalf("listen %s: %v", addr, err)
	}
	log.Printf("OpenRadar ADS-B relay listening on %s (ttl=%ds)", addr, ttlSec)
	log.Fatal(srv.Serve(ln))
}
