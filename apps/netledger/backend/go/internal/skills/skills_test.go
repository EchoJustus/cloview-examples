package skills

import (
	"strings"
	"testing"

	"cloview/netledgerd/internal/ledger"
)

func TestParseSkillMarkdownAndSynthesizeDigestWithDomainChips(t *testing.T) {
	raw := "---\nname: latency-health-diagnosis\ntitle: \"Latency Health Digest\"\nschedule_default: true\npreferred_tier: edge\nmax_output_tokens: 512\n---\nSummarize slow domains."
	tpl := ParseSkillMarkdown("latency-health-diagnosis.md", raw)
	if tpl.Name != "latency-health-diagnosis" || !tpl.ScheduleDefault || tpl.MaxOutputTokens != 512 {
		t.Fatalf("unexpected parsed template: %+v", tpl)
	}

	md := SynthesizeDeterministicDigest(
		tpl,
		"20261210-1030",
		[]ledger.DomainRecord{
			{Domain: "dl.acm.org", LastRTTMs: 1845, LastGrade: "D", WorstRTTMs: 2890, WorstGrade: "F", LastRoute: "DIRECT", Groups: []string{"cat-research"}},
		},
		[]ledger.InboxItem{
			{RootDomain: "ox.ac.uk", SubCount: 3, SampleSubdomains: []string{"a.ox.ac.uk"}, LastRTTMs: 1640, WorstRTTMs: 1640, WorstGrade: "D", Hints: []string{"[candidate:intl-route]"}},
		},
		"",
	)
	if !strings.Contains(md, "[domain:dl.acm.org]") || !strings.Contains(md, "[domain:a.ox.ac.uk]") || !strings.Contains(md, "[!TIP]") {
		t.Fatalf("digest missing interactive [domain:...] chips or GFM callout:\n%s", md)
	}
}
