import CoreLocation
import SwiftUI

extension Position {
    var coordinate: CLLocationCoordinate2D { .init(latitude: lat, longitude: lon) }
    var date: Date { Date(timeIntervalSince1970: Double(time)) }

    /// When the time turns red: about two updates in a row are missing. Never in battery saver mode,
    /// where silence usually means that the phone has not moved.
    var overdueFrom: Date? { everyMinutes > 0 ? date.addingTimeInterval(Double(everyMinutes * 120 + 61)) : nil }

    func isOverdue(at now: Date) -> Bool { overdueFrom.map { now >= $0 } ?? false }

    var rhythm: String { everyMinutes > 0 ? "every \(everyMinutes) min" : "updates on movement" }
}

extension Color {
    static let twoPin = Color(uiColor: UIColor { traits in
        traits.userInterfaceStyle == .dark
            ? UIColor(red: 0.35, green: 0.82, blue: 0.77, alpha: 1)
            : UIColor(red: 0.04, green: 0.48, blue: 0.46, alpha: 1)
    })
}
