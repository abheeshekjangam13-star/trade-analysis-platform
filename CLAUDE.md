# SysGrow — working rules for Claude

Backend repo of SysGrow; the UI is the sibling repo `trade-analysis-ui`. `main` = prod (sysgrow.in, `trade-app` VM),
`staging` = sysgrowapp.com (`trade-staging` VM, where Usha trades live).

## Senior QA before shipping

Every change is validated by the `senior-qa` agent (`.claude/agents/senior-qa.md`) before it leaves this machine:

1. Commit the change on its branch (both repos if both changed).
2. Run the `senior-qa` agent, naming the repo folder(s) and commit range. It runs the affected tests, walks the
   SysGrow checklist and replies PASS or NEEDS WORK with findings and what is missing.
3. NEEDS WORK: fix, commit, run it again. Tell the user what it found.
4. PASS: it records the commit (`.claude/hooks/qa-mark.sh`); only then push and deploy.

The `qa-gate.sh` hook blocks `git push` and `03-deploy.sh` for commits that have not passed. `QA_SKIP=1` in the
command overrides it; use that only when the user asks for it.

GitHub Actions also run on every push to `main`/`staging`: `ci.yml` runs all tests, and `claude-qa.yml` posts the same
senior-QA review as a commit comment (needs the `ANTHROPIC_API_KEY` repo secret).

## Deploy

On the VM, as the normal user (not sudo: root cannot pull the UI repo):
`bash /opt/trade/trade-analysis-platform/deploy/gcp/03-deploy.sh`. Prod deploys need the user's go for that change.
