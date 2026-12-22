#!/usr/bin/env python3
"""PreToolUse hook: refuses the few shell commands that broke something here before and cannot be taken back.

- `gh pr merge` that lets GitHub pick a squash's author email (it takes the account's, which is not the noreply one),
  or that hands the merge to GitHub's auto-merge, which does the same.
- `pkill`/`killall` aimed at apksim's JVMs: the owner's own instance and the standbys match too.
- git commands that throw away uncommitted work in the main checkout, which several sessions share. Linked worktrees
  are a session's own and are left alone, and so is a clean checkout.

The rules and their reasons are in AGENTS.md. It reads the command's text, so it catches a slip, not somebody working
around it (`sh -c '...'`, a script). Exit 2 blocks the call and shows Claude the message; scripts/check-claude-hooks.py
tests it.
"""
import json
import os
import re
import shlex
import subprocess
import sys


def segments(command):
    """The simple commands of a shell line as word lists: no heredoc bodies, nothing from inside quotes."""
    command = re.sub(r"<<-?\s*(['\"]?)(\w+)\1([^\n]*)\n.*?^\s*\2\s*$", r"\3", command, flags=re.S | re.M)
    command = command.replace("\\\n", " ")
    lexer = shlex.shlex(command.replace("\n", " ; "), posix=True, punctuation_chars=";&|()")
    lexer.whitespace_split = True
    lexer.commenters = ""
    words, out = [], []
    for token in lexer:
        if token and set(token) <= set(";&|()"):
            out.append(words)
            words = []
        else:
            words.append(token)
    out.append(words)
    for words in out:
        while words and re.match(r"^\w+=", words[0]):
            words = words[1:]
        if words:
            yield words


def git(folder, *args):
    result = subprocess.run(["git", "-C", folder, *args], capture_output=True, text=True, timeout=10)
    return result.stdout if result.returncode == 0 else ""


def shared_with_edits(folder):
    """Whether folder is the main checkout (not a linked worktree) and has uncommitted edits."""
    dirs = git(folder, "rev-parse", "--path-format=absolute", "--git-dir", "--git-common-dir").split("\n")
    return len(dirs) > 1 and dirs[0] == dirs[1] and bool(git(folder, "status", "--porcelain").strip())


def discards(args):
    """Whether these git arguments throw away (or take away) other sessions' uncommitted edits."""
    verb, rest = args[0], args[1:]
    whole_tree = any(a in (".", "./", ":/", "*") for a in rest)
    if verb == "reset":
        return "--hard" in rest
    if verb == "clean":
        return not any(a == "--dry-run" or re.match(r"^-[a-zA-Z]*n", a) for a in rest)
    if verb == "stash":
        return not rest or rest[0] not in ("list", "show", "apply", "create")
    if verb == "checkout":
        return whole_tree or "-f" in rest or "--force" in rest
    if verb == "switch":
        return any(a in ("-f", "--force", "--discard-changes") for a in rest)
    if verb == "restore":
        return whole_tree and not ("--staged" in rest and "--worktree" not in rest)
    return verb in ("filter-repo", "filter-branch")


def problem(command, folder):
    for words in segments(command):
        name = os.path.basename(words[0])
        if name == "cd" and len(words) > 1:
            folder = os.path.join(folder, os.path.expanduser(words[1]))
        elif name == "gh" and words[1:3] == ["pr", "merge"]:
            flags = {w.split("=")[0] for w in words[3:]}
            if flags & {"--disable-auto", "--help"}:
                continue
            if "--auto" in flags:
                return "GitHub's auto-merge squashes with the account's own email. Wait for the checks, then merge by hand."
            if not flags & {"--rebase", "-r", "--author-email", "-A"}:
                return ("a squash without --author-email takes the account's own email into public history. Use: gh pr "
                        "merge N --squash --author-email 7216340+aglose@users.noreply.github.com (an outside "
                        "contributor's PR: the email their commits carry), or --rebase.")
        elif name in ("pkill", "killall"):
            if re.search(r"apksim|\bjava\b", " ".join(words[1:]), re.I) and "apksim-proxy-watch" not in " ".join(words):
                return ("this also matches the owner's own instance and the standbys. Quit yours with "
                        "scripts/drive.py PORT quit, standbys with ./apksim --stop-standbys.")
        elif name == "git":
            args, where = words[1:], folder
            while args and args[0].startswith("-"):
                if args[0] in ("-C", "-c", "--git-dir", "--work-tree") and len(args) > 1:
                    if args[0] == "-C":
                        where = os.path.join(where, os.path.expanduser(args[1]))
                    args = args[2:]
                else:
                    args = args[1:]
            if args and discards(args) and shared_with_edits(where):
                return ("this is the shared main checkout and it has uncommitted edits, maybe another session's. Work in "
                        "a worktree (git worktree add DIR -b topic origin/main), or ask the user.")
    return None


try:
    event = json.load(sys.stdin)
    given = event.get("tool_input") or {}
    if str(event.get("tool_name") or "").endswith("__pull_request_merge"):
        reason = None if given.get("method") == "rebase" and not given.get("auto") else (
            "this tool cannot set a squash's author email, so GitHub takes the account's own into public history. Use: gh "
            "pr merge N --squash --author-email 7216340+aglose@users.noreply.github.com, or method rebase without auto.")
    else:
        reason = problem(given.get("command") or "", event.get("cwd") or os.getcwd())
except (ValueError, OSError, subprocess.SubprocessError):
    sys.exit(0)  # not a command this can read: the rules in AGENTS.md still stand
if reason:
    print("Blocked by .claude/hooks/guard-command.py: " + reason, file=sys.stderr)
    sys.exit(2)
