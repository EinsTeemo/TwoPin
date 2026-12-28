import SwiftUI

/// Without a paid Apple account, TwoPin cannot be woken by a message. The free app ntfy can, and shows an alert.
struct AlertsView: View {
    let pairing: Pairing
    @EnvironmentObject private var chat: Chat
    @Environment(\.dismiss) private var dismiss
    @State private var copied = false
    @State private var result: String?

    private var topic: String { Sealed.topic(pairing.key, role: pairing.role) }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text("iOS does not let TwoPin receive messages while it is closed. The free app ntfy can tell you at once that one is waiting.")
                }
                Section {
                    Link("1. Get ntfy from the App Store", destination: URL(string: "https://apps.apple.com/app/ntfy/id1625396347")!)
                    Button(copied ? "2. Copied" : "2. Copy your topic") {
                        UIPasteboard.general.string = topic
                        copied = true
                    }
                    Text("3. In ntfy, tap +, paste the topic and subscribe. Allow notifications when iOS asks.")
                    Toggle("4. Alerts through ntfy", isOn: Binding(get: { chat.ntfy }, set: { chat.ntfy = $0 }))
                    Button("5. Send a test", action: test)
                    if let result { Text(result).foregroundStyle(.secondary) }
                } footer: {
                    Text("The alert only says \"New message\". ntfy never gets the text or the sender's name, but it can see when an alert is sent. Tap the alert to open the chat.")
                }
            }
            .navigationTitle("Message alerts")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } } }
        }
    }

    private func test() {
        result = "Sending…"
        Task {
            var r = URLRequest(url: URL(string: "https://ntfy.sh/\(topic)")!)
            r.httpMethod = "POST"
            r.httpBody = Data("Test: alerts work".utf8)
            for (field, value) in ["Title": "TwoPin", "Click": "twopin://chat", "Cache": "no"] {
                r.setValue(value, forHTTPHeaderField: field)
            }
            let status = (try? await URLSession.shared.data(for: r).1 as? HTTPURLResponse)?.statusCode
            result = status == 200
                ? "Sent. ntfy should show it within a few seconds." : "The test could not be sent. Check the connection."
        }
    }
}
