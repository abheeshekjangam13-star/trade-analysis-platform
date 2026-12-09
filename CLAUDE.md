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
5. Merging into `main` or `staging`: a fast-forward or squash of passed work passes as is (same tree). A real merge
   commit (e.g. main into staging) gets its own senior-qa run before it is pushed or deployed.

The `qa-gate.py` hook blocks `git push` and `03-deploy.sh` for commits that have not passed (a deploy checks both
repos' `origin/main` for `trade-app`, `origin/staging` for `trade-staging`). A leading `QA_SKIP=1 ` on the command
overrides it; use that only when the user asks for it. Test the gate with `bash .claude/hooks/test-qa-gate.sh`.

GitHub Actions: `ci.yml` runs all tests on every push and PR; after CI on `main`/`staging`, `claude-qa.yml` posts the
same senior-QA review as a commit comment (needs the `ANTHROPIC_API_KEY` repo secret).

## Product-owner review (advisory)

After a user-facing change passes senior-qa, or when the user asks for a product review, run the `senior-po` agent
(`.claude/agents/senior-po.md`). It returns numbered suggestions (PO-1, PO-2, …) with priority and effort; it never
blocks shipping.

1. Show the user the list and let them pick (a multi-select question, or "take PO-2, PO-5").
2. Build only what they took; each taken item is a normal change and goes through senior-qa.
3. Record every decision in `docs/product-decisions.md` (backend repo): taken, declined (with the user's reason) or
   later. The agent reads that log and does not re-suggest declined items.

On GitHub, `claude-po.yml` runs the same review on demand (Actions → Product owner review → Run workflow).

## Deploy

On the VM, as the normal user (not sudo: root cannot pull the UI repo):
`bash /opt/trade/trade-analysis-platform/deploy/gcp/03-deploy.sh`. Prod deploys need the user's go for that change.
