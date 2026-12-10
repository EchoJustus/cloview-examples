package collector

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"cloview/netledgerd/internal/ledger"
)

// DefaultMergeScriptV1 is the initial production window parser & merger script in workspace/scripts/merge_window.go.
// It strictly accepts 7 TSV columns and enforces monotonic worst_rtt_ms & worst_grade.
const DefaultMergeScriptV1 = `package main

// NetLedger Managed Deterministic Window Merge Policy (v1)
// Executed in a scrubbed-env zero-network sandbox subprocess.
//
// Directive: AcceptedColumns=7
// Directive: StripTrailingRulePayload=false
// Directive: MonotonicWorst=true

const (
	AcceptedColumns          = "7"
	StripTrailingRulePayload = false
	MonotonicWorst           = true
)
`

// PatchedMergeScriptV2 is the Cloud-proposed tool_patch supporting upstream proxy v2 8-column
// capture windows (stripping trailing rule_payload metadata) while keeping MonotonicWorst=true.
const PatchedMergeScriptV2 = `package main

// NetLedger Managed Deterministic Window Merge Policy (v2)
// Executed in a scrubbed-env zero-network sandbox subprocess.
//
// Directive: AcceptedColumns=7,8
// Directive: StripTrailingRulePayload=true
// Directive: MonotonicWorst=true

const (
	AcceptedColumns          = "7,8"
	StripTrailingRulePayload = true
	MonotonicWorst           = true
)
`

const skillLatencyHealthMD = `---
name: latency-health-diagnosis
title: "30-Min Latency Health & International Route Diagnosis"
schedule_default: true
preferred_tier: edge
input_scope: current_window
max_output_tokens: 512
---
Analyze the current 30-minute capture window and domain ledger metrics.
Summarize A-F latency distribution, highlight DIRECT D/F slow or failing domains using interactive [domain:<name>] chips, and recommend international routing rules without inventing domains absent from the input.
`

const skillBrowsingFocusMD = `---
name: browsing-focus-digest
title: "Work / Research / Entertainment Focus & Drift Digest"
schedule_default: false
preferred_tier: edge
input_scope: full_ledger_summary
max_output_tokens: 512
---
Group observed domain activity across cat-work, cat-research, cat-game, cat-entertainment, and risk-fraud-ads.
Highlight key domains with [domain:<name>] chips and flag historical worst-latency regressions.
`

const skillUnknownTriageMD = `---
name: unknown-domain-triage
title: "Folded eTLD+1 Inbox & Tracker Risk Triage"
schedule_default: false
preferred_tier: edge
input_scope: current_window
max_output_tokens: 512
---
Review unclassified eTLD+1 roots in inbox-unclassified.tsv, distinguishing CDN subdomain storms, overseas academic sites needing intl-route-needed, and ad/telemetry trackers using [domain:<name>] chips.
`

// ScenarioFixturePath returns the path to one of the 3 built-in replayable capture windows.
func ScenarioFixturePath(workspaceDir, scenario string) string {
	fixturesDir := filepath.Join(workspaceDir, "captures", "fixtures")
	switch strings.ToLower(strings.TrimSpace(scenario)) {
	case "edge_hallucination", "hallucination", "punycode":
		return filepath.Join(fixturesDir, "window-punycode-false-alarm.tsv")
	case "format_drift_patch", "tool_patch", "drift", "v2":
		return filepath.Join(fixturesDir, "window-v2-extra-col.tsv")
	default:
		return filepath.Join(fixturesDir, "window-normal.tsv")
	}
}

// SeedWorkspace populates a rich, realistic initial NetLedger workspace (26 domains across A-F
// grades, 7 groups/*.txt files, 3 skills/*.md templates, scripts/merge_window.go, and 3 one-click
// offline capture window scenarios) whenever workspace/domain-ledger.tsv does not yet exist.
func SeedWorkspace(workspaceDir string) error {
	dirs := []string{
		workspaceDir,
		filepath.Join(workspaceDir, "captures"),
		filepath.Join(workspaceDir, "captures", "fixtures"),
		filepath.Join(workspaceDir, "captures", "quarantine"),
		filepath.Join(workspaceDir, "groups"),
		filepath.Join(workspaceDir, "scripts"),
		filepath.Join(workspaceDir, "scripts", "staging"),
		filepath.Join(workspaceDir, "scripts", "backups"),
		filepath.Join(workspaceDir, "skills"),
		filepath.Join(workspaceDir, "reports"),
		filepath.Join(workspaceDir, "exports"),
		filepath.Join(workspaceDir, "logs"),
	}
	for _, d := range dirs {
		if err := os.MkdirAll(d, 0o755); err != nil {
			return err
		}
	}

	// 1. Seed groups/*.txt if missing
	gm, err := ledger.LoadGroupManager(filepath.Join(workspaceDir, "groups"))
	if err != nil {
		return err
	}
	ledgerPath := filepath.Join(workspaceDir, "domain-ledger.tsv")
	if _, err := os.Stat(ledgerPath); os.IsNotExist(err) {
		initialAssignments := []ledger.GroupAssignment{
			{Domain: "github.com", Groups: []string{"cat-work", "cat-research"}},
			{Domain: "pkg.go.dev", Groups: []string{"cat-work", "cat-research"}},
			{Domain: "clojure.org", Groups: []string{"cat-research"}},
			{Domain: "clojuredocs.org", Groups: []string{"cat-research"}},
			{Domain: "feishu.cn", Groups: []string{"cat-work"}},
			{Domain: "weixin.qq.com", Groups: []string{"cat-work"}},
			{Domain: "tsinghua.edu.cn", Groups: []string{"cat-research"}},
			{Domain: "arxiv.org", Groups: []string{"cat-research", "intl-route-needed"}},
			{Domain: "semanticscholar.org", Groups: []string{"cat-research", "intl-route-needed"}},
			{Domain: "acm.org", Groups: []string{"cat-research", "intl-route-needed"}},
			{Domain: "ieee.org", Groups: []string{"cat-research", "intl-route-needed"}},
			{Domain: "springer.com", Groups: []string{"cat-research", "intl-route-needed"}},
			{Domain: "nature.com", Groups: []string{"cat-research"}},
			{Domain: "openreview.net", Groups: []string{"cat-research", "intl-route-needed"}},
			{Domain: "steamstatic.com", Groups: []string{"cat-game"}},
			{Domain: "steampowered.com", Groups: []string{"cat-game"}},
			{Domain: "bilibili.com", Groups: []string{"cat-entertainment"}},
			{Domain: "netflix.com", Groups: []string{"cat-entertainment", "intl-route-needed"}},
			{Domain: "spotify.com", Groups: []string{"cat-entertainment"}},
			{Domain: "doubleclick.net", Groups: []string{"risk-fraud-ads"}},
			{Domain: "example-ads.net", Groups: []string{"risk-fraud-ads"}},
			{Domain: "adtrack-global.com", Groups: []string{"risk-fraud-ads"}},
			{Domain: "adult-cam-example.xxx", Groups: []string{"risk-adult"}},
		}
		if _, err := gm.ApplyAssignments(initialAssignments); err != nil {
			return err
		}
		if err := gm.SaveAllStandardGroups(); err != nil {
			return err
		}

		// 2. Seed 26 realistic domains across A..F grades
		seeded := []ledger.DomainRecord{
			{Domain: "adult-cam-example.xxx", FirstSeenTS: "2026-12-01T22:10:00Z", LastSeenTS: "2026-12-09T20:10:00Z", LastRTTMs: 490, LastGrade: "C", WorstRTTMs: 910, WorstGrade: "D", SampleCount: 3, FailCount: 0, LastRoute: "DIRECT"},
			{Domain: "api.github.com", FirstSeenTS: "2026-11-02T08:15:00Z", LastSeenTS: "2026-12-09T20:55:00Z", LastRTTMs: 132, LastGrade: "B", WorstRTTMs: 420, WorstGrade: "C", SampleCount: 318, FailCount: 1, LastRoute: "PROXY:HK-IPLC"},
			{Domain: "api.semanticscholar.org", FirstSeenTS: "2026-11-10T11:20:00Z", LastSeenTS: "2026-12-09T20:42:00Z", LastRTTMs: 1480, LastGrade: "D", WorstRTTMs: 2640, WorstGrade: "F", SampleCount: 44, FailCount: 5, LastRoute: "DIRECT"},
			{Domain: "archive.blocked-research.org", FirstSeenTS: "2026-12-08T14:05:00Z", LastSeenTS: "2026-12-09T20:48:00Z", LastRTTMs: -1, LastGrade: "F", WorstRTTMs: -1, WorstGrade: "F", SampleCount: 9, FailCount: 9, LastRoute: "DIRECT"},
			{Domain: "arxiv.org", FirstSeenTS: "2026-11-01T09:00:00Z", LastSeenTS: "2026-12-09T20:51:00Z", LastRTTMs: 168, LastGrade: "B", WorstRTTMs: 1920, WorstGrade: "D", SampleCount: 127, FailCount: 2, LastRoute: "PROXY:SG-Academic"},
			{Domain: "bilibili.com", FirstSeenTS: "2026-11-03T19:30:00Z", LastSeenTS: "2026-12-09T20:25:00Z", LastRTTMs: 34, LastGrade: "A", WorstRTTMs: 110, WorstGrade: "B", SampleCount: 215, FailCount: 0, LastRoute: "DIRECT"},
			{Domain: "cdn.steamstatic.com", FirstSeenTS: "2026-11-05T21:00:00Z", LastSeenTS: "2026-12-09T19:40:00Z", LastRTTMs: 48, LastGrade: "A", WorstRTTMs: 185, WorstGrade: "B", SampleCount: 92, FailCount: 0, LastRoute: "DIRECT"},
			{Domain: "clojure.org", FirstSeenTS: "2026-11-04T10:12:00Z", LastSeenTS: "2026-12-09T20:30:00Z", LastRTTMs: 195, LastGrade: "B", WorstRTTMs: 540, WorstGrade: "C", SampleCount: 64, FailCount: 0, LastRoute: "PROXY:JP-Edge"},
			{Domain: "clojuredocs.org", FirstSeenTS: "2026-11-04T10:15:00Z", LastSeenTS: "2026-12-09T20:32:00Z", LastRTTMs: 224, LastGrade: "B", WorstRTTMs: 610, WorstGrade: "C", SampleCount: 51, FailCount: 0, LastRoute: "PROXY:JP-Edge"},
			{Domain: "dl.acm.org", FirstSeenTS: "2026-11-12T15:10:00Z", LastSeenTS: "2026-12-09T20:38:00Z", LastRTTMs: 1845, LastGrade: "D", WorstRTTMs: 2890, WorstGrade: "F", SampleCount: 28, FailCount: 4, LastRoute: "DIRECT"},
			{Domain: "doubleclick.net", FirstSeenTS: "2026-11-08T12:00:00Z", LastSeenTS: "2026-12-09T20:18:00Z", LastRTTMs: -1, LastGrade: "F", WorstRTTMs: 2750, WorstGrade: "F", SampleCount: 73, FailCount: 61, LastRoute: "DIRECT"},
			{Domain: "feishu.cn", FirstSeenTS: "2026-11-01T08:00:00Z", LastSeenTS: "2026-12-09T20:59:00Z", LastRTTMs: 24, LastGrade: "A", WorstRTTMs: 92, WorstGrade: "B", SampleCount: 840, FailCount: 0, LastRoute: "DIRECT"},
			{Domain: "github.com", FirstSeenTS: "2026-11-01T08:10:00Z", LastSeenTS: "2026-12-09T20:56:00Z", LastRTTMs: 118, LastGrade: "B", WorstRTTMs: 390, WorstGrade: "C", SampleCount: 512, FailCount: 1, LastRoute: "PROXY:HK-IPLC"},
			{Domain: "ieeexplore.ieee.org", FirstSeenTS: "2026-11-14T16:40:00Z", LastSeenTS: "2026-12-09T20:12:00Z", LastRTTMs: 1360, LastGrade: "D", WorstRTTMs: 2410, WorstGrade: "D", SampleCount: 22, FailCount: 2, LastRoute: "DIRECT"},
			{Domain: "mirror.dead-gateway.net", FirstSeenTS: "2026-12-07T09:30:00Z", LastSeenTS: "2026-12-09T19:50:00Z", LastRTTMs: 2940, LastGrade: "F", WorstRTTMs: 3180, WorstGrade: "F", SampleCount: 7, FailCount: 4, LastRoute: "DIRECT"},
			{Domain: "nature.com", FirstSeenTS: "2026-11-18T13:20:00Z", LastSeenTS: "2026-12-09T18:45:00Z", LastRTTMs: 485, LastGrade: "C", WorstRTTMs: 890, WorstGrade: "D", SampleCount: 19, FailCount: 0, LastRoute: "DIRECT"},
			{Domain: "netflix.com", FirstSeenTS: "2026-11-20T21:15:00Z", LastSeenTS: "2026-12-09T19:15:00Z", LastRTTMs: 174, LastGrade: "B", WorstRTTMs: 460, WorstGrade: "C", SampleCount: 37, FailCount: 0, LastRoute: "PROXY:SG-Media"},
			{Domain: "open.spotify.com", FirstSeenTS: "2026-11-21T18:05:00Z", LastSeenTS: "2026-12-09T20:05:00Z", LastRTTMs: 310, LastGrade: "C", WorstRTTMs: 640, WorstGrade: "C", SampleCount: 48, FailCount: 0, LastRoute: "PROXY:HK-IPLC"},
			{Domain: "openreview.net", FirstSeenTS: "2026-11-25T10:50:00Z", LastSeenTS: "2026-12-09T20:44:00Z", LastRTTMs: 1690, LastGrade: "D", WorstRTTMs: 2480, WorstGrade: "D", SampleCount: 31, FailCount: 3, LastRoute: "DIRECT"},
			{Domain: "pixel.adtrack-global.com", FirstSeenTS: "2026-11-19T07:22:00Z", LastSeenTS: "2026-12-09T20:20:00Z", LastRTTMs: 380, LastGrade: "C", WorstRTTMs: 790, WorstGrade: "C", SampleCount: 66, FailCount: 4, LastRoute: "DIRECT"},
			{Domain: "pkg.go.dev", FirstSeenTS: "2026-11-02T09:40:00Z", LastSeenTS: "2026-12-09T20:52:00Z", LastRTTMs: 96, LastGrade: "B", WorstRTTMs: 245, WorstGrade: "B", SampleCount: 145, FailCount: 0, LastRoute: "PROXY:HK-IPLC"},
			{Domain: "Registry.npmjs.org", FirstSeenTS: "2026-11-09T11:00:00Z", LastSeenTS: "2026-12-09T19:55:00Z", LastRTTMs: 62, LastGrade: "A", WorstRTTMs: 210, WorstGrade: "B", SampleCount: 88, FailCount: 0, LastRoute: "DIRECT"},
			{Domain: "springer.com", FirstSeenTS: "2026-11-16T14:30:00Z", LastSeenTS: "2026-12-09T19:20:00Z", LastRTTMs: 920, LastGrade: "D", WorstRTTMs: 1750, WorstGrade: "D", SampleCount: 16, FailCount: 1, LastRoute: "DIRECT"},
			{Domain: "store.steampowered.com", FirstSeenTS: "2026-11-05T21:10:00Z", LastSeenTS: "2026-12-09T19:42:00Z", LastRTTMs: 520, LastGrade: "C", WorstRTTMs: 1340, WorstGrade: "D", SampleCount: 29, FailCount: 1, LastRoute: "DIRECT"},
			{Domain: "telemetry.example-ads.net", FirstSeenTS: "2026-11-11T06:15:00Z", LastSeenTS: "2026-12-09T20:49:00Z", LastRTTMs: 295, LastGrade: "C", WorstRTTMs: 670, WorstGrade: "C", SampleCount: 112, FailCount: 0, LastRoute: "DIRECT"},
			{Domain: "tsinghua.edu.cn", FirstSeenTS: "2026-11-01T08:30:00Z", LastSeenTS: "2026-12-09T20:40:00Z", LastRTTMs: 18, LastGrade: "A", WorstRTTMs: 55, WorstGrade: "A", SampleCount: 194, FailCount: 0, LastRoute: "DIRECT"},
			{Domain: "weixin.qq.com", FirstSeenTS: "2026-11-01T08:05:00Z", LastSeenTS: "2026-12-09T20:58:00Z", LastRTTMs: 31, LastGrade: "A", WorstRTTMs: 78, WorstGrade: "A", SampleCount: 620, FailCount: 0, LastRoute: "DIRECT"},
		}
		for i := range seeded {
			seeded[i].Domain = strings.ToLower(seeded[i].Domain)
			seeded[i].Groups = gm.GroupsForDomain(seeded[i].Domain, nil)
		}
		if err := ledger.SaveLedgerFile(ledgerPath, seeded); err != nil {
			return err
		}

		// 3. Seed initial inbox-unclassified.tsv with 2 unclassified roots ready for interactive triage
		inboxPath := filepath.Join(workspaceDir, "inbox-unclassified.tsv")
		initialInbox := []ledger.InboxItem{
			{
				RootDomain:       "blocked-research.org",
				FirstSeenTS:      "2026-12-08T14:05:00Z",
				SubCount:         1,
				SampleSubdomains: []string{"archive.blocked-research.org"},
				LastRTTMs:        -1,
				WorstRTTMs:       -1,
				WorstGrade:       "F",
				Hints:            []string{"[candidate:intl-route]"},
			},
			{
				RootDomain:       "dead-gateway.net",
				FirstSeenTS:      "2026-12-07T09:30:00Z",
				SubCount:         1,
				SampleSubdomains: []string{"mirror.dead-gateway.net"},
				LastRTTMs:        2940,
				WorstRTTMs:       3180,
				WorstGrade:       "F",
				Hints:            []string{"[candidate:intl-route]"},
			},
		}
		if err := ledger.SaveInboxFile(inboxPath, initialInbox); err != nil {
			return err
		}
	}

	// 4. Seed production merge_window.go script if missing
	scriptPath := filepath.Join(workspaceDir, "scripts", "merge_window.go")
	if _, err := os.Stat(scriptPath); os.IsNotExist(err) {
		if err := ledger.AtomicWriteFile(scriptPath, []byte(DefaultMergeScriptV1)); err != nil {
			return err
		}
	}

	// 5. Seed skills/*.md templates if missing
	skills := map[string]string{
		"latency-health-diagnosis.md": skillLatencyHealthMD,
		"browsing-focus-digest.md":    skillBrowsingFocusMD,
		"unknown-domain-triage.md":    skillUnknownTriageMD,
	}
	for fname, body := range skills {
		p := filepath.Join(workspaceDir, "skills", fname)
		if _, err := os.Stat(p); os.IsNotExist(err) {
			if err := ledger.AtomicWriteFile(p, []byte(body)); err != nil {
				return err
			}
		}
	}

	// 6. Always ensure the 3 one-click replayable capture window fixtures exist
	if err := writeScenarioFixtures(filepath.Join(workspaceDir, "captures", "fixtures")); err != nil {
		return err
	}
	return nil
}

func writeScenarioFixtures(fixturesDir string) error {
	// Scenario 1: "normal" — clean 30-min capture with CDN subdomain storms & DIRECT slow roots
	var normal strings.Builder
	normal.WriteString(ledger.WindowHeader + "\n")
	normal.WriteString("feishu.cn\t2026-12-10T10:00:02Z\t2026-12-10T10:29:55Z\t22\tok\tDIRECT\tadapter_a\n")
	normal.WriteString("github.com\t2026-12-10T10:04:10Z\t2026-12-10T10:05:12Z\t112\tok\tPROXY:HK-IPLC\tadapter_a\n")
	normal.WriteString("dl.acm.org\t2026-12-10T10:08:00Z\t2026-12-10T10:08:04Z\t1790\tok\tDIRECT\tadapter_a\n")
	for i := 1; i <= 8; i++ {
		fmt.Fprintf(&normal, "r%d---sn-a5mekn6z.googlevideo.com\t2026-12-10T10:1%d:00Z\t2026-12-10T10:1%d:30Z\t%d\tok\tPROXY:HK-IPLC\tadapter_a\n",
			i, i%9, i%9, 135+i*4)
	}
	for i := 1; i <= 5; i++ {
		fmt.Fprintf(&normal, "dl%d.huggingface.co\t2026-12-10T10:2%d:00Z\t2026-12-10T10:2%d:15Z\t%d\tok\tDIRECT\tadapter_a\n",
			i, i, i, 1450+i*60)
	}
	normal.WriteString("ads-trk-99.adnetwork.example\t2026-12-10T10:26:10Z\t2026-12-10T10:26:11Z\t315\tok\tDIRECT\tadapter_a\n")
	normal.WriteString("a.ox.ac.uk\t2026-12-10T10:27:00Z\t2026-12-10T10:27:04Z\t1640\tok\tDIRECT\tadapter_a\n")
	normal.WriteString("b.ox.ac.uk\t2026-12-10T10:27:10Z\t2026-12-10T10:27:15Z\t-1\ttimeout\tDIRECT\tadapter_a\n")
	if err := ledger.AtomicWriteFile(filepath.Join(fixturesDir, "window-normal.tsv"), []byte(normal.String())); err != nil {
		return err
	}

	// Scenario 2: "edge_hallucination" — 100% valid IDNA Punycode domains that trigger a
	// simulated 3B Edge false alarm -> Cloud request_audit REJECT_INVALID_REQUEST circuit-break!
	var puny strings.Builder
	puny.WriteString(ledger.WindowHeader + "\n")
	puny.WriteString("xn--fiqs8s.cn\t2026-12-10T11:02:00Z\t2026-12-10T11:02:01Z\t42\tok\tDIRECT\tadapter_a\n")
	puny.WriteString("xn--efvy88h.co.jp\t2026-12-10T11:06:15Z\t2026-12-10T11:06:16Z\t188\tok\tPROXY:JP-Edge\tadapter_a\n")
	puny.WriteString("xn--mnchen-3ya.de\t2026-12-10T11:11:20Z\t2026-12-10T11:11:23Z\t1320\tok\tDIRECT\tadapter_a\n")
	puny.WriteString("pkg.go.dev\t2026-12-10T11:15:00Z\t2026-12-10T11:15:05Z\t88\tok\tPROXY:HK-IPLC\tadapter_a\n")
	if err := ledger.AtomicWriteFile(filepath.Join(fixturesDir, "window-punycode-false-alarm.tsv"), []byte(puny.String())); err != nil {
		return err
	}

	// Scenario 3: "format_drift_patch" — upstream proxy v2 8-column TSV with trailing rule_payload
	// column failing strict 7-column v1 parser -> Cloud tool_patch staged behind HITL approval!
	var drift strings.Builder
	drift.WriteString(ledger.WindowHeader + "\trule_payload\n")
	drift.WriteString("feishu.cn\t2026-12-10T11:31:00Z\t2026-12-10T11:58:00Z\t25\tok\tDIRECT\tadapter_a\tGEOSITE,cn\n")
	drift.WriteString("api.semanticscholar.org\t2026-12-10T11:35:10Z\t2026-12-10T11:35:14Z\t1540\tok\tDIRECT\tadapter_a\tMATCH,DIRECT\n")
	drift.WriteString("cdn1.cloudflare-ipfs.com\t2026-12-10T11:40:00Z\t2026-12-10T11:40:03Z\t1290\tok\tDIRECT\tadapter_a\tMATCH,DIRECT\n")
	drift.WriteString("cdn2.cloudflare-ipfs.com\t2026-12-10T11:41:00Z\t2026-12-10T11:41:04Z\t-1\ttimeout\tDIRECT\tadapter_a\tMATCH,DIRECT\n")
	if err := ledger.AtomicWriteFile(filepath.Join(fixturesDir, "window-v2-extra-col.tsv"), []byte(drift.String())); err != nil {
		return err
	}
	return nil
}
