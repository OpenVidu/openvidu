import LiveKit
import UIKit

/// Joins a LiveKit Room with the URL and token typed in, publishes camera and
/// microphone, and shows every remote video, as the Android app of the tests does,
/// with the same controls. The e2e test drives it through Appium (XCUITest) by the
/// accessibility identifiers of its views, and reads, as JSON in the "status"
/// view (its accessibility value), its state, the events it received, what its
/// tracks capture, send, receive and decode (see ``Session/status()``).
///
/// In the iOS Simulator, which has no camera, the camera track sends generated
/// frames (``TestPattern``), and the microphone track sends no device's audio but
/// the test tone, when it is on (see AppDelegate).
final class MainViewController: UIViewController {
    private let session = Session()

    private let urlInput = MainViewController.textField("url", placeholder: "LiveKit URL", keyboard: .URL)
    private let tokenInput = MainViewController.textField("token", placeholder: "Access token", keyboard: .asciiCapable)
    private let codecInput = MainViewController.textField("codec", placeholder: "Codec (vp8)", keyboard: .asciiCapable)
    private let simulcastSwitch = MainViewController.toggle("simulcast", on: true)
    private let testToneSwitch = MainViewController.toggle("test_tone", on: false)
    private let cameraSwitch = MainViewController.toggle("camera", on: true)
    private let microphoneSwitch = MainViewController.toggle("microphone", on: true)
    private let largeVideosSwitch = MainViewController.toggle("large_videos", on: false)
    private let showVideosSwitch = MainViewController.toggle("show_videos", on: true)
    private let stateLabel = UILabel()
    private let statusLabel = UILabel()
    private let localVideo = VideoView()
    private let remoteVideos = UIStackView()
    private var remoteViews: [String: (view: VideoView, width: NSLayoutConstraint, height: NSLayoutConstraint)] = [:]
    private var statusTimer: Timer?

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground

        stateLabel.accessibilityIdentifier = "state"
        stateLabel.font = .boldSystemFont(ofSize: 14)
        // Everything the e2e test asserts, as JSON. Its size is fixed by the layout, so
        // that writing it twice a second lays out nothing else
        statusLabel.accessibilityIdentifier = "status"
        statusLabel.font = .monospacedSystemFont(ofSize: 6, weight: .regular)
        statusLabel.numberOfLines = 0
        statusLabel.lineBreakMode = .byCharWrapping
        // It takes the space left at the bottom, whatever its text
        statusLabel.setContentHuggingPriority(UILayoutPriority(1), for: .vertical)
        statusLabel.setContentCompressionResistancePriority(UILayoutPriority(1), for: .vertical)

        localVideo.accessibilityIdentifier = "local-video"
        localVideo.layoutMode = .fit
        remoteVideos.axis = .horizontal
        remoteVideos.spacing = 4
        remoteVideos.alignment = .top
        remoteVideos.accessibilityIdentifier = "remote_videos"

        let connect = Self.button("connect", title: "Connect")
        connect.addAction(UIAction { [weak self] _ in self?.connect() }, for: .touchUpInside)
        let disconnect = Self.button("disconnect", title: "Disconnect")
        disconnect.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            Task { await self.session.disconnect() }
        }, for: .touchUpInside)
        let sendData = Self.button("send_data", title: "Send data")
        sendData.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            Task { await self.session.sendData() }
        }, for: .touchUpInside)
        testToneSwitch.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            session.testTone.isEnabled = testToneSwitch.isOn
        }, for: .valueChanged)
        cameraSwitch.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            let on = cameraSwitch.isOn
            Task { await self.session.setEnabled(source: .camera, enabled: on) }
        }, for: .valueChanged)
        microphoneSwitch.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            let on = microphoneSwitch.isOn
            Task { await self.session.setEnabled(source: .microphone, enabled: on) }
        }, for: .valueChanged)
        largeVideosSwitch.addAction(UIAction { [weak self] _ in self?.resizeRemoteVideos() }, for: .valueChanged)
        showVideosSwitch.addAction(UIAction { [weak self] _ in
            guard let self else { return }
            // Each view, not their container: a video view tells adaptive stream whether
            // it is visible from its own isHidden
            for remote in remoteViews.values {
                remote.view.isHidden = !showVideosSwitch.isOn
            }
        }, for: .valueChanged)

        let videos = UIStackView(arrangedSubviews: [localVideo, remoteVideos])
        videos.axis = .horizontal
        videos.spacing = 4
        videos.alignment = .top

        let stack = UIStackView(arrangedSubviews: [
            urlInput,
            tokenInput,
            Self.row([codecInput, Self.labeled("Simulcast", simulcastSwitch), Self.labeled("Test tone", testToneSwitch)]),
            Self.row([connect, disconnect, stateLabel]),
            Self.row([Self.labeled("Camera", cameraSwitch), Self.labeled("Mic", microphoneSwitch), sendData]),
            Self.row([Self.labeled("Large videos", largeVideosSwitch), Self.labeled("Show videos", showVideosSwitch)]),
            videos,
            statusLabel,
        ])
        stack.axis = .vertical
        stack.spacing = 4
        stack.alignment = .fill
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 4),
            stack.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 8),
            stack.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -8),
            stack.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -4),
            codecInput.widthAnchor.constraint(equalToConstant: 100),
            // The local video, landscape like the test pattern
            localVideo.widthAnchor.constraint(equalToConstant: 64),
            localVideo.heightAnchor.constraint(equalToConstant: 36),
            videos.heightAnchor.constraint(greaterThanOrEqualToConstant: 180),
        ])

        session.onLocalVideo = { [weak self] track in
            self?.localVideo.track = track
        }
        session.onRemoteVideo = { [weak self] sid, track in
            self?.setRemoteVideo(sid: sid, track: track)
        }

        statusTimer = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated {
                self?.showStatus()
            }
        }
    }

    private func connect() {
        view.endEditing(true)
        let url = (urlInput.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let token = (tokenInput.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        // VP9 and AV1 are published with SVC instead of simulcast
        let codec = (codecInput.text ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let simulcast = simulcastSwitch.isOn
        session.testTone.isEnabled = testToneSwitch.isOn
        Task {
            await session.connect(url: url, token: token, codec: codec, simulcast: simulcast)
        }
    }

    // MARK: - Remote videos

    /// 16:9. 90 points high gets the 360p layer of a 1080p simulcast on a 3x screen
    /// (adaptive stream counts physical pixels), 180 points the 1080p one
    private var remoteVideoSize: CGSize {
        largeVideosSwitch.isOn ? CGSize(width: 320, height: 180) : CGSize(width: 160, height: 90)
    }

    private func setRemoteVideo(sid: String, track: RemoteVideoTrack?) {
        if let remote = remoteViews.removeValue(forKey: sid) {
            remote.view.track = nil
            remote.view.removeFromSuperview()
        }
        guard let track else { return }
        let videoView = VideoView()
        videoView.accessibilityIdentifier = "remote-video-\(sid)"
        videoView.layoutMode = .fit
        videoView.isHidden = !showVideosSwitch.isOn
        let size = remoteVideoSize
        let width = videoView.widthAnchor.constraint(equalToConstant: size.width)
        let height = videoView.heightAnchor.constraint(equalToConstant: size.height)
        NSLayoutConstraint.activate([width, height])
        remoteVideos.addArrangedSubview(videoView)
        videoView.track = track
        remoteViews[sid] = (videoView, width, height)
    }

    private func resizeRemoteVideos() {
        let size = remoteVideoSize
        for remote in remoteViews.values {
            remote.width.constant = size.width
            remote.height.constant = size.height
        }
    }

    // MARK: - Status

    private func showStatus() {
        let status = session.status()
        let state = status["state"] as? String ?? ""
        if stateLabel.text != state {
            stateLabel.text = state
        }
        guard let data = try? JSONSerialization.data(withJSONObject: status, options: [.sortedKeys]),
              let json = String(data: data, encoding: .utf8)
        else { return }
        statusLabel.text = json
        statusLabel.accessibilityValue = json
    }

    // MARK: - Views

    private static func textField(_ identifier: String, placeholder: String,
                                  keyboard: UIKeyboardType) -> UITextField
    {
        let field = UITextField()
        field.accessibilityIdentifier = identifier
        field.placeholder = placeholder
        field.borderStyle = .roundedRect
        field.keyboardType = keyboard
        // What the test types must arrive as it is
        field.autocorrectionType = .no
        field.autocapitalizationType = .none
        field.spellCheckingType = .no
        field.smartDashesType = .no
        field.smartQuotesType = .no
        field.smartInsertDeleteType = .no
        field.font = .systemFont(ofSize: 12)
        return field
    }

    private static func toggle(_ identifier: String, on: Bool) -> UISwitch {
        let toggle = UISwitch()
        toggle.accessibilityIdentifier = identifier
        toggle.isOn = on
        return toggle
    }

    private static func button(_ identifier: String, title: String) -> UIButton {
        let button = UIButton(type: .system)
        button.accessibilityIdentifier = identifier
        button.setTitle(title, for: .normal)
        return button
    }

    private static func labeled(_ title: String, _ toggle: UISwitch) -> UIView {
        let label = UILabel()
        label.text = title
        label.font = .systemFont(ofSize: 12)
        toggle.accessibilityLabel = title
        let row = UIStackView(arrangedSubviews: [label, toggle])
        row.axis = .horizontal
        row.spacing = 4
        row.alignment = .center
        return row
    }

    private static func row(_ views: [UIView]) -> UIStackView {
        let row = UIStackView(arrangedSubviews: views + [UIView()])
        row.axis = .horizontal
        row.spacing = 8
        row.alignment = .center
        return row
    }
}
