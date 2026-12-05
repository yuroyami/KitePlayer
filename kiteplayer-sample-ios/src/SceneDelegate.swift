import KotlinModules
import UIKit

/// The phone's window. iOS creates it from the scene manifest in Info.plist.
final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?

    func scene(
        _ scene: UIScene,
        willConnectTo session: UISceneSession,
        options connectionOptions: UIScene.ConnectionOptions
    ) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = SampleViewControllerKt.sampleViewController()
        window.makeKeyAndVisible()
        self.window = window
    }
}
