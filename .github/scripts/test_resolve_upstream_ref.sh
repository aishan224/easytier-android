#!/usr/bin/env bash
set -euo pipefail

# Isolate from host GitHub Actions env so negative test cases never emit
# annotations or mock outputs into the real CI job.
unset GITHUB_ACTIONS GITHUB_STEP_SUMMARY GITHUB_OUTPUT

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RESOLVE_SCRIPT="$SCRIPT_DIR/resolve-upstream-ref.sh"

TMP_ROOT="$(mktemp -d)"
SERVER_PID=""
cleanup() {
  if [ -n "$SERVER_PID" ]; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
  rm -rf "$TMP_ROOT"
}
trap cleanup EXIT

PORT_FILE="$TMP_ROOT/port"
CONFIG_FILE="$TMP_ROOT/server_config.json"
echo '{}' > "$CONFIG_FILE"

python3 - "$PORT_FILE" "$CONFIG_FILE" <<'PY' &
import http.server
import json
import socketserver
import sys

port_file, config_file = sys.argv[1], sys.argv[2]

class MockHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def do_GET(self):
        with open(config_file, "r", encoding="utf-8") as f:
            cfg = json.load(f)

        routes = cfg.get("routes", {})
        if self.path not in routes:
            self.send_response(404)
            self.end_headers()
            self.wfile.write(b'{"message":"Not Found"}')
            return

        entry = routes[self.path]
        status = entry.get("status", 200)
        body = entry.get("body", {})
        payload = json.dumps(body).encode("utf-8")

        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

class ReusableTCPServer(socketserver.TCPServer):
    allow_reuse_address = True

with ReusableTCPServer(("127.0.0.1", 0), MockHandler) as httpd:
    port = httpd.server_address[1]
    with open(port_file, "w", encoding="utf-8") as f:
        f.write(str(port))
    httpd.serve_forever()
PY
SERVER_PID=$!

for _ in $(seq 1 50); do
  if [ -s "$PORT_FILE" ]; then
    break
  fi
  sleep 0.1
done

PORT="$(cat "$PORT_FILE")"
BASE_URL="http://127.0.0.1:$PORT"

SHA_RELEASE="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
SHA_MAIN="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
SHA_CUSTOM="cccccccccccccccccccccccccccccccccccccccc"
SHA_PINNED="164e2db6aecd13117d840821d5b889b51cb7c463"

cat > "$CONFIG_FILE" <<JSON
{
  "routes": {
    "/repos/EasyTier/EasyTier/releases/latest": {
      "status": 200,
      "body": { "tag_name": "v2.4.5" }
    },
    "/repos/EasyTier/EasyTier/commits/v2.4.5": {
      "status": 200,
      "body": { "sha": "$SHA_RELEASE" }
    },
    "/repos/EasyTier/EasyTier": {
      "status": 200,
      "body": { "default_branch": "main" }
    },
    "/repos/EasyTier/EasyTier/commits/main": {
      "status": 200,
      "body": { "sha": "$SHA_MAIN" }
    },
    "/repos/EasyTier/EasyTier/commits/release/2.5": {
      "status": 200,
      "body": { "sha": "$SHA_CUSTOM" }
    },
    "/repos/EasyTier/EasyTier/commits/$SHA_CUSTOM": {
      "status": 200,
      "body": { "sha": "$SHA_CUSTOM" }
    }
  }
}
JSON

assert_kv() {
  local file="$1"
  local key="$2"
  local expected="$3"
  local actual
  actual="$(awk -F= -v k="$key" '$1 == k { sub(/^[^=]*=/, ""); print; exit }' "$file")"
  if [ "$actual" != "$expected" ]; then
    echo "FAIL: expected ${key}='${expected}', got '${actual}'"
    cat "$file"
    exit 1
  fi
}

# Case 1: latest-release
OUT1="$TMP_ROOT/out1.txt"
GITHUB_OUTPUT="$OUT1" API_BASE="$BASE_URL" UPSTREAM_SOURCE="latest-release" BUILD_DATE="20261225" \
  bash "$RESOLVE_SCRIPT" > /dev/null
assert_kv "$OUT1" "ref" "$SHA_RELEASE"
assert_kv "$OUT1" "short_sha" "aaaaaaa"
assert_kv "$OUT1" "version_label" "2.4.5-20261225-aaaaaaa"
assert_kv "$OUT1" "tag" "jni-2.4.5-20261225-aaaaaaa"
assert_kv "$OUT1" "upstream_tag" "v2.4.5"
echo "PASS [latest_release]: resolved release tag to immutable SHA and unique JNI tag"

# Case 2: upstream-main
OUT2="$TMP_ROOT/out2.txt"
GITHUB_OUTPUT="$OUT2" API_BASE="$BASE_URL" UPSTREAM_SOURCE="upstream-main" BUILD_DATE="20261225" \
  bash "$RESOLVE_SCRIPT" > /dev/null
assert_kv "$OUT2" "ref" "$SHA_MAIN"
assert_kv "$OUT2" "version_label" "20261225-bbbbbbb"
assert_kv "$OUT2" "tag" "jni-20261225-bbbbbbb"
echo "PASS [upstream_main]: resolved default branch to immutable SHA"

# Case 3: pinned (40-char SHA offline without API hit)
PIN_FILE="$TMP_ROOT/UPSTREAM_REF"
printf '%s\n' "$SHA_PINNED" > "$PIN_FILE"
OUT3="$TMP_ROOT/out3.txt"
GITHUB_OUTPUT="$OUT3" API_BASE="http://127.0.0.1:1" UPSTREAM_SOURCE="pinned" UPSTREAM_REF_FILE="$PIN_FILE" BUILD_DATE="20261225" \
  bash "$RESOLVE_SCRIPT" > /dev/null
assert_kv "$OUT3" "ref" "$SHA_PINNED"
assert_kv "$OUT3" "version_label" "20261225-164e2db"
assert_kv "$OUT3" "tag" "jni-20261225-164e2db"
echo "PASS [pinned_sha]: used pinned 40-char SHA directly"

# Case 4: custom branch with slash + sanitized tag
OUT4="$TMP_ROOT/out4.txt"
GITHUB_OUTPUT="$OUT4" API_BASE="$BASE_URL" UPSTREAM_SOURCE="custom" CUSTOM_UPSTREAM_REF="release/2.5" BUILD_DATE="20261225" \
  bash "$RESOLVE_SCRIPT" > /dev/null
assert_kv "$OUT4" "ref" "$SHA_CUSTOM"
assert_kv "$OUT4" "version_label" "release-2.5-20261225-ccccccc"
assert_kv "$OUT4" "tag" "jni-release-2.5-20261225-ccccccc"
echo "PASS [custom_branch]: sanitized slash in branch name for JNI tag"

# Case 5: custom commit SHA + explicit VERSION_OVERRIDE
OUT5="$TMP_ROOT/out5.txt"
GITHUB_OUTPUT="$OUT5" API_BASE="$BASE_URL" UPSTREAM_SOURCE="custom" CUSTOM_UPSTREAM_REF="$SHA_CUSTOM" VERSION_OVERRIDE="2.5.0-rc1" BUILD_DATE="20261225" \
  bash "$RESOLVE_SCRIPT" > /dev/null
assert_kv "$OUT5" "ref" "$SHA_CUSTOM"
assert_kv "$OUT5" "version_label" "2.5.0-rc1"
assert_kv "$OUT5" "tag" "jni-2.5.0-rc1"
echo "PASS [version_override]: respected explicit version label override"

# Case 6: Reject traversal / unsafe custom ref / bad version override / 404
for bad_ref in "" "../etc" "-flag" "bad ref" "nonexistent-tag"; do
  set +e
  API_BASE="$BASE_URL" UPSTREAM_SOURCE="custom" CUSTOM_UPSTREAM_REF="$bad_ref" \
    bash "$RESOLVE_SCRIPT" > /dev/null 2>&1
  RC=$?
  set -e
  if [ "$RC" -eq 0 ]; then
    echo "FAIL [reject_bad_ref]: expected failure for CUSTOM_UPSTREAM_REF='$bad_ref'"
    exit 1
  fi
done
echo "PASS [reject_bad_ref]: rejected empty, unsafe, and missing custom refs"

set +e
API_BASE="$BASE_URL" UPSTREAM_SOURCE="latest-release" VERSION_OVERRIDE="bad/version" \
  bash "$RESOLVE_SCRIPT" > /dev/null 2>&1
RC=$?
set -e
if [ "$RC" -eq 0 ]; then
  echo "FAIL [reject_bad_version]: expected failure for invalid VERSION_OVERRIDE"
  exit 1
fi
echo "PASS [reject_bad_version]: rejected invalid VERSION_OVERRIDE"

echo "ALL resolve-upstream-ref VERIFICATION CHECKS PASSED"
