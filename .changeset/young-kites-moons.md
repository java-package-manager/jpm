---
"jpm": minor
---

The first build after a change to `project.jsonc` recommends `jpm clean`, in case something in the output is not up to date. An extension's settings file counts too when its manifest says `"affectsBuild": true` in `"settings"`.
