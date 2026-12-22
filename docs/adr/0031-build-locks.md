# 0031. One jpm at a time writes a build folder

Status: accepted

## Context

Two jpm processes in one project, such as `jpm test` in a terminal while an editor or a second terminal runs
`jpm check`, compiled into the same `.cache/build` at once. They deleted and moved each other's half-written classes, so
builds failed with files that were not found. Worse, a build could record that it was complete while classes were
missing, and then every later build failed until `jpm clean`.

## Decision

- A jpm that writes build output holds an operating system file lock, `.cache/locks/build.lock` in the project: while it
  compiles, runs generators, packages and bundles, and in `jpm clean`. Another jpm waits, prints
  `Waiting for another jpm that is building <project> (PID <process id>)`, and then finds the output up to date, or builds what is left.
- One lock for the project, not one for each module: a module's build also builds the modules it depends on, and two
  processes that lock modules in a different order would wait for each other forever.
- It is not held while tests, `jpm start`, hooks or extensions run, so `jpm dev` or a long test run blocks nobody. Nor is
  it held for native-image, which reads the jar and runs for minutes.
- The operating system frees the lock when the process ends, also when it is killed, so there are no stale locks to
  delete. The file itself stays. It is outside `.cache/build`, which `jpm clean` deletes while it holds the lock.
- A script that generates sources, or an extension that provides a dependency, runs while the lock is held and may call
  jpm in the same project. It gets the held locks in `JPM_HELD_LOCKS`, and a jpm that finds a lock there does not wait
  for it, since its parent waits for it.
- Git dependencies and patched jars, built once in jpm's home for all projects, have a lock each, next to their folder.
- The holder writes its process id into the lock file, for the message. There is no timeout: a slow build looks the same
  as one that hangs, and building anyway would break the output again. The message says which process to stop.
- Where a file system cannot lock files, jpm builds without the lock, as before.

## Consequences

- Building the sources again while tests run still changes the classes those tests load, as with any build tool.
- A jpm before 0.36 does not know the lock, so it does not wait for one that does, nor the other way around.
