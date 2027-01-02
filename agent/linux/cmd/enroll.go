package main

import (
	"bufio"
	"context"
	"flag"
	"fmt"
	"io"
	"os"
	"os/user"
	"strconv"
	"strings"
	"time"

	"platform/agent/common/enroll"
)

// runEnroll handles "platform-agent-linux enroll". The token is read from a file or standard input,
// never from the command line, where other users could see it.
func runEnroll(args []string, stdin io.Reader, stdout, stderr io.Writer) int {
	flags := flag.NewFlagSet("enroll", flag.ContinueOnError)
	flags.SetOutput(stderr)
	opts := enroll.Options{OwnerUID: -1, OwnerGID: -1}
	var tokenFile, serviceUser string
	flags.StringVar(&opts.CoreURL, "core-url", "", "Core Agent port, for example https://host:9443")
	flags.StringVar(&opts.CAFile, "ca", "", "install CA certificate from the administrator")
	flags.StringVar(&tokenFile, "token-file", "-", "file holding the one-time token; - reads standard input")
	flags.StringVar(&opts.CredDir, "credential-dir", "/etc/platform/agent", "where the key and certificate go")
	flags.StringVar(&opts.EnvFile, "env-file", "/etc/platform/agent.env", "Agent settings file")
	flags.StringVar(&opts.StateDir, "state-dir", "/var/lib/platform/agent", "Agent state directory")
	flags.StringVar(&serviceUser, "user", "platform-agent", "account that runs the Agent; empty keeps the current owner")
	if err := flags.Parse(args); err != nil {
		return exitConfig
	}
	fail := func(err error) int {
		fmt.Fprintln(stderr, "enrollment failed:", err)
		return exitConfig
	}
	if opts.CoreURL == "" || opts.CAFile == "" {
		flags.Usage()
		return exitConfig
	}
	if serviceUser != "" {
		account, err := user.Lookup(serviceUser)
		if err != nil {
			return fail(fmt.Errorf("account %q not found; install the Agent package first: %w", serviceUser, err))
		}
		if opts.OwnerUID, err = strconv.Atoi(account.Uid); err != nil {
			return fail(err)
		}
		if opts.OwnerGID, err = strconv.Atoi(account.Gid); err != nil {
			return fail(err)
		}
	}
	source := stdin
	if tokenFile != "-" {
		f, err := os.Open(tokenFile)
		if err != nil {
			return fail(err)
		}
		defer f.Close()
		source = f
	}
	line, err := bufio.NewReader(io.LimitReader(source, 1024)).ReadString('\n')
	if err != nil && err != io.EOF {
		return fail(err)
	}
	opts.Token = strings.TrimSpace(line)
	if opts.HostName, err = os.Hostname(); err != nil {
		return fail(err)
	}
	opts.OSName, opts.OSVersion = osRelease("/etc/os-release")

	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	result, err := enroll.Run(ctx, opts)
	if err != nil {
		return fail(err)
	}
	fmt.Fprintf(stdout, "Enrolled as %s. Start with: systemctl enable --now platform-agent\n", result.AgentID)
	return 0
}

func osRelease(path string) (name, version string) {
	data, err := os.ReadFile(path)
	if err != nil {
		return "", ""
	}
	for _, line := range strings.Split(string(data), "\n") {
		key, value, _ := strings.Cut(line, "=")
		value = strings.Trim(value, `"`)
		switch key {
		case "ID":
			name = value
		case "VERSION_ID":
			version = value
		}
	}
	return name, version
}
