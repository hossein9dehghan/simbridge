#!/bin/zsh
# Copies the needed files of the official libopus release into Sources/COpus/opus, unchanged.
#   scripts/vendor-opus.sh <opus-1.6.1.tar.gz>           copy
#   scripts/vendor-opus.sh <opus-1.6.1.tar.gz> --check   only compare; exit 0 when every file is the release's
# Downloads nothing. See Sources/COpus/UPSTREAM for where the file comes from.
set -eu
TARBALL=${1:?tarball of the release}
HERE=${0:A:h}
TARGET=$HERE/../Sources/COpus
VERSION=$(sed -n 's/^version: //p' $TARGET/UPSTREAM)
SHA=$(sed -n 's/^sha256: //p' $TARGET/UPSTREAM)
[[ $(shasum -a 256 $TARBALL | cut -d' ' -f1) == $SHA ]] || { echo "not the recorded release"; exit 1 }
WORK=$(mktemp -d)
tar xzf $TARBALL -C $WORK
BAD=0
while read -r file; do
    if [[ ${2:-} == --check ]]; then
        cmp -s $WORK/opus-$VERSION/$file $TARGET/opus/$file || { echo "differs: $file"; BAD=1 }
    else
        mkdir -p $TARGET/opus/${file:h}
        cp $WORK/opus-$VERSION/$file $TARGET/opus/$file
    fi
done < $TARGET/FILES
# Nothing else may be there.
( cd $TARGET/opus && find . -type f | sed 's,^\./,,' | sort ) | diff - <(sort $TARGET/FILES) || BAD=1
echo "$(wc -l < $TARGET/FILES | tr -d ' ') files, opus $VERSION"
exit $BAD
