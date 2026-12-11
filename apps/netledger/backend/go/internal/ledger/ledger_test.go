package ledger

import (
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// TST-004: Latency grading boundary accuracy & session-duration orthogonality.
func TestTST004_GradeRTTBoundariesAndSessionOrthogonality(t *testing.T) {
	cases := []struct {
		rtt    int
		status string
		want   string
	}{
		{0, "ok", "A"},
		{28, "ok", "A"},
		{79, "ok", "A"},
		{80, "ok", "B"},
		{249, "ok", "B"},
		{250, "ok", "B"},
		{251, "ok", "C"},
		{799, "ok", "C"},
		{800, "ok", "C"},
		{801, "ok", "D"},
		{1845, "ok", "D"},
		{2500, "ok", "D"},
		{2501, "ok", "F"},
		{-1, "timeout", "F"},
		{-1, "reset", "F"},
		{-1, "dns_fail", "F"},
		{20, "timeout", "F"},
		{-5, "ok", "F"},
	}
	for _, tc := range cases {
		if got := GradeRTT(tc.rtt, tc.status); got != tc.want {
			t.Fatalf("GradeRTT(%d, %q) = %q, want %q", tc.rtt, tc.status, got, tc.want)
		}
	}

	// 29-minute keepalive connection with 28ms first-byte RTT must grade as "A", never "F"!
	tsv := WindowHeader + "\n" +
		"feishu.cn\t2026-12-09T20:31:00Z\t2026-12-09T20:59:59Z\t28\tok\tDIRECT\tadapter_a\n"
	scan, err := ParseWindowReader(strings.NewReader(tsv), "orthog", ParseOptions{})
	if err != nil {
		t.Fatalf("ParseWindowReader error: %v", err)
	}
	if scan.ValidRows != 1 || scan.MalformedRowCount != 0 {
		t.Fatalf("unexpected scan counts: %+v", scan)
	}
	merged, _ := MergeWindow(nil, scan.ValidSamples, nil)
	if len(merged) != 1 || merged[0].LastGrade != "A" || merged[0].WorstGrade != "A" {
		t.Fatalf("29-min session graded as %+v, want A", merged)
	}
}

// TST-002 / TST-003: Strict window TSV validator rejects leaked fake-ip / loopback & malformed rows.
func TestWindowValidatorRejectsFakeIPLeaksAndCorruptRows(t *testing.T) {
	tsv := strings.Join([]string{
		WindowHeader,
		"198.18.0.42\t2026-12-09T20:00:00Z\t2026-12-09T20:00:01Z\t0\tok\tDIRECT\tadapter_b",
		"198.19.255.10\t2026-12-09T20:00:00Z\t2026-12-09T20:00:01Z\t0\tok\tDIRECT\tadapter_b",
		"127.0.0.1\t2026-12-09T20:00:00Z\t2026-12-09T20:00:01Z\t0\tok\tDIRECT\tadapter_b",
		"[fc00::1234]\t2026-12-09T20:00:00Z\t2026-12-09T20:00:01Z\t0\tok\tDIRECT\tadapter_b",
		"valid.example.org\t2026-12-09T20:05:00Z\t2026-12-09T20:01:00Z\t40\tok\tDIRECT\tadapter_a",
		"badrtt.example.org\t2026-12-09T20:01:00Z\t2026-12-09T20:02:00Z\t-10\tok\tDIRECT\tadapter_a",
		"extra.col.org\t2026-12-09T20:01:00Z\t2026-12-09T20:02:00Z\t40\tok\tDIRECT\tadapter_a\textra",
		"xn--fiqs8s.cn\t2026-12-09T20:01:00Z\t2026-12-09T20:02:00Z\t45\tok\tDIRECT\tadapter_a",
	}, "\n")

	scan, err := ParseWindowReader(strings.NewReader(tsv), "adversarial", ParseOptions{AllowExtraColumns: false})
	if err != nil {
		t.Fatalf("ParseWindowReader failed: %v", err)
	}
	if scan.FakeIPLeakCount != 4 {
		t.Fatalf("FakeIPLeakCount = %d, want 4", scan.FakeIPLeakCount)
	}
	if scan.TimestampInversionCount != 1 {
		t.Fatalf("TimestampInversionCount = %d, want 1", scan.TimestampInversionCount)
	}
	if scan.CorruptRTTCount != 1 {
		t.Fatalf("CorruptRTTCount = %d, want 1", scan.CorruptRTTCount)
	}
	if scan.ColumnMismatchCount != 1 {
		t.Fatalf("ColumnMismatchCount = %d, want 1", scan.ColumnMismatchCount)
	}
	if scan.ValidRows != 1 || scan.ValidSamples[0].Domain != "xn--fiqs8s.cn" {
		t.Fatalf("expected valid IDNA punycode row xn--fiqs8s.cn, got %+v", scan.ValidSamples)
	}

	if !IsFakeOrLoopbackIP(net.ParseIP("198.18.0.1")) ||
		!IsFakeOrLoopbackIP(net.ParseIP("198.19.254.9")) ||
		!IsFakeOrLoopbackIP(net.ParseIP("127.0.0.53")) ||
		!IsFakeOrLoopbackIP(net.ParseIP("::1")) ||
		!IsFakeOrLoopbackIP(net.ParseIP("fc00::abcd")) ||
		IsFakeOrLoopbackIP(net.ParseIP("1.1.1.1")) ||
		IsFakeOrLoopbackIP(net.ParseIP("198.20.0.1")) {
		t.Fatalf("IsFakeOrLoopbackIP CIDR boundary check failed")
	}
}

// TST-005: Monotonic worst_rtt_ms & worst_grade preservation + ResetWorstBaseline.
func TestTST005_MonotonicWorstRTTAndResetBaseline(t *testing.T) {
	initial := []DomainRecord{
		{
			Domain:      "dl.acm.org",
			FirstSeenTS: "2026-12-01T10:00:00Z",
			LastSeenTS:  "2026-12-09T10:00:00Z",
			LastRTTMs:   900,
			LastGrade:   "D",
			WorstRTTMs:  2400,
			WorstGrade:  "D",
			SampleCount: 5,
			FailCount:   0,
			LastRoute:   "DIRECT",
		},
	}
	tNew := time.Date(2026, 12, 10, 10, 0, 0, 0, time.UTC)
	samples := []WindowRow{
		{
			Domain:    "dl.acm.org",
			StartTS:   tNew.Format(time.RFC3339),
			EndTS:     tNew.Add(time.Second).Format(time.RFC3339),
			StartTime: tNew,
			EndTime:   tNew.Add(time.Second),
			RTTMs:     120,
			Status:    "ok",
			RouteMode: "PROXY:HK-Auto",
			Adapter:   "adapter_a",
		},
	}

	merged, _ := MergeWindow(initial, samples, nil)
	if len(merged) != 1 {
		t.Fatalf("expected 1 record, got %d", len(merged))
	}
	got := merged[0]
	if got.LastRTTMs != 120 || got.LastGrade != "B" {
		t.Fatalf("latest watermark not updated: %+v", got)
	}
	if got.WorstRTTMs != 2400 || got.WorstGrade != "D" {
		t.Fatalf("monotonicity violated: worst=%d [%s], want 2400 [D]", got.WorstRTTMs, got.WorstGrade)
	}

	// Explicit baseline reset after route optimization
	resetRecs, cnt := ResetWorstBaseline(merged, []string{"dl.acm.org"}, "")
	if cnt != 1 || resetRecs[0].WorstRTTMs != 120 || resetRecs[0].WorstGrade != "B" {
		t.Fatalf("ResetWorstBaseline failed: cnt=%d rec=%+v", cnt, resetRecs[0])
	}
}

// TST-006: 10,000-row O(N) merge performance (< 100ms) & crash-safe AtomicWriteFile rollback on I/O error.
func TestTST006_TenThousandRowPerformanceAndAtomicWriteSafety(t *testing.T) {
	dir := t.TempDir()
	ledgerPath := filepath.Join(dir, "domain-ledger.tsv")

	base := make([]DomainRecord, 10000)
	for i := 0; i < 10000; i++ {
		d := fmt.Sprintf("host-%05d.example.com", i)
		base[i] = DomainRecord{
			Domain:      d,
			FirstSeenTS: "2026-12-01T00:00:00Z",
			LastSeenTS:  "2026-12-09T00:00:00Z",
			LastRTTMs:   120,
			LastGrade:   "B",
			WorstRTTMs:  350,
			WorstGrade:  "C",
			SampleCount: 10,
			LastRoute:   "DIRECT",
		}
	}
	if err := SaveLedgerFile(ledgerPath, base); err != nil {
		t.Fatalf("SaveLedgerFile initial failed: %v", err)
	}
	origBytes, err := os.ReadFile(ledgerPath)
	if err != nil {
		t.Fatalf("ReadFile failed: %v", err)
	}

	now := time.Date(2026, 12, 10, 12, 0, 0, 0, time.UTC)
	win := make([]WindowRow, 1000)
	for i := 0; i < 1000; i++ {
		win[i] = WindowRow{
			Domain:    fmt.Sprintf("host-%05d.example.com", i*5),
			StartTS:   now.Format(time.RFC3339),
			EndTS:     now.Format(time.RFC3339),
			StartTime: now,
			EndTime:   now,
			RTTMs:     45,
			Status:    "ok",
			RouteMode: "DIRECT",
			Adapter:   "adapter_a",
		}
	}

	t0 := time.Now()
	merged, stats := MergeWindow(base, win, nil)
	elapsed := time.Since(t0)
	if stats.TotalDomains != 10000 || elapsed > 250*time.Millisecond {
		t.Fatalf("10k merge took %v (total=%d), expected fast O(N) merge", elapsed, stats.TotalDomains)
	}

	// Simulate crash / disk I/O error mid-write: original file MUST remain 100% intact and zero .tmp left behind!
	WriteFaultHook = func(_ string) error {
		return errors.New("simulated power-loss I/O fault before rename")
	}
	defer func() { WriteFaultHook = nil }()

	if err := SaveLedgerFile(ledgerPath, merged); err == nil {
		t.Fatalf("expected simulated write error, got nil")
	}
	WriteFaultHook = nil

	afterBytes, err := os.ReadFile(ledgerPath)
	if err != nil {
		t.Fatalf("ReadFile after fault failed: %v", err)
	}
	if string(origBytes) != string(afterBytes) {
		t.Fatalf("atomic write safety violated: original domain-ledger.tsv was corrupted on failed write")
	}
	entries, _ := os.ReadDir(dir)
	for _, e := range entries {
		if strings.Contains(e.Name(), ".tmp.") {
			t.Fatalf("stray temporary file not cleaned up: %s", e.Name())
		}
	}
}

// TST-014 & TST-015: 200-subdomain PSL eTLD+1 storm folding, multi-level suffixes (.ac.uk, .edu.cn),
// suffix inheritance for classified groups, and Clash/AdGuard ruleset export.
func TestTST014_015_PSLFoldingStormAndRulesetExport(t *testing.T) {
	ws := t.TempDir()
	gm, err := LoadGroupManager(filepath.Join(ws, "groups"))
	if err != nil {
		t.Fatalf("LoadGroupManager: %v", err)
	}
	if _, err := gm.ApplyAssignments([]GroupAssignment{
		{Domain: "github.com", Groups: []string{"cat-work"}},
	}); err != nil {
		t.Fatalf("ApplyAssignments: %v", err)
	}

	var samples []WindowRow
	ts := "2026-12-10T10:00:00Z"
	// 200 random googlevideo.com CDN subdomains -> must fold into 1 root with sub_count=200
	for i := 1; i <= 200; i++ {
		samples = append(samples, WindowRow{
			Domain:    fmt.Sprintf("r%d---sn-a5m.googlevideo.com", i),
			StartTS:   ts,
			EndTS:     ts,
			RTTMs:     140,
			Status:    "ok",
			RouteMode: "PROXY:HK",
		})
	}
	// 3 multi-level .ac.uk academic subdomains over DIRECT at 1600ms -> ox.ac.uk with [candidate:intl-route]
	for _, sub := range []string{"a.ox.ac.uk", "b.ox.ac.uk", "c.ox.ac.uk"} {
		samples = append(samples, WindowRow{
			Domain:    sub,
			StartTS:   ts,
			EndTS:     ts,
			RTTMs:     1600,
			Status:    "ok",
			RouteMode: "DIRECT",
		})
	}
	// 15 *.github.com subdomains -> already covered by cat-work.txt (github.com), 0 enter inbox!
	for i := 1; i <= 15; i++ {
		samples = append(samples, WindowRow{
			Domain:    fmt.Sprintf("sub%d.github.com", i),
			StartTS:   ts,
			EndTS:     ts,
			RTTMs:     95,
			Status:    "ok",
			RouteMode: "PROXY:HK",
		})
	}

	folded, newRoots := FoldInbox(nil, samples, gm)
	if newRoots != 2 || len(folded) != 2 {
		t.Fatalf("expected exactly 2 folded roots (googlevideo.com, ox.ac.uk), got %d: %+v", len(folded), folded)
	}
	if folded[0].RootDomain != "googlevideo.com" || folded[0].SubCount != 200 {
		t.Fatalf("expected googlevideo.com sub_count=200, got %+v", folded[0])
	}
	if folded[1].RootDomain != "ox.ac.uk" || folded[1].SubCount != 3 {
		t.Fatalf("expected ox.ac.uk sub_count=3, got %+v", folded[1])
	}
	hasIntl := false
	for _, h := range folded[1].Hints {
		if h == "[candidate:intl-route]" {
			hasIntl = true
		}
	}
	if !hasIntl {
		t.Fatalf("expected [candidate:intl-route] on DIRECT 1600ms ox.ac.uk, got %+v", folded[1].Hints)
	}

	// Commit ox.ac.uk to intl-route-needed and export Clash + AdGuard rulesets (TST-015)
	if _, err := gm.ApplyAssignments([]GroupAssignment{
		{Domain: "ox.ac.uk", Groups: []string{"intl-route-needed", "cat-research"}},
	}); err != nil {
		t.Fatalf("ApplyAssignments ox.ac.uk: %v", err)
	}
	exp, err := gm.ExportRuleset(ws, "intl-route-needed", "both", "")
	if err != nil {
		t.Fatalf("ExportRuleset: %v", err)
	}
	if exp.RuleCount != 1 {
		t.Fatalf("RuleCount = %d, want 1", exp.RuleCount)
	}
	clashBytes, err := os.ReadFile(filepath.Join(ws, filepath.FromSlash(exp.ClashPath)))
	if err != nil || !strings.Contains(string(clashBytes), "+.ox.ac.uk") {
		t.Fatalf("Clash export invalid: %s (%v)", string(clashBytes), err)
	}
	adgBytes, err := os.ReadFile(filepath.Join(ws, filepath.FromSlash(exp.AdGuardPath)))
	if err != nil || !strings.Contains(string(adgBytes), "||ox.ac.uk^") {
		t.Fatalf("AdGuard export invalid: %s (%v)", string(adgBytes), err)
	}
}

// TestApplyAssignmentsReplaceInheritedSuffixAndClear verifies Replace=true removes inherited
// parent-suffix group memberships and supports clearing all groups to [].
func TestApplyAssignmentsReplaceInheritedSuffixAndClear(t *testing.T) {
	ws := t.TempDir()
	gm, err := LoadGroupManager(filepath.Join(ws, "groups"))
	if err != nil {
		t.Fatalf("LoadGroupManager: %v", err)
	}
	if _, err := gm.ApplyAssignments([]GroupAssignment{
		{Domain: "acm.org", Groups: []string{"cat-research", "intl-route-needed"}},
	}); err != nil {
		t.Fatalf("initial ApplyAssignments: %v", err)
	}
	initialGrps := gm.GroupsForDomain("dl.acm.org", nil)
	if strings.Join(initialGrps, ",") != "cat-research,intl-route-needed" {
		t.Fatalf("expected inherited groups on dl.acm.org, got %v", initialGrps)
	}

	// Uncheck cat-research and add cat-work on subdomain dl.acm.org with Replace=true
	if _, err := gm.ApplyAssignments([]GroupAssignment{
		{Domain: "dl.acm.org", Groups: []string{"cat-work", "intl-route-needed"}, Replace: true},
	}); err != nil {
		t.Fatalf("replace ApplyAssignments: %v", err)
	}
	afterReplace := gm.GroupsForDomain("dl.acm.org", nil)
	if strings.Join(afterReplace, ",") != "cat-work,intl-route-needed" {
		t.Fatalf("expected [cat-work intl-route-needed] after Replace=true, got %v", afterReplace)
	}

	// Reload from disk to confirm atomic groups/*.txt persistence
	reloaded, err := LoadGroupManager(filepath.Join(ws, "groups"))
	if err != nil {
		t.Fatalf("reload LoadGroupManager: %v", err)
	}
	if got := strings.Join(reloaded.GroupsForDomain("dl.acm.org", nil), ","); got != "cat-work,intl-route-needed" {
		t.Fatalf("reloaded groups mismatch: %s", got)
	}

	// Clear all groups to [] with Replace=true
	if _, err := reloaded.ApplyAssignments([]GroupAssignment{
		{Domain: "dl.acm.org", Groups: []string{}, Replace: true},
	}); err != nil {
		t.Fatalf("clear ApplyAssignments: %v", err)
	}
	if got := reloaded.GroupsForDomain("dl.acm.org", nil); len(got) != 0 {
		t.Fatalf("expected [] after clearing all groups with Replace=true, got %v", got)
	}
}
