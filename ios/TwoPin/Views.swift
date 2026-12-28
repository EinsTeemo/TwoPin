import CoreLocation
import MapKit
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers
import WidgetKit

struct SetupView: View {
    @EnvironmentObject private var sharer: Sharer
    @State private var name = ""
    @State private var joining = true
    @State private var code = ""
    @State private var server = ""
    @State private var token = ""
    @State private var problem: String?
    @State private var busy = false

    var body: some View {
        NavigationStack {
            Form {
                Section("This phone") { TextField("Your name", text: $name) }
                Section {
                    Picker("Setup", selection: $joining) {
                        Text("I have a code").tag(true)
                        Text("First phone").tag(false)
                    }
                    .pickerStyle(.segmented)
                    if joining {
                        TextField("Pairing code", text: $code, axis: .vertical).lineLimit(1...4).plainInput()
                    } else {
                        TextField("https://loc.example.com", text: $server).keyboardType(.URL).plainInput()
                        TextField("Access token", text: $token).plainInput()
                    }
                }
                Section {
                    Button(busy ? "Connecting…" : "Connect", action: connect)
                        .disabled(busy || name.trimmingCharacters(in: .whitespaces).isEmpty)
                    if let problem { Text(problem).foregroundStyle(.red) }
                }
            }
            .navigationTitle("TwoPin")
        }
    }

    private func connect() {
        problem = nil
        busy = true
        Task {
            do {
                let pairing = try joining ? Pairing.join(code) : Pairing.create(server: server, token: token)
                _ = try await Api.fetchPartner(pairing) // proves that address, token and key work
                try sharer.pair(pairing, name: String(name.trimmingCharacters(in: .whitespaces).prefix(30)))
            } catch {
                problem = error.localizedDescription
            }
            busy = false
        }
    }
}

struct HomeView: View {
    let pairing: Pairing
    @EnvironmentObject private var sharer: Sharer
    @EnvironmentObject private var chat: Chat
    @Environment(\.scenePhase) private var phase
    @Environment(\.openURL) private var openURL
    @Environment(\.horizontalSizeClass) private var width
    @State private var partner: Position?
    @State private var loaded = false
    @State private var fetchProblem: String?
    @State private var refreshing = false
    @State private var camera: MapCameraPosition = .automatic
    @State private var showPairing = false
    @State private var showAlerts = false
    @State private var pickFace = false
    @State private var pickedFace: PhotosPickerItem?
    @State private var faceProblem: String?
    /// Settings and map are side by side.
    @State private var wide = false

    var body: some View {
        panes
        // On the inner display of an iPhone Duo held wide, the chat takes the place of the settings instead.
        .sheet(isPresented: Binding(get: { chat.isOpen && !wide }, set: { if !$0, !wide { chat.isOpen = false } })) {
            NavigationStack { ChatView() }
                .environmentObject(chat).environmentObject(sharer)
                .tint(Color.twoPin)
        }
        .sheet(isPresented: $showAlerts) { AlertsView(pairing: pairing).environmentObject(chat).tint(Color.twoPin) }
        .onChange(of: chat.isOpen) { if chat.isOpen { showAlerts = false } }
        .task(id: phase == .background) {
            guard phase != .background else { return } // goes on behind questions from iOS
            await chat.follow()
        }
        .task(id: phase) {
            guard phase == .active else { return }
            sharer.opened()
            while !Task.isCancelled {
                await refresh()
                try? await Task.sleep(for: .seconds(20))
            }
        }
    }

    /// The map above the settings. On the inner display of an iPhone Duo held wide, the settings are on the left
    /// and the map fills the right, running under the status bar. Both stay clear of the fold.
    @ViewBuilder private var panes: some View {
        if width == .regular, #available(iOS 27.1, *) {
            GeometryReader { space in
                // The keyboard makes the space lower, which must not turn the layout.
                let wide = space.size.width > space.size.height + space.safeAreaInsets.bottom
                ArrangementView {
                    if !wide {
                        map
                    } else if chat.isOpen {
                        NavigationStack { ChatView() }
                    } else {
                        settings
                    }
                } secondary: {
                    if wide { map } else { settings }
                }
                .arrangementViewStyle(.split)
                .onChange(of: wide, initial: true) { self.wide = wide }
            }
            .onDisappear { wide = false }
            .background(Color(uiColor: .systemGroupedBackground)) // shows along the fold
        } else {
            VStack(spacing: 0) {
                map
                settings.frame(maxHeight: 400)
                    .ignoresSafeArea(.container, edges: .trailing) // the iPhone Duo's status bar is up on the map
            }
        }
    }

    private var map: some View {
        Map(position: $camera) {
            if let p = partner {
                MapCircle(center: p.coordinate, radius: max(p.accuracy, 5))
                    .foregroundStyle(Color.twoPin.opacity(0.18))
                Marker(p.name, systemImage: "person.fill", coordinate: p.coordinate)
                    .tint(Color.twoPin)
            }
        }
    }

    private var settings: some View {
        List {
            Section {
                TimelineView(.periodic(from: .now, by: 15)) { context in partnerRow(now: context.date) }
                Button(refreshing || sharer.updating ? "Updating…" : "Update now") {
                    sharer.updateNow()
                    Task {
                        refreshing = true
                        await refresh()
                        refreshing = false
                    }
                }
                .disabled(refreshing || sharer.updating)
                Button { chat.isOpen = true } label: { LabeledContent("Messages") { if chat.unread > 0 { Text("\(chat.unread) new").bold() } } }
                Button { showAlerts = true } label: { LabeledContent("Message alerts", value: chat.ntfy ? "On" : "Off") }
            }
            Section {
                TimelineView(.periodic(from: .now, by: 15)) { context in
                    Toggle(isOn: Binding(get: { sharer.sharing }, set: { sharer.setSharing($0) })) {
                        Text("Share my location")
                        Text(sentText(now: context.date))
                    }
                }
                Toggle(isOn: Binding(get: { sharer.saver }, set: { sharer.setSaver($0) })) {
                    Text("Battery saver")
                    Text("Sends when you move about 500 m or open TwoPin, not at fixed times")
                }
                if !sharer.saver {
                    VStack(alignment: .leading) {
                        Text("Send every")
                        Picker("Send every", selection: Binding(get: { sharer.interval }, set: { sharer.setInterval($0) })) {
                            ForEach(Sharer.intervals, id: \.self) { Text("\($0) min").tag($0) }
                        }
                        .pickerStyle(.segmented)
                        .labelsHidden()
                    }
                }
                if let problem = sharer.problem { Text(problem).foregroundStyle(.red) }
                if sharer.sharing, let missing {
                    Text(missing).foregroundStyle(.red)
                    Button("Open Settings") { openURL(URL(string: UIApplication.openSettingsURLString)!) }
                }
            }
            Section { faceRow }
            Button("Pairing") { showPairing = true }
                .confirmationDialog("Pairing", isPresented: $showPairing, titleVisibility: .visible) {
                    if pairing.role == "a" {
                        Button("Copy pairing code") {
                            // Stays on this phone and disappears from the clipboard after ten minutes.
                            UIPasteboard.general.setItems(
                                [[UTType.plainText.identifier: pairing.code()]],
                                options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(600)]
                            )
                        }
                    }
                    Button("Unpair", role: .destructive) { sharer.unpair() }
                } message: {
                    Text((pairing.role == "a"
                        ? "Paste the pairing code into TwoPin on the other phone. Anyone with this code can see both locations and take part in the chat, so send it privately and delete the message afterwards."
                        : "This phone joined with a pairing code. Unpair to use a different one.") + "\n\nUnpairing also deletes the messages and photos on this phone.")
                }
        }
        .contentMargins(.horizontal, 16, for: .scrollContent)
    }

    private var faceRow: some View {
        HStack(spacing: 12) {
            let face = chat.face(mine: true)
            Avatar(name: sharer.name, mine: true, size: 40, face: face)
            VStack(alignment: .leading) {
                Text("My profile photo")
                if let faceProblem { Text(faceProblem).font(.subheadline).foregroundStyle(.red) }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            if face == nil {
                Button("Choose") { pickFace = true }
            } else {
                Menu("Change") {
                    Button("Choose a photo", systemImage: "photo") { pickFace = true }
                    Button("Remove", systemImage: "trash", role: .destructive) { try? chat.setFace(nil) }
                }
            }
        }
        .buttonStyle(.borderless)
        .photosPicker(isPresented: $pickFace, selection: $pickedFace, matching: .images)
        .onChange(of: pickedFace) {
            guard let item = pickedFace else { return }
            pickedFace = nil
            Task {
                do {
                    guard let data = try await item.loadTransferable(type: Data.self) else { throw Problem("") }
                    try chat.setFace(try await Task.detached { try Files.prepareFace(data) }.value)
                    faceProblem = nil
                } catch { faceProblem = "This photo cannot be used." }
            }
        }
    }

    private func partnerRow(now: Date) -> some View {
        HStack(spacing: 12) {
            Avatar(name: partner?.name ?? chat.peer ?? "Other phone", mine: false, size: 40, face: chat.face(mine: false))
            Button {
                if let p = partner { center(on: p) }
            } label: {
                VStack(alignment: .leading, spacing: 3) {
                    Text(partner?.name ?? chat.peer ?? "Other phone").font(.title3.bold())
                    if let p = partner {
                        Text("\(ago(p.date, now)) · within \(Int(p.accuracy)) m · \(p.rhythm)")
                            .font(.subheadline).foregroundStyle(.secondary)
                        if p.isOverdue(at: now) {
                            Text("Update overdue: phone may be off or offline").font(.subheadline).foregroundStyle(.red)
                        }
                    } else {
                        Text(loaded ? "Not sharing right now" : "Loading…").font(.subheadline).foregroundStyle(.secondary)
                    }
                    if let fetchProblem { Text(fetchProblem).font(.subheadline).foregroundStyle(.red) }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityHint("Centers the map")
            if let p = partner {
                Button("Directions") {
                    let item = MKMapItem(placemark: MKPlacemark(coordinate: p.coordinate))
                    item.name = p.name
                    item.openInMaps()
                }
                .buttonStyle(.bordered)
            }
        }
    }

    private func sentText(now: Date) -> String {
        if !sharer.sharing { return "Off" }
        guard let sent = sharer.lastSent else { return "Waiting for the first position" }
        return "Last sent \(ago(sent, now))"
    }

    private var missing: String? {
        switch sharer.authorization {
        case .authorizedAlways:
            if !sharer.precise {
                "Switch on Precise Location in Settings."
            } else if sharer.saver, UIApplication.shared.backgroundRefreshStatus != .available {
                "Battery saver needs Background App Refresh. Switch it on in Settings."
            } else {
                nil
            }
        case .notDetermined: nil
        case .authorizedWhenInUse: "Set Location to \"Always\" so sharing can resume by itself."
        default: "Location is not allowed. Set it to \"Always\"."
        }
    }

    private func center(on p: Position) {
        withAnimation {
            camera = .region(MKCoordinateRegion(center: p.coordinate, latitudinalMeters: 1500, longitudinalMeters: 1500))
        }
    }

    private func refresh() async {
        do {
            let new = try await Api.fetchPartner(pairing)
            loaded = true
            fetchProblem = nil
            // Ignore anything older than what is already on screen.
            if let new, let old = partner, new.time < old.time { return }
            if let new, new.lat != partner?.lat || new.lon != partner?.lon {
                center(on: new)
            }
            if new != partner { WidgetCenter.shared.reloadAllTimelines() }
            partner = new
            if let new { chat.meet(new.name) }
        } catch {
            if !Task.isCancelled { fetchProblem = "Could not refresh: \(error.localizedDescription)" }
        }
    }
}

private func ago(_ date: Date, _ now: Date) -> String {
    if now.timeIntervalSince(date) < 60 { return "just now" }
    let f = RelativeDateTimeFormatter()
    f.unitsStyle = .short
    return f.localizedString(for: date, relativeTo: now)
}

private extension View {
    func plainInput() -> some View { textInputAutocapitalization(.never).autocorrectionDisabled() }
}
