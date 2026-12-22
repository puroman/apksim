@AGENTS.md

## Claude Code notes
- Prefer `scripts/drive.py` to screenshots of the owner's screen (there is no screen-recording permission). `wshot`
  captures the real window from inside the process.
- Where the `mcp__terminal__read_terminal` tool exists, it shows an instance the owner launched in their terminal (tab 0):
  login failures and crashes are in its log.
- Training and benches take 1-3 minutes and big `--instrument` suites longer: give Bash a long timeout, or run them in
  the background and wait for the notification.
- An emulator another session started may be running (`adb devices`): install only test packages there for a ground
  truth, uninstall them afterwards, and leave its apps alone.
