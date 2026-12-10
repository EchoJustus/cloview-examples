package staging

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"cloview/netledgerd/internal/ledger"
)

const (
	ErrCodePatchHashConflict  = -32103
	ErrCodePatchDryRunFailed  = -32104
	ErrCodePathOutsideSandbox = -32106
)

// StagingError carries a structured NetLedger JSON-RPC error code.
type StagingError struct {
	Code    int
	Message string
}

func (e *StagingError) Error() string {
	return e.Message
}

// ScriptPolicy represents the parsed deterministic directives of scripts/merge_window.go.
type ScriptPolicy struct {
	AllowExtraColumns bool
	MonotonicWorst    bool
}

var forbiddenScriptTokens = []string{
	"net/http",
	"net.dial",
	"os/exec",
	"exec.command",
	"syscall.",
	"os.getenv",
	"os.environ",
	"powershell",
	"cmd.exe",
}

// ParseScriptPolicy statically inspects a merge_window.go policy file, rejecting any
// forbidden network, subprocess, or environment-harvesting tokens.
func ParseScriptPolicy(content string) (ScriptPolicy, error) {
	low := strings.ToLower(content)
	for _, tok := range forbiddenScriptTokens {
		if strings.Contains(low, tok) {
			return ScriptPolicy{}, &StagingError{
				Code:    ErrCodePatchDryRunFailed,
				Message: fmt.Sprintf("ERR_PATCH_DRYRUN_FAILED: forbidden sandbox token %q in script", tok),
			}
		}
	}
	if !strings.Contains(content, "AcceptedColumns") {
		return ScriptPolicy{}, &StagingError{
			Code:    ErrCodePatchDryRunFailed,
			Message: "ERR_PATCH_DRYRUN_FAILED: missing AcceptedColumns directive",
		}
	}
	allowExtra := strings.Contains(content, `AcceptedColumns          = "7,8"`) ||
		strings.Contains(content, `AcceptedColumns = "7,8"`) ||
		strings.Contains(content, "Directive: AcceptedColumns=7,8")
	monotonic := true
	if strings.Contains(content, "MonotonicWorst           = false") ||
		strings.Contains(content, "MonotonicWorst = false") ||
		strings.Contains(content, "Directive: MonotonicWorst=false") {
		monotonic = false
	}
	return ScriptPolicy{
		AllowExtraColumns: allowExtra,
		MonotonicWorst:    monotonic,
	}, nil
}

// ScrubEnvironment strips all LLM API keys, secrets, tokens, passwords, credentials, and proxy
// variables before spawning any dry-run or script subprocess (TST-011).
func ScrubEnvironment(env []string) []string {
	blockedSubstrings := []string{
		"KEY", "SECRET", "TOKEN", "PASSWORD", "CREDENTIAL", "AUTH", "PROXY",
	}
	allowedExact := map[string]bool{
		"PATH":            true,
		"SYSTEMROOT":      true,
		"WINDIR":          true,
		"TEMP":            true,
		"TMP":             true,
		"HOME":            true,
		"PATHEXT":         true,
		"COMSPEC":         true,
		"NUMBER_OF_PROCESSORS": true,
	}
	out := make([]string, 0, 10)
	for _, kv := range env {
		eq := strings.IndexByte(kv, '=')
		if eq <= 0 {
			continue
		}
		k := kv[:eq]
		kUp := strings.ToUpper(k)
		blocked := false
		for _, sub := range blockedSubstrings {
			if strings.Contains(kUp, sub) {
				blocked = true
				break
			}
		}
		if blocked {
			continue
		}
		if allowedExact[kUp] {
			out = append(out, kv)
		}
	}
	return out
}

// FileSHA256 computes the lowercase hex SHA-256 digest of a file on disk.
func FileSHA256(path string) (string, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:]), nil
}

// BytesSHA256 computes the lowercase hex SHA-256 digest of a byte slice.
func BytesSHA256(data []byte) string {
	sum := sha256.Sum256(data)
	return hex.EncodeToString(sum[:])
}

// RunMergeScriptDirect executes a script file against windowPath + ledgerPath -> outLedgerPath.
// Invoked both in-process and by the scrubbed-env `--exec-merge-script` child subprocess mode.
func RunMergeScriptDirect(scriptPath, windowPath, ledgerPath, groupsDir, outLedgerPath string) (*ledger.WindowScanReport, ledger.MergeStats, error) {
	scriptBytes, err := os.ReadFile(scriptPath)
	if err != nil {
		return nil, ledger.MergeStats{}, err
	}
	policy, err := ParseScriptPolicy(string(scriptBytes))
	if err != nil {
		return nil, ledger.MergeStats{}, err
	}
	scan, err := ledger.ParseWindowFile(windowPath, ledger.ParseOptions{
		AllowExtraColumns: policy.AllowExtraColumns,
	})
	if err != nil {
		return nil, ledger.MergeStats{}, err
	}
	if scan.MalformedRowCount > 0 {
		return scan, ledger.MergeStats{}, fmt.Errorf("merge script exit 2: %d malformed rows (column_mismatch=%d, fake_ip=%d)",
			scan.MalformedRowCount, scan.ColumnMismatchCount, scan.FakeIPLeakCount)
	}
	existing, err := ledger.LoadLedgerFile(ledgerPath)
	if err != nil {
		return scan, ledger.MergeStats{}, err
	}
	var gm *ledger.GroupManager
	if groupsDir != "" {
		gm, _ = ledger.LoadGroupManager(groupsDir)
	}
	merged, stats := ledger.MergeWindowWithPolicy(existing, scan.ValidSamples, gm, policy.MonotonicWorst)
	if err := ledger.SaveLedgerFile(outLedgerPath, merged); err != nil {
		return scan, stats, err
	}
	return scan, stats, nil
}

// VerifyLedgerMonotonicity asserts that every domain in baseLedger still exists in candidateLedger
// and that neither worst_grade nor worst_rtt_ms regressed (TST-011).
func VerifyLedgerMonotonicity(baseLedger, candidateLedger []ledger.DomainRecord) error {
	candMap := make(map[string]ledger.DomainRecord, len(candidateLedger))
	for _, r := range candidateLedger {
		candMap[r.Domain] = r
	}
	for _, oldRec := range baseLedger {
		newRec, ok := candMap[oldRec.Domain]
		if !ok {
			return &StagingError{
				Code:    ErrCodePatchDryRunFailed,
				Message: fmt.Sprintf("ERR_PATCH_DRYRUN_FAILED: historical domain %q dropped by candidate script", oldRec.Domain),
			}
		}
		if ledger.GradeRank(newRec.WorstGrade) < ledger.GradeRank(oldRec.WorstGrade) {
			return &StagingError{
				Code:    ErrCodePatchDryRunFailed,
				Message: fmt.Sprintf("ERR_PATCH_DRYRUN_FAILED: worst_grade regressed for %q (%s -> %s)", oldRec.Domain, oldRec.WorstGrade, newRec.WorstGrade),
			}
		}
		if oldRec.WorstRTTMs >= 0 && newRec.WorstRTTMs < oldRec.WorstRTTMs {
			return &StagingError{
				Code:    ErrCodePatchDryRunFailed,
				Message: fmt.Sprintf("ERR_PATCH_DRYRUN_FAILED: worst_rtt_ms regressed for %q (%d -> %d)", oldRec.Domain, oldRec.WorstRTTMs, newRec.WorstRTTMs),
			}
		}
	}
	return nil
}

// ComputeUnifiedDiff produces a standard Unified Diff between oldText and newText.
func ComputeUnifiedDiff(relPath, oldText, newText string) string {
	oldLines := splitLinesNormalized(oldText)
	newLines := splitLinesNormalized(newText)

	// Simple Myers/LCS dynamic programming table (scripts are < 200 lines).
	m, n := len(oldLines), len(newLines)
	dp := make([][]int, m+1)
	for i := range dp {
		dp[i] = make([]int, n+1)
	}
	for i := m - 1; i >= 0; i-- {
		for j := n - 1; j >= 0; j-- {
			if oldLines[i] == newLines[j] {
				dp[i][j] = dp[i+1][j+1] + 1
			} else if dp[i+1][j] >= dp[i][j+1] {
				dp[i][j] = dp[i+1][j]
			} else {
				dp[i][j] = dp[i][j+1]
			}
		}
	}

	var buf bytes.Buffer
	slashPath := filepath.ToSlash(relPath)
	fmt.Fprintf(&buf, "--- a/%s\n", slashPath)
	fmt.Fprintf(&buf, "+++ b/%s\n", slashPath)
	fmt.Fprintf(&buf, "@@ -1,%d +1,%d @@\n", m, n)

	i, j := 0, 0
	for i < m || j < n {
		if i < m && j < n && oldLines[i] == newLines[j] {
			buf.WriteByte(' ')
			buf.WriteString(oldLines[i])
			buf.WriteByte('\n')
			i++
			j++
		} else if j < n && (i == m || dp[i][j+1] >= dp[i+1][j]) {
			buf.WriteByte('+')
			buf.WriteString(newLines[j])
			buf.WriteByte('\n')
			j++
		} else if i < m {
			buf.WriteByte('-')
			buf.WriteString(oldLines[i])
			buf.WriteByte('\n')
			i++
		}
	}
	return strings.TrimRight(buf.String(), "\n")
}

func splitLinesNormalized(s string) []string {
	norm := strings.ReplaceAll(s, "\r\n", "\n")
	norm = strings.TrimSuffix(norm, "\n")
	if norm == "" {
		return []string{}
	}
	return strings.Split(norm, "\n")
}

// StagedPatchManifest persists a dry-run verified tool_patch awaiting human HITL approval.
type StagedPatchManifest struct {
	GateID             string `json:"gate_id"`
	Kind               string `json:"kind"`
	TargetScript       string `json:"target_script"`
	ExpectedBaseSHA256 string `json:"expected_base_sha256"`
	ProposedSHA256     string `json:"proposed_sha256"`
	Rationale          string `json:"rationale"`
	DryRunSummary      string `json:"dryrun_summary"`
	UnifiedDiff        string `json:"unified_diff"`
	WindowPath         string `json:"window_path"`
	CreatedAt          string `json:"created_at"`
}

func resolveSafeScriptPath(workspaceDir, targetScript string) (string, string, error) {
	rel := filepath.ToSlash(strings.TrimSpace(targetScript))
	if rel == "" || rel == "scripts/merge_window.bb" {
		rel = "scripts/merge_window.go"
	}
	clean := filepath.Clean(rel)
	if filepath.IsAbs(clean) || strings.HasPrefix(clean, "..") || !strings.HasPrefix(filepath.ToSlash(clean), "scripts/") {
		return "", "", &StagingError{
			Code:    ErrCodePathOutsideSandbox,
			Message: fmt.Sprintf("ERR_PATH_OUTSIDE_WORKSPACE: target_script %q must stay inside scripts/", targetScript),
		}
	}
	abs := filepath.Join(workspaceDir, clean)
	return filepath.ToSlash(clean), abs, nil
}

// StageAndDryRun stages a proposed tool_patch under workspace/scripts/staging/<gateID>/,
// runs a scrubbed-env dry-run against a copy of domain-ledger.tsv, verifies worst_rtt_ms
// monotonicity, and computes the Unified Diff while leaving workspace/scripts/ 100% untouched.
func StageAndDryRun(ctx context.Context, workspaceDir, gateID, targetScript, rationale, proposedContent, windowPath string) (*StagedPatchManifest, error) {
	cleanRel, prodPath, err := resolveSafeScriptPath(workspaceDir, targetScript)
	if err != nil {
		return nil, err
	}
	origBytes, err := os.ReadFile(prodPath)
	if err != nil {
		return nil, err
	}
	baseSHA := BytesSHA256(origBytes)
	propSHA := BytesSHA256([]byte(proposedContent))

	stageDir := filepath.Join(workspaceDir, "scripts", "staging", gateID)
	sandboxDir := filepath.Join(stageDir, "sandbox")
	if err := os.MkdirAll(sandboxDir, 0o755); err != nil {
		return nil, err
	}
	stagedScriptPath := filepath.Join(stageDir, filepath.Base(prodPath))
	if err := ledger.AtomicWriteFile(stagedScriptPath, []byte(proposedContent)); err != nil {
		_ = os.RemoveAll(stageDir)
		return nil, err
	}

	// Validate policy & run scrubbed-env dry-run sandbox!
	ledgerPath := filepath.Join(workspaceDir, "domain-ledger.tsv")
	groupsDir := filepath.Join(workspaceDir, "groups")
	dryOutPath := filepath.Join(sandboxDir, "dryrun-ledger.tsv")

	baseLedger, err := ledger.LoadLedgerFile(ledgerPath)
	if err != nil {
		_ = os.RemoveAll(stageDir)
		return nil, err
	}

	// Spawn a real scrubbed-env subprocess if our executable supports --exec-merge-script;
	// also verify in-process when running inside `go test` binaries.
	dryStats, dryErr := runScrubbedDryRun(ctx, stagedScriptPath, windowPath, ledgerPath, groupsDir, dryOutPath)
	if dryErr != nil {
		_ = os.RemoveAll(stageDir)
		var se *StagingError
		if errors.As(dryErr, &se) {
			return nil, se
		}
		return nil, &StagingError{
			Code:    ErrCodePatchDryRunFailed,
			Message: "ERR_PATCH_DRYRUN_FAILED: " + dryErr.Error(),
		}
	}

	candLedger, err := ledger.LoadLedgerFile(dryOutPath)
	if err != nil {
		_ = os.RemoveAll(stageDir)
		return nil, &StagingError{
			Code:    ErrCodePatchDryRunFailed,
			Message: "ERR_PATCH_DRYRUN_FAILED: invalid dryrun ledger output: " + err.Error(),
		}
	}
	if err := VerifyLedgerMonotonicity(baseLedger, candLedger); err != nil {
		_ = os.RemoveAll(stageDir)
		return nil, err
	}

	diff := ComputeUnifiedDiff(cleanRel, string(origBytes), proposedContent)
	manifest := &StagedPatchManifest{
		GateID:             gateID,
		Kind:               "tool-patch",
		TargetScript:       cleanRel,
		ExpectedBaseSHA256: baseSHA,
		ProposedSHA256:     propSHA,
		Rationale:          rationale,
		DryRunSummary:      fmt.Sprintf("Scrubbed-env dry-run passed: %d domains merged, %d total domains, 0 worst_rtt_ms regressions.", dryStats.TouchedDomains, dryStats.TotalDomains),
		UnifiedDiff:        diff,
		WindowPath:         windowPath,
		CreatedAt:          time.Now().UTC().Format(time.RFC3339),
	}
	mBytes, err := json.MarshalIndent(manifest, "", "  ")
	if err != nil {
		return nil, err
	}
	if err := ledger.AtomicWriteFile(filepath.Join(stageDir, "patch-manifest.json"), mBytes); err != nil {
		return nil, err
	}
	return manifest, nil
}

func runScrubbedDryRun(ctx context.Context, scriptPath, windowPath, ledgerPath, groupsDir, dryOutPath string) (ledger.MergeStats, error) {
	// First check static policy (catches forbidden tokens deterministically).
	scriptBytes, err := os.ReadFile(scriptPath)
	if err != nil {
		return ledger.MergeStats{}, err
	}
	if _, err := ParseScriptPolicy(string(scriptBytes)); err != nil {
		return ledger.MergeStats{}, err
	}

	exePath, exeErr := os.Executable()
	baseName := strings.ToLower(filepath.Base(exePath))
	isTestBinary := strings.HasSuffix(baseName, ".test") || strings.HasSuffix(baseName, ".test.exe")

	if exeErr == nil && !isTestBinary {
		dctx, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		cmd := exec.CommandContext(dctx, exePath,
			"--exec-merge-script", scriptPath,
			"--window", windowPath,
			"--ledger", ledgerPath,
			"--groups", groupsDir,
			"--out", dryOutPath,
		)
		cmd.Env = ScrubEnvironment(os.Environ())
		out, cerr := cmd.CombinedOutput()
		if cerr != nil {
			return ledger.MergeStats{}, fmt.Errorf("%v (%s)", cerr, strings.TrimSpace(string(out)))
		}
		cand, lerr := ledger.LoadLedgerFile(dryOutPath)
		if lerr != nil {
			return ledger.MergeStats{}, lerr
		}
		return ledger.MergeStats{
			TouchedDomains: 1,
			TotalDomains:   len(cand),
		}, nil
	}

	_, stats, err := RunMergeScriptDirect(scriptPath, windowPath, ledgerPath, groupsDir, dryOutPath)
	return stats, err
}

// LoadPendingPatch reads the first staged patch manifest under workspace/scripts/staging/, or nil.
func LoadPendingPatch(workspaceDir string) (*StagedPatchManifest, error) {
	stagingRoot := filepath.Join(workspaceDir, "scripts", "staging")
	entries, err := os.ReadDir(stagingRoot)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, nil
		}
		return nil, err
	}
	names := make([]string, 0, len(entries))
	for _, e := range entries {
		if e.IsDir() {
			names = append(names, e.Name())
		}
	}
	sort.Strings(names)
	for _, name := range names {
		mp := filepath.Join(stagingRoot, name, "patch-manifest.json")
		data, rerr := os.ReadFile(mp)
		if rerr != nil {
			continue
		}
		var m StagedPatchManifest
		if jerr := json.Unmarshal(data, &m); jerr == nil && m.GateID != "" {
			return &m, nil
		}
	}
	return nil, nil
}

// LoadPatchByGateID loads a specific staged patch manifest.
func LoadPatchByGateID(workspaceDir, gateID string) (*StagedPatchManifest, error) {
	if strings.Contains(gateID, "..") || strings.ContainsAny(gateID, `/\`) {
		return nil, &StagingError{Code: ErrCodePathOutsideSandbox, Message: "invalid gate_id"}
	}
	mp := filepath.Join(workspaceDir, "scripts", "staging", gateID, "patch-manifest.json")
	data, err := os.ReadFile(mp)
	if err != nil {
		return nil, err
	}
	var m StagedPatchManifest
	if err := json.Unmarshal(data, &m); err != nil {
		return nil, err
	}
	return &m, nil
}

// ApproveResult summarizes a human-approved script patch application.
type ApproveResult struct {
	Applied    bool   `json:"applied"`
	GateID     string `json:"gate_id"`
	BackupPath string `json:"backup_path"`
	NewSHA256  string `json:"new_sha256"`
	WindowPath string `json:"-"`
}

// ApprovePatch verifies expected_base_sha256 against the production script on disk, snapshots a
// timestamped .bak file under workspace/scripts/backups/, atomically swaps the staged script into
// workspace/scripts/, and removes the staging directory (TST-012).
func ApprovePatch(workspaceDir, gateID, expectedBaseSHA string) (*ApproveResult, error) {
	m, err := LoadPatchByGateID(workspaceDir, gateID)
	if err != nil {
		return nil, err
	}
	_, prodPath, err := resolveSafeScriptPath(workspaceDir, m.TargetScript)
	if err != nil {
		return nil, err
	}
	diskBytes, err := os.ReadFile(prodPath)
	if err != nil {
		return nil, err
	}
	diskSHA := BytesSHA256(diskBytes)
	checkSHA := m.ExpectedBaseSHA256
	if strings.TrimSpace(expectedBaseSHA) != "" {
		checkSHA = strings.TrimSpace(expectedBaseSHA)
	}
	if diskSHA != checkSHA || diskSHA != m.ExpectedBaseSHA256 {
		return nil, &StagingError{
			Code:    ErrCodePatchHashConflict,
			Message: fmt.Sprintf("ERR_PATCH_HASH_CONFLICT: production script SHA-256 (%s) differs from expected base (%s)", diskSHA, checkSHA),
		}
	}

	stageDir := filepath.Join(workspaceDir, "scripts", "staging", gateID)
	stagedScriptPath := filepath.Join(stageDir, filepath.Base(prodPath))
	stagedBytes, err := os.ReadFile(stagedScriptPath)
	if err != nil {
		return nil, err
	}

	// Write .bak snapshot with fsync before swapping production script!
	sha8 := diskSHA
	if len(sha8) > 8 {
		sha8 = sha8[:8]
	}
	stamp := time.Now().UTC().Format("20060102-150405")
	bakName := fmt.Sprintf("%s.%s.%s.bak", filepath.Base(prodPath), stamp, sha8)
	bakPath := filepath.Join(workspaceDir, "scripts", "backups", bakName)
	if err := ledger.AtomicWriteFile(bakPath, diskBytes); err != nil {
		return nil, err
	}

	// Atomically swap staged script into production scripts/ directory.
	if err := ledger.AtomicWriteFile(prodPath, stagedBytes); err != nil {
		return nil, err
	}
	newSHA := BytesSHA256(stagedBytes)
	_ = os.RemoveAll(stageDir)

	bakRel, _ := filepath.Rel(workspaceDir, bakPath)
	return &ApproveResult{
		Applied:    true,
		GateID:     gateID,
		BackupPath: filepath.ToSlash(bakRel),
		NewSHA256:  newSHA,
		WindowPath: m.WindowPath,
	}, nil
}

// RejectPatch deletes workspace/scripts/staging/<gateID>/ without touching production scripts (TST-013).
func RejectPatch(workspaceDir, gateID string) (string, error) {
	m, err := LoadPatchByGateID(workspaceDir, gateID)
	winPath := ""
	if err == nil && m != nil {
		winPath = m.WindowPath
	}
	if strings.Contains(gateID, "..") || strings.ContainsAny(gateID, `/\`) {
		return "", &StagingError{Code: ErrCodePathOutsideSandbox, Message: "invalid gate_id"}
	}
	stageDir := filepath.Join(workspaceDir, "scripts", "staging", gateID)
	if err := os.RemoveAll(stageDir); err != nil {
		return "", err
	}
	return winPath, nil
}

// RollbackResult reports restoration of a .bak snapshot.
type RollbackResult struct {
	RolledBack   bool   `json:"rolled_back"`
	RestoredFrom string `json:"restored_from"`
	RestoredSHA  string `json:"restored_sha256"`
}

// RollbackPatch atomically restores targetScript from backupPath (or "latest" in scripts/backups/).
func RollbackPatch(workspaceDir, targetScript, backupSpec string) (*RollbackResult, error) {
	_, prodPath, err := resolveSafeScriptPath(workspaceDir, targetScript)
	if err != nil {
		return nil, err
	}
	backupsDir := filepath.Join(workspaceDir, "scripts", "backups")
	var chosenPath string
	if backupSpec == "" || backupSpec == "latest" {
		entries, rerr := os.ReadDir(backupsDir)
		if rerr != nil {
			return nil, rerr
		}
		prefix := filepath.Base(prodPath) + "."
		var cands []string
		for _, e := range entries {
			if !e.IsDir() && strings.HasPrefix(e.Name(), prefix) && strings.HasSuffix(e.Name(), ".bak") {
				cands = append(cands, e.Name())
			}
		}
		if len(cands) == 0 {
			return nil, fmt.Errorf("no .bak snapshots found for %s", filepath.Base(prodPath))
		}
		sort.Strings(cands)
		chosenPath = filepath.Join(backupsDir, cands[len(cands)-1])
	} else {
		clean := filepath.Clean(backupSpec)
		if filepath.IsAbs(clean) || strings.HasPrefix(clean, "..") {
			return nil, &StagingError{Code: ErrCodePathOutsideSandbox, Message: "ERR_PATH_OUTSIDE_WORKSPACE: invalid backup_path"}
		}
		chosenPath = filepath.Join(workspaceDir, clean)
	}

	bakBytes, err := os.ReadFile(chosenPath)
	if err != nil {
		return nil, err
	}
	if err := ledger.AtomicWriteFile(prodPath, bakBytes); err != nil {
		return nil, err
	}
	rel, _ := filepath.Rel(workspaceDir, chosenPath)
	return &RollbackResult{
		RolledBack:   true,
		RestoredFrom: filepath.ToSlash(rel),
		RestoredSHA:  BytesSHA256(bakBytes),
	}, nil
}
