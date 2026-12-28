import CryptoKit
import Foundation

// Everything both phones must agree on. Keep in sync with Protocol.kt.

struct Problem: LocalizedError {
    let text: String
    let code: Int
    init(_ text: String, code: Int = 0) {
        self.text = text
        self.code = code
    }
    var errorDescription: String? { text }
}

/// role is this phone's slot on the server: "a" created the pairing, "b" joined it.
struct Pairing: Codable, Equatable {
    var url: String
    var token: String
    var key: Data
    var role: String
    var partnerRole: String { role == "a" ? "b" : "a" }

    private struct Code: Codable { let u: String; let t: String; let k: String }
    private static let prefix = "twopin1."

    /// The code the first phone shows and the second phone pastes.
    func code() -> String {
        let json = try! JSONEncoder().encode(Code(u: url, t: token, k: key.base64url))
        return Self.prefix + json.base64url
    }

    static func create(server: String, token: String) throws -> Pairing {
        let token = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard token.count >= 32 else { throw Problem("The access token looks incomplete.") }
        let key = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        return Pairing(url: try cleanURL(server), token: token, key: key, role: "a")
    }

    static func join(_ code: String) throws -> Pairing {
        let text = code.filter { !$0.isWhitespace }
        guard text.hasPrefix(prefix) else { throw Problem("This is not a TwoPin pairing code.") }
        guard let json = Data(base64url: String(text.dropFirst(prefix.count))),
              let c = try? JSONDecoder().decode(Code.self, from: json),
              let key = Data(base64url: c.k), key.count == 32,
              let url = try? cleanURL(c.u)
        else { throw Problem("The pairing code is damaged or incomplete.") }
        return Pairing(url: url, token: c.t, key: key, role: "b")
    }

    /// HTTPS is required; plain HTTP is accepted only for a test server on the same computer.
    static func cleanURL(_ input: String) throws -> String {
        var s = input.trimmingCharacters(in: .whitespacesAndNewlines)
        while s.hasSuffix("/") { s.removeLast() }
        if !s.contains("://") { s = "https://" + s }
        guard let u = URL(string: s), let host = u.host(), !host.isEmpty,
              u.scheme == "https" || (u.scheme == "http" && host == "127.0.0.1")
        else { throw Problem("Enter the server address as https://…") }
        return s
    }
}

struct Position: Codable, Equatable {
    var name: String
    var lat: Double
    var lon: Double
    var accuracy: Double
    var time: Int
    var everyMinutes: Int // 0 means battery saver: sent on movement, not at fixed times

    enum CodingKeys: String, CodingKey {
        case name, lat, lon, accuracy = "acc", time = "ts", everyMinutes = "every"
    }
}

/// What travels through the mailbox of the other phone.
struct Mail: Codable, Equatable {
    static let text = "text"
    /// Confirms that the messages in ids are stored on the receiving phone.
    static let got = "got"

    var kind: String
    var from: String?
    var text: String?
    var ts: Int?
    var ids: [String]?
    /// The sender wants to be alerted through ntfy.
    var push: Bool?
}

/// AES-256-GCM, laid out as base64(nonce 12 | ciphertext | tag 16).
enum Sealed {
    private static func aad(_ role: String) -> Data { Data("twopin1:\(role)".utf8) }

    /// Bound to sender and id, so the server cannot return a message to its sender or repeat it under a new id.
    private static func mailAad(_ role: String, _ id: String) -> String { "twopin2:mail:\(role):\(id)" }

    /// Messages get their own key, separate from the one for positions.
    private static func mailKey(_ key: Data) -> Data { hkdf(key, salt: Data(count: 32), info: "twopin2:mail", count: 32) }

    static func hkdf(_ input: Data, salt: Data, info: String, count: Int) -> Data {
        HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: input), salt: salt, info: Data(info.utf8), outputByteCount: count
        ).withUnsafeBytes { Data($0) }
    }

    /// The name under which ntfy reaches the phone with this role. Both phones know it, and it gives nothing away.
    static func topic(_ key: Data, role: String) -> String {
        "twopin-" + hkdf(key, salt: Data(count: 32), info: "twopin2:ntfy:\(role)", count: 16)
            .map { String(format: "%02x", $0) }.joined()
    }

    /// Every packet is filled up with spaces to one of these sizes, which hides its real length.
    private static let sizes = [512, 1024, 2048, 5800]
    /// The longest Mail that fits.
    static let maxMail = 4000

    /// The outer layer around every packet. It hides who is at which point of the conversation.
    static func wrap(_ packet: some Encodable, key: Data, role: String, id: String) throws -> String {
        var plain = try JSONEncoder().encode(packet)
        guard let size = sizes.first(where: { $0 >= plain.count }) else { throw Problem("This message is too long.") }
        plain += Data(repeating: 32, count: size - plain.count)
        return try lock(plain, key: mailKey(key), aad: mailAad(role, id))
    }

    static func unwrap<T: Decodable>(_ type: T.Type, _ blob: String, key: Data, role: String, id: String) throws -> T {
        try JSONDecoder().decode(type, from: unlock(blob, key: mailKey(key), aad: mailAad(role, id)))
    }

    static func lock(_ plain: Data, key: Data, aad: String) throws -> String {
        try AES.GCM.seal(plain, using: SymmetricKey(data: key), authenticating: Data(aad.utf8)).combined!.base64EncodedString()
    }

    static func unlock(_ blob: String, key: Data, aad: String) throws -> Data {
        guard let raw = Data(base64Encoded: blob) else { throw Problem("Damaged data from the server") }
        return try AES.GCM.open(.init(combined: raw), using: SymmetricKey(data: key), authenticating: Data(aad.utf8))
    }

    static func seal(_ p: Position, key: Data, role: String) throws -> String {
        let box = try AES.GCM.seal(JSONEncoder().encode(p), using: SymmetricKey(data: key), authenticating: aad(role))
        return box.combined!.base64EncodedString()
    }

    static func open(_ blob: String, key: Data, role: String) throws -> Position {
        guard let raw = Data(base64Encoded: blob) else { throw Problem("Damaged data from the server") }
        let json = try AES.GCM.open(.init(combined: raw), using: SymmetricKey(data: key), authenticating: aad(role))
        return try JSONDecoder().decode(Position.self, from: json)
    }
}

enum Api {
    private struct Body: Codable { let d: String }

    static func send(_ position: Position, pairing: Pairing) async throws {
        let blob = try Sealed.seal(position, key: pairing.key, role: pairing.role)
        _ = try await call(pairing, "PUT", pairing.role, JSONEncoder().encode(Body(d: blob)))
    }

    /// Nil means the other phone is not sharing right now.
    static func fetchPartner(_ pairing: Pairing) async throws -> Position? {
        guard let data = try await call(pairing, "GET", pairing.partnerRole, nil) else { return nil }
        let body = try JSONDecoder().decode(Body.self, from: data)
        do {
            return try Sealed.open(body.d, key: pairing.key, role: pairing.partnerRole)
        } catch {
            throw Problem("The other phone uses a different pairing code.")
        }
    }

    static func removeMine(_ pairing: Pairing) async throws {
        _ = try await call(pairing, "DELETE", pairing.role, nil)
    }

    struct Mailbox: Decodable {
        struct Envelope: Decodable {
            let id: String
            let d: String
            /// ntfy has already alerted this phone.
            let p: Bool?
        }
        let e: String
        let m: [Envelope]
    }
    private struct Epoch: Decodable { let e: String }

    /// Answers at once if messages are waiting, otherwise after up to `wait` seconds.
    static func fetchMail(_ p: Pairing, wait: Int) async throws -> Mailbox {
        guard let data = try await call(p, "GET", "mail/\(p.role)?wait=\(wait)", nil, timeout: 20 + Double(wait))
        else { throw Problem(oldServer) }
        return try JSONDecoder().decode(Mailbox.self, from: data)
    }

    /// Puts a sealed message into the other phone's mailbox. Returns the epoch of the server.
    /// With alert, the server tells ntfy if the other phone does not fetch the message within seconds.
    static func putMail(_ p: Pairing, id: String, blob: String, alert: Bool) async throws -> String {
        let data = try await call(
            p, "PUT", "mail/\(p.partnerRole)/\(id)", JSONEncoder().encode(Body(d: blob)),
            topic: alert ? Sealed.topic(p.key, role: p.partnerRole) : nil
        )
        return try JSONDecoder().decode(Epoch.self, from: data ?? Data()).e
    }

    /// Removes a message this phone has stored.
    static func removeMail(_ p: Pairing, id: String) async throws {
        _ = try await call(p, "DELETE", "mail/\(p.role)/\(id)", nil)
    }

    static func clearMail(_ p: Pairing) async throws {
        _ = try await call(p, "DELETE", "mail/\(p.role)", nil)
        _ = try await call(p, "DELETE", "mail/\(p.partnerRole)", nil)
    }

    private static let oldServer = "The server needs the update for messages"

    private static func call(
        _ p: Pairing, _ method: String, _ slot: String, _ body: Data?, timeout: Double = 20, topic: String? = nil
    ) async throws -> Data? {
        guard let url = URL(string: "\(p.url)/v1/\(slot)") else { throw Problem("The server address is invalid") }
        var r = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        r.httpMethod = method
        r.httpBody = body
        r.setValue("Bearer \(p.token)", forHTTPHeaderField: "Authorization")
        if body != nil { r.setValue("application/json", forHTTPHeaderField: "Content-Type") }
        if let topic { r.setValue(topic, forHTTPHeaderField: "X-Notify") }
        let (data, response) = try await URLSession.shared.data(for: r)
        switch (response as? HTTPURLResponse)?.statusCode ?? 0 {
        case 200: return data
        case 404 where method == "GET": return nil
        case 401: throw Problem("The server rejected the access token")
        case 404 where slot.hasPrefix("mail/"): throw Problem(oldServer)
        case 507: throw Problem("Too many messages are waiting for the other phone", code: 507)
        case let code: throw Problem("The server answered with error \(code)", code: code)
        }
    }
}

extension Data {
    var base64url: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    init?(base64url s: String) {
        var t = s.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while t.count % 4 != 0 { t += "=" }
        self.init(base64Encoded: t)
    }
}
