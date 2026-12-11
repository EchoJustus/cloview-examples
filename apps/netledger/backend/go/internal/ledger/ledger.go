package ledger

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

const (
	WindowHeader = "domain\tstart_ts\tend_ts\trtt_ms\tstatus\troute_mode\tadapter"
	LedgerHeader = "domain\tfirst_seen_ts\tlast_seen_ts\tlast_rtt_ms\tlast_grade\tworst_rtt_ms\tworst_grade\tsample_count\tfail_count\tlast_route\tgroups"
	InboxHeader  = "root_domain\tfirst_seen_ts\tsub_count\tsample_subdomains\tlast_rtt_ms\tworst_rtt_ms\tworst_grade\thints"
)

var tmpSeq uint64

// WriteFaultHook allows deterministic I/O fault injection during unit tests (TST-006).
var WriteFaultHook func(tmpPath string) error

// GradeRTT assigns a latency grade A..F solely from handshake/first-byte rttMs and status.
// Session duration (end_ts - start_ts) is strictly orthogonal and never affects grading.
func GradeRTT(rttMs int, status string) string {
	if status != "ok" || rttMs < 0 || rttMs > 2500 {
		return "F"
	}
	if rttMs < 80 {
		return "A"
	}
	if rttMs <= 250 {
		return "B"
	}
	if rttMs <= 800 {
		return "C"
	}
	return "D"
}

// GradeRank returns severity rank 1 (A) .. 5 (F) for monotonic worst_grade comparisons.
func GradeRank(grade string) int {
	switch grade {
	case "A":
		return 1
	case "B":
		return 2
	case "C":
		return 3
	case "D":
		return 4
	case "F":
		return 5
	default:
		return 5
	}
}

// WorseGrade returns whichever grade has higher severity rank.
func WorseGrade(a, b string) string {
	if GradeRank(b) > GradeRank(a) {
		return b
	}
	if a == "" {
		return b
	}
	return a
}

// IsFakeOrLoopbackIP detects Clash/Mihomo/Sing-box TUN fake-ip ranges (198.18.0.0/15,
// fc00::/18) as well as IPv4/IPv6 loopback addresses (127.0.0.0/8, ::1).
func IsFakeOrLoopbackIP(ip net.IP) bool {
	if ip == nil {
		return false
	}
	if ip.IsLoopback() {
		return true
	}
	if ip4 := ip.To4(); ip4 != nil {
		if ip4[0] == 127 {
			return true
		}
		if ip4[0] == 198 && (ip4[1] == 18 || ip4[1] == 19) {
			return true
		}
		return false
	}
	ip16 := ip.To16()
	if ip16 != nil {
		if ip16[0] == 0xfc && (ip16[1]&0xc0) == 0x00 {
			return true
		}
	}
	return false
}

// NormalizeDomain trims optional port/brackets/trailing dot, lowercases ASCII, and checks
// basic RFC 1123 / IDNA punycode hostname syntax.
func NormalizeDomain(raw string) (string, bool, bool) {
	s := strings.TrimSpace(raw)
	if s == "" {
		return "", false, false
	}
	// Check bracketed IPv6 literal first.
	if strings.HasPrefix(s, "[") {
		host := s
		if h, _, err := net.SplitHostPort(s); err == nil {
			host = h
		} else {
			host = strings.Trim(s, "[]")
		}
		if ip := net.ParseIP(host); ip != nil {
			return strings.ToLower(host), !IsFakeOrLoopbackIP(ip), IsFakeOrLoopbackIP(ip)
		}
		return "", false, false
	}
	if strings.Count(s, ":") == 1 {
		if h, _, err := net.SplitHostPort(s); err == nil {
			s = h
		}
	}
	s = strings.TrimSuffix(strings.ToLower(s), ".")
	if len(s) == 0 || len(s) > 253 {
		return "", false, false
	}
	if ip := net.ParseIP(s); ip != nil {
		fake := IsFakeOrLoopbackIP(ip)
		return s, false, fake
	}
	labels := strings.Split(s, ".")
	if len(labels) < 2 {
		return s, false, false
	}
	hasAlpha := false
	for _, lbl := range labels {
		if len(lbl) == 0 || len(lbl) > 63 {
			return s, false, false
		}
		if lbl[0] == '-' || lbl[len(lbl)-1] == '-' {
			return s, false, false
		}
		for i := 0; i < len(lbl); i++ {
			c := lbl[i]
			isLower := c >= 'a' && c <= 'z'
			isDigit := c >= '0' && c <= '9'
			if isLower {
				hasAlpha = true
			}
			if !isLower && !isDigit && c != '-' && c != '_' {
				return s, false, false
			}
		}
	}
	if !hasAlpha {
		return s, false, false
	}
	return s, true, false
}

// WindowRow represents one validated flow sample from captures/window-*.tsv.
type WindowRow struct {
	LineNo    int       `json:"line_no"`
	Domain    string    `json:"domain"`
	StartTS   string    `json:"start_ts"`
	EndTS     string    `json:"end_ts"`
	StartTime time.Time `json:"-"`
	EndTime   time.Time `json:"-"`
	RTTMs     int       `json:"rtt_ms"`
	Status    string    `json:"status"`
	RouteMode string    `json:"route_mode"`
	Adapter   string    `json:"adapter"`
}

// RowAnomaly records a structural or semantic defect in a capture window row.
type RowAnomaly struct {
	LineNo  int    `json:"line_no"`
	Code    string `json:"code"`
	Detail  string `json:"detail"`
	RawLine string `json:"raw_line"`
}

// ParseOptions controls strict 7-column vs patched 8-column window parsing.
type ParseOptions struct {
	AllowExtraColumns bool
}

// WindowScanReport summarizes deterministic pre-flight validation of a capture window TSV.
type WindowScanReport struct {
	WindowID                string       `json:"window_id"`
	TotalRows               int          `json:"total_rows"`
	ValidRows               int          `json:"valid_rows"`
	UniqueDomains           int          `json:"unique_domains"`
	MalformedRowCount       int          `json:"malformed_row_count"`
	ColumnMismatchCount     int          `json:"column_mismatch_count"`
	FakeIPLeakCount         int          `json:"fake_ip_leak_count"`
	TimestampInversionCount int          `json:"timestamp_inversion_count"`
	CorruptRTTCount         int          `json:"corrupt_rtt_count"`
	CorruptDomainCount      int          `json:"corrupt_domain_count"`
	Anomalies               []RowAnomaly `json:"anomalies"`
	SampleLines             []string     `json:"sample_lines"`
	ValidSamples            []WindowRow  `json:"-"`
}

func parseRFC3339Flex(s string) (time.Time, error) {
	if t, err := time.Parse(time.RFC3339Nano, s); err == nil {
		return t, nil
	}
	return time.Parse(time.RFC3339, s)
}

func isValidStatus(st string) bool {
	switch st {
	case "ok", "timeout", "reset", "dns_fail":
		return true
	default:
		return false
	}
}

// ParseWindowReader parses and validates a capture window TSV stream.
func ParseWindowReader(r io.Reader, windowID string, opts ParseOptions) (*WindowScanReport, error) {
	rep := &WindowScanReport{
		WindowID:     windowID,
		Anomalies:    []RowAnomaly{},
		SampleLines:  []string{},
		ValidSamples: []WindowRow{},
	}
	seenDomains := make(map[string]struct{})
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 64*1024), 4*1024*1024)
	lineNo := 0
	for scanner.Scan() {
		lineNo++
		raw := strings.TrimSuffix(scanner.Text(), "\r")
		if strings.TrimSpace(raw) == "" || strings.HasPrefix(strings.TrimSpace(raw), "#") {
			continue
		}
		if lineNo == 1 && strings.HasPrefix(raw, "domain\tstart_ts\tend_ts\trtt_ms\tstatus\troute_mode\tadapter") {
			cols := strings.Split(raw, "\t")
			if len(cols) != 7 && !(opts.AllowExtraColumns && len(cols) >= 7) {
				rep.MalformedRowCount++
				rep.ColumnMismatchCount++
				rep.Anomalies = append(rep.Anomalies, RowAnomaly{
					LineNo:  lineNo,
					Code:    "COLUMN_MISMATCH",
					Detail:  fmt.Sprintf("header has %d columns, expected 7", len(cols)),
					RawLine: raw,
				})
			}
			continue
		}

		rep.TotalRows++
		if len(rep.SampleLines) < 6 {
			rep.SampleLines = append(rep.SampleLines, fmt.Sprintf("%d: %s", lineNo, raw))
		}
		cols := strings.Split(raw, "\t")
		if len(cols) != 7 && !(opts.AllowExtraColumns && len(cols) == 8) {
			rep.MalformedRowCount++
			rep.ColumnMismatchCount++
			if len(rep.Anomalies) < 12 {
				rep.Anomalies = append(rep.Anomalies, RowAnomaly{
					LineNo:  lineNo,
					Code:    "COLUMN_MISMATCH",
					Detail:  fmt.Sprintf("row has %d columns, expected 7", len(cols)),
					RawLine: raw,
				})
			}
			continue
		}

		dom, validDom, isFakeIP := NormalizeDomain(cols[0])
		if isFakeIP {
			rep.MalformedRowCount++
			rep.FakeIPLeakCount++
			if len(rep.Anomalies) < 12 {
				rep.Anomalies = append(rep.Anomalies, RowAnomaly{
					LineNo:  lineNo,
					Code:    "UNSTRIPPED_FAKE_IP",
					Detail:  fmt.Sprintf("leaked fake-ip or loopback address %q", cols[0]),
					RawLine: raw,
				})
			}
			continue
		}
		if !validDom {
			rep.MalformedRowCount++
			rep.CorruptDomainCount++
			if len(rep.Anomalies) < 12 {
				rep.Anomalies = append(rep.Anomalies, RowAnomaly{
					LineNo:  lineNo,
					Code:    "CORRUPT_DOMAIN_ENCODING",
					Detail:  fmt.Sprintf("invalid hostname %q", cols[0]),
					RawLine: raw,
				})
			}
			continue
		}

		startT, err1 := parseRFC3339Flex(strings.TrimSpace(cols[1]))
		endT, err2 := parseRFC3339Flex(strings.TrimSpace(cols[2]))
		if err1 != nil || err2 != nil || endT.Before(startT) {
			rep.MalformedRowCount++
			rep.TimestampInversionCount++
			if len(rep.Anomalies) < 12 {
				detail := "malformed RFC3339 timestamp"
				if err1 == nil && err2 == nil && endT.Before(startT) {
					detail = "end_ts precedes start_ts"
				}
				rep.Anomalies = append(rep.Anomalies, RowAnomaly{
					LineNo:  lineNo,
					Code:    "TIMESTAMP_INVERSION",
					Detail:  detail,
					RawLine: raw,
				})
			}
			continue
		}

		rtt, errRTT := strconv.Atoi(strings.TrimSpace(cols[3]))
		status := strings.TrimSpace(cols[4])
		if errRTT != nil || !isValidStatus(status) || (status == "ok" && rtt < 0) || (status != "ok" && rtt != -1) {
			rep.MalformedRowCount++
			rep.CorruptRTTCount++
			if len(rep.Anomalies) < 12 {
				rep.Anomalies = append(rep.Anomalies, RowAnomaly{
					LineNo:  lineNo,
					Code:    "CORRUPT_RTT_OR_STATUS",
					Detail:  fmt.Sprintf("invalid rtt_ms=%q status=%q pair", cols[3], status),
					RawLine: raw,
				})
			}
			continue
		}

		routeMode := strings.TrimSpace(cols[5])
		if routeMode == "" {
			routeMode = "DIRECT"
		}
		adapter := strings.TrimSpace(cols[6])
		if adapter == "" {
			adapter = "adapter_c"
		}

		rep.ValidRows++
		seenDomains[dom] = struct{}{}
		rep.ValidSamples = append(rep.ValidSamples, WindowRow{
			LineNo:    lineNo,
			Domain:    dom,
			StartTS:   strings.TrimSpace(cols[1]),
			EndTS:     strings.TrimSpace(cols[2]),
			StartTime: startT,
			EndTime:   endT,
			RTTMs:     rtt,
			Status:    status,
			RouteMode: routeMode,
			Adapter:   adapter,
		})
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	rep.UniqueDomains = len(seenDomains)
	return rep, nil
}

// ParseWindowFile parses and validates a capture window TSV file on disk.
func ParseWindowFile(path string, opts ParseOptions) (*WindowScanReport, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	base := strings.TrimSuffix(filepath.Base(path), filepath.Ext(path))
	base = strings.TrimPrefix(base, "window-")
	return ParseWindowReader(f, base, opts)
}

// DomainRecord represents one authoritative row in domain-ledger.tsv.
// RootDomain is computed at snapshot query time via ExtractETLDPlusOne without altering
// the 11-column domain-ledger.tsv on-disk schema.
type DomainRecord struct {
	Domain      string   `json:"domain"`
	RootDomain  string   `json:"root_domain,omitempty"`
	FirstSeenTS string   `json:"first_seen_ts"`
	LastSeenTS  string   `json:"last_seen_ts"`
	LastRTTMs   int      `json:"last_rtt_ms"`
	LastGrade   string   `json:"last_grade"`
	WorstRTTMs  int      `json:"worst_rtt_ms"`
	WorstGrade  string   `json:"worst_grade"`
	SampleCount int      `json:"sample_count"`
	FailCount   int      `json:"fail_count"`
	LastRoute   string   `json:"last_route"`
	Groups      []string `json:"groups"`
}

func formatGroupsField(groups []string) string {
	if len(groups) == 0 {
		return "-"
	}
	cp := make([]string, 0, len(groups))
	seen := make(map[string]struct{}, len(groups))
	for _, g := range groups {
		g = strings.TrimSpace(g)
		if g == "" || g == "-" {
			continue
		}
		if _, ok := seen[g]; !ok {
			seen[g] = struct{}{}
			cp = append(cp, g)
		}
	}
	if len(cp) == 0 {
		return "-"
	}
	sort.Strings(cp)
	return strings.Join(cp, ",")
}

func parseGroupsField(s string) []string {
	s = strings.TrimSpace(s)
	if s == "" || s == "-" {
		return []string{}
	}
	parts := strings.Split(s, ",")
	out := make([]string, 0, len(parts))
	seen := make(map[string]struct{}, len(parts))
	for _, p := range parts {
		p = strings.TrimSpace(p)
		if p != "" && p != "-" {
			if _, ok := seen[p]; !ok {
				seen[p] = struct{}{}
				out = append(out, p)
			}
		}
	}
	sort.Strings(out)
	return out
}

// LoadLedgerFile reads domain-ledger.tsv; returns empty slice if file does not exist yet.
func LoadLedgerFile(path string) ([]DomainRecord, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		if os.IsNotExist(err) {
			return []DomainRecord{}, nil
		}
		return nil, err
	}
	return ParseLedgerBytes(data)
}

// ParseLedgerBytes parses 11-column domain-ledger.tsv content.
func ParseLedgerBytes(data []byte) ([]DomainRecord, error) {
	scanner := bufio.NewScanner(bytes.NewReader(data))
	scanner.Buffer(make([]byte, 64*1024), 4*1024*1024)
	records := make([]DomainRecord, 0, 128)
	lineNo := 0
	for scanner.Scan() {
		lineNo++
		raw := strings.TrimSuffix(scanner.Text(), "\r")
		if strings.TrimSpace(raw) == "" || strings.HasPrefix(strings.TrimSpace(raw), "#") {
			continue
		}
		if lineNo == 1 && strings.HasPrefix(raw, "domain\tfirst_seen_ts\t") {
			continue
		}
		cols := strings.Split(raw, "\t")
		if len(cols) != 11 {
			return nil, fmt.Errorf("ledger line %d: expected 11 columns, got %d", lineNo, len(cols))
		}
		lastRTT, err1 := strconv.Atoi(cols[3])
		worstRTT, err2 := strconv.Atoi(cols[5])
		samples, err3 := strconv.Atoi(cols[7])
		fails, err4 := strconv.Atoi(cols[8])
		if err1 != nil || err2 != nil || err3 != nil || err4 != nil {
			return nil, fmt.Errorf("ledger line %d: invalid integer field", lineNo)
		}
		records = append(records, DomainRecord{
			Domain:      strings.TrimSpace(cols[0]),
			FirstSeenTS: strings.TrimSpace(cols[1]),
			LastSeenTS:  strings.TrimSpace(cols[2]),
			LastRTTMs:   lastRTT,
			LastGrade:   strings.TrimSpace(cols[4]),
			WorstRTTMs:  worstRTT,
			WorstGrade:  strings.TrimSpace(cols[6]),
			SampleCount: samples,
			FailCount:   fails,
			LastRoute:   strings.TrimSpace(cols[9]),
			Groups:      parseGroupsField(cols[10]),
		})
	}
	if err := scanner.Err(); err != nil {
		return nil, err
	}
	sort.Slice(records, func(i, j int) bool {
		return records[i].Domain < records[j].Domain
	})
	return records, nil
}

// FormatLedgerBytes serializes records as deterministic sorted UTF-8 LF TSV bytes.
func FormatLedgerBytes(records []DomainRecord) []byte {
	sorted := make([]DomainRecord, len(records))
	copy(sorted, records)
	sort.Slice(sorted, func(i, j int) bool {
		return sorted[i].Domain < sorted[j].Domain
	})
	var buf bytes.Buffer
	buf.Grow(128 + len(sorted)*112)
	buf.WriteString(LedgerHeader)
	buf.WriteByte('\n')
	for _, r := range sorted {
		buf.WriteString(r.Domain)
		buf.WriteByte('\t')
		buf.WriteString(r.FirstSeenTS)
		buf.WriteByte('\t')
		buf.WriteString(r.LastSeenTS)
		buf.WriteByte('\t')
		buf.WriteString(strconv.Itoa(r.LastRTTMs))
		buf.WriteByte('\t')
		buf.WriteString(r.LastGrade)
		buf.WriteByte('\t')
		buf.WriteString(strconv.Itoa(r.WorstRTTMs))
		buf.WriteByte('\t')
		buf.WriteString(r.WorstGrade)
		buf.WriteByte('\t')
		buf.WriteString(strconv.Itoa(r.SampleCount))
		buf.WriteByte('\t')
		buf.WriteString(strconv.Itoa(r.FailCount))
		buf.WriteByte('\t')
		buf.WriteString(r.LastRoute)
		buf.WriteByte('\t')
		buf.WriteString(formatGroupsField(r.Groups))
		buf.WriteByte('\n')
	}
	return buf.Bytes()
}

// AtomicWriteFile writes data via same-directory tmp -> Sync() -> Close() -> atomic Rename.
// On any error, the temporary file is removed and the destination file remains intact.
func AtomicWriteFile(dstPath string, data []byte) error {
	dir := filepath.Dir(dstPath)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	seq := atomic.AddUint64(&tmpSeq, 1)
	tmpPath := fmt.Sprintf("%s.tmp.%d.%d", dstPath, os.Getpid(), seq)
	f, err := os.OpenFile(tmpPath, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		return err
	}
	cleanup := func() {
		_ = f.Close()
		_ = os.Remove(tmpPath)
	}
	if n, werr := f.Write(data); werr != nil || n != len(data) {
		cleanup()
		if werr != nil {
			return werr
		}
		return io.ErrShortWrite
	}
	if WriteFaultHook != nil {
		if ferr := WriteFaultHook(tmpPath); ferr != nil {
			cleanup()
			return ferr
		}
	}
	if serr := f.Sync(); serr != nil {
		cleanup()
		return serr
	}
	if cerr := f.Close(); cerr != nil {
		_ = os.Remove(tmpPath)
		return cerr
	}
	if rerr := os.Rename(tmpPath, dstPath); rerr != nil {
		_ = os.Remove(tmpPath)
		return rerr
	}
	return nil
}

// SaveLedgerFile atomically writes domain-ledger.tsv to disk.
func SaveLedgerFile(path string, records []DomainRecord) error {
	return AtomicWriteFile(path, FormatLedgerBytes(records))
}

// MergeStats summarizes one O(N + M) incremental window merge.
type MergeStats struct {
	TouchedDomains int
	NewDomains     int
	TotalDomains   int
}

// MergeWindow merges validated capture rows into existing ledger records in O(N + M) time.
// Monotonicity invariant: worst_grade and worst_rtt_ms never regress unless explicitly reset.
func MergeWindow(existing []DomainRecord, samples []WindowRow, gm *GroupManager) ([]DomainRecord, MergeStats) {
	return MergeWindowWithPolicy(existing, samples, gm, true)
}

// MergeWindowWithPolicy supports testing poison non-monotonic scripts in the dry-run sandbox.
func MergeWindowWithPolicy(existing []DomainRecord, samples []WindowRow, gm *GroupManager, monotonic bool) ([]DomainRecord, MergeStats) {
	byDom := make(map[string]DomainRecord, len(existing)+len(samples))
	for _, r := range existing {
		if gm != nil {
			r.Groups = gm.GroupsForDomain(r.Domain, r.Groups)
		}
		byDom[r.Domain] = r
	}
	touched := make(map[string]struct{})
	newCount := 0

	for _, s := range samples {
		grade := GradeRTT(s.RTTMs, s.Status)
		touched[s.Domain] = struct{}{}
		rec, exists := byDom[s.Domain]
		if !exists {
			newCount++
			failCnt := 0
			if s.Status != "ok" {
				failCnt = 1
			}
			worstRTT := -1
			if s.Status == "ok" {
				worstRTT = s.RTTMs
			}
			var groups []string
			if gm != nil {
				groups = gm.GroupsForDomain(s.Domain, nil)
			}
			byDom[s.Domain] = DomainRecord{
				Domain:      s.Domain,
				FirstSeenTS: s.StartTS,
				LastSeenTS:  s.StartTS,
				LastRTTMs:   s.RTTMs,
				LastGrade:   grade,
				WorstRTTMs:  worstRTT,
				WorstGrade:  grade,
				SampleCount: 1,
				FailCount:   failCnt,
				LastRoute:   s.RouteMode,
				Groups:      groups,
			}
			continue
		}

		// Update latest watermark if timestamp is newer or equal (or unparseable fallback).
		prevLast, errPrev := parseRFC3339Flex(rec.LastSeenTS)
		if errPrev != nil || !s.StartTime.Before(prevLast) {
			rec.LastSeenTS = s.StartTS
			rec.LastRTTMs = s.RTTMs
			rec.LastGrade = grade
			rec.LastRoute = s.RouteMode
		}
		prevFirst, errFirst := parseRFC3339Flex(rec.FirstSeenTS)
		if errFirst == nil && s.StartTime.Before(prevFirst) {
			rec.FirstSeenTS = s.StartTS
		}

		rec.SampleCount++
		if s.Status != "ok" {
			rec.FailCount++
		}

		if monotonic {
			rec.WorstGrade = WorseGrade(rec.WorstGrade, grade)
			if s.Status == "ok" && s.RTTMs > rec.WorstRTTMs {
				rec.WorstRTTMs = s.RTTMs
			}
		} else {
			// Deliberately broken non-monotonic mode used only when dry-running a poison patch.
			rec.WorstGrade = grade
			rec.WorstRTTMs = s.RTTMs
		}
		if gm != nil {
			rec.Groups = gm.GroupsForDomain(rec.Domain, rec.Groups)
		}
		byDom[s.Domain] = rec
	}

	out := make([]DomainRecord, 0, len(byDom))
	for _, r := range byDom {
		out = append(out, r)
	}
	sort.Slice(out, func(i, j int) bool {
		return out[i].Domain < out[j].Domain
	})
	return out, MergeStats{
		TouchedDomains: len(touched),
		NewDomains:     newCount,
		TotalDomains:   len(out),
	}
}

// ResetWorstBaseline resets worst_rtt_ms and worst_grade to last_rtt_ms and last_grade
// for matching domains (or all domains in a specified group).
func ResetWorstBaseline(records []DomainRecord, domains []string, group string) ([]DomainRecord, int) {
	domSet := make(map[string]struct{}, len(domains))
	for _, d := range domains {
		d = strings.ToLower(strings.TrimSpace(d))
		if d != "" {
			domSet[d] = struct{}{}
		}
	}
	group = strings.TrimSpace(group)
	matchAll := len(domSet) == 0 && group == ""

	out := make([]DomainRecord, len(records))
	copy(out, records)
	resetCount := 0
	for i := range out {
		r := &out[i]
		matched := matchAll
		if _, ok := domSet[r.Domain]; ok {
			matched = true
		}
		if !matched && group != "" {
			for _, g := range r.Groups {
				if g == group {
					matched = true
					break
				}
			}
		}
		if matched {
			if r.LastRTTMs >= 0 {
				r.WorstRTTMs = r.LastRTTMs
			} else {
				r.WorstRTTMs = -1
			}
			r.WorstGrade = r.LastGrade
			resetCount++
		}
	}
	return out, resetCount
}
