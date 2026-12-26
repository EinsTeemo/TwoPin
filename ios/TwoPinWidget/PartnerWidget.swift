import AppIntents
import MapKit
import SwiftUI
import WidgetKit

@main
struct PartnerWidget: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(kind: "partner", provider: Provider()) { PartnerView(entry: $0) }
            .configurationDisplayName("Other phone")
            .description("Shows where the other phone was last seen.")
            .supportedFamilies([.systemSmall, .systemMedium, .systemLarge])
            .contentMarginsDisabled()
    }
}

/// The refresh button. iOS reloads the widget after every button press, so there is nothing else to do.
struct Refresh: AppIntent {
    static let title: LocalizedStringResource = "Refresh location"
    static let isDiscoverable = false
    func perform() async throws -> some IntentResult { .result() }
}

private let barHeight: CGFloat = 52

struct PartnerEntry: TimelineEntry {
    var date = Date()
    var position: Position?
    var map: MapImage?
    /// Shown before the time, or in place of the map when there is no position.
    var note: String?
}

struct MapImage {
    let light: UIImage
    let dark: UIImage
    let accuracyRadius: CGFloat
}

struct Provider: TimelineProvider {
    private static let cacheKey = "lastPosition"

    func placeholder(in context: Context) -> PartnerEntry { PartnerEntry(note: "Loading…") }

    func getSnapshot(in context: Context, completion: @escaping (PartnerEntry) -> Void) {
        let size = context.displaySize
        Task { completion(await load(size)) }
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<PartnerEntry>) -> Void) {
        let size = context.displaySize
        Task {
            // iOS decides when it really happens, usually every 15 to 60 minutes.
            async let sent: Void = OwnPosition.sendIfAllowed()
            let entry = await load(size)
            await sent
            var entries = [entry]
            // Turns the time red once updates are missing, even if iOS does not refresh by then.
            if let from = entry.position?.overdueFrom, from > entry.date {
                var late = entry
                late.date = from
                entries.append(late)
            }
            completion(Timeline(entries: entries, policy: .after(Date().addingTimeInterval(15 * 60))))
        }
    }

    private func load(_ size: CGSize) async -> PartnerEntry {
        let cache = UserDefaults.standard
        guard let pairing = Vault.load() else {
            cache.removeObject(forKey: Self.cacheKey)
            return PartnerEntry(note: "Open TwoPin to pair")
        }
        var note: String?
        var position: Position?
        do {
            position = try await Api.fetchPartner(pairing)
            guard let position else {
                cache.removeObject(forKey: Self.cacheKey)
                return PartnerEntry(note: "Not sharing right now")
            }
            cache.set(try? JSONEncoder().encode(position), forKey: Self.cacheKey)
        } catch {
            position = cache.data(forKey: Self.cacheKey).flatMap { try? JSONDecoder().decode(Position.self, from: $0) }
            note = "Not updated"
        }
        guard let position else { return PartnerEntry(note: note) }
        let mapSize = CGSize(width: size.width, height: size.height - barHeight)
        return PartnerEntry(position: position, map: await map(of: position, size: mapSize), note: note)
    }

    private func map(of p: Position, size: CGSize) async -> MapImage? {
        let options = MKMapSnapshotter.Options()
        let meters = size.width < 200 ? 800.0 : 1500.0
        options.region = MKCoordinateRegion(center: p.coordinate, latitudinalMeters: meters, longitudinalMeters: meters)
        options.size = size
        // One picture per appearance, because the widget can switch without being reloaded.
        options.traitCollection = UITraitCollection(userInterfaceStyle: .light)
        guard let light = try? await MKMapSnapshotter(options: options).start() else { return nil }
        options.traitCollection = UITraitCollection(userInterfaceStyle: .dark)
        guard let dark = try? await MKMapSnapshotter(options: options).start() else { return nil }
        let edge = CLLocationCoordinate2D(latitude: p.lat + p.accuracy / 111_320, longitude: p.lon)
        let radius = abs(light.point(for: edge).y - light.point(for: p.coordinate).y)
        return MapImage(light: light.image, dark: dark.image, accuracyRadius: radius)
    }
}

struct PartnerView: View {
    let entry: PartnerEntry
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        VStack(spacing: 0) {
            map.frame(maxWidth: .infinity, maxHeight: .infinity).clipped()
            bar.frame(height: barHeight)
        }
        .privacySensitive() // hidden while the phone is locked
        .containerBackground(Color(uiColor: .systemBackground), for: .widget)
    }

    @ViewBuilder private var map: some View {
        if let map = entry.map {
            ZStack {
                picture(scheme == .dark ? map.dark : map.light)
                Circle().fill(Color.twoPin.opacity(0.18))
                    .frame(width: map.accuracyRadius * 2, height: map.accuracyRadius * 2)
                Circle().fill(Color.twoPin).stroke(.white, lineWidth: 3).frame(width: 18, height: 18)
            }
        } else {
            ZStack {
                Color(uiColor: .secondarySystemBackground)
                Text(entry.position == nil ? entry.note ?? "" : "Map not available")
                    .font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center).padding(8)
            }
        }
    }

    @ViewBuilder private func picture(_ image: UIImage) -> some View {
        if #available(iOS 18, *) {
            Image(uiImage: image).widgetAccentedRenderingMode(.fullColor)
        } else {
            Image(uiImage: image)
        }
    }

    private var bar: some View {
        HStack(spacing: 4) {
            VStack(alignment: .leading, spacing: 1) {
                Text(entry.position?.name ?? "Other phone").font(.subheadline.bold())
                if let p = entry.position {
                    Text("\(entry.note.map { "\($0) ·" } ?? "Seen") \(seen(p.date))")
                        .font(.caption)
                        .foregroundStyle(p.isOverdue(at: entry.date) ? AnyShapeStyle(.red) : AnyShapeStyle(.secondary))
                }
            }
            .lineLimit(1)
            .minimumScaleFactor(0.8)
            Spacer(minLength: 0)
            Button(intent: Refresh()) {
                Image(systemName: "arrow.clockwise").font(.subheadline.bold()).foregroundStyle(Color.twoPin)
                    .frame(width: 40, height: 44).contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel("Refresh")
        }
        .padding(.leading, 14)
        .padding(.trailing, 6)
    }

    private func seen(_ date: Date) -> String {
        Calendar.current.isDateInToday(date)
            ? date.formatted(date: .omitted, time: .shortened)
            : date.formatted(.dateTime.weekday(.abbreviated).hour().minute())
    }
}
