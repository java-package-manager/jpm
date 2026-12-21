---
"jpm": minor
---

Kotlin Multiplatform modules can be built for JavaScript: `"kotlin": { "version": "2.5.0", "targets": { "jvm": {}, "js": {} } }` compiles `src` for both targets, `src-jvm` and `src-js` for one, and links `dist/<name>-js/<name>.mjs`
