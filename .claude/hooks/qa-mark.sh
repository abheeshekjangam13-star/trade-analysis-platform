#!/usr/bin/env bash
# Records that the senior-qa agent passed a repo's current commit, so the QA gate lets it be pushed and deployed.
# Usage: bash .claude/hooks/qa-mark.sh <repo folder>   (only after a PASS, with no uncommitted changes)
set -euo pipefail
dir="${1:?repo folder}"
if [ -n "$(git -C "$dir" status --porcelain --untracked-files=no)" ]; then
  echo "qa-mark: $dir has uncommitted changes; commit them and run QA again" >&2
  exit 1
fi
sha=$(git -C "$dir" rev-parse HEAD)
store="$(cd "$dir" && cd "$(git rev-parse --git-common-dir)" && pwd)/qa-pass"
mkdir -p "$store"
printf 'tree %s\nmarked %s\n' "$(git -C "$dir" rev-parse "HEAD^{tree}")" "$(date -u +%FT%TZ)" > "$store/$sha"
echo "qa-mark: $(basename "$(git -C "$dir" rev-parse --show-toplevel)") $sha passed QA"
