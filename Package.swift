// swift-tools-version:5.9
// The Swift package of KitePlayer (#393). An Xcode project adds it by the repository's URL.
//
// The binary is KitePlayerKit.xcframework, which scripts/build-xcframework.py builds and each
// GitHub release carries. To work on the Swift layer against a local build, set
// KITEPLAYER_LOCAL_XCFRAMEWORK=1 and run scripts/build-xcframework.py first.
import Foundation
import PackageDescription

let version = "0.4.0"
let checksum = "2e3fb6511cf1724b5a76f11a0a36c0fb76c75fcf9b307c812026dd74c7678754"

let local = ProcessInfo.processInfo.environment["KITEPLAYER_LOCAL_XCFRAMEWORK"] != nil
let binary: Target = local
    ? .binaryTarget(name: "KitePlayerKit", path: "build/xcframework/KitePlayerKit.xcframework")
    : .binaryTarget(
        name: "KitePlayerKit",
        url: "https://github.com/yuroyami/KitePlayer/releases/download/v\(version)/KitePlayerKit-\(version).xcframework.zip",
        checksum: checksum
    )

let package = Package(
    name: "KitePlayer",
    platforms: [.iOS(.v15), .macOS(.v12)],
    products: [
        .library(name: "KitePlayer", targets: ["KitePlayer"]),
    ],
    targets: [
        binary,
        .target(
            name: "KitePlayer",
            dependencies: ["KitePlayerKit"],
            path: "swift/Sources/KitePlayer"
        ),
        .testTarget(
            name: "KitePlayerTests",
            dependencies: ["KitePlayer"],
            path: "swift/Tests/KitePlayerTests"
        ),
        // It holds no test. It compiles only when a file can name each public type of the package.
        .testTarget(
            name: "ImportCheck",
            dependencies: ["KitePlayer"],
            path: "swift/Tests/ImportCheck"
        ),
    ]
)
