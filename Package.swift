// swift-tools-version: 6.0
import PackageDescription

// Swift Package Manager only reads a manifest at the repository root. The sources are in clients/vesta-client-swift.
let package = Package(
    name: "Vesta",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [
        .library(name: "Vesta", targets: ["Vesta"]),
    ],
    dependencies: [
        .package(url: "https://github.com/apple/swift-crypto.git", "3.0.0"..<"5.0.0"),
    ],
    targets: [
        .target(
            name: "Vesta",
            dependencies: [.product(name: "Crypto", package: "swift-crypto")],
            path: "clients/vesta-client-swift/Sources/Vesta"
        ),
        .testTarget(
            name: "VestaTests",
            dependencies: ["Vesta"],
            path: "clients/vesta-client-swift/Tests/VestaTests"
        ),
    ]
)
