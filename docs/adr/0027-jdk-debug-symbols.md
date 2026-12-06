# 0027. JDK debug symbols on request, beside the JDK

Status: accepted

## Context

JDK builds strip their native libraries. gdb, lldb, perf and async-profiler then show the JDK's own frames
(`libjvm.so`, `libjava.so`) as addresses or as the nearest exported symbol. Several vendors publish the stripped
debug information as a separate archive, but the Foojay Disco API, through which jpm finds JDKs, does not list
those archives. The archives are large: Temurin 21's is several times the size of the JDK.

What vendors publish, checked in December 2026:

| Vendor | Archive beside the JDK download | Checksum |
|---|---|---|
| Temurin, Semeru | `-jdk_` becomes `-debugimage_` | `.sha256.txt` |
| SapMachine | `_bin.tar.gz`/`_bin.zip` becomes `_bin-symbols.tar.gz` | `_bin-symbols.sha256.txt` |
| Microsoft | `microsoft-jdk-` becomes `microsoft-jdk-debugsymbols-` | `.sha256sum.txt` |
| Corretto (Linux, macOS) | `amazon-corretto-` becomes `amazon-corretto-debugsymbols-` | none as a file |
| JetBrains Runtime | `_diz` before the extension | `.checksum` (SHA-512) |

Zulu, Liberica, GraalVM, Oracle, Dragonwell, Kona and Mandrel publish none.

## Decision

- Debug symbols are opt-in: `jvm install <java> --debug-symbols` (and `jpm java install`). Without the flag nothing
  changes. On a JDK jpm already installed, the flag adds only the symbols.
- jpm derives the archive's address from the JDK's download address, kept in the JDK's `.jpm-jdk` file, by the
  vendor's naming above, and asks with a HEAD request whether it exists. Where the vendor publishes none, or none for
  that build, jpm says so in one line and the JDK stays installed: missing symbols are not an error. JDKs another
  tool installed get none.
- The checksum is verified like the JDK's; a mismatch is an error and the JDK is left as it was. Corretto publishes
  its checksums only on its release pages, so its symbols are not verified, as its JDKs are not.
- The archive's files go next to the libraries they describe, in the same folders of the JDK's home
  (`lib/server/libjvm.debuginfo` beside `libjvm.so`; `.dSYM` bundles on macOS; `.pdb` on Windows), which is where
  the binaries' debug links point and where debuggers look. Zipped symbols (`.diz`, from Corretto and the JetBrains
  Runtime) are unpacked, since debuggers do not read them.
- `.jpm-jdk` gets a `debug-symbols <url>` line, and `jvm list` tags such JDKs `debug-symbols`.
