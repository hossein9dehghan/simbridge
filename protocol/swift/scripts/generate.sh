#!/usr/bin/env bash
# Regenerates Sources/SimBridgeProtocol/Generated/simbridge.pb.swift from ../simbridge.proto.
#
# Requires protoc and protoc-gen-swift (brew install protobuf swift-protobuf).
# protoc-gen-swift must be exactly the swift-protobuf version pinned in Package.swift,
# otherwise the generated code and the SwiftProtobuf runtime can disagree.
# Override the plugin with PROTOC_GEN_SWIFT=/path/to/protoc-gen-swift if brew has a different version.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
proto_dir="$(cd "$here/.." && pwd)"
out_dir="$here/Sources/SimBridgeProtocol/Generated"
plugin="${PROTOC_GEN_SWIFT:-$(command -v protoc-gen-swift || true)}"

command -v protoc >/dev/null || { echo "protoc not found (brew install protobuf)" >&2; exit 1; }
[[ -n "$plugin" && -x "$plugin" ]] || { echo "protoc-gen-swift not found (brew install swift-protobuf)" >&2; exit 1; }

pinned="$(sed -n 's/^let swiftProtobufVersion: Version = "\(.*\)"$/\1/p' "$here/Package.swift")"
actual="$("$plugin" --version | awk '{print $NF}')"
if [[ -z "$pinned" ]]; then
  echo "could not read swiftProtobufVersion from Package.swift" >&2; exit 1
fi
if [[ "$pinned" != "$actual" ]]; then
  echo "protoc-gen-swift is $actual but Package.swift pins swift-protobuf $pinned" >&2
  echo "install matching versions or set PROTOC_GEN_SWIFT" >&2
  exit 1
fi

mkdir -p "$out_dir"
protoc \
  --plugin="protoc-gen-swift=$plugin" \
  --proto_path="$proto_dir" \
  --swift_out="$out_dir" \
  --swift_opt=Visibility=Public \
  --swift_opt=FileNaming=FullPath \
  "$proto_dir/simbridge.proto"

echo "generated $out_dir/simbridge.pb.swift with protoc $(protoc --version | awk '{print $NF}'), protoc-gen-swift $actual"
