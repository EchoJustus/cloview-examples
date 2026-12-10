package plot

import (
	"os"
	"testing"

	"cloview/netledgerd/internal/ledger"
)

func TestRenderGradeBarsAndTopSlowDomainsPNGAndCoordmap(t *testing.T) {
	outDir := t.TempDir()
	records := []ledger.DomainRecord{
		{Domain: "feishu.cn", LastRTTMs: 25, LastGrade: "A", WorstRTTMs: 80, WorstGrade: "B"},
		{Domain: "github.com", LastRTTMs: 120, LastGrade: "B", WorstRTTMs: 390, WorstGrade: "C"},
		{Domain: "nature.com", LastRTTMs: 480, LastGrade: "C", WorstRTTMs: 890, WorstGrade: "D"},
		{Domain: "dl.acm.org", LastRTTMs: 1845, LastGrade: "D", WorstRTTMs: 2890, WorstGrade: "F"},
		{Domain: "blocked.example.org", LastRTTMs: -1, LastGrade: "F", WorstRTTMs: -1, WorstGrade: "F"},
	}

	for _, kind := range []string{"grade_bars", "rtt_top_domains"} {
		res, err := Render(outDir, records, RenderRequest{
			Plot:    kind,
			Width:   460,
			Height:  210,
			Scale:   2,
			Options: map[string]any{"theme": "dark", "selected_grade": "ALL"},
		})
		if err != nil {
			t.Fatalf("Render(%s) error: %v", kind, err)
		}
		if res.WidthPx != 920 || res.HeightPx != 420 {
			t.Fatalf("unexpected 2x dimensions: %dx%d", res.WidthPx, res.HeightPx)
		}
		raw, err := os.ReadFile(res.Path)
		if err != nil || len(raw) < 64 {
			t.Fatalf("PNG file missing or empty: %v", err)
		}
		// Verify 8-byte PNG signature
		sig := []byte{137, 80, 78, 71, 13, 10, 26, 10}
		for i, b := range sig {
			if raw[i] != b {
				t.Fatalf("invalid PNG header byte %d: got %d, want %d", i, raw[i], b)
			}
		}
		if len(res.Coordmap.Panels) != 1 || len(res.Coordmap.Panels[0].Items) != 5 {
			t.Fatalf("expected 1 panel with 5 clickable bar items for %s, got %+v", kind, res.Coordmap)
		}
	}
}
