package rpc

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"cloview/netledgerd/internal/staging"
)

type rpcClientHarness struct {
	t      *testing.T
	writer io.WriteCloser
	lines  chan string
}

func startInMemoryRPC(t *testing.T, wsDir string) (*Server, *rpcClientHarness, context.CancelFunc) {
	t.Helper()
	inR, inW := io.Pipe()
	outR, outW := io.Pipe()

	srv, err := NewServer(wsDir, filepath.Join(wsDir, "plots"), outW)
	if err != nil {
		t.Fatalf("NewServer: %v", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	go func() {
		_ = srv.Serve(ctx, inR)
		_ = outW.Close()
	}()

	lines := make(chan string, 512)
	go func() {
		sc := bufio.NewScanner(outR)
		sc.Buffer(make([]byte, 64*1024), 4*1024*1024)
		for sc.Scan() {
			lines <- sc.Text()
		}
		close(lines)
	}()

	return srv, &rpcClientHarness{t: t, writer: inW, lines: lines}, func() {
		cancel()
		_ = inW.Close()
	}
}

func (h *rpcClientHarness) call(id int, method string, params any) (map[string]any, []map[string]any) {
	h.t.Helper()
	req := map[string]any{
		"jsonrpc": "2.0",
		"id":      id,
		"method":  method,
	}
	if params != nil {
		req["params"] = params
	}
	b, _ := json.Marshal(req)
	_, err := h.writer.Write(append(b, '\n'))
	if err != nil {
		h.t.Fatalf("write request %s: %v", method, err)
	}

	var notifs []map[string]any
	deadline := time.After(10 * time.Second)
	for {
		select {
		case <-deadline:
			h.t.Fatalf("timeout waiting for response to id=%d method=%s", id, method)
		case line, ok := <-h.lines:
			if !ok {
				h.t.Fatalf("stdout closed waiting for id=%d method=%s", id, method)
			}
			var m map[string]any
			if err := json.Unmarshal([]byte(line), &m); err != nil {
				h.t.Fatalf("invalid JSON line %q: %v", line, err)
			}
			if _, hasMethod := m["method"]; hasMethod {
				notifs = append(notifs, m)
				continue
			}
			if respID, ok := m["id"].(float64); ok && int(respID) == id {
				return m, notifs
			}
		}
	}
}

// End-to-end JSON-RPC verification across all 3 scenarios + TST-017 zero-LLM offline fallback!
func TestEndToEndJSONRPC_AllThreeScenariosAndOfflineFallback(t *testing.T) {
	ws := t.TempDir()
	_, client, cleanup := startInMemoryRPC(t, ws)
	defer cleanup()

	// 1. $/initialize handshake
	initResp, _ := client.call(1, "$/initialize", map[string]any{"protocol": ProtocolVersion})
	resMap := initResp["result"].(map[string]any)
	if resMap["name"] != "netledgerd" {
		t.Fatalf("unexpected initialize result: %+v", resMap)
	}

	// 2. Scenario 1: "normal" -> 0 Cloud calls, folded eTLD+1 roots, streamed log + markdown digest
	rNorm, notifsNorm := client.call(2, "batch/run-now", map[string]any{"scenario": "normal"})
	normRes := rNorm["result"].(map[string]any)
	if normRes["final_state"] != "completed" || normRes["cloud_api_called"] != false {
		t.Fatalf("normal batch unexpected result: %+v", normRes)
	}
	hasLogStream, hasMDStream := false, false
	for _, n := range notifsNorm {
		if n["method"] == "$/stream" {
			item := n["params"].(map[string]any)["item"].(map[string]any)
			if item["channel"] == "log" {
				hasLogStream = true
			}
			if item["channel"] == "markdown" && strings.Contains(item["delta"].(string), "[domain:") {
				hasMDStream = true
			}
		}
	}
	if !hasLogStream || !hasMDStream {
		t.Fatalf("expected both log and markdown ([domain:...]) $/stream notifications; log=%v md=%v", hasLogStream, hasMDStream)
	}

	// 3. Scenario 2: "edge_hallucination" -> Cloud request_audit REJECT_EDGE_HALLUCINATION circuit-break!
	rHall, _ := client.call(3, "batch/run-now", map[string]any{"scenario": "edge_hallucination"})
	hallRes := rHall["result"].(map[string]any)
	if hallRes["final_state"] != "completed" || hallRes["cloud_api_called"] != true || hallRes["cloud_audit_verdict"] != "REJECT_EDGE_HALLUCINATION" {
		t.Fatalf("edge_hallucination unexpected result: %+v", hallRes)
	}
	rejLog, err := os.ReadFile(filepath.Join(ws, "logs", "audit-rejections.jsonl"))
	if err != nil || !strings.Contains(string(rejLog), "REJECT_EDGE_HALLUCINATION") {
		t.Fatalf("expected forensic entry in audit-rejections.jsonl, got %q (%v)", string(rejLog), err)
	}

	// 4. Scenario 3: "format_drift_patch" -> suspends in awaiting_hitl_approval; scripts/ 0 bytes changed until patch/approve!
	prodScript := filepath.Join(ws, "scripts", "merge_window.go")
	shaBeforePatch, _ := staging.FileSHA256(prodScript)

	rDrift, _ := client.call(4, "batch/run-now", map[string]any{"scenario": "format_drift_patch"})
	driftRes := rDrift["result"].(map[string]any)
	if driftRes["final_state"] != "awaiting_hitl_approval" || driftRes["pending_patch"] == nil {
		t.Fatalf("format_drift_patch expected awaiting_hitl_approval, got %+v", driftRes)
	}
	shaWhileAwaiting, _ := staging.FileSHA256(prodScript)
	if shaWhileAwaiting != shaBeforePatch {
		t.Fatalf("PRD-010 violated: production script mutated before patch/approve!")
	}
	patchObj := driftRes["pending_patch"].(map[string]any)
	gateID := patchObj["gate_id"].(string)

	// Approve patch -> creates .bak, swaps script, replays 8-col window merge!
	rApp, _ := client.call(5, "patch/approve", map[string]any{"gate_id": gateID})
	appRes := rApp["result"].(map[string]any)
	if appRes["applied"] != true || appRes["replay_merged_domains"].(float64) < 3 {
		t.Fatalf("patch/approve unexpected result: %+v", appRes)
	}

	// Rollback .bak -> restores exact initial script SHA-256!
	rRb, _ := client.call(6, "patch/rollback", map[string]any{"target_script": "scripts/merge_window.go"})
	if rRb["result"].(map[string]any)["rolled_back"] != true {
		t.Fatalf("patch/rollback failed: %+v", rRb)
	}
	shaAfterRb, _ := staging.FileSHA256(prodScript)
	if shaAfterRb != shaBeforePatch {
		t.Fatalf("rollback SHA mismatch")
	}

	// 5. TST-017: Zero-LLM offline graceful degradation (both Edge & Cloud pointed to closed port)!
	client.call(7, "collector/configure", map[string]any{
		"edge_provider":  "ollama",
		"edge_base_url":  "http://127.0.0.1:19/v1",
		"cloud_provider": "openai-compatible",
		"cloud_base_url": "http://127.0.0.1:19/v1",
	})
	tOffline := time.Now()
	rOff, _ := client.call(8, "batch/run-now", map[string]any{"scenario": "normal"})
	if time.Since(tOffline) > 2*time.Second {
		t.Fatalf("TST-017 offline fallback took too long: %v", time.Since(tOffline))
	}
	offRes := rOff["result"].(map[string]any)
	if offRes["final_state"] != "completed" || offRes["offline_fallback"] != true {
		t.Fatalf("TST-017 offline fallback unexpected result: %+v", offRes)
	}

	// Clean $/shutdown
	rShut, _ := client.call(9, "$/shutdown", nil)
	if rShut["result"] != nil {
		t.Fatalf("expected nil $/shutdown result, got %+v", rShut)
	}
}

func TestClassifyReplaceInheritedGroupsAndRootDomainSnapshot(t *testing.T) {
	ws := t.TempDir()
	_, client, cleanup := startInMemoryRPC(t, ws)
	defer cleanup()

	findRow := func(snapResp map[string]any, dom string) map[string]any {
		rows := snapResp["result"].(map[string]any)["rows"].([]any)
		for _, raw := range rows {
			m := raw.(map[string]any)
			if m["domain"] == dom {
				return m
			}
		}
		return nil
	}

	// 1. Snapshot includes root_domain="acm.org" for dl.acm.org without changing 11-col TSV on disk
	s1, _ := client.call(1, "ledger/snapshot", map[string]any{"search": "dl.acm.org"})
	row1 := findRow(s1, "dl.acm.org")
	if row1 == nil || row1["root_domain"] != "acm.org" {
		t.Fatalf("expected dl.acm.org with root_domain=acm.org, got %+v", row1)
	}

	// 2. Replace inherited cat-research on dl.acm.org -> keep only intl-route-needed
	client.call(2, "ledger/classify", map[string]any{
		"domain":  "dl.acm.org",
		"groups":  []string{"intl-route-needed"},
		"replace": true,
	})
	s2, _ := client.call(3, "ledger/snapshot", map[string]any{"search": "dl.acm.org"})
	row2 := findRow(s2, "dl.acm.org")
	grps2 := row2["groups"].([]any)
	if len(grps2) != 1 || grps2[0] != "intl-route-needed" {
		t.Fatalf("expected [intl-route-needed] after replace:true, got %+v", grps2)
	}

	// 3. Clear all groups on dl.acm.org to [] -> cleanly unclassified
	client.call(4, "ledger/classify", map[string]any{
		"domain":  "dl.acm.org",
		"groups":  []string{},
		"replace": true,
	})
	s3, _ := client.call(5, "ledger/snapshot", map[string]any{"search": "dl.acm.org"})
	row3 := findRow(s3, "dl.acm.org")
	grps3 := row3["groups"].([]any)
	if len(grps3) != 0 {
		t.Fatalf("expected empty groups [] after clearing with replace:true, got %+v", grps3)
	}
}
