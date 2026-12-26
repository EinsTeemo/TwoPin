import Combine
import CoreLocation
import os
import Security
import UIKit

/// Holds the settings and sends one position every X minutes.
///
/// iOS has no "run every X minutes" for apps. The dependable way is to keep a location session
/// open, which keeps the app awake in the background, and to take a precise fix when one is due.
@MainActor
final class Sharer: NSObject, ObservableObject, @preconcurrency CLLocationManagerDelegate {
    static let shared = Sharer()
    static let intervals = [5, 10, 15, 20]

    @Published private(set) var pairing: Pairing?
    @Published private(set) var name: String
    @Published private(set) var interval: Int
    @Published private(set) var sharing: Bool
    @Published private(set) var lastSent: Date?
    @Published var problem: String?
    @Published private(set) var authorization: CLAuthorizationStatus = .notDetermined
    @Published private(set) var precise = true

    private let manager = CLLocationManager()
    private let defaults = UserDefaults.standard
    private let log = Logger(subsystem: "app.twopin.duo", category: "sharing")
    private var timer: Timer?
    private var nextDue = Date.distantPast
    private var fixDeadline: Date?
    private var bestFix: CLLocation?

    private override init() {
        pairing = Vault.load()
        name = defaults.string(forKey: "name") ?? ""
        interval = defaults.object(forKey: "interval") as? Int ?? 10
        sharing = defaults.bool(forKey: "sharing")
        lastSent = defaults.object(forKey: "lastSent") as? Date
        super.init()
        manager.delegate = self
        authorization = manager.authorizationStatus
        precise = manager.accuracyAuthorization == .fullAccuracy
    }

    // MARK: Settings

    func pair(_ new: Pairing, name newName: String) throws {
        try Vault.save(new)
        pairing = new
        name = newName
        defaults.set(newName, forKey: "name")
    }

    func unpair() {
        if sharing { setSharing(false) }
        Vault.delete()
        pairing = nil
        lastSent = nil
        defaults.removeObject(forKey: "lastSent")
    }

    func setInterval(_ minutes: Int) {
        guard minutes != interval else { return }
        interval = minutes
        defaults.set(minutes, forKey: "interval")
        if sharing { sendNow() }
    }

    func setSharing(_ on: Bool) {
        sharing = on
        problem = nil
        defaults.set(on, forKey: "sharing")
        if on {
            resume()
            sendNow()
        } else {
            timer?.invalidate()
            timer = nil
            fixDeadline = nil
            manager.stopUpdatingLocation()
            manager.stopMonitoringSignificantLocationChanges()
            guard let pairing else { return }
            Task {
                do { try await Api.removeMine(pairing) } catch {
                    problem = "Stopped, but your last position is still on the server for up to 24 hours."
                }
            }
        }
    }

    // MARK: Location session

    /// Called on every launch, including launches by iOS in the background.
    func resume() {
        guard sharing, pairing != nil else { return }
        switch manager.authorizationStatus {
        case .notDetermined:
            manager.requestWhenInUseAuthorization()
            return
        case .authorizedWhenInUse:
            manager.requestAlwaysAuthorization() // iOS shows this question once
        case .authorizedAlways:
            break
        default:
            return
        }
        manager.allowsBackgroundLocationUpdates = true
        manager.pausesLocationUpdatesAutomatically = false
        // Since iOS 16.4 apps get suspended with a distance filter or an accuracy coarser than 100 m.
        manager.distanceFilter = kCLDistanceFilterNone
        manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
        manager.showsBackgroundLocationIndicator = true
        manager.startUpdatingLocation()
        // Lets iOS relaunch the app after it was closed for memory or after a restart, once the phone moves.
        manager.startMonitoringSignificantLocationChanges()
        if timer == nil {
            timer = Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { _ in
                MainActor.assumeIsolated { Sharer.shared.tick() }
            }
        }
        tick()
    }

    private func sendNow() {
        nextDue = .distantPast
        tick()
    }

    private func tick() {
        guard sharing, timer != nil else { return }
        if let deadline = fixDeadline {
            if Date() >= deadline { finishFix() }
        } else if Date() >= nextDue {
            nextDue = Date().addingTimeInterval(Double(interval) * 60)
            bestFix = nil
            fixDeadline = Date().addingTimeInterval(25)
            manager.desiredAccuracy = kCLLocationAccuracyBest
        }
    }

    private func finishFix() {
        fixDeadline = nil
        manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
        guard let fix = bestFix, let pairing else {
            failed("No location found. Is location switched on?")
            return
        }
        let position = Position(
            name: name, lat: fix.coordinate.latitude, lon: fix.coordinate.longitude,
            accuracy: fix.horizontalAccuracy, time: Int(fix.timestamp.timeIntervalSince1970), everyMinutes: interval
        )
        let task = UIApplication.shared.beginBackgroundTask()
        Task {
            do {
                try await Api.send(position, pairing: pairing)
                log.info("Position sent")
                if sharing {
                    lastSent = Date()
                    defaults.set(lastSent, forKey: "lastSent")
                    problem = nil
                } else {
                    try? await Api.removeMine(pairing) // sharing was switched off during the upload
                }
            } catch {
                failed(error.localizedDescription)
            }
            UIApplication.shared.endBackgroundTask(task)
        }
    }

    private func failed(_ text: String) {
        guard sharing else { return }
        log.error("Send failed")
        problem = text
        nextDue = min(nextDue, Date().addingTimeInterval(60)) // try again in a minute
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        tick()
        guard fixDeadline != nil else { return }
        for l in locations where l.horizontalAccuracy >= 0 && -l.timestamp.timeIntervalSinceNow < 20 {
            if bestFix == nil || l.horizontalAccuracy <= bestFix!.horizontalAccuracy { bestFix = l }
        }
        if let b = bestFix, b.horizontalAccuracy <= 20 { finishFix() }
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        // Temporary failures are normal indoors; the deadline in tick() reports lasting ones.
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        authorization = manager.authorizationStatus
        precise = manager.accuracyAuthorization == .fullAccuracy
        resume()
    }
}

/// Keeps the pairing in the keychain, readable in the background once the phone was unlocked after a restart.
enum Vault {
    private static let query: [CFString: Any] = [
        kSecClass: kSecClassGenericPassword,
        kSecAttrService: "app.twopin.duo",
        kSecAttrAccount: "pairing",
    ]

    static func load() -> Pairing? {
        var q = query
        q[kSecReturnData] = true
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let data = out as? Data else { return nil }
        return try? JSONDecoder().decode(Pairing.self, from: data)
    }

    static func save(_ pairing: Pairing) throws {
        delete()
        var q = query
        q[kSecValueData] = try JSONEncoder().encode(pairing)
        q[kSecAttrAccessible] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        let status = SecItemAdd(q as CFDictionary, nil)
        guard status == errSecSuccess else { throw Problem("Could not save the pairing (\(status))") }
    }

    static func delete() { SecItemDelete(query as CFDictionary) }
}
