# 0020. A pinned jpm version per project

Status: accepted

## Decision

- `"jpm"` in the workspace root pins one released version, never a range: a project should build with the
  same jpm everywhere, as it does with the same dependencies (`project.lock`). Moving it is an edit.
- Whichever jpm runs reads the pin first and runs the pinned release for the command, installed once into
  `~/.jpm/versions/<version>/` from the same place, with the same checksum check, as `jpm upgrade`
  (`PinnedJpm`). It reads only the root's `project.jsonc` as plain JSONC, finding the root as `Project.find`
  does, and never validates it: the pinned jpm may know fields this one does not.
- The installed jpm keeps the commands that are about itself or this machine, not the project: `jpm
  upgrade`, `jpm jvm` (its shims must point at the installed jpm), `--version` and every command with
  `-g`. `JPM_NO_PIN=1` is the way out for anything else; `JPM_PINNED` tells the pinned jpm not to look again.
- Only 0.20.0 and later can be pinned: earlier versions reject the unknown field, so jpm says so instead of
  running one that fails on the manifest.
- The pinned jpm gets the same arguments and environment and its exit code is jpm's, so scripts and CI see
  no difference.
