@AGENTS.md

## Claude Code notes
- Prefer `scripts/drive.py` to screenshots of the owner's screen (there is no screen-recording permission). `wshot`
  captures the real window from inside the process.
- Training and benches take 1-3 minutes and big `--instrument` suites longer: give Bash a long timeout, or run them in
  the background and wait for the notification.
- An emulator another session started may be running (`adb devices`): install only test packages there for a ground
  truth, uninstall them afterwards, and leave its apps alone.
