# 0021. Console output

Status: accepted

## Decision

- One class prints: `dev.jpm.api.log.Log`, in the public API, so jpm's extensions print the way jpm does and
  pick up its level and colors from `JPM_VERBOSE` and `JPM_COLOR`. Nothing else in `api` or `cli` touches
  `System.out`, `System.err` or `printStackTrace` (the `system-out` ratchet); `Log.stackTraceText` formats a
  stack trace in the JDK's layout.
- Errors are red, warnings orange, debug messages yellow, the whole line with the label in bold. Orange is
  256-color 208; where 256 colors are not known to show, warnings are bold yellow, so they still differ from
  debug messages.
- Colors are on where they show: a terminal that is not `TERM=dumb`, and the logs of CI services that render
  ANSI although they are no terminal (`Log.Color.ci`). `--color`, `JPM_COLOR`, `NO_COLOR` and `FORCE_COLOR`
  decide first.
- In GitHub Actions, errors and warnings are workflow commands (`::error file=…,line=…,title=jpm::…`) instead
  of `error:` lines: GitHub shows them in the log in color, in the run's summary and on the lines of a pull
  request. They go to stderr like every other message, which the runner reads commands from too, so stdout
  stays the command's own output. The file is relative to `GITHUB_WORKSPACE`. `JPM_ANNOTATIONS=0` turns them
  off; the end-to-end tests set it, so transcripts are the same in CI.
