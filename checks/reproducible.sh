#!/bin/sh
# Checks that jpm's own build is reproducible (docs/building.md): builds this checkout again in another folder
# and time zone and compares its jars with this checkout's, and with each checksum file given (CI passes the
# other platforms' builds). Untracked files that git ignores are not copied, so the copy starts clean.
# Usage: checks/reproducible.sh [<sha256 file>...]   checks/reproducible.sh --sums only prints this checkout's
# checksums, in the format the check reads.
set -eu
cd "$(dirname "$0")/.."
root=$(pwd)

sums() {
  (cd "$1" && { sha256sum api/dist/jpm-api-*.jar cli/dist/jpm-*.jar 2>/dev/null || shasum -a 256 api/dist/jpm-api-*.jar cli/dist/jpm-*.jar; })
}

if [ "${1:-}" = --sums ]; then
  bin/jpm build --frozen >/dev/null
  sums "$root"
  exit 0
fi

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
copy="$tmp/somewhere/else/jpm"
mkdir -p "$copy"
git ls-files --cached --others --exclude-standard | while read -r f; do if [ -e "$f" ]; then printf '%s\n' "$f"; fi; done > "$tmp/files"
tar -cf - -T "$tmp/files" | tar -xf - -C "$copy"

bin/jpm build --frozen >/dev/null
sums "$root" > "$tmp/here.sha256"
(cd "$copy" && TZ=Pacific/Kiritimati "$root/bin/jpm" build --frozen >/dev/null)
sums "$copy" > "$tmp/copy.sha256"

status=0
compare() {
  if diff "$tmp/here.sha256" "$2" >/dev/null; then
    echo "same jars: $1"
  else
    echo "different jars: $1" >&2
    diff "$tmp/here.sha256" "$2" >&2 || true
    status=1
  fi
}
compare "a second build in another folder and time zone" "$tmp/copy.sha256"
for f in "$@"; do compare "$f" "$f"; done
cat "$tmp/here.sha256"
exit $status
