#!/usr/bin/env python3
"""
PreToolUse hook (Bash): blocks `git push` and the prod/staging deploy until the senior-qa agent has passed what is
being shipped (see qa-mark.sh). A commit passes when it was marked, or when its tree equals a marked commit's tree (a
fast-forward or squash of passed work). A merge with new content needs its own QA run.

Override on purpose with a leading `QA_SKIP=1 ` on the command. Exit 2 = blocked (stderr goes back to Claude).
"""
import json, os, re, shlex, subprocess, sys

GIT_GLOBAL_WITH_ARG = {"-C", "-c", "--git-dir", "--work-tree", "--namespace", "--exec-path"}
SHELLS = {"sh", "bash", "zsh"}


def block(msg):
    print(f"QA gate: {msg}", file=sys.stderr)
    print("Run the senior-qa agent on this change; on PASS it records the commit with .claude/hooks/qa-mark.sh.", file=sys.stderr)
    print("To ship without QA on purpose, start the command with QA_SKIP=1.", file=sys.stderr)
    sys.exit(2)


def git(d, *args, timeout=10):
    r = subprocess.run(["git", "-C", d, *args], capture_output=True, text=True, timeout=timeout)
    return r.stdout.strip() if r.returncode == 0 else None


def store(d):
    common = git(d, "rev-parse", "--path-format=absolute", "--git-common-dir")
    return os.path.join(common, "qa-pass") if common else None


def passed(d, rev):
    sha = git(d, "rev-parse", "--verify", "-q", f"{rev}^{{commit}}")
    if not sha:
        return False, rev
    s = store(d)
    if not s or not os.path.isdir(s):
        return False, sha[:7]
    if os.path.isfile(os.path.join(s, sha)):
        return True, sha[:7]
    tree = git(d, "rev-parse", f"{sha}^{{tree}}")
    for name in os.listdir(s):
        try:
            with open(os.path.join(s, name)) as f:
                if f"tree {tree}" in f.read():
                    return True, sha[:7]
        except OSError:
            pass
    return False, sha[:7]


def segments(cmd):
    """Splits a shell command into simple commands (token lists) on && || ; | and newlines; None if unparseable."""
    try:
        lex = shlex.shlex(cmd, posix=True, punctuation_chars=";&|")
        lex.whitespace_split = True
        lex.commenters = ""
        toks = list(lex)
    except ValueError:
        return None
    out, cur = [], []
    for t in toks:
        if t and set(t) <= set(";&|"):
            if cur:
                out.append(cur)
            cur = []
        else:
            cur.append(t)
    if cur:
        out.append(cur)
    return out


def strip_env(tokens):
    i = 0
    while i < len(tokens) and re.match(r"^[A-Za-z_][A-Za-z0-9_]*=", tokens[i]):
        i += 1
    return tokens[:i], tokens[i:]


def resolve(base, d):
    d = os.path.expanduser(d)
    return os.path.normpath(d if os.path.isabs(d) else os.path.join(base, d))


def check_push(argv, cwd):
    """argv starts at 'git'. Returns True if it was a push (checked), False otherwise."""
    i, d = 1, cwd
    while i < len(argv) and argv[i].startswith("-"):
        if argv[i] == "-C" and i + 1 < len(argv):
            d = resolve(d, argv[i + 1]); i += 2
        elif argv[i] in GIT_GLOBAL_WITH_ARG:
            i += 2
        else:
            i += 1
    if i >= len(argv) or argv[i] != "push":
        return False
    if not git(d, "rev-parse", "--git-dir"):
        return True
    rest = [a for a in argv[i + 1:] if not a.startswith("-")]
    revs = []
    for spec in rest[1:]:   # after the remote
        src = spec.lstrip("+").split(":", 1)[0]
        if src:
            revs.append(src)
    for rev in revs or ["HEAD"]:
        ok, short = passed(d, rev)
        if not ok:
            name = os.path.basename(git(d, "rev-parse", "--show-toplevel") or d)
            block(f"{name} {rev} ({short}) has not passed QA.")
    return True


def deploy_branches(tokens):
    """Branches whose QA a deploy needs, or None if this is not a deploy."""
    text = " ".join(tokens)
    prog = os.path.basename(tokens[0]) if tokens else ""
    runs_script = (prog in SHELLS and any(t.endswith("03-deploy.sh") for t in tokens[1:])) or prog == "03-deploy.sh"
    remote = prog == "gcloud" and "ssh" in tokens and re.search(r"(bash|sh|\./)\S*\s*\S*03-deploy\.sh", text)
    if not (runs_script or remote):
        return None
    if "trade-staging" in tokens:
        return ["staging"]
    if "trade-app" in tokens:
        return ["main"]
    return ["main", "staging"]   # target unknown: both must have passed


def check_deploy(branches, project):
    parent = os.path.dirname(project)
    for repo in ("trade-analysis-platform", "trade-analysis-ui"):
        d = os.path.join(parent, repo)
        if not os.path.isdir(d):
            block(f"can't find {d} to check what the deploy ships.")
        for b in branches:
            try:
                git(d, "fetch", "-q", "origin", b, timeout=20)
            except subprocess.TimeoutExpired:
                block(f"fetching {repo} origin/{b} timed out; can't confirm it passed QA.")
            ok, short = passed(d, f"origin/{b}")
            if not ok:
                block(f"{repo} origin/{b} ({short}) has not passed QA.")


def walk(cmd, cwd, project, depth=0):
    segs = segments(cmd)
    if segs is None:
        if re.search(r"\bgit\b.*\bpush\b|03-deploy\.sh", cmd):
            block("couldn't parse this command to check it; simplify it (one git push / deploy per command).")
        return
    d = cwd
    for seg in segs:
        env, argv = strip_env(seg)
        if "QA_SKIP=1" in env:
            continue
        if not argv:
            continue
        prog = os.path.basename(argv[0])
        if prog == "cd" and len(argv) > 1:
            d = resolve(d, argv[1]); continue
        if prog in SHELLS and "-c" in argv and depth < 3:
            k = argv.index("-c")
            if k + 1 < len(argv):
                walk(argv[k + 1], d, project, depth + 1)
            continue
        if prog == "git":
            check_push(argv, d); continue
        branches = deploy_branches(argv)
        if branches:
            check_deploy(branches, project)


def main():
    try:
        data = json.load(sys.stdin)
    except ValueError:
        block("hook got unreadable input; refusing to guess.")
    cmd = (data.get("tool_input") or {}).get("command") or ""
    if not cmd.strip():
        return
    cwd = data.get("cwd") or os.getcwd()
    project = os.environ.get("CLAUDE_PROJECT_DIR") or git(cwd, "rev-parse", "--show-toplevel") or cwd
    walk(cmd, cwd, project)


if __name__ == "__main__":
    main()
