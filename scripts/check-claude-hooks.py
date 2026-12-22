#!/usr/bin/env python3
"""Checks .claude/hooks/guard-command.py: which commands it refuses, in a throwaway repository with a linked worktree."""
import json
import os
import subprocess
import sys
import tempfile

HOOK = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), ".claude", "hooks", "guard-command.py")
MAIL = "1+someone@users.noreply.github.com"
failed = 0


def check(blocked, command, cwd):
    """command: a shell line, or the input of T3 Code's merge tool."""
    global failed
    event = json.dumps({"tool_name": "Bash", "tool_input": {"command": command}, "cwd": cwd} if isinstance(command, str)
                       else {"tool_name": "mcp__t3-code__pull_request_merge", "tool_input": command, "cwd": cwd})
    result = subprocess.run([sys.executable, HOOK], input=event, capture_output=True, text=True)
    if result.returncode != (2 if blocked else 0):
        failed += 1
        print(f"FAIL (exit {result.returncode}, expected {'blocked' if blocked else 'allowed'}): {command}\n{result.stderr}")


with tempfile.TemporaryDirectory() as tmp:
    shared, linked, clean = (os.path.join(tmp, n) for n in ("shared", "linked", "clean"))
    config = ["-c", "user.name=t", "-c", "user.email=" + MAIL, "-c", "core.hooksPath=/dev/null"]
    for repo in (shared, clean):
        subprocess.run(["git", "init", "-q", repo], check=True)
        with open(os.path.join(repo, "f"), "w") as f:
            f.write("a")
        subprocess.run(["git", "-C", repo, "add", "f"], check=True)
        subprocess.run(["git", "-C", repo, *config, "commit", "-qm", "a"], check=True)
    subprocess.run(["git", "-C", shared, "worktree", "add", "-q", linked, "-b", "topic"], check=True)
    for folder in (shared, linked):
        with open(os.path.join(folder, "f"), "w") as f:
            f.write("b")

    for command in ("gh pr merge 7 --squash", "gh pr merge 7", "cd x && gh pr merge 7 --squash --delete-branch",
                    f"gh pr merge 7 --squash --auto --author-email {MAIL}", "GH_TOKEN=x gh pr merge 7 --merge",
                    "pkill -f dev.apksim.Main", "sleep 1; killall java", "git reset --hard origin/main",
                    "git -C . reset --hard", "git stash", "git stash -u && ls", "git clean -fd", "git checkout -- .",
                    "git checkout .", "git restore .", "git switch -f main", "git filter-repo --path x"):
        check(True, command, shared)
    check(True, f"cd {shared} && git reset --hard", linked)
    check(True, f"git -C {shared} stash", linked)

    for command in (f"gh pr merge 7 --squash --author-email {MAIL}", f"gh pr merge 7 --squash --author-email={MAIL}",
                    "gh pr merge 7 --rebase", "gh pr merge 7 --disable-auto", "gh pr view 7", "pkill -f my-server",
                    "git status", "git stash list", "git clean -nd", "git restore --staged .", "git checkout -- f",
                    "git reset HEAD f", "git commit -m 'never gh pr merge 7 --squash or git reset --hard'",
                    "gh pr create --body-file - <<'EOF'\ngh pr merge 7 --squash\ngit reset --hard\nEOF",
                    "echo 'unclosed", "grep -rn 'pkill -f dev.apksim.Main' docs"):
        check(False, command, shared)
    check(True, {"method": "squash"}, shared)
    check(True, {"method": "rebase", "auto": True}, shared)
    check(True, {}, shared)
    check(False, {"method": "rebase"}, shared)
    for command in ("git reset --hard", "git stash", "git clean -fd"):
        check(False, command, linked)
    check(False, "git reset --hard", clean)
    check(False, f"cd {linked} && git reset --hard", shared)

if failed:
    sys.exit(f"{failed} failed")
print("guard-command.py: ok")
