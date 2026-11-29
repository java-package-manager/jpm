---
"jpm": patch
---

Git dependencies built with Gradle are imported again by each jpm version, so a fixed importer replaces a broken cached import; repositories in a `publishing` block and URLs the build computes (`$channel`) are no longer used to download dependencies.
