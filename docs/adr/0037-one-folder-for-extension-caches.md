# 0037. One folder for the caches of all extensions

Status: accepted

Extensions cache on their own, such as mc-build its patched Minecraft jars, and CI has to keep that between runs without
being set up for each extension. An extension could list its folders in its manifest, but CI restores a cache before any
extension is installed, when nobody can be asked for the list, and what it would restore includes the extensions.

- Each extension gets `~/.jpm/extension-cache/<id>` in `JPM_EXTENSION_CACHE`, whatever kind of `"run"` it is. CI caches
  `~/.jpm/extension-cache`, a path that is known without jpm, on any service.
- The folder is not per version, so that a new version finds what the old one made. Extensions put a format or a hash
  into their paths where that matters.
- What an extension only needs to make its cache belongs somewhere else, or every CI run uploads it.
- It is one of the caches of `jpm cache`, so an extension must work when it is gone.
