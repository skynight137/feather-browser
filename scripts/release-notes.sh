#!/usr/bin/env bash
# Generate release notes: changelog since previous tag, grouped by
# conventional-commit type, plus the static migration/Obtainium footer.
# Usage: release-notes.sh <tag> [head-ref] > notes.md
set -euo pipefail
TAG="${1:?tag required}"
HEAD="${2:-HEAD}"

PREV="${PREV_TAG:-$(git tag --sort=-v:refname | grep -vx "${TAG}" | head -n 1 || true)}"
if [ -n "${PREV}" ] && git rev-parse -q --verify "${PREV}^{commit}" >/dev/null; then
  RANGE="${PREV}..${HEAD}"
else
  PREV=""
  RANGE="${HEAD}"
fi

# Non-merge commit subjects in range (squash merges carry PR titles).
SUBJECTS="$(git log --no-merges --pretty=format:%s "${RANGE}" || true)"

group() { # $1=heading $2=extended-regex
  local items
  items="$(printf '%s\n' "${SUBJECTS}" | grep -E "$2" || true)"
  if [ -n "${items}" ]; then
    printf '\n### %s\n\n' "$1"
    printf '%s\n' "${items}" | sed 's/^/- /'
  fi
}

printf 'Sky Browser %s (package com.sky.browser).\n' "${TAG}"
if [ -n "${PREV}" ]; then
  printf '\n## What changed since %s\n' "${PREV}"
else
  printf '\n## What changed\n'
fi

group "Features" '^feat(\(|:)'
group "Fixes" '^fix(\(|:)'
group "Dependencies" '^chore\(deps\)'
OTHER="$(printf '%s\n' "${SUBJECTS}" | grep -E '^(chore|docs|refactor|perf|build|ci|test)(\(|:)' | grep -vE '^chore\(deps\)' || true)"
if [ -n "${OTHER}" ]; then
  printf '\n### Other\n\n'
  printf '%s\n' "${OTHER}" | sed 's/^/- /'
fi

# Anything not matched above (non-conventional subjects).
REST="$(printf '%s\n' "${SUBJECTS}" | grep -vE '^(feat|fix|chore|docs|refactor|perf|build|ci|test)(\(|:)' | grep -v '^$' || true)"
if [ -n "${REST}" ]; then
  printf '\n### Other changes\n\n'
  printf '%s\n' "${REST}" | sed 's/^/- /'
fi
if [ -z "${SUBJECTS}" ]; then
  printf '\n- No code changes since %s (rebuild/republish).\n' "${PREV:-previous release}"
fi
if [ -n "${PREV}" ]; then
  printf '\nFull changelog: https://github.com/skynight137/sky-browser/compare/%s...%s\n' "${PREV}" "${TAG}"
fi

cat <<'EOF'

> **Migrating from the predecessor app:** Sky uses a new package name (`com.sky.browser`), so this is a clean install next to the old app — old data (profiles, cookies, bookmarks, settings) does not carry over. Export cookies/bookmarks first, then import in Sky.

Based on Feather Browser by aanneion (MIT), with user scripts, GM_cookie, and MCP server.

Updates: add this repo in Obtainium (GitHub source, APK filter Sky-Browser-v.*\.apk) — see README. Asset naming is stable: Sky-Browser-<tag>.apk + .sha256.
EOF
