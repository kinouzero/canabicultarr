import Foundation
import LocalAuthentication
import Security

struct KeychainStore: SessionStore {
    private let service: String

    init(service: String = "app.canabicultarr.prototype.native.v1") {
        self.service = service
    }

    private var query: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: "connection",
        ]
    }

    static var biometricsAvailable: Bool {
        LAContext().canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: nil)
    }

    private func protection() throws -> Bool? {
        var request = query
        request[kSecReturnAttributes as String] = true
        let context = LAContext()
        context.interactionNotAllowed = true
        request[kSecUseAuthenticationContext as String] = context
        var item: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        if status == errSecInteractionNotAllowed { return true }
        guard status == errSecSuccess, let properties = item as? [String: Any],
              let mode = properties[kSecAttrGeneric as String] as? Data,
              mode == Data([0]) || mode == Data([1]) else {
            throw ConnectionFailure("keychainError")
        }
        return mode == Data([1])
    }

    func exists() throws -> Bool { try protection() != nil }

    func save(_ credential: Data, biometric: Bool) throws {
        var attributes = query
        attributes[kSecValueData as String] = credential
        attributes[kSecAttrGeneric as String] = Data([biometric ? 1 : 0])
        if biometric && !Self.biometricsAvailable { throw ConnectionFailure("unlockFailed") }
        #if os(iOS)
        if biometric {
            guard let control = SecAccessControlCreateWithFlags(
                nil, kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly, .biometryCurrentSet, nil
            ) else { throw ConnectionFailure("keychainError") }
            attributes[kSecAttrAccessControl as String] = control
        } else {
            attributes[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        }
        #endif
        let status = SecItemAdd(attributes as CFDictionary, nil)
        if status == errSecDuplicateItem { throw ConnectionFailure("deviceConflict") }
        guard status == errSecSuccess else { throw ConnectionFailure("keychainError") }
    }

    func load(reason: String) async throws -> Data {
        guard let protected = try protection() else { throw ConnectionFailure("unlockFailed") }
        let context = LAContext()
        context.localizedReason = reason
        defer { context.invalidate() }
        #if os(macOS)
        // The locally signed Mac preview uses the login keychain. Gate reads in the app.
        if protected {
            do {
                let allowed = try await context.evaluatePolicy(
                    .deviceOwnerAuthenticationWithBiometrics, localizedReason: reason
                )
                guard allowed else { throw ConnectionFailure("unlockFailed") }
            } catch {
                throw ConnectionFailure("unlockFailed")
            }
        }
        #endif
        try Task.checkCancellation()
        var request = query
        request[kSecReturnData as String] = true
        request[kSecUseAuthenticationContext as String] = context
        var item: CFTypeRef?
        guard SecItemCopyMatching(request as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data else { throw ConnectionFailure("unlockFailed") }
        return data
    }

    func remove() throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw ConnectionFailure("keychainError")
        }
    }
}
