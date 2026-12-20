# Workspaces

A workspace is a root `project.jsonc` with `"workspace": ["api", "impl"]`, the folders of its modules, each with
a `project.jsonc` of its own. Modules depend on each
other with `"workspace:impl": "*"`, share one version (lockstep) and one lockfile. Modules inherit
`java`, `target`, `group`, `license`, `url`, `layout`, `kotlin`, `groovy` and `scala` from the root unless they set them, the
root's `javacArgs`, `nativeArgs` and `testJvmArgs` come before their own, and the root's `exclude` and `relocate` add to theirs (a module's relocation of a package wins). A module's `repositories` add to the root's, and the whole workspace
resolves from all of them (it shares one lockfile). Outside projects can
depend only on `public` modules; an `internal` module pulled in by a public one goes on the runtime
classpath but never the compile classpath, and always comes from the same commit as the module that
pulls it in. Prefixed tags (`api/v1.2.0`) version a module on its own. A module with `"isolated": true` is
resolved in a graph of its own (its own section of `project.lock`), so its dependencies never change
the versions the other modules get: for linters, formatters and code generators. Nothing can depend
on an isolated module, and it cannot depend on workspace modules.

Modules share one version of each package, with one exception: a `dev` dependency that is not `"api"` and that
no module ships. When two modules ask for versions of it that no one version satisfies (say one compiles against
`FancyHolograms` 2 and the other against 3, and the server provides whichever is installed), each of those modules
resolves that dependency on its own, in its own section of `"dev"` in `project.lock`, and compiles and tests against
its own version; everything else stays shared. `jpm why` and `jpm info` show the version of each module. When a
module ships the package (a `runtime` dependency), every module compiles against the version that runs, and the
conflict is an error.

## Commands across a workspace

`jpm build` and `jpm test` at the root work on every module (inside a
module, on that one); `jpm run -r <script>` runs a script in every module that has it, in build order,
and stops at the first that fails. `--filter <pattern>` (repeatable, like pnpm's) picks modules for all
three: a name or glob (`--filter app`, `--filter 'lib-*'`), a folder (`--filter './libs/*'`),
`<pattern>...` with the modules it depends on, `...<pattern>` with the modules that depend on it, and
`!<pattern>` to leave modules out (`jpm run -r --filter '!docs' lint`).
