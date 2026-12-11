package ledger

import (
	"bufio"
	"bytes"
	"os"
	"sort"
	"strconv"
	"strings"
)

// Built-in multi-level public suffixes (zero external dependencies) covering common
// country-code, academic, government, and developer hosting eTLDs.
var multiLevelPublicSuffixes = map[string]struct{}{
	"co.uk":  {},
	"org.uk": {},
	"ac.uk":  {},
	"gov.uk": {},
	"net.uk": {},
	"me.uk":  {},
	"com.cn": {},
	"edu.cn": {},
	"gov.cn": {},
	"org.cn": {},
	"net.cn": {},
	"ac.cn":  {},
	"com.hk": {},
	"edu.hk": {},
	"gov.hk": {},
	"org.hk": {},
	"com.tw": {},
	"edu.tw": {},
	"gov.tw": {},
	"org.tw": {},
	"co.jp":  {},
	"ac.jp":  {},
	"go.jp":  {},
	"or.jp":  {},
	"ne.jp":  {},
	"com.au": {},
	"edu.au": {},
	"gov.au": {},
	"org.au": {},
	"com.sg": {},
	"edu.sg": {},
	"gov.sg": {},
	"co.kr":  {},
	"ac.kr":  {},
	"co.nz":  {},
	"ac.nz":  {},
	"com.br": {},
	"co.in":  {},
	"ac.in":  {},
}

// EffectiveTLDPlusOne extracts the registrable root domain (eTLD+1) using the built-in
// Public Suffix List table (e.g. "r4---sn-a5m.googlevideo.com" -> "googlevideo.com",
// "a.ox.ac.uk" -> "ox.ac.uk", "portal.tsinghua.edu.cn" -> "tsinghua.edu.cn").
func EffectiveTLDPlusOne(domain string) string {
	d := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(domain)), ".")
	if d == "" {
		return ""
	}
	parts := strings.Split(d, ".")
	if len(parts) <= 2 {
		return d
	}
	lastTwo := parts[len(parts)-2] + "." + parts[len(parts)-1]
	if _, ok := multiLevelPublicSuffixes[lastTwo]; ok {
		if len(parts) >= 3 {
			return parts[len(parts)-3] + "." + lastTwo
		}
		return d
	}
	return lastTwo
}

// ExtractETLDPlusOne is an alias for EffectiveTLDPlusOne.
func ExtractETLDPlusOne(domain string) string {
	return EffectiveTLDPlusOne(domain)
}

// InboxItem represents one folded eTLD+1 root domain in inbox-unclassified.tsv.
type InboxItem struct {
	RootDomain       string   `json:"root_domain"`
	FirstSeenTS      string   `json:"first_seen_ts"`
	SubCount         int      `json:"sub_count"`
	SampleSubdomains []string `json:"sample_subdomains"`
	LastRTTMs        int      `json:"last_rtt_ms"`
	WorstRTTMs       int      `json:"worst_rtt_ms"`
	WorstGrade       string   `json:"worst_grade"`
	Hints            []string `json:"hints"`
	SuggestedGroups  []string `json:"suggested_groups,omitempty"`
	SuggestionReason string   `json:"suggestion_reason,omitempty"`
}

var trackerTokens = []string{
	"ads-", "ads.", "adtrack", "adnetwork", "adservice",
	"doubleclick", "telemetry", "pixel", "beacon", "tracker", "metrics.", "analytics.",
}

func hasTrackerSignal(host string) bool {
	h := strings.ToLower(host)
	for _, tok := range trackerTokens {
		if strings.Contains(h, tok) {
			return true
		}
	}
	return false
}

func mergeHint(hints []string, hint string) []string {
	for _, h := range hints {
		if h == hint {
			return hints
		}
	}
	out := append(append([]string{}, hints...), hint)
	sort.Strings(out)
	return out
}

// LoadInboxFile reads workspace/inbox-unclassified.tsv; returns empty slice if absent.
func LoadInboxFile(path string) ([]InboxItem, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		if os.IsNotExist(err) {
			return []InboxItem{}, nil
		}
		return nil, err
	}
	scanner := bufio.NewScanner(bytes.NewReader(data))
	items := make([]InboxItem, 0, 32)
	lineNo := 0
	for scanner.Scan() {
		lineNo++
		raw := strings.TrimSuffix(scanner.Text(), "\r")
		if strings.TrimSpace(raw) == "" || strings.HasPrefix(strings.TrimSpace(raw), "#") {
			continue
		}
		if lineNo == 1 && strings.HasPrefix(raw, "root_domain\t") {
			continue
		}
		cols := strings.Split(raw, "\t")
		if len(cols) < 8 {
			continue
		}
		subCnt, _ := strconv.Atoi(cols[2])
		lastRTT, _ := strconv.Atoi(cols[4])
		worstRTT, _ := strconv.Atoi(cols[5])
		samples := []string{}
		for _, s := range strings.Split(cols[3], ",") {
			s = strings.TrimSpace(s)
			if s != "" && s != "-" {
				samples = append(samples, s)
			}
		}
		hints := []string{}
		for _, h := range strings.Split(cols[7], ",") {
			h = strings.TrimSpace(h)
			if h != "" && h != "-" {
				hints = append(hints, h)
			}
		}
		items = append(items, InboxItem{
			RootDomain:       strings.TrimSpace(cols[0]),
			FirstSeenTS:      strings.TrimSpace(cols[1]),
			SubCount:         subCnt,
			SampleSubdomains: samples,
			LastRTTMs:        lastRTT,
			WorstRTTMs:       worstRTT,
			WorstGrade:       strings.TrimSpace(cols[6]),
			Hints:            hints,
		})
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	sort.Slice(items, func(i, j int) bool {
		return items[i].RootDomain < items[j].RootDomain
	})
	return items, nil
}

// SaveInboxFile atomically writes workspace/inbox-unclassified.tsv.
func SaveInboxFile(path string, items []InboxItem) error {
	sorted := make([]InboxItem, len(items))
	copy(sorted, items)
	sort.Slice(sorted, func(i, j int) bool {
		return sorted[i].RootDomain < sorted[j].RootDomain
	})
	var buf bytes.Buffer
	buf.WriteString(InboxHeader)
	buf.WriteByte('\n')
	for _, it := range sorted {
		samplesStr := "-"
		if len(it.SampleSubdomains) > 0 {
			samplesStr = strings.Join(it.SampleSubdomains, ",")
		}
		hintsStr := "-"
		if len(it.Hints) > 0 {
			hintsStr = strings.Join(it.Hints, ",")
		}
		buf.WriteString(it.RootDomain)
		buf.WriteByte('\t')
		buf.WriteString(it.FirstSeenTS)
		buf.WriteByte('\t')
		buf.WriteString(strconv.Itoa(it.SubCount))
		buf.WriteByte('\t')
		buf.WriteString(samplesStr)
		buf.WriteByte('\t')
		buf.WriteString(strconv.Itoa(it.LastRTTMs))
		buf.WriteByte('\t')
		buf.WriteString(strconv.Itoa(it.WorstRTTMs))
		buf.WriteByte('\t')
		buf.WriteString(it.WorstGrade)
		buf.WriteByte('\t')
		buf.WriteString(hintsStr)
		buf.WriteByte('\n')
	}
	return AtomicWriteFile(path, buf.Bytes())
}

// FoldInbox folds unclassified window samples by eTLD+1 into existing inbox records,
// skipping any domain already covered by groups/*.txt (exact or parent suffix match),
// and tagging DIRECT D/F roots with [candidate:intl-route].
func FoldInbox(existing []InboxItem, samples []WindowRow, gm *GroupManager) ([]InboxItem, int) {
	type rootAcc struct {
		item    InboxItem
		subSeen map[string]struct{}
	}
	accMap := make(map[string]*rootAcc, len(existing)+16)
	initialRoots := make(map[string]struct{}, len(existing))

	for _, it := range existing {
		if gm != nil && gm.IsClassified(it.RootDomain) {
			continue
		}
		initialRoots[it.RootDomain] = struct{}{}
		seen := make(map[string]struct{}, len(it.SampleSubdomains))
		for _, s := range it.SampleSubdomains {
			seen[s] = struct{}{}
		}
		accMap[it.RootDomain] = &rootAcc{
			item:    it,
			subSeen: seen,
		}
	}

	for _, s := range samples {
		if gm != nil && gm.IsClassified(s.Domain) {
			continue
		}
		root := EffectiveTLDPlusOne(s.Domain)
		if root == "" {
			continue
		}
		if gm != nil && gm.IsClassified(root) {
			continue
		}
		grade := GradeRTT(s.RTTMs, s.Status)
		entry, ok := accMap[root]
		if !ok {
			worstRTT := -1
			if s.Status == "ok" {
				worstRTT = s.RTTMs
			}
			var hints []string
			if strings.HasPrefix(strings.ToUpper(s.RouteMode), "DIRECT") && (grade == "D" || grade == "F") {
				hints = mergeHint(hints, "[candidate:intl-route]")
			}
			if hasTrackerSignal(s.Domain) {
				hints = mergeHint(hints, "[candidate:check-tracker]")
			}
			accMap[root] = &rootAcc{
				item: InboxItem{
					RootDomain:       root,
					FirstSeenTS:      s.StartTS,
					SubCount:         1,
					SampleSubdomains: []string{s.Domain},
					LastRTTMs:        s.RTTMs,
					WorstRTTMs:       worstRTT,
					WorstGrade:       grade,
					Hints:            hints,
				},
				subSeen: map[string]struct{}{s.Domain: {}},
			}
			continue
		}

		if _, seenSub := entry.subSeen[s.Domain]; !seenSub {
			entry.subSeen[s.Domain] = struct{}{}
			if len(entry.subSeen) > entry.item.SubCount {
				entry.item.SubCount = len(entry.subSeen)
			} else {
				entry.item.SubCount++
			}
			if len(entry.item.SampleSubdomains) < 3 {
				entry.item.SampleSubdomains = append(entry.item.SampleSubdomains, s.Domain)
			}
		}
		entry.item.LastRTTMs = s.RTTMs
		entry.item.WorstGrade = WorseGrade(entry.item.WorstGrade, grade)
		if s.Status == "ok" && s.RTTMs > entry.item.WorstRTTMs {
			entry.item.WorstRTTMs = s.RTTMs
		}
		if strings.HasPrefix(strings.ToUpper(s.RouteMode), "DIRECT") && (grade == "D" || grade == "F") {
			entry.item.Hints = mergeHint(entry.item.Hints, "[candidate:intl-route]")
		}
		if hasTrackerSignal(s.Domain) {
			entry.item.Hints = mergeHint(entry.item.Hints, "[candidate:check-tracker]")
		}
	}

	out := make([]InboxItem, 0, len(accMap))
	newRoots := 0
	for root, entry := range accMap {
		if _, existed := initialRoots[root]; !existed {
			newRoots++
		}
		out = append(out, entry.item)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].RootDomain < out[j].RootDomain
	})
	return out, newRoots
}
