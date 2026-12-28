import BackgroundTasks
import SwiftUI
import UserNotifications

@main
struct TwoPinApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var sharer = Sharer.shared
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            Group {
                if let pairing = sharer.pairing { HomeView(pairing: pairing) } else { SetupView() }
            }
            .environmentObject(sharer)
            .environmentObject(Chat.shared)
            .tint(Color.twoPin)
            // A tap on an ntfy alert leads here.
            .onOpenURL { if $0.host() == "chat", sharer.pairing != nil { Chat.shared.isOpen = true } }
        }
        .onChange(of: phase) { if phase == .background { Chat.scheduleCheck() } }
        // An extra look for messages when iOS grants one, also while sharing is off.
        .backgroundTask(.appRefresh(Chat.taskID)) {
            Chat.scheduleCheck()
            await Chat.shared.check()
        }
    }
}

final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        Sharer.shared.resume() // also runs when iOS relaunches the app in the background
        return true
    }

    /// A tap on a message notification leads straight to the chat.
    @MainActor
    func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        Chat.shared.isOpen = true
    }

    /// Shown as a banner while another part of the app is on the screen.
    @MainActor
    func userNotificationCenter(
        _ center: UNUserNotificationCenter, willPresent notification: UNNotification
    ) async -> UNNotificationPresentationOptions {
        Chat.shared.visible ? [] : [.banner, .sound]
    }
}
