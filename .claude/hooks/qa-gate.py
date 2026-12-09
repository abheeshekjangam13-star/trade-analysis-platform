#!/usr/bin/env python3
"""
PreToolUse hook (Bash): blocks `git push` and the prod/staging deploy until the senior-qa agent has passed what is
being shipped (see qa-mark.sh). A commit passes when it was marked, or when its tree equals a marked commit's tree (a
fast-forward or squash of passed work). A merge with new content needs its own QA run.

Override on purpose with a leading `QA_SKIP=1 ` on the command. Exit 2 = blocked (stderr goes back to Claude).
"""
import json, os, re, shlex, subprocess, sys

GIT_GLOBAL_WITH_ARG = {"-C", "-c", "--git-dir", "--work-tree", "--namespace", "--exec-path"}
PUSH_OPTS_WITH_ARG = {"-o", "--push-option", "--repo", "--receive-pack", "--exec"}
SHELLS = {"sh", "bash", "zsh"}
# Words that run the command after them: skipped (with their options) to find the real program.
PREFIXES = {"!", "{", "}", "then", "do", "else", "elif", "if", "while", "until", "time", "command", "exec", "nohup",
            "builtin", "env", "sudo", "xargs", "nice", "caffeinate", "timeout", "gtimeout"}
# Options of those words that take a value as a separate token.
PREFIX_OPTS_WITH_ARG = {"sudo": {"-u", "-g", "-h", "-p", "-C"}, "nice": {"-n"}, "xargs": {"-n", "-I", "-P", "-L", "-s", "-d", "-E"},
                        "timeout": {"-s", "-k", "--signal", "--kill-after"}, "gtimeout": {"-s", "-k"}}
# git subcommands that move HEAD or a ref: a push after one of them in the same command ships an unchecked commit.
MOVES_HEAD = {"commit", "merge", "rebase", "cherry-pick", "revert", "pull", "am", "reset", "checkout", "switch",
              "update-ref"}
SEPARATORS = set(";&|\n()")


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


def strip_heredocs(cmd):
    """Removes heredoc bodies (their text is data, not commands): from the line after <<DELIM to the DELIM line."""
    out, lines, i = [], cmd.split("\n"), 0
    while i < len(lines):
        line = lines[i]
        out.append(line)
        delims = [m.group(3) for m in re.finditer(r"<<(-?)\s*(['\"]?)([A-Za-z_][A-Za-z0-9_]*)\2", line)]
        i += 1
        for d in delims:
            while i < len(lines) and lines[i].strip() != d:
                i += 1
            if i < len(lines):
                out.append(lines[i].replace(d, "", 1))   # keep what follows the delimiter, e.g. `EOF\n)"`
                i += 1
    return "\n".join(out)


def substitutions(cmd):
    """Contents of $(...) and `...` that the shell would run: not inside single quotes."""
    found, i, n, single = [], 0, len(cmd), False
    while i < n:
        c = cmd[i]
        if c == "\\" and not single:
            i += 2; continue
        if c == "'":
            single = not single
        elif not single and cmd.startswith("$(", i):
            depth, j = 1, i + 2
            while j < n and depth:
                depth += {"(": 1, ")": -1}.get(cmd[j], 0)
                j += 1
            found.append(cmd[i + 2:j - 1]); i = j; continue
        elif not single and c == "`":
            j = cmd.find("`", i + 1)
            if j < 0:
                break
            found.append(cmd[i + 1:j]); i = j + 1; continue
        i += 1
    return found


def segments(cmd):
    """
    Splits a shell command into simple commands (token lists) on && || ; | & newlines and ( ), dropping redirections
    (2>&1, > file); None if unparseable. $(...) and backtick contents are returned as extra commands to check.
    """
    inner = substitutions(cmd)
    try:
        lex = shlex.shlex(cmd, posix=True, punctuation_chars=";&|()<>\n")
        lex.whitespace = " \t\r"
        lex.whitespace_split = True
        lex.commenters = ""
        toks = list(lex)
    except ValueError:
        return None, inner
    out, cur, skip_next = [], [], False
    for t in toks:
        if skip_next:
            skip_next = False
            continue
        if t and ("<" in t or ">" in t) and set(t) <= set("<>&|"):
            if cur and cur[-1].isdigit():
                cur.pop()                       # the fd in 2>&1
            skip_next = True                    # its target: > file, >&1
            continue
        if t and set(t) <= SEPARATORS:
            if cur:
                out.append(cur)
            cur = []
        else:
            cur.append(t)
    if cur:
        out.append(cur)
    return out, inner


def strip_env(tokens):
    """Leading VAR=value assignments, and the command with wrapper words (sudo, env, time, then, …) removed."""
    i = 0
    while i < len(tokens) and re.match(r"^[A-Za-z_][A-Za-z0-9_]*=", tokens[i]):
        i += 1
    env, rest = tokens[:i], tokens[i:]
    while rest and os.path.basename(rest[0]).lstrip("\\") in PREFIXES:
        word, rest = os.path.basename(rest[0]).lstrip("\\"), rest[1:]
        while rest and (rest[0].startswith("-") or (word == "env" and re.match(r"^[A-Za-z_][A-Za-z0-9_]*=", rest[0]))):
            takes_arg = rest[0] in PREFIX_OPTS_WITH_ARG.get(word, ())
            rest = rest[2:] if takes_arg else rest[1:]
        if word in ("timeout", "gtimeout") and rest:
            rest = rest[1:]                      # the duration
    if rest:
        rest = [rest[0].lstrip("\\")] + rest[1:]   # \git
    return env, rest


def resolve(base, d):
    d = os.path.expanduser(d)
    return os.path.normpath(d if os.path.isabs(d) else os.path.join(base, d))


def git_subcommand(argv):
    """The subcommand of a git command line, skipping global options and their values (-C dir, -c k=v, …)."""
    i = 1
    while i < len(argv) and argv[i].startswith("-"):
        i += 2 if argv[i] in GIT_GLOBAL_WITH_ARG else 1
    return argv[i] if i < len(argv) else None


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
    if "$" in d or not git(d, "rev-parse", "--git-dir"):
        block(f"can't tell which repository this push ships ({d}); push with a plain path after QA.")
    args, k = argv[i + 1:], 0
    rest = []
    while k < len(args):
        a = args[k]
        if a in ("--delete", "-d", "--help", "-h", "--dry-run", "-n"):
            return True                          # deletes, help and dry runs ship nothing
        if a in PUSH_OPTS_WITH_ARG:
            k += 2; continue
        if not a.startswith("-"):
            rest.append(a)
        k += 1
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
    remote = (prog == "ssh" or (prog == "gcloud" and "ssh" in tokens)) and "03-deploy.sh" in text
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
    cmd = strip_heredocs(cmd)
    segs, inner = segments(cmd)
    if depth < 3:
        for sub in inner:
            walk(sub, cwd, project, depth + 1)
    if segs is None:
        if re.search(r"\bgit\b.*\bpush\b|03-deploy\.sh", cmd):
            block("couldn't parse this command to check it; simplify it (one git push / deploy per command).")
        return
    d, moved = cwd, None
    for seg in segs:
        env, argv = strip_env(seg)
        if "QA_SKIP=1" in env:
            continue
        if not argv:
            continue
        prog = os.path.basename(argv[0])
        if prog in ("cd", "pushd") and len(argv) > 1:
            d = resolve(d, argv[1]); continue
        if prog == "eval" and depth < 3:
            walk(" ".join(argv[1:]), d, project, depth + 1); continue
        flag = next((k for k, a in enumerate(argv[1:], 1) if re.match(r"^-[a-z]*c[a-z]*$", a)), None)
        if prog in SHELLS and flag is not None and depth < 3:
            if flag + 1 < len(argv):
                walk(argv[flag + 1], d, project, depth + 1)
            continue
        if prog == "git":
            sub = git_subcommand(argv)
            if sub == "push" and moved:
                block(f"this command runs `git {moved}` and then pushes the new commit, which QA hasn't seen; "
                      "push in a separate command after the senior-qa agent passes it.")
            if sub in MOVES_HEAD:
                moved = sub
            check_push(argv, d); continue
        branches = deploy_branches(argv)
        if branches:
            check_deploy(branches, project)


def main():
    try:
        data = json.load(sys.stdin)
    except ValueError:
        block("hook got unreadable input; refusing to guess.")
    if not isinstance(data, dict):
        block("hook got unexpected input; refusing to guess.")
    cmd = (data.get("tool_input") or {}).get("command") or ""
    if not cmd.strip():
        return
    cwd = data.get("cwd") or os.getcwd()
    project = os.environ.get("CLAUDE_PROJECT_DIR") or git(cwd, "rev-parse", "--show-toplevel") or cwd
    walk(cmd, cwd, project)


if __name__ == "__main__":
    try:
        main()
    except SystemExit:
        raise
    except Exception as e:   # never fail open: an exit other than 0/2 would let the command run
        block(f"internal error ({type(e).__name__}: {e}); fix the hook or start the command with QA_SKIP=1.")
