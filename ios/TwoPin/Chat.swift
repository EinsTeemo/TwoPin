import BackgroundTasks
import os
import UIKit
import UserNotifications

struct Message: Codable, Identifiable, Equatable {
    var id: String
    var mine: Bool
    var text: String
    var time: Int
    /// The server run that holds this message, or nil while it was not uploaded.
    var epoch: String?
    var uploaded = 0
    var delivered = false
    /// The encrypted form, kept until the message was delivered, and the session it belongs to.
    var blob: String?
    var session: String?
    /// A kind of Mail. Only Mail.text (or nil, in older files) appears in the chat.
    var kind: String?
    var media: Media?
    /// Whether the photo or GIF of this message is on this phone.
    var file: FileState?
    /// For Mail.pin: the message, and whether it is pinned.
    var ref: String?
    var on: Bool?

    enum FileState: String, Codable { case loading, gone }

    var hidden: Bool { kind != nil && kind != Mail.text }
    /// One line for notifications and lists.
    var summary: String { text.isEmpty ? (media?.isGif == true ? "Sent a GIF" : "Sent a photo") : text }
    /// What a hidden message is about. Only the newest one about the same thing counts.
    fileprivate var slot: String { "\(kind ?? "") \(kind == Mail.face ? "\(mine)" : ref ?? "")" }

    var date: Date { Date(timeIntervalSince1970: Double(time)) }
}

/// The chat. Messages are stored only on the two phones. The server keeps a message until the other phone has
/// stored it; that phone then confirms it with an encrypted receipt and removes it from the server.
@MainActor
final class Chat: ObservableObject {
    static let shared = Chat()
    nonisolated static let taskID = "app.twopin.duo.messages"

    private struct Saved: Codable {
        var messages: [Message] = []
        var unread = 0
        // Optional, because older files do not have them.
        var keys: Keys?
        var peer: String?
    }

    @Published private var saved = Saved()
    @Published private(set) var problem: String?
    @Published var isOpen = false
    var messages: [Message] { saved.messages.filter { !$0.hidden } }
    /// Newest pin first.
    var pinned: [Message] {
        let pins = saved.messages.filter { $0.kind == Mail.pin && $0.on == true }.sorted { $0.time > $1.time }
        return pins.compactMap { p in saved.messages.first { $0.id == p.ref } }
    }
    /// The profile photo of this person, a file in Files.
    func face(mine: Bool) -> String? {
        saved.messages.last { $0.kind == Mail.face && $0.mine == mine }.flatMap { $0.file == nil ? $0.media?.id : nil }
    }
    var gifKey: String? { saved.messages.last { $0.kind == Mail.key }.flatMap { $0.text.isEmpty ? nil : $0.text } }
    /// Photos chosen but not sent yet.
    @Published var drafts: [Media] = []
    static let maxDrafts = 5
    var unread: Int { saved.unread }
    /// The name of the other person, also for times when that phone shares no location.
    var peer: String? { saved.peer }
    /// Both phones have agreed on keys.
    var ready: Bool { saved.keys?.session != nil }

    /// ntfy shows an alert when TwoPin itself is closed. The other phone learns this with every message.
    @Published var ntfy = UserDefaults.standard.bool(forKey: "ntfy") {
        didSet {
            UserDefaults.standard.set(ntfy, forKey: "ntfy")
            announce = true
            inBackground { await self.attempt { try await self.tellAlerts() } }
        }
    }
    private var announce = false

    /// True while the chat is on the screen.
    var visible = false { didSet { if visible { markRead() } } }

    private let log = Logger(subsystem: "app.twopin.duo", category: "chat")
    private let file = URL.applicationSupportDirectory.appending(path: "chat.json")
    private var loaded = false
    private var pushing = false
    private var pulling: Task<String?, Error>?
    /// A conversation is going on: a message was sent or received in the last ten minutes.
    private var lastActivity = Date.distantPast
    private var nextFollow = Date.distantPast

    private static let resendAfter = 7 * 24 * 3600 // the server forgets undelivered messages after this time

    private init() { try? load() }

    // MARK: Actions of the user

    /// The text goes with the first of the photos.
    func send(_ text: String, media: [Media] = []) throws {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        var new = media.map { own("", media: $0) }
        if new.isEmpty { new = [own(text)] } else { new[0].text = text }
        guard try JSONEncoder().encode(content(new[0])).count <= Sealed.maxMail else { throw Problem("This message is too long.") }
        try add(new)
        lastActivity = Date()
    }

    /// The photo beside the own messages, on both phones. Nil removes it.
    func setFace(_ media: Media?) throws { try add([own("", kind: Mail.face, media: media)]) }

    /// Pins are the same on both phones.
    func pin(_ m: Message, _ on: Bool) {
        var pin = own("", kind: Mail.pin)
        pin.ref = m.id
        pin.on = on
        try? add([pin])
    }

    /// The key for the GIF search. The other phone gets it too, so that it has to be entered only once.
    func setGifKey(_ key: String) throws { try add([own(key, kind: Mail.key)]) }

    private func own(_ text: String, kind: String? = nil, media: Media? = nil) -> Message {
        Message(id: Self.newID(), mine: true, text: text, time: Int(Date().timeIntervalSince1970), kind: kind, media: media)
    }

    private func add(_ new: [Message]) throws {
        guard let pairing = Sharer.shared.pairing else { return }
        try change { s in
            for var m in new {
                // Later than what it replaces, even if the clocks of the phones differ.
                if m.hidden, let old = s.messages.filter({ $0.hidden && $0.slot == m.slot }).map(\.time).max() { m.time = max(m.time, old + 1) }
                s.messages.append(m)
            }
            s.messages = Self.newest(s.messages)
        }
        inBackground { await self.attempt { try await self.push(pairing) } }
    }

    private static func newest(_ all: [Message]) -> [Message] {
        let last = Dictionary(grouping: all.filter(\.hidden), by: \.slot).values
            .compactMap { $0.max { ($0.time, $0.id) < ($1.time, $1.id) }?.id }
        return all.filter { !$0.hidden || last.contains($0.id) }
    }

    func meet(_ name: String) {
        if !name.isEmpty, name != peer { try? change { $0.peer = name } }
    }

    /// Unpairing: nothing stays on this phone, and what still waits on the server is removed.
    func forget(_ pairing: Pairing) {
        pulling?.cancel()
        try? FileManager.default.removeItem(at: file)
        saved = Saved()
        drafts = []
        Files.keepOnly([])
        problem = nil
        isOpen = false
        UserDefaults.standard.removeObject(forKey: "ntfy") // the next pairing has a different topic
        ntfy = false
        clearNotifications()
        Task { try? await Api.clearMail(pairing) }
    }

    private func markRead() {
        clearNotifications()
        if unread > 0 { try? change { $0.unread = 0 } }
    }

    // MARK: Exchange with the server

    /// Runs while the app is on the screen. New messages arrive at once.
    func follow() async {
        Task { _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) }
        // A request from before the app was suspended may be dead.
        pulling?.cancel()
        while !Task.isCancelled {
            let ok = await attempt { try await self.exchange(wait: 25) }
            try? await Task.sleep(for: .seconds(ok ? 0.5 : 15))
        }
    }

    /// One look at the mailbox from the background.
    func check() async { await attempt { try await self.exchange(wait: 0) } }

    func checkInBackground() { inBackground { await self.check() } }

    /// Called every few seconds while the app is awake. During a conversation the server is asked to answer as
    /// soon as a message arrives. Otherwise messages are fetched together with the next position.
    func followConversation() {
        guard -lastActivity.timeIntervalSinceNow < 600, pulling == nil, Date() >= nextFollow,
              UIApplication.shared.applicationState == .background else { return }
        nextFollow = Date().addingTimeInterval(5)
        Task {
            if !(await attempt { try await self.exchange(wait: 25) }) { nextFollow = Date().addingTimeInterval(30) }
        }
    }

    nonisolated static func scheduleCheck() {
        let request = BGAppRefreshTaskRequest(identifier: taskID)
        request.earliestBeginDate = Date().addingTimeInterval(15 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    /// Asks iOS for the seconds needed to finish, even if the app leaves the screen.
    private func inBackground(_ work: @escaping () async -> Void) {
        let task = UIApplication.shared.beginBackgroundTask()
        Task {
            await work()
            UIApplication.shared.endBackgroundTask(task)
        }
    }

    @discardableResult
    private func attempt(_ work: () async throws -> Void) async -> Bool {
        do {
            try await work()
            if problem != nil { problem = nil }
            return true
        } catch {
            if !(error is CancellationError), (error as? URLError)?.code != .cancelled {
                log.error("Message exchange failed")
                problem = error is URLError ? "No connection to the server" : error.localizedDescription
            }
            return false
        }
    }

    private func exchange(wait: Int) async throws {
        guard let pairing = Sharer.shared.pairing else { return }
        try load()
        if !ready, saved.keys?.hello == nil {
            try change { s in
                var keys = s.keys ?? Keys()
                keys.prepare(role: pairing.role)
                s.keys = keys
            }
        }
        // What the server does not take must not keep this phone from receiving.
        var refused: Problem?
        do {
            try await push(pairing)
            try await tellAlerts()
        } catch let error as Problem {
            refused = error
            problem = error.text
        }
        guard pulling == nil else {
            if let refused { throw refused }
            return
        }
        let task = Task { try await self.pull(pairing, wait: wait) }
        pulling = task
        defer { pulling = nil }
        let epoch = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
        // After a restart the server has lost waiting messages.
        if let epoch { try await push(pairing, knownEpoch: epoch) }
        if let refused { throw refused }
    }

    /// Uploads new messages, and undelivered ones that the server no longer has.
    private func push(_ pairing: Pairing, knownEpoch: String? = nil) async throws {
        guard !pushing else { return } // the running upload also takes messages added in the meantime
        pushing = true
        defer { pushing = false }
        var epoch = knownEpoch
        var refused: Error?
        var skipped = Set<String>()
        while true {
            let now = Int(Date().timeIntervalSince1970)
            func due(_ at: String?, _ uploaded: Int) -> Bool {
                at == nil || (epoch != nil && at != epoch) || now - uploaded > Self.resendAfter
            }

            if let hello = saved.keys?.hello, due(hello.epoch, hello.uploaded) {
                let blob = try Sealed.wrap(hello.packet, key: pairing.key, role: pairing.role, id: hello.id)
                epoch = try await Api.putMail(pairing, id: hello.id, blob: blob, alert: false)
                guard Sharer.shared.pairing == pairing else { return }
                if saved.keys?.hello?.id == hello.id {
                    try change { s in
                        s.keys?.hello?.epoch = epoch
                        s.keys?.hello?.uploaded = now
                    }
                }
                continue
            }
            // The text waits until both phones have agreed on keys.
            guard let session = saved.keys?.session, let m = saved.messages.first(where: {
                $0.mine && !$0.delivered && !skipped.contains($0.id) && ($0.session != session.id || due($0.epoch, $0.uploaded))
            }) else {
                if let refused { throw refused }
                return
            }
            guard m.session == session.id, let blob = m.blob else {
                var next = session
                let blob = try seal(content(m), &next, pairing, m.id)
                try change { s in
                    s.keys?.session = next
                    guard let i = s.messages.firstIndex(where: { $0.id == m.id }) else { return }
                    s.messages[i].blob = blob
                    s.messages[i].session = session.id
                    s.messages[i].epoch = nil
                }
                continue
            }
            // The photo first, so that it is there when the message arrives.
            var photoEpoch: String?
            if let photo = m.media, let id = photo.id, Files.has(id) {
                do {
                    let data = try await Task.detached { try Sealed.lockFile(Data(contentsOf: Files.of(id)), photo) }.value
                    photoEpoch = try await Api.putFile(pairing, id: id, data: data)
                } catch let error as Problem {
                    refused = error // other messages can go on
                    skipped.insert(m.id)
                    continue
                }
                guard Sharer.shared.pairing == pairing else { return }
            }
            epoch = try await Api.putMail(pairing, id: m.id, blob: blob, alert: false)
            guard Sharer.shared.pairing == pairing else { return }
            try change { s in
                guard let i = s.messages.firstIndex(where: { $0.id == m.id && $0.blob == blob }) else { return }
                // If the server restarted between the two, the photo is lost and both are sent again.
                s.messages[i].epoch = photoEpoch ?? epoch
                s.messages[i].uploaded = now
            }
        }
    }

    private func pull(_ pairing: Pairing, wait: Int) async throws -> String? {
        let box = try await Api.fetchMail(pairing, wait: wait)
        guard Sharer.shared.pairing == pairing else { return nil } // unpaired in the meantime
        let known = Set(saved.messages.map(\.id))
        var stored: [String] = [], finished: [String] = [], new: [Message] = []
        var photos: [String: Media] = [:]
        var delivered = Set<String>()
        var sender = peer ?? "TwoPin"
        var unreadable = false, alerted = false
        var keys = saved.keys ?? Keys()
        var changed = false
        let now = Int(Date().timeIntervalSince1970)
        for envelope in box.m {
            guard let packet = try? Sealed.unwrap(
                Packet.self, envelope.d, key: pairing.key, role: pairing.partnerRole, id: envelope.id
            ) else {
                unreadable = true
                continue
            }
            let mail: Mail
            do {
                guard packet.k == "msg" else {
                    try keys.take(packet, pairingKey: pairing.key, role: pairing.role)
                    changed = true
                    finished.append(envelope.id)
                    continue
                }
                guard let plain = try keys.open(packet, role: pairing.partnerRole, mailID: envelope.id, now: now) else {
                    // Its session is gone. The sender encrypts it again once both have a new one.
                    finished.append(envelope.id)
                    continue
                }
                changed = true
                mail = try JSONDecoder().decode(Mail.self, from: plain)
            } catch {
                // A second copy is normal after a broken connection. Anything else means that the keys no longer match.
                if known.contains(envelope.id) {
                    stored.append(envelope.id)
                } else {
                    if !keys.passed(packet) {
                        log.error("New keys needed")
                        keys.renew(role: pairing.role, broken: packet.s ?? "")
                        changed = true
                    }
                    finished.append(envelope.id)
                }
                continue
            }
            if [Mail.text, Mail.face, Mail.pin, Mail.key].contains(mail.kind), let time = mail.ts {
                let media = mail.media.flatMap { $0.isValid ? $0 : nil }
                if media?.id != nil { photos[envelope.id] = media }
                stored.append(envelope.id)
                sender = mail.from ?? sender
                if !known.contains(envelope.id) {
                    new.append(Message(
                        id: envelope.id, mine: false, text: mail.text ?? "", time: time, kind: mail.kind, media: media,
                        file: media?.id == nil ? nil : .loading, ref: mail.ref, on: mail.on
                    ))
                    alerted = alerted || envelope.p == true
                }
            } else {
                if mail.kind == Mail.got { delivered.formUnion(mail.ids ?? []) }
                finished.append(envelope.id)
            }
        }
        new.sort { $0.time < $1.time }
        // Saved first. Only then may the server forget them.
        // New keys can mean that the other phone lost its data. It gets the profile photo and the key again.
        let again = saved.keys?.session != nil && keys.session?.id != saved.keys?.session?.id
        if ntfy, keys.session?.id != saved.keys?.session?.id { announce = true } // the other phone may be new
        if changed || !new.isEmpty {
            try change { s in
                s.keys = keys
                for i in s.messages.indices where s.messages[i].mine && delivered.contains(s.messages[i].id) {
                    s.messages[i].delivered = true
                    s.messages[i].blob = nil
                }
                if again {
                    for i in s.messages.indices where s.messages[i].mine && [Mail.face, Mail.key].contains(s.messages[i].kind) {
                        s.messages[i].delivered = false
                        s.messages[i].blob = nil
                        s.messages[i].epoch = nil
                    }
                }
                s.messages = Self.newest(s.messages + new)
                if !new.isEmpty { s.peer = sender }
                s.unread = visible ? 0 : s.unread + new.filter { !$0.hidden }.count
            }
        }
        if let last = new.last(where: { !$0.hidden }) {
            lastActivity = Date()
            if !visible { notify(sender, last.summary, silent: alerted && ntfy) }
        }
        let current = Dictionary(saved.messages.filter { !$0.mine }.map { ($0.id, $0) }) { a, _ in a }
        for (id, m) in current where m.media?.id != nil { photos[id] = m.media }
        let plain = stored.filter { photos[$0] == nil }
        for start in stride(from: 0, to: plain.count, by: 100) {
            try await confirmUnlessFull(Array(plain[start..<min(start + 100, plain.count)]), pairing)
        }
        for id in plain + finished { try await Api.removeMail(pairing, id: id) }
        // Photos come last, as they take longest. Until one is stored, it stays on the server with its message.
        for id in stored {
            guard let photo = photos[id], let name = photo.id else { continue }
            if current[id] != nil, !Files.has(name) {
                let data = try await Api.fetchFile(pairing, id: name)
                guard Sharer.shared.pairing == pairing else { return nil }
                // If it is damaged, asking again would not help.
                let open = await Task.detached { data.flatMap { try? Sealed.unlockFile($0, photo) } }.value
                guard Sharer.shared.pairing == pairing else { return nil }
                if let open { try Files.write(name, open) }
                try change { s in
                    if let i = s.messages.firstIndex(where: { $0.id == id }) { s.messages[i].file = open == nil ? .gone : nil }
                }
            }
            try await Api.removeFile(pairing, id: name)
            try await confirmUnlessFull([id], pairing)
            try await Api.removeMail(pairing, id: id)
        }
        if unreadable { throw Problem("The other phone uses a different pairing code or TwoPin version.") }
        return box.e
    }

    /// A full mailbox of the other phone must not block this one.
    private func confirmUnlessFull(_ ids: [String], _ pairing: Pairing) async throws {
        do { try await confirm(ids, pairing) } catch let error as Problem where error.code == 507 {}
    }

    /// The new state is stored before the receipt is sent, so that no key is ever used twice.
    private func confirm(_ ids: [String], _ pairing: Pairing) async throws {
        guard var session = saved.keys?.session else { return }
        let id = Self.newID()
        let blob = try seal(Mail(kind: Mail.got, ids: ids, push: ntfy), &session, pairing, id)
        try change { $0.keys?.session = session }
        _ = try await Api.putMail(pairing, id: id, blob: blob, alert: false)
    }

    /// An empty receipt carries a changed alert setting to the other phone.
    private func tellAlerts() async throws {
        guard announce, ready, let pairing = Sharer.shared.pairing else { return }
        announce = false
        do { try await confirm([], pairing) } catch {
            announce = true
            throw error
        }
    }

    // MARK: Helpers

    private func content(_ m: Message) -> Mail {
        Mail(
            kind: m.kind ?? Mail.text, from: Sharer.shared.name, text: m.text, ts: m.time,
            media: m.media, ref: m.ref, on: m.on, push: ntfy
        )
    }

    private func seal(_ mail: Mail, _ session: inout Session, _ p: Pairing, _ id: String) throws -> String {
        let packet = try session.seal(JSONEncoder().encode(mail), role: p.role, mailID: id)
        return try Sealed.wrap(packet, key: p.key, role: p.role, id: id)
    }

    private static func newID() -> String { Keys.newID() }

    /// Fails while the phone was not unlocked since its last restart. The file must not be replaced then.
    private func load() throws {
        guard !loaded else { return }
        if FileManager.default.fileExists(atPath: file.path) {
            let data = try Data(contentsOf: file)
            if let old = try? JSONDecoder().decode(Saved.self, from: data) {
                saved = old
            } else {
                try FileManager.default.moveItem(
                    at: file, to: file.deletingLastPathComponent().appending(path: "chat-damaged-\(Self.newID()).json")
                )
            }
        }
        loaded = true
        Files.keepOnly(Set(saved.messages.compactMap { $0.media?.id }))
    }

    /// Writes the file before the new state counts. Encrypted by iOS and left out of backups.
    private func change(_ edit: (inout Saved) -> Void) throws {
        try load()
        var next = saved
        edit(&next)
        try FileManager.default.createDirectory(at: .applicationSupportDirectory, withIntermediateDirectories: true)
        try JSONEncoder().encode(next).write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var target = file
        try? target.setResourceValues(values)
        // Files of replaced profile photos.
        let used = Set(next.messages.compactMap { $0.media?.id })
        for id in saved.messages.compactMap({ $0.media?.id }) where !used.contains(id) { Files.delete(id) }
        saved = next
    }

    private func notify(_ sender: String, _ text: String, silent: Bool) {
        let content = UNMutableNotificationContent()
        content.title = sender
        content.body = text
        content.sound = silent ? nil : .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "message", content: content, trigger: nil))
    }

    private func clearNotifications() {
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ["message"])
    }
}
