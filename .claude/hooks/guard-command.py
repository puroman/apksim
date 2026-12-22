#!/usr/bin/env python3
"""PreToolUse hook: refuses the few shell commands that broke something here before and cannot be taken back.

- `gh pr merge` that lets GitHub pick a squash's author email (it takes the account's, which is not the noreply one),
  or that hands the merge to GitHub's auto-merge, which does the same. MCP merge tools cannot set the email at all.
- `pkill`/`killall` aimed at apksim's JVMs: the owner's own instance and the standbys match too.
- git commands that throw away uncommitted work in this repository's main checkout, which several sessions share.
  Linked worktrees are a session's own and are left alone, except for the stash list, which they all share.

The rules and their reasons are in AGENTS.md. It reads the command's text, so it catches a slip, not somebody working
around it (`sh -c '...'`, a script). Exit 2 blocks the call and shows Claude the message; scripts/check-claude-hooks.py
tests it.
"""
import json
import os
import re
import subprocess
import sys

MERGE = "gh pr merge N --squash --author-email 7216340+aglose@users.noreply.github.com"
# Words that can stand before a command without being one.
PREFIXES = {"do", "then", "else", "elif", "if", "while", "until", "{", "!", "time", "env", "nohup", "sudo", "command", "exec"}


def segments(command):
    """The simple commands of a shell text as word lists, without heredoc bodies, comments and redirections."""
    command = re.sub(r"<<-?\s*(['\"]?)(\w+)\1([^\n]*)\n.*?^\s*\2\s*$", r"\3", command, flags=re.S | re.M)
    out, words, word, quote, target, i = [], [], None, None, False, 0

    def end_word():
        nonlocal word, target
        if word is not None:
            if not target:
                words.append(word)
            word, target = None, False

    while i < len(command):
        c = command[i]
        if quote:
            if c == quote:
                quote = None
            elif c == "\\" and quote == '"' and i + 1 < len(command):
                i += 1
                word += command[i]
            else:
                word += c
        elif c in "'\"":
            quote, word = c, word or ""
        elif c == "\\" and i + 1 < len(command):
            i += 1
            if command[i] != "\n":
                word = (word or "") + command[i]
        elif c == "#" and word is None:
            end = command.find("\n", i)
            i = len(command) if end < 0 else end
            continue
        elif c in "<>" or command.startswith("&>", i):
            if word is not None and word.isdigit():
                word = None  # the 2 of 2>
            end_word()
            while i + 1 < len(command) and command[i + 1] in "<>&|":
                i += 1
            target = True
        elif c in ";|()`&\n":
            end_word()
            out.append(words)
            words, target = [], False
        elif c.isspace():
            end_word()
        else:
            word = (word or "") + c
        i += 1
    end_word()
    out.append(words)
    for words in out:
        while words:
            if words[0] == "timeout":
                words = words[1:]
                while words and (words[0].startswith("-") or re.match(r"^[\d.]+[smhd]?$", words[0])):
                    words = words[1:]
            elif words[0] in PREFIXES or re.match(r"^\w+=", words[0]):
                words = words[1:]
            else:
                yield words
                break


def git(folder, *args, failed=""):
    result = subprocess.run(["git", "-C", folder, *args], capture_output=True, text=True, timeout=10)
    return result.stdout if result.returncode == 0 else failed


def git_dirs(folder):
    """The checkout's own git directory and the one all of the repository's checkouts share."""
    dirs = git(folder, "rev-parse", "--path-format=absolute", "--git-dir", "--git-common-dir").split("\n")
    return (os.path.realpath(dirs[0]), os.path.realpath(dirs[1])) if len(dirs) > 1 else (None, None)


def loses_work(args, folder):
    """Whether these git arguments throw away work another session may own."""
    verb, rest = args[0], args[1:]
    if verb not in ("reset", "clean", "stash", "checkout", "switch", "restore", "filter-repo", "filter-branch"):
        return False
    own, common = git_dirs(folder)
    project = git_dirs(os.environ.get("CLAUDE_PROJECT_DIR") or os.path.dirname(os.path.abspath(__file__)))[1]
    if not common or common != project:
        return False  # another repository
    if verb == "stash" and rest[:1] in (["drop"], ["clear"]):
        return bool(git(folder, "stash", "list").strip())
    if verb in ("filter-repo", "filter-branch"):
        return True
    if own != common:
        return False  # a linked worktree

    def edited(*paths, untracked="no"):  # a question git cannot answer counts as yes
        return bool(git(folder, "status", "--porcelain", "--untracked-files=" + untracked, "--", *paths, failed="?").strip())

    paths = [a for a in rest if not a.startswith("-")]
    if verb == "reset":
        return ("--hard" in rest or "--merge" in rest) and edited()
    if verb == "clean":
        if "--dry-run" in rest or any(re.match(r"^-[a-df-zA-Z]*n", a) for a in rest):
            return False
        ask = [a for a in rest if a not in ("--force", "--interactive", "--quiet")]
        ask = [re.sub(r"[fiq]", "", a) if re.match(r"^-[dfiqxX]+$", a) else a for a in ask]
        return bool(git(folder, "clean", "-n", *[a for a in ask if a != "-"], failed="?").strip())
    if verb == "stash":
        if rest[:1] in (["list"], ["show"], ["apply"], ["create"]):
            return False
        short = "".join(a[1:] for a in rest if re.match(r"^-[a-zA-Z]+$", a))
        if "a" in short or "--all" in rest:
            return True  # takes the ignored work/ folder away too
        return edited(untracked="normal" if "u" in short or "--include-untracked" in rest else "no")
    if verb == "switch" or verb == "checkout" and ("-f" in rest or "--force" in rest):
        return any(a in ("-f", "--force", "--discard-changes") for a in rest) and edited()
    if verb == "checkout":
        return not {"-b", "-B", "--orphan"} & set(rest) and bool(paths) and edited(*paths)
    staged_only = ("--staged" in rest or "-S" in rest) and not {"--worktree", "-W"} & set(rest)
    return not staged_only and bool(paths) and edited(*paths)


def merge_problem(args):
    """What is wrong with these `gh pr merge` arguments."""
    flags = {a.split("=")[0] for a in args}
    short = "".join(a[1:] for a in args if re.match(r"^-[a-zA-Z]+$", a))
    if flags & {"--disable-auto", "--help"}:
        return None
    if "--auto" in flags:
        return "GitHub's auto-merge squashes with the account's own email. Wait for the checks, then: " + MERGE
    if "--rebase" in flags or "r" in short:
        return None
    if ("--squash" in flags or "s" in short) and ("--author-email" in flags or "A" in short):
        return None
    return ("without --author-email the squash takes the account's own email into public history. Use: " + MERGE +
            " (an outside contributor's PR: the email their commits carry), or --rebase.")


def problem(command, folder):
    if not re.search(r"\b(git|gh|pkill|killall|pgrep)\b", command):
        return None
    commands = list(segments(command))
    # pgrep only counts when its answer goes to kill.
    feeds = re.search(r"kill\b[^;&|\n]*(\$\(|`)\s*pgrep\b|\bpgrep\b[^;&\n]*\|[^;&|\n]*\bxargs\b[^;&|\n]*\bkill\b", command)
    for words in commands:
        name = os.path.basename(words[0])
        if name == "cd" and len(words) > 1:
            folder = os.path.join(folder, os.path.expanduser(words[1]))
        elif name == "gh":
            args, i = [], 1
            while i < len(words):
                if words[i] in ("-R", "--repo"):
                    i += 1
                else:
                    args.append(words[i])
                i += 1
            if args[:2] == ["pr", "merge"]:
                reason = merge_problem(args[2:])
                if reason:
                    return reason
        elif name in ("pkill", "killall") or feeds and name in ("pgrep", "kill"):
            if any(re.search(r"dev\W*apksim|java\b.*apksim|apksim(\W+(Main|jar)|\.\*| --)|(^|/)(apksim|java)$|pgrep.*apksim",
                             w, re.I) for w in words[1:]):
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
            if args and loses_work(args, where):
                return ("this would throw away work that may be another session's: the main checkout and the stash list "
                        "are shared. Work in a worktree (git worktree add DIR -b topic origin/main), or ask the user.")
    return None


try:
    event = json.load(sys.stdin)
    given = event.get("tool_input") or {}
    if str(event.get("tool_name") or "").startswith("mcp__"):
        method = given.get("method") or given.get("merge_method")
        reason = None if method == "rebase" and not given.get("auto") else (
            "this tool cannot set a squash's author email, so GitHub takes the account's own into public history. Use: " +
            MERGE + ", or method rebase without auto.")
    else:
        reason = problem(given.get("command") or "", event.get("cwd") or os.getcwd())
except (ValueError, OSError, subprocess.SubprocessError):
    sys.exit(0)  # nothing this can read: the rules in AGENTS.md still stand
if reason:
    print("Blocked by .claude/hooks/guard-command.py: " + reason, file=sys.stderr)
    sys.exit(2)
