import ImageIO
import SwiftUI

/// The profile photo, or a circle with the first letter of the name.
struct Avatar: View {
    let name: String
    let mine: Bool
    let size: CGFloat
    let face: String?
    @State private var image: UIImage?

    var body: some View {
        ZStack {
            if let image, face != nil {
                Image(uiImage: image).resizable().scaledToFill()
            } else {
                Text(name.prefix(1).uppercased())
                    .font(.system(size: size * 0.45, weight: .semibold))
                    .foregroundStyle(.white)
            }
        }
        .frame(width: size, height: size)
        .background(mine ? Color(red: 0.345, green: 0.396, blue: 0.949) : Color(red: 0.04, green: 0.48, blue: 0.46))
        .clipShape(Circle())
        .accessibilityHidden(true)
        .onChange(of: face, initial: true) { image = face.flatMap { UIImage(contentsOfFile: Files.of($0).path) } }
    }
}

/// A photo or GIF that fills the space it gets.
struct Picture: View {
    let media: Media
    var file: Message.FileState?
    @State private var still: UIImage?
    @State private var moving: Data?
    @State private var failed = false

    var body: some View {
        Color.chatField
            .overlay {
                if file == .gone || failed {
                    Text(media.isGif ? "GIF not available" : "Photo not available")
                        .font(.caption).foregroundStyle(.secondary).multilineTextAlignment(.center).padding(8)
                } else if let moving {
                    Moving(data: moving)
                } else if let still {
                    Image(uiImage: still).resizable().scaledToFill()
                } else {
                    ProgressView()
                }
            }
            .clipped()
            .contentShape(Rectangle())
            .accessibilityElement()
            .accessibilityLabel(media.isGif ? "GIF" : "Photo")
            .task(id: file == nil ? media : nil) {
                guard file == nil else { return }
                do {
                    let data = try await media.load()
                    if media.isGif {
                        moving = data
                    } else {
                        let image = await Task.detached { Files.thumbnail(data, 1000) }.value
                        still = image
                        failed = image == nil
                    }
                } catch {
                    if !Task.isCancelled { failed = true }
                }
            }
    }
}

extension Media {
    func load() async throws -> Data {
        guard let id else { return try await Klipy.load(self) }
        return try await Task.detached { try Data(contentsOf: Files.of(id)) }.value
    }

    /// The size in the chat: up to 240 x 300. Very long pictures are cropped.
    var preview: CGSize {
        let ratio = min(max(CGFloat(w) / CGFloat(h), 0.4), 3)
        return ratio > 0.8 ? CGSize(width: 240, height: 240 / ratio) : CGSize(width: 300 * ratio, height: 300)
    }
}

/// Plays a GIF or animated WebP.
private final class MovingView: UIImageView {
    private var run = 0

    func play(_ data: Data) {
        stop()
        let current = run
        let status = CGAnimateImageDataWithBlock(data as CFData, nil) { [weak self] _, frame, stop in
            guard let self, self.run == current else { return stop.pointee = true }
            self.image = UIImage(cgImage: frame)
        }
        if status != noErr { image = UIImage(data: data) }
    }

    func stop() { run += 1 }
}

private struct Moving: UIViewRepresentable {
    let data: Data

    func makeUIView(context: Context) -> MovingView {
        let v = MovingView()
        v.contentMode = .scaleAspectFill
        v.clipsToBounds = true
        v.play(data)
        return v
    }

    func updateUIView(_ v: MovingView, context: Context) {}
    static func dismantleUIView(_ v: MovingView, coordinator: ()) { v.stop() }
    func sizeThatFits(_ proposal: ProposedViewSize, uiView: MovingView, context: Context) -> CGSize? {
        proposal.replacingUnspecifiedDimensions()
    }
}

/// One photo or GIF on the whole screen. Two fingers or a double tap zoom.
struct Viewer: View {
    let media: Media
    @Environment(\.dismiss) private var dismiss
    @State private var data: Data?
    @State private var failed = false
    @State private var note: String?

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if let data { Zoom(data: data, gif: media.isGif).ignoresSafeArea() }
            else if failed { Text("Not available").foregroundStyle(.white) }
            else { ProgressView().tint(.white) }
        }
        .safeAreaInset(edge: .top) {
            HStack {
                Button("Close", systemImage: "xmark") { dismiss() }
                Spacer()
                if media.id != nil {
                    Button("Save to photos", systemImage: "square.and.arrow.down") {
                        Task {
                            do {
                                try await Files.saveToAlbum(media)
                                note = "Saved to your photos"
                            } catch let error as Problem { note = error.text } catch { note = "Could not save" }
                        }
                    }
                }
            }
            .buttonStyle(RoundButton())
            .padding(.horizontal, 24)
            .padding(.top, 20) // clear of the round screen corners
        }
        .statusBarHidden()
        .overlay(alignment: .bottom) {
            if let note {
                Text(note).foregroundStyle(.white).padding(.horizontal, 18).padding(.vertical, 10)
                    .background(Color(white: 0.2), in: Capsule()).padding(24)
            }
        }
        .task {
            do { data = try await media.load() } catch { failed = true }
        }
        .task(id: note) {
            try? await Task.sleep(for: .seconds(2.5))
            if !Task.isCancelled { note = nil }
        }
    }

    private struct RoundButton: ButtonStyle {
        func makeBody(configuration: Configuration) -> some View {
            configuration.label.labelStyle(.iconOnly).font(.system(size: 18, weight: .semibold)).foregroundStyle(.white)
                .frame(width: 44, height: 44).background(.black.opacity(configuration.isPressed ? 0.8 : 0.5), in: Circle())
        }
    }
}

private struct Zoom: UIViewRepresentable {
    let data: Data
    let gif: Bool

    func makeUIView(context: Context) -> ZoomView { ZoomView(data, gif: gif) }
    func updateUIView(_ v: ZoomView, context: Context) {}
    static func dismantleUIView(_ v: ZoomView, coordinator: ()) { v.picture.stop() }
}

private final class ZoomView: UIScrollView, UIScrollViewDelegate {
    let picture = MovingView()
    private var laidOut = CGSize.zero

    init(_ data: Data, gif: Bool) {
        super.init(frame: .zero)
        delegate = self
        maximumZoomScale = 6
        contentInsetAdjustmentBehavior = .never
        showsVerticalScrollIndicator = false
        showsHorizontalScrollIndicator = false
        picture.contentMode = .scaleAspectFit
        addSubview(picture)
        if gif { picture.play(data) } else { picture.image = UIImage(data: data) }
        let tap = UITapGestureRecognizer(target: self, action: #selector(toggle))
        tap.numberOfTapsRequired = 2
        addGestureRecognizer(tap)
    }

    required init?(coder: NSCoder) { nil }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard bounds.size != laidOut else { return } // turned or unfolded
        laidOut = bounds.size
        zoomScale = 1
        picture.frame = CGRect(origin: .zero, size: bounds.size)
        contentSize = bounds.size
    }

    func viewForZooming(in scrollView: UIScrollView) -> UIView? { picture }

    @objc private func toggle(_ tap: UITapGestureRecognizer) {
        if zoomScale > 1 { return setZoomScale(1, animated: true) }
        let at = tap.location(in: picture)
        let size = CGSize(width: bounds.width / 2.5, height: bounds.height / 2.5)
        zoom(to: CGRect(x: at.x - size.width / 2, y: at.y - size.height / 2, width: size.width, height: size.height), animated: true)
    }
}

/// What both people have pinned. A tap leads to the message.
struct PinnedView: View {
    let name: (Message) -> String
    let jump: (Message) -> Void
    @EnvironmentObject private var chat: Chat
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            let pinned = chat.pinned
            List(pinned) { m in
                Button { jump(m) } label: {
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text("\(name(m)) · \(m.date.formatted(date: .abbreviated, time: .shortened))")
                                .font(.caption).foregroundStyle(.secondary).lineLimit(1)
                            Text(m.text.isEmpty ? (m.media?.isGif == true ? "GIF" : "Photo") : m.text).lineLimit(3)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        if let media = m.media {
                            Picture(media: media, file: m.file).frame(width: 48, height: 48).clipShape(RoundedRectangle(cornerRadius: 6))
                        }
                    }
                }
                .foregroundStyle(.primary)
                .swipeActions { Button("Unpin", systemImage: "pin.slash", role: .destructive) { chat.pin(m, false) } }
                .contextMenu { Button("Unpin", systemImage: "pin.slash") { chat.pin(m, false) } }
            }
            .overlay {
                if pinned.isEmpty {
                    ContentUnavailableView(
                        "Nothing pinned", systemImage: "pin",
                        description: Text("Hold a message and choose Pin. Pinned messages appear here on both phones.")
                    )
                }
            }
            .navigationTitle("Pinned messages")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } } }
        }
    }
}

/// Search on KLIPY. Its rules ask for the wording of the search field and the "Powered by" line.
struct GifView: View {
    let send: (Media) -> Void
    @EnvironmentObject private var chat: Chat
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var gifs: [Klipy.Gif] = []
    @State private var page = 1
    @State private var more = false
    @State private var loading = true
    @State private var problem: String?
    @State private var wrongKey = false
    @State private var changing = false

    var body: some View {
        NavigationStack {
            Group {
                if let key = chat.gifKey, !changing { search(key) } else { KeyForm { changing = false } }
            }
            .navigationTitle("GIFs")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close") { dismiss() } } }
        }
    }

    private func search(_ key: String) -> some View {
        VStack(spacing: 10) {
            TextField("Search KLIPY", text: $query)
                .autocorrectionDisabled().submitLabel(.search)
                .padding(.horizontal, 14).padding(.vertical, 9)
                .background(Color.chatField, in: RoundedRectangle(cornerRadius: 20))
                .padding(.horizontal, 12)
            if let problem { Text(problem).font(.footnote).foregroundStyle(.red) }
            if wrongKey { Button("Change the key") { changing = true } }
            GeometryReader { space in
                let count = max(2, Int(space.size.width / 170))
                ScrollView {
                    HStack(alignment: .top, spacing: 6) {
                        ForEach(0..<count, id: \.self) { column in
                            LazyVStack(spacing: 6) {
                                ForEach(Array(stride(from: column, to: gifs.count, by: count)), id: \.self) { i in
                                    let gif = gifs[i]
                                    Button { send(gif.large) } label: {
                                        Picture(media: gif.small)
                                            .aspectRatio(gif.small.preview.width / gif.small.preview.height, contentMode: .fit)
                                            .clipShape(RoundedRectangle(cornerRadius: 8))
                                    }
                                    .buttonStyle(.plain)
                                    .id(gif.small)
                                    .accessibilityLabel(gif.title.isEmpty ? "GIF" : gif.title)
                                    .onAppear { if i >= gifs.count - 8, more, !loading { Task { await load(key, page + 1) } } }
                                }
                            }
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.bottom, 44)
                    if loading, gifs.isEmpty { ProgressView().padding(40) }
                    if !loading, gifs.isEmpty, problem == nil { Text("Nothing found").foregroundStyle(.secondary).padding(40) }
                }
                .scrollDismissesKeyboard(.immediately)
            }
            .overlay(alignment: .bottom) {
                Text("Powered by KLIPY").font(.caption).foregroundStyle(.secondary)
                    .padding(.horizontal, 12).padding(.vertical, 5).background(.background, in: Capsule()).padding(.bottom, 8)
            }
        }
        .padding(.top, 8)
        .task(id: query) {
            if !query.isEmpty { try? await Task.sleep(for: .seconds(0.5)) } // not for every letter
            if !Task.isCancelled { await load(key, 1) }
        }
    }

    private func load(_ key: String, _ number: Int) async {
        let wanted = query
        loading = true
        problem = nil
        wrongKey = false
        do {
            let result = try await Klipy.search(key: key, wanted, page: number)
            guard wanted == query else { return } // the text has changed since
            gifs = number == 1 ? result.gifs : gifs + result.gifs
            page = number
            more = result.more
        } catch {
            guard !Task.isCancelled, wanted == query else { return }
            wrongKey = error is Klipy.WrongKey
            problem = error.localizedDescription
            more = false
        }
        loading = false
    }
}

private struct KeyForm: View {
    let done: () -> Void
    @EnvironmentObject private var chat: Chat
    @State private var key = ""
    @State private var problem: String?
    @State private var busy = false

    var body: some View {
        Form {
            Section {
                Link("Open the Partner Panel", destination: URL(string: "https://partner.klipy.com/api-keys")!)
                TextField("KLIPY key", text: $key).textInputAutocapitalization(.never).autocorrectionDisabled()
                Button(busy ? "Checking…" : "Save") {
                    busy = true
                    Task {
                        do {
                            let key = key.trimmingCharacters(in: .whitespacesAndNewlines)
                            _ = try await Klipy.search(key: key, "", page: 1)
                            try chat.setGifKey(key)
                            done()
                        } catch { problem = error.localizedDescription }
                        busy = false
                    }
                }
                .disabled(busy || key.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                if let problem { Text(problem).foregroundStyle(.red) }
            } header: {
                Text("Set up GIFs")
            } footer: {
                Text("The GIF search comes from KLIPY and needs a free key. Create one in KLIPY's Partner Panel and paste it here. The other phone gets it by itself.\n\nKLIPY sees your searches and the internet address of both phones when a GIF is shown, but not your chat.")
            }
        }
    }
}
