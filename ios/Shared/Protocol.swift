import CryptoKit
import Foundation

// Everything both phones must agree on. Keep in sync with Protocol.kt.

struct Problem: LocalizedError {
    let text: String
    init(_ text: String) { self.text = text }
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

/// AES-256-GCM, laid out as base64(nonce 12 | ciphertext | tag 16).
enum Sealed {
    private static func aad(_ role: String) -> Data { Data("twopin1:\(role)".utf8) }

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

    private static func call(_ p: Pairing, _ method: String, _ slot: String, _ body: Data?) async throws -> Data? {
        guard let url = URL(string: "\(p.url)/v1/\(slot)") else { throw Problem("The server address is invalid") }
        var r = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        r.httpMethod = method
        r.httpBody = body
        r.setValue("Bearer \(p.token)", forHTTPHeaderField: "Authorization")
        if body != nil { r.setValue("application/json", forHTTPHeaderField: "Content-Type") }
        let (data, response) = try await URLSession.shared.data(for: r)
        switch (response as? HTTPURLResponse)?.statusCode ?? 0 {
        case 200: return data
        case 404 where method == "GET": return nil
        case 401: throw Problem("The server rejected the access token")
        case let code: throw Problem("The server answered with error \(code)")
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
