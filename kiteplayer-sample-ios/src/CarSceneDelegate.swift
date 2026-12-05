import CarPlay
import KotlinModules

/// The CarPlay screen. iOS creates it from the scene manifest in Info.plist, and only with Apple's
/// CarPlay audio entitlement on the app.
final class CarSceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate {
    func templateApplicationScene(
        _ templateApplicationScene: CPTemplateApplicationScene,
        didConnect interfaceController: CPInterfaceController
    ) {
        SampleCarPlay.shared.connect(interfaceController: interfaceController)
    }

    func templateApplicationScene(
        _ templateApplicationScene: CPTemplateApplicationScene,
        didDisconnectInterfaceController interfaceController: CPInterfaceController
    ) {
        SampleCarPlay.shared.disconnect()
    }
}
