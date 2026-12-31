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
- A mirror is fetched again when the last fetch, by any run, is over 10 minutes old (`jpm-fetched` in the mirror says when
  and from which URL), or when what is looked for is not in it. `jpm update` always fetches. Cloning and fetching print
  no line of their own, as downloads from Maven repositories print none: the progress line names the repository
  (`GitRepo`). The repositories a lock names that are not cloned yet are cloned at the same time (`Install`).
- A spec is an exact tag name, else a branch name: `main` is `#main` when there is no tag `main`.
- A commit that carries a version tag for the module is that version. Other commits are
  `<version>+<commit>`.
- A pin in the project's own manifest wins; otherwise the highest pinned version does.
- `@<commit>` ties a module to the commit of a sibling from the same repository. It decides only when
  nothing else asks for the module; otherwise the sibling follows the other requests (`Resolver`).
- A Git package's manifests come from the repository, or from importing its Maven or Gradle build. Its
  compile classpath comes from this project's graph, so its versions agree with ours (`GitModule`,
  `Builder`).
- Its `dev` dependencies are only for building it, so `project.lock` does not have them. Their versions are
  resolved once per commit, repositories and JDK, and kept in `~/.jpm/builds/<package>/dev-<key>.jsonc`. Without
  that, every jpm process would resolve them again, and an open range in a repository without a `project.lock` (as in
  an imported Gradle or Maven build) would ask every repository for its versions and could rebuild the dependency when
  a new one is published. They are resolved again when a kept version cannot be downloaded any more;
  `jpm cache clean builds` forgets them.
- The `dev` dependencies of all Git dependencies that are built for the first time are resolved and downloaded at the
  same time, while the project's modules compile (`ToolsAhead`). What fails there is tried again, and reported, when the
  dependency is built. One with a Git dependency among its `dev` dependencies waits for its turn: that can add
  repositories, and their order decides which one serves a file.
- They are searched for in the project's order of repositories, not first in those the Git dependency itself names,
  although that would save many requests: repositories can serve different files for the same version (`VaultAPI` 1.7
  does), and two Git dependencies with different orders would leave it to chance which of them the shared cache gets.
- `project.lock` can name a repository that only a Git dependency's manifest adds. It is asked first for its package as
  soon as that manifest is read (`MavenRepo.prefer`).
