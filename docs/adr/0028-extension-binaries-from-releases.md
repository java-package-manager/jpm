# 0028. Native binaries of extensions from their GitHub releases

Status: accepted

## Context

An extension with `"native": true` is built with native-image when it is installed or updated (0024). That takes a
minute or more and several GB of memory per class, on every machine and for every version, and needs a GraalVM of the
extension's Java version: jpm-format's binary needs Mandrel 21, since GraalVM Community for JDK 21 stopped at 21.0.2.
An extension's author can build the binaries once per release, on each platform, as jpm builds its own, and
attach them to the tag's GitHub release with a `SHA256SUMS`. jpm already downloads its own binary that way and checks
it (`jpm upgrade`, the pinned jpm of 0020).

## Decision

- **Only `"native": true` extensions.** The field already says that the extension's `java:<class>` runs can run
  natively and that its author takes care of native-image's metadata. jpm asks no other extension's release for
  anything, so `jpm install` makes no request for the others.
- **The release of the locked tag.** For a `github:` extension locked to a tag (`"tag"` in `project.lock`), jpm
  looks in `https://github.com/<owner>/<repo>/releases/download/<tag>/`; `JPM_RELEASE_BASE_GITHUB` replaces
  `https://github.com/`, for mirrors and tests, as `JPM_GIT_BASE_GITHUB` does for cloning. An extension locked to a
  branch or a commit, or from GitLab or Codeberg, has no release jpm looks at and is built as before.
- **Asset names follow jpm's own** (`jpm-linux-x64`): `<name>-<os>-<arch>`, with `<name>` the last part of the
  extension's id, `<os>` `linux`, `macos` or `windows` and `<arch>` `x64` or `arm64`, as `{os}` and `{arch}` in a
  `"run"`, and `.exe` on Windows. When the extension's runs name several classes, each has its own asset,
  `<name>-<class>-<os>-<arch>` with the fully qualified class. jpm-format runs one class, so its binaries are
  `jpm-format-linux-x64`, `jpm-format-macos-arm64` and so on.
- **`SHA256SUMS` decides.** jpm reads the release's `SHA256SUMS` (`sha256sum`'s format) and downloads the asset only
  when it is listed there. No `SHA256SUMS`, or no line for the asset, means no binary for this platform: the class is
  built from source as before (0024). The download is checked against that line with the same code as
  `jpm upgrade` (`dev.jpm.util.Releases`).
- **A mismatch fails.** A downloaded binary that does not match its line is deleted, never run, and nothing is built
  in its place: `jpm install` (`add`, `update`, `add -g`, `update -g`) fails and names the class and both checksums,
  with a hint to tell the author and that `JPM_EXTENSION_BINARIES=0` builds it from source. Building quietly instead
  would hide a tampered or broken release from the user and from the author.
- **Other failures fall back.** A release that cannot be reached (a network error, an HTTP status other than 404)
  leaves the class to be built from source with one warning, as a failed native build leaves it on the JVM: a
  command never fails because a binary could not be had, only because one was wrong.
- **The cache.** Downloaded binaries are kept beside the built ones in `~/.jpm/native/<id>/<commit>/`, in
  `release-<first 16 hex of the SHA-256>-<os>-<arch>/<class>`: by the locked commit and by what was checked. Once a
  binary is there for the commit, installing again does not ask the release again: a tag that is moved to another
  commit is another key, and a release's assets are not expected to change under the same tag. When both a
  downloaded and a built binary exist, a call runs the downloaded one. `jpm cache clean native` deletes both.
- **Offline**, jpm downloads nothing: a binary downloaded before is used, otherwise the class is built from source as
  before (and runs on the JVM when that cannot happen offline).
- **`JPM_EXTENSION_BINARIES=0`** builds every class from source as before: nothing is downloaded, and a call does not
  run a binary downloaded before. `JPM_NATIVE_EXTENSIONS=0` still turns both off.
- **The environment of a run.** A binary needs no jar next to it: as for a built one, a `java:<class>` run gets
  `JPM_EXTENSION_CLASSPATH` and `JPM_EXTENSION_JAVA` (0024), and now also `JPM_JAVA_HOME`, the home of the extension's
  own JDK (its `"java"`) when it is installed, else of the JDK of `JPM_EXTENSION_JAVA`. jpm-format's binary reads
  the platform's classes from that JDK's `lib/modules`; without it, it asks `jpm java home 21`. These are set on the
  JVM too, so that a class behaves the same either way. The classpath is still built from source when a call first
  needs it, so that a binary can hand work to a JVM (jpm-format's custom rules and Spotless worker).

## Why

- The extension's own release is where its author already publishes, and the tag is already what `project.lock`
  pins; a separate index of binaries, or a field in the manifest naming URLs, would be one more thing to keep in step.
- Rejected:
  - Asking GitHub's API for the release's assets: it is rate-limited without a token, and `SHA256SUMS` already lists
    every asset with what it must be.
  - Recording the binary's checksum in `project.lock`: the lock would differ by platform, and a binary is a cache of
    the locked source, as a native build is (0024), not part of what is resolved.
  - Falling back to a source build on a mismatch: it would make a tampered release look like a slow install.
  - Downloading for every extension: a request per extension on every install, for binaries that only `"native"`
    extensions can use.
