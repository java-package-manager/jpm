# Architecture decision records

Why jpm's code is the way it is, where that is not obvious from the code. jpm's sources have no comments
(see [0001](0001-decisions-live-in-adrs.md)): what a comment would explain goes here, or into Javadoc for
API types.

| ADR | Decision |
|---|---|
| [0001](0001-decisions-live-in-adrs.md) | Decisions live in ADRs, not in code comments |
| [0002](0002-cross-compiling-with-release.md) | `--release` only when cross-compiling |
| [0003](0003-incremental-builds.md) | Incremental builds and stable outputs |
| [0004](0004-dependency-scopes.md) | Dependency scopes and what they pass on |
| [0005](0005-maven-repositories.md) | Reading Maven repositories |
| [0006](0006-version-syntax.md) | One version order, three range syntaxes |
| [0007](0007-git-dependencies.md) | Git dependencies |
| [0008](0008-patching-dependencies.md) | Patching dependencies |
| [0009](0009-bundles-and-modules.md) | Bundles, relocation and Java modules |
| [0010](0010-shims-and-toolchains.md) | JDK shims, toolchains and self-upgrade |
| [0011](0011-importing-maven-and-gradle.md) | Importing Maven and Gradle builds |
| [0012](0012-network.md) | Network: certificates, proxies, retries |
| [0013](0013-scripts-and-extensions.md) | Scripts, hooks and extensions |
| [0014](0014-editing-jsonc-in-place.md) | Editing `project.jsonc` in place |
| [0015](0015-running-tests.md) | Running tests |
| [0016](0016-licenses.md) | Licenses |
| [0017](0017-checksums.md) | Checksums |
| [0018](0018-minimum-release-age.md) | Minimum release age |
| [0019](0019-signatures.md) | Signatures |
| [0020](0020-pinned-jpm-version.md) | A pinned jpm version per project |
| [0021](0021-console-output.md) | Console output |
| [0022](0022-reproducible-builds.md) | Reproducible builds |
| [0023](0023-extension-manifest.md) | Extensions declare what they run |
| [0024](0024-native-extensions.md) | Extensions built natively on install |
| [0025](0025-short-options.md) | Short options |
| [0026](0026-extension-settings.md) | Extensions declare their settings file and its schema |
| [0027](0027-jdk-debug-symbols.md) | JDK debug symbols on request, beside the JDK |
| [0028](0028-extension-binaries-from-releases.md) | Native binaries of extensions from their GitHub releases |
| [0029](0029-dev-versions-per-module.md) | Versions of dev dependencies per workspace module |
| [0030](0030-jpm-x.md) | `jpm x` runs extensions a project does not declare |
| [0031](0031-build-locks.md) | One jpm at a time writes a build folder |
| [0032](0032-kotlin-targets.md) | How Kotlin targets are built and tested |
| [0033](0033-publishing-kotlin-libraries.md) | What a Kotlin Multiplatform library is published as |
| [0034](0034-eclipse-files.md) | How editors with Eclipse's Java language server know a project |
| [0035](0035-programs-from-releases.md) | Extensions in any language run programs from their releases |
| [0036](0036-bindings-to-c.md) | Bindings to C from the module's own `.def` files |
| [0037](0037-one-folder-for-extension-caches.md) | One folder for the caches of all extensions |

New ADRs take the next number. An ADR that is replaced stays, with its status set to "replaced by NNNN".
