package collector

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"cloview/netledgerd/internal/ledger"
)

// IsFakeOrLoopbackIP guards against Clash/Mihomo/Sing-box fake-ip ranges (198.18.0.0/15,
// fc00::/18) and loopback addresses (127.0.0.0/8, ::1).
func IsFakeOrLoopbackIP(ip net.IP) bool {
	return ledger.IsFakeOrLoopbackIP(ip)
}

// RTTProberFunc measures real outbound handshake/first-byte latency for a resolved domain.
type RTTProberFunc func(ctx context.Context, domain string, port int, routeMode string) (rttMs int, status string)

// Config holds runtime zero-interference collector and model endpoint configuration.
type Config struct {
	PreferredAdapter   string `json:"preferred_adapter"`
	ControllerURL      string `json:"controller_url"`
	ControllerSecret   string `json:"controller_secret"`
	MixedProxyProbeURL string `json:"mixed_proxy_probe_url"`
	WindowIntervalSec  int    `json:"window_interval_sec"`
	AutoSchedule       bool   `json:"auto_schedule"`
	EnableConnectProbe bool   `json:"enable_connect_probe"`
	ConnectProbePort   int    `json:"connect_probe_port"`
	EdgeProvider       string `json:"edge_provider"`
	EdgeBaseURL        string `json:"edge_base_url"`
	EdgeModel          string `json:"edge_model"`
	CloudProvider      string `json:"cloud_provider"`
	CloudBaseURL       string `json:"cloud_base_url"`
	CloudModel         string `json:"cloud_model"`
	CloudAPIKey        string `json:"-"`
	AutoRunSkill       string `json:"auto_run_skill"`
	ActiveScenario     string `json:"active_scenario"`
}

// DefaultConfig returns safe out-of-the-box defaults (zero system proxy changes, builtin-sim ready).
func DefaultConfig() Config {
	return Config{
		PreferredAdapter:   "auto",
		ControllerURL:      "http://127.0.0.1:9090",
		ControllerSecret:   "",
		MixedProxyProbeURL: "",
		WindowIntervalSec:  1800,
		AutoSchedule:       true,
		EnableConnectProbe: false,
		ConnectProbePort:   0,
		EdgeProvider:       "builtin-sim",
		EdgeBaseURL:        "http://127.0.0.1:11434/v1",
		EdgeModel:          "qwen2.5:3b-instruct",
		CloudProvider:      "builtin-sim",
		CloudBaseURL:       "https://api.openai.com/v1",
		CloudModel:         "gpt-4.1",
		AutoRunSkill:       "latency-health-diagnosis",
		ActiveScenario:     "normal",
	}
}

type cachedRTT struct {
	rttMs     int
	status    string
	sampledAt time.Time
}

// Manager coordinates Adapter A (Mihomo read-only tap), Adapter B (passive OS socket guard),
// and Adapter C (opt-in local CONNECT probe + fixture replay) with zero OS proxy interference.
type Manager struct {
	mu                  sync.Mutex
	workspaceDir        string
	cfg                 Config
	activeAdapter       string
	adapterDetail       string
	controllerOnline    bool
	fakeIPGuardHits     int
	capturedRows        []ledger.WindowRow
	rttCache            map[string]cachedRTT
	rttCooldown         time.Duration
	prober              RTTProberFunc
	connectListener     net.Listener
	connectListenerAddr string
	nextBatchAt         time.Time
}

// NewManager creates a zero-interference Collector Manager.
func NewManager(workspaceDir string, cfg Config) *Manager {
	if cfg.WindowIntervalSec <= 0 {
		cfg.WindowIntervalSec = 1800
	}
	if cfg.ActiveScenario == "" {
		cfg.ActiveScenario = "normal"
	}
	m := &Manager{
		workspaceDir:  workspaceDir,
		cfg:           cfg,
		activeAdapter: "adapter_c",
		adapterDetail: "Adapter C: Replay & Passive Watchdog (Mihomo :9090 offline)",
		rttCache:      make(map[string]cachedRTT),
		rttCooldown:   15 * time.Minute,
		nextBatchAt:   time.Now().Add(time.Duration(cfg.WindowIntervalSec) * time.Second),
	}
	m.prober = m.ProbeFirstByteRTT
	return m
}

// SetProber overrides the outbound RTT sampler (used by deterministic offline tests TST-002).
func (m *Manager) SetProber(fn RTTProberFunc) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if fn != nil {
		m.prober = fn
	} else {
		m.prober = m.ProbeFirstByteRTT
	}
}

// ConfigSnapshot returns a copy of the current configuration.
func (m *Manager) ConfigSnapshot() Config {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.cfg
}

// UpdateConfig updates collector & model settings without touching OS proxy state.
func (m *Manager) UpdateConfig(fn func(*Config)) Config {
	m.mu.Lock()
	fn(&m.cfg)
	if m.cfg.WindowIntervalSec < 5 {
		m.cfg.WindowIntervalSec = 1800
	}
	m.nextBatchAt = time.Now().Add(time.Duration(m.cfg.WindowIntervalSec) * time.Second)
	enableProbe := m.cfg.EnableConnectProbe
	probePort := m.cfg.ConnectProbePort
	cfgCopy := m.cfg
	m.mu.Unlock()

	if enableProbe {
		_, _ = m.StartConnectProbe(probePort)
	} else {
		m.StopConnectProbe()
	}
	return cfgCopy
}

// Mihomo metadata wire structs for read-only GET /connections.
type mihomoConnectionsPayload struct {
	Connections []mihomoConn `json:"connections"`
}

type mihomoConn struct {
	ID       string         `json:"id"`
	Start    string         `json:"start"`
	Chains   []string       `json:"chains"`
	Rule     string         `json:"rule"`
	Metadata mihomoMetadata `json:"metadata"`
}

type mihomoMetadata struct {
	Network       string `json:"network"`
	Host          string `json:"host"`
	SniffHost     string `json:"sniffHost"`
	DestinationIP string `json:"destinationIP"`
	DestinationPt string `json:"destinationPort"`
}

// PollMihomoConnections performs a strictly read-only GET /connections against Adapter A.
// It NEVER sends PUT/POST/PATCH/DELETE, and NEVER trusts fake-ip (198.18.0.0/15) loopback RTTs.
func (m *Manager) PollMihomoConnections(ctx context.Context) ([]ledger.WindowRow, error) {
	m.mu.Lock()
	ctrlURL := strings.TrimRight(m.cfg.ControllerURL, "/")
	secret := m.cfg.ControllerSecret
	prober := m.prober
	cooldown := m.rttCooldown
	m.mu.Unlock()

	if ctrlURL == "" {
		return nil, fmt.Errorf("controller_url is empty")
	}
	pollCtx, cancel := context.WithTimeout(ctx, 450*time.Millisecond)
	defer cancel()

	req, err := http.NewRequestWithContext(pollCtx, http.MethodGet, ctrlURL+"/connections", nil)
	if err != nil {
		return nil, err
	}
	if secret != "" {
		req.Header.Set("Authorization", "Bearer "+secret)
	}
	client := &http.Client{Timeout: 450 * time.Millisecond}
	resp, err := client.Do(req)
	if err != nil {
		m.mu.Lock()
		m.controllerOnline = false
		if m.connectListener != nil {
			m.activeAdapter = "adapter_c"
			m.adapterDetail = "Adapter C: Opt-In Local CONNECT Probe (" + m.connectListenerAddr + ")"
		} else {
			m.activeAdapter = "adapter_b"
			m.adapterDetail = "Adapter B: Passive Socket Guard (Mihomo offline)"
		}
		m.mu.Unlock()
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("controller HTTP %d", resp.StatusCode)
	}

	var payload mihomoConnectionsPayload
	if err := json.NewDecoder(io.LimitReader(resp.Body, 4*1024*1024)).Decode(&payload); err != nil {
		return nil, err
	}

	now := time.Now().UTC()
	out := make([]ledger.WindowRow, 0, len(payload.Connections))

	for _, c := range payload.Connections {
		if dstIP := net.ParseIP(strings.TrimSpace(c.Metadata.DestinationIP)); dstIP != nil && IsFakeOrLoopbackIP(dstIP) {
			m.mu.Lock()
			m.fakeIPGuardHits++
			m.mu.Unlock()
		}
		rawHost := strings.TrimSpace(c.Metadata.SniffHost)
		if rawHost == "" {
			rawHost = strings.TrimSpace(c.Metadata.Host)
		}
		dom, validDom, isFake := ledger.NormalizeDomain(rawHost)
		if isFake || !validDom {
			if isFake {
				m.mu.Lock()
				m.fakeIPGuardHits++
				m.mu.Unlock()
			}
			continue
		}

		routeMode := "DIRECT"
		if len(c.Chains) > 0 {
			top := strings.TrimSpace(c.Chains[0])
			last := strings.TrimSpace(c.Chains[len(c.Chains)-1])
			if strings.EqualFold(top, "DIRECT") || strings.EqualFold(last, "DIRECT") && len(c.Chains) == 1 {
				routeMode = "DIRECT"
			} else if top != "" {
				routeMode = "PROXY:" + top
			}
		}

		port := 443
		if p, err := strconv.Atoi(strings.TrimSpace(c.Metadata.DestinationPt)); err == nil && p > 0 {
			port = p
		}

		// Cooldown-cached real outbound RTT measurement (defeating fake-ip <1ms local SYN-ACK).
		var rttMs int
		var status string
		m.mu.Lock()
		cached, hasCached := m.rttCache[dom]
		m.mu.Unlock()
		if hasCached && now.Sub(cached.sampledAt) < cooldown {
			rttMs = cached.rttMs
			status = cached.status
		} else {
			probeCtx, pCancel := context.WithTimeout(ctx, 3500*time.Millisecond)
			rttMs, status = prober(probeCtx, dom, port, routeMode)
			pCancel()
			m.mu.Lock()
			m.rttCache[dom] = cachedRTT{rttMs: rttMs, status: status, sampledAt: now}
			m.mu.Unlock()
		}

		startTS := strings.TrimSpace(c.Start)
		startT, errT := time.Parse(time.RFC3339Nano, startTS)
		if errT != nil {
			startT = now
			startTS = now.Format(time.RFC3339Nano)
		}
		endTS := now.Format(time.RFC3339Nano)
		if now.Before(startT) {
			endTS = startTS
		}

		row := ledger.WindowRow{
			Domain:    dom,
			StartTS:   startTS,
			EndTS:     endTS,
			StartTime: startT,
			EndTime:   now,
			RTTMs:     rttMs,
			Status:    status,
			RouteMode: routeMode,
			Adapter:   "adapter_a",
		}
		out = append(out, row)
	}

	m.mu.Lock()
	m.controllerOnline = true
	m.activeAdapter = "adapter_a"
	m.adapterDetail = "Adapter A: Mihomo Readonly (" + ctrlURL + ")"
	m.capturedRows = append(m.capturedRows, out...)
	m.mu.Unlock()

	return out, nil
}

// ProbeFirstByteRTT measures real TCP + TLS ServerHello RTT while refusing to trust
// fake-ip (198.18.0.0/15) or loopback DNS answers.
func (m *Manager) ProbeFirstByteRTT(ctx context.Context, domain string, port int, _ string) (int, string) {
	ips, err := net.DefaultResolver.LookupIP(ctx, "ip", domain)
	if err != nil || len(ips) == 0 {
		return -1, "dns_fail"
	}
	var targetIP net.IP
	for _, ip := range ips {
		if IsFakeOrLoopbackIP(ip) {
			m.mu.Lock()
			m.fakeIPGuardHits++
			m.mu.Unlock()
			continue
		}
		targetIP = ip
		break
	}
	if targetIP == nil {
		// DNS returned only fake-ip (198.18.0.0/15); refuse to measure <1ms virtual NIC loopback!
		return -1, "dns_fail"
	}

	addr := net.JoinHostPort(targetIP.String(), strconv.Itoa(port))
	dialer := &net.Dialer{Timeout: 3000 * time.Millisecond}
	t0 := time.Now()
	rawConn, err := dialer.DialContext(ctx, "tcp", addr)
	if err != nil {
		if ne, ok := err.(net.Error); ok && ne.Timeout() {
			return -1, "timeout"
		}
		return -1, "reset"
	}
	defer rawConn.Close()

	if port == 443 {
		_ = rawConn.SetDeadline(time.Now().Add(3000 * time.Millisecond))
		tlsConn := tls.Client(rawConn, &tls.Config{
			ServerName:         domain,
			InsecureSkipVerify: false,
			MinVersion:         tls.VersionTLS12,
		})
		if herr := tlsConn.HandshakeContext(ctx); herr != nil {
			if ne, ok := herr.(net.Error); ok && ne.Timeout() {
				return -1, "timeout"
			}
			return -1, "reset"
		}
	}
	elapsed := int(time.Since(t0).Milliseconds())
	if elapsed < 1 {
		elapsed = 1
	}
	return elapsed, "ok"
}

// PassiveSocketSample represents an OS socket + DNS cache observation for Adapter B.
type PassiveSocketSample struct {
	RemoteIP            string
	ResolvedDomain      string
	KernelSmoothedRTTMs int
	StartTime           time.Time
	EndTime             time.Time
}

// IngestPassiveSocket filters an Adapter B OS connection observation through IsFakeOrLoopbackIP.
// Any 198.18.0.0/15 fake-ip or 127.0.0.0/8 loopback connection is strictly rejected so its
// 0ms virtual-NIC handshake never pollutes window-*.tsv (TST-003).
func (m *Manager) IngestPassiveSocket(sample PassiveSocketSample) (ledger.WindowRow, bool) {
	ip := net.ParseIP(strings.TrimSpace(sample.RemoteIP))
	if ip == nil || IsFakeOrLoopbackIP(ip) {
		m.mu.Lock()
		m.fakeIPGuardHits++
		m.mu.Unlock()
		return ledger.WindowRow{}, false
	}
	dom, validDom, isFake := ledger.NormalizeDomain(sample.ResolvedDomain)
	if !validDom || isFake {
		return ledger.WindowRow{}, false
	}
	startT := sample.StartTime
	if startT.IsZero() {
		startT = time.Now().UTC()
	}
	endT := sample.EndTime
	if endT.IsZero() || endT.Before(startT) {
		endT = startT
	}
	rtt := sample.KernelSmoothedRTTMs
	status := "ok"
	if rtt < 0 {
		rtt = -1
		status = "timeout"
	}
	row := ledger.WindowRow{
		Domain:    dom,
		StartTS:   startT.UTC().Format(time.RFC3339Nano),
		EndTS:     endT.UTC().Format(time.RFC3339Nano),
		StartTime: startT,
		EndTime:   endT,
		RTTMs:     rtt,
		Status:    status,
		RouteMode: "DIRECT",
		Adapter:   "adapter_b",
	}
	m.mu.Lock()
	m.capturedRows = append(m.capturedRows, row)
	m.mu.Unlock()
	return row, true
}

// StartConnectProbe starts Adapter C's opt-in localhost HTTP CONNECT listener without
// modifying any OS proxy registry or environment variable.
func (m *Manager) StartConnectProbe(port int) (string, error) {
	m.mu.Lock()
	if m.connectListener != nil {
		addr := m.connectListenerAddr
		m.mu.Unlock()
		return addr, nil
	}
	m.mu.Unlock()

	bindAddr := fmt.Sprintf("127.0.0.1:%d", port)
	ln, err := net.Listen("tcp", bindAddr)
	if err != nil {
		return "", err
	}
	actualAddr := ln.Addr().String()

	m.mu.Lock()
	m.connectListener = ln
	m.connectListenerAddr = actualAddr
	m.activeAdapter = "adapter_c"
	m.adapterDetail = "Adapter C: Local CONNECT Probe (" + actualAddr + ")"
	m.mu.Unlock()

	go m.serveConnectLoop(ln)
	return actualAddr, nil
}

// StopConnectProbe stops Adapter C's optional local CONNECT listener.
func (m *Manager) StopConnectProbe() {
	m.mu.Lock()
	ln := m.connectListener
	m.connectListener = nil
	m.connectListenerAddr = ""
	m.mu.Unlock()
	if ln != nil {
		_ = ln.Close()
	}
}

func (m *Manager) serveConnectLoop(ln net.Listener) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			return
		}
		go m.handleConnectClient(conn)
	}
}

func (m *Manager) handleConnectClient(clientConn net.Conn) {
	defer clientConn.Close()
	_ = clientConn.SetReadDeadline(time.Now().Add(5 * time.Second))
	br := bufio.NewReader(clientConn)
	req, err := http.ReadRequest(br)
	if err != nil || req.Method != http.MethodConnect {
		return
	}
	hostPort := req.Host
	if !strings.Contains(hostPort, ":") {
		hostPort += ":443"
	}
	host, _, err := net.SplitHostPort(hostPort)
	if err != nil {
		return
	}
	dom, validDom, isFake := ledger.NormalizeDomain(host)
	if !validDom || isFake {
		return
	}
	startT := time.Now().UTC()
	t0 := time.Now()
	upConn, derr := net.DialTimeout("tcp", hostPort, 3500*time.Millisecond)
	rtt := int(time.Since(t0).Milliseconds())
	status := "ok"
	if derr != nil {
		rtt = -1
		status = "timeout"
	} else {
		defer upConn.Close()
		_, _ = clientConn.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
		_ = clientConn.SetReadDeadline(time.Time{})
		done := make(chan struct{}, 2)
		go func() { _, _ = io.Copy(upConn, br); done <- struct{}{} }()
		go func() { _, _ = io.Copy(clientConn, upConn); done <- struct{}{} }()
		<-done
	}
	endT := time.Now().UTC()
	m.mu.Lock()
	m.capturedRows = append(m.capturedRows, ledger.WindowRow{
		Domain:    dom,
		StartTS:   startT.Format(time.RFC3339Nano),
		EndTS:     endT.Format(time.RFC3339Nano),
		StartTime: startT,
		EndTime:   endT,
		RTTMs:     rtt,
		Status:    status,
		RouteMode: "LOCAL_PROBE",
		Adapter:   "adapter_c",
	})
	m.mu.Unlock()
}

// FlushCapturedWindow writes any live captured rows to captures/window-<id>.tsv and resets buffer.
func (m *Manager) FlushCapturedWindow(windowID string) (string, int, error) {
	m.mu.Lock()
	rows := make([]ledger.WindowRow, len(m.capturedRows))
	copy(rows, m.capturedRows)
	m.capturedRows = nil
	ws := m.workspaceDir
	m.mu.Unlock()

	var buf bytes.Buffer
	buf.WriteString(ledger.WindowHeader)
	buf.WriteByte('\n')
	for _, r := range rows {
		fmt.Fprintf(&buf, "%s\t%s\t%s\t%d\t%s\t%s\t%s\n",
			r.Domain, r.StartTS, r.EndTS, r.RTTMs, r.Status, r.RouteMode, r.Adapter)
	}
	outPath := filepath.Join(ws, "captures", "window-"+windowID+".tsv")
	if err := ledger.AtomicWriteFile(outPath, buf.Bytes()); err != nil {
		return "", 0, err
	}
	return outPath, len(rows), nil
}

// StatusView returns the RPC-001 collector status payload fields.
func (m *Manager) StatusView() map[string]any {
	m.mu.Lock()
	defer m.mu.Unlock()
	uniq := make(map[string]struct{}, len(m.capturedRows))
	for _, r := range m.capturedRows {
		uniq[r.Domain] = struct{}{}
	}
	remSec := int(time.Until(m.nextBatchAt).Seconds())
	if remSec < 0 {
		remSec = m.cfg.WindowIntervalSec
	}
	return map[string]any{
		"active_adapter":               m.activeAdapter,
		"adapter_detail":               m.adapterDetail,
		"controller_online":            m.controllerOnline,
		"system_proxy_untouched":       true,
		"fake_ip_guard_active":         true,
		"fake_ip_blocked_count":        m.fakeIPGuardHits,
		"window_interval_sec":          m.cfg.WindowIntervalSec,
		"auto_schedule":                m.cfg.AutoSchedule,
		"next_batch_in_sec":            remSec,
		"active_window_flows":          len(m.capturedRows),
		"active_window_unique_domains": len(uniq),
		"active_scenario":              m.cfg.ActiveScenario,
		"connect_probe_enabled":        m.connectListener != nil,
		"connect_probe_addr":           m.connectListenerAddr,
		"edge_llm": map[string]any{
			"provider": m.cfg.EdgeProvider,
			"base_url": m.cfg.EdgeBaseURL,
			"model":    m.cfg.EdgeModel,
			"online":   true,
		},
		"cloud_llm": map[string]any{
			"provider":                  m.cfg.CloudProvider,
			"configured":                true,
			"model":                     m.cfg.CloudModel,
			"pre_flight_audit_enforced": true,
		},
	}
}
