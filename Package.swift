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
            dependencies: [
                "CArgon2",
                .product(name: "Crypto", package: "swift-crypto"),
                .target(name: "CSQLite", condition: .when(platforms: [.linux])),
            ],
            path: "clients/vesta-client-swift/Sources/Vesta"
        ),
        // The Argon2 reference implementation; CryptoKit has no Argon2.
        .target(
            name: "CArgon2",
            path: "clients/vesta-client-swift/Sources/CArgon2",
            exclude: ["LICENSE"],
            cSettings: [.define("ARGON2_NO_THREADS")]
        ),
        // Apple platforms ship SQLite as a module of their own.
        .systemLibrary(
            name: "CSQLite",
            path: "clients/vesta-client-swift/Sources/CSQLite",
            providers: [.apt(["libsqlite3-dev"])]
        ),
        .testTarget(
            name: "VestaTests",
            dependencies: ["Vesta"],
            path: "clients/vesta-client-swift/Tests/VestaTests"
        ),
    ]
)
