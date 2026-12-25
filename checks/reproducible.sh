#!/bin/sh
# Checks that builds are reproducible (docs/building.md): the same sources and project.lock give the same bytes on any
# machine. Two things are built twice and compared:
#   - jpm itself: this checkout, and a copy of it in another folder; the jars of both modules
#   - fixtures/reproducible-demo: jars, a jar-in-jar and flat bundles, and what `jpm maven-publish` writes to a
#     repository, here a temporary folder: jars, sources and javadoc jars, POMs, Gradle metadata and their checksums
# The second build runs in another folder, time zone, language and umask, and the fixture's with an empty jpm home too.
# The checksums are then compared with each file given (CI passes the other platforms' builds).
# Left out, because they cannot be the same bytes:
#   - signatures (.asc, which hold the time of signing) and native binaries, which native-image does not reproduce
#   - maven-metadata.xml, the repository's own list of versions, with the time of the last upload
# The javadoc jar is compared as a file between the two builds, and by the files in it with the other platforms: it is
# compressed by each JDK's zlib, and javadoc ends lines the way the system does, so those are compared with LF.
# Its folder legal/ is left out there: javadoc copies it from the JDK it is part of, and Windows' has other files.
# Untracked files that git ignores are not copied, so the copies start clean.
# Usage: checks/reproducible.sh [<sha256 file>...]   checks/reproducible.sh --sums only builds once and prints the
# checksums, in the format the check reads.
set -eu
cd "$(dirname "$0")/.."
root=$(pwd)
demo=reproducible-demo
export JPM_NO_UPDATE_CHECK=1
# one JDK for everything: it compiles
[ -n "${JAVA_HOME:-}" ] || JAVA_HOME=$(bin/jpm java home 21)
export JAVA_HOME

# macOS's tar would add files with extended attributes
export COPYFILE_DISABLE=1

tmp=$(cd "$(mktemp -d)" && pwd -P)
trap 'rm -rf "$tmp"' EXIT

# quietly <command>...: shows what it printed only when it fails
quietly() {
  "$@" >"$tmp/log" 2>&1 || {
    cat "$tmp/log" >&2; return 1
  }
}

# copy <path in the checkout> <folder>: the files git knows or would add
copy() {
  mkdir -p "$2"
  git ls-files --cached --others --exclude-standard -- "$1" | while read -r f; do if [ -e "$f" ]; then printf '%s\n' "$f"; fi; done >"$tmp/files"
  tar -cf - -T "$tmp/files" | tar -xf - -C "$2"
}

# sums <folder>: reads paths relative to it, prints their checksums in an order no locale changes
sums() {
  LC_ALL=C sort >"$tmp/paths"
  # sha256sum on Windows marks each file as read in binary mode
  (cd "$1" && if command -v sha256sum >/dev/null; then xargs sha256sum <"$tmp/paths"; else xargs shasum -a 256 <"$tmp/paths"; fi) |
    sed 's/^\([0-9a-f]*\) \*/\1  /'
}

# url <folder>: its file: URL
url() {
  if command -v cygpath >/dev/null; then echo "file:///$(cygpath -m "$1")"; else echo "file://$1"; fi
}

# jars <checkout>
jars() {
  (cd "$1" && ls api/dist/jpm-api-*.jar cli/dist/jpm-*.jar) | sums "$1"
}

# build_demo <folder> [<project.lock>]
build_demo() (
  copy "fixtures/$demo" "$1"
  mv "$1/fixtures/$demo" "$1/$demo"
  cd "$1/$demo"
  frozen=
  if [ $# -gt 1 ]; then
    cp "$2" project.lock
    frozen=--frozen
  fi
  quietly "$root/bin/jpm" build --bundle $frozen
  quietly "$root/bin/jpm" maven-publish "$(url "$1/$demo/repository")" --no-javadoc
)

# demo <folder>: its outputs
demo() {
  (cd "$1" && find "$demo"/*/dist "$demo/repository" -type f ! -name 'maven-metadata.xml*') | sums "$1"
}

javadoc() (
  cd "$1/$demo"
  quietly "$root/bin/jpm" maven-publish "$(url "$1/$demo/with-javadoc")" --javadoc --module demo-LIB
  cd "$1"
  find "$demo/with-javadoc" -type f ! -name 'maven-metadata.xml*' | sums "$1"
)

# javadoc_contents <folder>: the files in the javadoc jar that javadoc wrote there
javadoc_contents() (
  jar=$(find "$1/$demo/with-javadoc" -name '*-javadoc.jar')
  mkdir -p "$1/javadoc"
  cd "$1/javadoc"
  "$JAVA_HOME/bin/jar" -xf "$(if command -v cygpath >/dev/null; then cygpath -m "$jar"; else echo "$jar"; fi)"
  find . -type f ! -name '*.png' | while read -r f; do
    tr -d '\r' <"$f" >"$tmp/lf"
    cat "$tmp/lf" >"$f"
  done
  find . -type f ! -path './legal/*' | sums "$1/javadoc"
)

quietly bin/jpm build --frozen
build_demo "$tmp/here"
javadoc "$tmp/here" >"$tmp/here-javadoc.sha256"
{
  jars "$root"
  demo "$tmp/here"
  javadoc_contents "$tmp/here"
} >"$tmp/here.sha256"
if [ "${1:-}" = --sums ]; then
  cat "$tmp/here.sha256"
  exit 0
fi

elsewhere="$tmp/somewhere/else"
copy . "$elsewhere/jpm"
(
  # Turkish has a lower case of its own for I, and this locale digits of its own
  export TZ=Pacific/Kiritimati
  export JAVA_TOOL_OPTIONS="-Duser.language=tr -Duser.country=TR -Duser.extensions=u-nu-arab"
  umask 077
  (cd "$elsewhere/jpm" && quietly "$root/bin/jpm" build --frozen)
  jdks="${JPM_HOME:-$HOME/.jpm}/jdks"
  export JPM_HOME="$tmp/home"
  mkdir -p "$JPM_HOME"
  if [ -d "$jdks" ]; then ln -s "$(cd "$jdks" && pwd)" "$JPM_HOME/jdks"; fi
  build_demo "$elsewhere" "$tmp/here/$demo/project.lock"
  # maven-publish runs javadoc in English, but the digits would still be this locale's, which only the JVM option
  # above can bring about
  export JAVA_TOOL_OPTIONS="-Duser.language=tr -Duser.country=TR"
  javadoc "$elsewhere" >"$tmp/copy-javadoc.sha256"
)
{
  jars "$elsewhere/jpm"
  demo "$elsewhere"
  javadoc_contents "$elsewhere"
} >"$tmp/copy.sha256"

status=0
# compare <what> <its checksums> <checksums of this build>
compare() {
  if diff "$3" "$2" >/dev/null; then
    echo "same outputs: $1"
  else
    echo "different outputs: $1" >&2
    { diff "$3" "$2" || true; } | sed -n 's/^[<>] [0-9a-f]*  */  /p' | LC_ALL=C sort -u >&2
    status=1
  fi
}
compare "a second build in another folder, time zone, language, umask and jpm home" "$tmp/copy.sha256" "$tmp/here.sha256"
compare "the javadoc of that build" "$tmp/copy-javadoc.sha256" "$tmp/here-javadoc.sha256"
for f in "$@"; do compare "$f" "$f" "$tmp/here.sha256"; done
echo "compared $(wc -l <"$tmp/here.sha256" | tr -d ' ') files"
exit $status
