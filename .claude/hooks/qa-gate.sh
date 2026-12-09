#!/usr/bin/env bash
# PreToolUse hook (Bash): blocks `git push` and the prod/staging deploy until the senior-qa agent has passed the
# commit(s) being shipped (see qa-mark.sh). Put QA_SKIP=1 in the command to override on purpose.
set -uo pipefail
input=$(cat)
cmd=$(printf '%s' "$input" | jq -r '.tool_input.command // empty')
cwd=$(printf '%s' "$input" | jq -r '.cwd // empty')
[ -z "$cmd" ] && exit 0
case "$cmd" in *QA_SKIP=1*) exit 0 ;; esac

passed() {   # passed <repo folder> <rev>
  local dir=$1 rev=$2 sha store
  sha=$(git -C "$dir" rev-parse --verify -q "$rev") || return 1
  store="$(cd "$dir" && cd "$(git rev-parse --git-common-dir)" && pwd)/qa-pass"
  [ -f "$store/$sha" ]
}
block() {
  echo "QA gate: $1" >&2
  echo "Run the senior-qa agent on this change; on PASS it records the commit with .claude/hooks/qa-mark.sh." >&2
  echo "To ship without QA on purpose, add QA_SKIP=1 to the command." >&2
  exit 2
}

# git push: the pushing repo's HEAD must have passed.
if printf '%s' "$cmd" | grep -Eq '(^|[;&|[:space:]])git([[:space:]]+-C[[:space:]]+[^[:space:]]+)?[[:space:]]+push([[:space:]]|$)'; then
  dir=$(printf '%s' "$cmd" | sed -nE 's/.*git[[:space:]]+-C[[:space:]]+([^[:space:]]+)[[:space:]]+push.*/\1/p' | head -1)
  dir=${dir:-$cwd}
  case "$dir" in /*) ;; *) dir="$cwd/$dir" ;; esac
  if git -C "$dir" rev-parse -q --git-dir >/dev/null 2>&1; then
    passed "$dir" HEAD || block "$(basename "$(git -C "$dir" rev-parse --show-toplevel)") HEAD $(git -C "$dir" rev-parse --short HEAD) has not passed QA."
  fi
fi

# Deploy: both repos' pushed main (prod) or staging must have passed.
if printf '%s' "$cmd" | grep -q '03-deploy.sh'; then
  branch=main
  printf '%s' "$cmd" | grep -q 'trade-staging' && branch=staging
  parent=$(dirname "${CLAUDE_PROJECT_DIR:-$cwd}")
  for repo in trade-analysis-platform trade-analysis-ui; do
    dir="$parent/$repo"
    [ -d "$dir" ] || continue
    git -C "$dir" fetch -q origin "$branch" 2>/dev/null
    passed "$dir" "origin/$branch" || block "$repo origin/$branch $(git -C "$dir" rev-parse --short "origin/$branch") has not passed QA."
  done
fi
exit 0
