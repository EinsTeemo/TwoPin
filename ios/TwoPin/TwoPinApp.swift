import SwiftUI

@main
struct TwoPinApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var sharer = Sharer.shared

    var body: some Scene {
        WindowGroup {
            Group {
                if let pairing = sharer.pairing { HomeView(pairing: pairing) } else { SetupView() }
            }
            .environmentObject(sharer)
            .tint(Color.twoPin)
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        Sharer.shared.resume() // also runs when iOS relaunches the app in the background
        return true
    }
}
