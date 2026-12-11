import UIKit
import livekit_react_native

@main
class AppDelegate: UIResponder, UIApplicationDelegate {
  func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
  ) -> Bool {
    // As the LiveKit React Native SDK asks, before React Native starts (SceneDelegate)
    LivekitReactNative.setup()
    return true
  }
}
