import SwiftUI
import UIKit
import UserNotifications

@MainActor
final class SubmarineAppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(_ application: UIApplication,
                     didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        PushNotifications.shared.launch()
        return true
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                            withCompletionHandler completion: @escaping (UNNotificationPresentationOptions) -> Void) {
        let content = notification.request.content
        let isMessage = content.userInfo[PushNotifications.messageNotificationKey] as? Bool == true
        let chat = PushNotifications.chat(from: content.userInfo)
        let hasChat = content.userInfo["submarine_chat"] != nil
        let isRedacted = content.userInfo[NotificationPrivacy.privateKey] as? Bool == true
        let includesPreview = content.userInfo[NotificationPrivacy.previewIncludedKey] as? Bool ?? isMessage
        let hasSound = content.sound != nil
        let identifier = notification.request.identifier
        Task { @MainActor in
            if hasChat && !isRedacted && (NotificationPrivacy.hidesDetails || (includesPreview && !NotificationPrivacy.showsPreviews)) {
                center.removeDeliveredNotifications(withIdentifiers: [identifier])
                completion([])
                return
            }
            if isMessage, let chat, PushNotifications.shared.suppressVisibleMessage(chat) {
                completion([])
                return
            }
            let showBanners = UserDefaults.standard.object(forKey: PushNotifications.foregroundMessageBannersKey) as? Bool ?? true
            var options: UNNotificationPresentationOptions = [.list]
            if !isMessage || showBanners { options.insert(.banner) }
            if hasSound { options.insert(.sound) }
            completion(options)
        }
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        PushNotifications.shared.registered(deviceToken)
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        PushNotifications.shared.registrationFailed(error)
    }

    func application(_ application: UIApplication, didReceiveRemoteNotification userInfo: [AnyHashable: Any],
                     fetchCompletionHandler completion: @escaping (UIBackgroundFetchResult) -> Void) {
        Task { completion(await PushNotifications.shared.handle(userInfo)) }
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse,
                                            withCompletionHandler completion: @escaping () -> Void) {
        if response.actionIdentifier == UNNotificationDefaultActionIdentifier,
           let chat = PushNotifications.chat(from: response.notification.request.content.userInfo) {
            Task { @MainActor in NotificationPrivacy.openChat(chat) }
        }
        completion()
    }

    static func apply(automatic: Bool) {
        let defaults = UserDefaults.standard
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        if !automatic, let orientation = scenes.first(where: { $0.activationState == .foregroundActive })?.interfaceOrientation,
           orientation != .unknown {
            defaults.set(orientation.rawValue, forKey: "lockedInterfaceOrientation")
        }
        for scene in scenes {
            for window in scene.windows {
                window.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
            }
        }
    }

    func application(_ application: UIApplication, supportedInterfaceOrientationsFor window: UIWindow?) -> UIInterfaceOrientationMask {
        let defaults = UserDefaults.standard
        let automatic = defaults.object(forKey: "autoRotateScreen") as? Bool ?? true
        if automatic { return UIDevice.current.userInterfaceIdiom == .pad ? .all : .allButUpsideDown }
        let stored = UIInterfaceOrientation(rawValue: defaults.integer(forKey: "lockedInterfaceOrientation"))
        switch stored {
        case .landscapeLeft: return .landscapeLeft
        case .landscapeRight: return .landscapeRight
        case .portraitUpsideDown: return .portraitUpsideDown
        default: return .portrait
        }
    }
}

struct ScreenTurn: Equatable {
    let degrees: Double
    let transition: Double
    let sequence: UUID = UUID()
}

struct ScreenRotationReporter: UIViewControllerRepresentable {
    let onTurn: (ScreenTurn) -> Void
    let onOrientation: (UIInterfaceOrientation) -> Void

    func makeUIViewController(context: Context) -> Reporter {
        Reporter(onTurn: onTurn, onOrientation: onOrientation)
    }

    func updateUIViewController(_ controller: Reporter, context: Context) {
        controller.onTurn = onTurn
        controller.onOrientation = onOrientation
    }

    final class Reporter: UIViewController {
        var onTurn: (ScreenTurn) -> Void
        var onOrientation: (UIInterfaceOrientation) -> Void
        private var previousOrientation: UIInterfaceOrientation?

        init(onTurn: @escaping (ScreenTurn) -> Void, onOrientation: @escaping (UIInterfaceOrientation) -> Void) {
            self.onTurn = onTurn
            self.onOrientation = onOrientation
            super.init(nibName: nil, bundle: nil)
        }

        required init?(coder: NSCoder) { nil }

        override func viewDidLoad() {
            super.viewDidLoad()
            view.backgroundColor = .clear
            view.isOpaque = false
        }

        override func viewDidAppear(_ animated: Bool) {
            super.viewDidAppear(animated)
            reportOrientation()
        }

        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            reportOrientation()
        }

        private func reportOrientation() {
            guard let orientation = view.window?.windowScene?.interfaceOrientation,
                  orientation != previousOrientation else { return }
            previousOrientation = orientation
            Task { @MainActor [weak self] in self?.onOrientation(orientation) }
        }

        override func viewWillTransition(to size: CGSize, with coordinator: UIViewControllerTransitionCoordinator) {
            super.viewWillTransition(to: size, with: coordinator)
            coordinator.animate(alongsideTransition: nil) { [weak self] _ in
                self?.reportOrientation()
            }
            let transform = coordinator.targetTransform
            let angle = atan2(transform.b, transform.a) * 180 / .pi
            guard abs(angle) >= 45 else { return }
            onTurn(ScreenTurn(degrees: angle, transition: coordinator.transitionDuration))
        }
    }
}
