/// Joins a LiveKit Room with the URL and token typed in, publishes camera and
/// microphone, and shows every remote video. The e2e tests (OpenViduAndroidE2eTest,
/// and OpenViduIOSE2eTest in the iOS Simulator) drive it through Appium by the
/// semantics identifier of its widgets, which Android exposes as their resource-id
/// and iOS as their accessibility identifier, and read, as JSON in the "status"
/// widget (its content-desc on Android, its accessibility label on iOS), its
/// state, its connection quality, the events it counts, its tracks
/// with what its encoder sends of the camera, those of each remote participant
/// with what WebRTC receives and decodes of each, and the data messages it
/// received:
///
/// {"sdk":"flutter", "state":"CONNECTED", "identity":"...", "error":null, "connectionQuality":"EXCELLENT",
///  "events":{"ConnectionQualityChanged":1, "Reconnecting":1, "Reconnected":1},
///  "local":[{"sid":"TR_...", "kind":"video", "source":"CAMERA", "muted":false,
///    "layers":[{"rid":"f", "active":true, "codec":"video/VP8", "width":1280, ...}, ...]}, ...],
///  "remote":[{"identity":"...", "connectionQuality":"EXCELLENT", "tracks":[{"sid":"TR_...", "kind":"video",
///    "source":"CAMERA", "muted":false, "subscribed":true, "inbound":{"packetsReceived":..., "framesDecoded":...,
///    "frameWidth":..., "frameHeight":..., "codec":"video/VP8", ...}}, ...]}],
///  "data":[{"from":"...", "topic":"...", "text":"..."}]}
library;

import 'dart:async';
import 'dart:convert';

import 'package:flutter_webrtc/flutter_webrtc.dart' as rtc;
import 'package:livekit_client/livekit_client.dart';
// Not Flutter's ConnectionState (of a Future or Stream): the LiveKit SDK's, of a Room
import 'package:material_ui/material_ui.dart' hide ConnectionState;

const topic = 'openvidu-e2e';

// The WebRTC stats of what a remote track receives (its inbound-rtp), as the
// "inbound" of the track in the status
const videoStats = ['packetsReceived', 'bytesReceived', 'framesReceived', 'framesDecoded', 'framesDropped',
    'frameWidth', 'frameHeight', 'decoderImplementation'];
const audioStats = ['packetsReceived', 'bytesReceived', 'totalSamplesReceived', 'totalSamplesDuration',
    'totalAudioEnergy', 'audioLevel', 'concealedSamples'];

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  // Before the LiveKit SDK initializes WebRTC on first use, with no options: software
  // video codecs, as the native app decodes in software on the emulator, whose
  // "hardware" codecs (c2.goldfish.*) hand every frame to the host and fall behind
  await rtc.WebRTC.initialize(options: {'forceSWCodec': true});
  // The SDK's log in logcat (tag "flutter"), which the test prints when it fails,
  // at the level the native app logs its SDK
  setLoggingLevel(LoggerLevel.kINFO);
  logger.onRecord.listen((record) => debugPrint('livekit ${record.level.name}: ${record.message}'));
  runApp(const MaterialApp(home: E2eApp()));
}

class E2eApp extends StatefulWidget {
  const E2eApp({super.key});

  @override
  State<E2eApp> createState() => _E2eAppState();
}

class _E2eAppState extends State<E2eApp> {
  // As LiveKit recommends for apps, and as the native app does: receive each video
  // at the size of its view (in physical pixels, the SDK's default), and publish
  // only the camera layers someone receives
  final room = Room(roomOptions: const RoomOptions(adaptiveStream: true, dynacast: true));
  late final EventsListener<RoomEvent> listener;
  final url = TextEditingController();
  final token = TextEditingController();
  bool camera = true;
  bool microphone = true;
  bool largeVideos = false;
  bool showVideos = true;
  String? error;
  final List<Map<String, Object?>> data = [];
  final Map<String, int> events = {};
  final Map<String, Map<String, Object?>?> inbound = {};
  final Map<String, List<Map<String, Object?>>> outbound = {};
  String status = '';
  late final Timer statusTimer;
  late final Timer statsTimer;
  bool collecting = false;

  @override
  void initState() {
    super.initState();
    listener = room.createListener();
    listener.on<DataReceivedEvent>((event) {
      final from = event.participant?.identity ?? event.participantIdentity;
      data.add({'from': from.isEmpty ? null : from, 'topic': event.topic, 'text': utf8.decode(event.data)});
    });
    // The events the test waits for, by the name the native app gives them: an
    // outage makes the SDK schedule a reconnection (RoomAttemptReconnectEvent, once
    // per attempt), which is a resume (RoomResumingEvent) or a full reconnection
    // (RoomReconnectingEvent), both a ReconnectingEvent, and both end in
    // RoomReconnectedEvent. Without network the SDK waits for it to come back before
    // it resumes or reconnects, so only RoomAttemptReconnectEvent tells the outage
    // was noticed while it lasts; meanwhile the Room's state, which is that of its
    // signal connection, is DISCONNECTED
    listener
      ..on<ParticipantConnectionQualityUpdatedEvent>((_) => count('ConnectionQualityChanged'))
      ..on<RoomAttemptReconnectEvent>((_) => count('Reconnecting'))
      ..on<ReconnectingEvent>((_) => count('Reconnecting'))
      ..on<RoomReconnectedEvent>((_) => count('Reconnected'));
    statusTimer = Timer.periodic(const Duration(milliseconds: 500), (_) {
      setState(() => status = jsonEncode(statusJson()));
    });
    statsTimer = Timer.periodic(const Duration(seconds: 1), (_) => collectStats());
  }

  @override
  void dispose() {
    statusTimer.cancel();
    statsTimer.cancel();
    listener.dispose();
    room.dispose();
    url.dispose();
    token.dispose();
    super.dispose();
  }

  void count(String event) => events[event] = (events[event] ?? 0) + 1;

  static String sourceName(TrackSource source) => switch (source) {
        TrackSource.camera => 'CAMERA',
        TrackSource.microphone => 'MICROPHONE',
        TrackSource.screenShareVideo => 'SCREEN_SHARE',
        TrackSource.screenShareAudio => 'SCREEN_SHARE_AUDIO',
        TrackSource.unknown => 'UNKNOWN',
      };

  static Map<String, Object?> trackJson(TrackPublication publication) => {
        'sid': publication.sid,
        'kind': publication.kind.name.toLowerCase(),
        'source': sourceName(publication.source),
        'muted': publication.muted,
      };

  Map<String, Object?> statusJson() {
    final local = room.localParticipant;
    return {
      'sdk': 'flutter',
      'state': room.connectionState.name.toUpperCase(),
      'identity': (local == null || local.identity.isEmpty) ? null : local.identity,
      'error': error,
      'connectionQuality': (local?.connectionQuality ?? ConnectionQuality.unknown).name.toUpperCase(),
      'events': events,
      'local': local == null
          ? []
          : local.trackPublications.values
              .map((publication) => {
                    ...trackJson(publication),
                    if (publication.kind == TrackType.VIDEO) 'layers': outbound[publication.sid] ?? [],
                  })
              .toList(),
      'remote': room.remoteParticipants.values
          .map((participant) => {
                'identity': participant.identity,
                'connectionQuality': participant.connectionQuality.name.toUpperCase(),
                'tracks': participant.trackPublications.values
                    .map((publication) => {
                          ...trackJson(publication),
                          'subscribed': publication.subscribed,
                          'inbound': inbound[publication.sid],
                        })
                    .toList(),
              })
          .toList(),
      'data': data,
    };
  }

  // What WebRTC sends of the local camera, and receives and decodes of each
  // remote track
  Future<void> collectStats() async {
    if (collecting) {
      return;
    }
    collecting = true;
    try {
      final cameras = room.localParticipant?.videoTrackPublications ?? <LocalTrackPublication<LocalVideoTrack>>[];
      for (final publication in cameras) {
        final track = publication.track;
        if (track != null) {
          outbound[publication.sid] = await outboundLayers(track);
        }
      }
      for (final participant in room.remoteParticipants.values) {
        for (final publication in participant.trackPublications.values) {
          final track = publication.track;
          if (track != null) {
            inbound[publication.sid] = await inboundStats(track);
          }
        }
      }
    } catch (e) {
      debugPrint('Could not read the WebRTC stats: $e');
    } finally {
      collecting = false;
    }
  }

  // What the encoder sends of the local video track (its outbound-rtp), as the
  // "layers" of the track in the status: one per simulcast layer, sorted by rid
  // ("f", "h", "q"), with the names the native app gives them
  static Future<List<Map<String, Object?>>> outboundLayers(LocalVideoTrack track) async {
    final sender = track.sender;
    if (sender == null) {
      return [];
    }
    final reports = await sender.getStats();
    final codecs = <String, Object?>{
      for (final report in reports)
        if (report.type == 'codec') report.id: report.values['mimeType'],
    };
    final layers = [
      for (final report in reports)
        if (report.type == 'outbound-rtp' && report.values['kind'] == 'video')
          {
            'rid': report.values['rid'],
            'active': report.values['active'],
            'codec': codecs[report.values['codecId']],
            'scalabilityMode': report.values['scalabilityMode'],
            'encoder': report.values['encoderImplementation'],
            'width': report.values['frameWidth'],
            'height': report.values['frameHeight'],
            'framesEncoded': report.values['framesEncoded'],
            'fps': report.values['framesPerSecond'],
            'limitation': report.values['qualityLimitationReason'],
          },
    ];
    layers.sort((a, b) => '${a['rid'] ?? ''}'.compareTo('${b['rid'] ?? ''}'));
    return layers;
  }

  static Future<Map<String, Object?>?> inboundStats(Track track) async {
    final receiver = track.receiver;
    if (receiver == null) {
      return null;
    }
    Map<dynamic, dynamic>? stats;
    final codecs = <String, Object?>{};
    for (final report in await receiver.getStats()) {
      if (report.type == 'inbound-rtp') {
        stats = report.values;
      } else if (report.type == 'codec') {
        codecs[report.id] = report.values['mimeType'];
      }
    }
    if (stats == null) {
      return null;
    }
    return {
      'codec': codecs[stats['codecId']],
      for (final field in track.kind == TrackType.VIDEO ? videoStats : audioStats) field: stats[field],
    };
  }

  Future<void> connect() async {
    FocusManager.instance.primaryFocus?.unfocus();
    error = null;
    debugPrint('Connecting to ${url.text.trim()} with a token of ${token.text.trim().length} characters');
    try {
      await room.connect(url.text.trim(), token.text.trim());
      await room.localParticipant!.setCameraEnabled(camera);
      await room.localParticipant!.setMicrophoneEnabled(microphone);
    } catch (e) {
      debugPrint('Could not connect: $e');
      error = e.toString();
    }
  }

  // Mutes or unmutes the camera or the microphone, if connected
  Future<void> setEnabled(String name, bool enabled) async {
    setState(() => name == 'camera' ? camera = enabled : microphone = enabled);
    final local = room.localParticipant;
    if (room.connectionState != ConnectionState.connected || local == null) {
      return;
    }
    try {
      if (name == 'camera') {
        await local.setCameraEnabled(enabled);
      } else {
        await local.setMicrophoneEnabled(enabled);
      }
    } catch (e) {
      debugPrint('Could not turn the $name ${enabled ? 'on' : 'off'}: $e');
      error = e.toString();
    }
  }

  Future<void> sendData() async {
    try {
      await room.localParticipant?.publishData(utf8.encode('Hello from Flutter'), reliable: true, topic: topic);
    } catch (e) {
      debugPrint('Could not send data: $e');
      error = e.toString();
    }
  }

  // A node of its own for Appium, with the identifier as its resource-id
  static Widget identified(String identifier, Widget child) =>
      Semantics(identifier: identifier, container: true, child: child);

  @override
  Widget build(BuildContext context) {
    // The local camera and every remote video subscribed to
    List<VideoTrack> videosOf(Iterable<Participant> participants) => [
          for (final participant in participants)
            for (final publication in participant.videoTrackPublications)
              if (publication.track != null && !publication.muted) publication.track as VideoTrack,
        ];
    final localVideos = videosOf([?room.localParticipant]);
    final remoteVideos = videosOf(room.remoteParticipants.values);
    // The remote videos are 16:9, 90 or 180 dp high, as in the native app: of a
    // 1080p simulcast video, adaptive stream receives the 360p layer in the small
    // view and the 1080p one in the large view
    Widget videoView(VideoTrack video, double width, double height) => Container(
          key: ValueKey(video.sid),
          width: width,
          height: height,
          margin: const EdgeInsets.all(2),
          color: Colors.black,
          child: VideoTrackRenderer(video),
        );
    return Scaffold(
      backgroundColor: Colors.white,
      body: SafeArea(
        child: Padding(
          padding: const EdgeInsets.all(8),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              identified('url', TextField(controller: url, autocorrect: false,
                  decoration: const InputDecoration(hintText: 'LiveKit URL'))),
              identified('token', TextField(controller: token, autocorrect: false,
                  decoration: const InputDecoration(hintText: 'Token'))),
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceAround,
                children: [
                  identified('connect', ElevatedButton(onPressed: connect, child: const Text('Connect'))),
                  identified('disconnect', ElevatedButton(onPressed: room.disconnect, child: const Text('Disconnect'))),
                  identified('send_data', ElevatedButton(onPressed: sendData, child: const Text('Send data'))),
                ],
              ),
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceAround,
                children: [
                  const Text('Camera'),
                  identified('camera', Switch(value: camera, onChanged: (enabled) => setEnabled('camera', enabled))),
                  const Text('Microphone'),
                  identified('microphone',
                      Switch(value: microphone, onChanged: (enabled) => setEnabled('microphone', enabled))),
                ],
              ),
              // The size of the remote videos, and whether they are on screen at all, which
              // adaptive stream follows: a removed view stops receiving its video
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceAround,
                children: [
                  const Text('Large videos'),
                  identified('large_videos',
                      Switch(value: largeVideos, onChanged: (large) => setState(() => largeVideos = large))),
                  const Text('Show videos'),
                  identified('show_videos',
                      Switch(value: showVideos, onChanged: (show) => setState(() => showVideos = show))),
                ],
              ),
              Wrap(
                children: [
                  for (final video in localVideos) videoView(video, 160, 120),
                  if (showVideos)
                    for (final video in remoteVideos)
                      largeVideos ? videoView(video, 320, 180) : videoView(video, 160, 90),
                ],
              ),
              Expanded(child: identified('status', Text(status, style: const TextStyle(fontSize: 8)))),
            ],
          ),
        ),
      ),
    );
  }
}
