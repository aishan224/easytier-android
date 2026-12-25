#!/usr/bin/env bash
set -euo pipefail

# Isolate from host GitHub Actions env so negative test cases never emit
# annotations or mock failure summaries into the real CI job summary.
unset GITHUB_ACTIONS GITHUB_STEP_SUMMARY GITHUB_OUTPUT

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
VERIFY_SCRIPT="$SCRIPT_DIR/verify-patches.sh"

TMP_ROOT="$(mktemp -d)"
cleanup() {
  rm -rf "$TMP_ROOT"
}
trap cleanup EXIT

init_mock_upstream() {
  local dir="$1"
  mkdir -p "$dir"
  git -C "$dir" init -q
  git -C "$dir" config user.name "Test User"
  git -C "$dir" config user.email "test@example.com"
  printf 'line1\nline2\nline3\n' > "$dir/hello.txt"
  git -C "$dir" add hello.txt
  git -C "$dir" commit -q -m "initial"
}

# Case 1: Clean multi-patch sequence applies cleanly and writes success summary
UP1="$TMP_ROOT/up1"
P1="$TMP_ROOT/patches1"
S1="$TMP_ROOT/summary1.md"
init_mock_upstream "$UP1"
mkdir -p "$P1"
cat > "$P1/0001-change-line1.patch" <<'PATCH'
diff --git a/hello.txt b/hello.txt
--- a/hello.txt
+++ b/hello.txt
@@ -1,3 +1,3 @@
-line1
+line1-patched
 line2
 line3
PATCH
cat > "$P1/0002-change-line3.patch" <<'PATCH'
diff --git a/hello.txt b/hello.txt
--- a/hello.txt
+++ b/hello.txt
@@ -1,3 +1,3 @@
 line1-patched
 line2
-line3
+line3-patched
PATCH

GITHUB_STEP_SUMMARY="$S1" bash "$VERIFY_SCRIPT" "$UP1" "$P1" >"$TMP_ROOT/c1.log" 2>&1
if [ "$(cat "$UP1/hello.txt")" != "$(printf 'line1-patched\nline2\nline3-patched')" ]; then
  echo "FAIL [clean_apply]: unexpected patched file content"
  cat "$UP1/hello.txt"
  exit 1
fi
if ! grep -q "Patch verification passed" "$S1"; then
  echo "FAIL [clean_apply]: expected success summary"
  cat "$S1"
  exit 1
fi
echo "PASS [clean_apply]: applied sequential patches and wrote summary"

# Case 2: Conflict stops immediately, does not apply later patches, writes diagnostic summary
UP2="$TMP_ROOT/up2"
P2="$TMP_ROOT/patches2"
S2="$TMP_ROOT/summary2.md"
init_mock_upstream "$UP2"
mkdir -p "$P2"
cp "$P1/0001-change-line1.patch" "$P2/0001-change-line1.patch"
cat > "$P2/0002-conflicting.patch" <<'PATCH'
diff --git a/hello.txt b/hello.txt
--- a/hello.txt
+++ b/hello.txt
@@ -1,3 +1,3 @@
-does-not-exist
+broken
 line2
 line3
PATCH
cat > "$P2/0003-after-conflict.patch" <<'PATCH'
diff --git a/hello.txt b/hello.txt
--- a/hello.txt
+++ b/hello.txt
@@ -1,3 +1,3 @@
 line1-patched
 line2
-line3
+should-not-apply
PATCH

set +e
GITHUB_STEP_SUMMARY="$S2" bash "$VERIFY_SCRIPT" "$UP2" "$P2" >"$TMP_ROOT/c2.log" 2>&1
RC=$?
set -e
if [ "$RC" -eq 0 ]; then
  echo "FAIL [conflict_stop]: expected non-zero exit on conflict"
  exit 1
fi
if grep -q "should-not-apply" "$UP2/hello.txt"; then
  echo "FAIL [conflict_stop]: patch after conflict must not be applied"
  exit 1
fi
if ! grep -q '0001-change-line1.patch.*Applied' "$S2" || \
   ! grep -q '0002-conflicting.patch.*Conflict' "$S2" || \
   ! grep -q '0003-after-conflict.patch.*Not run' "$S2"; then
  echo "FAIL [conflict_stop]: diagnostic summary missing expected patch statuses"
  cat "$S2"
  exit 1
fi
echo "PASS [conflict_stop]: stopped on conflict and emitted diagnostic table"

# Case 3: Duplicate four-digit prefix fails closed before applying any patch
UP3="$TMP_ROOT/up3"
P3="$TMP_ROOT/patches3"
S3="$TMP_ROOT/summary3.md"
init_mock_upstream "$UP3"
mkdir -p "$P3"
cp "$P1/0001-change-line1.patch" "$P3/0001-first.patch"
cp "$P1/0002-change-line3.patch" "$P3/0001-duplicate.patch"

set +e
GITHUB_STEP_SUMMARY="$S3" bash "$VERIFY_SCRIPT" "$UP3" "$P3" >"$TMP_ROOT/c3.log" 2>&1
RC=$?
set -e
if [ "$RC" -eq 0 ] || grep -q "line1-patched" "$UP3/hello.txt"; then
  echo "FAIL [duplicate_prefix]: expected non-zero exit without applying patches"
  cat "$TMP_ROOT/c3.log"
  exit 1
fi
if ! grep -q "Duplicate patch prefix '0001'" "$S3"; then
  echo "FAIL [duplicate_prefix]: expected duplicate prefix message in summary"
  cat "$S3"
  exit 1
fi
echo "PASS [duplicate_prefix]: rejected duplicate prefix before apply"

# Case 4: Invalid filename fails closed
UP4="$TMP_ROOT/up4"
P4="$TMP_ROOT/patches4"
init_mock_upstream "$UP4"
mkdir -p "$P4"
cp "$P1/0001-change-line1.patch" "$P4/bad-name.patch"

set +e
bash "$VERIFY_SCRIPT" "$UP4" "$P4" >"$TMP_ROOT/c4.log" 2>&1
RC=$?
set -e
if [ "$RC" -eq 0 ]; then
  echo "FAIL [invalid_name]: expected non-zero exit"
  exit 1
fi
echo "PASS [invalid_name]: rejected non-conforming patch filename"

# Case 5: Validate naming and prefix uniqueness of real repository patches/
REAL_PATCHES_DIR="$REPO_ROOT/patches"
export LC_ALL=C
shopt -s nullglob
real_patches=("$REAL_PATCHES_DIR"/*.patch)
if [ "${#real_patches[@]}" -eq 0 ]; then
  echo "FAIL [repo_patches]: expected at least one patch in patches/"
  exit 1
fi
prev_prefix=""
for p in "${real_patches[@]}"; do
  name="$(basename "$p")"
  if [[ ! "$name" =~ ^([0-9]{4})-.*\.patch$ ]]; then
    echo "FAIL [repo_patches]: invalid filename '$name' in patches/"
    exit 1
  fi
  prefix="${BASH_REMATCH[1]}"
  if [ "$prefix" = "$prev_prefix" ]; then
    echo "FAIL [repo_patches]: duplicate prefix '$prefix' in patches/"
    exit 1
  fi
  prev_prefix="$prefix"
done
echo "PASS [repo_patches]: validated ${#real_patches[@]} repository patch filenames and unique prefixes"

echo "ALL verify-patches VERIFICATION CHECKS PASSED"
