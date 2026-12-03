/**
 * Joins a LiveKit Room with the URL and token typed in, publishes camera and
 * microphone, and shows every remote video. The e2e test (OpenViduAndroidE2eTest)
 * drives it through Appium by the testID of its views, which Android exposes as
 * their resource-id, and reads, as JSON in the "status" view, its state, its
 * tracks, those of each remote participant with what WebRTC receives and decodes
 * of each, and the data messages it received:
 *
 * {"sdk":"react-native", "state":"CONNECTED", "identity":"...", "error":null,
 *  "local":[{"sid":"TR_...", "kind":"video", "source":"CAMERA", "muted":false}, ...],
 *  "remote":[{"identity":"...", "tracks":[{"sid":"TR_...", "kind":"video", "source":"CAMERA",
 *    "muted":false, "subscribed":true, "inbound":{"packetsReceived":..., "framesDecoded":...,
 *    "frameWidth":..., "frameHeight":..., "codec":"video/VP8", ...}}, ...]}],
 *  "data":[{"from":"...", "topic":"...", "text":"..."}]}
 */
import { useCallback, useEffect, useState } from 'react';
import {
  Button,
  Keyboard,
  StatusBar,
  StyleSheet,
  Switch,
  Text,
  TextInput,
  View,
} from 'react-native';
import { AudioSession, VideoTrack } from '@livekit/react-native';
import { Room, RoomEvent, Track } from 'livekit-client';

const TOPIC = 'openvidu-e2e';

// The WebRTC stats of what a remote track receives (its inbound-rtp), as the
// "inbound" of the track in the status
const VIDEO_STATS = ['packetsReceived', 'bytesReceived', 'framesReceived', 'framesDecoded', 'framesDropped',
  'frameWidth', 'frameHeight', 'decoderImplementation'];
const AUDIO_STATS = ['packetsReceived', 'bytesReceived', 'totalSamplesReceived', 'totalSamplesDuration',
  'totalAudioEnergy', 'audioLevel', 'concealedSamples'];

async function inboundStats(track) {
  const report = await track.getRTCStatsReport();
  if (!report) {
    return null;
  }
  let inbound = null;
  const codecs = {};
  report.forEach(stats => {
    if (stats.type === 'inbound-rtp') {
      inbound = stats;
    } else if (stats.type === 'codec') {
      codecs[stats.id] = stats.mimeType;
    }
  });
  if (!inbound) {
    return null;
  }
  const result = { codec: codecs[inbound.codecId] ?? null };
  for (const field of track.kind === Track.Kind.Video ? VIDEO_STATS : AUDIO_STATS) {
    result[field] = inbound[field] ?? null;
  }
  return result;
}

function trackJson(publication) {
  return {
    sid: publication.trackSid,
    kind: publication.kind,
    source: publication.source.toUpperCase(),
    muted: publication.isMuted,
  };
}

export default function App() {
  const [room] = useState(() => new Room());
  const [url, setUrl] = useState('');
  const [token, setToken] = useState('');
  const [camera, setCamera] = useState(true);
  const [microphone, setMicrophone] = useState(true);
  const [videos, setVideos] = useState([]);
  const [status, setStatus] = useState('');
  // What the status shows besides the Room: not state, as the timers write them
  const [received] = useState(() => ({ data: [], inbound: new Map(), error: null }));

  useEffect(() => {
    const onData = (payload, participant, kind, topic) => {
      received.data.push({
        from: participant?.identity ?? null,
        topic: topic ?? null,
        text: new TextDecoder().decode(payload),
      });
    };
    room.on(RoomEvent.DataReceived, onData);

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
        local: local.map(trackJson),
        remote: remote.map(participant => ({
          identity: participant.identity,
          tracks: [...participant.trackPublications.values()].map(publication => ({
            ...trackJson(publication),
            subscribed: publication.isSubscribed,
            inbound: received.inbound.get(publication.trackSid) ?? null,
          })),
        })),
        data: received.data,
      }));
      const shown = [];
      for (const participant of [room.localParticipant, ...remote]) {
        for (const publication of participant.videoTrackPublications.values()) {
          if (publication.track && !publication.isMuted) {
            shown.push({ participant, publication, source: publication.source });
          }
        }
      }
      setVideos(previous => previous.map(v => v.publication.trackSid).join() === shown.map(v => v.publication.trackSid).join()
        ? previous : shown);
    }, 500);

    // What WebRTC receives and decodes of each remote track
    let collecting = false;
    const statsTimer = setInterval(async () => {
      if (collecting) {
        return;
      }
      collecting = true;
      try {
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
    // Edge to edge: the window starts under the status bar
    <View style={[styles.container, { paddingTop: (StatusBar.currentHeight ?? 24) + 8 }]}>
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
      <View style={styles.videos}>
        {videos.map(video => (
          <VideoTrack key={video.publication.trackSid} trackRef={video} style={styles.video}
            objectFit="contain" />
        ))}
      </View>
      <Text testID="status" style={styles.status}>{status}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  container: { flex: 1, padding: 8, backgroundColor: 'white' },
  input: { borderWidth: 1, borderColor: '#999', marginBottom: 4, paddingVertical: 4, color: 'black' },
  row: { flexDirection: 'row', alignItems: 'center', justifyContent: 'space-around', marginVertical: 4 },
  videos: { flexDirection: 'row', flexWrap: 'wrap' },
  video: { width: 160, height: 120, margin: 2, backgroundColor: 'black' },
  status: { flex: 1, fontSize: 8, color: 'black' },
});
