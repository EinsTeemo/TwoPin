import Foundation
import Security

/// Keeps the pairing in the keychain, readable in the background once the phone was unlocked after a restart.
/// New items go into the first group of the entitlements file, which the app and the widget share.
enum Vault {
    static func load() -> Pairing? { read("pairing").flatMap { try? JSONDecoder().decode(Pairing.self, from: $0) } }

    static func save(_ pairing: Pairing) throws {
        delete()
        let status = add("pairing", try JSONEncoder().encode(pairing))
        guard status == errSecSuccess else { throw Problem("Could not save the pairing (\(status))") }
    }

    /// Version 1.0 stored the pairing where only the app can read it. This adds the copy the widget needs;
    /// if that copy already exists, nothing changes.
    static func shareWithWidget(_ pairing: Pairing) {
        if let data = try? JSONEncoder().encode(pairing) { _ = add("pairing", data) }
    }

    static func delete() { SecItemDelete(query("pairing") as CFDictionary) }

    /// This phone's name, present only while the widget may send this phone's position:
    /// sharing and battery saver are both on.
    static var widgetSender: String? {
        get { read("widgetSender").map { String(decoding: $0, as: UTF8.self) } }
        set {
            guard newValue != widgetSender else { return }
            SecItemDelete(query("widgetSender") as CFDictionary)
            if let newValue { _ = add("widgetSender", Data(newValue.utf8)) }
        }
    }

    private static func query(_ account: String) -> [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: "app.twopin.duo", kSecAttrAccount: account]
    }

    private static func read(_ account: String) -> Data? {
        var q = query(account)
        q[kSecReturnData] = true
        var out: CFTypeRef?
        return SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess ? out as? Data : nil
    }

    private static func add(_ account: String, _ data: Data) -> OSStatus {
        var q = query(account)
        q[kSecValueData] = data
        q[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        return SecItemAdd(q as CFDictionary, nil)
    }
}
