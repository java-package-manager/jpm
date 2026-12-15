---
"jpm": minor
---

An alias call where no extension had anything to do (such as `jpm publish --module <name>` for a module that nothing publishes) now exits 3 instead of 0. Exit code 3 always means nothing to do, so callers such as `jpm changeset publish` can tell it from a release.
