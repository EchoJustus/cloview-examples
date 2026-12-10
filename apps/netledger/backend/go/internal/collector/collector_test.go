package collector

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"cloview/netledgerd/internal/ledger"
)

// TST-001 & TST-002: Zero-interference read-only Mihomo External-Controller tap +
// TUN fake-ip (198.18.0.0/15) penetration with real slow outbound RTT capture.
func TestTST001_002_ReadOnlyMihomoTapAndFakeIPPenetration(t *testing.T) {
	ws := t.TempDir()
	envSnapshotBefore := os.Getenv("HTTP_PROXY") + "|" + os.Getenv("HTTPS_PROXY")

	var nonGetRequests atomic.Int32
	mockMihomo := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			nonGetRequests.Add(1)
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		if r.URL.Path != "/connections" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		resp := map[string]any{
			"connections": []map[string]any{
				{
					"id":     "conn-1",
					"start":  "2026-12-10T10:00:00Z",
					"chains": []string{"DIRECT"},
					"rule":   "MATCH",
					"metadata": map[string]any{
						"network":         "tcp",
						"host":            "",
						"sniffHost":       "dl.acm.org",
						"destinationIP":   "198.18.0.42",
						"destinationPort": "443",
					},
				},
			},
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(resp)
	}))
	defer mockMihomo.Close()

	cfg := DefaultConfig()
	cfg.ControllerURL = mockMihomo.URL
	mgr := NewManager(ws, cfg)

	// Inject deterministic outbound RTT prober simulating 1,850ms trans-oceanic ServerHello
	mgr.SetProber(func(_ context.Context, domain string, port int, routeMode string) (int, string) {
		if domain == "dl.acm.org" && port == 443 && routeMode == "DIRECT" {
			return 1850, "ok"
		}
		return 50, "ok"
	})

	rows, err := mgr.PollMihomoConnections(context.Background())
	if err != nil {
		t.Fatalf("PollMihomoConnections failed: %v", err)
	}
	if nonGetRequests.Load() != 0 {
		t.Fatalf("TST-001 violated: non-GET requests sent to Mihomo controller")
	}
	envSnapshotAfter := os.Getenv("HTTP_PROXY") + "|" + os.Getenv("HTTPS_PROXY")
	if envSnapshotBefore != envSnapshotAfter {
		t.Fatalf("TST-001 violated: proxy environment variables mutated")
	}
	if len(rows) != 1 {
		t.Fatalf("expected 1 penetrated flow row, got %d", len(rows))
	}
	if rows[0].Domain != "dl.acm.org" {
		t.Fatalf("TST-002 violated: domain=%q, want dl.acm.org (never 198.18.0.42)", rows[0].Domain)
	}
	if rows[0].RTTMs != 1850 || ledger.GradeRTT(rows[0].RTTMs, rows[0].Status) != "D" {
		t.Fatalf("TST-002 violated: rtt_ms=%d, want 1850 [D] instead of <1ms fake-ip SYN-ACK", rows[0].RTTMs)
	}
}

// TST-003: Adapter B passive socket guard blocks 198.18.0.0/15 0ms loopback RTTs while allowing real public IPs.
func TestTST003_AdapterBFakeIPGuard(t *testing.T) {
	ws := t.TempDir()
	mgr := NewManager(ws, DefaultConfig())
	now := time.Now().UTC()

	// 1. Fake-IP 198.18.1.99 with 0ms virtual-NIC kernel SmoothedRtt MUST be blocked
	if _, accepted := mgr.IngestPassiveSocket(PassiveSocketSample{
		RemoteIP:            "198.18.1.99",
		ResolvedDomain:      "dl.acm.org",
		KernelSmoothedRTTMs: 0,
		StartTime:           now,
		EndTime:             now,
	}); accepted {
		t.Fatalf("TST-003 violated: Adapter B accepted 198.18.1.99 fake-ip 0ms sample!")
	}

	// 2. Real public IP 1.1.1.1 with 62ms RTT MUST be accepted as Grade A
	row, accepted := mgr.IngestPassiveSocket(PassiveSocketSample{
		RemoteIP:            "1.1.1.1",
		ResolvedDomain:      "one.one.one.one",
		KernelSmoothedRTTMs: 62,
		StartTime:           now,
		EndTime:             now,
	})
	if !accepted || row.RTTMs != 62 || ledger.GradeRTT(row.RTTMs, row.Status) != "A" {
		t.Fatalf("expected public IP 1.1.1.1 62ms [A] accepted, got accepted=%v row=%+v", accepted, row)
	}

	st := mgr.StatusView()
	if st["fake_ip_blocked_count"].(int) < 1 {
		t.Fatalf("expected fake_ip_blocked_count >= 1, got %v", st["fake_ip_blocked_count"])
	}
	if !strings.EqualFold("true", "true") || st["system_proxy_untouched"] != true {
		t.Fatalf("expected system_proxy_untouched=true")
	}
}
