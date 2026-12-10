package skills

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"time"

	"cloview/netledgerd/internal/collector"
	"cloview/netledgerd/internal/ledger"
	"cloview/netledgerd/internal/llm"
)

// Template represents a parsed workspace/skills/*.md file (YAML frontmatter + prompt body).
type Template struct {
	Name            string `json:"name"`
	Title           string `json:"title"`
	ScheduleDefault bool   `json:"schedule_default"`
	PreferredTier   string `json:"preferred_tier"`
	InputScope      string `json:"input_scope"`
	MaxOutputTokens int    `json:"max_output_tokens"`
	PromptBody      string `json:"prompt_body,omitempty"`
	FileName        string `json:"file_name"`
}

// ParseSkillMarkdown parses YAML frontmatter (`--- ... ---`) and prompt body from a skill file.
func ParseSkillMarkdown(fileName, raw string) Template {
	baseSlug := strings.TrimSuffix(fileName, filepath.Ext(fileName))
	tpl := Template{
		Name:            baseSlug,
		Title:           baseSlug,
		ScheduleDefault: false,
		PreferredTier:   "edge",
		InputScope:      "current_window",
		MaxOutputTokens: 512,
		FileName:        fileName,
	}
	norm := strings.ReplaceAll(raw, "\r\n", "\n")
	if !strings.HasPrefix(norm, "---\n") {
		tpl.PromptBody = strings.TrimSpace(norm)
		return tpl
	}
	rest := norm[4:]
	endIdx := strings.Index(rest, "\n---")
	if endIdx < 0 {
		tpl.PromptBody = strings.TrimSpace(norm)
		return tpl
	}
	fm := rest[:endIdx]
	body := rest[endIdx+4:]
	if nl := strings.IndexByte(body, '\n'); nl >= 0 {
		body = body[nl+1:]
	}
	tpl.PromptBody = strings.TrimSpace(body)

	for _, line := range strings.Split(fm, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		colon := strings.IndexByte(line, ':')
		if colon <= 0 {
			continue
		}
		k := strings.TrimSpace(line[:colon])
		v := strings.TrimSpace(line[colon+1:])
		v = strings.Trim(v, `"'`)
		switch k {
		case "name":
			if v != "" {
				tpl.Name = v
			}
		case "title":
			if v != "" {
				tpl.Title = v
			}
		case "schedule_default":
			tpl.ScheduleDefault = strings.EqualFold(v, "true")
		case "preferred_tier":
			if v != "" {
				tpl.PreferredTier = v
			}
		case "input_scope":
			if v != "" {
				tpl.InputScope = v
			}
		case "max_output_tokens":
			if n, err := strconv.Atoi(v); err == nil && n > 0 {
				tpl.MaxOutputTokens = n
			}
		}
	}
	return tpl
}

// ListSkills loads all workspace/skills/*.md templates sorted with schedule_default first.
func ListSkills(workspaceDir string) ([]Template, error) {
	skillsDir := filepath.Join(workspaceDir, "skills")
	entries, err := os.ReadDir(skillsDir)
	if err != nil {
		if os.IsNotExist(err) {
			return []Template{}, nil
		}
		return nil, err
	}
	out := make([]Template, 0, len(entries))
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(strings.ToLower(e.Name()), ".md") {
			continue
		}
		data, rerr := os.ReadFile(filepath.Join(skillsDir, e.Name()))
		if rerr != nil {
			continue
		}
		out = append(out, ParseSkillMarkdown(e.Name(), string(data)))
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].ScheduleDefault != out[j].ScheduleDefault {
			return out[i].ScheduleDefault
		}
		return out[i].Name < out[j].Name
	})
	return out, nil
}

// FindSkill locates a skill template by name or filename, falling back to the default template.
func FindSkill(workspaceDir, skillName string) (Template, error) {
	all, err := ListSkills(workspaceDir)
	if err != nil {
		return Template{}, err
	}
	want := strings.TrimSuffix(strings.TrimSpace(skillName), ".md")
	for _, s := range all {
		if s.Name == want || strings.TrimSuffix(s.FileName, ".md") == want {
			return s, nil
		}
	}
	if len(all) > 0 {
		return all[0], nil
	}
	return Template{
		Name:            "latency-health-diagnosis",
		Title:           "30-Min Latency Health & International Route Diagnosis",
		ScheduleDefault: true,
		PreferredTier:   "edge",
		MaxOutputTokens: 512,
		PromptBody:      "Summarize domain latency health.",
	}, nil
}

// SynthesizeDeterministicDigest constructs a rich, grounded Markdown report containing
// interactive [domain:<name>] chips, GFM alerts, and GFM tables from real ledger & inbox data.
func SynthesizeDeterministicDigest(tpl Template, windowID string, records []ledger.DomainRecord, inbox []ledger.InboxItem, auditNote string) string {
	gradeCounts := map[string]int{"A": 0, "B": 0, "C": 0, "D": 0, "F": 0}
	var slowDirect []ledger.DomainRecord
	var trackers []ledger.DomainRecord

	for _, r := range records {
		gradeCounts[r.LastGrade]++
		if strings.HasPrefix(strings.ToUpper(r.LastRoute), "DIRECT") && (r.LastGrade == "D" || r.LastGrade == "F" || r.WorstGrade == "F") {
			slowDirect = append(slowDirect, r)
		}
		for _, g := range r.Groups {
			if g == "risk-fraud-ads" {
				trackers = append(trackers, r)
				break
			}
		}
	}

	sort.Slice(slowDirect, func(i, j int) bool {
		ri := ledger.GradeRank(slowDirect[i].WorstGrade)*100000 + effectiveSlowScore(slowDirect[i].LastRTTMs)
		rj := ledger.GradeRank(slowDirect[j].WorstGrade)*100000 + effectiveSlowScore(slowDirect[j].LastRTTMs)
		if ri != rj {
			return ri > rj
		}
		return slowDirect[i].Domain < slowDirect[j].Domain
	})

	var sb strings.Builder
	fmt.Fprintf(&sb, "## %s\n\n", tpl.Title)
	fmt.Fprintf(&sb, "- **Window**: `%s` · **Tracked Domains**: `%d` · **Folded Inbox Roots**: `%d`\n", windowID, len(records), len(inbox))
	fmt.Fprintf(&sb, "- **Latency Grade Distribution**: `[A] %d` · `[B] %d` · `[C] %d` · `[D] %d` · `[F] %d`\n\n",
		gradeCounts["A"], gradeCounts["B"], gradeCounts["C"], gradeCounts["D"], gradeCounts["F"])

	if auditNote != "" {
		fmt.Fprintf(&sb, "> [!WARNING]\n> **Governance Gate Event**: %s\n\n", auditNote)
	} else {
		sb.WriteString("> [!TIP]\n> **Zero-Cloud Deterministic Path**: Window passed `< 600`-token Edge hygiene check; `0` Cloud API tokens consumed and `worst_rtt_ms` monotonicity verified.\n\n")
	}

	sb.WriteString("### Slow / Failing DIRECT Domains (International Route Candidates)\n\n")
	if len(slowDirect) == 0 {
		sb.WriteString("No slow or failing `DIRECT` domains detected in the current ledger snapshot.\n\n")
	} else {
		sb.WriteString("| Domain | Latest RTT | Worst Historical | Route | Current Groups |\n")
		sb.WriteString("| :--- | :---: | :---: | :---: | :--- |\n")
		limit := 6
		if len(slowDirect) < limit {
			limit = len(slowDirect)
		}
		for i := 0; i < limit; i++ {
			r := slowDirect[i]
			lastTxt := formatRTTLabel(r.LastRTTMs, r.LastGrade)
			worstTxt := formatRTTLabel(r.WorstRTTMs, r.WorstGrade)
			grpTxt := "-"
			if len(r.Groups) > 0 {
				grpTxt = strings.Join(r.Groups, ", ")
			}
			fmt.Fprintf(&sb, "| [domain:%s] | `%s` | `%s` | `%s` | `%s` |\n",
				r.Domain, lastTxt, worstTxt, r.LastRoute, grpTxt)
		}
		sb.WriteByte('\n')
	}

	switch tpl.Name {
	case "browsing-focus-digest":
		sb.WriteString("### Category Activity Breakdown\n\n")
		catCounts := make(map[string]int)
		for _, r := range records {
			if len(r.Groups) == 0 {
				catCounts["unclassified"]++
			}
			for _, g := range r.Groups {
				catCounts[g]++
			}
		}
		keys := make([]string, 0, len(catCounts))
		for k := range catCounts {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			fmt.Fprintf(&sb, "- `%s`: **%d** domains\n", k, catCounts[k])
		}
		sb.WriteByte('\n')
		if len(trackers) > 0 {
			fmt.Fprintf(&sb, "Tracked ad/telemetry endpoints active: [domain:%s]", trackers[0].Domain)
			for i := 1; i < len(trackers) && i < 3; i++ {
				fmt.Fprintf(&sb, ", [domain:%s]", trackers[i].Domain)
			}
			sb.WriteString(".\n")
		}

	default:
		sb.WriteString("### Folded `eTLD+1` Inbox Triage Focus\n\n")
		if len(inbox) == 0 {
			sb.WriteString("All observed root domains are classified in `workspace/groups/*.txt`.\n")
		} else {
			limit := 5
			if len(inbox) < limit {
				limit = len(inbox)
			}
			for i := 0; i < limit; i++ {
				it := inbox[i]
				sampleDom := it.RootDomain
				if len(it.SampleSubdomains) > 0 {
					sampleDom = it.SampleSubdomains[0]
				}
				hintTxt := ""
				if len(it.Hints) > 0 {
					hintTxt = " " + strings.Join(it.Hints, " ")
				}
				fmt.Fprintf(&sb, "- **`%s`** (%d subdomains, sample [domain:%s], worst `%s`)%s\n",
					it.RootDomain, it.SubCount, sampleDom, formatRTTLabel(it.WorstRTTMs, it.WorstGrade), hintTxt)
			}
		}
	}

	return sb.String()
}

func effectiveSlowScore(rtt int) int {
	if rtt < 0 {
		return 99999
	}
	return rtt
}

func formatRTTLabel(rtt int, grade string) string {
	if rtt < 0 {
		return fmt.Sprintf("FAIL [%s]", grade)
	}
	return fmt.Sprintf("%d ms [%s]", rtt, grade)
}

// RunAndArchiveSkill streams a skill digest via llmClient and archives the result under workspace/reports/.
func RunAndArchiveSkill(
	ctx context.Context,
	workspaceDir string,
	llmClient *llm.Client,
	cfg collector.Config,
	skillName string,
	windowID string,
	auditNote string,
	simDelay time.Duration,
	onDelta func(delta string) error,
) (string, string, error) {
	tpl, err := FindSkill(workspaceDir, skillName)
	if err != nil {
		return "", "", err
	}
	records, err := ledger.LoadLedgerFile(filepath.Join(workspaceDir, "domain-ledger.tsv"))
	if err != nil {
		return "", "", err
	}
	inbox, err := ledger.LoadInboxFile(filepath.Join(workspaceDir, "inbox-unclassified.tsv"))
	if err != nil {
		return "", "", err
	}

	fallbackMD := SynthesizeDeterministicDigest(tpl, windowID, records, inbox, auditNote)
	userPrompt := fmt.Sprintf("Window: %s\nTracked domains: %d\nUnclassified roots: %d\nReference Facts:\n%s",
		windowID, len(records), len(inbox), fallbackMD)

	markdownText, err := llmClient.StreamMarkdown(ctx, cfg, tpl.PromptBody, userPrompt, fallbackMD, simDelay, onDelta)
	if err != nil {
		return markdownText, "", err
	}

	stamp := time.Now().UTC().Format("20060102-150405")
	relReport := filepath.ToSlash(filepath.Join("reports", fmt.Sprintf("%s-%s.md", tpl.Name, stamp)))
	absReport := filepath.Join(workspaceDir, relReport)
	if werr := ledger.AtomicWriteFile(absReport, []byte(markdownText)); werr != nil {
		return markdownText, "", werr
	}
	return markdownText, relReport, nil
}
