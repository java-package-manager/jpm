---
"jpm": minor
---

Native extensions run the binaries their GitHub release publishes for the platform (<name>-<os>-<arch>, checked against the release's SHA256SUMS) instead of building them with native-image on every machine; a binary that does not match fails the install, a release without one is built from source as before, and JPM_EXTENSION_BINARIES=0 always builds from source. A java: run of an extension also gets JPM_JAVA_HOME, its own JDK.
