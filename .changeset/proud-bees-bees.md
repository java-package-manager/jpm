---
"jpm": minor
"jpm-api": minor
---

An extension's option may declare a short form, `"short": "-m"` (ADR 0025): jpm accepts `-m value` and `-m=value`, passes the extension the long form, shows `-m, --module <module>` in help and completes short forms after `-`. On an alias, an extension whose short form means another option than an earlier extension's is left out, with the warning that recommends `"breaks"`. The protocol is 1.4: options in `extensions/list` carry `short`, which jpm-api's `Extension.Option` has as `shortName` (its constructor without it stays)
