#!/usr/bin/env python3
"""PostToolUse hook: after `gh pr create` or T3 Code's pull_request_create, remind the session to run pr-reviewer.

Hooks cannot start a subagent themselves, so this adds context to the conversation instead (AGENTS.md, "Git and pull
requests": every PR gets a review by the pr-reviewer agent, on Sonnet 5.6).
"""
import json
import re
import sys

try:
    event = json.load(sys.stdin)
except ValueError:
    sys.exit(0)

other_tool = str(event.get("tool_name") or "").endswith("__pull_request_create")
command = (event.get("tool_input") or {}).get("command") or ""
# gh pr create as a command of its own (start of the line or after ; & | ( ), not words in an echo or a --body.
if not other_tool and not re.search(r"(?:^|[;&|(]|&&|\|\|)\s*gh\s+pr\s+create\b", command, re.M):
    sys.exit(0)

# gh pr create prints the new PR's URL on a stdout line by itself; other output that names a PR does not count.
response = event.get("tool_response")
stdout = response.get("stdout") if isinstance(response, dict) else response
if other_tool:  # its answer is JSON about that one pull request
    urls = sorted(set(re.findall(r"https://github\.com/[\w.-]+/[\w.-]+/pull/\d+", json.dumps(response))))[:1]
else:
    urls = sorted(set(re.findall(r"^\s*(https://github\.com/[\w.-]+/[\w.-]+/pull/\d+)\s*$", str(stdout or ""), re.M)))
if not urls:
    sys.exit(0)  # the create failed or printed no PR: nothing to review

print(json.dumps({
    "hookSpecificOutput": {
        "hookEventName": "PostToolUse",
        "additionalContext": (
            "A pull request was just created: " + ", ".join(urls) + ". Per AGENTS.md (\"Git and pull requests\"), "
            "start the `pr-reviewer` agent (Agent tool, subagent_type \"pr-reviewer\", which runs on Sonnet 5.6) on it "
            "now, giving it the PR number and this worktree's path. When it reports, check its findings against the "
            "code, fix those that hold up on the PR's branch and push, and tell the user what it found and what was fixed or left (with reasons)."
        ),
    }
}))
