---
"jpm": patch
---

Modules of a workspace that ask for the same package with a range that takes pre-releases, such as `26.4+`, now resolve to the version each would get alone instead of failing with a conflict; and a range in the manifest gets the newest version it allows, no longer held back by a version a library's POM prefers (`jpm update` no longer moves such a package to an older build).
