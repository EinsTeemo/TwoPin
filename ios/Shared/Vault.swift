import Foundation
import Security

/// Keeps the pairing in the keychain, readable in the background once the phone was unlocked after a restart.
/// New items go into the first group of the entitlements file, which the app and the widget share.
enum Vault {
    private static let query: [CFString: Any] = [
        kSecClass: kSecClassGenericPassword,
        kSecAttrService: "app.twopin.duo",
        kSecAttrAccount: "pairing",
    ]

    static func load() -> Pairing? {
        var q = query
        q[kSecReturnData] = true
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let data = out as? Data else { return nil }
        return try? JSONDecoder().decode(Pairing.self, from: data)
    }

    static func save(_ pairing: Pairing) throws {
        delete()
        let status = try add(pairing)
        guard status == errSecSuccess else { throw Problem("Could not save the pairing (\(status))") }
    }

    /// Version 1.0 stored the pairing where only the app can read it. This adds the copy the widget needs;
    /// if that copy already exists, nothing changes.
    static func shareWithWidget(_ pairing: Pairing) { _ = try? add(pairing) }

    private static func add(_ pairing: Pairing) throws -> OSStatus {
        var q = query
        q[kSecValueData] = try JSONEncoder().encode(pairing)
        q[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(q as CFDictionary, nil)
    }

    static func delete() { SecItemDelete(query as CFDictionary) }
}
