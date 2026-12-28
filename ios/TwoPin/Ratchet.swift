import CryptoKit
import Foundation

// The keys of the chat, after Signal's Double Ratchet (https://signal.org/docs/specifications/doubleratchet/).
// Every message gets its own key, which is deleted after use. The pairing code only proves who is who.
// Built from P-256, HKDF-SHA256, HMAC-SHA256 and AES-256-GCM. Keep in sync with Ratchet.kt.

/// pub is the X9.63 point, priv is only ever read on this phone.
struct KeyPair: Codable, Equatable {
    var pub: Data
    var priv: Data

    init() {
        let key = P256.KeyAgreement.PrivateKey()
        pub = key.publicKey.x963Representation
        priv = key.rawRepresentation
    }

    func agree(_ theirs: Data) throws -> Data {
        try P256.KeyAgreement.PrivateKey(rawRepresentation: priv)
            .sharedSecretFromKeyAgreement(with: .init(x963Representation: theirs))
            .withUnsafeBytes { Data($0) }
    }
}

/// What the phones exchange inside the outer encryption.
struct Packet: Codable {
    var k: String // start, reply, ask or msg
    var pub: Data?
    var re: Data?
    var n: Number?
    var s: String?
    var p: Data?
    var pn: Int?
    var c: String?

    /// "n" is the message number in msg, and the name of a request in the handshake.
    enum Number: Codable {
        case count(Int), name(String)

        init(from decoder: Decoder) throws {
            let box = try decoder.singleValueContainer()
            if let i = try? box.decode(Int.self) { self = .count(i) } else { self = .name(try box.decode(String.self)) }
        }

        func encode(to encoder: Encoder) throws {
            var box = encoder.singleValueContainer()
            switch self {
            case .count(let i): try box.encode(i)
            case .name(let s): try box.encode(s)
            }
        }
    }

    var name: String { if case .name(let s) = n { s } else { "" } }
}

/// One state of the ratchet. It must be stored after sealing and before anything is sent.
struct Session: Codable {
    /// The key of a message that was announced but has not arrived yet.
    struct Skipped: Codable { var pub: Data; var n: Int; var key: Data; var time: Int }

    var id: String
    var root: Data
    var own: KeyPair
    var theirs: Data?
    var sendKey: Data
    var receiveKey: Data?
    var sent = 0
    var received = 0
    /// Messages sent with the previous key pair.
    var before = 0
    var skipped: [Skipped] = []

    private static let maxSkipped = 1000
    private static let skippedAge = 30 * 24 * 3600

    /// own and theirs are the key pairs of the handshake. role is this phone's.
    init(own: KeyPair, theirs: Data, pairingKey: Data, role: String) throws {
        let a = (role == "a" ? own.pub : theirs).base64EncodedString()
        let b = (role == "a" ? theirs : own.pub).base64EncodedString()
        let auth = Sealed.hkdf(pairingKey, salt: Data(count: 32), info: "twopin2:auth", count: 32)
        let shared = Sealed.hkdf(try own.agree(theirs), salt: auth, info: "twopin2:session:\(a):\(b)", count: 64)
        let first = Data(shared.suffix(32)) // b can write before it has heard from a
        id = SHA256.hash(data: Data("twopin2:id:\(a):\(b)".utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
        root = Data(shared.prefix(32))
        self.own = own
        sendKey = first
        if role == "a" {
            self.own = KeyPair()
            self.theirs = theirs
            receiveKey = first
            sendKey = step(try self.own.agree(theirs))
        }
    }

    mutating func seal(_ plain: Data, role: String, mailID: String) throws -> Packet {
        let key = Self.messageKey(sendKey)
        let c = try Sealed.lock(plain, key: key, aad: Self.aad(role, mailID, id, own.pub, before, sent))
        let packet = Packet(k: "msg", n: .count(sent), s: id, p: own.pub, pn: before, c: c)
        sendKey = Self.nextKey(sendKey)
        sent += 1
        return packet
    }

    /// Throws if the message cannot be opened. This state stays as it was then.
    mutating func open(_ packet: Packet, role: String, mailID: String, now: Int) throws -> Data {
        guard let pub = packet.p, let pn = packet.pn, let c = packet.c, case .count(let n) = packet.n
        else { throw Problem("Damaged message") }
        let aad = Self.aad(role, mailID, id, pub, pn, n)

        if let i = skipped.firstIndex(where: { $0.pub == pub && $0.n == n }) {
            let plain = try Sealed.unlock(c, key: skipped[i].key, aad: aad)
            skipped.remove(at: i)
            return plain
        }
        var s = self
        if pub != theirs {
            try s.skip(to: pn, now)
            try s.turn(pub)
        }
        try s.skip(to: n, now)
        guard let key = s.receiveKey else { throw Problem("Damaged message") }
        let plain = try Sealed.unlock(c, key: Self.messageKey(key), aad: aad)
        s.receiveKey = Self.nextKey(key)
        s.received = n + 1
        s.skipped = s.skipped.filter { now - $0.time < Self.skippedAge }.suffix(Self.maxSkipped * 2)
        self = s
        return plain
    }

    private mutating func skip(to n: Int, _ now: Int) throws {
        guard var key = receiveKey, let theirs else { return }
        guard n >= received, n - received <= Self.maxSkipped else { throw Problem("Unexpected message number") }
        for i in received..<n {
            skipped.append(Skipped(pub: theirs, n: i, key: Self.messageKey(key), time: now))
            key = Self.nextKey(key)
        }
        receiveKey = key
        received = n
    }

    /// The other phone has a new key pair: both directions get new keys.
    private mutating func turn(_ pub: Data) throws {
        theirs = pub
        receiveKey = step(try own.agree(pub))
        own = KeyPair()
        sendKey = step(try own.agree(pub))
        before = sent
        sent = 0
        received = 0
    }

    private mutating func step(_ agreed: Data) -> Data {
        let out = Sealed.hkdf(agreed, salt: root, info: "twopin2:root", count: 64)
        root = Data(out.prefix(32))
        return Data(out.suffix(32))
    }

    private static func aad(_ role: String, _ mailID: String, _ id: String, _ pub: Data, _ pn: Int, _ n: Int) -> String {
        "twopin2:msg:\(role):\(mailID):\(id):\(pub.base64EncodedString()):\(pn):\(n)"
    }

    private static func messageKey(_ chain: Data) -> Data { hmac(chain, 1) }
    private static func nextKey(_ chain: Data) -> Data { hmac(chain, 2) }
    private static func hmac(_ key: Data, _ byte: UInt8) -> Data {
        Data(HMAC<SHA256>.authenticationCode(for: Data([byte]), using: SymmetricKey(data: key)))
    }
}

/// Agrees on a session. Only phone a starts one: a "start", b "reply". A phone b without a session sends "ask".
/// All packets are sealed with the pairing key, so nobody without the code can take part.
struct Keys: Codable {
    /// A handshake packet for the other phone. Uploaded again until it has done its job.
    struct Hello: Codable { var id: String; var packet: Packet; var epoch: String?; var uploaded = 0 }

    var session: Session?
    /// Still opens messages that were on their way when the session changed.
    var old: Session?
    /// Phone a: the key pair in the start that was not answered yet.
    var pending: KeyPair?
    var hello: Hello?
    /// Phone b: its newest request. Phone a: the newest one it has answered.
    var ask = ""
    /// Phone b: starts it has already answered.
    var answered: [Data] = []

    static func newID() -> String {
        (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
    }

    mutating func prepare(role: String) { if session == nil, hello == nil { renew(role: role) } }

    /// Requests a new session. broken is the session that no longer works, or empty if this phone has none.
    mutating func renew(role: String, broken: String = "") {
        if role == "a" {
            guard pending == nil else { return }
            let pair = KeyPair()
            pending = pair
            hello = Hello(id: Self.newID(), packet: Packet(k: "start", pub: pair.pub))
        } else if hello == nil {
            ask = Self.newID()
            hello = Hello(id: Self.newID(), packet: Packet(k: "ask", n: .name(ask), s: broken))
        }
    }

    /// Handles start, reply and ask.
    mutating func take(_ packet: Packet, pairingKey: Data, role: String) throws {
        switch packet.k {
        case "start":
            guard role == "b", let pub = packet.pub, !answered.contains(pub) else { return }
            let pair = KeyPair()
            let new = try Session(own: pair, theirs: pub, pairingKey: pairingKey, role: role)
            old = session
            session = new
            hello = Hello(id: Self.newID(), packet: Packet(k: "reply", pub: pair.pub, re: pub, n: .name(ask)))
            answered = (answered + [pub]).suffix(50)
        case "reply":
            guard role == "a", let pair = pending, packet.re == pair.pub, let pub = packet.pub else { return }
            let new = try Session(own: pair, theirs: pub, pairingKey: pairingKey, role: role)
            old = session
            session = new
            pending = nil
            hello = nil
            ask = packet.name
        case "ask":
            guard role == "a" else { return }
            if pending != nil {
                hello?.epoch = nil // the start may have been lost together with the other phone's data
                return
            }
            let broken = packet.s ?? ""
            if session == nil || (broken.isEmpty ? packet.name != ask : broken == session?.id) { renew(role: role) }
        default: break
        }
    }

    /// True for a message of a known session whose key was already used.
    func passed(_ packet: Packet) -> Bool {
        guard let s = [session, old].compactMap({ $0 }).first(where: { $0.id == packet.s }) else { return false }
        guard packet.p == s.theirs, case .count(let n) = packet.n else { return false }
        return n < s.received
    }

    /// role is the sender's. Nil means that the message belongs to a session this phone does not have.
    mutating func open(_ packet: Packet, role: String, mailID: String, now: Int) throws -> Data? {
        guard let id = packet.s else { return nil }
        if id == session?.id {
            let plain = try session!.open(packet, role: role, mailID: mailID, now: now)
            if role == "a" { hello = nil } // phone a uses the session, so phone b's reply has arrived
            return plain
        }
        if id == old?.id { return try old!.open(packet, role: role, mailID: mailID, now: now) }
        return nil
    }
}
