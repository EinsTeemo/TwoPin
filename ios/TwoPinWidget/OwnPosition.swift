import CoreLocation

/// Battery saver: sends this phone's position when iOS refreshes the widget. iOS hands a widget the
/// location only for a short time after it was visible, so this is an extra and never the only way.
@MainActor
final class OwnPosition: NSObject, @preconcurrency CLLocationManagerDelegate {
    private let manager = CLLocationManager()
    private var waiting: CheckedContinuation<CLLocation?, Never>?

    static func sendIfAllowed() async {
        let defaults = UserDefaults.standard
        let last = defaults.object(forKey: "lastTry") as? Date ?? .distantPast
        // Several widgets refresh together; one position is enough.
        guard let name = Vault.widgetSender, let pairing = Vault.load(), abs(last.timeIntervalSinceNow) > 60 else { return }
        let source = OwnPosition()
        guard source.manager.isAuthorizedForWidgetUpdates else { return }
        defaults.set(Date(), forKey: "lastTry")
        guard let fix = await source.current(), Vault.widgetSender != nil else { return }
        let position = Position(
            name: name, lat: fix.coordinate.latitude, lon: fix.coordinate.longitude,
            accuracy: fix.horizontalAccuracy, time: Int(fix.timestamp.timeIntervalSince1970), everyMinutes: 0
        )
        try? await Api.send(position, pairing: pairing)
        // Sharing was switched off during the upload.
        if Vault.widgetSender == nil { try? await Api.removeMine(pairing) }
    }

    private func current() async -> CLLocation? {
        await withCheckedContinuation { continuation in
            waiting = continuation
            manager.delegate = self
            manager.desiredAccuracy = kCLLocationAccuracyNearestTenMeters
            manager.requestLocation()
            Task {
                try? await Task.sleep(for: .seconds(12))
                finish(nil)
            }
        }
    }

    private func finish(_ fix: CLLocation?) {
        waiting?.resume(returning: fix)
        waiting = nil
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let fix = locations.last, fix.horizontalAccuracy >= 0, -fix.timestamp.timeIntervalSinceNow < 60 else { return }
        finish(fix)
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) { finish(nil) }
}
