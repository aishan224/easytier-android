#!/usr/bin/env bash
set -euo pipefail

error() {
  if [ "${GITHUB_ACTIONS:-}" = "true" ]; then
    printf '::error::%s\n' "$*" >&2
  else
    printf 'ERROR: %s\n' "$*" >&2
  fi
}

validate_repo() {
  local repo="$1"
  if [ -z "$repo" ] || [[ ! "$repo" =~ ^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$ ]]; then
    error "Invalid UPSTREAM_REPO '$repo': must match owner/repo"
    exit 1
  fi
}

validate_ref() {
  local ref="$1"
  if [ -z "$ref" ] || [[ ! "$ref" =~ ^[A-Za-z0-9._/-]+$ ]] || \
     [[ "$ref" == -* ]] || [[ "$ref" == /* ]] || [[ "$ref" == */ ]] || \
     [[ "$ref" == *..* ]] || [[ "$ref" == *//* ]]; then
    error "Invalid upstream ref '$ref': must match ^[A-Za-z0-9._/-]+$, no leading '-', no leading/trailing '/', no '..', no '//'"
    exit 1
  fi
}

validate_sha40() {
  local sha="$1"
  if [[ ! "$sha" =~ ^[0-9a-f]{40}$ ]]; then
    error "Resolved upstream commit is not a valid 40-char lowercase hex SHA: '${sha:-<empty>}'"
    exit 1
  fi
}

to_lower() {
  printf '%s' "$1" | tr '[:upper:]' '[:lower:]'
}

UPSTREAM_REPO="${UPSTREAM_REPO:-EasyTier/EasyTier}"
UPSTREAM_SOURCE="${UPSTREAM_SOURCE:-pinned}"
CUSTOM_UPSTREAM_REF="${CUSTOM_UPSTREAM_REF:-}"
UPSTREAM_REF_FILE="${UPSTREAM_REF_FILE:-patches/UPSTREAM_REF}"
VERSION_OVERRIDE="${VERSION_OVERRIDE:-}"
API_BASE="${API_BASE:-${GITHUB_API_URL:-https://api.github.com}}"
API_BASE="${API_BASE%/}"
BUILD_DATE="${BUILD_DATE:-$(date -u +%Y%m%d)}"

validate_repo "$UPSTREAM_REPO"

if [[ ! "$BUILD_DATE" =~ ^[0-9]{8}$ ]]; then
  error "Invalid BUILD_DATE '$BUILD_DATE': expected YYYYMMDD"
  exit 1
fi

TMP_DIR="$(mktemp -d)"
cleanup() {
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

api_get() {
  local endpoint="$1"
  local out_file="$2"
  local url="${API_BASE}${endpoint}"
  if [ -n "${GH_TOKEN:-}" ]; then
    if ! curl -fsSL \
      -H "Accept: application/vnd.github+json" \
      -H "User-Agent: easytier-android-ci" \
      -H "Authorization: Bearer $GH_TOKEN" \
      "$url" -o "$out_file"; then
      error "GitHub API request failed: $url"
      exit 1
    fi
  else
    if ! curl -fsSL \
      -H "Accept: application/vnd.github+json" \
      -H "User-Agent: easytier-android-ci" \
      "$url" -o "$out_file"; then
      error "GitHub API request failed: $url"
      exit 1
    fi
  fi
}

resolve_ref_to_sha() {
  local target_ref="$1"
  local out_json="$TMP_DIR/commit.json"
  api_get "/repos/${UPSTREAM_REPO}/commits/${target_ref}" "$out_json"
  local raw_sha
  raw_sha="$(jq -r '.sha // empty' "$out_json")"
  raw_sha="$(to_lower "$raw_sha")"
  validate_sha40 "$raw_sha"
  printf '%s' "$raw_sha"
}

COMMIT_SHA=""
UPSTREAM_TAG=""
SOURCE_DESC=""

case "$UPSTREAM_SOURCE" in
  latest-release)
    RELEASE_JSON="$TMP_DIR/latest_release.json"
    api_get "/repos/${UPSTREAM_REPO}/releases/latest" "$RELEASE_JSON"
    UPSTREAM_TAG="$(jq -r '.tag_name // empty' "$RELEASE_JSON")"
    if [ -z "$UPSTREAM_TAG" ]; then
      error "Latest release response from ${UPSTREAM_REPO} missing tag_name"
      exit 1
    fi
    validate_ref "$UPSTREAM_TAG"
    COMMIT_SHA="$(resolve_ref_to_sha "$UPSTREAM_TAG")"
    SOURCE_DESC="latest release ${UPSTREAM_TAG}"
    ;;

  upstream-main)
    REPO_JSON="$TMP_DIR/repo.json"
    api_get "/repos/${UPSTREAM_REPO}" "$REPO_JSON"
    DEFAULT_BRANCH="$(jq -r '.default_branch // empty' "$REPO_JSON")"
    if [ -z "$DEFAULT_BRANCH" ]; then
      error "Repository metadata from ${UPSTREAM_REPO} missing default_branch"
      exit 1
    fi
    validate_ref "$DEFAULT_BRANCH"
    COMMIT_SHA="$(resolve_ref_to_sha "$DEFAULT_BRANCH")"
    SOURCE_DESC="upstream branch ${DEFAULT_BRANCH}"
    ;;

  pinned)
    if [ ! -f "$UPSTREAM_REF_FILE" ]; then
      error "Pinned upstream ref file not found: $UPSTREAM_REF_FILE"
      exit 1
    fi
    PINNED_REF="$(tr -d '[:space:]' < "$UPSTREAM_REF_FILE")"
    if [ -z "$PINNED_REF" ]; then
      error "Pinned upstream ref file is empty: $UPSTREAM_REF_FILE"
      exit 1
    fi
    validate_ref "$PINNED_REF"
    if [[ "$PINNED_REF" =~ ^[0-9a-fA-F]{40}$ ]]; then
      COMMIT_SHA="$(to_lower "$PINNED_REF")"
    else
      COMMIT_SHA="$(resolve_ref_to_sha "$PINNED_REF")"
      UPSTREAM_TAG="$PINNED_REF"
    fi
    SOURCE_DESC="pinned ${UPSTREAM_REF_FILE}"
    ;;

  custom)
    if [ -z "$CUSTOM_UPSTREAM_REF" ]; then
      error "CUSTOM_UPSTREAM_REF is required when UPSTREAM_SOURCE=custom"
      exit 1
    fi
    validate_ref "$CUSTOM_UPSTREAM_REF"
    COMMIT_SHA="$(resolve_ref_to_sha "$CUSTOM_UPSTREAM_REF")"
    if [[ ! "$CUSTOM_UPSTREAM_REF" =~ ^[0-9a-fA-F]{7,40}$ ]]; then
      UPSTREAM_TAG="$CUSTOM_UPSTREAM_REF"
    fi
    SOURCE_DESC="custom ref ${CUSTOM_UPSTREAM_REF}"
    ;;

  *)
    error "Unsupported UPSTREAM_SOURCE '$UPSTREAM_SOURCE': expected latest-release, upstream-main, pinned, or custom"
    exit 1
    ;;
esac

validate_sha40 "$COMMIT_SHA"
SHORT_SHA="${COMMIT_SHA:0:7}"

sanitize_label_part() {
  local raw="$1"
  local cleaned="$raw"
  if [[ "$cleaned" =~ ^[vV]([0-9].*)$ ]]; then
    cleaned="${BASH_REMATCH[1]}"
  fi
  cleaned="$(printf '%s' "$cleaned" | tr '/' '-' | sed -E 's/[^A-Za-z0-9._-]+/-/g; s/^-+//; s/-+$//')"
  printf '%s' "$cleaned"
}

if [ -n "$VERSION_OVERRIDE" ]; then
  if [[ ! "$VERSION_OVERRIDE" =~ ^[A-Za-z0-9._-]+$ ]] || [ "${#VERSION_OVERRIDE}" -gt 64 ]; then
    error "Invalid VERSION_OVERRIDE '$VERSION_OVERRIDE': must match ^[A-Za-z0-9._-]+$ and be <= 64 chars"
    exit 1
  fi
  VERSION_LABEL="$VERSION_OVERRIDE"
elif [ -n "$UPSTREAM_TAG" ]; then
  CLEAN_TAG="$(sanitize_label_part "$UPSTREAM_TAG")"
  if [ -n "$CLEAN_TAG" ]; then
    VERSION_LABEL="${CLEAN_TAG}-${BUILD_DATE}-${SHORT_SHA}"
  else
    VERSION_LABEL="${BUILD_DATE}-${SHORT_SHA}"
  fi
else
  VERSION_LABEL="${BUILD_DATE}-${SHORT_SHA}"
fi

TAG="jni-${VERSION_LABEL}"
if [[ ! "$TAG" =~ ^jni-[A-Za-z0-9._-]+$ ]]; then
  error "Generated invalid JNI release tag: '$TAG'"
  exit 1
fi

emit_kv() {
  local key="$1"
  local val="$2"
  printf '%s=%s\n' "$key" "$val"
  if [ -n "${GITHUB_OUTPUT:-}" ]; then
    printf '%s=%s\n' "$key" "$val" >> "$GITHUB_OUTPUT"
  fi
}

emit_kv "ref" "$COMMIT_SHA"
emit_kv "short_sha" "$SHORT_SHA"
emit_kv "version_label" "$VERSION_LABEL"
emit_kv "tag" "$TAG"
emit_kv "upstream_tag" "$UPSTREAM_TAG"
emit_kv "source_desc" "$SOURCE_DESC"
