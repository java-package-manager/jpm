# 0020. A pinned jpm version per project

Status: accepted

## Decision

- `"jpm"` in the workspace root names the jpm of the project: a released version, or a range in any syntax a
  dependency takes. A project should build with the same jpm everywhere, as it does with the same dependencies,
  so `project.lock` pins the version of a range (`"jpm"`, `JpmVersion`), `--frozen` fails when it pins none that
  fits, and only `jpm update` moves it.
- `"jpm"` is not part of the lockfile's `"inputs"`: another range changes no dependency, so it resolves none again.
- The versions are the tags of jpm's repository, through the same mirror as a Git dependency. GitHub's API would
  need no `git` but limits anonymous requests to 60 an hour, which CI machines share. A mirror
  (`JPM_INSTALL_BASE`) has one release, named by its `VERSION` file. `minimumReleaseAge` applies.
- A range never takes a jpm that rejects ranges (`Manifest.FIRST_WITH_RANGES`): it would fail on the manifest
  that chose it. `jpm update jpm` is run by the installed jpm when the project's is older than that, since
  the older one does not know the argument.
- Without a pin in the lockfile (before the first `jpm install`), jpm runs the newest version of the range;
  offline, the newest that is installed.
- Whichever jpm runs reads the pin first and runs the pinned release for the command, installed once into
  `~/.jpm/versions/<version>/` from the same place, with the same checksum check, as `jpm upgrade`
  (`PinnedJpm`). It reads only the root's `project.jsonc` as plain JSONC, finding the root as `Project.find`
  does, and never validates it: the pinned jpm may know fields this one does not.
- The installed jpm keeps the commands that are about itself or this machine, not the project: `jpm
  upgrade`, `jpm version` (which names both), `jpm jvm` (its shims must point at the installed jpm), `--version`
  (the installed version and nothing else, for scripts) and every command with `-g`. `JPM_NO_PIN=1` is the way out for anything else; `JPM_PINNED` tells the pinned jpm not to look again.
- Only 0.20.0 and later can be pinned: earlier versions reject the unknown field, so jpm says so instead of
  running one that fails on the manifest.
- The pinned jpm gets the same arguments and environment and its exit code is jpm's, so scripts and CI see
  no difference.
