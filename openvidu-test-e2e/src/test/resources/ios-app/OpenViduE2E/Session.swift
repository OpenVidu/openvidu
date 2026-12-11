import AVFoundation
import LiveKit
import UIKit

/// The Room of the app, the events it received and what its tracks capture,
/// send, receive and decode, which ``status()`` gives as the JSON the e2e test
/// reads. It is the Room's delegate, so its callbacks come from the SDK's own
/// threads: what it keeps is behind a lock, and what the views must show goes to
/// the main thread through ``onRemoteVideo``.
final class Session: NSObject, RoomDelegate, @unchecked Sendable {
    /// As LiveKit recommends for apps: receive each video at the size of its view,
    /// and publish only the camera layers someone receives. The statistics of the
    /// remote tracks (and, with the same option, of the microphone) feed the status
    let room = Room(roomOptions: RoomOptions(adaptiveStream: true,
                                             dynacast: true,
                                             reportRemoteTrackStatistics: true))
    let testTone = TestTone()

    /// Called on the main thread when a remote video is subscribed (with its track)
    /// or unsubscribed (nil)
    var onRemoteVideo: (@MainActor (String, RemoteVideoTrack?) -> Void)?

    /// Called on the main thread when the local camera track is published
    var onLocalVideo: (@MainActor (LocalVideoTrack?) -> Void)?

    private let lock = NSLock()
    // Number of Room events received, by name; and of the participant events of the
    // local participant and of each remote one (by identity, kept after it leaves)
    private var events: [String: Int] = [:]
    private var localEvents: [String: Int] = [:]
    private var remoteEvents: [String: [String: Int]] = [:]
    private var streamStates: [String: String] = [:]
    private var dataReceived: [[String: Any]] = []
    private var lastError: String?
    private var videoReceivers: [String: VideoReceiver] = [:]
    private var audioReceivers: [String: AudioReceiver] = [:]
    private var testPattern: TestPattern?

    override init() {
        super.init()
        room.add(delegate: self)
        AudioManager.shared.capturePostProcessingDelegate = testTone
    }

    // MARK: - Actions

    /// Connects, and publishes the camera (with the codec, "" for the SDK's
    /// default, VP8, and simulcast or not) and the microphone
    func connect(url: String, token: String, codec: String, simulcast: Bool) async {
        set(error: nil)
        do {
            try await room.connect(url: url, token: token, connectOptions: Self.connectOptions)
        } catch {
            set(error: "Could not connect to \(url): \(error)")
            return
        }
        do {
            try await publishCamera(codec: codec, simulcast: simulcast)
        } catch {
            set(error: "Could not publish the camera: \(error)")
        }
        do {
            try await room.localParticipant.setMicrophone(enabled: true)
        } catch {
            set(error: "Could not publish the microphone: \(error)")
        }
    }

    /// The SDK's default timeouts are 10 s for the WebSocket and for each peer
    /// connection to connect: the e2e tests of CI run the server in a virtual
    /// machine nested in the runner's own, where the first connection of a Room
    /// has taken longer (as for livekit-client in Safari)
    private static let connectOptions = ConnectOptions(socketConnectTimeoutInterval: 30,
                                                       primaryTransportConnectTimeout: 30,
                                                       publisherTransportConnectTimeout: 30)

    private func publishCamera(codec: String, simulcast: Bool) async throws {
        let options = VideoPublishOptions(simulcast: simulcast,
                                          preferredCodec: codec.isEmpty ? nil : VideoCodec.from(name: codec))
        let track: LocalVideoTrack
        #if targetEnvironment(simulator)
        // The Simulator has no camera: a camera track of generated frames
        track = await LocalVideoTrack.createBufferTrack(name: "camera",
                                                       source: .camera,
                                                       options: BufferCaptureOptions(
                                                           dimensions: Dimensions(width: Int32(TestPattern.width),
                                                                                  height: Int32(TestPattern.height)),
                                                           fps: TestPattern.fps),
                                                       reportStatistics: true)
        guard let capturer = track.capturer as? BufferCapturer else {
            throw NSError(domain: "OpenViduE2E", code: 1,
                          userInfo: [NSLocalizedDescriptionKey: "The buffer track has no BufferCapturer"])
        }
        let pattern = TestPattern(capturer: capturer)
        pattern.start()
        lock.withLock { testPattern = pattern }
        _ = try await room.localParticipant.publish(videoTrack: track, options: options)
        #else
        guard let publication = try await room.localParticipant.setCamera(enabled: true, publishOptions: options),
              let cameraTrack = publication.track as? LocalVideoTrack
        else {
            throw NSError(domain: "OpenViduE2E", code: 2,
                          userInfo: [NSLocalizedDescriptionKey: "No camera track was published"])
        }
        track = cameraTrack
        #endif
        if let sid = track.sid?.stringValue {
            let receiver = VideoReceiver()
            lock.withLock { videoReceivers[sid] = receiver }
            track.add(videoRenderer: receiver)
        }
        await MainActor.run { self.onLocalVideo?(track) }
    }

    func disconnect() async {
        await room.disconnect()
    }

    /// Turns the camera or the microphone off (mutes its track) or on
    func setEnabled(source: Track.Source, enabled: Bool) async {
        do {
            if source == .camera {
                try await room.localParticipant.setCamera(enabled: enabled)
            } else {
                try await room.localParticipant.setMicrophone(enabled: enabled)
            }
        } catch {
            set(error: "Could not turn the \(source == .camera ? "camera" : "microphone") "
                + "\(enabled ? "on" : "off"): \(error)")
        }
    }

    func sendData() async {
        do {
            try await room.localParticipant.publish(data: Data("Hello from iOS".utf8),
                                                    options: DataPublishOptions(topic: "openvidu-e2e",
                                                                                reliable: true))
        } catch {
            set(error: "Could not send the data message: \(error)")
        }
    }

    private func set(error: String?) {
        if let error { NSLog("OpenViduE2E: \(error)") }
        lock.withLock { lastError = error }
    }

    // MARK: - Events

    private func count(_ event: String, of participant: Participant? = nil) {
        lock.withLock {
            events[event, default: 0] += 1
            if participant is LocalParticipant {
                localEvents[event, default: 0] += 1
            } else if let identity = participant?.identity?.stringValue {
                remoteEvents[identity, default: [:]][event, default: 0] += 1
            }
        }
    }

    func room(_: Room, didUpdateConnectionState _: ConnectionState, from _: ConnectionState) {
        count("ConnectionStateChanged")
    }

    func roomDidConnect(_: Room) {
        count("Connected")
    }

    func roomIsReconnecting(_: Room) {
        count("Reconnecting")
    }

    func roomDidReconnect(_: Room) {
        count("Reconnected")
    }

    func room(_: Room, didFailToConnectWithError error: LiveKitError?) {
        count("FailedToConnect")
        if let error { set(error: "\(error)") }
    }

    func room(_: Room, didDisconnectWithError error: LiveKitError?) {
        count("Disconnected")
        if let error { set(error: "\(error)") }
        let pattern = lock.withLock {
            let pattern = testPattern
            testPattern = nil
            videoReceivers.removeAll()
            audioReceivers.removeAll()
            return pattern
        }
        pattern?.stop()
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                self.onLocalVideo?(nil)
            }
        }
    }

    func room(_: Room, didUpdateMetadata _: String?) {
        count("RoomMetadataChanged")
    }

    func room(_: Room, participantDidConnect participant: RemoteParticipant) {
        count("ParticipantConnected", of: participant)
    }

    func room(_: Room, participantDidDisconnect participant: RemoteParticipant) {
        count("ParticipantDisconnected", of: participant)
    }

    func room(_: Room, didUpdateSpeakingParticipants _: [Participant]) {
        count("ActiveSpeakersChanged")
    }

    func room(_: Room, participant: Participant, didUpdateMetadata _: String?) {
        count("ParticipantMetadataChanged", of: participant)
    }

    func room(_: Room, participant: Participant, didUpdateName _: String) {
        count("ParticipantNameChanged", of: participant)
    }

    func room(_: Room, participant: Participant, didUpdateState _: ParticipantState) {
        count("ParticipantStateChanged", of: participant)
    }

    func room(_: Room, participant: Participant, didUpdateConnectionQuality _: ConnectionQuality) {
        count("ConnectionQualityChanged", of: participant)
    }

    func room(_: Room, participant: Participant, didUpdatePermissions _: ParticipantPermissions) {
        count("ParticipantPermissionsChanged", of: participant)
    }

    func room(_: Room, participant: Participant, didUpdateAttributes _: [String: String]) {
        count("ParticipantAttributesChanged", of: participant)
    }

    func room(_: Room, participant: LocalParticipant, didPublishTrack _: LocalTrackPublication) {
        count("LocalTrackPublished", of: participant)
    }

    func room(_: Room, participant: LocalParticipant, didUnpublishTrack _: LocalTrackPublication) {
        count("LocalTrackUnpublished", of: participant)
    }

    func room(_: Room, participant: LocalParticipant, remoteDidSubscribeTrack _: LocalTrackPublication) {
        count("LocalTrackSubscribed", of: participant)
    }

    func room(_: Room, participant: RemoteParticipant, didPublishTrack _: RemoteTrackPublication) {
        count("TrackPublished", of: participant)
    }

    func room(_: Room, participant: RemoteParticipant, didUnpublishTrack _: RemoteTrackPublication) {
        count("TrackUnpublished", of: participant)
    }

    func room(_: Room, participant: RemoteParticipant, didSubscribeTrack publication: RemoteTrackPublication) {
        count("TrackSubscribed", of: participant)
        let sid = publication.sid.stringValue
        if let track = publication.track as? RemoteVideoTrack {
            let receiver = VideoReceiver()
            lock.withLock { videoReceivers[sid] = receiver }
            track.add(videoRenderer: receiver)
            DispatchQueue.main.async {
                MainActor.assumeIsolated {
                    self.onRemoteVideo?(sid, track)
                }
            }
        } else if let track = publication.track as? RemoteAudioTrack {
            let receiver = AudioReceiver()
            lock.withLock { audioReceivers[sid] = receiver }
            track.add(audioRenderer: receiver)
        }
    }

    func room(_: Room, participant: RemoteParticipant, didUnsubscribeTrack publication: RemoteTrackPublication) {
        count("TrackUnsubscribed", of: participant)
        let sid = publication.sid.stringValue
        let (video, audio) = lock.withLock {
            (videoReceivers.removeValue(forKey: sid), audioReceivers.removeValue(forKey: sid))
        }
        if let video, let track = publication.track as? RemoteVideoTrack {
            track.remove(videoRenderer: video)
        }
        if let audio, let track = publication.track as? RemoteAudioTrack {
            track.remove(audioRenderer: audio)
        }
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                self.onRemoteVideo?(sid, nil)
            }
        }
    }

    func room(_: Room, participant: RemoteParticipant, didFailToSubscribeTrackWithSid _: Track.Sid,
              error: LiveKitError)
    {
        count("TrackSubscriptionFailed", of: participant)
        set(error: "\(error)")
    }

    func room(_: Room, participant: RemoteParticipant?, didReceiveData data: Data, forTopic topic: String,
              encryptionType _: EncryptionType)
    {
        count("DataReceived", of: participant)
        let message: [String: Any] = [
            "from": orNull(participant?.identity?.stringValue),
            "topic": topic,
            "text": String(decoding: data, as: UTF8.self),
        ]
        lock.withLock {
            dataReceived.append(message)
            if dataReceived.count > 10 {
                dataReceived.removeFirst()
            }
        }
    }

    func room(_: Room, participant: Participant, trackPublication _: TrackPublication, didUpdateIsMuted isMuted: Bool) {
        count(isMuted ? "TrackMuted" : "TrackUnmuted", of: participant)
    }

    func room(_: Room, participant: RemoteParticipant, trackPublication: RemoteTrackPublication,
              didUpdateStreamState streamState: StreamState)
    {
        count("TrackStreamStateChanged", of: participant)
        lock.withLock {
            streamStates[trackPublication.sid.stringValue] = streamState == .active ? "ACTIVE" : "PAUSED"
        }
    }

    // MARK: - Status

    /// Everything the e2e test asserts (see OpenViduIOSAppUser in the tests):
    ///
    ///     {"sdk":"swift","sdkVersion":"2.21.0","state":"CONNECTED","identity":"...","error":null,
    ///      "connectionQuality":"EXCELLENT","speaking":true,"activeSpeakers":["..."],
    ///      "events":{"Connected":1,...},"data":[{"from":"...","topic":"...","text":"..."}],
    ///      "roomMetadata":"...","localParticipant":{"name":"...","metadata":"...","attributes":{...},
    ///        "state":"ACTIVE","canPublish":true,"events":{"LocalTrackPublished":2,...}},
    ///      "remoteEvents":{"<identity>":{"TrackSubscribed":2,...},...},
    ///      "local":[{"sid":"TR_...","kind":"video","source":"CAMERA","muted":false,"frames":300,"width":640,
    ///                "height":360,"layers":[{"rid":"h","active":true,"codec":"video/VP8",...},...]},
    ///               {"sid":"TR_...","kind":"audio","source":"MICROPHONE","muted":false,"samples":96000,"level":5792}],
    ///      "remote":[{"identity":"...","connectionQuality":"EXCELLENT","speaking":false,"name":"...",
    ///        "metadata":"...","attributes":{...},"state":"ACTIVE","tracks":[
    ///         {"sid":"TR_...","kind":"video",...,"subscribed":true,"streamState":"ACTIVE","frames":120,
    ///          "width":640,"height":360,"codec":"video/VP8","decoder":"libvpx","inbound":{...}},
    ///         {"sid":"TR_...","kind":"audio",...,"subscribed":true,"samples":96000,"level":3000,
    ///          "inbound":{...}}]}]}
    func status() -> [String: Any] {
        let local = room.localParticipant
        let (events, localEvents, remoteEvents, streamStates, data, lastError, videoReceivers, audioReceivers) =
            lock.withLock {
                (self.events, self.localEvents, self.remoteEvents, self.streamStates, self.dataReceived,
                 self.lastError, self.videoReceivers, self.audioReceivers)
            }

        func publicationJSON(_ publication: TrackPublication) -> [String: Any] {
            let sid = publication.sid.stringValue
            var json: [String: Any] = [
                "sid": sid,
                "kind": Names.kind(publication.kind),
                "source": Names.source(publication.source),
                "muted": publication.isMuted,
            ]
            if let receiver = videoReceivers[sid] {
                let counters = receiver.counters
                json["frames"] = counters.frames
                json["width"] = counters.width
                json["height"] = counters.height
            }
            if let receiver = audioReceivers[sid] {
                let counters = receiver.counters
                json["samples"] = counters.samples
                json["level"] = counters.level
            }
            return json
        }

        var localTracks: [[String: Any]] = []
        for publication in local.trackPublications.values {
            var json = publicationJSON(publication)
            if publication.kind == .video {
                json["layers"] = Stats.outboundVideoLayers(publication.track?.statistics)
            } else if publication.source == .microphone {
                // What the microphone track sends, counted where the test tone is mixed in
                let counters = testTone.counters
                json["samples"] = counters.samples
                json["level"] = counters.level
            }
            localTracks.append(json)
        }

        var remote: [[String: Any]] = []
        for participant in room.remoteParticipants.values {
            var tracks: [[String: Any]] = []
            for publication in participant.trackPublications.values {
                var json = publicationJSON(publication)
                json["subscribed"] = publication.isSubscribed
                json["streamState"] = orNull(streamStates[publication.sid.stringValue])
                let kind = publication.kind == .video ? "video" : "audio"
                if let inbound = Stats.inbound(publication.track?.statistics, kind: kind) {
                    json["inbound"] = inbound
                    json["codec"] = orNull(inbound["codec"])
                    if kind == "video" {
                        json["decoder"] = orNull(inbound["decoder"])
                    }
                }
                tracks.append(json)
            }
            var json = participantJSON(participant)
            json["identity"] = orNull(participant.identity?.stringValue)
            json["connectionQuality"] = Names.quality(participant.connectionQuality)
            json["speaking"] = participant.isSpeaking
            json["tracks"] = tracks
            remote.append(json)
        }

        var localParticipant = participantJSON(local)
        localParticipant["canPublish"] = local.permissions.canPublish
        localParticipant["events"] = localEvents

        return [
            "sdk": "swift",
            "sdkVersion": LiveKitSDK.version,
            "state": Names.state(room.connectionState),
            "identity": orNull(local.identity?.stringValue),
            "error": orNull(lastError),
            "connectionQuality": Names.quality(local.connectionQuality),
            "speaking": local.isSpeaking,
            "activeSpeakers": room.activeSpeakers.map { $0.identity?.stringValue ?? "" },
            "events": events,
            "data": data,
            "roomMetadata": orNull(room.metadata),
            "localParticipant": localParticipant,
            "remoteEvents": remoteEvents,
            "local": localTracks,
            "remote": remote,
        ]
    }

    /// What the server can change of a participant
    private func participantJSON(_ participant: Participant) -> [String: Any] {
        [
            "name": orNull(participant.name),
            "metadata": orNull(participant.metadata),
            "attributes": participant.attributes,
            "state": Names.participantState(participant.state),
        ]
    }
}

/// The value, or JSON's null
func orNull(_ value: Any?) -> Any {
    value ?? NSNull()
}

/// The names the Android app gives to the SDK's enums
enum Names {
    static func state(_ state: ConnectionState) -> String {
        switch state {
        case .disconnected: "DISCONNECTED"
        case .connecting: "CONNECTING"
        case .reconnecting: "RECONNECTING"
        case .connected: "CONNECTED"
        case .disconnecting: "DISCONNECTING"
        @unknown default: "UNKNOWN"
        }
    }

    static func quality(_ quality: ConnectionQuality) -> String {
        switch quality {
        case .excellent: "EXCELLENT"
        case .good: "GOOD"
        case .poor: "POOR"
        case .lost: "LOST"
        case .unknown: "UNKNOWN"
        @unknown default: "UNKNOWN"
        }
    }

    static func participantState(_ state: ParticipantState) -> String {
        switch state {
        case .joining: "JOINING"
        case .joined: "JOINED"
        case .active: "ACTIVE"
        case .disconnected: "DISCONNECTED"
        case .unknown: "UNKNOWN"
        @unknown default: "UNKNOWN"
        }
    }

    static func kind(_ kind: Track.Kind) -> String {
        switch kind {
        case .audio: "audio"
        case .video: "video"
        case .none: "none"
        @unknown default: "none"
        }
    }

    static func source(_ source: Track.Source) -> String {
        switch source {
        case .camera: "CAMERA"
        case .microphone: "MICROPHONE"
        case .screenShareVideo: "SCREEN_SHARE"
        case .screenShareAudio: "SCREEN_SHARE_AUDIO"
        case .unknown: "UNKNOWN"
        @unknown default: "UNKNOWN"
        }
    }
}

/// The WebRTC statistics the SDK gathers for each track every second
enum Stats {
    /// The value, or null when missing or not a finite number, which JSON cannot hold
    private static func value(_ value: Any?) -> Any {
        guard let value else { return NSNull() }
        if let double = value as? Double, !double.isFinite {
            return NSNull()
        }
        return value
    }

    private static func codecs(_ statistics: TrackStatistics) -> [String: String] {
        var codecs: [String: String] = [:]
        for codec in statistics.codec {
            if let mimeType = codec.mimeType {
                codecs[codec.id] = mimeType
            }
        }
        return codecs
    }

    /// One per simulcast layer (rid "q", "h" and "f"), or a single one with SVC
    static func outboundVideoLayers(_ statistics: TrackStatistics?) -> [[String: Any]] {
        guard let statistics else { return [] }
        let codecs = Self.codecs(statistics)
        return statistics.outboundRtpStream
            .filter { $0.kind == "video" }
            .sorted { ($0.rid ?? "") < ($1.rid ?? "") }
            .map { layer in
                [
                    "rid": value(layer.rid),
                    "active": value(layer.active),
                    "codec": value(layer.codecId.flatMap { codecs[$0] }),
                    "scalabilityMode": value(layer.scalabilityMode),
                    "encoder": value(layer.encoderImplementation),
                    "width": value(layer.frameWidth),
                    "height": value(layer.frameHeight),
                    "framesEncoded": value(layer.framesEncoded),
                    "fps": value(layer.framesPerSecond),
                    "limitation": value(layer.qualityLimitationReason?.rawValue),
                ]
            }
    }

    /// The inbound-rtp statistics of the receiver of a remote track
    static func inbound(_ statistics: TrackStatistics?, kind: String) -> [String: Any]? {
        guard let statistics,
              let inbound = statistics.inboundRtpStream.first(where: { $0.kind == kind })
        else { return nil }
        let codecs = Self.codecs(statistics)
        var json: [String: Any] = [
            "codec": value(inbound.codecId.flatMap { codecs[$0] }),
            "ssrc": value(inbound.ssrc),
            "packetsReceived": value(inbound.packetsReceived),
            "packetsLost": value(inbound.packetsLost),
            "jitter": value(inbound.jitter),
        ]
        if kind == "video" {
            json["decoder"] = value(inbound.decoderImplementation)
            json["framesReceived"] = value(inbound.framesReceived)
            json["framesDecoded"] = value(inbound.framesDecoded)
            json["frameWidth"] = value(inbound.frameWidth)
            json["frameHeight"] = value(inbound.frameHeight)
            json["keyFramesDecoded"] = value(inbound.keyFramesDecoded)
            json["pliCount"] = value(inbound.pliCount)
            json["nackCount"] = value(inbound.nackCount)
        } else {
            json["totalSamplesDuration"] = value(inbound.totalSamplesDuration)
            json["totalAudioEnergy"] = value(inbound.totalAudioEnergy)
            json["audioLevel"] = value(inbound.audioLevel)
            json["concealedSamples"] = value(inbound.concealedSamples)
        }
        return json
    }
}
