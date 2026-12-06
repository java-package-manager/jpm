---
"jpm": minor
---

Extensions that declare a settings file should declare a check that validates it, so jpm check finds a bad file (ADR 0026): jpm install, jpm add and jpm add -g warn when an extension declares "settings" but no "checks".
