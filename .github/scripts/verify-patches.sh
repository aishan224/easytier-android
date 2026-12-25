#!/usr/bin/env bash
set -euo pipefail

error() {
  if [ "${GITHUB_ACTIONS:-}" = "true" ]; then
    printf '::error::%s\n' "$*" >&2
  else
    printf 'ERROR: %s\n' "$*" >&2
  fi
}

if [ "$#" -lt 1 ] || [ "$#" -gt 2 ]; then
  echo "Usage: $0 <upstream-dir> [patches-dir]" >&2
  exit 2
fi

UPSTREAM_DIR="$1"
PATCHES_DIR="${2:-patches}"

if [ ! -d "$UPSTREAM_DIR" ]; then
  error "Upstream checkout directory not found: $UPSTREAM_DIR"
  exit 1
fi

if [ ! -d "$PATCHES_DIR" ]; then
  error "Patches directory not found: $PATCHES_DIR"
  exit 1
fi

PATCHES_DIR="$(cd "$PATCHES_DIR" && pwd)"
UPSTREAM_SHA="$(git -C "$UPSTREAM_DIR" rev-parse HEAD 2>/dev/null || printf 'unknown')"

TMP_DIR="$(mktemp -d)"
cleanup() {
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

write_summary_validation_failure() {
  local reason="$1"
  if [ -z "${GITHUB_STEP_SUMMARY:-}" ]; then
    return 0
  fi
  {
    echo "### ❌ Patch validation failed"
    echo ""
    echo "- **Upstream commit**: \`${UPSTREAM_SHA}\`"
    echo "- **Reason**: ${reason}"
    echo ""
    echo "请先修复 \`patches/\` 命名或编号冲突后再重新运行工作流。"
  } >> "$GITHUB_STEP_SUMMARY"
}

write_summary_conflict() {
  local failed_name="$1"
  local failed_path="$2"
  local err_file="$3"
  local applied_file="$4"
  local remaining_file="$5"

  if [ -z "${GITHUB_STEP_SUMMARY:-}" ]; then
    return 0
  fi

  local touched_files
  touched_files="$(sed -n 's|^+++ b/||p' "$failed_path" | sort -u || true)"

  {
    echo "### ❌ Patch conflict detected — stopped for manual fix"
    echo ""
    echo "- **Upstream commit**: \`${UPSTREAM_SHA}\`"
    echo "- **Failed patch**: \`${failed_name}\`"
    if [ -n "$touched_files" ]; then
      echo "- **Files touched by failed patch**:"
      while IFS= read -r f; do
        [ -n "$f" ] && echo "  - \`${f}\`"
      done <<< "$touched_files"
    fi
    echo ""
    echo "#### Patch application status"
    echo ""
    echo "| Patch | Status |"
    echo "| --- | --- |"
    while IFS= read -r applied_name; do
      [ -n "$applied_name" ] && echo "| \`${applied_name}\` | ✅ Applied |"
    done < "$applied_file"
    echo "| \`${failed_name}\` | ❌ Conflict (stopped here) |"
    while IFS= read -r pending_name; do
      [ -n "$pending_name" ] && echo "| \`${pending_name}\` | ⏭️ Not run |"
    done < "$remaining_file"
    echo ""
    echo "#### \`git apply --check\` output"
    echo ""
    echo '```text'
    head -n 80 "$err_file"
    echo '```'
    echo ""
    echo "#### Manual recovery steps"
    echo ""
    echo '```bash'
    echo "git clone https://github.com/EasyTier/EasyTier.git /tmp/easytier-upstream"
    echo "git -C /tmp/easytier-upstream checkout ${UPSTREAM_SHA}"
    echo "bash .github/scripts/verify-patches.sh /tmp/easytier-upstream patches"
    echo '```'
    echo ""
    echo "修复 \`patches/${failed_name}\` 并推送后，在 Actions 中使用 \`upstream_source=custom\` 且 \`upstream_ref=${UPSTREAM_SHA}\` 重跑即可。"
  } >> "$GITHUB_STEP_SUMMARY"
}

export LC_ALL=C
shopt -s nullglob
patches=("$PATCHES_DIR"/*.patch)

if [ ${#patches[@]} -eq 0 ]; then
  echo "No patches found in $PATCHES_DIR; skipping."
  exit 0
fi

# Pass 1: Validate four-digit numeric naming rule and prefix uniqueness before applying.
prev_prefix=""
prev_name=""
for p in "${patches[@]}"; do
  name="$(basename "$p")"
  if [[ ! "$name" =~ ^([0-9]{4})-.*\.patch$ ]]; then
    msg="Invalid patch filename '$name': must match ^[0-9]{4}-.*\\.patch\$ (e.g. 0001-description.patch)"
    error "$msg"
    write_summary_validation_failure "$msg"
    exit 1
  fi
  prefix="${BASH_REMATCH[1]}"
  if [ "$prefix" = "$prev_prefix" ]; then
    msg="Duplicate patch prefix '$prefix': '$name' collides with '$prev_name'"
    error "$msg"
    write_summary_validation_failure "$msg"
    exit 1
  fi
  prev_prefix="$prefix"
  prev_name="$name"
done

# Pass 2: Sequentially check and apply each patch in lexicographical order.
APPLIED_LIST="$TMP_DIR/applied.txt"
REMAINING_LIST="$TMP_DIR/remaining.txt"
CHECK_ERR="$TMP_DIR/check.err"
: > "$APPLIED_LIST"
: > "$REMAINING_LIST"

total="${#patches[@]}"
idx=0
for p in "${patches[@]}"; do
  name="$(basename "$p")"
  echo "Checking $name"
  if ! git -C "$UPSTREAM_DIR" apply --check --whitespace=nowarn "$p" 2>"$CHECK_ERR"; then
    cat "$CHECK_ERR" >&2
    error "Patch failed to apply cleanly: $name (upstream: $UPSTREAM_SHA)"
    next_idx=$((idx + 1))
    while [ "$next_idx" -lt "$total" ]; do
      basename "${patches[$next_idx]}" >> "$REMAINING_LIST"
      next_idx=$((next_idx + 1))
    done
    write_summary_conflict "$name" "$p" "$CHECK_ERR" "$APPLIED_LIST" "$REMAINING_LIST"
    exit 1
  fi
  echo "Applying $name"
  git -C "$UPSTREAM_DIR" apply --whitespace=nowarn "$p"
  printf '%s\n' "$name" >> "$APPLIED_LIST"
  idx=$((idx + 1))
done

echo "Verified and applied ${#patches[@]} patch(es) cleanly."
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    echo "### ✅ Patch verification passed"
    echo ""
    echo "- **Upstream commit**: \`${UPSTREAM_SHA}\`"
    echo "- **Patches applied**: ${#patches[@]}"
  } >> "$GITHUB_STEP_SUMMARY"
fi
