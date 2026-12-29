import PhotosUI
import SwiftUI

struct ChatView: View {
    @EnvironmentObject private var chat: Chat
    @EnvironmentObject private var sharer: Sharer
    @Environment(\.scenePhase) private var phase
    @State private var text = ""
    @State private var problem: String?
    @State private var picked: [PhotosPickerItem] = []
    @State private var preparing = false
    @State private var open: Media?
    @State private var showPins = false
    @State private var showGifs = false
    /// Where to scroll next, and the message that lights up after a jump.
    @State private var target: String?
    @State private var flash: String?
    /// Scrolled up, and whether something new arrived meanwhile.
    @State private var far = false
    @State private var atEnd = false
    @State private var fresh = false
    /// Runs while the list moves to the newest message.
    @State private var following: Task<Void, Never>?
    /// Width kept free on the right, on the iPhone Duo for the status bar.
    @State private var edge: CGFloat = 0
    @FocusState private var typing: Bool

    private var away: Bool { far && !atEnd && following == nil }

    private var peer: String { chat.peer ?? "Other phone" }

    var body: some View {
        ScrollViewReader { scroll in
            ScrollView {
                LazyVStack(spacing: 0) {
                    let all = chat.messages
                    let pinned = Set(chat.pinned.map(\.id))
                    let mine = chat.face(mine: true), theirs = chat.face(mine: false)
                    ForEach(Array(all.enumerated()), id: \.element.id) { i, m in
                        Entry(
                            all: all, index: i, name: m.mine ? sharer.name : peer, face: m.mine ? mine : theirs, pinned: pinned.contains(m.id),
                            edge: edge, flash: flash == m.id
                        ) {
                            typing = false
                            open = $0
                        }
                        .id(m.id)
                    }
                    // The heights of older messages are estimates, this one is certain.
                    Color.clear.frame(height: 1).onAppear { atEnd = true }.onDisappear { atEnd = false }
                }
                .padding(.vertical, 8)
                .onGeometryChange(for: Bool.self) { p in
                    guard let seen = p.bounds(of: .scrollView)?.height else { return false }
                    return p.frame(in: .scrollView).maxY - seen > 400
                } action: { far in
                    self.far = far
                    if !far { fresh = false }
                }
            }
            .defaultScrollAnchor(.bottom)
            .ignoresSafeArea(.container, edges: .trailing) // the rows react up to the edge of the screen
            .onGeometryChange(for: CGFloat.self) { $0.safeAreaInsets.trailing } action: { edge = $0 }
            .scrollDismissesKeyboard(.interactively)
            // Follows new messages, but not while older ones are being read.
            .onChange(of: chat.messages.last?.id) {
                guard let last = chat.messages.last else { return }
                if last.mine || !away { follow(scroll) } else { fresh = true }
            }
            .onChange(of: target) {
                guard let id = target else { return }
                target = nil
                scroll.scrollTo(id, anchor: .center)
                flash = id
                Task {
                    try? await Task.sleep(for: .seconds(0.1))
                    scroll.scrollTo(id, anchor: .center) // the heights above and below are known only now
                    try? await Task.sleep(for: .seconds(1.5))
                    withAnimation { if flash == id { flash = nil } }
                }
            }
            .overlay(alignment: .bottomTrailing) {
                if away {
                    Button(fresh ? "New messages below" : "Back to the newest message", systemImage: "arrow.down") {
                        follow(scroll)
                    }
                    .labelStyle(.iconOnly)
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(fresh ? Color.chatBack : Color.primary)
                    .frame(width: 44, height: 44)
                    .background(fresh ? Color.twoPin : Color.chatField, in: Circle())
                    .shadow(color: .black.opacity(0.15), radius: 3, y: 1)
                    .padding(16)
                }
            }
        }
        .overlay {
            if chat.messages.isEmpty {
                VStack(spacing: 12) {
                    Avatar(name: peer, mine: false, size: 72, face: chat.face(mine: false))
                    Text("This is the start of your chat with \(peer). It is end-to-end encrypted and stored only on your two phones.")
                        .foregroundStyle(.secondary).multilineTextAlignment(.center)
                }
                .padding(32)
            }
        }
        .safeAreaInset(edge: .bottom) {
            input.ignoresSafeArea(.container, edges: .trailing) // the iPhone Duo's status bar is further up
        }
        .background(Color.chatBack)
        .navigationTitle(peer)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Close") { chat.isOpen = false } }
            ToolbarItem(placement: .principal) {
                HStack(spacing: 8) {
                    Avatar(name: peer, mine: false, size: 28, face: chat.face(mine: false))
                    Text(peer).font(.headline).lineLimit(1)
                }
            }
            ToolbarItem(placement: .primaryAction) {
                Button("Pinned messages", systemImage: "pin") {
                    typing = false
                    showPins = true
                }
            }
        }
        .fullScreenCover(item: $open) { Viewer(media: $0) }
        .sheet(isPresented: $showPins) {
            PinnedView(name: { $0.mine ? sharer.name : peer }) { m in
                showPins = false
                target = m.id
            }
            .environmentObject(chat).tint(Color.twoPin)
        }
        .sheet(isPresented: $showGifs) {
            GifView { gif in
                attempt { try chat.send("", media: [gif]) }
                showGifs = false
            }
            .environmentObject(chat).tint(Color.twoPin)
        }
        .onChange(of: picked) { addPicked() }
        .onAppear { chat.visible = phase == .active }
        .onDisappear { chat.visible = false }
        .onChange(of: phase) { chat.visible = phase == .active }
    }

    private var input: some View {
        VStack(alignment: .leading, spacing: 6) {
            if !chat.ready {
                Text("Waiting for the other phone. Open the new TwoPin version there once, so that both can agree on their keys.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            if let problem = problem ?? chat.problem { Text(problem).font(.footnote).foregroundStyle(.red) }
            if !chat.drafts.isEmpty || preparing { drafts }
            HStack(alignment: .bottom, spacing: 8) {
                PhotosPicker(selection: $picked, maxSelectionCount: Chat.maxDrafts, matching: .images) {
                    Image(systemName: "plus.circle.fill").font(.system(size: 34)).symbolRenderingMode(.palette)
                        .foregroundStyle(Color.primary, Color.chatField)
                }
                .disabled(preparing)
                .accessibilityLabel("Add photos")
                HStack(alignment: .bottom, spacing: 6) {
                    TextField("Message \(peer)", text: $text, axis: .vertical).lineLimit(1...5).focused($typing)
                    Button("GIF") {
                        typing = false
                        showGifs = true
                    }
                    .font(.system(size: 14, weight: .heavy)).foregroundStyle(.secondary).padding(.vertical, 2)
                    .contentShape(Rectangle().inset(by: -10))
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 9)
                .background(Color.chatField, in: RoundedRectangle(cornerRadius: 20))
                .onChange(of: text) { problem = nil }
                Button("Send", systemImage: "arrow.up.circle.fill") {
                    attempt {
                        try chat.send(text, media: chat.drafts)
                        text = ""
                        chat.drafts = []
                    }
                }
                .labelStyle(.iconOnly)
                .font(.system(size: 34))
                .disabled(preparing || (text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && chat.drafts.isEmpty))
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
        .background(Color.chatBack)
    }

    /// Chosen photos above the text field, until they are sent.
    private var drafts: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                ForEach(chat.drafts, id: \.self) { m in
                    Picture(media: m).frame(width: 72, height: 72).clipShape(RoundedRectangle(cornerRadius: 8))
                        .overlay(alignment: .topTrailing) {
                            Button("Remove", systemImage: "xmark.circle.fill") {
                                chat.drafts.removeAll { $0 == m }
                                Files.delete(m.id ?? "")
                            }
                            .labelStyle(.iconOnly).font(.system(size: 22)).symbolRenderingMode(.palette)
                            .foregroundStyle(Color.chatBack, Color.primary)
                            .offset(x: 7, y: -7)
                        }
                }
                if preparing { ProgressView().padding(.horizontal, 12) }
            }
            .padding(.top, 7).padding(.trailing, 7)
        }
    }

    /// Twice, because several photos can arrive at once and their heights are known only when they are on screen.
    private func follow(_ scroll: ScrollViewProxy) {
        following?.cancel()
        following = Task {
            for _ in 0..<2 {
                if let last = chat.messages.last { withAnimation { scroll.scrollTo(last.id, anchor: .bottom) } }
                try? await Task.sleep(for: .seconds(0.4))
                if Task.isCancelled { return }
            }
            following = nil
        }
    }

    private func addPicked() {
        let items = picked
        guard !items.isEmpty else { return }
        picked = []
        preparing = true
        problem = nil
        Task {
            for item in items {
                guard chat.drafts.count < Chat.maxDrafts else {
                    problem = "Up to \(Chat.maxDrafts) photos at a time."
                    break
                }
                do {
                    guard let data = try await item.loadTransferable(type: Data.self) else { throw Problem("This photo cannot be opened.") }
                    chat.drafts.append(try await Task.detached { try Files.prepare(data) }.value)
                } catch { problem = (error as? Problem)?.text ?? "This photo cannot be opened." }
            }
            preparing = false
        }
    }

    private func attempt(_ work: () throws -> Void) {
        do { try work() } catch { problem = error.localizedDescription }
    }
}

/// Messages of one person within five minutes share one avatar, name and time.
private struct Entry: View {
    let all: [Message]
    let index: Int
    let name: String
    let face: String?
    let pinned: Bool
    let edge: CGFloat
    let flash: Bool
    let open: (Media) -> Void
    @EnvironmentObject private var chat: Chat

    private var message: Message { all[index] }

    private func newDay(_ i: Int) -> Bool { i == 0 || !Calendar.current.isDate(all[i].date, inSameDayAs: all[i - 1].date) }
    private func starts(_ i: Int) -> Bool {
        newDay(i) || all[i].mine != all[i - 1].mine || all[i].time - all[i - 1].time > 300
    }

    var body: some View {
        let first = starts(index)
        VStack(spacing: 0) {
            if newDay(index) {
                HStack(spacing: 8) {
                    line
                    Text(message.date.formatted(date: .long, time: .omitted)).font(.caption).foregroundStyle(.secondary).fixedSize()
                    line
                }
                .padding([.horizontal, .top], 16)
                .padding(.trailing, edge)
            }
            HStack(alignment: .top, spacing: 12) {
                if first { Avatar(name: name, mine: message.mine, size: 40, face: face) } else { Color.clear.frame(width: 40, height: 1) }
                VStack(alignment: .leading, spacing: 2) {
                    if first {
                        HStack(alignment: .firstTextBaseline, spacing: 8) {
                            Text(name).fontWeight(.semibold).lineLimit(1)
                            Text(message.date.formatted(date: .omitted, time: .shortened) + (message.mine ? " · \(message.status)" : ""))
                                .font(.caption).foregroundStyle(.secondary).lineLimit(1).layoutPriority(1)
                        }
                    }
                    VStack(alignment: .leading, spacing: 2) {
                        if !message.text.isEmpty { Text(message.text) }
                        if let media = message.media {
                            Button { if message.file == nil { open(media) } } label: {
                                Picture(media: media, file: message.file)
                                    .frame(width: media.preview.width, height: media.preview.height)
                                    .clipShape(RoundedRectangle(cornerRadius: 8))
                            }
                            .buttonStyle(.plain)
                            .padding(.vertical, 3)
                        }
                    }
                    .overlay(alignment: .topLeading) {
                        if pinned {
                            // In the gap beside the message, so that the text does not move.
                            Image(systemName: "pin.fill").font(.system(size: 11)).foregroundStyle(Color.twoPin)
                                .frame(width: 12, height: 20).offset(x: -14)
                                .accessibilityLabel("Pinned")
                        }
                    }
                    // Shown on its own only where it differs from the line above the group.
                    if message.mine, !first, let top = (0...index).last(where: starts), all[top].status != message.status {
                        Text(message.status).font(.caption).foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.horizontal, 16)
            .padding(.trailing, edge)
            .padding(.top, first ? 16 : 3)
            // Holding works anywhere in the row, not only on the text.
            .contentShape(Rectangle())
            // Not see-through, so that the row stands out while iOS dims the rest behind the menu.
            .background(Color.twoPin.opacity(flash ? 0.18 : 0))
            .background(Color.chatBack)
            .contextMenu { menu }
        }
    }

    @ViewBuilder private var menu: some View {
        if !message.text.isEmpty { Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = message.text } }
        Button(pinned ? "Unpin" : "Pin", systemImage: pinned ? "pin.slash" : "pin") { chat.pin(message, !pinned) }
    }

    private var line: some View { Rectangle().fill(Color(uiColor: .separator)).frame(height: 0.5) }
}

private extension Message {
    var status: String { delivered ? "Delivered" : epoch != nil ? "Sent" : "Waiting to send" }
}

extension Color {
    private static func pair(_ light: UInt32, _ dark: UInt32) -> Color {
        Color(uiColor: UIColor { traits in
            let c = traits.userInterfaceStyle == .dark ? dark : light
            return UIColor(
                red: CGFloat(c >> 16 & 255) / 255, green: CGFloat(c >> 8 & 255) / 255, blue: CGFloat(c & 255) / 255, alpha: 1
            )
        })
    }
    static let chatBack = pair(0xFFFFFF, 0x313338)
    static let chatField = pair(0xEBEDEF, 0x3F4248)
}
