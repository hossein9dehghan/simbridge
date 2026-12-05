#!/bin/sh
# Copies the needed files of the official libopus release into src/main/cpp/opus, unchanged. Downloads nothing.
#   ./vendor-opus.sh <opus-1.6.1.tar.gz>           copy
#   ./vendor-opus.sh <opus-1.6.1.tar.gz> --check   only compare; exit 0 when every file is the release's and no other is there
set -eu
tarball=${1:?tarball of the release}
target=$(cd "$(dirname "$0")" && pwd)/src/main/cpp
version=$(sed -n 's/^version: //p' "$target/UPSTREAM")
sha=$(sed -n 's/^sha256: //p' "$target/UPSTREAM")
[ "$(shasum -a 256 "$tarball" | cut -d' ' -f1)" = "$sha" ] || { echo "not the recorded release"; exit 1; }
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
tar xzf "$tarball" -C "$work"
bad=0
while read -r file; do
    if [ "${2:-}" = --check ]; then
        cmp -s "$work/opus-$version/$file" "$target/opus/$file" || { echo "differs: $file"; bad=1; }
    else
        mkdir -p "$target/opus/$(dirname "$file")"
        cp "$work/opus-$version/$file" "$target/opus/$file"
    fi
done < "$target/FILES"
(cd "$target/opus" && find . -type f | sed 's,^\./,,' | LC_ALL=C sort) > "$work/found"
LC_ALL=C sort "$target/FILES" | diff "$work/found" - || bad=1
echo "$(wc -l < "$target/FILES" | tr -d ' ') files, opus $version"
exit $bad
