# 0003. Incremental builds and stable outputs

Status: accepted

## Decision

- Only changed sources are compiled, with the sources that use what changed. An annotation processor that
  does not declare itself incremental needs every source in one run, but only when javac calls it: a server
  API often brings processors that a module never uses, and those must not cost it incremental builds.
- The classes of another workspace module are compared one by one (`Compiler.Visible`), as the module's own
  are. A hash of the whole module as part of the inputs key recompiled every dependent in full after any
  change to a shared API.
- `jpm build` and `jpm test` compile modules in layers, each after those it needs, up to eight at a time. A
  hook must see what it saw when modules were built one after another, so a layer never reaches past the
  next module with a hook. What javac printed is logged in the order of the modules.
- The javacs of one build share JVMs (`Javacs`): starting one, and warming it up, took longer than most
  modules. They end with the build. A daemon that outlives it would be faster still, but holds memory and
  can be stale, and jpm has nothing else that keeps running. If a shared JVM ends early, because a
  processor calls `System.exit` for example, the module is compiled again in one of its own.
- Those JVMs start from an archive of the classes javac loads (`ClassArchive`, class data sharing), which saves about
  a third of a short compile. It is recorded while a build runs, from the second build with a JDK on, so a machine that
  builds once, as in CI, does not pay for it. A JVM that cannot record or read one works without. The JDK 25 AOT cache
  was another 60 ms faster, but needs that JDK and twice the space.
- A processor in a jar cannot use the classes of a workspace module, so class folders on the processor path
  count by their classes only when one declares a service or `javacArgs` name a processor.
- After a compile, jpm maps each class file to the source that produced it. Sources that used a deleted
  class are recompiled with the batch, so they fail if they still use it.
- A failed incremental compile deletes the state file, so the next build starts from a clean state
  instead of a half-updated one.
- Java that uses Kotlin is recompiled when the Kotlin output changes; kotlinc's classes are synced into
  the same classes folder as javac's, so jars and classpaths need nothing else (`Builder`).
- Files jpm writes for tools (for example the classpath file) carry no timestamp, so they change only
  when their content does and do not trigger rebuilds downstream.
