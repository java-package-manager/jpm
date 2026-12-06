---
"jpm": minor
"jpm-api": minor
---

`jpm audit` prints a more readable report: the vulnerable packages grouped, the most severe first, each with how the project gets it (a direct dependency of a module, or which dependency pulls it in), its vulnerabilities from the most severe down (severity, OSV id and CVE, the version that fixes it, the summary) and the command that fixes them (`jpm add <package>@<version>` with the version that fixes them all, or updating the dependency that pulls it in; a fix that OSV names for the other of Guava-style `-jre` and `-android` builds is shown for the build the project has), then a one-line summary with the counts by severity and how many have a fix. Lines wrap at the terminal's width (at most 100 columns); severities are colored unless colors are off. `--json` and the exit codes are unchanged. jpm-api's `Log.width()` gives the terminal's width.
