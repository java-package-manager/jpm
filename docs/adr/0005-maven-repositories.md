# 0005. Reading Maven repositories

Status: accepted

## Decision

- Maven Central is asked first. `JPM_MAVEN_CENTRAL` (or the `jpm.mavenCentral` property, for tests)
  replaces it.
- `file:` repositories are read in place: a file is copied when it is there.
- A "not found" is cached per set of repositories, so adding a repository looks again.
- The cache is shared by all projects, so a cached file is used only if one of the project's own
  repositories serves it, as Maven does with `_remote.repositories`; otherwise a project resolves on
  the machine where another project downloaded its packages and fails on a fresh one. The `.from` file
  next to it lists the repositories that serve it and, with a leading `-`, those that answered that
  they do not, so each repository is asked once, with a `HEAD` request. Offline, the cache is trusted.
  The repository a project gets a file from is the first one, in the order a download would ask them,
  that serves it, which makes `project.lock`'s `"repository"` and the `repositories` check the same on
  every machine. Listed versions (`maven-metadata.xml`) are cached per repository URL, not per position
  in the list, for the same reason.
- Listed versions are used for 24 hours, and so is the answer that a repository does not have the module: a range
  asks every repository, and most of a long list do not have it. Repositories are asked eight at a time. When none
  has the module, those that said so before are asked again, so a module just published for the first time is found.
- Commands that pick the newest version (`jpm add`, `jpm x`) take listed versions that are up to 10 minutes old, and
  snapshot metadata is reused for as long: resolving over and over otherwise runs into rate limits. `jpm update` and
  `jpm update --check` always ask, but each repository once per run (`MavenRepo.setRefreshMetadata`).
- `jpm update` and `jpm update --check` without a name ask only the server `project.lock` has a module from, with every listed
  repository on that host, as releases and snapshots are often two repositories of one server
  (`MavenRepo.askOnlyLockedServers`). Asking all of them took 861 requests for 23 modules in a project with 38
  repositories, 25 of which can answer with something new. The price: a version published only on another server is not
  noticed. `jpm update <dep>`, `--latest` and `jpm add` still ask everywhere, and so does an update when that server has no
  version that fits.
- Only a 404 means "not found". 401/403, 429 and 5xx are not proof that a file does not exist (some
  repositories answer 401/403 for files they do not have, proxies for hosts they block), so they are
  reported, never retried and never cached as missing. The next run asks that repository again, and only that one:
  what the others answered is kept for each repository, as one that refuses would otherwise make every load of a project
  ask all of them for every sources jar that nobody has (`MavenRepo`).
  A 429, a 5xx or a network error also takes that repository out for 10 minutes, for every resolution in the
  process (one command resolves the project and each extension apart): a repository behind a proxy that times
  out after 20 seconds would otherwise cost 20 seconds for every file. Long-running commands (`jpm api`,
  `jpm dev`) ask it again once the time is up.
- A repository that answered that it does not have a version's POM is asked last for the version's other files.
- The resolver goes through the graph one level at a time, and loads the POMs of a level in up to 16 threads before
  it looks at them, in the versions it would choose with what it knows by then (`Resolver.loadAhead`). That only
  fills caches: the result is the same as when one is loaded after the other, and versions it does not need are hardly
  ever asked for, which they would be if each POM's dependencies were loaded as soon as it is read.
- Snapshot repositories publish timestamped files (`lib-1.0-20250101.120000-3.jar`), named in that
  version's `maven-metadata.xml`: Maven 3 metadata lists one `<snapshotVersion>` per file, Maven 2 one
  timestamp and build number for all of them. `~/.m2` keeps the plain `-SNAPSHOT` name. A timestamped
  version asked for by name (as Gradle allows) lives in the folder of its `-SNAPSHOT` version.
- A classified jar (`g:a:classifier`) shares the POM of `g:a`.
- Dependency management: the parent's entries first, then the POM's own, then imported BOMs; the POM's
  own entries win (`Pom`).
- Gradle module metadata, when published, adds what a POM cannot say: compile-only dependencies that
  consumers compile against. Variants of other categories (documentation, platforms) are skipped, and so
  are variants for optional features (kotlin-test's JUnit support). A Kotlin Multiplatform library keeps
  its JVM classes in another module (`mockk` → `mockk-jvm`) that the POM may not depend on; jpm follows it
  like a relocation (`Resolver`, `GradleMetadata`).
