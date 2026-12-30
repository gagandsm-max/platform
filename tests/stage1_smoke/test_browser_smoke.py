"""Offline unit & containerized Playwright Firefox tests for Stage 1 SMOKE 6 browser checks."""

import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
RUN_SMOKE = ROOT / "tests/stage1_smoke/run_smoke.sh"
BROWSER_JS = ROOT / "tests/stage1_smoke/browser_check.mjs"
SCRIPT = RUN_SMOKE.read_text(encoding="utf-8")
HARNESS_TEXT = BROWSER_JS.read_text(encoding="utf-8")


def section(start, end):
    first = SCRIPT.index(start)
    return SCRIPT[first:SCRIPT.index(end, first)]


BROWSER_IMAGE = re.search(r'^BROWSER_IMAGE="([^"]+)"', SCRIPT, re.M).group(1)
VARS = section("UI_PORT=41300", "while (( $# > 0 )); do")
STATE = section('STATE_GENERATION="', "create_runtime_artifacts() {")
STEP9 = section("# STEP 9:", "\n# Tear down the owned")


def playwright_image_present():
    if not shutil.which("docker"):
        return False
    res = subprocess.run(
        ["docker", "image", "inspect", "--format", "{{.Id}}", BROWSER_IMAGE],
        text=True,
        capture_output=True,
    )
    return res.returncode == 0


MOCK = r'''
set -euo pipefail
PROJECT_NAME=poc-lab
BROWSER_IMAGE=playwright
WAIT_BROWSER_SECONDS=2
NCM_PASS="test-ncm-pass-99"
LOG_NAME="smoke-20261230_1500.log"
RESULTS=()
PASS_COUNT=0
FAIL_COUNT=0
record_pass() { PASS_COUNT=$((PASS_COUNT + 1)); echo "PASS $1 $2"; }
record_fail() { FAIL_COUNT=$((FAIL_COUNT + 1)); echo "FAIL $1 $2"; if [[ -n "${3:-}" ]]; then printf '%s\n' "$3"; fi; }
docker() {
  printf '%s\n' "$*" >> "$TEST_TMP/docker.argv"
  cat > "$TEST_TMP/docker.stdin"
  case "${MOCK_BROWSER_MODE:-ok}" in
    ok)
      printf 'STEP_RESULT\t{"step":"step9a_browser_login","status":"PASS","detail":"Operator OIDC login completed under strict ca.crt trust","screenshot":"smoke-browser-20261230_1500-login.png"}\n'
      printf 'STEP_RESULT\t{"step":"step9b_browser_device_list","status":"PASS","detail":"Device List ui-009 rendered rows=3 device=poc-sim-d01","screenshot":"smoke-browser-20261230_1500-device-list.png"}\n'
      printf 'STEP_RESULT\t{"step":"step9c_browser_interface_chart","status":"PASS","detail":"Interface Chart ui-010 rendered svgShapes=2","screenshot":"smoke-browser-20261230_1500-interface-chart.png"}\n'
      printf 'STEP_RESULT\t{"step":"step9d_browser_alert_list","status":"PASS","detail":"Alert List ui-055 rendered cleanly (rows=0)","screenshot":"smoke-browser-20261230_1500-alert-list.png"}\n'
      printf 'STEP_RESULT\t{"step":"step9e_browser_ncm_history","status":"PASS","detail":"NCM ui-062/ui-063 Config Backup History rendered without secret leaks","screenshot":"smoke-browser-20261230_1500-ncm-history.png"}\n'
      return 0
      ;;
    partial_fail)
      printf 'STEP_RESULT\t{"step":"step9a_browser_login","status":"FAIL","detail":"UI login trigger Account is disabled (Identity session UI is not wired yet)","screenshot":"smoke-browser-20261230_1500-login.png"}\n'
      printf 'STEP_RESULT\t{"step":"step9b_browser_device_list","status":"FAIL","detail":"Device List ui-009 alerts=[Authentication is required.] rows=0 hasDevice=false http=[401 /api/v1/tenants]","screenshot":"smoke-browser-20261230_1500-device-list.png"}\n'
      return 1
      ;;
    crash)
      echo "boom" >&2
      return 2
      ;;
  esac
}
'''


class BrowserSmokeTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.tmp = Path(tmp.name)
        self.run_dir = self.tmp / "run"
        self.log_dir = self.tmp / "logs"
        (self.run_dir / "certs/readers/core").mkdir(parents=True)
        (self.run_dir / "certs/readers/core/ca.crt").write_text("dummy\n", encoding="utf-8")
        self.log_dir.mkdir()
        self.env_file = self.tmp / "lab.env"
        self.env_file.write_text("POC_LAB_OIDC_OPERATOR_PASSWORD=op-secret-smoke-pw\n", encoding="utf-8")

    def run_step9(self, enable_browser=None, mock_mode="ok"):
        env = {k: v for k, v in os.environ.items() if k != "STAGE1_ENABLE_BROWSER"}
        env.update(
            TEST_TMP=str(self.tmp),
            SCRIPT_DIR=str(ROOT / "tests/stage1_smoke"),
            RUN_DIR=str(self.run_dir),
            LOG_DIR=str(self.log_dir),
            ENV_FILE=str(self.env_file),
            MOCK_BROWSER_MODE=mock_mode,
        )
        if enable_browser is not None:
            env["STAGE1_ENABLE_BROWSER"] = enable_browser
        script = "\n".join([MOCK, VARS, STATE, "configure_lab_state", STEP9])
        return subprocess.run(["bash", "-c", script], env=env, text=True, capture_output=True, timeout=20)

    def test_default_run_skips_browser_and_leaves_container_uncalled(self):
        res = self.run_step9()
        self.assertEqual(res.returncode, 0, res.stderr)
        self.assertIn("[SKIP] step9_browser", res.stdout)
        self.assertFalse((self.tmp / "docker.argv").exists())

    def test_invalid_enable_browser_flag_refused(self):
        res = self.run_step9(enable_browser="maybe")
        self.assertEqual(res.returncode, 2)
        self.assertIn("STAGE1_ENABLE_BROWSER must be 0 or 1", res.stderr)

    def test_strict_ca_and_container_hardening_invariants(self):
        self.assertIn("@sha256:", BROWSER_IMAGE)
        for insecure in (
            "--ignore-certificate-errors",
            "ignoreHTTPSErrors",
            "acceptInsecureCerts",
            "rejectUnauthorized",
            "NODE_TLS_REJECT_UNAUTHORIZED",
        ):
            self.assertNotIn(insecure, HARNESS_TEXT)
            self.assertNotIn(insecure, STEP9)
        self.assertIn("PLAYWRIGHT_FIREFOX_POLICIES_JSON", HARNESS_TEXT)
        self.assertIn("/certs/ca.crt:ro", STEP9)
        self.assertIn("--read-only", STEP9)
        self.assertIn("--cap-drop=ALL", STEP9)
        self.assertIn("no-new-privileges:true", STEP9)
        self.assertIn('--user "$(id -u):$(id -g)"', STEP9)
        self.assertIn('--network "${PROJECT_NAME}-net"', STEP9)

    def test_step9_parses_pass_fail_and_never_puts_secrets_in_docker_argv(self):
        res = self.run_step9(enable_browser="1", mock_mode="ok")
        self.assertEqual(res.returncode, 0, res.stderr)
        for step in (
            "PASS step9a_browser_login",
            "PASS step9b_browser_device_list",
            "PASS step9c_browser_interface_chart",
            "PASS step9d_browser_alert_list",
            "PASS step9e_browser_ncm_history",
        ):
            self.assertIn(step, res.stdout)
        argv_text = (self.tmp / "docker.argv").read_text(encoding="utf-8")
        self.assertNotIn("op-secret-smoke-pw", argv_text)
        self.assertNotIn("test-ncm-pass-99", argv_text)
        self.assertNotIn("op-secret-smoke-pw", res.stdout + res.stderr)
        stdin_text = (self.tmp / "docker.stdin").read_text(encoding="utf-8")
        self.assertIn('"password": "op-secret-smoke-pw"', stdin_text)

        res_fail = self.run_step9(enable_browser="1", mock_mode="partial_fail")
        self.assertEqual(res_fail.returncode, 0, res_fail.stderr)
        self.assertIn("FAIL step9a_browser_login", res_fail.stdout)
        self.assertIn("FAIL step9b_browser_device_list", res_fail.stdout)
        self.assertNotIn("op-secret-smoke-pw", res_fail.stdout + res_fail.stderr)

    @unittest.skipUnless(playwright_image_present(), "Playwright container image not loaded locally")
    def test_real_firefox_strict_ca_login_screens_and_negative_rejection(self):
        # Run browser_check.mjs inside the pinned Playwright container with --network none
        # against an ephemeral local HTTPS mock server serving real Stage 1 DOM routes.
        inner_py = r'''
import http.server, json, os, ssl, subprocess, sys, threading

HOST_PORT = 19443
PASS = "op-secret-live-mock-77"
NCM_SECRET = "sim-ro-marker-v1"
EVENTS = []

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        p = self.path.split("?", 1)[0]
        if p == "/":
            self._html('<button type="button" onclick="location.href=\'/kc-login\'">Sign in</button>')
        elif p == "/kc-login":
            self._html(
                '<form method="POST" action="/kc-submit">'
                '<input name="username" type="text" />'
                '<input name="password" type="password" />'
                '<button id="kc-login" type="submit">Log in</button>'
                '</form>'
            )
        elif p == "/dashboard":
            self._html('<main><h1>Signed in</h1></main>')
        elif p == "/network-health-overview":
            self._html(
                '<div role="tablist"><button role="tab" onclick="document.getElementById(\'t\').style.display=\'table\'">Devices</button></div>'
                '<table id="t" style="display:none"><tbody><tr><td>poc-sim-d01</td></tr></tbody></table>'
            )
        elif p == "/network-device-detail":
            self._html(
                '<button role="tab">Interfaces</button>'
                '<select><option value="d01">poc-sim-d01</option></select>'
                '<p>Observation response: state OK</p>'
                '<svg width="320" height="80"><polyline points="0,40 100,20"></polyline></svg>'
            )
        elif p == "/alert-console":
            self._html('<main><h1>Alert Console</h1><p>No active alerts match the selected filter.</p></main>')
        elif p == "/device-configuration":
            self._html('<main><h1>Device Configuration</h1><p>Status: CURRENT</p><pre>snmp-server community &lt;redacted:abcd1234&gt;</pre></main>')
        else:
            self.send_response(404)
            self.end_headers()

    def do_POST(self):
        length = int(self.headers.get("Content-Length", "0"))
        _ = self.rfile.read(length)
        EVENTS.append("POST:" + self.path)
        self.send_response(302)
        self.send_header("Location", "/dashboard")
        self.end_headers()

    def _html(self, body):
        data = ("<!doctype html><html><body>" + body + "</body></html>").encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass

httpd = http.server.HTTPServer(("127.0.0.1", HOST_PORT), Handler)
ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
ctx.load_cert_chain("/tmp/certs/srv.crt", "/tmp/certs/srv.key")
httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
t = threading.Thread(target=httpd.serve_forever, daemon=True)
t.start()

base_cfg = {
    "uiUrl": f"https://localhost:{HOST_PORT}",
    "username": "poc-lab-operator",
    "password": PASS,
    "deviceName": "poc-sim-d01",
    "ncmDeviceName": "poc-sim-ssh-01",
    "caPath": "/tmp/certs/good-ca.crt",
    "outDir": "/tmp/shots",
    "shotPrefix": "smoke-browser-test",
    "timeoutMs": 10000,
    "forbiddenTokens": [PASS, NCM_SECRET],
}
res_ok = subprocess.run(
    ["node", "/work/browser_check.mjs"],
    input=json.dumps(base_cfg),
    text=True,
    capture_output=True,
    timeout=45,
)
print("GOOD_RC", res_ok.returncode)
print(res_ok.stdout)
if PASS in res_ok.stdout + res_ok.stderr:
    sys.exit(90)
shots = sorted(os.listdir("/tmp/shots"))
print("SHOTS", json.dumps(shots))
for name in shots:
    raw = open(os.path.join("/tmp/shots", name), "rb").read()
    assert raw.startswith(b"\x89PNG\r\n\x1a\n"), f"invalid png {name}"

bad_cfg = dict(base_cfg, caPath="/tmp/certs/bad-ca.crt", shotPrefix="smoke-browser-badca")
res_bad = subprocess.run(
    ["node", "/work/browser_check.mjs"],
    input=json.dumps(bad_cfg),
    text=True,
    capture_output=True,
    timeout=45,
)
print("BAD_CA_RC", res_bad.returncode)
print(res_bad.stdout)
assert res_ok.returncode == 0, res_ok.stderr + res_ok.stdout
assert len(shots) == 5
assert res_bad.returncode != 0
assert "SEC_ERROR_UNKNOWN_ISSUER" in res_bad.stdout or "FAIL" in res_bad.stdout
httpd.shutdown()
'''
        shell_cmd = (
            "set -euo pipefail; mkdir -p /tmp/pw-home /tmp/certs /tmp/shots; "
            "openssl req -x509 -newkey rsa:2048 -nodes -keyout /tmp/certs/good-ca.key -out /tmp/certs/good-ca.crt -days 1 -subj '/CN=GoodCA' -addext 'basicConstraints=critical,CA:TRUE' >/dev/null 2>&1; "
            "openssl req -x509 -newkey rsa:2048 -nodes -keyout /tmp/certs/bad-ca.key -out /tmp/certs/bad-ca.crt -days 1 -subj '/CN=BadCA' -addext 'basicConstraints=critical,CA:TRUE' >/dev/null 2>&1; "
            "openssl req -newkey rsa:2048 -nodes -keyout /tmp/certs/srv.key -out /tmp/certs/srv.csr -subj '/CN=localhost' >/dev/null 2>&1; "
            "printf 'subjectAltName=DNS:localhost,IP:127.0.0.1\\nextendedKeyUsage=serverAuth\\n' > /tmp/certs/ext.cnf; "
            "openssl x509 -req -in /tmp/certs/srv.csr -CA /tmp/certs/good-ca.crt -CAkey /tmp/certs/good-ca.key -CAcreateserial -out /tmp/certs/srv.crt -days 1 -extfile /tmp/certs/ext.cnf >/dev/null 2>&1; "
            "python3 -B -"
        )
        res = subprocess.run(
            [
                "docker", "run", "--rm", "--pull=never", "--network", "none",
                "--user", f"{os.getuid()}:{os.getgid()}",
                "--read-only",
                "--tmpfs", "/tmp:rw,nosuid,nodev,size=192m",
                "--tmpfs", "/dev/shm:rw,nosuid,nodev,size=256m",
                "--cap-drop=ALL",
                "--security-opt=no-new-privileges:true",
                "-e", "HOME=/tmp/pw-home",
                "-i",
                "-v", f"{BROWSER_JS}:/work/browser_check.mjs:ro",
                BROWSER_IMAGE,
                "bash", "-c", shell_cmd,
            ],
            input=inner_py,
            text=True,
            capture_output=True,
            timeout=90,
        )
        self.assertEqual(res.returncode, 0, res.stderr + "\n" + res.stdout)
        for step in (
            "step9a_browser_login",
            "step9b_browser_device_list",
            "step9c_browser_interface_chart",
            "step9d_browser_alert_list",
            "step9e_browser_ncm_history",
        ):
            self.assertIn(f'"step":"{step}","status":"PASS"', res.stdout)
        self.assertIn('"smoke-browser-test-login.png"', res.stdout)
        self.assertIn('"smoke-browser-test-ncm-history.png"', res.stdout)
        self.assertIn("BAD_CA_RC 1", res.stdout)


if __name__ == "__main__":
    unittest.main()
