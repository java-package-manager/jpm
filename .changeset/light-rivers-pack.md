---
"jpm": minor
---

Git dependencies are fetched without the history of their repositories, into `~/.jpm/git-commits`: only the commits that are needed, as long as a branch or tag leads to them. Everything is cloned only when that does not work.
