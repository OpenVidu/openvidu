/**
 * Joins a LiveKit Room with the URL and token typed in, publishes camera and
 * microphone, and shows every remote video. The e2e tests (OpenViduAndroidE2eTest,
 * and OpenViduIOSE2eTest in the iOS Simulator) drive it through Appium by the
 * testID of its views, which Android exposes as their resource-id and iOS as their
 * accessibility identifier, and read, as JSON in the "status" view (its text, the
 * accessibility label on iOS), its state, its
 * connection quality, the events it counts, its tracks with what its encoder
 * sends of the camera, those of each remote participant with what WebRTC
 * receives and decodes of each, and the data messages it received:
 *
 * {"sdk":"react-native", "state":"CONNECTED", "identity":"...", "error":null, "connectionQuality":"EXCELLENT",
 *  "events":{"ConnectionQualityChanged":1, "Reconnecting":1, "Reconnected":1},
 *  "local":[{"sid":"TR_...", "kind":"video", "source":"CAMERA", "muted":false,
 *    "layers":[{"rid":"f", "active":true, "codec":"video/VP8", "width":1280, ...}, ...]}, ...],
 *  "remote":[{"identity":"...", "connectionQuality":"EXCELLENT", "tracks":[{"sid":"TR_...", "kind":"video",
 *    "source":"CAMERA", "muted":false, "subscribed":true, "inbound":{"packetsReceived":..., "framesDecoded":...,
 *    "frameWidth":..., "frameHeight":..., "codec":"video/VP8", ...}}, ...]}],
 *  "data":[{"from":"...", "topic":"...", "text":"..."}]}
 */
import { useCallback, useEffect, useState } from 'react';
import {
  Button,
  Keyboard,
  StyleSheet,
  Switch,
  Text,
  TextInput,
  View,
} from 'react-native';
import { SafeAreaProvider, useSafeAreaInsets } from 'react-native-safe-area-context';
import { AudioSession, VideoTrack } from '@livekit/react-native';
import { Room, RoomEvent, Track } from 'livekit-client';

const TOPIC = 'openvidu-e2e';

// The WebRTC stats of what a remote track receives (its inbound-rtp), as the
// "inbound" of the track in the status
const VIDEO_STATS = ['packetsReceived', 'bytesReceived', 'framesReceived', 'framesDecoded', 'framesDropped',
  'frameWidth', 'frameHeight', 'decoderImplementation'];
const AUDIO_STATS = ['packetsReceived', 'bytesReceived', 'totalSamplesReceived', 'totalSamplesDuration',
  'totalAudioEnergy', 'audioLevel', 'concealedSamples'];

// The codecs of a WebRTC stats report, by id
function codecsOf(report) {
  const codecs = {};
  report.forEach(stats => {
    if (stats.type === 'codec') {
      codecs[stats.id] = stats.mimeType;
    }
  });
  return codecs;
}

async function inboundStats(track) {
  const report = await track.getRTCStatsReport();
  if (!report) {
    return null;
  }
  let inbound = null;
  report.forEach(stats => {
    if (stats.type === 'inbound-rtp') {
      inbound = stats;
    }
  });
  if (!inbound) {
    return null;
  }
  const result = { codec: codecsOf(report)[inbound.codecId] ?? null };
  for (const field of track.kind === Track.Kind.Video ? VIDEO_STATS : AUDIO_STATS) {
    result[field] = inbound[field] ?? null;
  }
  return result;
}

// What the encoder sends of the local video track (its outbound-rtp), as the
// "layers" of the track in the status: one per simulcast layer, sorted by rid
// ("f", "h", "q"), with the names the native app gives them
async function outboundLayers(track) {
  const report = await track.getRTCStatsReport();
  if (!report) {
    return [];
  }
  const codecs = codecsOf(report);
  const layers = [];
  report.forEach(stats => {
    if (stats.type === 'outbound-rtp' && stats.kind === 'video') {
      layers.push({
        rid: stats.rid ?? null,
        active: stats.active ?? null,
        codec: codecs[stats.codecId] ?? null,
        scalabilityMode: stats.scalabilityMode ?? null,
        encoder: stats.encoderImplementation ?? null,
        width: stats.frameWidth ?? null,
        height: stats.frameHeight ?? null,
        framesEncoded: stats.framesEncoded ?? null,
        fps: stats.framesPerSecond ?? null,
        limitation: stats.qualityLimitationReason ?? null,
      });
    }
  });
  return layers.sort((a, b) => String(a.rid ?? '').localeCompare(String(b.rid ?? '')));
}

function trackJson(publication) {
  return {
    sid: publication.trackSid,
    kind: publication.kind,
    source: publication.source.toUpperCase(),
    muted: publication.isMuted,
  };
}

// The videos to show, as the trackRef of a VideoTrack: those of the participants
// that are not muted
function videosOf(participants) {
  const videos = [];
  for (const participant of participants) {
    for (const publication of participant.videoTrackPublications.values()) {
      if (publication.track && !publication.isMuted) {
        videos.push({ participant, publication, source: publication.source });
      }
    }
  }
  return videos;
}

function sameVideos(a, b) {
  return a.map(v => v.publication.trackSid).join() === b.map(v => v.publication.trackSid).join();
}

// Edge to edge: the window starts under the status bar and ends under the navigation
// bar, whose sizes Android gives once the window is on screen, which may be after the
// JavaScript code starts. StatusBar.currentHeight, read once at that start, was then 0:
// the URL field stayed under the status bar, where Appium does not find it. As React
// Native's template does, SafeAreaProvider draws the app once it has the sizes of the
// bars, and again whenever they change. On iOS it gives the iPhone's safe area the
// same way: the status bar with the notch or the Dynamic Island, and the home indicator
export default function App() {
  return (
    <SafeAreaProvider>
      <RoomScreen />
    </SafeAreaProvider>
  );
}

function RoomScreen() {
  const insets = useSafeAreaInsets();
  // As LiveKit recommends for apps, and as the native app does: receive each video
  // at the size of its view, and publish only the camera layers someone receives.
  // The size of a view in physical pixels ('screen', the device's pixel ratio), as
  // the native SDK asks for it: the SDK's default would count 2 pixels per dp
  const [room] = useState(() => new Room({ adaptiveStream: { pixelDensity: 'screen' }, dynacast: true }));
  const [url, setUrl] = useState('');
  const [token, setToken] = useState('');
  const [camera, setCamera] = useState(true);
  const [microphone, setMicrophone] = useState(true);
  const [largeVideos, setLargeVideos] = useState(false);
  const [showVideos, setShowVideos] = useState(true);
  const [localVideos, setLocalVideos] = useState([]);
  const [remoteVideos, setRemoteVideos] = useState([]);
  const [status, setStatus] = useState('');
  // What the status shows besides the Room: not state, as the timers write them
  const [received] = useState(() => ({ data: [], events: {}, inbound: new Map(), outbound: new Map(), error: null }));

  useEffect(() => {
    const onData = (payload, participant, kind, topic) => {
      received.data.push({
        from: participant?.identity ?? null,
        topic: topic ?? null,
        text: new TextDecoder().decode(payload),
      });
    };
    // The events the test waits for, by the name the native app gives them: an
    // outage starts a resume (SignalReconnecting) or a full reconnection
    // (Reconnecting), and both end in Reconnected
    const counter = name => () => {
      received.events[name] = (received.events[name] ?? 0) + 1;
    };
    const counted = [
      [RoomEvent.ConnectionQualityChanged, counter('ConnectionQualityChanged')],
      [RoomEvent.SignalReconnecting, counter('Reconnecting')],
      [RoomEvent.Reconnecting, counter('Reconnecting')],
      [RoomEvent.Reconnected, counter('Reconnected')],
    ];
    room.on(RoomEvent.DataReceived, onData);
    counted.forEach(([event, listener]) => room.on(event, listener));

    // The status, and the videos to show: the local camera and every remote video
    // subscribed to
    const statusTimer = setInterval(() => {
      const local = [...room.localParticipant.trackPublications.values()];
      const remote = [...room.remoteParticipants.values()];
      setStatus(JSON.stringify({
        sdk: 'react-native',
        state: room.state.toUpperCase(),
        identity: room.localParticipant.identity || null,
        error: received.error,
        connectionQuality: room.localParticipant.connectionQuality.toUpperCase(),
        events: received.events,
        local: local.map(publication => publication.kind === Track.Kind.Video
          ? { ...trackJson(publication), layers: received.outbound.get(publication.trackSid) ?? [] }
          : trackJson(publication)),
        remote: remote.map(participant => ({
          identity: participant.identity,
          connectionQuality: participant.connectionQuality.toUpperCase(),
          tracks: [...participant.trackPublications.values()].map(publication => ({
            ...trackJson(publication),
            subscribed: publication.isSubscribed,
            inbound: received.inbound.get(publication.trackSid) ?? null,
          })),
        })),
        data: received.data,
      }));
      const localShown = videosOf([room.localParticipant]);
      const remoteShown = videosOf(remote);
      setLocalVideos(previous => sameVideos(previous, localShown) ? previous : localShown);
      setRemoteVideos(previous => sameVideos(previous, remoteShown) ? previous : remoteShown);
    }, 500);

    // What WebRTC sends of the local camera, and receives and decodes of each
    // remote track
    let collecting = false;
    const statsTimer = setInterval(async () => {
      if (collecting) {
        return;
      }
      collecting = true;
      try {
        for (const publication of room.localParticipant.videoTrackPublications.values()) {
          if (publication.track) {
            received.outbound.set(publication.trackSid, await outboundLayers(publication.track));
          }
        }
        for (const participant of room.remoteParticipants.values()) {
          for (const publication of participant.trackPublications.values()) {
            if (publication.track) {
              received.inbound.set(publication.trackSid, await inboundStats(publication.track));
            }
          }
        }
      } catch (e) {
        console.warn('Could not read the WebRTC stats', e);
      } finally {
        collecting = false;
      }
    }, 1000);

    return () => {
      clearInterval(statusTimer);
      clearInterval(statsTimer);
      room.off(RoomEvent.DataReceived, onData);
      counted.forEach(([event, listener]) => room.off(event, listener));
      room.disconnect();
    };
  }, [room, received]);

  const connect = useCallback(async () => {
    Keyboard.dismiss();
    received.error = null;
    try {
      await AudioSession.startAudioSession();
      await room.connect(url.trim(), token.trim());
      await room.localParticipant.setCameraEnabled(camera);
      await room.localParticipant.setMicrophoneEnabled(microphone);
    } catch (e) {
      console.warn('Could not connect', e);
      received.error = String(e);
    }
  }, [room, received, url, token, camera, microphone]);

  const disconnect = useCallback(async () => {
    await room.disconnect();
    await AudioSession.stopAudioSession();
  }, [room]);

  // Mutes or unmutes the camera or the microphone, if connected
  const setEnabled = useCallback(async (name, enabled) => {
    (name === 'camera' ? setCamera : setMicrophone)(enabled);
    if (room.state !== 'connected') {
      return;
    }
    try {
      if (name === 'camera') {
        await room.localParticipant.setCameraEnabled(enabled);
      } else {
        await room.localParticipant.setMicrophoneEnabled(enabled);
      }
    } catch (e) {
      console.warn('Could not turn the ' + name + (enabled ? ' on' : ' off'), e);
      received.error = String(e);
    }
  }, [room, received]);

  const sendData = useCallback(async () => {
    try {
      await room.localParticipant.publishData(new TextEncoder().encode('Hello from React Native'),
        { reliable: true, topic: TOPIC });
    } catch (e) {
      console.warn('Could not send data', e);
      received.error = String(e);
    }
  }, [room, received]);

  return (
    // Out from under the bars, as fitsSystemWindows keeps the native app's views
    <View style={[styles.container, {
      paddingTop: insets.top + 8, paddingBottom: insets.bottom + 8,
      paddingLeft: insets.left + 8, paddingRight: insets.right + 8,
    }]}>
      <TextInput testID="url" style={styles.input} placeholder="LiveKit URL" value={url}
        onChangeText={setUrl} autoCapitalize="none" autoCorrect={false} />
      <TextInput testID="token" style={styles.input} placeholder="Token" value={token}
        onChangeText={setToken} autoCapitalize="none" autoCorrect={false} />
      <View style={styles.row}>
        <Button testID="connect" title="Connect" onPress={connect} />
        <Button testID="disconnect" title="Disconnect" onPress={disconnect} />
        <Button testID="send_data" title="Send data" onPress={sendData} />
      </View>
      <View style={styles.row}>
        <Text>Camera</Text>
        <Switch testID="camera" value={camera} onValueChange={enabled => setEnabled('camera', enabled)} />
        <Text>Microphone</Text>
        <Switch testID="microphone" value={microphone}
          onValueChange={enabled => setEnabled('microphone', enabled)} />
      </View>
      {/* The size of the remote videos, and whether they are on screen at all, which
          adaptive stream follows: a removed view stops receiving its video */}
      <View style={styles.row}>
        <Text>Large videos</Text>
        <Switch testID="large_videos" value={largeVideos} onValueChange={setLargeVideos} />
        <Text>Show videos</Text>
        <Switch testID="show_videos" value={showVideos} onValueChange={setShowVideos} />
      </View>
      <View style={styles.videos}>
        {localVideos.map(video => (
          <VideoTrack key={video.publication.trackSid} trackRef={video} style={styles.localVideo}
            objectFit="contain" />
        ))}
        {showVideos && remoteVideos.map(video => (
          <VideoTrack key={video.publication.trackSid} trackRef={video}
            style={largeVideos ? styles.largeVideo : styles.smallVideo} objectFit="contain" />
        ))}
      </View>
      <Text testID="status" style={styles.status}>{status}</Text>
    </View>
  );
}

// The remote videos are 16:9, 90 or 180 dp high, as in the native app: of a
// 1080p simulcast video, adaptive stream receives the 360p layer in the small
// view and the 1080p one in the large view
const styles = StyleSheet.create({
  container: { flex: 1, backgroundColor: 'white' },
  input: { borderWidth: 1, borderColor: '#999', marginBottom: 4, paddingVertical: 4, color: 'black' },
  row: { flexDirection: 'row', alignItems: 'center', justifyContent: 'space-around', marginVertical: 4 },
  videos: { flexDirection: 'row', flexWrap: 'wrap' },
  localVideo: { width: 160, height: 120, margin: 2, backgroundColor: 'black' },
  smallVideo: { width: 160, height: 90, margin: 2, backgroundColor: 'black' },
  largeVideo: { width: 320, height: 180, margin: 2, backgroundColor: 'black' },
  status: { flex: 1, fontSize: 8, color: 'black' },
});
