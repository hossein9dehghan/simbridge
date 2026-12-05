// swift-tools-version: 6.0
import PackageDescription

// Keep in sync with scripts/generate.sh: the generated code must come from
// protoc-gen-swift of exactly this version.
let swiftProtobufVersion: Version = "1.41.0"

let package = Package(
    name: "SimBridgeProtocol",
    // macOS is for `swift test` only; the product runs on iOS.
    platforms: [.iOS("26.0"), .macOS(.v14)],
    products: [
        .library(name: "SimBridgeProtocol", targets: ["SimBridgeProtocol"]),
        .library(name: "SimBridgeLink", targets: ["SimBridgeLink"]),
    ],
    dependencies: [
        .package(url: "https://github.com/apple/swift-protobuf.git", exact: swiftProtobufVersion),
    ],
    targets: [
        // libopus, vendored (Sources/COpus/UPSTREAM). Plain C and fixed-point: the same bytes on every device.
        .target(
            name: "COpus",
            exclude: ["UPSTREAM", "FILES", "opus/AUTHORS", "opus/COPYING"],
            cSettings: [
                .define("HAVE_CONFIG_H"),
                .headerSearchPath("config"),
                .headerSearchPath("opus/include"),
                .headerSearchPath("opus/celt"),
                .headerSearchPath("opus/silk"),
                .headerSearchPath("opus/silk/fixed"),
                .headerSearchPath("opus/src"),
            ]
        ),
        .target(
            name: "SimBridgeProtocol",
            dependencies: ["COpus", .product(name: "SwiftProtobuf", package: "swift-protobuf")]
        ),
        .target(
            name: "SimBridgeLink",
            dependencies: ["SimBridgeProtocol"]
        ),
        .testTarget(
            name: "SimBridgeProtocolTests",
            dependencies: ["SimBridgeProtocol"]
        ),
        .testTarget(
            name: "SimBridgeLinkTests",
            dependencies: ["SimBridgeLink", "SimBridgeProtocol"]
        ),
    ],
    swiftLanguageModes: [.v6]
)
