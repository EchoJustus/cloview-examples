package ledger

import (
	"bufio"
	"bytes"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

// StandardGroups lists the 7 canonical plain-text domain governance files in workspace/groups/.
var StandardGroups = []string{
	"intl-route-needed",
	"risk-fraud-ads",
	"risk-adult",
	"cat-work",
	"cat-research",
	"cat-game",
	"cat-entertainment",
}

var groupPurposes = map[string]string{
	"intl-route-needed": "Overseas domains suffering high latency (D/F grade) or timeouts over DIRECT route.",
	"risk-fraud-ads":    "Fraud, phishing, ad-exchange, and silent background telemetry tracking domains.",
	"risk-adult":        "Adult / NSFW content risk domains.",
	"cat-work":          "Enterprise productivity, collaboration, and cloud engineering infrastructure.",
	"cat-research":      "Academic literature, open-source repositories, technical docs, and AI research.",
	"cat-game":          "Game platforms, matchmaking services, and patch distribution CDNs.",
	"cat-entertainment": "Video/audio streaming, social communities, and general entertainment sites.",
}

// GroupManager manages workspace/groups/*.txt lists and fast suffix inheritance lookups.
type GroupManager struct {
	GroupsDir string
	Entries   map[string]map[string]struct{} // groupSlug -> set of normalized root/exact domains
}

// LoadGroupManager reads all *.txt files under groupsDir.
func LoadGroupManager(groupsDir string) (*GroupManager, error) {
	gm := &GroupManager{
		GroupsDir: groupsDir,
		Entries:   make(map[string]map[string]struct{}),
	}
	for _, g := range StandardGroups {
		gm.Entries[g] = make(map[string]struct{})
	}
	if err := os.MkdirAll(groupsDir, 0o755); err != nil {
		return nil, err
	}
	dirEntries, err := os.ReadDir(groupsDir)
	if err != nil {
		return nil, err
	}
	for _, de := range dirEntries {
		if de.IsDir() || !strings.HasSuffix(strings.ToLower(de.Name()), ".txt") {
			continue
		}
		slug := strings.TrimSuffix(de.Name(), filepath.Ext(de.Name()))
		if _, ok := gm.Entries[slug]; !ok {
			gm.Entries[slug] = make(map[string]struct{})
		}
		data, rerr := os.ReadFile(filepath.Join(groupsDir, de.Name()))
		if rerr != nil {
			return nil, rerr
		}
		scanner := bufio.NewScanner(bytes.NewReader(data))
		for scanner.Scan() {
			line := strings.TrimSpace(scanner.Text())
			if line == "" || strings.HasPrefix(line, "#") {
				continue
			}
			dom, ok, _ := NormalizeDomain(line)
			if ok {
				gm.Entries[slug][dom] = struct{}{}
			}
		}
	}
	return gm, nil
}

// AllGroupNames returns sorted group slugs present in workspace/groups/.
func (gm *GroupManager) AllGroupNames() []string {
	names := make([]string, 0, len(gm.Entries))
	for k := range gm.Entries {
		names = append(names, k)
	}
	sort.Strings(names)
	return names
}

// GroupCount returns the number of unique entries in a group list.
func (gm *GroupManager) GroupCount(group string) int {
	return len(gm.Entries[group])
}

// GroupsForDomain returns sorted group slugs matching domain (exact or parent suffix match),
// merged with any explicit fallback groups when no suffix entry overrides it.
func (gm *GroupManager) GroupsForDomain(domain string, existing []string) []string {
	d := strings.TrimSuffix(strings.ToLower(strings.TrimSpace(domain)), ".")
	if d == "" {
		return existing
	}
	matched := make(map[string]struct{})
	for _, e := range existing {
		if e != "" && e != "-" {
			matched[e] = struct{}{}
		}
	}
	parts := strings.Split(d, ".")
	for i := 0; i < len(parts)-1; i++ {
		cand := strings.Join(parts[i:], ".")
		for slug, domSet := range gm.Entries {
			if _, ok := domSet[cand]; ok {
				matched[slug] = struct{}{}
			}
		}
	}
	if len(matched) == 0 {
		return []string{}
	}
	out := make([]string, 0, len(matched))
	for g := range matched {
		out = append(out, g)
	}
	sort.Strings(out)
	return out
}

// IsClassified returns true if domain (or any of its parent domains) belongs to at least one group.
func (gm *GroupManager) IsClassified(domain string) bool {
	return len(gm.GroupsForDomain(domain, nil)) > 0
}

// SaveGroupFile atomically writes a single groups/<slug>.txt file with sorted unique ASCII lines.
func (gm *GroupManager) SaveGroupFile(slug string) error {
	domSet, ok := gm.Entries[slug]
	if !ok {
		domSet = make(map[string]struct{})
		gm.Entries[slug] = domSet
	}
	doms := make([]string, 0, len(domSet))
	for d := range domSet {
		doms = append(doms, d)
	}
	sort.Strings(doms)

	purpose := groupPurposes[slug]
	if purpose == "" {
		purpose = "Custom NetLedger user-defined domain classification group."
	}
	var buf bytes.Buffer
	fmt.Fprintf(&buf, "# NetLedger Managed Domain Group: %s\n", slug)
	fmt.Fprintf(&buf, "# Purpose: %s\n", purpose)
	buf.WriteString("# Compatible with Clash/Mihomo domain text list & AdGuard rule imports.\n")
	fmt.Fprintf(&buf, "# Updated: %s\n", time.Now().UTC().Format(time.RFC3339))
	for _, d := range doms {
		buf.WriteString(d)
		buf.WriteByte('\n')
	}
	return AtomicWriteFile(filepath.Join(gm.GroupsDir, slug+".txt"), buf.Bytes())
}

// SaveAllStandardGroups writes all standard group files (useful during initial seeding).
func (gm *GroupManager) SaveAllStandardGroups() error {
	for _, slug := range StandardGroups {
		if err := gm.SaveGroupFile(slug); err != nil {
			return err
		}
	}
	return nil
}

// GroupAssignment maps a root or exact domain to one or more group slugs.
type GroupAssignment struct {
	Domain  string   `json:"domain"`
	Groups  []string `json:"groups"`
	Replace bool     `json:"replace,omitempty"`
}

// ApplyAssignments updates groups/*.txt atomically and returns the sorted list of modified files.
// When Replace is true, any existing exact or parent-suffix entry covering a.Domain in groups
// outside a.Groups is removed so gm.GroupsForDomain(dom, nil) strictly matches a.Groups.
func (gm *GroupManager) ApplyAssignments(assignments []GroupAssignment) ([]string, error) {
	dirty := make(map[string]struct{})
	for _, a := range assignments {
		dom, ok, _ := NormalizeDomain(a.Domain)
		if !ok {
			continue
		}
		parts := strings.Split(dom, ".")
		suffixCands := make([]string, 0, len(parts))
		for i := 0; i < len(parts)-1; i++ {
			suffixCands = append(suffixCands, strings.Join(parts[i:], "."))
		}
		if a.Replace {
			wantSet := make(map[string]struct{}, len(a.Groups))
			for _, g := range a.Groups {
				slug := strings.TrimSpace(strings.TrimSuffix(g, ".txt"))
				if slug != "" && slug != "-" {
					wantSet[slug] = struct{}{}
				}
			}
			for slug, domSet := range gm.Entries {
				if _, wanted := wantSet[slug]; !wanted {
					for _, cand := range suffixCands {
						if _, exists := domSet[cand]; exists {
							delete(domSet, cand)
							dirty[slug] = struct{}{}
						}
					}
				}
			}
		}
		for _, g := range a.Groups {
			slug := strings.TrimSpace(strings.TrimSuffix(g, ".txt"))
			if slug == "" || slug == "-" {
				continue
			}
			if _, ok := gm.Entries[slug]; !ok {
				gm.Entries[slug] = make(map[string]struct{})
			}
			alreadyCovered := false
			if a.Replace {
				for _, cand := range suffixCands {
					if _, exists := gm.Entries[slug][cand]; exists {
						alreadyCovered = true
						break
					}
				}
			}
			if !alreadyCovered {
				if _, exists := gm.Entries[slug][dom]; !exists {
					gm.Entries[slug][dom] = struct{}{}
					dirty[slug] = struct{}{}
				}
			}
		}
	}
	updatedFiles := make([]string, 0, len(dirty))
	for slug := range dirty {
		if err := gm.SaveGroupFile(slug); err != nil {
			return nil, err
		}
		updatedFiles = append(updatedFiles, slug+".txt")
	}
	sort.Strings(updatedFiles)
	return updatedFiles, nil
}

// RulesetExportResult reports exported Clash/Mihomo and AdGuard ruleset files.
type RulesetExportResult struct {
	Group        string   `json:"group"`
	Format       string   `json:"format"`
	ExportedPath string   `json:"exported_path"`
	ClashPath    string   `json:"clash_path"`
	AdGuardPath  string   `json:"adguard_path"`
	RuleCount    int      `json:"rule_count"`
	Files        []string `json:"files"`
}

// ExportRuleset exports Clash/Mihomo domain-set (+.domain) and AdGuard (||domain^) files
// into workspace/exports/ without mutating the clean plain-text groups/*.txt sources.
func (gm *GroupManager) ExportRuleset(workspaceDir, group, format, customOutRel string) (*RulesetExportResult, error) {
	exportsDir := filepath.Join(workspaceDir, "exports")
	if err := os.MkdirAll(exportsDir, 0o755); err != nil {
		return nil, err
	}
	group = strings.TrimSpace(strings.TrimSuffix(group, ".txt"))
	if group == "" || group == "all" || group == "All" {
		group = "intl-route-needed"
	}
	domSet := gm.Entries[group]
	doms := make([]string, 0, len(domSet))
	for d := range domSet {
		doms = append(doms, d)
	}
	sort.Strings(doms)

	var clashYAML bytes.Buffer
	fmt.Fprintf(&clashYAML, "# Clash / Mihomo domain-set exported by NetLedger (%s)\n", group)
	clashYAML.WriteString("payload:\n")
	for _, d := range doms {
		fmt.Fprintf(&clashYAML, "  - '+.%s'\n", d)
	}

	var adguardTxt bytes.Buffer
	fmt.Fprintf(&adguardTxt, "! AdGuard domain filter exported by NetLedger (%s)\n", group)
	for _, d := range doms {
		fmt.Fprintf(&adguardTxt, "||%s^\n", d)
	}

	clashPath := filepath.Join(exportsDir, group+"-clash.yaml")
	adguardPath := filepath.Join(exportsDir, group+"-adguard.txt")

	if customOutRel != "" {
		cleanRel := filepath.Clean(customOutRel)
		if strings.HasPrefix(cleanRel, "..") || filepath.IsAbs(cleanRel) {
			return nil, fmt.Errorf("ERR_PATH_OUTSIDE_WORKSPACE: %s", customOutRel)
		}
		target := filepath.Join(workspaceDir, cleanRel)
		if strings.Contains(strings.ToLower(format), "adguard") {
			adguardPath = target
		} else {
			clashPath = target
		}
	}

	var written []string
	fmtLower := strings.ToLower(strings.TrimSpace(format))
	writeClash := fmtLower == "" || fmtLower == "both" || strings.Contains(fmtLower, "clash") || strings.Contains(fmtLower, "mihomo") || strings.Contains(fmtLower, "yaml")
	writeAdGuard := fmtLower == "" || fmtLower == "both" || strings.Contains(fmtLower, "adguard")

	if writeClash {
		if err := AtomicWriteFile(clashPath, clashYAML.Bytes()); err != nil {
			return nil, err
		}
		rel, _ := filepath.Rel(workspaceDir, clashPath)
		written = append(written, filepath.ToSlash(rel))
	}
	if writeAdGuard {
		if err := AtomicWriteFile(adguardPath, adguardTxt.Bytes()); err != nil {
			return nil, err
		}
		rel, _ := filepath.Rel(workspaceDir, adguardPath)
		written = append(written, filepath.ToSlash(rel))
	}

	primaryPath := ""
	if len(written) > 0 {
		primaryPath = written[0]
	}
	clashRel, _ := filepath.Rel(workspaceDir, clashPath)
	adguardRel, _ := filepath.Rel(workspaceDir, adguardPath)

	return &RulesetExportResult{
		Group:        group,
		Format:       format,
		ExportedPath: primaryPath,
		ClashPath:    filepath.ToSlash(clashRel),
		AdGuardPath:  filepath.ToSlash(adguardRel),
		RuleCount:    len(doms),
		Files:        written,
	}, nil
}
