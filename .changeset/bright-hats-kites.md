---
"jpm": minor
---

Breaking: "extensions" in project.jsonc declares extensions only. Any other key, such as "publish": { ... }, is an error: extensions read their settings from their own files (jpm-publish.jsonc, jpm-format.jsonc, jpm-changeset.jsonc). The warning about settings for undeclared extensions is gone, the schema no longer describes jpm-publish's settings, `jpm import` writes Spotless's settings to jpm-format.jsonc (with "java" for the formatter, as jpm-format 0.8 reads), and `jpm remove` drops an "extensions" object it empties
