# 0007. Git dependencies

Status: accepted

## Decision

- `github:`, `gitlab:`, `codeberg:`, `bitbucket:`, `gitea:` and `sourcehut:` keys are cloned from their host, and
  `git:<host>/<path>` ones from any other. `JPM_GIT_BASE_<HOST>` (for example `JPM_GIT_BASE_GITHUB=file:///path/`)
  redirects a host, for tests and mirrors (`DepKey`). `bitbucket`, `gitea`, `sourcehut` and `git` without a `/` after them
  stay Maven groups, as they were before they became hosts.
- `git:host/a/b/c` is the module `c` of `a/b`, as with the shorthands. jpm cannot tell a deeper repository path from a
  module without asking the server, so `.git` marks where such a path ends.
- A repository has one key: a URL of a host with a shorthand becomes the shorthand (`jpm add`), and a manifest that spells
  it another way is an error. Two keys of one repository would be two packages in the graph. A login in an HTTPS URL is
  refused, since manifests are shared.
- jpm lists the branches and tags (`git ls-remote`) and fetches only the commits it needs, without their history, into
  `~/.jpm/git-commits/<repository>.git`. The tags' dates (`minimumReleaseAge`), and a commit or short hash that no branch
  or tag names directly, need the history: it is fetched without files into `<repository>.history`.
- A commit is fetched on its own only when a branch or tag leads to it. GitHub sends the commits of forks too when asked
  for them by hash, so a changed `project.lock` could else have a stranger's code built under the name of a repository one
  trusts. That is looked up in the list of commits the branches lead to: asking Git for the one commit would make it
  fetch it.
- What is not found that way (the commit of a pull request), and servers that do not send single commits, still get a full
  mirror in `~/.jpm/git`. It is a folder of its own because older versions of jpm, which a project can pin, expect the
  whole history there. Mirrors they made are used, not updated.
- The list is asked for again when it is over 10 minutes old, whichever run asked (`jpm-refs` says when and which URL),
  or when what is looked for is not in it. `jpm update` always asks. Cloning and fetching print
  no line of their own, as downloads from Maven repositories print none: the progress line names the repository
  (`GitRepo`). The commits a lock names are fetched at the same time (`Install`).
- A spec is an exact tag name, else a branch name: `main` is `#main` when there is no tag `main`.
- A commit that carries a version tag for the module is that version. Other commits are
  `<version>+<commit>`.
- A pin in the project's own manifest wins; otherwise the highest pinned version does.
- `@<commit>` ties a module to the commit of a sibling from the same repository. It decides only when
  nothing else asks for the module; otherwise the sibling follows the other requests (`Resolver`).
- A Git package's manifests come from the repository, or from importing its Maven or Gradle build. Its
  compile classpath comes from this project's graph, so its versions agree with ours (`GitModule`,
  `Builder`).
- Its `dev` dependencies are only for building it. They are resolved with the project, each Git package's in a graph of its
  own that never moves the project's versions, and locked under `"build"` in `project.lock` with version, checksum and
  repository (`BuildTools`). `jpm install` and a build with an up-to-date lock only read that: no repository is searched
  for them, and which one has a file does not depend on the order of the repositories any more. What an unchanged
  commit is built with stays as locked until `jpm update`; what nothing needs any more leaves the lock. The price is a longer
  lock: with six Git dependencies built from Gradle and Maven projects, 685 lines instead of 303.
- Repositories are preferred per version for what the lock names, as the project and a Git dependency's build can use two
  versions of a library from two repositories (`MavenRepo.prefer`).
- A lock an older jpm wrote has no `"build"`. It stays valid, and is not written just for that: the versions are resolved by
  the build, once per commit, repositories and JDK, and kept in `~/.jpm/builds/<package>/dev-<key>.jsonc`, until the next
  `jpm add`, `jpm remove` or `jpm update`.
- When one of them cannot be resolved, nothing is locked and the command fails, as a server that did not answer once would
  otherwise leave a lock that makes every later build search again.
- The `dev` dependencies of all Git dependencies that are built for the first time are resolved and downloaded at the
  same time, while the project's modules compile (`ToolsAhead`). What fails there is tried again, and reported, when the
  dependency is built. One with a Git dependency among its `dev` dependencies waits for its turn: that can add
  repositories, and their order decides which one serves a file.
- Git dependencies a module is compiled with are built up to four at a time, while the project's own modules compile, each
  by a `Builder` and thread of its own, after the Git dependencies it needs (`GitAhead`). What they print is held back until
  their turn, so the output does not depend on which is done first. One with a patch, with Kotlin or that is an extension,
  and one that needs such a one, is still built in its turn: those print, or need a JDK, on the way.
- The `dev` dependencies are searched for in the project's order of repositories, not first in those the Git dependency itself names,
  although that would save many requests: repositories can serve different files for the same version (`VaultAPI` 1.7
  does), and two Git dependencies with different orders would leave it to chance which of them the shared cache gets.
- `project.lock` can name a repository that only a Git dependency's manifest adds. It is asked first for its package as
  soon as that manifest is read (`MavenRepo.prefer`).
