import CoreLocation
import SwiftUI

extension Position {
    var coordinate: CLLocationCoordinate2D { .init(latitude: lat, longitude: lon) }
    var date: Date { Date(timeIntervalSince1970: Double(time)) }

    /// True once about two updates in a row are missing.
    func isOverdue(at now: Date) -> Bool { now.timeIntervalSince(date) > Double(everyMinutes * 120 + 60) }
}

extension Color {
    static let twoPin = Color(uiColor: UIColor { traits in
        traits.userInterfaceStyle == .dark
            ? UIColor(red: 0.35, green: 0.82, blue: 0.77, alpha: 1)
            : UIColor(red: 0.04, green: 0.48, blue: 0.46, alpha: 1)
    })
}
