import SwiftUI
import UIKit
import SubmarineShared

@main
struct SubmarineIosApp: App {
    var body: some Scene {
        WindowGroup {
            SharedRoot()
                .ignoresSafeArea(.container)
        }
    }
}

private struct SharedRoot: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.mainViewController(palette: "ocean", actions: nil)
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}
