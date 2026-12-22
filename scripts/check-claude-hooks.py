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
project = ""  # the repository the hook protects


def check(blocked, command, cwd):
    """command: a shell line, or the input of T3 Code's merge tool."""
    global failed
    event = json.dumps({"tool_name": "Bash", "tool_input": {"command": command}, "cwd": cwd} if isinstance(command, str)
                       else {"tool_name": "mcp__t3-code__pull_request_merge", "tool_input": command, "cwd": cwd})
    result = subprocess.run([sys.executable, HOOK], input=event, capture_output=True, text=True,
                            env=dict(os.environ, CLAUDE_PROJECT_DIR=project))
    if result.returncode != (2 if blocked else 0):
        failed += 1
        print(f"FAIL (exit {result.returncode}, expected {'blocked' if blocked else 'allowed'}): {command}\n{result.stderr}")


with tempfile.TemporaryDirectory() as tmp:
    shared, linked, clean, other = (os.path.join(tmp, n) for n in ("shared", "linked", "clean", "other"))
    config = ["-c", "user.name=t", "-c", "user.email=" + MAIL, "-c", "core.hooksPath=/dev/null"]
    for repo in (shared, clean, other):
        subprocess.run(["git", "init", "-q", repo], check=True)
        for name, text in (("f", "a"), ("g", "a"), (".gitignore", "work/\n")):
            with open(os.path.join(repo, name), "w") as f:
                f.write(text)
        subprocess.run(["git", "-C", repo, "add", "."], check=True)
        subprocess.run(["git", "-C", repo, *config, "commit", "-qm", "a"], check=True)
    subprocess.run(["git", "-C", shared, "worktree", "add", "-q", linked, "-b", "topic"], check=True)
    with open(os.path.join(shared, "g"), "w") as f:
        f.write("stashed")
    subprocess.run(["git", "-C", shared, *config, "stash", "-q"], check=True)
    for folder in (shared, linked, other):
        with open(os.path.join(folder, "f"), "w") as f:
            f.write("b")
    with open(os.path.join(shared, "untracked"), "w") as f:
        f.write("b")
    os.mkdir(os.path.join(clean, "work"))
    with open(os.path.join(clean, "work", "x"), "w") as f:
        f.write("b")

    project = linked  # a session in a worktree protects the main checkout too
    good = f"gh pr merge 7 --squash --author-email {MAIL}"
    for command in ("gh pr merge 7 --squash", "gh pr merge 7", "cd x && gh pr merge 7 --squash --delete-branch",
                    good + " --auto", f"gh pr merge 7 --merge --author-email {MAIL}", "GH_TOKEN=x gh pr merge 7 --merge",
                    "gh pr -R o/r merge 7 --squash", "gh -R o/r pr merge 7 --squash",
                    "# merge it now that it's green\ngh pr merge 7 --squash", "for n in 1 2; do gh pr merge $n --squash; done",
                    "timeout 60 gh pr merge 7 --squash", "echo 'unclosed' && gh pr merge 7 -s; echo \"it's",
                    "pkill -f dev.apksim.Main", "sudo pkill -f dev.apksim", "sleep 1; killall java",
                    "kill $(pgrep -f dev.apksim.Main)", "kill \"$(pgrep -f dev.apksim.Main)\"", "pkill -f 'java.*apksim'",
                    "pkill -f 'apksim.*headless'", "pkill -f './apksim --headless'", "pgrep -f dev.apksim.Main | xargs kill",
                    "git reset --hard origin/main", "git -C . reset --hard", "git reset --merge", "git stash",
                    "git stash  # don't lose it", "git stash -u && ls", "git clean -fd", "git checkout -- .",
                    "git checkout .", "git checkout -- f", "git checkout HEAD -- f", "git restore f", "git checkout -- f > /dev/null",
                    "git restore . 2> /tmp/e", "git clean -fd > /dev/null 2>&1", "git clean -fd -e keep.txt", "git stash &>/dev/null",
                    "git restore .",
                    "git switch -f main", "if true; then git reset --hard; fi", "{ git stash; }",
                    "git filter-repo --path x", "git stash drop"):
        check(True, command, shared)
    check(True, f"cd {shared} && git reset --hard", linked)
    check(True, f"git -C {shared} stash", linked)
    check(True, "git stash clear", linked)
    for given in ({"method": "squash"}, {"method": "rebase", "auto": True}, {"merge_method": "merge"}, {}):
        check(True, given, shared)

    for command in (good, f"gh pr merge 7 --squash --author-email={MAIL}", f"gh pr merge 7 --squash 2>&1 --author-email {MAIL}",
                    "gh pr merge 7 --rebase", "gh pr merge 7 -dr", f"gh pr merge 7 -sdA {MAIL}",
                    "kill 1 && pgrep -fl dev.apksim.Main", "git status > /dev/null; git clean -fd -e untracked", "gh pr merge 7 --disable-auto", "gh pr view 7",
                    "pkill -f my-server", "pkill -f $HOME/apksim/work/mock-server.py", "pgrep -f dev.apksim.Main",
                    "git status  # (git stash would be wrong)", "git stash list", "git clean -nd", "git restore --staged .",
                    "git checkout -- g", "git checkout topic", "git checkout -b f", "git reset HEAD f",
                    "git commit -m 'never gh pr merge 7 --squash or git reset --hard'",
                    "gh pr create --body-file - <<'EOF'\ngh pr merge 7 --squash\ngit reset --hard\nEOF",
                    "echo 'unclosed", "grep -rn 'pkill -f dev.apksim.Main' docs", f"git -C {other} reset --hard"):
        check(False, command, shared)
    for command in ("git reset --hard", "git stash", "git clean -fdx", "git checkout -- f"):
        check(False, command, linked)
    check(False, f"cd {linked} && git reset --hard", shared)
    check(False, {"method": "rebase"}, shared)

    project = clean
    check(False, "git reset --hard", clean)
    check(False, "git clean -fd", clean)
    check(True, "git clean -fdx", clean)  # the ignored work/ folder
    check(False, "git clean -fdx -e work", clean)
    check(True, "git stash -a", clean)
    check(False, "git stash -u", clean)
    with open(os.path.join(clean, "new"), "w") as f:
        f.write("b")
    check(True, "git stash -u", clean)
    check(False, "git stash", clean)
    check(False, "git stash clear", clean)

if failed:
    sys.exit(f"{failed} failed")
print("guard-command.py: ok")
