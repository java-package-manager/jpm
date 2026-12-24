# 0022. Reproducible builds

Status: accepted

## Decision

- Every jar jpm writes (a module's jar, a Git dependency's, flat and jar-in-jar bundles, patched jars) has
  its entries in name order, each with the time 1980-02-01 00:00, and a manifest made only from
  `project.jsonc` and `project.lock` (`Jars`). The time is set as a local date and time (`ZipEntry.setTimeLocal`), which zip
  stores as it is: a time in milliseconds is converted with the machine's time zone, so the same build gave
  other bytes in another time zone.
- jpm compresses in Java (`dev.jpm.api.archive.JarWriter`, with its own DEFLATE), not with
  `java.util.zip.Deflater`: that runs the zlib the JDK was built with (zlib, zlib-ng, the system's), and each writes
  other bytes for the same input. Storing entries uncompressed would be as reproducible, but the jars would be more
  than twice as large. Ours come out as large as zlib's at its default level. It is in jpm-api so that extensions
  that write jars can use it.
- No `SOURCE_DATE_EPOCH`: the time is fixed, so there is nothing to take from the environment.
- `Jars.FORMAT` is part of the keys under which jpm keeps jars between builds (`jar.key`, `bundle.key`, a Git
  dependency's build folder). A change to the bytes jpm writes for the same entries raises it, so jars that
  an older jpm wrote are written again instead of being kept.
- The JDK is not pinned for reproducibility: `"java"` picks it, and an exact version there pins it. jpm does
  not record the JDK in the jar, since that would make builds with two JDKs that emit the same bytes differ.
- Native binaries are not covered: native-image does not promise reproducible output.
- CI checks it (`checks/reproducible.sh`): each platform's jars of jpm itself and the outputs of
  `fixtures/reproducible-demo`, and a second build in another folder and time zone,
  must be the same bytes. `ReproducibleBuildTest` builds the fixtures twice in other folders, time zones and
  languages.
- `.gitattributes` checks every text file out with LF, so a checkout on Windows has the same sources.
- Javadoc jars are compared by the files in them: maven-publish compresses them with the JDK's zlib, and javadoc ends
  lines the way the system does, so the check compares those with LF.
