#!/usr/bin/env bash
set -euo pipefail

# Syncs the Kromite skill collection into an external cache directory
# without modifying the current repository's working tree.

usage() {
  cat >&2 <<'USAGE'
Usage:
  sync_kromite.sh [--force]

Environment overrides:
  KROMITE_REPO       GitHub owner/repo (default: kerneldroid/kromite)
  KROMITE_REF        Branch, tag, or commit SHA (default: main)
  KROMITE_CACHE_DIR  Target cache directory (default: $XDG_CACHE_HOME/kromite or /tmp/kromite-skills)
  KROMITE_TTL_SECS   Cache freshness window in seconds (default: 43200 = 12h)
USAGE
}

force=0
for arg in "$@"; do
  case "$arg" in
    --force|-f) force=1 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "error: unknown argument: $arg" >&2; usage; exit 2 ;;
  esac
done

repo="${KROMITE_REPO:-}"
ref="${KROMITE_REF:-}"

# Safely parse optional repo-local .skills/.redirect.conf without executing it.
if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  repo_root="$(git rev-parse --show-toplevel)"
  conf_file="$repo_root/.skills/.redirect.conf"
  if [ -f "$conf_file" ]; then
    while IFS='=' read -r k v; do
      k="$(printf '%s' "$k" | tr -d '[:space:]')"
      v="$(printf '%s' "${v:-}" | sed -e 's/^[[:space:]]*//' -e 's/[[:space:]]*$//' -e 's/^"//' -e 's/"$//' -e "s/^'//" -e "s/'$//")"
      case "$k" in
        KROMITE_REPO) [ -z "$repo" ] && repo="$v" ;;
        KROMITE_REF)  [ -z "$ref" ] && ref="$v" ;;
      esac
    done < <(grep -E '^[[:space:]]*KROMITE_(REPO|REF)[[:space:]]*=' "$conf_file" 2>/dev/null || true)
  fi
fi

repo="${repo:-kerneldroid/kromite}"
ref="${ref:-main}"
ttl="${KROMITE_TTL_SECS:-43200}"

# Validate repo and ref against safe character classes.
if ! printf '%s' "$repo" | grep -Eq '^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$'; then
  echo "error: invalid KROMITE_REPO value: $repo" >&2
  exit 2
fi
if ! printf '%s' "$ref" | grep -Eq '^[A-Za-z0-9._/-]+$'; then
  echo "error: invalid KROMITE_REF value: $ref" >&2
  exit 2
fi

if [ -n "${KROMITE_CACHE_DIR:-}" ]; then
  cache_dir="$KROMITE_CACHE_DIR"
else
  preferred="${XDG_CACHE_HOME:-${HOME:-/tmp}/.cache}/kromite"
  if mkdir -p "$preferred" 2>/dev/null && [ -w "$preferred" ]; then
    cache_dir="$preferred"
  else
    cache_dir="/tmp/kromite-skills"
    mkdir -p "$cache_dir"
  fi
fi

stamp_file="$cache_dir/.kromite-synced-at"
now="$(date -u +%s)"

if [ "$force" -eq 0 ] && [ -d "$cache_dir/kromite-dev" ] && [ -f "$stamp_file" ]; then
  last_sync="$(cat "$stamp_file" 2>/dev/null || echo 0)"
  if printf '%s' "$last_sync" | grep -Eq '^[0-9]+$' && [ $((now - last_sync)) -lt "$ttl" ]; then
    echo "kromite cache fresh: $cache_dir"
    exit 0
  fi
fi

remote_url="https://github.com/${repo}.git"

if command -v git >/dev/null 2>&1; then
  if [ -d "$cache_dir/.git" ]; then
    git -C "$cache_dir" remote set-url origin "$remote_url"
    git -C "$cache_dir" fetch --depth 1 origin "$ref"
    git -C "$cache_dir" checkout --force FETCH_HEAD >/dev/null 2>&1
    git -C "$cache_dir" clean -fdq
  else
    rm -rf "$cache_dir"
    mkdir -p "$cache_dir"
    git -C "$cache_dir" init -q
    git -C "$cache_dir" remote add origin "$remote_url"
    git -C "$cache_dir" fetch --depth 1 origin "$ref"
    git -C "$cache_dir" checkout --force FETCH_HEAD >/dev/null 2>&1
  fi
elif command -v curl >/dev/null 2>&1 && command -v tar >/dev/null 2>&1; then
  tmp_dir="$(mktemp -d)"
  trap 'rm -rf "$tmp_dir"' EXIT
  archive_url="https://github.com/${repo}/archive/${ref}.tar.gz"
  curl -fsSL "$archive_url" | tar -xz --strip-components=1 -C "$tmp_dir"
  rm -rf "$cache_dir"
  mkdir -p "$cache_dir"
  cp -a "$tmp_dir"/. "$cache_dir"/
else
  echo "error: neither git nor curl+tar is available to sync kromite" >&2
  exit 1
fi

printf '%s\n' "$now" > "$stamp_file"
echo "kromite synced ($repo@$ref): $cache_dir"
