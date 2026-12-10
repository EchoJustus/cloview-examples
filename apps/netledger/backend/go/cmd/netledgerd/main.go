package main

import (
	"context"
	"flag"
	"fmt"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"

	"cloview/netledgerd/internal/rpc"
	"cloview/netledgerd/internal/staging"
)

func main() {
	var (
		workspaceFlag  string
		execScriptFlag string
		windowFlag     string
		ledgerFlag     string
		groupsFlag     string
		outFlag        string
	)
	flag.StringVar(&workspaceFlag, "workspace", "", "NetLedger plain-text workspace directory")
	flag.StringVar(&execScriptFlag, "exec-merge-script", "", "Internal scrubbed-env dry-run script execution mode")
	flag.StringVar(&windowFlag, "window", "", "Window TSV path for --exec-merge-script")
	flag.StringVar(&ledgerFlag, "ledger", "", "Input domain-ledger.tsv path for --exec-merge-script")
	flag.StringVar(&groupsFlag, "groups", "", "Groups directory path for --exec-merge-script")
	flag.StringVar(&outFlag, "out", "", "Output ledger path for --exec-merge-script")
	flag.Parse()

	// Child sandbox mode for scrubbed-env tool_patch dry-run verification.
	if execScriptFlag != "" {
		_, _, err := staging.RunMergeScriptDirect(execScriptFlag, windowFlag, ledgerFlag, groupsFlag, outFlag)
		if err != nil {
			fmt.Fprintln(os.Stderr, err.Error())
			os.Exit(2)
		}
		os.Exit(0)
	}

	wsDir := workspaceFlag
	if envWS := os.Getenv("NETLEDGER_WORKSPACE_DIR"); envWS != "" {
		wsDir = envWS
	}
	if wsDir == "" {
		if dataDir := os.Getenv("NETLEDGER_DATA_DIR"); dataDir != "" {
			wsDir = filepath.Join(dataDir, "workspace")
		} else {
			home, _ := os.UserHomeDir()
			wsDir = filepath.Join(home, ".cloview-netledger", "workspace")
		}
	}

	tempRoot := os.Getenv("NETLEDGER_TEMP_DIR")
	if tempRoot == "" {
		tempRoot = filepath.Join(os.TempDir(), "cloview-netledger")
	}
	plotDir := filepath.Join(tempRoot, "plots")

	srv, err := rpc.NewServer(wsDir, plotDir, os.Stdout)
	if err != nil {
		fmt.Fprintf(os.Stderr, "netledgerd startup error: %v\n", err)
		os.Exit(1)
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	if err := srv.Serve(ctx, os.Stdin); err != nil {
		fmt.Fprintf(os.Stderr, "netledgerd stdin error: %v\n", err)
		os.Exit(1)
	}
}
