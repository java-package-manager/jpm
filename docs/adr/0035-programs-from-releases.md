# 0035. Extensions in any language run programs from their releases

Status: accepted

## Context

jpm downloads an extension's binaries from its GitHub release (0028), but only for `java:<class>` runs of a
`"native": true` extension: the binary is a faster form of a class jpm can also build and run on the JVM. An extension
written in Rust, Go or anything else that compiles to a program had to commit its binaries for every platform to its
repository, where `"run": ["bin/tool-{os}-{arch}"]` finds them, or ask its users to install the program on `PATH`.
Its author already attaches the same binaries to the release.

## Decision

- **`"run": ["release:<asset>", ...]`** runs a file of the extension's release. `{os}` and `{arch}` are replaced as in
  a path, and `.exe` is added on Windows unless the name ends in it: `release:tool-{os}-{arch}` is `tool-linux-x64` or
  `tool-windows-arm64.exe`. It works wherever a `"run"` does: commands, checks, `after`, `resolve` and `lsp`.
- **Release, checksums and cache are those of 0028**: the release of the locked tag of a `github:` extension, the
  asset's line in `SHA256SUMS`, and `~/.jpm/native/<id>/<commit>/release-<sha>-<os>-<arch>/<asset>`.
- **The asset is the program itself**, not an archive.
- **Downloaded on install, and on a call when it is missing.** `jpm install`, `add` and `update` download every
  program the extension names. A cleaned cache, a new checkout with a lockfile, and `jpm x` download on the call.
- **Nothing takes its place.** There is no source jpm could build. An install warns when a program cannot be had (no
  release, no `SHA256SUMS`, no asset for the platform, no network) and goes on, since a project may be opened on a
  platform one of its extensions does not support; a call that needs the program fails and says why. A program that
  does not match its checksum fails both, and is deleted.
- **`JPM_NATIVE_EXTENSIONS=0` does not apply**: it chooses the JVM over a binary, and here is no JVM.
  `JPM_EXTENSION_BINARIES=0` does: it says that no downloaded binary may run, so such a call fails and names it.

## Why

- The manifest names the asset, so an author keeps the names their release has, and jpm asks no release for anything
  the manifest does not mention.
- Rejected:
  - Looking in the release when a path such as `bin/tool-{os}-{arch}` is not a file of the extension: a typo would
    become a request, and a reader of the manifest could not tell where the program comes from.
  - Taking a program without `SHA256SUMS`: jpm runs nothing it downloaded unchecked.
  - Unpacking `.tar.gz` and `.zip` assets: it needs a second name, for the file inside, and an author can attach the
    program itself.
  - A URL in the manifest: it would not be tied to the locked tag.
