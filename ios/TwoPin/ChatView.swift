import SwiftUI

struct ChatView: View {
    let name: String?
    @EnvironmentObject private var chat: Chat
    @Environment(\.scenePhase) private var phase
    @State private var text = ""
    @State private var problem: String?
    @State private var confirmDelete = false

    var body: some View {
        ScrollViewReader { scroll in
            ScrollView {
                LazyVStack(spacing: 8) {
                    ForEach(chat.messages) { Bubble(message: $0).id($0.id) }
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
                ContentUnavailableView(
                    "No messages yet", systemImage: "lock.fill",
                    description: Text("They are end-to-end encrypted and stored only on your two phones.")
                )
            }
        }
        .safeAreaInset(edge: .bottom) {
            input.ignoresSafeArea(.container, edges: .trailing) // the iPhone Duo's status bar is further up
        }
        .navigationTitle(name ?? "Messages")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("Close") { chat.isOpen = false } }
            if !chat.messages.isEmpty {
                ToolbarItem(placement: .primaryAction) {
                    Button("Delete all", systemImage: "trash") { confirmDelete = true }
                        .confirmationDialog("Delete all messages?", isPresented: $confirmDelete, titleVisibility: .visible) {
                            Button("Delete", role: .destructive) { attempt { try chat.deleteAll() } }
                        } message: {
                            Text("They are deleted on this phone only. Messages that were not sent yet are lost.")
                        }
                }
            }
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
                TextField("Message", text: $text, axis: .vertical)
                    .lineLimit(1...5)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 9)
                    .background(Color(uiColor: .secondarySystemBackground), in: RoundedRectangle(cornerRadius: 20))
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
        .background(.bar)
    }

    private func attempt(_ work: () throws -> Void) {
        do { try work() } catch { problem = error.localizedDescription }
    }
}

private struct Bubble: View {
    let message: Message

    var body: some View {
        VStack(alignment: message.mine ? .trailing : .leading, spacing: 2) {
            Text(message.text)
                .padding(.horizontal, 14)
                .padding(.vertical, 9)
                .foregroundStyle(message.mine ? Color(uiColor: .systemBackground) : .primary)
                .background(
                    message.mine ? Color.twoPin : Color(uiColor: .secondarySystemBackground),
                    in: RoundedRectangle(cornerRadius: 18)
                )
                .contextMenu { Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = message.text } }
            Text(caption).font(.caption2).foregroundStyle(.secondary).padding(.horizontal, 6)
        }
        .frame(maxWidth: .infinity, alignment: message.mine ? .trailing : .leading)
        .padding(message.mine ? .leading : .trailing, 40)
    }

    private var caption: String {
        let time = Calendar.current.isDateInToday(message.date)
            ? message.date.formatted(date: .omitted, time: .shortened)
            : message.date.formatted(date: .abbreviated, time: .shortened)
        if !message.mine { return time }
        return time + (message.delivered ? " · Delivered" : message.epoch != nil ? " · Sent" : " · Waiting to send")
    }
}
