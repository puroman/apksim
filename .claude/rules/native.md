---
paths:
  - "native/**"
  - "runtime/src/main/java/dev/apksim/ElfLoader.java"
  - "scripts/native-*"
  - "testapks/loader-fixture/**"
---

# Rules for `native/`

The reasons are in docs/internals/native.md "Rules" and media.md.

- macOS does not let a page be writable and executable at once. Do not rewrite an extracted `.so` in place: rename a new
  file over it, because its pages are mapped from the file.
- Nothing may change the process locale once the JVM runs threads (it crashed a compiler thread): check a new native
  library for `setlocale` imports (`nm -u`).
- A name in a shim's table needs its row in `scripts/native-census.tsv` (`scripts/native-census.py --update`), and only
  `host-same` rows reach the host's libraries. A variadic libc function needs a `THUNK` in `bionic.c`.
- Loader and bionic cases go into `testapks/loader-fixture` (`scripts/native-loader-check.sh`).
- After a change: `scripts/build-native.sh`. A dylib from another branch fails `train.sh` with UnsatisfiedLinkError.
