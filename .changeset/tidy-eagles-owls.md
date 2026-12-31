---
"jpm": patch
---

Cached jars are hashed again only when they look changed, which makes a build with nothing to do about a third faster. `jpm install` and `--frozen` still read every jar
