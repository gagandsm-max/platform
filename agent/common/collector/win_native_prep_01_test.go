//go:build windows

package collector

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"strings"
	"testing"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

type sdkABIField struct {
	Name   string `json:"name"`
	Offset uint64 `json:"offset"`
	Size   uint64 `json:"size"`
}

type sdkABIFlagMember struct {
	Name         string `json:"name"`
	ByteOffset   uint64 `json:"byte_offset"`
	Mask         uint8  `json:"mask"`
	BitIndex     int    `json:"bit_index"`
	NonzeroBytes int    `json:"nonzero_bytes"`
	Popcount     int    `json:"popcount"`
}

type sdkABIProbeReport struct {
	ProbeVersion  string `json:"probe_version"`
	PointerSize   uint64 `json:"pointer_size"`
	TargetArch    string `json:"target_arch"`
	Compiler      string `json:"compiler"`
	MSCVer        int    `json:"msc_ver"`
	MSCFullVer    uint64 `json:"msc_full_ver"`
	NTDDI_Version uint64 `json:"ntddi_version"`
	Win32_WINNT   uint64 `json:"win32_winnt"`
	APISignatures struct {
		NetioStatusSize   uint64 `json:"netio_status_size"`
		PMIBIfTable2PtrSz uint64 `json:"pmib_if_table2_ptr_size"`
	} `json:"api_signatures"`
	MIBIfTable2 struct {
		Size             uint64 `json:"size"`
		Align            uint64 `json:"align"`
		NumEntriesOffset uint64 `json:"num_entries_offset"`
		NumEntriesSize   uint64 `json:"num_entries_size"`
		TableOffset      uint64 `json:"table_offset"`
		Row0OffsetPtr    uint64 `json:"row0_offset_ptr"`
		RowStridePtr     uint64 `json:"row_stride_ptr"`
	} `json:"mib_if_table2"`
	MIBIfRow2 struct {
		Size   uint64        `json:"size"`
		Align  uint64        `json:"align"`
		Fields []sdkABIField `json:"fields"`
	} `json:"mib_if_row2"`
	FlagsField struct {
		Offset  uint64             `json:"offset"`
		Size    uint64             `json:"size"`
		Members []sdkABIFlagMember `json:"members"`
	} `json:"flags_field"`
	Constants map[string]uint64 `json:"constants"`
}

type sdkABITracedHeader struct {
	Name   string `json:"name"`
	Path   string `json:"path"`
	SHA256 string `json:"sha256"`
	Bytes  uint64 `json:"bytes"`
}

type sdkABIProvenance struct {
	SchemaVersion     string               `json:"schema_version"`
	RunToken          string               `json:"run_token"`
	GitHubRunID       string               `json:"github_run_id"`
	GitHubRunAttempt  string               `json:"github_run_attempt"`
	BaseCommit        string               `json:"base_commit"`
	CandidateCommit   string               `json:"candidate_commit"`
	CandidateTree     string               `json:"candidate_tree"`
	TargetArch        string               `json:"target_arch"`
	StartedUTC        string               `json:"started_utc"`
	CompletedUTC      string               `json:"completed_utc"`
	Compiler          string               `json:"compiler"`
	CompilerPath      string               `json:"compiler_path"`
	CompilerVersion   string               `json:"compiler_version"`
	CompilerSHA256    string               `json:"compiler_sha256"`
	MSCVer            int                  `json:"msc_ver"`
	WindowsSdkDir     string               `json:"windows_sdk_dir"`
	WindowsSDKVersion string               `json:"windows_sdk_version"`
	CompileArgv       []string             `json:"compile_argv"`
	CompileExitCode   int                  `json:"compile_exit_code"`
	ProbeExePath      string               `json:"probe_exe_path"`
	ProbeExeSHA256    string               `json:"probe_exe_sha256"`
	ProbeArgv         []string             `json:"probe_argv"`
	ProbeExitCode     int                  `json:"probe_exit_code"`
	ProbeReportPath   string               `json:"probe_report_path"`
	ProbeReportSHA256 string               `json:"probe_report_sha256"`
	ProbeReportBytes  uint64               `json:"probe_report_bytes"`
	SourceFiles       map[string]string    `json:"source_files"`
	TracedHeaders     []sdkABITracedHeader `json:"traced_headers"`
}

type sdkABIValidationConfig struct {
	ProbeJSONPath            string
	ProvenanceJSONPath       string
	ExpectedRunToken         string
	ExpectedGitHubRunID      string
	ExpectedGitHubRunAttempt string
	PackageDir               string
	RequireExeOnDisk         bool
	RequireHeadersOnDisk     bool
	Now                      time.Time
	MaxAge                   time.Duration
}

func decodeRowGUIDForPrep(raw [16]byte) windows.GUID {
	g := windows.GUID{
		Data1: binary.LittleEndian.Uint32(raw[0:4]),
		Data2: binary.LittleEndian.Uint16(raw[4:6]),
		Data3: binary.LittleEndian.Uint16(raw[6:8]),
	}
	copy(g.Data4[:], raw[8:16])
	return g
}

func isValidSHA256Hex(s string) bool {
	if len(s) != 64 {
		return false
	}
	_, err := hex.DecodeString(s)
	return err == nil
}

func normalizeWindowsOrPosixPath(p string) string {
	p = strings.ReplaceAll(strings.TrimSpace(p), "\\", "/")
	for strings.Contains(p, "//") {
		p = strings.ReplaceAll(p, "//", "/")
	}
	p = strings.TrimRight(p, "/")
	return strings.ToLower(p)
}

func sha256FileBytes(path string) (string, uint64, []byte, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return "", 0, nil, err
	}
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:]), uint64(len(raw)), raw, nil
}

func TestWIN03B_NativeProductionGetIfTable2AndLiveRowObservation(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("NOT_RUN_ON_NON_WINDOWS: requires real Windows iphlpapi.dll GetIfTable2/FreeMibTable")
	}

	if getWindowsIfTable2 == nil || freeWindowsMibTable == nil {
		t.Fatal("default GetIfTable2/FreeMibTable seams must not be nil")
	}
	if reflect.ValueOf(getWindowsIfTable2).Pointer() != reflect.ValueOf(callGetIfTable2).Pointer() {
		t.Fatal("getWindowsIfTable2 seam is overridden; expected real production callGetIfTable2")
	}
	if reflect.ValueOf(freeWindowsMibTable).Pointer() != reflect.ValueOf(callFreeMibTable).Pointer() {
		t.Fatal("freeWindowsMibTable seam is overridden; expected real production callFreeMibTable")
	}

	resetWindowsBackoff()
	t.Cleanup(resetWindowsBackoff)

	rawTable, err := callGetIfTable2()
	if err != nil {
		t.Fatalf("real GetIfTable2 failed: %v", err)
	}
	if rawTable == nil {
		t.Fatal("real GetIfTable2 returned nil table without error")
	}
	defer callFreeMibTable(rawTable)

	rawEntries := rawTable.entries
	if rawEntries == 0 {
		t.Fatal("real GetIfTable2 returned 0 rows; Windows host must expose at least loopback")
	}

	scanCount := rawEntries
	expectRawCap := rawEntries > uint32(maxWindowsInterfaceScanRows)
	if expectRawCap {
		scanCount = uint32(maxWindowsInterfaceScanRows)
	}
	rawRows := unsafe.Slice(&rawTable.rows[0], int(scanCount))

	type expectedRow struct {
		id     string
		name   string
		ifType uint32
		flags  uint8
	}
	expectedByID := make(map[string]expectedRow)
	rawIfTypes := make(map[uint32]int)
	eligibleIfTypes := make(map[uint32]int)
	nonEthernetEligibleIfTypes := make(map[uint32]int)

	var (
		loopbackRows    int
		filterRows      int
		blankNameRows   int
		emptyIDRows     int
		guidIDRows      int
		luidIDRows      int
		rawFlagsOR      uint8
		eligFlagsOR     uint8
		outputStopped   bool
		expectOutputCap bool
	)

	for i := range rawRows {
		r := &rawRows[i]
		rawIfTypes[r.ifType]++
		rawFlagsOR |= r.flags

		if r.ifType == windows.IF_TYPE_SOFTWARE_LOOPBACK {
			loopbackRows++
			continue
		}
		if r.flags&mibIfFlagFilterInterface != 0 {
			filterRows++
			continue
		}

		name := decodeUTF16(r.alias[:])
		if name == "" {
			name = decodeUTF16(r.description[:])
		}
		name = boundedInterfaceName(name)
		if name == "" {
			blankNameRows++
			continue
		}

		id := windowsInterfaceID(decodeRowGUIDForPrep(r.guid), r.luid)
		key := strings.ToLower(strings.TrimSpace(id))
		if key == "" {
			emptyIDRows++
			continue
		}
		if strings.HasPrefix(key, "luid-") {
			luidIDRows++
		} else {
			guidIDRows++
		}

		if outputStopped {
			continue
		}
		if _, exists := expectedByID[key]; exists {
			expectedByID[key] = expectedRow{
				id:     id,
				name:   name,
				ifType: r.ifType,
				flags:  r.flags,
			}
			continue
		}
		if len(expectedByID) >= maxWindowsInterfaces {
			expectOutputCap = true
			outputStopped = true
			continue
		}
		expectedByID[key] = expectedRow{
			id:     id,
			name:   name,
			ifType: r.ifType,
			flags:  r.flags,
		}
		eligibleIfTypes[r.ifType]++
		eligFlagsOR |= r.flags
		if r.ifType != windows.IF_TYPE_ETHERNET_CSMACD {
			nonEthernetEligibleIfTypes[r.ifType]++
		}
	}

	directOut, directTrunc, directErr := extractBoundedWindowsInterfacesFromTable(rawTable)
	if directErr != nil {
		t.Fatalf("extractBoundedWindowsInterfacesFromTable failed: %v", directErr)
	}

	got1, trunc1, err1 := readInterfaceTable()
	if err1 != nil {
		t.Fatalf("production readInterfaceTable poll 1 failed: %v", err1)
	}
	got2, trunc2, err2 := readInterfaceTable()
	if err2 != nil {
		t.Fatalf("production readInterfaceTable poll 2 failed: %v", err2)
	}

	if len(got1) > maxWindowsInterfaces || len(got2) > maxWindowsInterfaces {
		t.Fatalf("eligible output exceeded maxWindowsInterfaces=%d: poll1=%d poll2=%d", maxWindowsInterfaces, len(got1), len(got2))
	}
	if len(directOut) != len(got1) || directTrunc != trunc1 {
		t.Fatalf("direct table extract vs readInterfaceTable mismatch: direct=(%d,%v) read=(%d,%v)", len(directOut), directTrunc, len(got1), trunc1)
	}
	if trunc1 != trunc2 {
		t.Fatalf("truncation mismatch across consecutive polls: poll1=%v poll2=%v", trunc1, trunc2)
	}
	if trunc1 != (expectRawCap || expectOutputCap) {
		t.Fatalf("truncation flag mismatch: got=%v want=%v (rawCap=%v outputCap=%v)", trunc1, expectRawCap || expectOutputCap, expectRawCap, expectOutputCap)
	}

	if len(got1) != len(expectedByID) {
		t.Fatalf("eligible count=%d want %d", len(got1), len(expectedByID))
	}

	seen1 := make(map[string]string, len(got1))
	for _, iface := range got1 {
		key := strings.ToLower(strings.TrimSpace(iface.id))
		if key == "" || iface.name == "" {
			t.Fatalf("emitted empty id/name in native readInterfaceTable: %+v", iface)
		}
		if len(iface.name) > 128 || boundedInterfaceName(iface.name) != iface.name {
			t.Fatalf("unbounded interface label emitted: len=%d", len(iface.name))
		}
		if _, dup := seen1[key]; dup {
			t.Fatalf("duplicate interface_id emitted in native output")
		}
		seen1[key] = iface.name

		exp, ok := expectedByID[key]
		if !ok {
			t.Fatalf("unexpected excluded/unknown interface emitted (ifType/FilterInterface invariant violated)")
		}
		if exp.id != iface.id || exp.name != iface.name {
			t.Fatalf("emitted identity/name diverged from raw GetIfTable2 row")
		}
	}

	if len(got1) != len(got2) {
		t.Fatalf("poll-to-poll eligible count instability: poll1=%d poll2=%d", len(got1), len(got2))
	}
	for _, iface := range got2 {
		key := strings.ToLower(strings.TrimSpace(iface.id))
		if name1, ok := seen1[key]; !ok || name1 != iface.name {
			t.Fatalf("poll-to-poll identity/name instability observed")
		}
	}

	collectors := NewDefaultCollectors(maxWindowsInterfaces)
	var netCollector HostCollector
	for _, c := range collectors {
		if c.Name() == "windows_network" {
			netCollector = c
			break
		}
	}
	if netCollector == nil {
		t.Fatal("NewDefaultCollectors missing windows_network collector")
	}

	samples, cerr := netCollector.Collect(context.Background())
	switch {
	case trunc1:
		if cerr == nil || !strings.Contains(cerr.Error(), "WINDOWS_INTERFACE_COVERAGE_TRUNCATED") {
			t.Fatalf("truncated native enumeration did not surface WINDOWS_INTERFACE_COVERAGE_TRUNCATED: err=%v samples=%d", cerr, len(samples))
		}
	case len(got1) == 0:
		if cerr == nil || !strings.Contains(cerr.Error(), "WINDOWS_COLLECTOR_NO_EVIDENCE") || len(samples) != 0 {
			t.Fatalf("zero eligible rows must surface WINDOWS_COLLECTOR_NO_EVIDENCE with 0 samples: err=%v samples=%d", cerr, len(samples))
		}
	default:
		if cerr != nil {
			t.Fatalf("windows_network Collect failed on valid native host: %v", cerr)
		}
		wantSamples := len(got1) * 6
		if len(samples) != wantSamples {
			t.Fatalf("sample count=%d want %d (6 metrics x %d eligible interfaces)", len(samples), wantSamples, len(got1))
		}
		metricsByID := make(map[string]map[string]bool, len(got1))
		for _, s := range samples {
			if math.IsNaN(s.Value) || math.IsInf(s.Value, 0) || s.Value < 0 {
				t.Fatalf("invalid network metric value %v for %s", s.Value, s.MetricKey)
			}
			ifaceName := s.Labels["interface"]
			ifaceID := s.Labels["interface_id"]
			key := strings.ToLower(strings.TrimSpace(ifaceID))
			expectedName, ok := seen1[key]
			if !ok || ifaceName == "" || ifaceName != expectedName {
				t.Fatalf("Collect emitted mismatched or excluded interface label for %s", s.MetricKey)
			}
			if metricsByID[key] == nil {
				metricsByID[key] = make(map[string]bool, 6)
			}
			metricsByID[key][s.MetricKey] = true
		}
		expectedKeys := []string{
			"system.network.rx.bytes",
			"system.network.tx.bytes",
			"system.network.rx.errors",
			"system.network.tx.errors",
			"system.network.rx.dropped",
			"system.network.tx.dropped",
		}
		for key := range seen1 {
			m := metricsByID[key]
			for _, mk := range expectedKeys {
				if !m[mk] {
					t.Fatalf("missing metric %s for eligible interface", mk)
				}
			}
		}

		samples2, cerr2 := netCollector.Collect(context.Background())
		if cerr2 != nil || len(samples2) != wantSamples {
			t.Fatalf("immediate repeat Collect failed: err=%v samples=%d want=%d", cerr2, len(samples2), wantSamples)
		}
	}

	// Privacy-safe structured summary (counts, numeric types, and masks only; no host names/GUIDs/MACs).
	t.Logf("NATIVE_GETIFTABLE2_OK raw_entries=%d scanned=%d loopback=%d live_filter_rows=%d blank_name=%d empty_id=%d eligible_unique=%d truncated=%v guid_ids=%d luid_ids=%d samples=%d",
		rawEntries, scanCount, loopbackRows, filterRows, blankNameRows, emptyIDRows, len(got1), trunc1, guidIDRows, luidIDRows, len(samples))
	t.Logf("NATIVE_IFTYPES_OBSERVED raw=%v eligible=%v non_ethernet_eligible=%v raw_flags_or=0x%02x eligible_flags_or=0x%02x",
		rawIfTypes, eligibleIfTypes, nonEthernetEligibleIfTypes, rawFlagsOR, eligFlagsOR)
	if filterRows == 0 {
		t.Logf("LIVE_FILTER_INTERFACE_ROW_OBSERVED=false count=0 (hosted machine returned no live FilterInterface=1 row; FilterInterface bit discrimination is proven via SDK ABI probe and synthetic fixture, not observed on a live filter row)")
	} else {
		t.Logf("LIVE_FILTER_INTERFACE_ROW_OBSERVED=true count=%d (verified excluded from eligible output and Collect samples)", filterRows)
	}
}

func validateSDKABIProvenanceAndCompare(cfg sdkABIValidationConfig) (*sdkABIProbeReport, *sdkABIProvenance, error) {
	if strings.TrimSpace(cfg.ProbeJSONPath) == "" {
		return nil, nil, errors.New("SDK_ABI_PROBE_MISSING: AMRUD_WIN_SDK_ABI_PROBE_JSON is unset")
	}
	if strings.TrimSpace(cfg.ProvenanceJSONPath) == "" {
		return nil, nil, errors.New("SDK_ABI_PROVENANCE_MISSING: AMRUD_WIN_SDK_ABI_PROVENANCE_JSON is unset")
	}
	if strings.TrimSpace(cfg.ExpectedRunToken) == "" {
		return nil, nil, errors.New("SDK_ABI_RUN_TOKEN_MISSING: AMRUD_WIN_RUN_TOKEN is unset")
	}
	if unsafe.Sizeof(uintptr(0)) != 8 {
		return nil, nil, fmt.Errorf("expected 64-bit windows/amd64 pointer size=8, got %d", unsafe.Sizeof(uintptr(0)))
	}

	probeSHA, probeLen, rawProbe, err := sha256FileBytes(cfg.ProbeJSONPath)
	if err != nil {
		return nil, nil, fmt.Errorf("failed reading SDK ABI probe JSON (%s): %w", cfg.ProbeJSONPath, err)
	}
	rawProv, err := os.ReadFile(cfg.ProvenanceJSONPath)
	if err != nil {
		return nil, nil, fmt.Errorf("failed reading SDK ABI provenance JSON (%s): %w", cfg.ProvenanceJSONPath, err)
	}

	var sdk sdkABIProbeReport
	if err := json.Unmarshal(bytes.TrimPrefix(rawProbe, []byte{0xEF, 0xBB, 0xBF}), &sdk); err != nil {
		return nil, nil, fmt.Errorf("invalid SDK ABI probe JSON: %w", err)
	}
	var prov sdkABIProvenance
	if err := json.Unmarshal(bytes.TrimPrefix(rawProv, []byte{0xEF, 0xBB, 0xBF}), &prov); err != nil {
		return nil, nil, fmt.Errorf("invalid SDK ABI provenance JSON: %w", err)
	}

	if prov.SchemaVersion != "win-sdk-abi-provenance-v1" {
		return nil, nil, fmt.Errorf("unexpected provenance schema_version %q", prov.SchemaVersion)
	}
	if prov.RunToken != cfg.ExpectedRunToken {
		return nil, nil, fmt.Errorf("stale or cross-run SDK provenance: run_token=%q want=%q", prov.RunToken, cfg.ExpectedRunToken)
	}
	if cfg.ExpectedGitHubRunID != "" && prov.GitHubRunID != cfg.ExpectedGitHubRunID {
		return nil, nil, fmt.Errorf("provenance github_run_id=%q want=%q", prov.GitHubRunID, cfg.ExpectedGitHubRunID)
	}
	if cfg.ExpectedGitHubRunAttempt != "" && prov.GitHubRunAttempt != cfg.ExpectedGitHubRunAttempt {
		return nil, nil, fmt.Errorf("provenance github_run_attempt=%q want=%q", prov.GitHubRunAttempt, cfg.ExpectedGitHubRunAttempt)
	}

	started, err := time.Parse(time.RFC3339Nano, prov.StartedUTC)
	if err != nil {
		return nil, nil, fmt.Errorf("invalid provenance started_utc %q: %w", prov.StartedUTC, err)
	}
	completed, err := time.Parse(time.RFC3339Nano, prov.CompletedUTC)
	if err != nil {
		return nil, nil, fmt.Errorf("invalid provenance completed_utc %q: %w", prov.CompletedUTC, err)
	}
	if completed.Before(started) {
		return nil, nil, fmt.Errorf("provenance completed_utc (%s) precedes started_utc (%s)", prov.CompletedUTC, prov.StartedUTC)
	}
	now := cfg.Now
	if now.IsZero() {
		now = time.Now().UTC()
	}
	maxAge := cfg.MaxAge
	if maxAge <= 0 {
		maxAge = 30 * time.Minute
	}
	if age := now.Sub(completed); age > maxAge || age < -2*time.Minute {
		return nil, nil, fmt.Errorf("stale or clock-skewed SDK provenance age=%s (max=%s)", age, maxAge)
	}

	if prov.CompileExitCode != 0 || prov.ProbeExitCode != 0 {
		return nil, nil, fmt.Errorf("non-zero SDK probe exit in provenance: compile=%d probe=%d", prov.CompileExitCode, prov.ProbeExitCode)
	}
	if len(prov.CompileArgv) == 0 || len(prov.ProbeArgv) == 0 {
		return nil, nil, errors.New("provenance missing compile_argv or probe_argv")
	}
	if prov.ProbeReportBytes != probeLen || !strings.EqualFold(prov.ProbeReportSHA256, probeSHA) {
		return nil, nil, fmt.Errorf("probe report binding mismatch: actual=(%s,%d) provenance=(%s,%d)", probeSHA, probeLen, prov.ProbeReportSHA256, prov.ProbeReportBytes)
	}

	if prov.TargetArch != "amd64" || sdk.TargetArch != "amd64" {
		return nil, nil, fmt.Errorf("target_arch mismatch: provenance=%q probe=%q want=amd64", prov.TargetArch, sdk.TargetArch)
	}
	if prov.Compiler != "msvc" || sdk.Compiler != "msvc" {
		return nil, nil, fmt.Errorf("unsupported or mock compiler: provenance=%q probe=%q want=msvc", prov.Compiler, sdk.Compiler)
	}
	if prov.MSCVer < 1900 || sdk.MSCVer != prov.MSCVer || sdk.MSCFullVer == 0 {
		return nil, nil, fmt.Errorf("invalid MSVC version binding: prov_msc_ver=%d probe_msc_ver=%d probe_msc_full_ver=%d", prov.MSCVer, sdk.MSCVer, sdk.MSCFullVer)
	}
	if !strings.HasSuffix(normalizeWindowsOrPosixPath(prov.CompilerPath), "/cl.exe") || !isValidSHA256Hex(prov.CompilerSHA256) || strings.TrimSpace(prov.CompilerVersion) == "" {
		return nil, nil, fmt.Errorf("invalid compiler identity in provenance: path=%q version=%q sha256=%q", prov.CompilerPath, prov.CompilerVersion, prov.CompilerSHA256)
	}
	if strings.TrimSpace(prov.WindowsSdkDir) == "" || strings.TrimSpace(prov.WindowsSDKVersion) == "" {
		return nil, nil, errors.New("provenance missing windows_sdk_dir or windows_sdk_version")
	}

	if strings.TrimSpace(prov.ProbeExePath) == "" || !isValidSHA256Hex(prov.ProbeExeSHA256) {
		return nil, nil, errors.New("provenance missing probe_exe_path or valid probe_exe_sha256")
	}
	if cfg.RequireExeOnDisk {
		exeSHA, _, _, err := sha256FileBytes(prov.ProbeExePath)
		if err != nil {
			return nil, nil, fmt.Errorf("failed hashing compiled probe executable %q: %w", prov.ProbeExePath, err)
		}
		if !strings.EqualFold(exeSHA, prov.ProbeExeSHA256) {
			return nil, nil, fmt.Errorf("compiled probe exe hash mismatch: actual=%s provenance=%s", exeSHA, prov.ProbeExeSHA256)
		}
	}

	pkgDir := cfg.PackageDir
	if strings.TrimSpace(pkgDir) == "" {
		pkgDir = "."
	}
	requiredSources := map[string]string{
		"agent/common/collector/collector_windows.go":                   filepath.Join(pkgDir, "collector_windows.go"),
		"agent/common/collector/collector_windows_test.go":              filepath.Join(pkgDir, "collector_windows_test.go"),
		"agent/common/collector/win_native_prep_01_test.go":             filepath.Join(pkgDir, "win_native_prep_01_test.go"),
		"agent/common/collector/testdata/win_abi_probe/win_abi_probe.c": filepath.Join(pkgDir, "testdata", "win_abi_probe", "win_abi_probe.c"),
	}
	for repoRel, localPath := range requiredSources {
		wantSHA, ok := prov.SourceFiles[repoRel]
		if !ok || !isValidSHA256Hex(wantSHA) {
			return nil, nil, fmt.Errorf("provenance missing valid source hash for %s", repoRel)
		}
		actualSHA, _, _, err := sha256FileBytes(localPath)
		if err != nil {
			return nil, nil, fmt.Errorf("failed hashing candidate source %s (%s): %w", repoRel, localPath, err)
		}
		if !strings.EqualFold(actualSHA, wantSHA) {
			return nil, nil, fmt.Errorf("source hash mismatch for %s: actual=%s provenance=%s", repoRel, actualSHA, wantSHA)
		}
	}

	normSDKDir := normalizeWindowsOrPosixPath(prov.WindowsSdkDir)
	if len(prov.TracedHeaders) == 0 {
		return nil, nil, errors.New("provenance missing traced_headers from cl.exe /showIncludes")
	}
	requiredSDKHeaders := map[string]bool{
		"netioapi.h": false,
		"iphlpapi.h": false,
		"ifdef.h":    false,
		"ipifcons.h": false,
	}
	for _, h := range prov.TracedHeaders {
		normPath := normalizeWindowsOrPosixPath(h.Path)
		name := strings.ToLower(strings.TrimSpace(h.Name))
		if name == "" || normPath == "" || h.Bytes == 0 || !isValidSHA256Hex(h.SHA256) {
			return nil, nil, fmt.Errorf("invalid traced_header record: %+v", h)
		}
		if strings.Contains(normPath, "/mock") || strings.Contains(normPath, "mock_sdk") || strings.Contains(normPath, "/testdata/") {
			return nil, nil, fmt.Errorf("disallowed non-SDK/mock traced header path: %s", h.Path)
		}
		if cfg.RequireHeadersOnDisk {
			hdrSHA, hdrLen, _, err := sha256FileBytes(h.Path)
			if err != nil {
				return nil, nil, fmt.Errorf("failed reading traced SDK header %q: %w", h.Path, err)
			}
			if hdrLen != h.Bytes || !strings.EqualFold(hdrSHA, h.SHA256) {
				return nil, nil, fmt.Errorf("traced header %q hash/size mismatch: actual=(%s,%d) prov=(%s,%d)", h.Path, hdrSHA, hdrLen, h.SHA256, h.Bytes)
			}
		}
		if _, req := requiredSDKHeaders[name]; req {
			if !strings.HasPrefix(normPath, normSDKDir+"/") {
				return nil, nil, fmt.Errorf("required SDK header %s (%s) is outside windows_sdk_dir (%s)", name, h.Path, prov.WindowsSdkDir)
			}
			requiredSDKHeaders[name] = true
		}
	}
	for name, seen := range requiredSDKHeaders {
		if !seen {
			return nil, nil, fmt.Errorf("traced_headers missing required installed Windows SDK header %s", name)
		}
	}

	if sdk.ProbeVersion != "win-native-prep-02-v1" {
		return nil, nil, fmt.Errorf("unexpected SDK ABI probe version %q", sdk.ProbeVersion)
	}
	if sdk.PointerSize != uint64(unsafe.Sizeof(uintptr(0))) {
		return nil, nil, fmt.Errorf("SDK pointer_size=%d != Go uintptr size=%d", sdk.PointerSize, unsafe.Sizeof(uintptr(0)))
	}
	if sdk.APISignatures.NetioStatusSize != 4 || sdk.APISignatures.PMIBIfTable2PtrSz != uint64(unsafe.Sizeof(uintptr(0))) {
		return nil, nil, fmt.Errorf("unexpected SDK API signature sizes: %+v", sdk.APISignatures)
	}

	var goRow mibIfRow2
	if got, want := uint64(unsafe.Sizeof(goRow)), sdk.MIBIfRow2.Size; got != want {
		return nil, nil, fmt.Errorf("MIB_IF_ROW2 size mismatch: Go=%d SDK=%d", got, want)
	}
	if got, want := uint64(unsafe.Alignof(goRow)), sdk.MIBIfRow2.Align; got != want {
		return nil, nil, fmt.Errorf("MIB_IF_ROW2 align mismatch: Go=%d SDK=%d", got, want)
	}

	goFields := map[string]struct {
		offset uint64
		size   uint64
	}{
		"InterfaceLuid":               {uint64(unsafe.Offsetof(goRow.luid)), uint64(unsafe.Sizeof(goRow.luid))},
		"InterfaceIndex":              {uint64(unsafe.Offsetof(goRow.index)), uint64(unsafe.Sizeof(goRow.index))},
		"InterfaceGuid":               {uint64(unsafe.Offsetof(goRow.guid)), uint64(unsafe.Sizeof(goRow.guid))},
		"Alias":                       {uint64(unsafe.Offsetof(goRow.alias)), uint64(unsafe.Sizeof(goRow.alias))},
		"Description":                 {uint64(unsafe.Offsetof(goRow.description)), uint64(unsafe.Sizeof(goRow.description))},
		"PhysicalAddressLength":       {uint64(unsafe.Offsetof(goRow.physicalAddressLength)), uint64(unsafe.Sizeof(goRow.physicalAddressLength))},
		"PhysicalAddress":             {uint64(unsafe.Offsetof(goRow.physicalAddress)), uint64(unsafe.Sizeof(goRow.physicalAddress))},
		"PermanentPhysicalAddress":    {uint64(unsafe.Offsetof(goRow.permanentAddress)), uint64(unsafe.Sizeof(goRow.permanentAddress))},
		"Mtu":                         {uint64(unsafe.Offsetof(goRow.mtu)), uint64(unsafe.Sizeof(goRow.mtu))},
		"Type":                        {uint64(unsafe.Offsetof(goRow.ifType)), uint64(unsafe.Sizeof(goRow.ifType))},
		"TunnelType":                  {uint64(unsafe.Offsetof(goRow.tunnelType)), uint64(unsafe.Sizeof(goRow.tunnelType))},
		"MediaType":                   {uint64(unsafe.Offsetof(goRow.mediaType)), uint64(unsafe.Sizeof(goRow.mediaType))},
		"PhysicalMediumType":          {uint64(unsafe.Offsetof(goRow.physicalMediumType)), uint64(unsafe.Sizeof(goRow.physicalMediumType))},
		"AccessType":                  {uint64(unsafe.Offsetof(goRow.accessType)), uint64(unsafe.Sizeof(goRow.accessType))},
		"DirectionType":               {uint64(unsafe.Offsetof(goRow.directionType)), uint64(unsafe.Sizeof(goRow.directionType))},
		"InterfaceAndOperStatusFlags": {uint64(unsafe.Offsetof(goRow.flags)), uint64(unsafe.Sizeof(goRow.flags))},
		"OperStatus":                  {uint64(unsafe.Offsetof(goRow.operStatus)), uint64(unsafe.Sizeof(goRow.operStatus))},
		"AdminStatus":                 {uint64(unsafe.Offsetof(goRow.adminStatus)), uint64(unsafe.Sizeof(goRow.adminStatus))},
		"MediaConnectState":           {uint64(unsafe.Offsetof(goRow.mediaConnectState)), uint64(unsafe.Sizeof(goRow.mediaConnectState))},
		"NetworkGuid":                 {uint64(unsafe.Offsetof(goRow.networkGuid)), uint64(unsafe.Sizeof(goRow.networkGuid))},
		"ConnectionType":              {uint64(unsafe.Offsetof(goRow.connectionType)), uint64(unsafe.Sizeof(goRow.connectionType))},
		"TransmitLinkSpeed":           {uint64(unsafe.Offsetof(goRow.transmitSpeed)), uint64(unsafe.Sizeof(goRow.transmitSpeed))},
		"ReceiveLinkSpeed":            {uint64(unsafe.Offsetof(goRow.receiveSpeed)), uint64(unsafe.Sizeof(goRow.receiveSpeed))},
		"InOctets":                    {uint64(unsafe.Offsetof(goRow.inOctets)), uint64(unsafe.Sizeof(goRow.inOctets))},
		"InUcastPkts":                 {uint64(unsafe.Offsetof(goRow.inUcastPkts)), uint64(unsafe.Sizeof(goRow.inUcastPkts))},
		"InNUcastPkts":                {uint64(unsafe.Offsetof(goRow.inNUcastPkts)), uint64(unsafe.Sizeof(goRow.inNUcastPkts))},
		"InDiscards":                  {uint64(unsafe.Offsetof(goRow.inDiscards)), uint64(unsafe.Sizeof(goRow.inDiscards))},
		"InErrors":                    {uint64(unsafe.Offsetof(goRow.inErrors)), uint64(unsafe.Sizeof(goRow.inErrors))},
		"InUnknownProtos":             {uint64(unsafe.Offsetof(goRow.inUnknownProtos)), uint64(unsafe.Sizeof(goRow.inUnknownProtos))},
		"InUcastOctets":               {uint64(unsafe.Offsetof(goRow.inUcastOctets)), uint64(unsafe.Sizeof(goRow.inUcastOctets))},
		"InMulticastOctets":           {uint64(unsafe.Offsetof(goRow.inMulticastOctets)), uint64(unsafe.Sizeof(goRow.inMulticastOctets))},
		"InBroadcastOctets":           {uint64(unsafe.Offsetof(goRow.inBroadcastOctets)), uint64(unsafe.Sizeof(goRow.inBroadcastOctets))},
		"OutOctets":                   {uint64(unsafe.Offsetof(goRow.outOctets)), uint64(unsafe.Sizeof(goRow.outOctets))},
		"OutUcastPkts":                {uint64(unsafe.Offsetof(goRow.outUcastPkts)), uint64(unsafe.Sizeof(goRow.outUcastPkts))},
		"OutNUcastPkts":               {uint64(unsafe.Offsetof(goRow.outNUcastPkts)), uint64(unsafe.Sizeof(goRow.outNUcastPkts))},
		"OutDiscards":                 {uint64(unsafe.Offsetof(goRow.outDiscards)), uint64(unsafe.Sizeof(goRow.outDiscards))},
		"OutErrors":                   {uint64(unsafe.Offsetof(goRow.outErrors)), uint64(unsafe.Sizeof(goRow.outErrors))},
		"OutUcastOctets":              {uint64(unsafe.Offsetof(goRow.outUcastOctets)), uint64(unsafe.Sizeof(goRow.outUcastOctets))},
		"OutMulticastOctets":          {uint64(unsafe.Offsetof(goRow.outMulticastOctets)), uint64(unsafe.Sizeof(goRow.outMulticastOctets))},
		"OutBroadcastOctets":          {uint64(unsafe.Offsetof(goRow.outBroadcastOctets)), uint64(unsafe.Sizeof(goRow.outBroadcastOctets))},
		"OutQLen":                     {uint64(unsafe.Offsetof(goRow.outQLen)), uint64(unsafe.Sizeof(goRow.outQLen))},
	}

	if len(sdk.MIBIfRow2.Fields) != len(goFields) {
		return nil, nil, fmt.Errorf("SDK field count=%d want %d", len(sdk.MIBIfRow2.Fields), len(goFields))
	}
	seenFields := make(map[string]bool, len(goFields))
	for _, sf := range sdk.MIBIfRow2.Fields {
		gf, ok := goFields[sf.Name]
		if !ok {
			return nil, nil, fmt.Errorf("unexpected SDK field %q not mapped in Go", sf.Name)
		}
		if seenFields[sf.Name] {
			return nil, nil, fmt.Errorf("duplicate SDK field %q", sf.Name)
		}
		seenFields[sf.Name] = true
		if gf.offset != sf.Offset || gf.size != sf.Size {
			return nil, nil, fmt.Errorf("field %s mismatch: Go(offset=%d,size=%d) vs SDK(offset=%d,size=%d)", sf.Name, gf.offset, gf.size, sf.Offset, sf.Size)
		}
	}

	var goTbl mibIfTable2
	var twoRows [2]mibIfRow2
	goRow0PtrOff := uint64(uintptr(unsafe.Pointer(&goTbl.rows[0])) - uintptr(unsafe.Pointer(&goTbl)))
	goRowStridePtr := uint64(uintptr(unsafe.Pointer(&twoRows[1])) - uintptr(unsafe.Pointer(&twoRows[0])))

	if got, want := uint64(unsafe.Sizeof(goTbl)), sdk.MIBIfTable2.Size; got != want {
		return nil, nil, fmt.Errorf("MIB_IF_TABLE2 size mismatch: Go=%d SDK=%d", got, want)
	}
	if got, want := uint64(unsafe.Alignof(goTbl)), sdk.MIBIfTable2.Align; got != want {
		return nil, nil, fmt.Errorf("MIB_IF_TABLE2 align mismatch: Go=%d SDK=%d", got, want)
	}
	if got, want := uint64(unsafe.Offsetof(goTbl.entries)), sdk.MIBIfTable2.NumEntriesOffset; got != want {
		return nil, nil, fmt.Errorf("MIB_IF_TABLE2 NumEntries offset mismatch: Go=%d SDK=%d", got, want)
	}
	if got, want := uint64(unsafe.Sizeof(goTbl.entries)), sdk.MIBIfTable2.NumEntriesSize; got != want {
		return nil, nil, fmt.Errorf("MIB_IF_TABLE2 NumEntries size mismatch: Go=%d SDK=%d", got, want)
	}
	if got, want := uint64(unsafe.Offsetof(goTbl.rows)), sdk.MIBIfTable2.TableOffset; got != want {
		return nil, nil, fmt.Errorf("MIB_IF_TABLE2 Table offset mismatch: Go=%d SDK=%d", got, want)
	}
	if goRow0PtrOff != sdk.MIBIfTable2.Row0OffsetPtr {
		return nil, nil, fmt.Errorf("MIB_IF_TABLE2 first-row pointer offset mismatch: Go=%d SDK=%d", goRow0PtrOff, sdk.MIBIfTable2.Row0OffsetPtr)
	}
	if goRowStridePtr != sdk.MIBIfTable2.RowStridePtr || goRowStridePtr != sdk.MIBIfRow2.Size {
		return nil, nil, fmt.Errorf("MIB_IF_ROW2 stride mismatch: Go=%d SDK_stride=%d SDK_row_size=%d", goRowStridePtr, sdk.MIBIfTable2.RowStridePtr, sdk.MIBIfRow2.Size)
	}

	goIFTypes := map[string]uint32{
		"IF_TYPE_OTHER":             windows.IF_TYPE_OTHER,
		"IF_TYPE_ETHERNET_CSMACD":   windows.IF_TYPE_ETHERNET_CSMACD,
		"IF_TYPE_PPP":               windows.IF_TYPE_PPP,
		"IF_TYPE_SOFTWARE_LOOPBACK": windows.IF_TYPE_SOFTWARE_LOOPBACK,
		"IF_TYPE_IEEE80211":         windows.IF_TYPE_IEEE80211,
		"IF_TYPE_TUNNEL":            windows.IF_TYPE_TUNNEL,
	}
	for name, goVal := range goIFTypes {
		sdkVal, ok := sdk.Constants[name]
		if !ok {
			return nil, nil, fmt.Errorf("SDK probe missing constant %s", name)
		}
		if uint64(goVal) != sdkVal {
			return nil, nil, fmt.Errorf("constant %s mismatch: Go=%d SDK=%d", name, goVal, sdkVal)
		}
	}

	if sdk.FlagsField.Offset != uint64(unsafe.Offsetof(goRow.flags)) || sdk.FlagsField.Size != uint64(unsafe.Sizeof(goRow.flags)) {
		return nil, nil, fmt.Errorf("InterfaceAndOperStatusFlags field mismatch: Go(offset=%d,size=%d) vs SDK(offset=%d,size=%d)",
			unsafe.Offsetof(goRow.flags), unsafe.Sizeof(goRow.flags), sdk.FlagsField.Offset, sdk.FlagsField.Size)
	}
	expectedFlagMembers := map[string]bool{
		"HardwareInterface": true,
		"FilterInterface":   true,
		"ConnectorPresent":  true,
		"NotAuthenticated":  true,
		"NotMediaConnected": true,
		"Paused":            true,
		"LowPower":          true,
		"EndPointInterface": true,
	}
	if len(sdk.FlagsField.Members) != len(expectedFlagMembers) {
		return nil, nil, fmt.Errorf("InterfaceAndOperStatusFlags member count=%d want %d (all 8 documented SDK members)", len(sdk.FlagsField.Members), len(expectedFlagMembers))
	}
	flagByName := make(map[string]sdkABIFlagMember, len(expectedFlagMembers))
	seenMasks := make(map[uint8]string, len(expectedFlagMembers))
	seenBitIndices := make(map[int]string, len(expectedFlagMembers))
	for _, m := range sdk.FlagsField.Members {
		if !expectedFlagMembers[m.Name] {
			return nil, nil, fmt.Errorf("unknown InterfaceAndOperStatusFlags member %q", m.Name)
		}
		if _, dup := flagByName[m.Name]; dup {
			return nil, nil, fmt.Errorf("duplicate InterfaceAndOperStatusFlags member %q", m.Name)
		}
		if m.NonzeroBytes != 1 || m.Popcount != 1 || m.ByteOffset != 0 || m.BitIndex < 0 || m.BitIndex >= 8 || m.Mask != uint8(1<<uint(m.BitIndex)) {
			return nil, nil, fmt.Errorf("SDK bitfield member %q had inconsistent layout: %+v", m.Name, m)
		}
		if prev, dup := seenMasks[m.Mask]; dup {
			return nil, nil, fmt.Errorf("SDK bitfield masks collided between %q and %q (mask=0x%02x)", prev, m.Name, m.Mask)
		}
		if prev, dup := seenBitIndices[m.BitIndex]; dup {
			return nil, nil, fmt.Errorf("SDK bitfield bit_index collided between %q and %q (bit=%d)", prev, m.Name, m.BitIndex)
		}
		seenMasks[m.Mask] = m.Name
		seenBitIndices[m.BitIndex] = m.Name
		flagByName[m.Name] = m
	}
	for reqName := range expectedFlagMembers {
		if _, ok := flagByName[reqName]; !ok {
			return nil, nil, fmt.Errorf("SDK probe missing InterfaceAndOperStatusFlags member %q", reqName)
		}
	}

	sdkFilter := flagByName["FilterInterface"]
	if mibIfFlagFilterInterface != sdkFilter.Mask || mibIfFlagFilterInterfaceBit != sdkFilter.BitIndex {
		return nil, nil, fmt.Errorf("Go FilterInterface constant mismatch: Go(bit=%d,mask=0x%02x) vs SDK(bit=%d,mask=0x%02x)",
			mibIfFlagFilterInterfaceBit, mibIfFlagFilterInterface, sdkFilter.BitIndex, sdkFilter.Mask)
	}

	ethType := uint32(sdk.Constants["IF_TYPE_ETHERNET_CSMACD"])
	for bit := 0; bit < 8; bit++ {
		mask := uint8(1 << bit)
		collected := shouldCollectWindowsInterface(ethType, mask)
		wantCollected := bit != sdkFilter.BitIndex
		if collected != wantCollected {
			return nil, nil, fmt.Errorf("bit %d (0x%02x) collected=%v want %v (SDK FilterInterface bit=%d)", bit, mask, collected, wantCollected, sdkFilter.BitIndex)
		}
	}
	for _, m := range sdk.FlagsField.Members {
		if m.Name == "FilterInterface" {
			continue
		}
		if !shouldCollectWindowsInterface(ethType, m.Mask) {
			return nil, nil, fmt.Errorf("non-filter SDK flag %s (mask=0x%02x) falsely excluded", m.Name, m.Mask)
		}
		if shouldCollectWindowsInterface(ethType, m.Mask|sdkFilter.Mask) {
			return nil, nil, fmt.Errorf("FilterInterface combined with %s (mask=0x%02x) failed to exclude", m.Name, m.Mask|sdkFilter.Mask)
		}
	}

	return &sdk, &prov, nil
}

func TestWIN03B_InstalledSDKABIComparison(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("NOT_RUN_ON_NON_WINDOWS: requires installed Windows SDK C/C++ probe artifact")
	}
	cfg := sdkABIValidationConfig{
		ProbeJSONPath:            os.Getenv("AMRUD_WIN_SDK_ABI_PROBE_JSON"),
		ProvenanceJSONPath:       os.Getenv("AMRUD_WIN_SDK_ABI_PROVENANCE_JSON"),
		ExpectedRunToken:         os.Getenv("AMRUD_WIN_RUN_TOKEN"),
		ExpectedGitHubRunID:      os.Getenv("GITHUB_RUN_ID"),
		ExpectedGitHubRunAttempt: os.Getenv("GITHUB_RUN_ATTEMPT"),
		PackageDir:               ".",
		RequireExeOnDisk:         true,
		RequireHeadersOnDisk:     true,
		Now:                      time.Now().UTC(),
		MaxAge:                   30 * time.Minute,
	}
	sdk, prov, err := validateSDKABIProvenanceAndCompare(cfg)
	if err != nil {
		t.Fatalf("installed SDK ABI provenance/comparison failed: %v", err)
	}
	t.Logf("SDK_ABI_COMPARISON_OK run_token=%s compiler=%s msc_ver=%d sdk_version=%s row_size=%d row_align=%d table_row0_off=%d row_stride=%d fields=%d flags=%d probe_sha256=%s",
		prov.RunToken, sdk.Compiler, sdk.MSCVer, prov.WindowsSDKVersion, sdk.MIBIfRow2.Size, sdk.MIBIfRow2.Align, sdk.MIBIfTable2.Row0OffsetPtr, sdk.MIBIfTable2.RowStridePtr, len(sdk.MIBIfRow2.Fields), len(sdk.FlagsField.Members), prov.ProbeReportSHA256)
}

func TestWIN03B_SDKABIProvenanceControls(t *testing.T) {
	if unsafe.Sizeof(uintptr(0)) != 8 {
		t.Skip("SDK ABI layout controls target 64-bit pointer ABI")
	}

	// Synthetic disposable fixtures in t.TempDir(); never claims native Windows SDK execution.
	root := t.TempDir()
	pkgDir := filepath.Join(root, "pkg")
	probeSrcDir := filepath.Join(pkgDir, "testdata", "win_abi_probe")
	sdkIncDir := filepath.Join(root, "Windows Kits", "10", "Include", "10.0.26100.0", "shared")
	if err := os.MkdirAll(probeSrcDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(sdkIncDir, 0o755); err != nil {
		t.Fatal(err)
	}

	writeHashed := func(path string, content []byte) (string, uint64) {
		t.Helper()
		if err := os.WriteFile(path, content, 0o600); err != nil {
			t.Fatal(err)
		}
		sum := sha256.Sum256(content)
		return hex.EncodeToString(sum[:]), uint64(len(content))
	}

	srcHashes := map[string]string{}
	srcHashes["agent/common/collector/collector_windows.go"], _ = writeHashed(filepath.Join(pkgDir, "collector_windows.go"), []byte("package collector // synthetic control\n"))
	srcHashes["agent/common/collector/collector_windows_test.go"], _ = writeHashed(filepath.Join(pkgDir, "collector_windows_test.go"), []byte("package collector // synthetic control test\n"))
	srcHashes["agent/common/collector/win_native_prep_01_test.go"], _ = writeHashed(filepath.Join(pkgDir, "win_native_prep_01_test.go"), []byte("package collector // synthetic prep test\n"))
	srcHashes["agent/common/collector/testdata/win_abi_probe/win_abi_probe.c"], _ = writeHashed(filepath.Join(probeSrcDir, "win_abi_probe.c"), []byte("/* synthetic probe source */\n"))

	exePath := filepath.Join(root, "win_abi_probe.exe")
	exeSHA, _ := writeHashed(exePath, []byte("MZ-synthetic-control"))

	var traced []sdkABITracedHeader
	for _, hdr := range []string{"netioapi.h", "iphlpapi.h", "ifdef.h", "ipifcons.h"} {
		hp := filepath.Join(sdkIncDir, hdr)
		hSHA, hLen := writeHashed(hp, []byte("/* synthetic control header "+hdr+" */\n"))
		traced = append(traced, sdkABITracedHeader{Name: hdr, Path: hp, SHA256: hSHA, Bytes: hLen})
	}

	var goRow mibIfRow2
	var goTbl mibIfTable2
	var twoRows [2]mibIfRow2
	validReport := sdkABIProbeReport{
		ProbeVersion:  "win-native-prep-02-v1",
		PointerSize:   8,
		TargetArch:    "amd64",
		Compiler:      "msvc",
		MSCVer:        1944,
		MSCFullVer:    194435207,
		NTDDI_Version: 0x0A000010,
		Win32_WINNT:   0x0A00,
		Constants: map[string]uint64{
			"IF_TYPE_OTHER":             uint64(windows.IF_TYPE_OTHER),
			"IF_TYPE_ETHERNET_CSMACD":   uint64(windows.IF_TYPE_ETHERNET_CSMACD),
			"IF_TYPE_PPP":               uint64(windows.IF_TYPE_PPP),
			"IF_TYPE_SOFTWARE_LOOPBACK": uint64(windows.IF_TYPE_SOFTWARE_LOOPBACK),
			"IF_TYPE_IEEE80211":         uint64(windows.IF_TYPE_IEEE80211),
			"IF_TYPE_TUNNEL":            uint64(windows.IF_TYPE_TUNNEL),
		},
	}
	validReport.APISignatures.NetioStatusSize = 4
	validReport.APISignatures.PMIBIfTable2PtrSz = 8
	validReport.MIBIfTable2.Size = uint64(unsafe.Sizeof(goTbl))
	validReport.MIBIfTable2.Align = uint64(unsafe.Alignof(goTbl))
	validReport.MIBIfTable2.NumEntriesOffset = uint64(unsafe.Offsetof(goTbl.entries))
	validReport.MIBIfTable2.NumEntriesSize = uint64(unsafe.Sizeof(goTbl.entries))
	validReport.MIBIfTable2.TableOffset = uint64(unsafe.Offsetof(goTbl.rows))
	validReport.MIBIfTable2.Row0OffsetPtr = uint64(uintptr(unsafe.Pointer(&goTbl.rows[0])) - uintptr(unsafe.Pointer(&goTbl)))
	validReport.MIBIfTable2.RowStridePtr = uint64(uintptr(unsafe.Pointer(&twoRows[1])) - uintptr(unsafe.Pointer(&twoRows[0])))
	validReport.MIBIfRow2.Size = uint64(unsafe.Sizeof(goRow))
	validReport.MIBIfRow2.Align = uint64(unsafe.Alignof(goRow))
	validReport.MIBIfRow2.Fields = []sdkABIField{
		{"InterfaceLuid", uint64(unsafe.Offsetof(goRow.luid)), uint64(unsafe.Sizeof(goRow.luid))},
		{"InterfaceIndex", uint64(unsafe.Offsetof(goRow.index)), uint64(unsafe.Sizeof(goRow.index))},
		{"InterfaceGuid", uint64(unsafe.Offsetof(goRow.guid)), uint64(unsafe.Sizeof(goRow.guid))},
		{"Alias", uint64(unsafe.Offsetof(goRow.alias)), uint64(unsafe.Sizeof(goRow.alias))},
		{"Description", uint64(unsafe.Offsetof(goRow.description)), uint64(unsafe.Sizeof(goRow.description))},
		{"PhysicalAddressLength", uint64(unsafe.Offsetof(goRow.physicalAddressLength)), uint64(unsafe.Sizeof(goRow.physicalAddressLength))},
		{"PhysicalAddress", uint64(unsafe.Offsetof(goRow.physicalAddress)), uint64(unsafe.Sizeof(goRow.physicalAddress))},
		{"PermanentPhysicalAddress", uint64(unsafe.Offsetof(goRow.permanentAddress)), uint64(unsafe.Sizeof(goRow.permanentAddress))},
		{"Mtu", uint64(unsafe.Offsetof(goRow.mtu)), uint64(unsafe.Sizeof(goRow.mtu))},
		{"Type", uint64(unsafe.Offsetof(goRow.ifType)), uint64(unsafe.Sizeof(goRow.ifType))},
		{"TunnelType", uint64(unsafe.Offsetof(goRow.tunnelType)), uint64(unsafe.Sizeof(goRow.tunnelType))},
		{"MediaType", uint64(unsafe.Offsetof(goRow.mediaType)), uint64(unsafe.Sizeof(goRow.mediaType))},
		{"PhysicalMediumType", uint64(unsafe.Offsetof(goRow.physicalMediumType)), uint64(unsafe.Sizeof(goRow.physicalMediumType))},
		{"AccessType", uint64(unsafe.Offsetof(goRow.accessType)), uint64(unsafe.Sizeof(goRow.accessType))},
		{"DirectionType", uint64(unsafe.Offsetof(goRow.directionType)), uint64(unsafe.Sizeof(goRow.directionType))},
		{"InterfaceAndOperStatusFlags", uint64(unsafe.Offsetof(goRow.flags)), uint64(unsafe.Sizeof(goRow.flags))},
		{"OperStatus", uint64(unsafe.Offsetof(goRow.operStatus)), uint64(unsafe.Sizeof(goRow.operStatus))},
		{"AdminStatus", uint64(unsafe.Offsetof(goRow.adminStatus)), uint64(unsafe.Sizeof(goRow.adminStatus))},
		{"MediaConnectState", uint64(unsafe.Offsetof(goRow.mediaConnectState)), uint64(unsafe.Sizeof(goRow.mediaConnectState))},
		{"NetworkGuid", uint64(unsafe.Offsetof(goRow.networkGuid)), uint64(unsafe.Sizeof(goRow.networkGuid))},
		{"ConnectionType", uint64(unsafe.Offsetof(goRow.connectionType)), uint64(unsafe.Sizeof(goRow.connectionType))},
		{"TransmitLinkSpeed", uint64(unsafe.Offsetof(goRow.transmitSpeed)), uint64(unsafe.Sizeof(goRow.transmitSpeed))},
		{"ReceiveLinkSpeed", uint64(unsafe.Offsetof(goRow.receiveSpeed)), uint64(unsafe.Sizeof(goRow.receiveSpeed))},
		{"InOctets", uint64(unsafe.Offsetof(goRow.inOctets)), uint64(unsafe.Sizeof(goRow.inOctets))},
		{"InUcastPkts", uint64(unsafe.Offsetof(goRow.inUcastPkts)), uint64(unsafe.Sizeof(goRow.inUcastPkts))},
		{"InNUcastPkts", uint64(unsafe.Offsetof(goRow.inNUcastPkts)), uint64(unsafe.Sizeof(goRow.inNUcastPkts))},
		{"InDiscards", uint64(unsafe.Offsetof(goRow.inDiscards)), uint64(unsafe.Sizeof(goRow.inDiscards))},
		{"InErrors", uint64(unsafe.Offsetof(goRow.inErrors)), uint64(unsafe.Sizeof(goRow.inErrors))},
		{"InUnknownProtos", uint64(unsafe.Offsetof(goRow.inUnknownProtos)), uint64(unsafe.Sizeof(goRow.inUnknownProtos))},
		{"InUcastOctets", uint64(unsafe.Offsetof(goRow.inUcastOctets)), uint64(unsafe.Sizeof(goRow.inUcastOctets))},
		{"InMulticastOctets", uint64(unsafe.Offsetof(goRow.inMulticastOctets)), uint64(unsafe.Sizeof(goRow.inMulticastOctets))},
		{"InBroadcastOctets", uint64(unsafe.Offsetof(goRow.inBroadcastOctets)), uint64(unsafe.Sizeof(goRow.inBroadcastOctets))},
		{"OutOctets", uint64(unsafe.Offsetof(goRow.outOctets)), uint64(unsafe.Sizeof(goRow.outOctets))},
		{"OutUcastPkts", uint64(unsafe.Offsetof(goRow.outUcastPkts)), uint64(unsafe.Sizeof(goRow.outUcastPkts))},
		{"OutNUcastPkts", uint64(unsafe.Offsetof(goRow.outNUcastPkts)), uint64(unsafe.Sizeof(goRow.outNUcastPkts))},
		{"OutDiscards", uint64(unsafe.Offsetof(goRow.outDiscards)), uint64(unsafe.Sizeof(goRow.outDiscards))},
		{"OutErrors", uint64(unsafe.Offsetof(goRow.outErrors)), uint64(unsafe.Sizeof(goRow.outErrors))},
		{"OutUcastOctets", uint64(unsafe.Offsetof(goRow.outUcastOctets)), uint64(unsafe.Sizeof(goRow.outUcastOctets))},
		{"OutMulticastOctets", uint64(unsafe.Offsetof(goRow.outMulticastOctets)), uint64(unsafe.Sizeof(goRow.outMulticastOctets))},
		{"OutBroadcastOctets", uint64(unsafe.Offsetof(goRow.outBroadcastOctets)), uint64(unsafe.Sizeof(goRow.outBroadcastOctets))},
		{"OutQLen", uint64(unsafe.Offsetof(goRow.outQLen)), uint64(unsafe.Sizeof(goRow.outQLen))},
	}
	validReport.FlagsField.Offset = uint64(unsafe.Offsetof(goRow.flags))
	validReport.FlagsField.Size = uint64(unsafe.Sizeof(goRow.flags))
	validReport.FlagsField.Members = []sdkABIFlagMember{
		{Name: "HardwareInterface", ByteOffset: 0, Mask: 1 << 0, BitIndex: 0, NonzeroBytes: 1, Popcount: 1},
		{Name: "FilterInterface", ByteOffset: 0, Mask: 1 << 1, BitIndex: 1, NonzeroBytes: 1, Popcount: 1},
		{Name: "ConnectorPresent", ByteOffset: 0, Mask: 1 << 2, BitIndex: 2, NonzeroBytes: 1, Popcount: 1},
		{Name: "NotAuthenticated", ByteOffset: 0, Mask: 1 << 3, BitIndex: 3, NonzeroBytes: 1, Popcount: 1},
		{Name: "NotMediaConnected", ByteOffset: 0, Mask: 1 << 4, BitIndex: 4, NonzeroBytes: 1, Popcount: 1},
		{Name: "Paused", ByteOffset: 0, Mask: 1 << 5, BitIndex: 5, NonzeroBytes: 1, Popcount: 1},
		{Name: "LowPower", ByteOffset: 0, Mask: 1 << 6, BitIndex: 6, NonzeroBytes: 1, Popcount: 1},
		{Name: "EndPointInterface", ByteOffset: 0, Mask: 1 << 7, BitIndex: 7, NonzeroBytes: 1, Popcount: 1},
	}

	now := time.Date(2026, 12, 2, 12, 0, 0, 0, time.UTC)
	validProv := sdkABIProvenance{
		SchemaVersion:     "win-sdk-abi-provenance-v1",
		RunToken:          "run-tok-valid",
		GitHubRunID:       "999001",
		GitHubRunAttempt:  "1",
		BaseCommit:        "c6a450856387f564854e9c6f9773193de39a7b2a",
		CandidateTree:     "83562cca05cc43a41f0cc98ec80dc2075b308ea8",
		TargetArch:        "amd64",
		StartedUTC:        now.Add(-5 * time.Second).Format(time.RFC3339Nano),
		CompletedUTC:      now.Add(-1 * time.Second).Format(time.RFC3339Nano),
		Compiler:          "msvc",
		CompilerPath:      `C:\Program Files\Microsoft Visual Studio\2026\Enterprise\VC\Tools\MSVC\14.44.35207\bin\Hostx64\x64\cl.exe`,
		CompilerVersion:   "19.44.35207",
		CompilerSHA256:    strings.Repeat("a", 64),
		MSCVer:            1944,
		WindowsSdkDir:     filepath.Join(root, "Windows Kits", "10"),
		WindowsSDKVersion: "10.0.26100.0",
		CompileArgv:       []string{"cl.exe", "/nologo", "/W4", "/showIncludes"},
		CompileExitCode:   0,
		ProbeExePath:      exePath,
		ProbeExeSHA256:    exeSHA,
		ProbeArgv:         []string{exePath},
		ProbeExitCode:     0,
		SourceFiles:       srcHashes,
		TracedHeaders:     traced,
	}

	materialize := func(t *testing.T, rep sdkABIProbeReport, prov sdkABIProvenance, overrideProbeBytes []byte, overrideProvBytes []byte) sdkABIValidationConfig {
		t.Helper()
		caseDir := t.TempDir()
		probePath := filepath.Join(caseDir, "probe.json")
		provPath := filepath.Join(caseDir, "prov.json")

		probeData := overrideProbeBytes
		if probeData == nil {
			var err error
			probeData, err = json.Marshal(rep)
			if err != nil {
				t.Fatal(err)
			}
		}
		pSHA, pLen := writeHashed(probePath, probeData)
		if prov.ProbeReportSHA256 == "" {
			prov.ProbeReportSHA256 = pSHA
		}
		if prov.ProbeReportBytes == 0 {
			prov.ProbeReportBytes = pLen
		}
		prov.ProbeReportPath = probePath

		provData := overrideProvBytes
		if provData == nil {
			var err error
			provData, err = json.Marshal(prov)
			if err != nil {
				t.Fatal(err)
			}
		}
		writeHashed(provPath, provData)

		return sdkABIValidationConfig{
			ProbeJSONPath:            probePath,
			ProvenanceJSONPath:       provPath,
			ExpectedRunToken:         "run-tok-valid",
			ExpectedGitHubRunID:      "999001",
			ExpectedGitHubRunAttempt: "1",
			PackageDir:               pkgDir,
			RequireExeOnDisk:         true,
			RequireHeadersOnDisk:     true,
			Now:                      now,
			MaxAge:                   30 * time.Minute,
		}
	}

	// Positive control: exact bound provenance and all 8 SDK flags must pass.
	if _, _, err := validateSDKABIProvenanceAndCompare(materialize(t, validReport, validProv, nil, nil)); err != nil {
		t.Fatalf("positive provenance control failed: %v", err)
	}

	negCases := []struct {
		name    string
		build   func() sdkABIValidationConfig
		wantErr string
	}{
		{
			name: "missing_provenance_path",
			build: func() sdkABIValidationConfig {
				c := materialize(t, validReport, validProv, nil, nil)
				c.ProvenanceJSONPath = ""
				return c
			},
			wantErr: "SDK_ABI_PROVENANCE_MISSING",
		},
		{
			name: "missing_run_token",
			build: func() sdkABIValidationConfig {
				c := materialize(t, validReport, validProv, nil, nil)
				c.ExpectedRunToken = ""
				return c
			},
			wantErr: "SDK_ABI_RUN_TOKEN_MISSING",
		},
		{
			name: "malformed_probe_json",
			build: func() sdkABIValidationConfig {
				return materialize(t, validReport, validProv, []byte("{not-json"), nil)
			},
			wantErr: "invalid SDK ABI probe JSON",
		},
		{
			name: "stale_cross_run_token",
			build: func() sdkABIValidationConfig {
				p := validProv
				p.RunToken = "older-run-token"
				return materialize(t, validReport, p, nil, nil)
			},
			wantErr: "stale or cross-run",
		},
		{
			name: "stale_completed_timestamp",
			build: func() sdkABIValidationConfig {
				p := validProv
				p.StartedUTC = now.Add(-2 * time.Hour).Format(time.RFC3339Nano)
				p.CompletedUTC = now.Add(-1 * time.Hour).Format(time.RFC3339Nano)
				return materialize(t, validReport, p, nil, nil)
			},
			wantErr: "stale or clock-skewed",
		},
		{
			name: "wrong_source_hash_rejected",
			build: func() sdkABIValidationConfig {
				p := validProv
				bad := make(map[string]string, len(srcHashes))
				for k, v := range srcHashes {
					bad[k] = v
				}
				bad["agent/common/collector/testdata/win_abi_probe/win_abi_probe.c"] = strings.Repeat("b", 64)
				p.SourceFiles = bad
				return materialize(t, validReport, p, nil, nil)
			},
			wantErr: "source hash mismatch",
		},
		{
			name: "mock_or_gcc_compiler_rejected",
			build: func() sdkABIValidationConfig {
				r := validReport
				p := validProv
				r.Compiler = "gcc"
				p.Compiler = "gcc"
				return materialize(t, r, p, nil, nil)
			},
			wantErr: "unsupported or mock compiler",
		},
		{
			name: "mock_header_path_rejected",
			build: func() sdkABIValidationConfig {
				p := validProv
				mockDir := filepath.Join(root, "mock_sdk")
				_ = os.MkdirAll(mockDir, 0o755)
				mp := filepath.Join(mockDir, "netioapi.h")
				mSHA, mLen := writeHashed(mp, []byte("/* mock */"))
				hdrs := append([]sdkABITracedHeader(nil), traced...)
				hdrs[0] = sdkABITracedHeader{Name: "netioapi.h", Path: mp, SHA256: mSHA, Bytes: mLen}
				p.TracedHeaders = hdrs
				return materialize(t, validReport, p, nil, nil)
			},
			wantErr: "disallowed non-SDK/mock",
		},
		{
			name: "report_hash_tamper_rejected",
			build: func() sdkABIValidationConfig {
				p := validProv
				p.ProbeReportSHA256 = strings.Repeat("c", 64)
				return materialize(t, validReport, p, nil, nil)
			},
			wantErr: "probe report binding mismatch",
		},
		{
			name: "omitted_NotAuthenticated_7_flags_rejected",
			build: func() sdkABIValidationConfig {
				r := validReport
				r.FlagsField.Members = append([]sdkABIFlagMember(nil), validReport.FlagsField.Members[:3]...)
				r.FlagsField.Members = append(r.FlagsField.Members, validReport.FlagsField.Members[4:]...)
				return materialize(t, r, validProv, nil, nil)
			},
			wantErr: "all 8 documented SDK members",
		},
		{
			name: "unknown_flag_member_rejected",
			build: func() sdkABIValidationConfig {
				r := validReport
				r.FlagsField.Members = append([]sdkABIFlagMember(nil), validReport.FlagsField.Members...)
				r.FlagsField.Members[3].Name = "InventedFlagBit"
				return materialize(t, r, validProv, nil, nil)
			},
			wantErr: "unknown InterfaceAndOperStatusFlags member",
		},
		{
			name: "duplicate_flag_member_rejected",
			build: func() sdkABIValidationConfig {
				r := validReport
				r.FlagsField.Members = append([]sdkABIFlagMember(nil), validReport.FlagsField.Members...)
				r.FlagsField.Members[3].Name = "FilterInterface"
				return materialize(t, r, validProv, nil, nil)
			},
			wantErr: "duplicate InterfaceAndOperStatusFlags member",
		},
		{
			name: "duplicate_mask_in_flags_rejected",
			build: func() sdkABIValidationConfig {
				r := validReport
				r.FlagsField.Members = append([]sdkABIFlagMember(nil), validReport.FlagsField.Members...)
				r.FlagsField.Members[3].BitIndex = 1
				r.FlagsField.Members[3].Mask = 1 << 1
				return materialize(t, r, validProv, nil, nil)
			},
			wantErr: "collided",
		},
		{
			name: "inconsistent_mask_bit_index_rejected",
			build: func() sdkABIValidationConfig {
				r := validReport
				r.FlagsField.Members = append([]sdkABIFlagMember(nil), validReport.FlagsField.Members...)
				r.FlagsField.Members[3].Mask = 1 << 4 // mismatches BitIndex=3
				return materialize(t, r, validProv, nil, nil)
			},
			wantErr: "inconsistent layout",
		},
	}

	for _, tc := range negCases {
		t.Run(tc.name, func(t *testing.T) {
			_, _, err := validateSDKABIProvenanceAndCompare(tc.build())
			if err == nil || !strings.Contains(err.Error(), tc.wantErr) {
				t.Fatalf("case %s err=%v want substring %q", tc.name, err, tc.wantErr)
			}
		})
	}
}
