# 0025. Short options

Status: accepted

## Context

[ADR 0023](0023-extension-manifest.md) made jpm check every call of an extension against the options its manifest
declares, and an option could only be declared by its long name. Extensions that parsed short forms themselves lost
them: `jpm changeset add -m "Fix it"` failed with "Unknown option -m", although jpm-changeset reads `-m`, and
maven-publish and mc-publish had `-m` for `--module` and `-n` for `--dry-run`.

## Decision

- An option may declare a short form: `"--message": { "short": "-m", "argument": "summary" }`. It is `-` and one
  ASCII letter or digit, unique among the command's options (their short forms and their names), never `-h`, which
  is jpm's help, and only a long option (`--name`) has one.
- jpm accepts `-m value` and `-m=value`, as it accepts `--message value` and `--message=value`, and `-n` for a flag.
  Several flags in one word (`-mn`) are not split: that is an unknown option.
- jpm passes the extension the long form, always: `-m x` reaches it as `--message x`. Extensions never parse short
  forms, and `"run"` stays as it is.
- On an alias, a short form is available when every action that declares it means the same long option by it; it
  then reaches every action that declares the long option, with or without the short form. When two extensions
  mean different options by one short form (or one names an option like the other's short form) and neither
  declared `"breaks"`, it is the undeclared clash of ADR 0023: the extension added later is left out of the alias,
  with the same warning once per change of the alias, which recommends `"breaks"`.
- Help shows `-m, --message <summary>`. Completion offers the short forms too when the word typed so far is `-`
  or starts with a single `-`, and only the long forms after `--`.
- The protocol's `extensions/list` gives an option's `short`, so the protocol becomes 1.4: a new minor only adds a
  result field. jpm-api's `Extension.Option` gains `shortName` as its last component, and keeps a constructor without
  it, so code built against 1.3 still compiles.
