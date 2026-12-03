/// Joins a LiveKit Room with the URL and token typed in, publishes camera and
/// microphone, and shows every remote video. The e2e test (OpenViduAndroidE2eTest)
/// drives it through Appium by the semantics identifier of its widgets, which
/// Android exposes as their resource-id, and reads, as JSON in the "status"
/// widget, its state, its tracks, those of each remote participant with what
/// WebRTC receives and decodes of each, and the data messages it received:
///
/// {"sdk":"flutter", "state":"CONNECTED", "identity":"...", "error":null,
///  "local":[{"sid":"TR_...", "kind":"video", "source":"CAMERA", "muted":false}, ...],
///  "remote":[{"identity":"...", "tracks":[{"sid":"TR_...", "kind":"video", "source":"CAMERA",
///    "muted":false, "subscribed":true, "inbound":{"packetsReceived":..., "framesDecoded":...,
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
  runApp(const MaterialApp(home: E2eApp()));
}

class E2eApp extends StatefulWidget {
  const E2eApp({super.key});

  @override
  State<E2eApp> createState() => _E2eAppState();
}

class _E2eAppState extends State<E2eApp> {
  final room = Room();
  late final EventsListener<RoomEvent> listener;
  final url = TextEditingController();
  final token = TextEditingController();
  bool camera = true;
  bool microphone = true;
  String? error;
  final List<Map<String, Object?>> data = [];
  final Map<String, Map<String, Object?>?> inbound = {};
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
      'local': local == null ? [] : local.trackPublications.values.map(trackJson).toList(),
      'remote': room.remoteParticipants.values
          .map((participant) => {
                'identity': participant.identity,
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

  // What WebRTC receives and decodes of each remote track
  Future<void> collectStats() async {
    if (collecting) {
      return;
    }
    collecting = true;
    try {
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
    final videos = <VideoTrack>[
      for (final participant in <Participant>[?room.localParticipant, ...room.remoteParticipants.values])
        for (final publication in participant.videoTrackPublications)
          if (publication.track != null && !publication.muted) publication.track as VideoTrack,
    ];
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
              Wrap(
                children: [
                  for (final video in videos)
                    Container(
                      key: ValueKey(video.sid),
                      width: 160,
                      height: 120,
                      margin: const EdgeInsets.all(2),
                      color: Colors.black,
                      child: VideoTrackRenderer(video),
                    ),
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
