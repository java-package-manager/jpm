# 0017. Checksums

Status: accepted

## Decision

- Every file jpm downloads from a Maven repository (jars, POMs, Gradle module metadata) is checked against
  the strongest checksum the repository publishes next to it: `.sha512`, then `.sha256`, then `.sha1`
  (`MavenRepo.verified`). A file that does not match is deleted and the install fails; a repository that
  publishes none is trusted. Asking for the stronger ones first costs up to two extra requests per file,
  only when it is not cached yet, so what a repository published last is asked for first from then on.
- A checksum that the repository sends in the headers of the file's own response is used instead, and costs no request:
  `X-Checksum-SHA1` and the like from Maven Central and Artifactory, `x-goog-meta-checksum-sha1` from Google's mirror of
  Maven Central. Maven and Gradle do the same. It may be weaker than one published next to the file, which costs
  nothing: both come from the same server over the same connection, so either finds a broken download and neither
  finds a repository that lies. The lockfile's SHA-256 is what protects a project from a file that changes. Resolving
  122 packages for the first time took 1,312 requests before, and 379 with this.
- A download whose SHA-256 is the one `project.lock` pins needs no published checksum, so none is asked for: that was
  almost half of the requests of a build with a lockfile, and Maven Central limits requests per address. One that does
  not match is checked against the published checksum first, to tell a broken download from a file that changed.
- `project.lock` pins each Maven package's jar (`"sha256"`, checked on every install; see below for the other commands) and its own POM
  (`"pom"`, checked whenever resolution reads it): a locked version whose POM changed fails, `--frozen` or
  not, because the POM decides what else is resolved. Parent POMs and BOMs are checked against the
  repository's checksums when downloaded, but not pinned.
- A `-SNAPSHOT` version's files change with every build, so a lock that pins one fails once it moves on;
  `jpm update` re-pins it.
- Signatures (`.asc`) are checked only against a trusted key list: [ADR 0019](0019-signatures.md).
- Every command compares each locked jar with its checksum once, however many graphs of the project have it. The build
  tools of a Git dependency are compared before they run, and not when the dependency is built already: hashing them
  took a quarter of a build that had nothing to do.
- Between runs, the checksum of a cached jar is remembered in `~/.jpm/cache/checksums.txt` (`Checksums`) and the jar is
  read again only when it looks changed: its size, modification time, inode or change time (`ctime`) differ. Hashing 199 MB
  took 420 ms of CPU time and a third of a build with nothing to do. Programs cannot set `ctime`, so a jar that was
  changed and given its old date is found. Windows does not tell it, so there such a jar is not found.
  Whoever can write to `~/.jpm` can also change what is remembered, but they can replace jpm as well.
  `jpm install`, `--frozen` and a build that changes the lockfile read every jar.
- The jars of an `ext:` dependency are treated the same, each on its own: several dependencies of one extension mostly
  share jars. Reading them for every dependency took 15 of the 20 seconds that a project with 78 Minecraft versions
  from mc-build needed to load.
- A jar that changed less than three seconds ago is not remembered, since another change could leave the same times.
