import SwiftUI

struct ChatView: View {
    @EnvironmentObject private var chat: Chat
    @EnvironmentObject private var sharer: Sharer
    @Environment(\.scenePhase) private var phase
    @State private var text = ""
    @State private var problem: String?

    private var peer: String { chat.peer ?? "Other phone" }

    var body: some View {
        ScrollViewReader { scroll in
            ScrollView {
                LazyVStack(spacing: 0) {
                    let all = chat.messages
                    ForEach(Array(all.enumerated()), id: \.element.id) { i, m in
                        Entry(all: all, index: i, name: m.mine ? sharer.name : peer).id(m.id)
                    }
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
            }
            .defaultScrollAnchor(.bottom)
            .scrollDismissesKeyboard(.interactively)
            .onChange(of: chat.messages.last?.id) { _, last in
                if let last { withAnimation { scroll.scrollTo(last, anchor: .bottom) } }
            }
        }
        .overlay {
            if chat.messages.isEmpty {
                VStack(spacing: 12) {
                    Avatar(name: peer, mine: false, size: 72)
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
        }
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
            HStack(alignment: .bottom, spacing: 8) {
                TextField("Message \(peer)", text: $text, axis: .vertical)
                    .lineLimit(1...5)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(Color.chatField, in: RoundedRectangle(cornerRadius: 20))
                    .onChange(of: text) { problem = nil }
                Button("Send", systemImage: "arrow.up.circle.fill") {
                    attempt {
                        try chat.send(text)
                        text = ""
                    }
                }
                .labelStyle(.iconOnly)
                .font(.system(size: 34))
                .disabled(text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
        .background(Color.chatBack)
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

    private var message: Message { all[index] }

    private func newDay(_ i: Int) -> Bool { i == 0 || !Calendar.current.isDate(all[i].date, inSameDayAs: all[i - 1].date) }
    private func starts(_ i: Int) -> Bool {
        newDay(i) || all[i].mine != all[i - 1].mine || all[i].time - all[i - 1].time > 300
    }

    var body: some View {
        let first = starts(index)
        VStack(spacing: 16) {
            if newDay(index) {
                HStack(spacing: 8) {
                    line
                    Text(message.date.formatted(date: .long, time: .omitted)).font(.caption).foregroundStyle(.secondary).fixedSize()
                    line
                }
            }
            HStack(alignment: .top, spacing: 12) {
                if first { Avatar(name: name, mine: message.mine, size: 40) } else { Color.clear.frame(width: 40, height: 1) }
                VStack(alignment: .leading, spacing: 2) {
                    if first {
                        HStack(alignment: .firstTextBaseline, spacing: 8) {
                            Text(name).fontWeight(.semibold).lineLimit(1)
                            Text(message.date.formatted(date: .omitted, time: .shortened) + (message.mine ? " · \(message.status)" : ""))
                                .font(.caption).foregroundStyle(.secondary).lineLimit(1).layoutPriority(1)
                        }
                    }
                    Text(message.text)
                        .contextMenu { Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = message.text } }
                    // Shown on its own only where it differs from the line above the group.
                    if message.mine, !first, let top = (0...index).last(where: starts), all[top].status != message.status {
                        Text(message.status).font(.caption).foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .padding(.top, first ? 16 : 3)
    }

    private var line: some View { Rectangle().fill(Color(uiColor: .separator)).frame(height: 0.5) }
}

private struct Avatar: View {
    let name: String
    let mine: Bool
    let size: CGFloat

    var body: some View {
        Text(name.prefix(1).uppercased())
            .font(.system(size: size * 0.45, weight: .semibold))
            .foregroundStyle(.white)
            .frame(width: size, height: size)
            .background(mine ? Color(red: 0.345, green: 0.396, blue: 0.949) : Color(red: 0.04, green: 0.48, blue: 0.46), in: Circle())
            .accessibilityHidden(true)
    }
}

private extension Message {
    var status: String { delivered ? "Delivered" : epoch != nil ? "Sent" : "Waiting to send" }
}

private extension Color {
    static func pair(_ light: UInt32, _ dark: UInt32) -> Color {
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
