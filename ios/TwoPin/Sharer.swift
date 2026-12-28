import Combine
import CoreLocation
import os
import UIKit
import WidgetKit

/// Holds the settings and sends one position every X minutes.
///
/// iOS has no "run every X minutes" for apps. The dependable way is to keep a location session
/// open, which keeps the app awake in the background, and to take a precise fix when one is due.
///
/// Battery saver closes that session. iOS then wakes the app after it moved about 500 m, and one fix is
/// sent. Opening the app sends one too, and so does the widget when iOS refreshes it.
@MainActor
final class Sharer: NSObject, ObservableObject, @preconcurrency CLLocationManagerDelegate {
    static let shared = Sharer()
    static let intervals = [5, 10, 15, 20]

    @Published private(set) var pairing: Pairing?
    @Published private(set) var name: String
    @Published private(set) var interval: Int
    @Published private(set) var sharing: Bool
    @Published private(set) var saver: Bool
    /// True from the start of a fix until it was sent or failed.
    @Published private(set) var updating = false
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
    private var lastFixEnd = Date.distantPast

    private override init() {
        pairing = Vault.load()
        name = defaults.string(forKey: "name") ?? ""
        interval = defaults.object(forKey: "interval") as? Int ?? 10
        sharing = defaults.bool(forKey: "sharing")
        saver = defaults.bool(forKey: "saver")
        lastSent = defaults.object(forKey: "lastSent") as? Date
        super.init()
        if let pairing { Vault.shareWithWidget(pairing) }
        updateWidgetSender()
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
        WidgetCenter.shared.reloadAllTimelines()
    }

    func unpair() {
        if sharing { setSharing(false) }
        if let pairing { Chat.shared.forget(pairing) }
        Vault.delete()
        pairing = nil
        lastSent = nil
        defaults.removeObject(forKey: "lastSent")
        WidgetCenter.shared.reloadAllTimelines()
    }

    func setInterval(_ minutes: Int) {
        guard minutes != interval else { return }
        interval = minutes
        defaults.set(minutes, forKey: "interval")
        if sharing { sendNow() }
    }

    func setSaver(_ on: Bool) {
        guard on != saver else { return }
        saver = on
        defaults.set(on, forKey: "saver")
        updateWidgetSender()
        guard sharing else { return }
        resume()
        sendNow()
    }

    func updateNow() {
        guard sharing else { return }
        problem = nil
        sendNow()
    }

    /// Called whenever the app comes to the screen.
    func opened() {
        if sharing, saver, -(lastSent ?? .distantPast).timeIntervalSinceNow > 60 { sendNow() }
    }

    private func updateWidgetSender() { Vault.widgetSender = sharing && saver && pairing != nil ? name : nil }

    func setSharing(_ on: Bool) {
        sharing = on
        problem = nil
        defaults.set(on, forKey: "sharing")
        updateWidgetSender()
        if on {
            resume()
            sendNow()
        } else {
            timer?.invalidate()
            timer = nil
            fixDeadline = nil
            updating = false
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
        manager.showsBackgroundLocationIndicator = true
        if fixDeadline == nil {
            manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
            if saver { manager.stopUpdatingLocation() } else { manager.startUpdatingLocation() }
        }
        // Wakes the app in battery saver mode. Also lets iOS relaunch it after it was closed for memory
        // or after a restart, once the phone moves.
        manager.startMonitoringSignificantLocationChanges()
        if timer == nil {
            timer = Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { _ in
                MainActor.assumeIsolated { Sharer.shared.tick() }
            }
        }
        tick()
    }

    private func sendNow() {
        guard fixDeadline == nil else {
            scheduleNext() // a fix is already on its way
            return
        }
        nextDue = .distantPast
        tick()
    }

    private func scheduleNext() {
        nextDue = saver ? .distantFuture : Date().addingTimeInterval(Double(interval) * 60)
    }

    private func tick() {
        guard sharing, timer != nil else { return }
        Chat.shared.followConversation()
        if let deadline = fixDeadline {
            if Date() >= deadline { finishFix() }
        } else if Date() >= nextDue {
            scheduleNext()
            Chat.shared.checkInBackground()
            bestFix = nil
            updating = true
            fixDeadline = Date().addingTimeInterval(25)
            manager.desiredAccuracy = kCLLocationAccuracyBest
            if saver { manager.startUpdatingLocation() }
        }
    }

    private func finishFix() {
        // Keeps the app awake for the upload after the location session ends.
        let task = UIApplication.shared.beginBackgroundTask()
        fixDeadline = nil
        lastFixEnd = Date()
        manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
        if saver { manager.stopUpdatingLocation() }
        guard let fix = bestFix, let pairing else {
            failed("No location found. Is location switched on?")
            UIApplication.shared.endBackgroundTask(task)
            return
        }
        let position = Position(
            name: name, lat: fix.coordinate.latitude, lon: fix.coordinate.longitude,
            accuracy: fix.horizontalAccuracy, time: Int(fix.timestamp.timeIntervalSince1970), everyMinutes: saver ? 0 : interval
        )
        Task {
            do {
                try await Api.send(position, pairing: pairing)
                log.info("Position sent")
                updating = false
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
        updating = false
        guard sharing else { return }
        log.error("Send failed")
        problem = text
        nextDue = min(nextDue, Date().addingTimeInterval(60)) // try again in a minute
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        // In battery saver mode a location without a running fix means that the phone has moved.
        if saver, fixDeadline == nil, -lastFixEnd.timeIntervalSinceNow > 60 { nextDue = .distantPast }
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
