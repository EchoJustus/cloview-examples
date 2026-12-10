package staging

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"cloview/netledgerd/internal/collector"
)

// TST-010, TST-011, TST-012, TST-013:
// - Production scripts/ SHA-256 immutability prior to patch/approve (TST-010)
// - Scrubbed-env secret stripping & poison non-monotonic patch rejection (TST-011)
// - Hash-conflict protection, .bak snapshot + atomic swap, and .bak rollback (TST-012)
// - Reject patch cleanup leaving original script 100% intact (TST-013)
func TestTST010_011_012_013_ScriptSandboxHITLLockAndRollback(t *testing.T) {
	ws := t.TempDir()
	if err := collector.SeedWorkspace(ws); err != nil {
		t.Fatalf("SeedWorkspace: %v", err)
	}

	// TST-011 Part A: ScrubEnvironment strips all API keys, secrets, tokens, and proxies.
	rawEnv := []string{
		"PATH=C:\\Windows\\system32",
		"OPENAI_API_KEY=sk-secret-openai-123",
		"ANTHROPIC_API_KEY=sk-ant-456",
		"GEMINI_API_KEY=ai-gem-789",
		"CLOUD_LLM_API_KEY=cloud-999",
		"MY_CUSTOM_SECRET=topsecret",
		"BEARER_TOKEN=tok-abc",
		"HTTPS_PROXY=http://127.0.0.1:7890",
	}
	scrubbed := ScrubEnvironment(rawEnv)
	joined := strings.Join(scrubbed, "\n")
	for _, forbidden := range []string{"OPENAI_API_KEY", "ANTHROPIC_API_KEY", "GEMINI_API_KEY", "CLOUD_LLM_API_KEY", "SECRET", "TOKEN", "HTTPS_PROXY"} {
		if strings.Contains(joined, forbidden) {
			t.Fatalf("TST-011 violated: secret variable %s leaked into scrubbed env: %v", forbidden, scrubbed)
		}
	}

	prodScript := filepath.Join(ws, "scripts", "merge_window.go")
	initialSHA, err := FileSHA256(prodScript)
	if err != nil {
		t.Fatalf("FileSHA256: %v", err)
	}
	v2Win := collector.ScenarioFixturePath(ws, "format_drift_patch")

	// TST-011 Part B: Poison patch 1 attempting os.Getenv("CLOUD_LLM_API_KEY") MUST fail dry-run!
	poisonEnvPatch := collector.PatchedMergeScriptV2 + "\nvar leak = os.Getenv(\"CLOUD_LLM_API_KEY\")\n"
	if _, err := StageAndDryRun(context.Background(), ws, "patch-poison-env", "scripts/merge_window.go", "poison", poisonEnvPatch, v2Win); err == nil {
		t.Fatalf("TST-011 violated: poison os.Getenv patch should have been rejected")
	}

	// TST-011 Part C: Poison patch 2 breaking worst_rtt_ms monotonicity (MonotonicWorst = false) MUST fail dry-run!
	// api.semanticscholar.org in seeded ledger has worst_rtt_ms=2640 [F], while v2Win has 1540 [D].
	poisonNonMonotonic := strings.ReplaceAll(collector.PatchedMergeScriptV2, "MonotonicWorst           = true", "MonotonicWorst           = false")
	_, err = StageAndDryRun(context.Background(), ws, "patch-poison-mono", "scripts/merge_window.go", "poison2", poisonNonMonotonic, v2Win)
	var se *StagingError
	if err == nil || !errors.As(err, &se) || se.Code != ErrCodePatchDryRunFailed {
		t.Fatalf("TST-011 violated: expected ErrCodePatchDryRunFailed (-32104) on monotonicity regression, got %v", err)
	}

	// TST-010: Valid v2 patch stages cleanly, while production script SHA-256 stays 100% unchanged!
	manifest, err := StageAndDryRun(context.Background(), ws, "patch-0001", "scripts/merge_window.go", "Support 8-column v2 proxy window", collector.PatchedMergeScriptV2, v2Win)
	if err != nil {
		t.Fatalf("StageAndDryRun valid v2 patch failed: %v", err)
	}
	if !strings.Contains(manifest.UnifiedDiff, "+	AcceptedColumns          = \"7,8\"") {
		t.Fatalf("UnifiedDiff missing expected line addition:\n%s", manifest.UnifiedDiff)
	}
	shaWhilePending, _ := FileSHA256(prodScript)
	if shaWhilePending != initialSHA {
		t.Fatalf("TST-010 violated: production script SHA changed before patch/approve!")
	}

	// TST-013: RejectPatch purges staging and keeps production script untouched.
	if _, err := RejectPatch(ws, "patch-0001"); err != nil {
		t.Fatalf("RejectPatch: %v", err)
	}
	if pending, _ := LoadPendingPatch(ws); pending != nil {
		t.Fatalf("expected nil pending patch after RejectPatch, got %+v", pending)
	}
	if shaAfterReject, _ := FileSHA256(prodScript); shaAfterReject != initialSHA {
		t.Fatalf("TST-013 violated: production script modified on reject")
	}

	// Re-stage and test TST-012 hash conflict check + ApprovePatch (.bak) + RollbackPatch!
	manifest2, err := StageAndDryRun(context.Background(), ws, "patch-0002", "scripts/merge_window.go", "Support 8-col", collector.PatchedMergeScriptV2, v2Win)
	if err != nil {
		t.Fatalf("re-stage failed: %v", err)
	}

	// Wrong expected_base_sha256 MUST fail with ERR_PATCH_HASH_CONFLICT (-32103)
	_, err = ApprovePatch(ws, "patch-0002", "deadbeef00000000")
	if err == nil || !errors.As(err, &se) || se.Code != ErrCodePatchHashConflict {
		t.Fatalf("TST-012 violated: expected ErrCodePatchHashConflict (-32103), got %v", err)
	}

	// Valid human approval creates .bak and swaps production script
	appRes, err := ApprovePatch(ws, "patch-0002", manifest2.ExpectedBaseSHA256)
	if err != nil || !appRes.Applied {
		t.Fatalf("ApprovePatch failed: %v", err)
	}
	shaAfterApprove, _ := FileSHA256(prodScript)
	if shaAfterApprove == initialSHA || shaAfterApprove != appRes.NewSHA256 {
		t.Fatalf("expected updated production script SHA after approve")
	}
	if _, err := os.Stat(filepath.Join(ws, filepath.FromSlash(appRes.BackupPath))); err != nil {
		t.Fatalf("expected .bak file at %s: %v", appRes.BackupPath, err)
	}

	// One-click rollback restores exact initial SHA-256!
	rbRes, err := RollbackPatch(ws, "scripts/merge_window.go", "latest")
	if err != nil || !rbRes.RolledBack {
		t.Fatalf("RollbackPatch failed: %v", err)
	}
	shaAfterRollback, _ := FileSHA256(prodScript)
	if shaAfterRollback != initialSHA {
		t.Fatalf("TST-012 violated: rollback SHA %s != initial SHA %s", shaAfterRollback, initialSHA)
	}
}
