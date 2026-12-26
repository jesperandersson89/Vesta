#if canImport(Security)
    import Crypto
    import Foundation
    import Security

    public struct KeychainError: Error, Equatable, LocalizedError {
        public var status: Int32

        public var errorDescription: String? {
            "Keychain: \(SecCopyErrorMessageString(status, nil) as String? ?? "error \(status)")"
        }
    }

    /// Keeps identities and encryption keys in the device's Keychain. They stay on this device: they are not synced and not
    /// restored to another one from a backup.
    public struct Keychain: Sendable {
        private let service: String

        /// - Parameter service: keeps this app's items apart, typically the bundle identifier.
        public init(service: String) { self.service = service }

        /// The saved identity, or a new one that is saved first.
        public func identity(named name: String = "identity") throws -> VestaIdentity {
            try VestaIdentity(privateKey: loadOrAdd(name) { VestaIdentity.generate().privateKey })
        }

        public func loadIdentity(named name: String = "identity") throws -> VestaIdentity? {
            try load(name).map { try VestaIdentity(privateKey: $0) }
        }

        /// Saves an identity, replacing the one there. Without a backup, the replaced one is lost for good.
        public func save(_ identity: VestaIdentity, named name: String = "identity") throws { try save(identity.privateKey, name) }

        /// A random key that is made on first use, for example for ``FileChannelKeyStore``.
        public func symmetricKey(named name: String) throws -> SymmetricKey {
            SymmetricKey(data: try loadOrAdd(name) { randomBytes(32) })
        }

        public func delete(_ name: String) throws {
            let status: OSStatus = SecItemDelete(query(name) as CFDictionary)
            guard status == errSecSuccess || status == errSecItemNotFound else { throw KeychainError(status: status) }
        }

        private func query(_ name: String) -> [CFString: Any] {
            [kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecAttrAccount: name]
        }

        private func load(_ name: String) throws -> Data? {
            var request: [CFString: Any] = query(name)
            request[kSecReturnData] = true
            request[kSecMatchLimit] = kSecMatchLimitOne
            var result: CFTypeRef?
            let status: OSStatus = SecItemCopyMatching(request as CFDictionary, &result)
            if status == errSecItemNotFound { return nil }
            // Any other failure must not look like "nothing saved", or a new identity would replace the user's.
            guard status == errSecSuccess, let data = result as? Data else { throw KeychainError(status: status) }
            return data
        }

        private func loadOrAdd(_ name: String, _ create: () -> Data) throws -> Data {
            if let saved = try load(name) { return saved }
            let created: Data = create()
            let status: OSStatus = add(created, name)
            // Someone else was first. Replacing theirs would take away what they are using already.
            if status == errSecDuplicateItem, let saved = try load(name) { return saved }
            guard status == errSecSuccess else { throw KeychainError(status: status) }
            return created
        }

        private func add(_ data: Data, _ name: String) -> OSStatus {
            var item: [CFString: Any] = query(name)
            item[kSecValueData] = data
            // Readable while the app reconnects in the background after the first unlock.
            item[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            return SecItemAdd(item as CFDictionary, nil)
        }

        private func save(_ data: Data, _ name: String) throws {
            var status: OSStatus = add(data, name)
            if status == errSecDuplicateItem {
                status = SecItemUpdate(query(name) as CFDictionary, [kSecValueData: data] as CFDictionary)
            }
            guard status == errSecSuccess else { throw KeychainError(status: status) }
        }
    }
#endif
