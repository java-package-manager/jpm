---
"jpm": patch
---

Scripts that jpm runs while it serves a protocol on its stdin (`jpm api`, `jpm lsp`) get an empty input instead of reading the protocol's messages.
