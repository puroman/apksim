---
paths:
  - "/apksim"
  - "scripts/**"
  - ".github/**"
  - "docker/**"
  - "docs/**"
  - "website/**"
---

# Rules for the launcher, scripts, CI and docs

docs/internals/scripts-docs-ci.md describes every script, the site and the CI legs.

- `apksim`, the launcher, uses bash builtins only up to the hand-off to a standby: each fork costs milliseconds.
  A warm launch honours only the `-D` switches listed there, read after the hand-off. Keep the young generation small
  (`-Xmn24m` for apps, `-Xmn64m` for test runs): 256 MB gave 12-50 ms pauses mid-scroll.
- A script that runs apksim code puts `work/runtime/lib/*.jar` on its class path, not `work/lib`
  (translator-and-caches.md "The runtime's libraries").
- A new launcher option gets a row in `scripts/launch-options.tsv` (`check-launch-options.py`: decide serve, beam and mcp
  for it).
- A new `docs/*.md` or `website/**/*.md` page gets a place in the site's nav or in `DOCS_HIDDEN` (`scripts/docs-site.py`
  says which). `docs/internals/` is not on the site.
- An edit to `trace-viewer.html`'s script needs `scripts/trace-viewer-check.py --update-csp`.
- A new image check goes into the `ci-smoke.sh` leg whose time it fits (`SMOKE_PARTS`).
- **Linux image:** Colima shares only the home folder with its VM, so mount folders under it (`work/...`), not
  /private/tmp. Tag images you build with a name of your own (`apksim:ci` and `apksim:latest` are shared). Use JDK 24
  there: JDK 25's AOT record mode rejects translated classes (releases-and-linux.md).
