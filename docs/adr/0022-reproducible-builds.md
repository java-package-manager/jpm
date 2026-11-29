# 0022. Reproducible builds

Status: accepted

## Decision

- Every jar jpm writes (a module's jar, a Git dependency's, flat and jar-in-jar bundles, patched jars) has
  its entries in name order, each with the time 1980-02-01 00:00, and a manifest made only from
  `project.jsonc` and `project.lock` (`Jars`). The time is set as a local date and time (`ZipEntry.setTimeLocal`), which zip
  stores as it is: a time in milliseconds is converted with the machine's time zone, so the same build gave
  other bytes in another time zone.
- No `SOURCE_DATE_EPOCH`: the time is fixed, so there is nothing to take from the environment.
- `Jars.FORMAT` is part of the keys under which jpm keeps jars between builds (`jar.key`, `bundle.key`, a Git
  dependency's build folder). A change to the bytes jpm writes for the same entries raises it, so jars that
  an older jpm wrote are written again instead of being kept.
- The JDK is not pinned for reproducibility: `"java"` picks it, and an exact version there pins it. jpm does
  not record the JDK in the jar, since that would make builds with two JDKs that emit the same bytes differ.
- Native binaries are not covered: native-image does not promise reproducible output.
- CI checks it (`checks/reproducible.sh`): each platform's jars of jpm itself, except Windows (whose checkout
  turns line endings into CRLF, so its sources differ), and a second build in another folder and time zone
  must be the same bytes. `ReproducibleBuildTest` builds the fixtures twice in other folders, time zones and
  languages.
