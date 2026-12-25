---
"jpm": patch
---

Resolving for the first time makes less than a third of the requests and is about eight times faster: jpm uses the checksums that Maven Central and other repositories send with a file instead of asking for each, and loads POMs in parallel
