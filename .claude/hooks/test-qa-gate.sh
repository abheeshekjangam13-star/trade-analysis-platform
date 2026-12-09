#!/usr/bin/env bash
# Tests qa-gate.py against throwaway repos (never the real ones). Run: bash .claude/hooks/test-qa-gate.sh
set -uo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
cd "$tmp" || exit 1
G() { git -C "$1" -c user.email=t@t -c user.name=t "${@:2}"; }
put() { printf '%s\n' "$3" > "$1/f" && G "$1" add f && G "$1" commit -q -m "$2"; }
git init -q a && git init -q b
put a init v1; put a second v2; put b init b1
bash "$here/qa-mark.sh" "$tmp/a" >/dev/null                       # a's HEAD (v2) passed
git -C a branch -q unmarked HEAD~1                                  # older commit, different tree (v1), unmarked
fails=0
check() {   # check <expected rc> <cwd> <command>
  local want=$1 cwd=$2 cmd=$3 got
  printf '{"tool_input":{"command":%s},"cwd":"%s"}' "$(printf '%s' "$cmd" | python3 -c 'import json,sys; print(json.dumps(sys.stdin.read()))')" "$cwd" \
    | CLAUDE_PROJECT_DIR="$tmp/a" python3 "$here/qa-gate.py" >/dev/null 2>&1
  got=$?
  if [ "$got" = "$want" ]; then echo "ok   rc=$got  $cmd"; else echo "FAIL rc=$got want=$want  $cmd"; fails=$((fails + 1)); fi
}
A="$tmp/a"; B="$tmp/b"
# Not pushes or deploys
check 0 "$A" 'ls -la'
check 0 "$A" 'git commit -m "fix push bug"'
check 0 "$A" 'git log --grep push'
check 0 "$A" 'git stash push'
check 0 "$A" 'echo git push'
check 0 "$A" 'cat deploy/gcp/03-deploy.sh'
check 0 "$A" 'git log -- deploy/gcp/03-deploy.sh'
# Pushes of a passed HEAD
check 0 "$A" 'git push origin HEAD:main'
check 0 "$A" 'git --no-pager -c color.ui=never push --force origin main'
check 0 "$B" "git -C \"$A\" push"
check 0 "$B" "cd $A && git push"
# Pushes of unpassed work
check 2 "$B" 'git push'
check 2 "$A" "cd $B && git push"
check 2 "$A" "git -C $B push"
check 2 "$A" "sh -c \"cd $B && git push\""
check 2 "$A" 'git push origin unmarked:main'
check 2 "$A" 'git status && git -c k=v push origin HEAD:main && echo done; cd '"$B"' && git push'
# Override only as a leading assignment
check 0 "$B" 'QA_SKIP=1 git push'
check 2 "$B" 'git push # QA_SKIP=1'
# Round 2: newlines, subshells, substitutions, keywords, wrappers, shell flag clusters
check 2 "$B" $'git status\ngit push'
check 2 "$B" '(git push)'
check 2 "$B" '{ git push; }'
check 2 "$B" 'echo $(git push)'
check 2 "$B" 'echo `git push`'
check 2 "$B" 'if true; then git push; fi'
check 2 "$B" 'time git push'
check 2 "$B" 'env GIT_TRACE=1 git push'
check 2 "$B" 'nohup git push &'
check 2 "$B" 'sudo -u someone git push'
check 2 "$B" 'bash -lc "git push"'
check 2 "$B" 'git push>/dev/null'
check 0 "$A" $'git status\ngit push'
# Round 2: redirections and option values are not refspecs; deletes ship nothing
check 0 "$A" 'git push origin main 2>&1'
check 0 "$A" 'git push origin main 2>&1 | tail -3'
check 0 "$A" 'git push origin main > /tmp/log'
check 0 "$A" 'git push -o ci.skip origin main'
check 0 "$B" 'git push origin --delete old-branch'
check 0 "$B" "$(printf 'git commit -m "$(cat <<%sEOF%s\nfix: push button wording\nEOF\n)"' "'" "'")"
# Round 3: commit-and-push in one command; heredoc / quoted text is not a command
check 2 "$A" 'git commit --allow-empty -m "x" && git push'
check 2 "$A" 'git pull && git push origin main'
check 0 "$B" "$(printf 'git commit -m "$(cat <<%sEOF%s\nblocks `git push` until QA\nrun `03-deploy.sh` as the normal user\ndon%st let git push skip QA\nEOF\n)"' "'" "'" "'")"
check 0 "$B" "$(printf 'git commit -F - <<%sEOF%s\ngit push now needs QA\nEOF' "'" "'")"
check 0 "$B" "$(printf 'gh pr create --title t --body "$(cat <<%sEOF%s\n`git push` and `03-deploy.sh`\nEOF\n)"' "'" "'")"
check 0 "$B" "git commit -m 'blocks \`git push\` now'"
check 2 "$A" 'git -C . commit --allow-empty -m x && git push'
check 2 "$A" 'git -c user.name=x commit --allow-empty -m x && git push'
check 0 "$B" 'git push --dry-run origin main'
# Round 3: more wrappers
check 2 "$B" 'timeout 60 git push'
check 2 "$B" 'nice -n 10 git push'
check 2 "$A" "pushd $B && git push"
check 2 "$B" 'eval "git push"'
check 2 "$B" 'for r in . ; do git -C $r push; done'
check 2 "$A" 'timeout 600 bash deploy/gcp/03-deploy.sh'
check 2 "$A" 'gcloud compute ssh trade-app --command "bash -lc /opt/x/03-deploy.sh"'
# Deploys (the sibling repos don't exist here, so a deploy is blocked)
check 2 "$A" 'ssh trade-app bash /opt/x/deploy/gcp/03-deploy.sh'
check 2 "$A" 'sudo bash /opt/x/deploy/gcp/03-deploy.sh'

check 2 "$A" 'bash /opt/trade/trade-analysis-platform/deploy/gcp/03-deploy.sh'
check 2 "$A" "gcloud compute ssh trade-app --zone z --command 'bash /opt/x/deploy/gcp/03-deploy.sh'"
# A squash/rebase with the same tree as a passed commit passes; different content does not
git -C a checkout -q -b squash unmarked && put a "same tree, new sha" v2
check 0 "$A" 'git push origin HEAD:main'
put a "new content" v3
check 2 "$A" 'git push origin HEAD:main'
echo; [ "$fails" = 0 ] && echo "all passed" || { echo "$fails failed"; exit 1; }
