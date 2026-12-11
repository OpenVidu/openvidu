import LiveKit
import UIKit

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {
    func application(_: UIApplication,
                     didFinishLaunchingWithOptions _: [UIApplication.LaunchOptionsKey: Any]?) -> Bool
    {
        // Before anything else of the SDK logs
        LiveKitSDK.setLogger(NSLogLogger())
        #if targetEnvironment(simulator)
        // In manual rendering mode the SDK's audio engine opens no audio device: no
        // microphone permission to grant, and nothing that depends on the audio
        // devices of the Mac (a CI runner records silence). WebRTC still pulls the
        // remote audio every 10 ms, so it is received and counted as if played out,
        // and the microphone track sends what the app mixes into it (the test tone)
        do {
            try AudioManager.shared.setManualRenderingMode(true)
        } catch {
            NSLog("OpenViduE2E: could not turn on the manual rendering mode of the audio: \(error)")
        }
        #endif
        return true
    }

    func application(_: UIApplication, configurationForConnecting connectingSceneSession: UISceneSession,
                     options _: UIScene.ConnectionOptions) -> UISceneConfiguration
    {
        let configuration = UISceneConfiguration(name: nil, sessionRole: connectingSceneSession.role)
        configuration.delegateClass = SceneDelegate.self
        return configuration
    }
}

final class SceneDelegate: UIResponder, UIWindowSceneDelegate {
    var window: UIWindow?

    func scene(_ scene: UIScene, willConnectTo _: UISceneSession, options _: UIScene.ConnectionOptions) {
        guard let windowScene = scene as? UIWindowScene else { return }
        let window = UIWindow(windowScene: windowScene)
        window.rootViewController = MainViewController()
        window.makeKeyAndVisible()
        self.window = window
    }
}

/// Every message of the LiveKit SDK, debug ones included, through NSLog: its
/// default logger writes them at OSLog's info and debug levels, which the
/// Simulator does not keep, and the e2e test prints what the app logged when it
/// fails. WebRTC's own log, from info up (the interfaces it gathers candidates on,
/// its candidates, the states of its connections), can only be reached through
/// the SDK's OSLogger, which writes it at OSLog's levels: its info lines stay in
/// memory, kept when an error follows them, and `log stream --level info` shows
/// them all (not in CI, where it costs the iPhone's log daemon most of a processor)
struct NSLogLogger: LiveKit.Logger {
    private let webRTC = OSLogger(minLevel: .info, rtc: true, ffi: false)

    // swiftlint:disable:next function_parameter_count
    func log(_ message: @autoclosure () -> CustomStringConvertible,
             _ level: LogLevel,
             source _: @autoclosure () -> String?,
             file _: StaticString,
             type: Any.Type,
             function: StaticString,
             line _: UInt,
             metaData _: ScopedMetadataContainer)
    {
        NSLog("LiveKit [%@] %@.%@ %@", "\(level)", "\(type)", "\(function)", "\(message())")
    }
}
