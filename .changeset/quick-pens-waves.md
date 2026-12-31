---
"jpm": patch
---

The first build of a project with Git dependencies is faster: their repositories are cloned at the same time, what they need to be built is downloaded while the project compiles, and a package that `project.lock` says comes from a repository of a Git dependency is asked for there first.
