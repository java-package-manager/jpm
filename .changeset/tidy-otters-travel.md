---
"jpm": minor
---

Build Kotlin Multiplatform modules for WebAssembly (`wasmJs`, `wasmWasi`) and Kotlin/Native (`linuxX64`, `macosArm64`, `mingwX64`, `iosArm64` and the others) as further `kotlin.targets`, run the tests of a module on every target the machine can run, and install the npm packages that its libraries use. Tests in `test/` now run on every target: those only the JVM can compile belong in `test-jvm`
