package rpc

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"cloview/netledgerd/internal/collector"
	"cloview/netledgerd/internal/ledger"
	"cloview/netledgerd/internal/llm"
	"cloview/netledgerd/internal/plot"
	"cloview/netledgerd/internal/skills"
	"cloview/netledgerd/internal/staging"
)

const (
	ProtocolVersion = "cloview-bridge/1"
	ErrBatchRunning = -32101
)

var advertisedMethods = []string{
	"collector/status",
	"collector/get-status",
	"collector/configure",
	"collector/import-window",
	"ledger/snapshot",
	"ledger/query",
	"ledger/classify",
	"ledger/reset-worst-baseline",
	"batch/run-now",
	"batch/set-schedule",
	"batch/cancel",
	"inbox/suggest-categories",
	"inbox/list-and-suggest",
	"groups/apply-tags",
	"groups/export-ruleset",
	"patch/approve",
	"patch/reject",
	"patch/rollback",
	"skills/list",
	"skills/run",
	"skills/run-report",
	"plot/list",
	"plot/render",
}

type wireMessage struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      any             `json:"id,omitempty"`
	Method  string          `json:"method,omitempty"`
	Params  json.RawMessage `json:"params,omitempty"`
}

// Server implements the cloview-bridge/1 JSON-RPC 2.0 daemon router for NetLedger.
type Server struct {
	workspaceDir string
	plotOutDir   string
	collector    *collector.Manager
	llmClient    *llm.Client

	writeMu sync.Mutex
	out     io.Writer

	reqMu       sync.Mutex
	inFlight    map[string]context.CancelFunc
	batchActive atomic.Bool
	activeRunID atomic.Value
	runCounter  uint64
	gateCounter uint64
	streamSeq   uint64

	stateMu        sync.Mutex
	lastAppliedDiff string
	lastDiffPath    string
}

// NewServer initializes a NetLedger Mode B JSON-RPC server rooted at workspaceDir.
func NewServer(workspaceDir, plotOutDir string, out io.Writer) (*Server, error) {
	if err := collector.SeedWorkspace(workspaceDir); err != nil {
		return nil, err
	}
	if plotOutDir == "" {
		plotOutDir = filepath.Join(os.TempDir(), "cloview-netledger-plots")
	}
	if err := os.MkdirAll(plotOutDir, 0o755); err != nil {
		return nil, err
	}
	s := &Server{
		workspaceDir: workspaceDir,
		plotOutDir:   plotOutDir,
		collector:    collector.NewManager(workspaceDir, collector.DefaultConfig()),
		llmClient:    llm.NewClient(),
		out:          out,
		inFlight:     make(map[string]context.CancelFunc),
	}
	s.activeRunID.Store("")
	return s, nil
}

// Collector exposes the underlying zero-interference collector manager (for tests).
func (s *Server) Collector() *collector.Manager {
	return s.collector
}

func idKey(id any) string {
	switch v := id.(type) {
	case float64:
		return fmt.Sprintf("n:%.0f", v)
	case int:
		return fmt.Sprintf("n:%d", v)
	case int64:
		return fmt.Sprintf("n:%d", v)
	case string:
		return "s:" + v
	default:
		b, _ := json.Marshal(id)
		return string(b)
	}
}

func (s *Server) writeJSONLine(msg any) {
	b, err := json.Marshal(msg)
	if err != nil {
		return
	}
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	_, _ = s.out.Write(append(b, '\n'))
}

func (s *Server) sendResult(id any, result any) {
	s.writeJSONLine(map[string]any{
		"jsonrpc": "2.0",
		"id":      id,
		"result":  result,
	})
}

func (s *Server) sendError(id any, code int, message string, data any) {
	errObj := map[string]any{
		"code":    code,
		"message": message,
	}
	if data != nil {
		errObj["data"] = data
	}
	s.writeJSONLine(map[string]any{
		"jsonrpc": "2.0",
		"id":      id,
		"error":   errObj,
	})
}

func (s *Server) sendProgress(reqID any, value any) {
	s.writeJSONLine(map[string]any{
		"jsonrpc": "2.0",
		"method":  "$/progress",
		"params": map[string]any{
			"id":    reqID,
			"value": value,
		},
	})
}

func (s *Server) sendStream(reqID any, streamID, runID, channel, delta string, done bool) {
	seq := atomic.AddUint64(&s.streamSeq, 1)
	s.writeJSONLine(map[string]any{
		"jsonrpc": "2.0",
		"method":  "$/stream",
		"params": map[string]any{
			"id": reqID,
			"item": map[string]any{
				"stream_id": streamID,
				"run_id":    runID,
				"seq":       seq,
				"channel":   channel,
				"delta":     delta,
				"done":      done,
			},
		},
	})
}

// Serve reads NDJSON lines from r until $/shutdown or EOF.
func (s *Server) Serve(ctx context.Context, r io.Reader) error {
	runCtx, cancelAll := context.WithCancel(ctx)
	defer func() {
		cancelAll()
		s.collector.StopConnectProbe()
	}()

	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 64*1024), 16*1024*1024)

	var wg sync.WaitGroup
	shutdownRequested := false

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var msg wireMessage
		if err := json.Unmarshal([]byte(line), &msg); err != nil || msg.JSONRPC != "2.0" {
			s.sendError(nil, -32700, "parse error", nil)
			continue
		}

		// Notifications (no id)
		if msg.ID == nil {
			if msg.Method == "$/cancel" {
				var cp struct {
					ID any `json:"id"`
				}
				if json.Unmarshal(msg.Params, &cp) == nil && cp.ID != nil {
					s.cancelRequest(cp.ID)
				}
			}
			continue
		}

		// Protocol lifecycle methods handled synchronously
		switch msg.Method {
		case "$/initialize":
			s.sendResult(msg.ID, map[string]any{
				"protocol": ProtocolVersion,
				"name":     "netledgerd",
				"version":  "0.1.0",
				"methods":  advertisedMethods,
			})
			continue

		case "$/ping":
			s.sendResult(msg.ID, "pong")
			continue

		case "$/shutdown":
			cancelAll()
			s.cancelAllInFlight()
			wg.Wait()
			s.sendResult(msg.ID, nil)
			shutdownRequested = true
		}
		if shutdownRequested {
			break
		}

		reqCtx, reqCancel := context.WithCancel(runCtx)
		k := idKey(msg.ID)
		s.reqMu.Lock()
		s.inFlight[k] = reqCancel
		s.reqMu.Unlock()

		// Run potentially streaming methods in a goroutine so $/cancel is processed immediately!
		if msg.Method == "batch/run-now" || msg.Method == "skills/run" || msg.Method == "skills/run-report" {
			wg.Add(1)
			go func(m wireMessage, key string, c context.Context, cf context.CancelFunc) {
				defer wg.Done()
				defer func() {
					cf()
					s.reqMu.Lock()
					delete(s.inFlight, key)
					s.reqMu.Unlock()
				}()
				s.dispatchRequest(c, m)
			}(msg, k, reqCtx, reqCancel)
		} else {
			s.dispatchRequest(reqCtx, msg)
			reqCancel()
			s.reqMu.Lock()
			delete(s.inFlight, k)
			s.reqMu.Unlock()
		}
	}

	cancelAll()
	s.cancelAllInFlight()
	wg.Wait()
	return scanner.Err()
}

func (s *Server) cancelRequest(id any) {
	k := idKey(id)
	s.reqMu.Lock()
	cf, ok := s.inFlight[k]
	s.reqMu.Unlock()
	if ok && cf != nil {
		cf()
	}
}

func (s *Server) cancelAllInFlight() {
	s.reqMu.Lock()
	cfs := make([]context.CancelFunc, 0, len(s.inFlight))
	for _, cf := range s.inFlight {
		cfs = append(cfs, cf)
	}
	s.reqMu.Unlock()
	for _, cf := range cfs {
		if cf != nil {
			cf()
		}
	}
}

func (s *Server) dispatchRequest(ctx context.Context, msg wireMessage) {
	switch msg.Method {
	case "collector/status", "collector/get-status":
		s.sendResult(msg.ID, s.buildStatusPayload())

	case "collector/configure":
		s.handleCollectorConfigure(msg)

	case "collector/import-window":
		s.handleImportWindow(msg)

	case "batch/set-schedule":
		s.handleSetSchedule(msg)

	case "batch/cancel":
		s.cancelAllInFlight()
		runID, _ := s.activeRunID.Load().(string)
		s.sendResult(msg.ID, map[string]any{
			"cancelled": true,
			"run_id":    runID,
		})

	case "ledger/snapshot", "ledger/query":
		s.handleLedgerSnapshot(msg)

	case "ledger/classify", "groups/apply-tags":
		s.handleClassify(msg)

	case "ledger/reset-worst-baseline":
		s.handleResetWorstBaseline(msg)

	case "inbox/suggest-categories", "inbox/list-and-suggest":
		s.handleInboxSuggest(ctx, msg)

	case "groups/export-ruleset":
		s.handleExportRuleset(msg)

	case "patch/approve":
		s.handlePatchApprove(msg)

	case "patch/reject":
		s.handlePatchReject(msg)

	case "patch/rollback":
		s.handlePatchRollback(msg)

	case "skills/list":
		tpls, err := skills.ListSkills(s.workspaceDir)
		if err != nil {
			s.sendError(msg.ID, -32603, err.Error(), nil)
			return
		}
		s.sendResult(msg.ID, map[string]any{"skills": tpls})

	case "skills/run", "skills/run-report":
		s.handleSkillsRun(ctx, msg)

	case "batch/run-now":
		s.handleBatchRunNow(ctx, msg)

	case "plot/list":
		s.sendResult(msg.ID, []string{"grade_bars", "rtt_top_domains"})

	case "plot/render":
		s.handlePlotRender(msg)

	default:
		s.sendError(msg.ID, -32601, "unknown method "+msg.Method, nil)
	}
}

func (s *Server) hasBackups() bool {
	entries, err := os.ReadDir(filepath.Join(s.workspaceDir, "scripts", "backups"))
	if err != nil {
		return false
	}
	for _, e := range entries {
		if !e.IsDir() && strings.HasSuffix(e.Name(), ".bak") {
			return true
		}
	}
	return false
}

func (s *Server) buildStatusPayload() map[string]any {
	st := s.collector.StatusView()
	pending, _ := staging.LoadPendingPatch(s.workspaceDir)
	st["pending_hitl_patch"] = pending
	st["audit_rejections_count"] = llm.CountAuditRejections(s.workspaceDir)
	st["has_backup"] = s.hasBackups()
	scriptSHA, _ := staging.FileSHA256(filepath.Join(s.workspaceDir, "scripts", "merge_window.go"))
	st["production_script_sha256"] = scriptSHA
	return st
}

func (s *Server) handleCollectorConfigure(msg wireMessage) {
	var p struct {
		PreferredAdapter   *string `json:"preferred_adapter"`
		ControllerURL      *string `json:"controller_url"`
		ControllerSecret   *string `json:"controller_secret"`
		MixedProxyProbeURL *string `json:"mixed_proxy_probe_url"`
		WindowIntervalSec  *int    `json:"window_interval_sec"`
		AutoSchedule       *bool   `json:"auto_schedule"`
		EnableConnectProbe *bool   `json:"enable_connect_probe"`
		ConnectProbePort   *int    `json:"connect_probe_port"`
		EdgeProvider       *string `json:"edge_provider"`
		EdgeBaseURL        *string `json:"edge_base_url"`
		EdgeModel          *string `json:"edge_model"`
		CloudProvider      *string `json:"cloud_provider"`
		CloudBaseURL       *string `json:"cloud_base_url"`
		CloudModel         *string `json:"cloud_model"`
		CloudAPIKey        *string `json:"cloud_api_key"`
		AutoRunSkill       *string `json:"auto_run_skill"`
		ActiveScenario     *string `json:"active_scenario"`
	}
	if len(msg.Params) > 0 {
		if err := json.Unmarshal(msg.Params, &p); err != nil {
			s.sendError(msg.ID, -32602, "invalid configure params: "+err.Error(), nil)
			return
		}
	}
	s.collector.UpdateConfig(func(c *collector.Config) {
		if p.PreferredAdapter != nil {
			c.PreferredAdapter = *p.PreferredAdapter
		}
		if p.ControllerURL != nil {
			c.ControllerURL = *p.ControllerURL
		}
		if p.ControllerSecret != nil {
			c.ControllerSecret = *p.ControllerSecret
		}
		if p.MixedProxyProbeURL != nil {
			c.MixedProxyProbeURL = *p.MixedProxyProbeURL
		}
		if p.WindowIntervalSec != nil && *p.WindowIntervalSec > 0 {
			c.WindowIntervalSec = *p.WindowIntervalSec
		}
		if p.AutoSchedule != nil {
			c.AutoSchedule = *p.AutoSchedule
		}
		if p.EnableConnectProbe != nil {
			c.EnableConnectProbe = *p.EnableConnectProbe
		}
		if p.ConnectProbePort != nil {
			c.ConnectProbePort = *p.ConnectProbePort
		}
		if p.EdgeProvider != nil {
			c.EdgeProvider = *p.EdgeProvider
		}
		if p.EdgeBaseURL != nil {
			c.EdgeBaseURL = *p.EdgeBaseURL
		}
		if p.EdgeModel != nil {
			c.EdgeModel = *p.EdgeModel
		}
		if p.CloudProvider != nil {
			c.CloudProvider = *p.CloudProvider
		}
		if p.CloudBaseURL != nil {
			c.CloudBaseURL = *p.CloudBaseURL
		}
		if p.CloudModel != nil {
			c.CloudModel = *p.CloudModel
		}
		if p.CloudAPIKey != nil {
			c.CloudAPIKey = *p.CloudAPIKey
		}
		if p.AutoRunSkill != nil {
			c.AutoRunSkill = *p.AutoRunSkill
		}
		if p.ActiveScenario != nil && *p.ActiveScenario != "" {
			c.ActiveScenario = *p.ActiveScenario
		}
	})
	s.sendResult(msg.ID, s.buildStatusPayload())
}

func (s *Server) handleSetSchedule(msg wireMessage) {
	var p struct {
		Enabled           *bool `json:"enabled"`
		AutoSchedule      *bool `json:"auto_schedule"`
		WindowIntervalSec *int  `json:"window_interval_sec"`
	}
	_ = json.Unmarshal(msg.Params, &p)
	s.collector.UpdateConfig(func(c *collector.Config) {
		if p.Enabled != nil {
			c.AutoSchedule = *p.Enabled
		}
		if p.AutoSchedule != nil {
			c.AutoSchedule = *p.AutoSchedule
		}
		if p.WindowIntervalSec != nil && *p.WindowIntervalSec > 0 {
			c.WindowIntervalSec = *p.WindowIntervalSec
		}
	})
	s.sendResult(msg.ID, s.buildStatusPayload())
}

func (s *Server) handleImportWindow(msg wireMessage) {
	var p struct {
		SourceTSVPath string `json:"source_tsv_path"`
		Content       string `json:"content"`
		WindowID      string `json:"window_id"`
	}
	if err := json.Unmarshal(msg.Params, &p); err != nil {
		s.sendError(msg.ID, -32602, err.Error(), nil)
		return
	}
	winID := strings.TrimSpace(p.WindowID)
	if winID == "" {
		winID = time.Now().UTC().Format("20060102-150405")
	}
	var rawBytes []byte
	if p.Content != "" {
		rawBytes = []byte(p.Content)
	} else {
		clean := filepath.Clean(p.SourceTSVPath)
		var srcAbs string
		if filepath.IsAbs(clean) {
			srcAbs = clean
		} else {
			if strings.HasPrefix(clean, "..") {
				s.sendError(msg.ID, staging.ErrCodePathOutsideSandbox, "ERR_PATH_OUTSIDE_WORKSPACE", nil)
				return
			}
			srcAbs = filepath.Join(s.workspaceDir, clean)
		}
		b, err := os.ReadFile(srcAbs)
		if err != nil {
			s.sendError(msg.ID, -32602, "failed reading source_tsv_path: "+err.Error(), nil)
			return
		}
		rawBytes = b
	}

	stagedRel := filepath.ToSlash(filepath.Join("captures", "window-"+winID+".tsv"))
	stagedAbs := filepath.Join(s.workspaceDir, stagedRel)
	if err := ledger.AtomicWriteFile(stagedAbs, rawBytes); err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	scan, _ := ledger.ParseWindowFile(stagedAbs, ledger.ParseOptions{AllowExtraColumns: true})
	rows := 0
	if scan != nil {
		rows = scan.TotalRows
	}
	s.sendResult(msg.ID, map[string]any{
		"window_id":   winID,
		"row_count":   rows,
		"staged_path": stagedRel,
	})
}

func (s *Server) buildFullSnapshot(search string, lastGrades, worstGrades, groups []string, sortBy string, offset, limit int) (map[string]any, error) {
	records, err := ledger.LoadLedgerFile(filepath.Join(s.workspaceDir, "domain-ledger.tsv"))
	if err != nil {
		return nil, err
	}
	inbox, err := ledger.LoadInboxFile(filepath.Join(s.workspaceDir, "inbox-unclassified.tsv"))
	if err != nil {
		return nil, err
	}
	gm, err := ledger.LoadGroupManager(filepath.Join(s.workspaceDir, "groups"))
	if err != nil {
		return nil, err
	}
	tpls, _ := skills.ListSkills(s.workspaceDir)
	pending, _ := staging.LoadPendingPatch(s.workspaceDir)

	slowDF := 0
	gradeCounts := map[string]int{"A": 0, "B": 0, "C": 0, "D": 0, "F": 0}
	for i := range records {
		records[i].RootDomain = ledger.ExtractETLDPlusOne(records[i].Domain)
		records[i].Groups = gm.GroupsForDomain(records[i].Domain, records[i].Groups)
		g := records[i].LastGrade
		gradeCounts[g]++
		if g == "D" || g == "F" || records[i].WorstGrade == "F" {
			slowDF++
		}
	}

	lastSet := toUpperSet(lastGrades)
	worstSet := toUpperSet(worstGrades)
	grpSet := toTrimmedSet(groups)
	q := strings.ToLower(strings.TrimSpace(search))

	filtered := make([]ledger.DomainRecord, 0, len(records))
	for _, r := range records {
		if q != "" && !strings.Contains(r.Domain, q) {
			continue
		}
		if len(lastSet) > 0 && !lastSet["ALL"] && !lastSet[strings.ToUpper(r.LastGrade)] {
			continue
		}
		if len(worstSet) > 0 && !worstSet["ALL"] && !worstSet[strings.ToUpper(r.WorstGrade)] {
			continue
		}
		if len(grpSet) > 0 && !grpSet["All"] && !grpSet["all"] {
			matchedGrp := false
			if len(r.Groups) == 0 && grpSet["-"] {
				matchedGrp = true
			}
			for _, rg := range r.Groups {
				if grpSet[rg] {
					matchedGrp = true
					break
				}
			}
			if !matchedGrp {
				continue
			}
		}
		filtered = append(filtered, r)
	}

	switch sortBy {
	case "worst_rtt_desc":
		sort.Slice(filtered, func(i, j int) bool {
			ri := ledger.GradeRank(filtered[i].WorstGrade)*100000 + slowSortVal(filtered[i].WorstRTTMs)
			rj := ledger.GradeRank(filtered[j].WorstGrade)*100000 + slowSortVal(filtered[j].WorstRTTMs)
			if ri != rj {
				return ri > rj
			}
			return filtered[i].Domain < filtered[j].Domain
		})
	case "last_rtt_desc":
		sort.Slice(filtered, func(i, j int) bool {
			ri := ledger.GradeRank(filtered[i].LastGrade)*100000 + slowSortVal(filtered[i].LastRTTMs)
			rj := ledger.GradeRank(filtered[j].LastGrade)*100000 + slowSortVal(filtered[j].LastRTTMs)
			if ri != rj {
				return ri > rj
			}
			return filtered[i].Domain < filtered[j].Domain
		})
	default:
		sort.Slice(filtered, func(i, j int) bool {
			return filtered[i].Domain < filtered[j].Domain
		})
	}

	totalMatched := len(filtered)
	if offset > 0 {
		if offset >= len(filtered) {
			filtered = []ledger.DomainRecord{}
		} else {
			filtered = filtered[offset:]
		}
	}
	if limit > 0 && len(filtered) > limit {
		filtered = filtered[:limit]
	}

	groupCounts := make(map[string]int)
	for _, gname := range gm.AllGroupNames() {
		groupCounts[gname] = gm.GroupCount(gname)
	}

	s.stateMu.Lock()
	latestDiff := s.lastAppliedDiff
	latestDiffPath := s.lastDiffPath
	s.stateMu.Unlock()
	if pending != nil {
		latestDiff = pending.UnifiedDiff
		latestDiffPath = pending.TargetScript
	}

	auditRej := llm.CountAuditRejections(s.workspaceDir)
	st := s.collector.StatusView()

	return map[string]any{
		"kpis": map[string]any{
			"total_domains":            len(records),
			"slow_df_domains":          slowDF,
			"intl_group_count":         gm.GroupCount("intl-route-needed"),
			"unclassified_inbox_roots": len(inbox),
			"audit_rejections_count":   auditRej,
			"active_adapter":           st["active_adapter"],
		},
		"grade_counts":   gradeCounts,
		"total_matched":  totalMatched,
		"rows":           filtered,
		"all_rows_count": len(records),
		"inbox":          inbox,
		"groups":         gm.AllGroupNames(),
		"group_counts":   groupCounts,
		"skills":         tpls,
		"pending_patch":  pending,
		"latest_diff":    latestDiff,
		"latest_diff_path": latestDiffPath,
		"has_backup":     s.hasBackups(),
		"collector":      s.buildStatusPayload(),
	}, nil
}

func slowSortVal(rtt int) int {
	if rtt < 0 {
		return 99999
	}
	return rtt
}

func toUpperSet(xs []string) map[string]bool {
	m := make(map[string]bool, len(xs))
	for _, x := range xs {
		t := strings.ToUpper(strings.TrimSpace(x))
		if t != "" {
			m[t] = true
		}
	}
	return m
}

func toTrimmedSet(xs []string) map[string]bool {
	m := make(map[string]bool, len(xs))
	for _, x := range xs {
		t := strings.TrimSpace(x)
		if t != "" {
			m[t] = true
		}
	}
	return m
}

func (s *Server) handleLedgerSnapshot(msg wireMessage) {
	var p struct {
		Search      string   `json:"search"`
		Grade       string   `json:"grade"`
		Group       string   `json:"group"`
		LastGrades  []string `json:"last_grades"`
		WorstGrades []string `json:"worst_grades"`
		Groups      []string `json:"groups"`
		SortBy      string   `json:"sort_by"`
		Offset      int      `json:"offset"`
		Limit       int      `json:"limit"`
	}
	if len(msg.Params) > 0 {
		_ = json.Unmarshal(msg.Params, &p)
	}
	lGrades := p.LastGrades
	if len(lGrades) == 0 && p.Grade != "" {
		lGrades = []string{p.Grade}
	}
	grps := p.Groups
	if len(grps) == 0 && p.Group != "" {
		grps = []string{p.Group}
	}
	snap, err := s.buildFullSnapshot(p.Search, lGrades, p.WorstGrades, grps, p.SortBy, p.Offset, p.Limit)
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	s.sendResult(msg.ID, snap)
}

func (s *Server) handleClassify(msg wireMessage) {
	var p struct {
		Domain      string                   `json:"domain"`
		Groups      []string                 `json:"groups"`
		Replace     bool                     `json:"replace"`
		Assignments []ledger.GroupAssignment `json:"assignments"`
	}
	if err := json.Unmarshal(msg.Params, &p); err != nil {
		s.sendError(msg.ID, -32602, err.Error(), nil)
		return
	}
	assignments := p.Assignments
	if len(assignments) == 0 && p.Domain != "" {
		assignments = []ledger.GroupAssignment{
			{Domain: p.Domain, Groups: p.Groups, Replace: p.Replace},
		}
	}
	gm, err := ledger.LoadGroupManager(filepath.Join(s.workspaceDir, "groups"))
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	updatedFiles, err := gm.ApplyAssignments(assignments)
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}

	// Remove newly classified root domains from inbox-unclassified.tsv
	inboxPath := filepath.Join(s.workspaceDir, "inbox-unclassified.tsv")
	inbox, _ := ledger.LoadInboxFile(inboxPath)
	keptInbox := make([]ledger.InboxItem, 0, len(inbox))
	removedFromInbox := 0
	for _, it := range inbox {
		if gm.IsClassified(it.RootDomain) {
			removedFromInbox++
			continue
		}
		keptInbox = append(keptInbox, it)
	}
	if err := ledger.SaveInboxFile(inboxPath, keptInbox); err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}

	// Synchronize groups column across domain-ledger.tsv
	ledgerPath := filepath.Join(s.workspaceDir, "domain-ledger.tsv")
	records, err := ledger.LoadLedgerFile(ledgerPath)
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	for i := range records {
		records[i].Groups = gm.GroupsForDomain(records[i].Domain, nil)
	}
	if err := ledger.SaveLedgerFile(ledgerPath, records); err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}

	s.sendResult(msg.ID, map[string]any{
		"updated_group_files": updatedFiles,
		"removed_from_inbox":  removedFromInbox,
	})
}

func (s *Server) handleResetWorstBaseline(msg wireMessage) {
	var p struct {
		Domains []string `json:"domains"`
		Domain  string   `json:"domain"`
		Group   string   `json:"group"`
	}
	if len(msg.Params) > 0 {
		_ = json.Unmarshal(msg.Params, &p)
	}
	doms := p.Domains
	if len(doms) == 0 && p.Domain != "" {
		doms = []string{p.Domain}
	}
	ledgerPath := filepath.Join(s.workspaceDir, "domain-ledger.tsv")
	records, err := ledger.LoadLedgerFile(ledgerPath)
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	updated, resetCnt := ledger.ResetWorstBaseline(records, doms, p.Group)
	if err := ledger.SaveLedgerFile(ledgerPath, updated); err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	s.sendResult(msg.ID, map[string]any{
		"reset_count":       resetCnt,
		"ledger_updated_ts": time.Now().UTC().Format(time.RFC3339),
	})
}

func (s *Server) handleInboxSuggest(ctx context.Context, msg wireMessage) {
	var p struct {
		SuggestTier string `json:"suggest_tier"`
		Limit       int    `json:"limit"`
	}
	p.SuggestTier = "edge"
	if len(msg.Params) > 0 {
		_ = json.Unmarshal(msg.Params, &p)
	}
	inbox, err := ledger.LoadInboxFile(filepath.Join(s.workspaceDir, "inbox-unclassified.tsv"))
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	if p.Limit > 0 && len(inbox) > p.Limit {
		inbox = inbox[:p.Limit]
	}
	if !strings.EqualFold(p.SuggestTier, "none") {
		inbox = s.llmClient.SuggestInboxCategories(ctx, s.collector.ConfigSnapshot(), inbox)
	}
	s.sendResult(msg.ID, map[string]any{
		"items": inbox,
	})
}

func (s *Server) handleExportRuleset(msg wireMessage) {
	var p struct {
		Group      string `json:"group"`
		Format     string `json:"format"`
		OutputPath string `json:"output_path"`
	}
	if len(msg.Params) > 0 {
		_ = json.Unmarshal(msg.Params, &p)
	}
	gm, err := ledger.LoadGroupManager(filepath.Join(s.workspaceDir, "groups"))
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	res, err := gm.ExportRuleset(s.workspaceDir, p.Group, p.Format, p.OutputPath)
	if err != nil {
		if strings.Contains(err.Error(), "ERR_PATH_OUTSIDE_WORKSPACE") {
			s.sendError(msg.ID, staging.ErrCodePathOutsideSandbox, err.Error(), nil)
			return
		}
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	s.sendResult(msg.ID, res)
}

func (s *Server) handlePatchApprove(msg wireMessage) {
	var p struct {
		GateID             string `json:"gate_id"`
		TargetScript       string `json:"target_script"`
		ExpectedBaseSHA256 string `json:"expected_base_sha256"`
	}
	if err := json.Unmarshal(msg.Params, &p); err != nil {
		s.sendError(msg.ID, -32602, err.Error(), nil)
		return
	}
	gateID := strings.TrimSpace(p.GateID)
	if gateID == "" {
		if pending, _ := staging.LoadPendingPatch(s.workspaceDir); pending != nil {
			gateID = pending.GateID
		}
	}
	pendingManifest, _ := staging.LoadPatchByGateID(s.workspaceDir, gateID)
	res, err := staging.ApprovePatch(s.workspaceDir, gateID, p.ExpectedBaseSHA256)
	if err != nil {
		var se *staging.StagingError
		if errors.As(err, &se) {
			s.sendError(msg.ID, se.Code, se.Message, nil)
			return
		}
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}

	if pendingManifest != nil {
		s.stateMu.Lock()
		s.lastAppliedDiff = pendingManifest.UnifiedDiff
		s.lastDiffPath = pendingManifest.TargetScript
		s.stateMu.Unlock()
	}

	// Replay window merge + inbox folding with the newly approved production script!
	replayMerged := 0
	if res.WindowPath != "" {
		scriptPath := filepath.Join(s.workspaceDir, "scripts", "merge_window.go")
		ledgerPath := filepath.Join(s.workspaceDir, "domain-ledger.tsv")
		groupsDir := filepath.Join(s.workspaceDir, "groups")
		scan, stats, merr := staging.RunMergeScriptDirect(scriptPath, res.WindowPath, ledgerPath, groupsDir, ledgerPath)
		if merr == nil && scan != nil {
			replayMerged = stats.TouchedDomains
			gm, _ := ledger.LoadGroupManager(groupsDir)
			inboxPath := filepath.Join(s.workspaceDir, "inbox-unclassified.tsv")
			existingInbox, _ := ledger.LoadInboxFile(inboxPath)
			folded, _ := ledger.FoldInbox(existingInbox, scan.ValidSamples, gm)
			_ = ledger.SaveInboxFile(inboxPath, folded)
		}
	}

	s.sendResult(msg.ID, map[string]any{
		"applied":               true,
		"gate_id":               res.GateID,
		"backup_path":           res.BackupPath,
		"new_sha256":            res.NewSHA256,
		"replay_merged_domains": replayMerged,
	})
}

func (s *Server) handlePatchReject(msg wireMessage) {
	var p struct {
		GateID            string `json:"gate_id"`
		QuarantineBadRows bool   `json:"quarantine_bad_rows"`
	}
	p.QuarantineBadRows = true
	if len(msg.Params) > 0 {
		_ = json.Unmarshal(msg.Params, &p)
	}
	gateID := strings.TrimSpace(p.GateID)
	if gateID == "" {
		if pending, _ := staging.LoadPendingPatch(s.workspaceDir); pending != nil {
			gateID = pending.GateID
		}
	}
	winPath, err := staging.RejectPatch(s.workspaceDir, gateID)
	if err != nil {
		var se *staging.StagingError
		if errors.As(err, &se) {
			s.sendError(msg.ID, se.Code, se.Message, nil)
			return
		}
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}

	quarantinedCount := 0
	if p.QuarantineBadRows && winPath != "" {
		if scan, serr := ledger.ParseWindowFile(winPath, ledger.ParseOptions{AllowExtraColumns: false}); serr == nil && scan != nil {
			quarantinedCount = s.quarantineAnomalies(scan)
			if len(scan.ValidSamples) > 0 {
				ledgerPath := filepath.Join(s.workspaceDir, "domain-ledger.tsv")
				groupsDir := filepath.Join(s.workspaceDir, "groups")
				existing, _ := ledger.LoadLedgerFile(ledgerPath)
				gm, _ := ledger.LoadGroupManager(groupsDir)
				merged, _ := ledger.MergeWindow(existing, scan.ValidSamples, gm)
				_ = ledger.SaveLedgerFile(ledgerPath, merged)
			}
		}
	}

	s.sendResult(msg.ID, map[string]any{
		"rejected":               true,
		"staging_purged":         true,
		"original_script_intact": true,
		"quarantined_rows":       quarantinedCount,
	})
}

func (s *Server) handlePatchRollback(msg wireMessage) {
	var p struct {
		TargetScript string `json:"target_script"`
		BackupPath   string `json:"backup_path"`
	}
	if len(msg.Params) > 0 {
		_ = json.Unmarshal(msg.Params, &p)
	}
	res, err := staging.RollbackPatch(s.workspaceDir, p.TargetScript, p.BackupPath)
	if err != nil {
		var se *staging.StagingError
		if errors.As(err, &se) {
			s.sendError(msg.ID, se.Code, se.Message, nil)
			return
		}
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	s.sendResult(msg.ID, res)
}

func (s *Server) handleSkillsRun(ctx context.Context, msg wireMessage) {
	var p struct {
		SkillName     string `json:"skill_name"`
		StreamID      string `json:"stream_id"`
		SimChunkDelay int    `json:"sim_chunk_delay_ms"`
	}
	if len(msg.Params) > 0 {
		_ = json.Unmarshal(msg.Params, &p)
	}
	cfg := s.collector.ConfigSnapshot()
	skillName := strings.TrimSpace(p.SkillName)
	if skillName == "" {
		skillName = cfg.AutoRunSkill
	}
	runID := fmt.Sprintf("skill-%d", atomic.AddUint64(&s.runCounter, 1))
	streamID := strings.TrimSpace(p.StreamID)
	if streamID == "" {
		streamID = "digest-" + runID
	}
	s.sendStream(msg.ID, "live-log", runID, "log",
		fmt.Sprintf("[%s] [INFO] Streaming skill template %q...\n", time.Now().Format("15:04:05"), skillName), false)

	delay := time.Duration(p.SimChunkDelay) * time.Millisecond
	mdText, savedRel, err := skills.RunAndArchiveSkill(
		ctx, s.workspaceDir, s.llmClient, cfg, skillName, "latest", "", delay,
		func(delta string) error {
			s.sendStream(msg.ID, streamID, runID, "markdown", delta, false)
			return nil
		},
	)
	if err != nil {
		if errors.Is(err, context.Canceled) {
			s.sendError(msg.ID, -32001, "skill stream cancelled", nil)
			return
		}
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	s.sendStream(msg.ID, streamID, runID, "markdown", "", true)
	s.sendStream(msg.ID, "live-log", runID, "log",
		fmt.Sprintf("[%s] [INFO] Archived skill digest to %s (%d bytes)\n", time.Now().Format("15:04:05"), savedRel, len(mdText)), true)

	s.sendResult(msg.ID, map[string]any{
		"stream_id":  streamID,
		"run_id":     runID,
		"skill_name": skillName,
		"saved_path": savedRel,
		"markdown":   mdText,
	})
}

func (s *Server) handleBatchRunNow(ctx context.Context, msg wireMessage) {
	if !s.batchActive.CompareAndSwap(false, true) {
		s.sendError(msg.ID, ErrBatchRunning, "ERR_BATCH_ALREADY_RUNNING: a batch run is already active", nil)
		return
	}
	var releaseOnce sync.Once
	releaseBatch := func() {
		releaseOnce.Do(func() {
			s.activeRunID.Store("")
			s.batchActive.Store(false)
		})
	}
	defer releaseBatch()

	var p struct {
		WindowID      string `json:"window_id"`
		WindowPath    string `json:"window_path"`
		Scenario      string `json:"scenario"`
		SkillName     string `json:"skill_name"`
		SkipSkill     bool   `json:"skip_skill"`
		SimChunkDelay int    `json:"sim_chunk_delay_ms"`
	}
	if len(msg.Params) > 0 {
		_ = json.Unmarshal(msg.Params, &p)
	}

	t0 := time.Now()
	cfg := s.collector.ConfigSnapshot()
	runNum := atomic.AddUint64(&s.runCounter, 1)
	runID := fmt.Sprintf("run-%s-%02d", t0.UTC().Format("20060102-150405"), runNum)
	s.activeRunID.Store(runID)

	scenario := strings.TrimSpace(p.Scenario)
	if scenario == "" {
		scenario = cfg.ActiveScenario
	}
	if scenario == "" {
		scenario = "normal"
	}

	// Best-effort non-blocking Adapter A tap before freezing window if controller is configured on custom port
	if cfg.ControllerURL != "" && cfg.ControllerURL != "http://127.0.0.1:9090" {
		_, _ = s.collector.PollMihomoConnections(ctx)
	}

	winPath, winID, err := s.resolveBatchWindow(p.WindowPath, p.WindowID, scenario)
	if err != nil {
		s.sendError(msg.ID, -32602, err.Error(), nil)
		return
	}

	logLine := func(level, format string, args ...any) {
		text := fmt.Sprintf(format, args...)
		s.sendStream(msg.ID, "live-log", runID, "log",
			fmt.Sprintf("%s [%s] %s\n", time.Now().Format("15:04:05"), level, text), false)
	}
	progress := func(stepIdx int, stepID, status, title, subtitle string, gate any) {
		val := map[string]any{
			"run_id":     runID,
			"window_id":  winID,
			"step_index": stepIdx,
			"step_id":    stepID,
			"status":     status,
			"title":      title,
			"subtitle":   subtitle,
			"elapsed_ms": time.Since(t0).Milliseconds(),
		}
		if gate != nil {
			val["approval_gate"] = gate
		}
		s.sendProgress(msg.ID, val)
	}

	logLine("INFO", "Frozen capture window %s (scenario=%s)", filepath.Base(winPath), scenario)

	// -------------------------------------------------------------------------
	// STEP 1: Edge <600-token Window Format Audit & Deterministic Merge
	progress(1, "step-1-audit", "in-progress", "1. Window Format Audit & Merge", "Scanning TSV & running <600-tok Edge check...", nil)

	scriptPath := filepath.Join(s.workspaceDir, "scripts", "merge_window.go")
	scriptBytes, err := os.ReadFile(scriptPath)
	if err != nil {
		s.sendError(msg.ID, -32603, "missing merge_window.go: "+err.Error(), nil)
		return
	}
	policy, err := staging.ParseScriptPolicy(string(scriptBytes))
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}

	scan, err := ledger.ParseWindowFile(winPath, ledger.ParseOptions{
		AllowExtraColumns: policy.AllowExtraColumns,
	})
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	scriptExitCode := 0
	if scan.MalformedRowCount > 0 {
		scriptExitCode = 2
	}

	edgeVerdict, offlineFallback, edgeTokens, err := s.llmClient.AuditWindowEdge(ctx, cfg, scan, scenario)
	if err != nil {
		if errors.Is(err, context.Canceled) {
			s.sendError(msg.ID, -32001, "batch cancelled", nil)
			return
		}
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	logLine("INFO", "Edge audit verdict=%s anomaly=%s (input_budget=%d tok < 600, offline_fallback=%v)",
		edgeVerdict.Verdict, edgeVerdict.AnomalyCode, edgeTokens, offlineFallback)

	cloudCalled := false
	cloudVerdict := "NOT_INVOKED"
	auditNote := ""
	var samplesToMerge []ledger.WindowRow

	if edgeVerdict.Verdict == "compliant" && scriptExitCode == 0 {
		samplesToMerge = scan.ValidSamples
		sub := fmt.Sprintf("Compliant (%d flows, %d tok < 600)", scan.ValidRows, edgeTokens)
		if offlineFallback {
			sub = fmt.Sprintf("Offline deterministic pass (%d flows)", scan.ValidRows)
		}
		progress(1, "step-1-audit", "done", "1. Window Format Audit & Merge", sub, nil)
		progress(2, "step-2-cloud-gate", "skipped", "2. Cloud Pre-Flight Gate & Patch", "0 Cloud calls needed", nil)
	} else if offlineFallback {
		// Offline mode with malformed rows: quarantine bad rows deterministically without blocking on Cloud
		qCnt := s.quarantineAnomalies(scan)
		samplesToMerge = scan.ValidSamples
		progress(1, "step-1-audit", "done", "1. Window Format Audit & Merge",
			fmt.Sprintf("Offline fallback: %d bad rows quarantined", qCnt), nil)
		progress(2, "step-2-cloud-gate", "skipped", "2. Cloud Pre-Flight Gate & Patch", "Offline deterministic mode", nil)
	} else {
		// Escalate to Step 2: Host-Enforced Cloud Pre-Flight Sanity Gate (PROMPT-CLOUD-01)
		progress(1, "step-1-audit", "failed", "1. Window Format Audit & Merge",
			fmt.Sprintf("Escalated to Cloud Gate (%s)", edgeVerdict.AnomalyCode), nil)
		progress(2, "step-2-cloud-gate", "in-progress", "2. Cloud Pre-Flight Gate & Patch",
			"Auditing <edge_model_escalation_payload trust=\"untrusted\">...", nil)

		cloudCalled = true
		rawSamples := collectEvidenceLines(winPath, scan, edgeVerdict.EvidenceLineNumbers)
		cloudResp, halted, cerr := s.llmClient.AuditEscalationCloud(ctx, cfg, scan, scriptExitCode, edgeVerdict, rawSamples, string(scriptBytes))
		if cerr != nil {
			if errors.Is(cerr, context.Canceled) {
				s.sendError(msg.ID, -32001, "batch cancelled during cloud audit", nil)
				return
			}
			// Graceful offline cloud fallback if Cloud URL is unreachable (TST-017)
			if errors.Is(cerr, llm.ErrEndpointOffline) {
				logLine("WARN", "Cloud endpoint offline; degrading to host deterministic fallback merge")
				samplesToMerge = scan.ValidSamples
				cloudVerdict = "OFFLINE_FALLBACK"
				progress(2, "step-2-cloud-gate", "skipped", "2. Cloud Pre-Flight Gate & Patch", "Cloud offline; safe deterministic merge", nil)
			} else {
				s.sendError(msg.ID, -32603, cerr.Error(), nil)
				return
			}
		} else if halted {
			// REJECT_INVALID_REQUEST circuit breaker!
			cloudVerdict = cloudResp.RequestAudit.AuditVerdict
			_ = llm.RecordAuditRejection(s.workspaceDir, winID, edgeVerdict, cloudResp.RequestAudit)
			logLine("WARN", "REJECT_INVALID_REQUEST (%s): %s", cloudVerdict, cloudResp.RequestAudit.RejectReason)
			auditNote = fmt.Sprintf("Cloud Pre-Flight Gate circuit-broke Edge false alarm (`%s`): %s",
				cloudVerdict, cloudResp.RequestAudit.RejectReason)

			// Ground-truth rows that pass deterministic 7-column grammar merge safely; any corrupt rows quarantine.
			if scan.MalformedRowCount > 0 {
				s.quarantineAnomalies(scan)
			}
			samplesToMerge = scan.ValidSamples
			progress(2, "step-2-cloud-gate", "done", "2. Cloud Pre-Flight Gate & Patch",
				fmt.Sprintf("[AUDIT-TERMINATED] %s", cloudVerdict), nil)
		} else {
			cloudVerdict = cloudResp.RequestAudit.AuditVerdict
			switch cloudResp.ResolutionKind {
			case "tool_patch":
				if cloudResp.ToolPatch == nil {
					s.sendError(msg.ID, staging.ErrCodePatchDryRunFailed, "ERR_PATCH_DRYRUN_FAILED: missing tool_patch body", nil)
					return
				}
				gateNum := atomic.AddUint64(&s.gateCounter, 1)
				gateID := fmt.Sprintf("patch-%04d", gateNum)
				manifest, serr := staging.StageAndDryRun(
					ctx,
					s.workspaceDir,
					gateID,
					cloudResp.ToolPatch.TargetScript,
					cloudResp.ToolPatch.Rationale,
					cloudResp.ToolPatch.ProposedFullContent,
					winPath,
				)
				if serr != nil {
					logLine("ERROR", "Staged patch rejected by scrubbed-env dry-run sandbox: %v", serr)
					progress(2, "step-2-cloud-gate", "failed", "2. Cloud Pre-Flight Gate & Patch",
						"Dry-run sandbox rejected poison/broken patch", nil)
					var se *staging.StagingError
					if errors.As(serr, &se) {
						s.sendError(msg.ID, se.Code, se.Message, nil)
						return
					}
					s.sendError(msg.ID, staging.ErrCodePatchDryRunFailed, serr.Error(), nil)
					return
				}

				logLine("WARN", "Staged tool_patch %s in scripts/staging/%s/ (awaiting human HITL approval; production script 0 bytes changed)", gateID, gateID)
				progress(2, "step-2-cloud-gate", "awaiting-approval", "2. Cloud Pre-Flight Gate & Patch",
					fmt.Sprintf("Awaiting HITL sign-off (%s)", gateID), manifest)

				releaseBatch()
				s.sendResult(msg.ID, map[string]any{
					"run_id":              runID,
					"window_id":           winID,
					"final_state":         "awaiting_hitl_approval",
					"cloud_api_called":    true,
					"cloud_audit_verdict": cloudVerdict,
					"merged_domains":      0,
					"new_inbox_roots":     0,
					"pending_patch":       manifest,
					"report_path":         "",
				})
				return

			default:
				// data_repair: quarantine bad lines and merge valid rows
				qCnt := s.quarantineAnomalies(scan)
				samplesToMerge = scan.ValidSamples
				auditNote = fmt.Sprintf("Cloud `data_repair` quarantined %d malformed lines without modifying production scripts.", qCnt)
				progress(2, "step-2-cloud-gate", "done", "2. Cloud Pre-Flight Gate & Patch",
					fmt.Sprintf("Quarantined %d transient bad rows", qCnt), nil)
			}
		}
	}

	// Deterministic O(N + M) atomic ledger write
	ledgerPath := filepath.Join(s.workspaceDir, "domain-ledger.tsv")
	groupsDir := filepath.Join(s.workspaceDir, "groups")
	gm, err := ledger.LoadGroupManager(groupsDir)
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	existingLedger, err := ledger.LoadLedgerFile(ledgerPath)
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	mergedLedger, mergeStats := ledger.MergeWindow(existingLedger, samplesToMerge, gm)
	if err := ledger.SaveLedgerFile(ledgerPath, mergedLedger); err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	logLine("INFO", "Merged %d window domains into domain-ledger.tsv (%d total tracked, atomic fsync+rename)",
		mergeStats.TouchedDomains, mergeStats.TotalDomains)

	// -------------------------------------------------------------------------
	// STEP 3: PSL eTLD+1 Subdomain Storm Folding -> inbox-unclassified.tsv
	progress(3, "step-3-inbox", "in-progress", "3. eTLD+1 Inbox Folding", "Folding CDN subdomain storms via PSL...", nil)
	inboxPath := filepath.Join(s.workspaceDir, "inbox-unclassified.tsv")
	existingInbox, _ := ledger.LoadInboxFile(inboxPath)
	foldedInbox, newRoots := ledger.FoldInbox(existingInbox, samplesToMerge, gm)
	if err := ledger.SaveInboxFile(inboxPath, foldedInbox); err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	logLine("INFO", "Folded unclassified subdomains into %d eTLD+1 inbox roots (+%d new roots)", len(foldedInbox), newRoots)
	progress(3, "step-3-inbox", "done", "3. eTLD+1 Inbox Folding",
		fmt.Sprintf("%d roots in inbox (+%d new)", len(foldedInbox), newRoots), nil)

	// -------------------------------------------------------------------------
	// STEP 4: Local Skill Health Digest Streaming
	reportRel := ""
	if p.SkipSkill || offlineFallback {
		reason := "Skipped in offline deterministic mode"
		if p.SkipSkill {
			reason = "Skipped by request"
		}
		progress(4, "step-4-skill", "skipped", "4. Local Skill Health Digest", reason, nil)
	} else {
		skillName := strings.TrimSpace(p.SkillName)
		if skillName == "" {
			skillName = cfg.AutoRunSkill
		}
		progress(4, "step-4-skill", "in-progress", "4. Local Skill Health Digest",
			fmt.Sprintf("Streaming %s...", skillName), nil)
		streamID := "digest-" + runID
		delay := time.Duration(p.SimChunkDelay) * time.Millisecond
		_, savedRel, serr := skills.RunAndArchiveSkill(
			ctx, s.workspaceDir, s.llmClient, cfg, skillName, winID, auditNote, delay,
			func(delta string) error {
				s.sendStream(msg.ID, streamID, runID, "markdown", delta, false)
				return nil
			},
		)
		if serr != nil {
			if errors.Is(serr, context.Canceled) {
				s.sendError(msg.ID, -32001, "batch cancelled during skill stream", nil)
				return
			}
			logLine("WARN", "Skill digest generation skipped: %v", serr)
			progress(4, "step-4-skill", "skipped", "4. Local Skill Health Digest", "Skill stream unavailable", nil)
		} else {
			reportRel = savedRel
			s.sendStream(msg.ID, streamID, runID, "markdown", "", true)
			progress(4, "step-4-skill", "done", "4. Local Skill Health Digest",
				fmt.Sprintf("Archived %s", filepath.Base(savedRel)), nil)
		}
	}

	s.sendStream(msg.ID, "live-log", runID, "log",
		fmt.Sprintf("%s [INFO] Batch %s completed in %d ms (cloud_called=%v, verdict=%s)\n",
			time.Now().Format("15:04:05"), runID, time.Since(t0).Milliseconds(), cloudCalled, cloudVerdict), true)

	releaseBatch()
	s.sendResult(msg.ID, map[string]any{
		"run_id":              runID,
		"window_id":           winID,
		"final_state":         "completed",
		"cloud_api_called":    cloudCalled,
		"cloud_audit_verdict": cloudVerdict,
		"offline_fallback":    offlineFallback,
		"edge_input_tokens":   edgeTokens,
		"merged_domains":      mergeStats.TouchedDomains,
		"new_inbox_roots":     newRoots,
		"pending_patch":       nil,
		"report_path":         reportRel,
	})
}

func (s *Server) resolveBatchWindow(windowPathParam, windowIDParam, scenario string) (string, string, error) {
	if strings.TrimSpace(windowPathParam) != "" {
		clean := filepath.Clean(windowPathParam)
		if filepath.IsAbs(clean) || strings.HasPrefix(clean, "..") {
			return "", "", fmt.Errorf("ERR_PATH_OUTSIDE_WORKSPACE: %s", windowPathParam)
		}
		abs := filepath.Join(s.workspaceDir, clean)
		if _, err := os.Stat(abs); err != nil {
			return "", "", err
		}
		base := strings.TrimSuffix(filepath.Base(abs), filepath.Ext(abs))
		base = strings.TrimPrefix(base, "window-")
		return abs, base, nil
	}
	if w := strings.TrimSpace(windowIDParam); w != "" && w != "active" {
		cand := filepath.Join(s.workspaceDir, "captures", "window-"+w+".tsv")
		if _, err := os.Stat(cand); err == nil {
			return cand, w, nil
		}
	}
	// Copy selected built-in replayable scenario fixture into captures/window-<stamp>-<scenario>.tsv
	fixturePath := collector.ScenarioFixturePath(s.workspaceDir, scenario)
	data, err := os.ReadFile(fixturePath)
	if err != nil {
		return "", "", err
	}
	winID := fmt.Sprintf("%s-%s", time.Now().UTC().Format("20060102-150405"), scenario)
	stagedPath := filepath.Join(s.workspaceDir, "captures", "window-"+winID+".tsv")
	if err := ledger.AtomicWriteFile(stagedPath, data); err != nil {
		return "", "", err
	}
	return stagedPath, winID, nil
}

func (s *Server) quarantineAnomalies(scan *ledger.WindowScanReport) int {
	if scan == nil || len(scan.Anomalies) == 0 {
		return 0
	}
	var sb strings.Builder
	for _, a := range scan.Anomalies {
		fmt.Fprintf(&sb, "%d\t%s\t%s\n", a.LineNo, a.Code, a.RawLine)
	}
	qPath := filepath.Join(s.workspaceDir, "captures", "quarantine", "quarantine-"+scan.WindowID+".tsv")
	_ = ledger.AtomicWriteFile(qPath, []byte(sb.String()))
	return len(scan.Anomalies)
}

func collectEvidenceLines(winPath string, scan *ledger.WindowScanReport, lineNums []int) []string {
	if len(scan.Anomalies) > 0 {
		out := make([]string, 0, len(scan.Anomalies))
		for i := 0; i < len(scan.Anomalies) && i < 6; i++ {
			out = append(out, fmt.Sprintf("%d: %s", scan.Anomalies[i].LineNo, scan.Anomalies[i].RawLine))
		}
		return out
	}
	if len(lineNums) == 0 {
		return scan.SampleLines
	}
	wanted := make(map[int]bool, len(lineNums))
	for _, ln := range lineNums {
		wanted[ln] = true
	}
	data, err := os.ReadFile(winPath)
	if err != nil {
		return scan.SampleLines
	}
	var out []string
	for idx, line := range strings.Split(strings.ReplaceAll(string(data), "\r\n", "\n"), "\n") {
		ln := idx + 1
		if wanted[ln] {
			out = append(out, fmt.Sprintf("%d: %s", ln, line))
		}
	}
	if len(out) == 0 {
		return scan.SampleLines
	}
	return out
}

func (s *Server) handlePlotRender(msg wireMessage) {
	var req plot.RenderRequest
	if len(msg.Params) > 0 {
		if err := json.Unmarshal(msg.Params, &req); err != nil {
			s.sendError(msg.ID, -32602, "invalid plot/render params: "+err.Error(), nil)
			return
		}
	}
	records, err := ledger.LoadLedgerFile(filepath.Join(s.workspaceDir, "domain-ledger.tsv"))
	if err != nil {
		s.sendError(msg.ID, -32603, err.Error(), nil)
		return
	}
	res, err := plot.Render(s.plotOutDir, records, req)
	if err != nil {
		s.sendError(msg.ID, -32602, err.Error(), nil)
		return
	}
	s.sendResult(msg.ID, res)
}
