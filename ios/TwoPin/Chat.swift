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
        /// Received messages that were deleted here. A repeated delivery must not bring them back.
        var deleted: [String] = []
    }

    @Published private var saved = Saved()
    @Published private(set) var problem: String?
    @Published var isOpen = false
    var messages: [Message] { saved.messages }
    var unread: Int { saved.unread }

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
    private static let maxBlob = 7900

    private init() { try? load() }

    // MARK: Actions of the user

    func send(_ text: String) throws {
        guard let pairing = Sharer.shared.pairing else { return }
        let message = Message(
            id: Self.newID(), mine: true, text: text.trimmingCharacters(in: .whitespacesAndNewlines),
            time: Int(Date().timeIntervalSince1970)
        )
        guard try seal(message, pairing).count <= Self.maxBlob else { throw Problem("This message is too long.") }
        try change { $0.messages.append(message) }
        lastActivity = Date()
        inBackground { await self.attempt { try await self.push(pairing) } }
    }

    func deleteAll() throws {
        try change {
            $0.deleted = Array(($0.deleted + $0.messages.filter { !$0.mine }.map(\.id)).suffix(5000))
            $0.messages = []
            $0.unread = 0
        }
    }

    /// Unpairing: nothing stays on this phone, and what still waits on the server is removed.
    func forget(_ pairing: Pairing) {
        pulling?.cancel()
        try? FileManager.default.removeItem(at: file)
        saved = Saved()
        problem = nil
        isOpen = false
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
        try await push(pairing)
        guard pulling == nil else { return }
        let task = Task { try await self.pull(pairing, wait: wait) }
        pulling = task
        defer { pulling = nil }
        let epoch = try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
        // After a restart the server has lost waiting messages.
        if let epoch { try await push(pairing, knownEpoch: epoch) }
    }

    /// Uploads new messages, and undelivered ones that the server no longer has.
    private func push(_ pairing: Pairing, knownEpoch: String? = nil) async throws {
        guard !pushing else { return } // the running upload also takes messages added in the meantime
        pushing = true
        defer { pushing = false }
        var epoch = knownEpoch
        while true {
            let now = Int(Date().timeIntervalSince1970)
            guard let m = messages.first(where: {
                $0.mine && !$0.delivered
                    && ($0.epoch == nil || (epoch != nil && $0.epoch != epoch) || now - $0.uploaded > Self.resendAfter)
            }) else { return }
            epoch = try await Api.putMail(pairing, id: m.id, blob: seal(m, pairing))
            guard Sharer.shared.pairing == pairing else { return }
            try change { s in
                guard let i = s.messages.firstIndex(where: { $0.id == m.id }) else { return }
                s.messages[i].epoch = epoch
                s.messages[i].uploaded = now
            }
        }
    }

    private func pull(_ pairing: Pairing, wait: Int) async throws -> String? {
        let box = try await Api.fetchMail(pairing, wait: wait)
        guard Sharer.shared.pairing == pairing else { return nil } // unpaired in the meantime
        let known = Set(messages.map(\.id) + saved.deleted)
        var stored: [String] = [], finished: [String] = [], new: [Message] = []
        var delivered = Set<String>()
        var sender = "TwoPin"
        var unreadable = false
        for envelope in box.m {
            guard let mail = try? Sealed.openMail(
                envelope.d, key: pairing.key, role: pairing.partnerRole, id: envelope.id
            ) else {
                unreadable = true
                continue
            }
            if mail.kind == Mail.text, let text = mail.text, let time = mail.ts {
                stored.append(envelope.id)
                sender = mail.from ?? sender
                if !known.contains(envelope.id) { new.append(Message(id: envelope.id, mine: false, text: text, time: time)) }
            } else {
                if mail.kind == Mail.got { delivered.formUnion(mail.ids ?? []) }
                finished.append(envelope.id)
            }
        }
        new.sort { $0.time < $1.time }
        // Saved first. Only then may the server forget them.
        if !new.isEmpty || !delivered.isEmpty {
            try change { s in
                for i in s.messages.indices where s.messages[i].mine && delivered.contains(s.messages[i].id) {
                    s.messages[i].delivered = true
                }
                s.messages += new
                s.unread = visible ? 0 : s.unread + new.count
            }
        }
        if let last = new.last {
            lastActivity = Date()
            if !visible { notify(sender, last.text) }
        }
        for start in stride(from: 0, to: stored.count, by: 100) {
            let id = Self.newID()
            let receipt = Mail(kind: Mail.got, ids: Array(stored[start..<min(start + 100, stored.count)]))
            do {
                let blob = try Sealed.sealMail(receipt, key: pairing.key, role: pairing.role, id: id)
                _ = try await Api.putMail(pairing, id: id, blob: blob)
            } catch let error as Problem where error.code == 507 {} // a full mailbox must not block this one
        }
        for id in stored + finished { try await Api.removeMail(pairing, id: id) }
        if unreadable { throw Problem("A message was encrypted with a different pairing code.") }
        return box.e
    }

    // MARK: Helpers

    private func seal(_ m: Message, _ p: Pairing) throws -> String {
        let mail = Mail(kind: Mail.text, from: Sharer.shared.name, text: m.text, ts: m.time)
        return try Sealed.sealMail(mail, key: p.key, role: p.role, id: m.id)
    }

    private static func newID() -> String {
        (0..<16).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
    }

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
        saved = next
    }

    private func notify(_ sender: String, _ text: String) {
        let content = UNMutableNotificationContent()
        content.title = sender
        content.body = text
        content.sound = .default
        UNUserNotificationCenter.current().add(UNNotificationRequest(identifier: "message", content: content, trigger: nil))
    }

    private func clearNotifications() {
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: ["message"])
    }
}
