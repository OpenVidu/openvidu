package io.openvidu.test.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.DoubleSummaryStatistics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.Keys;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.interactions.Actions;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.livekit.server.AccessToken;
import io.livekit.server.RoomAdmin;
import io.livekit.server.RoomCreate;
import io.livekit.server.RoomList;
import io.livekit.server.RoomName;
import io.livekit.server.RoomRecord;
import io.minio.DownloadObjectArgs;
import io.minio.MinioClient;
import io.openvidu.test.browsers.utils.BrowserNames;
import io.openvidu.test.browsers.utils.Ffmpeg;
import livekit.LivekitModels.ParticipantInfo;
import livekit.LivekitModels.TrackInfo;
import livekit.LivekitModels.TrackSource;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * E2E tests of the egress features that only openvidu/egress-pro has, so every
 * test here needs it (openvidu/egress fails them all): Participant Passthrough
 * Egress and AV1 Track Egress. The other egress tests, which Community's
 * openvidu/egress passes, stay in {@link OpenViduTestAppE2eTest}.
 *
 * Participant Passthrough Egress is the egress that records the tracks of a
 * participant, as they are published, without transcoding, into Matroska/WebM
 * files that share one timeline and never hold more than one track of a kind:
 * the camera file (camera and microphone), the screen file (screen share and
 * its audio) and a file for every other track (OpenVidu egress fork: the
 * PASSTHROUGH preset extended from one track to the participant). It is
 * requested with StartEgress, preset PASSTHROUGH and a MediaSource whose
 * participant_video and only audio route name the same participant, or with
 * the deprecated StartParticipantEgress and preset PASSTHROUGH, which Auto
 * Egress sends. Any other MediaSource with preset PASSTHROUGH and more than one
 * track records the tracks it chooses. Video VP8, VP9 and AV1 (SVC included)
 * and H.264, audio Opus.
 *
 * Publishers are openvidu-testapp instances whose camera, screen and microphone
 * are replaced (src/test/resources/participant-passthrough-sync-media.js) by
 * canvases (camera 640x480, screen 800x600) that flash white and a tone that
 * beeps during the first 100 ms of every second of one clock, the page clock.
 * The canvases also show a bar that crosses them once every 2 s of that clock,
 * so every video frame tells the page time it shows, to a few ms. Every
 * recording is downloaded and checked with ffprobe and ffmpeg: its container
 * and tracks, that it decodes without errors, that its audio is continuous,
 * that its timestamps are the original ones (every frame keeps the place the
 * bar gives it, and every beep lands on the same fraction of a second, across
 * mutes and republished tracks) and that every beep sounds when the video shows
 * a whole second (A/V sync), whenever each track was published.
 *
 * AV1 Track Egress writes an AV1 track to WebM without transcoding:
 * av1TrackEgressTest runs the AV1 cases of the Track Egress matrix, which
 * {@link OpenViduTestAppE2eTest} runs for the other codecs.
 *
 * Needs the Compose deployment (egress + MinIO) running openvidu/egress-pro,
 * which exits at startup without a valid OpenVidu PRO license (the CI workflow
 * "OpenVidu Pro E2E Egress Pro tests" sets both up). ffmpeg and ffprobe run in
 * the Docker image of {@link Ffmpeg}, never the host's.
 *
 * @author Pablo Fuente (pablofuenteperez@gmail.com)
 */
@Tag("e2e")
@DisplayName("E2E tests for OpenVidu TestApp: egress-pro")
@ExtendWith(SpringExtension.class)
public class OpenViduTestAppE2eEgressProTest extends AbstractOpenViduTestappE2eTest {

	private static final String EGRESS_CONTAINER = "egress";
	private static final String EGRESS_TMP_DIR = "/home/egress/tmp";
	private static final String MINIO_BUCKET = "openvidu-appdata";
	private static final MediaType JSON = MediaType.parse("application/json");

	// Sizes of the synthetic camera and screen
	private static final int CAMERA_WIDTH = 640;
	private static final int CAMERA_HEIGHT = 480;
	private static final int SCREEN_WIDTH = 800;
	private static final int SCREEN_HEIGHT = 600;

	// A/V sync tolerance, for every beep: how far from a whole second the page time
	// that the video shows at the beep's instant is (the bar gives it to a few ms).
	// The Opus encoder delays the beep by its look-ahead, and the sync engine moves
	// each track while it settles
	private static final double AV_SYNC_TOLERANCE_MS = 100;
	// A flash and a beep further apart than this are not each other's pair
	private static final double MARKER_PAIR_WINDOW = 0.4;
	// Timestamps are the original ones when every beep lands on the same fraction
	// of a second as the others, within this tolerance. In Firefox the synthetic
	// source itself wanders: over a long recording the beeps move up to 40 ms in the
	// audio, whose timestamps are evenly spaced (the browser's audio clocks against
	// the page clock); the errors this check is for are 100 ms and more (a track
	// placed off, frames moved or dropped)
	private static final double AUDIO_PHASE_TOLERANCE_MS = 60;
	// And when every video frame keeps the place the bar gives it on the page clock
	// (file time - page time), within this tolerance of the track's median. The bar
	// is read to a few ms; what moves a track is the egress's sync engine: it slews a
	// track at 5 ms/s while it settles (by 40 ms in a minute on pion), and with
	// mediasoup it shifts the video by up to 82 ms around an unmute (it rejects the
	// sender reports that follow as outliers, then rebuilds its estimate). The
	// errors this check is for are 100 ms and more
	private static final double VIDEO_PLACEMENT_TOLERANCE_MS = 90;
	// The bar crosses the canvas once every BAR_PERIOD_MS of the page clock (a
	// multiple of 1000: it tells whole seconds too). A frame drawn late by the page
	// shows older content: a frame's placement is the lowest in the BAR_WINDOW_S
	// around it, which a track misplaced or frames moved for longer still show
	private static final double BAR_PERIOD_MS = 2000;
	private static final double BAR_WINDOW_S = 0.5;
	// Width of the luma row the bar is read from, whatever the frame size
	private static final int BAR_ROW_WIDTH = 640;
	// A pixel of the row this bright is flash white: nothing else on the canvas is
	private static final int FLASH_WHITE = 250;
	// Bright stretches of the row this many pixels apart or less are one stretch
	// of the bar: the encoder can leave a darker seam through it
	private static final int BAR_SEAM_PX = 2;
	// The bar, 80 pixels wide, leaves the canvas through its right edge in the
	// last 250 ms of its period on the 640-pixel camera (200 ms on the screen),
	// right before the flash that starts the next one: a frame of that time may
	// show nothing of it. A frame's page time, estimated from the closest frame
	// that shows the bar (in BAR_WINDOW_S), can be BAR_PAGE_TIME_ERROR_MS off
	private static final double BAR_EXIT_MS = 250;
	private static final double BAR_PAGE_TIME_ERROR_MS = 50;
	// A/V offset drift allowed between the start and the end of a long recording
	private static final double MAX_AV_DRIFT_MS = 40;
	// The SDK egress's sync engine places a track by its arrival time until it has
	// four sender reports for it (about 12 s with LiveKit's SFU, which sends one
	// every 3 s), and then slews it at 5 ms per second to where the reports put it
	// (video arrives some 60 ms after it is captured): the A/V offset of a
	// recording may move 50-75 ms during its first 25 s. The checks of the A/V
	// offset over time start after that
	private static final double SYNC_CONVERGENCE_S = 25;
	// Longest hole allowed in an audio track: it must be continuous (gaps are
	// filled with silence)
	private static final double MAX_AUDIO_GAP_MS = 60;
	// Smallest video frame side: the SFU flushes a closed down-track with 8x8
	// (VP8) or 2x2 (H264) black keyframes, which the recording must not contain
	private static final int MIN_VIDEO_SIDE = 16;
	// Network trouble (see networkTrouble) starts once the sync engine has settled
	// and the A/V offset was measured for a while, and lasts NETWORK_TROUBLE_S (an
	// outage, see SHORT_OUTAGE_S, with OUTAGE_RECOVERY_S after it). The
	// first estimate the sync engine makes of a track's clock (at 12 s) is often
	// thrown away at 27-33 s, which puts the track back on arrival times for 9 s and
	// moves it by up to 90 ms: the trouble starts after that. The recording must be
	// back to what it was before it once the network has been fine for
	// NETWORK_RECOVERY_S (the sync engine absorbs what the trouble moved at 5 ms/s:
	// seen, up to 17 s), and is checked for NETWORK_HEALED_S more
	private static final double NETWORK_TROUBLE_AT_S = SYNC_CONVERGENCE_S + 20;
	private static final int NETWORK_TROUBLE_S = 15;
	private static final int NETWORK_RECOVERY_S = 30;
	private static final int NETWORK_HEALED_S = 12;
	// How far the A/V offset may be, once healed, from the range it spanned before
	// the trouble. The sync engine moves a track by itself, network trouble or
	// not: whenever it rebuilds the estimate of a track, the track goes from where
	// the sender reports place it to its arrival times and back, and the A/V offset
	// steps by 50-60 ms (seen with LiveKit's SFU 30 s after an outage). A range, not
	// a value, since such a step may come before the trouble. And the median of the
	// healed offsets, not each: with mediasoup, whose sender reports carry whole
	// milliseconds, the sync engine keeps rebuilding its audio estimate and the
	// offset wobbles some 15 ms. A track the trouble left misplaced is off by far
	// more (4.6 s, before the sync engine was set to keep capture times)
	// Checked with mediasoup 3.32.0 (sender reports in microseconds since 3.27.0,
	// PR #1918): the rebuilds remain, every 10-30 s on the audio track (19
	// rebuilds and 111 rejected reports over the 4 outage/jitter/congestion tests,
	// against 24 and 144 with 3.26.0, and 8 and 55 with LiveKit's SFU, which
	// rebuilds every 30-40 s). The reports are not quantized any more, but
	// the capture instant the worker maps them to is the median of a 7-sample
	// window of the publisher's own sender reports (RemoteClockOffsetEstimator),
	// which steps by their arrival jitter every ~1 s, and the sync engine rejects
	// any report over 3 sigma (0.1 ms floor) off its fit. Not fixable by a
	// mediasoup release: it would take a smoother offset in the worker or a more
	// tolerant estimator in server-sdk-go. So the median stays.
	private static final double HEALED_AV_TOLERANCE_MS = 70;
	// Once healed, every A/V offset must also be within HEALED_AV_TOLERANCE_MS of
	// that range, and never past this. Not AV_SYNC_TOLERANCE_MS: the offset these
	// long recordings settle on once the sync engine places the tracks by their
	// sender reports changes from one recording to the next, trouble or not
	// (+79..+109 ms on pion in CI, 2026-11-02; +140..+155 ms in a local run on
	// pion, 2026-11-03, where the first 12 s had +7..+15 ms until the video's NTP
	// transition moved it by 145 ms), and on pion every rebuild of the audio
	// estimate, every 24 s, moves the audio by up to 70 ms more. A few ms of that
	// failed tests whose recordings had healed. This only stops a recording far off
	// whatever it was before: a track the trouble left misplaced is off its range
	// by much more (+241 ms after a long outage with mediasoup, 2026-10-29, against
	// +17..+42 before)
	private static final double HEALED_AV_MAX_MS = 250;
	// Packets lost from the SFU to the egress: usually more than NACKs recover, so
	// frames are lost for good
	private static final int EGRESS_PACKET_LOSS_PERCENT = 30;
	// A hole in the video longer than this is frames lost. The frames of the
	// synthetic camera come at most some 100 ms apart in these recordings; the
	// egress drops frames until a keyframe after a loss, for some 300 ms (103
	// frames in 12 losses with LiveKit's SFU in CI)
	private static final double EGRESS_LOSS_HOLE_S = 0.2;
	// Packets lost on the publisher's uplink: NACKs recover nearly all of them
	private static final int PUBLISHER_PACKET_LOSS_PERCENT = 20;
	// Uplink of a congested publisher: room for its low layer only (the synthetic
	// camera's top layer takes some 300 kbit/s)
	private static final String CONGESTED_RATE = "250kbit";
	// Jitter on the publisher's uplink: every packet delayed by
	// PUBLISHER_JITTER_DELAY_MS +- PUBLISHER_JITTER_MS, drawn for each packet, so
	// packets also arrive out of order
	private static final int PUBLISHER_JITTER_DELAY_MS = 100;
	private static final int PUBLISHER_JITTER_MS = 50;
	// Outages of the publisher's uplink (its media cut, its signaling up). A short
	// one only cuts the media; a long one outlasts the ICE timeouts, and ends as soon
	// as the client starts to reconnect (15 to 17 s), which restarts ICE and keeps
	// its session. LiveKit may give that restart 5 s to connect, over TCP only, and
	// then closes the participant, which ends its recording: that happened on pion
	// 20.6 s into an outage of a fixed length
	private static final int SHORT_OUTAGE_S = 6;
	private static final int LONG_OUTAGE_MAX_S = 45;
	// How long the video may take to show again once the network is back after an
	// outage: an ICE restart, then a keyframe
	private static final int OUTAGE_VIDEO_BACK_S = 8;
	// How long the network must have been fine after an outage before the
	// recording is checked as healed (NETWORK_RECOVERY_S for other trouble). If the
	// sync engine was rebuilding the estimate of a track when the outage began, the
	// track is on its arrival times when the client sends what it queued, which
	// places that burst late, and the error, up to 0.5 s with mediasoup, is then
	// absorbed at 5 ms/s
	// Checked with mediasoup 3.32.0: the sync engine still rebuilds an estimate
	// every 10-30 s on mediasoup (see HEALED_AV_TOLERANCE_MS), so an outage still
	// has a fair chance of starting during one and the wait stays. Could come down
	// to what LiveKit's SFU needs (a 205 ms correction, absorbed in 41 s) only once
	// the rebuilds are gone.
	private static final int OUTAGE_RECOVERY_S = 100;
	// After trouble on its uplink a browser sends its top layer again when the
	// bandwidth it estimates allows it, which the network being fine again does not
	// decide, and a recording can only have what the publisher sends: the top layer
	// must be back in the recording if the browser sent it for this long without a
	// pause while the network was fine (see TopLayerWatch). LiveKit's SFU forwards a
	// layer that stopped once it got 10 s of it without a pause and then a keyframe
	// (seen: 8 to 10 s after the browser sends it again)
	private static final int TOP_LAYER_FORWARDED_S = 25;
	// How much longer than planned a test waits for a browser that has not sent its
	// top layer for that long yet
	private static final int TOP_LAYER_EXTRA_WAIT_S = 30;
	// A poor uplink from the moment the participant joins, as a weak mobile
	// connection has: some loss, jitter and little bandwidth at once, for
	// BAD_NETWORK_S of the recording
	private static final String BAD_NETWORK = "delay 50ms 30ms loss random 5% rate 300kbit";
	private static final int BAD_NETWORK_S = 40;
	// The SFU's media ports, UDP and ICE-TCP: what impairing a publisher's uplink
	// impairs (its signaling stays up)
	private static final String SFU_MEDIA_PORTS = NetworkConditioner.SFU_RTC_PORT_RANGE + ","
			+ NetworkConditioner.SFU_ICE_TCP_PORT;

	// The testapp components of the local tracks, by source
	private static final String CAMERA = "app-video-track:has(video.local[id*='--camera--'])";
	private static final String MICROPHONE = "app-audio-track:has(audio.local[id*='--microphone--'])";
	private static final String SCREEN = "app-video-track:has(video.local[id*='--screen_share--'])";

	private static String syncMediaScript;
	private static MinioClient minio;

	@BeforeAll()
	protected static void setupAll() throws Exception {
		pullFfmpegImage();
		loadEnvironmentVariables();
		setUpLiveKitClient();
		syncMediaScript = Files.readString(Paths.get("src/test/resources/participant-passthrough-sync-media.js"));
		minio = MinioClient.builder().endpoint("localhost", 9000, false).credentials("minioadmin", "minioadmin")
				.build();
		prePullRemoteBrowserImages(BrowserNames.CHROME, BrowserNames.FIREFOX);
	}

	@BeforeEach()
	protected void setupEach() {
		this.stopAllActiveEgresses();
		this.closeAllRooms(LK);
	}

	@AfterEach()
	protected void finishEach() {
		// no network impairment outlives a test, even one that failed while setting it up
		NetworkConditioner.clear();
		this.stopAllActiveEgresses();
		this.closeAllRooms(LK);
	}

	// ------------------------------------------------------------------------
	// Video codecs, audio and video published from the start
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("VP8 audio and video from the start")
	void vp8AudioAndVideoTest() throws Exception {
		log.info("Participant Passthrough: VP8 audio and video from the start");
		audioAndVideoFromTheStart("chrome", "vp8", true, "mkv");
	}

	@Test
	@DisplayName("VP9 audio and video from the start")
	void vp9AudioAndVideoTest() throws Exception {
		log.info("Participant Passthrough: VP9 audio and video from the start");
		audioAndVideoFromTheStart("chrome", "vp9", true, "mkv");
	}

	@Test
	@DisplayName("H264 audio and video from the start")
	void h264AudioAndVideoTest() throws Exception {
		log.info("Participant Passthrough: H264 audio and video from the start");
		audioAndVideoFromTheStart("chrome", "h264", true, "mkv");
	}

	@Test
	@DisplayName("VP8 without simulcast")
	void vp8WithoutSimulcastTest() throws Exception {
		log.info("Participant Passthrough: VP8 without simulcast");
		Recording recording = audioAndVideoFromTheStart("chrome", "vp8", false, "mkv");
		// a single layer: the captured size from the first frame
		recording.video(0).assertConstantSize(CAMERA_WIDTH, CAMERA_HEIGHT);
	}

	@Test
	@DisplayName("H264 without simulcast")
	void h264WithoutSimulcastTest() throws Exception {
		log.info("Participant Passthrough: H264 without simulcast");
		Recording recording = audioAndVideoFromTheStart("chrome", "h264", false, "mkv");
		recording.video(0).assertConstantSize(CAMERA_WIDTH, CAMERA_HEIGHT);
	}

	@Test
	@DisplayName("Firefox VP8 audio and video from the start")
	void firefoxVp8AudioAndVideoTest() throws Exception {
		log.info("Participant Passthrough: Firefox VP8 audio and video from the start");
		audioAndVideoFromTheStart("firefox", "vp8", true, "mkv");
	}

	@Test
	@DisplayName("Firefox H264 audio and video from the start")
	@Disabled // Firefox forces VP8 in linux/android when publishing even with Pion: the H264
				// camera track never gets media (see
				// OpenViduTestAppE2eTest.firefoxForceH264Test)
	void firefoxH264AudioAndVideoTest() throws Exception {
		log.info("Participant Passthrough: Firefox H264 audio and video from the start");
		audioAndVideoFromTheStart("firefox", "h264", true, "mkv");
	}

	@Test
	@DisplayName("WebM file with VP8")
	void webmVp8Test() throws Exception {
		log.info("Participant Passthrough: WebM file with VP8");
		audioAndVideoFromTheStart("chrome", "vp8", true, "webm");
	}

	@Test
	@DisplayName("WebM file with VP9")
	void webmVp9Test() throws Exception {
		log.info("Participant Passthrough: WebM file with VP9");
		audioAndVideoFromTheStart("chrome", "vp9", true, "webm");
	}

	@Test
	@DisplayName("AV1 audio and video from the start")
	void av1AudioAndVideoTest() throws Exception {
		log.info("Participant Passthrough: AV1 audio and video from the start");
		// SVC (L3T3_KEY, livekit-client's default for AV1): the egress may start on a
		// low layer and moves up, as with simulcast
		audioAndVideoFromTheStart("chrome", "av1", true, "mkv");
	}

	@Test
	@DisplayName("AV1 without SVC")
	void av1WithoutSvcTest() throws Exception {
		log.info("Participant Passthrough: AV1 without SVC");
		Recording recording = audioAndVideoFromTheStart("chrome", "av1", false, "mkv");
		recording.video(0).assertConstantSize(CAMERA_WIDTH, CAMERA_HEIGHT);
	}

	@Test
	@DisplayName("WebM file with AV1")
	void webmAv1Test() throws Exception {
		log.info("Participant Passthrough: WebM file with AV1");
		audioAndVideoFromTheStart("chrome", "av1", true, "webm");
	}

	// ------------------------------------------------------------------------
	// A single track
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Audio only")
	void audioOnlyTest() throws Exception {
		log.info("Participant Passthrough: audio only");
		String room = uniqueRoom("audio-only");
		joinPublisher("chrome", room, "alice", "vp8", true, true, false);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus");
		recording.assertHealthy();
		recording.audio(0).assertMarkers(8);
		Assertions.assertTrue(recording.duration > 8, "Recording too short: " + recording.duration + " s");
	}

	@Test
	@DisplayName("Video only")
	void videoOnlyTest() throws Exception {
		log.info("Participant Passthrough: video only");
		String room = uniqueRoom("video-only");
		joinPublisher("chrome", room, "alice", "vp8", true, false, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("video:vp8");
		recording.assertHealthy();
		recording.video(0).assertMarkers(8);
		recording.video(0).assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		Assertions.assertTrue(recording.duration > 8, "Recording too short: " + recording.duration + " s");
	}

	// ------------------------------------------------------------------------
	// Tracks published after the recording started
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Audio first, VP8 video added later")
	void audioFirstThenVp8VideoTest() throws Exception {
		log.info("Participant Passthrough: audio first, VP8 video added later");
		audioFirstThenVideo("vp8");
	}

	@Test
	@DisplayName("Audio first, VP9 video added later")
	void audioFirstThenVp9VideoTest() throws Exception {
		log.info("Participant Passthrough: audio first, VP9 video added later");
		audioFirstThenVideo("vp9");
	}

	@Test
	@DisplayName("Audio first, H264 video added later")
	void audioFirstThenH264VideoTest() throws Exception {
		log.info("Participant Passthrough: audio first, H264 video added later");
		audioFirstThenVideo("h264");
	}

	@Test
	@DisplayName("Audio first, AV1 video added later")
	void audioFirstThenAv1VideoTest() throws Exception {
		log.info("Participant Passthrough: audio first, AV1 video added later");
		audioFirstThenVideo("av1");
	}

	@Test
	@DisplayName("Video first, audio added later")
	void videoFirstThenAudioTest() throws Exception {
		log.info("Participant Passthrough: video first, audio added later");
		String room = uniqueRoom("video-first");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, false, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		long active = System.currentTimeMillis();
		Thread.sleep(4000);
		alice.addAudio();
		double audioPublished = secondsSince(active);
		Thread.sleep(8000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertAvSync(5);
		assertStartsAfter(recording.audio(0), recording.video(0), audioPublished);
	}

	@Test
	@DisplayName("No tracks when started, audio and video added later")
	void noTracksWhenStartedTest() throws Exception {
		log.info("Participant Passthrough: no tracks when started, audio and video added later");
		String room = uniqueRoom("no-tracks");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, false, false);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		Thread.sleep(3000);
		alice.addAudio();
		long audioPublished = System.currentTimeMillis();
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.addVideo();
		double videoPublished = secondsSince(audioPublished);
		Thread.sleep(7000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertAvSync(5);
		assertStartsAfter(recording.video(0), recording.audio(0), videoPublished);
	}

	@Test
	@DisplayName("Participant joins after the recording started")
	void participantJoinsAfterStartTest() throws Exception {
		log.info("Participant Passthrough: participant joins after the recording started");
		String room = uniqueRoom("join-later");
		JsonObject createRoom = new JsonObject();
		createRoom.addProperty("name", room);
		twirp("RoomService", "CreateRoom", createRoom);

		// the egress waits for the participant to join
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		Thread.sleep(3000);
		joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 30);
		Thread.sleep(8000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(5);
	}

	// ------------------------------------------------------------------------
	// Muted tracks
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Mute and unmute video")
	void muteUnmuteVideoTest() throws Exception {
		log.info("Participant Passthrough: mute and unmute video");
		String room = uniqueRoom("mute-video");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.muteVideo();
		Thread.sleep(4000);
		alice.unmuteVideo();
		Thread.sleep(6000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.video(0).assertOneGap(3, 7);
		recording.assertAvSync(6);
		// the beeps go on while the video is muted
		recording.assertUnpairedBeeps(2, 7);
	}

	@Test
	@DisplayName("Mute and unmute audio")
	void muteUnmuteAudioTest() throws Exception {
		log.info("Participant Passthrough: mute and unmute audio");
		String room = uniqueRoom("mute-audio");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.muteAudio();
		Thread.sleep(4000);
		alice.unmuteAudio();
		Thread.sleep(6000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		// the muted audio is silence: still continuous
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.video(0).assertNoGaps();
		recording.assertAvSync(6);
		// no beeps while muted
		recording.assertUnpairedFlashes(2, 6);
	}

	@Test
	@DisplayName("Mute and unmute audio and video")
	void muteUnmuteAudioAndVideoTest() throws Exception {
		log.info("Participant Passthrough: mute and unmute audio and video");
		String room = uniqueRoom("mute-both");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.muteAudio();
		alice.muteVideo();
		// nothing reaches the egress for a while: the audio is filled with silence
		// when it comes back
		Thread.sleep(4000);
		alice.unmuteVideo();
		alice.unmuteAudio();
		Thread.sleep(6000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.video(0).assertOneGap(3, 7);
		recording.assertAvSync(6);
		// the audio is muted before the video and unmuted after it, a browser click
		// apart: each transition can leave one flash without a beep
		recording.assertUnpairedFlashes(0, 2);
	}

	@Test
	@DisplayName("Mute VP8 video and audio at different times")
	void muteAtDifferentTimesVp8Test() throws Exception {
		log.info("Participant Passthrough: mute VP8 video and audio at different times");
		muteAtDifferentTimes("vp8");
	}

	@Test
	@DisplayName("Mute H264 video and audio at different times")
	void muteAtDifferentTimesH264Test() throws Exception {
		log.info("Participant Passthrough: mute H264 video and audio at different times");
		muteAtDifferentTimes("h264");
	}

	@Test
	@DisplayName("Audio and video muted when the recording starts")
	void mutedWhenRecordingStartsTest() throws Exception {
		log.info("Participant Passthrough: audio and video muted when the recording starts");
		String room = uniqueRoom("muted-at-start");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.muteAudio();
		alice.muteVideo();

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		Thread.sleep(4000);
		alice.unmuteAudio();
		long audioUnmuted = System.currentTimeMillis();
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(4000);
		alice.unmuteVideo();
		double videoUnmuted = secondsSince(audioUnmuted);
		Thread.sleep(7000);

		// each track starts when it is unmuted, and they are in sync from then on.
		// The audio track may start before, with the silence of the muted
		// microphone (LiveKit's SFU sends it, mediasoup sends nothing): its first
		// beep tells when it was unmuted
		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertAvSync(5);
		FileTrack audio = recording.audio(0);
		audio.assertMarkers(1);
		double videoStart = recording.video(0).firstPacketTime() - audio.markers.get(0);
		Assertions.assertTrue(videoStart > videoUnmuted - 2.5 && videoStart < videoUnmuted + 3.5,
				String.format(Locale.ROOT,
						"The video, unmuted %.1f s after the audio, must start about that much after the first beep:"
								+ " it starts %.3f s after",
						videoUnmuted, videoStart));
		recording.assertUnpairedFlashes(0, 1);
		recording.assertUnpairedBeeps(0, 1);
	}

	/**
	 * For 30 s the audio, the video or both are muted or unmuted at random, every
	 * 0.3 to 1 s; then both are unmuted. Whatever happened in between, the file
	 * decodes, its audio is continuous, and after the last unmute both tracks are
	 * in sync, back where they were before the first mute: each one on its original
	 * timeline, and the A/V offset the one they had before the mutes. The mutes
	 * start once the sync engine has settled (SYNC_CONVERGENCE_S), and "before the
	 * mutes" is the time between the two. The mutes are random: the seed is
	 * logged, and -DMUTE_SEED=seed repeats them.
	 */
	@Test
	@DisplayName("Mute and unmute audio and video many times")
	void muteUnmuteManyTimesTest() throws Exception {
		long seed = Long.getLong("MUTE_SEED", System.nanoTime());
		log.info("Participant Passthrough: mute and unmute audio and video many times (seed {})", seed);
		Random random = new Random(seed);
		String room = uniqueRoom("mute-many");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep((long) (SYNC_CONVERGENCE_S * 1000) + 6000);

		boolean audioMuted = false;
		boolean videoMuted = false;
		StringBuilder operations = new StringBuilder();
		long start = System.currentTimeMillis();
		long at = start;
		while (System.currentTimeMillis() - start < 30000) {
			long wait = at - System.currentTimeMillis();
			if (wait > 0) {
				Thread.sleep(wait);
			}
			long operationStart = System.currentTimeMillis();
			// the next one 0.3 to 1 s after this one starts, or as soon as it ends
			at = operationStart + 300 + random.nextInt(701);
			int tracks = random.nextInt(3); // 0: audio, 1: video, 2: both
			operations.append(String.format(Locale.ROOT, " %.1f:", secondsSince(start)));
			if (tracks != 1) {
				if (audioMuted) {
					alice.unmuteAudio();
				} else {
					alice.muteAudio();
				}
				audioMuted = !audioMuted;
				operations.append(audioMuted ? "A-" : "A+");
			}
			if (tracks != 0) {
				if (videoMuted) {
					alice.unmuteVideo();
				} else {
					alice.muteVideo();
				}
				videoMuted = !videoMuted;
				operations.append(videoMuted ? "V-" : "V+");
			}
			operations.append(String.format(Locale.ROOT, "(%.1f)", secondsSince(operationStart)));
		}
		if (audioMuted) {
			alice.unmuteAudio();
		}
		if (videoMuted) {
			alice.unmuteVideo();
		}
		log.info("{} mutes and {} unmutes in {} s (A audio, V video, - muted, + unmuted, (seconds it took)):{}",
				alice.mutes,
				alice.unmutes, String.format(Locale.ROOT, "%.1f", secondsSince(start)), operations);
		// the egress went through all of them
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 1);
		Thread.sleep(12000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertDecodesWithoutErrors();
		recording.assertAudioContinuous();
		recording.assertNoTinyVideoFrames();
		recording.assertStartTogether();
		FileTrack audio = recording.audio(0);
		FileTrack video = recording.video(0);

		// Both tracks are on until the first mute and from the last unmute, as the
		// file shows them: the holes of the video and the stretches without beeps.
		// The markers right after the last one may be cut short (a beep resumed
		// half-way through), so the time after it starts half a second later. The
		// time before the mutes starts once the sync engine has settled
		List<double[]> mutes = new ArrayList<>(video.gaps(0.25));
		mutes.addAll(audio.markerGaps(1.5));
		Assertions.assertFalse(mutes.isEmpty(), "The mutes must show in the file: " + recording.streams);
		double[] before = { SYNC_CONVERGENCE_S, mutes.stream().mapToDouble(m -> m[0]).min().getAsDouble() };
		double[] after = { mutes.stream().mapToDouble(m -> m[1]).max().getAsDouble() + 0.5,
				Math.min(audio.lastPacketTime(), video.lastPacketTime()) };
		assertLasts("The time after the last unmute", after, 7.5, 20);
		Assertions.assertTrue(video.lastPacketTime() > audio.lastPacketTime() - 1.5, String.format(Locale.ROOT,
				"Both tracks must reach the end: video until %.3f, audio until %.3f", video.lastPacketTime(),
				audio.lastPacketTime()));

		List<double[]> pairs = recording.avPairs();
		List<double[]> pairsBefore = pairsInside(pairs, before);
		List<double[]> pairsAfter = pairsInside(pairs, after);
		log.info("A/V offsets (audio - video, ms) before the mutes: {}; during them: {}; after them: {}",
				offsets(pairsBefore), offsets(pairsInside(pairs, new double[] { before[1], after[0] })),
				offsets(pairsAfter));

		// each track is back on its original timeline
		for (FileTrack track : List.of(audio, video)) {
			track.assertOriginalTimestamps(List.of(before, new double[] { after[0], Double.MAX_VALUE }));
		}

		// and they are in sync at the end, as they were before the mutes
		Assertions.assertTrue(pairsBefore.size() >= 3,
				"At least 3 A/V pairs expected before the mutes: " + offsets(pairsBefore));
		Assertions.assertTrue(pairsAfter.size() >= 7,
				"At least 7 A/V pairs expected after the last unmute: " + offsets(pairsAfter));
		double worst = pairsAfter.stream().mapToDouble(p -> Math.abs(p[1])).max().getAsDouble();
		Assertions.assertTrue(worst <= AV_SYNC_TOLERANCE_MS, String.format(Locale.ROOT,
				"Audio and video out of sync after the last unmute, worst offset %.0f ms (tolerance %.0f ms): %s",
				worst, AV_SYNC_TOLERANCE_MS, offsets(pairsAfter)));
		double offsetBefore = pairsBefore.stream().mapToDouble(p -> p[1]).average().getAsDouble();
		double offsetAtTheEnd = pairsAfter.subList(pairsAfter.size() - 5, pairsAfter.size()).stream()
				.mapToDouble(p -> p[1]).average().getAsDouble();
		Assertions.assertTrue(Math.abs(offsetAtTheEnd - offsetBefore) <= MAX_AV_DRIFT_MS, String.format(Locale.ROOT,
				"The A/V offset moves from %+.0f ms before the mutes to %+.0f ms at the end (at most %.0f ms allowed)",
				offsetBefore, offsetAtTheEnd, MAX_AV_DRIFT_MS));
	}

	// ------------------------------------------------------------------------
	// Unpublished tracks, and tracks published again
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Unpublish and publish again VP8 video")
	void unpublishRepublishVp8VideoTest() throws Exception {
		log.info("Participant Passthrough: unpublish and publish again VP8 video");
		unpublishRepublishVideo("vp8");
	}

	@Test
	@DisplayName("Unpublish and publish again H264 video")
	void unpublishRepublishH264VideoTest() throws Exception {
		log.info("Participant Passthrough: unpublish and publish again H264 video");
		unpublishRepublishVideo("h264");
	}

	@Test
	@DisplayName("Unpublish and publish again AV1 video")
	void unpublishRepublishAv1VideoTest() throws Exception {
		log.info("Participant Passthrough: unpublish and publish again AV1 video");
		unpublishRepublishVideo("av1");
	}

	@Test
	@DisplayName("Unpublish and publish again audio")
	void unpublishRepublishAudioTest() throws Exception {
		log.info("Participant Passthrough: unpublish and publish again audio");
		String room = uniqueRoom("republish-audio");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.unpublishAudio();
		Thread.sleep(4000);
		alice.addAudio();
		Thread.sleep(6000);

		// the new publication continues the audio track, silent in between
		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.video(0).assertNoGaps();
		recording.assertAvSync(6);
		recording.assertUnpairedFlashes(2, 7);
	}

	@Test
	@DisplayName("Unpublish video until the end")
	void unpublishVideoUntilTheEndTest() throws Exception {
		log.info("Participant Passthrough: unpublish video until the end");
		String room = uniqueRoom("unpublish-video");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(6000);
		alice.unpublishVideo();
		Thread.sleep(6000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		// no SFU blank frames at the end of the video track
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(3);
		double videoEnd = recording.video(0).lastPacketTime();
		double audioEnd = recording.audio(0).lastPacketTime();
		Assertions.assertTrue(audioEnd - videoEnd > 4,
				"The video must end about 6 s before the audio: video until " + videoEnd + ", audio until " + audioEnd);
	}

	@Test
	@DisplayName("Unpublish audio until the end")
	void unpublishAudioUntilTheEndTest() throws Exception {
		log.info("Participant Passthrough: unpublish audio until the end");
		String room = uniqueRoom("unpublish-audio");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(6000);
		alice.unpublishAudio();
		Thread.sleep(6000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(3);
		// the audio track stays, silent, as long as the video
		double videoEnd = recording.video(0).lastPacketTime();
		double audioEnd = recording.audio(0).lastPacketTime();
		Assertions.assertTrue(audioEnd > videoEnd - 1.5,
				"The audio must go on, silent, until the end: video until " + videoEnd + ", audio until " + audioEnd);
		recording.assertUnpairedFlashes(3, 8);
	}

	@Test
	@DisplayName("Publish video again with another codec")
	void republishVideoWithAnotherCodecTest() throws Exception {
		log.info("Participant Passthrough: publish video again with another codec");
		republishVideoWithAnotherCodec("vp8", "h264");
	}

	@Test
	@DisplayName("Publish video again as AV1")
	void republishVideoAsAv1Test() throws Exception {
		log.info("Participant Passthrough: publish video again as AV1");
		republishVideoWithAnotherCodec("vp8", "av1");
	}

	private void republishVideoWithAnotherCodec(String first, String second) throws Exception {
		String room = uniqueRoom("republish-codec-" + second);
		Publisher alice = joinPublisher("chrome", room, "alice", first, true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.unpublishVideo();
		alice.setVideoCodec(second);
		alice.addVideo();
		Thread.sleep(7000);

		// a track of one codec cannot continue as another: the new camera goes to a
		// file of its own, in the container its codec needs, and the camera file
		// keeps the first one
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "track:camera");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:" + first);
		camera.assertHealthy();
		camera.assertStartTogether();
		camera.assertAvSync(3);
		camera.assertDefaults("camera", "microphone");
		camera.assertContainer("webm");
		FileTrack before = camera.named("camera");
		before.assertMarkers(3);
		Assertions.assertTrue(before.lastPacketTime() > 3 && before.lastPacketTime() < 8,
				"The " + first + " camera ends when it is unpublished, about 5 s in: " + before);
		Assertions.assertTrue(camera.named("microphone").lastPacketTime() > camera.duration - 1.5,
				"The microphone goes on to the end of the camera file: " + camera.named("microphone"));
		Recording own = recordings.track("camera");
		own.assertFinalized();
		own.assertTracks("video:" + second);
		own.assertHealthy();
		own.assertDefaults("camera", null);
		own.assertContainer("h264".equals(second) ? "matroska" : "webm");
		FileTrack after = own.named("camera");
		after.assertMarkers(4);
		after.assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		recordings.assertStartsAfter("track:camera", "camera", 2, 4);
		// the microphone, in the camera file, and the new camera line up on the manifest's clock
		recordings.assertAvSyncAcross("camera", "track:camera", 3);
	}

	@Test
	@DisplayName("Unpublish and publish again audio and video")
	void unpublishRepublishAudioAndVideoTest() throws Exception {
		log.info("Participant Passthrough: unpublish and publish again audio and video");
		String room = uniqueRoom("republish-both");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.unpublishVideo();
		alice.unpublishAudio();
		// the participant publishes nothing for a while
		Thread.sleep(4000);
		alice.addAudio();
		alice.addVideo();
		Thread.sleep(7000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.video(0).assertOneGap(3.5, 8);
		recording.assertAvSync(6);
	}

	@Test
	@DisplayName("Many track changes")
	void manyTrackChangesTest() throws Exception {
		log.info("Participant Passthrough: many track changes");
		String room = uniqueRoom("many-changes");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.muteVideo();
		Thread.sleep(2500);
		alice.unmuteVideo();
		Thread.sleep(2500);
		alice.muteAudio();
		Thread.sleep(2500);
		alice.unpublishVideo();
		Thread.sleep(2500);
		alice.unmuteAudio();
		Thread.sleep(2500);
		alice.addVideo();
		Thread.sleep(2500);
		alice.unpublishAudio();
		Thread.sleep(2500);
		alice.addAudio();
		Thread.sleep(4000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(5);
		Assertions.assertTrue(recording.video(0).gaps(1).size() >= 2,
				"The video must have a gap for the mute and one for the unpublished time: " + recording.video(0));
	}

	// ------------------------------------------------------------------------
	// Playable while recording
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Playable while recording")
	void playableWhileRecordingTest() throws Exception {
		log.info("Participant Passthrough: playable while recording");
		String room = uniqueRoom("playable");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, false);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);

		// audio only so far
		playInPlace(egressId);
		Recording audioOnly = snapshotRecordingInProgress(egressId);
		audioOnly.assertInProgress();
		audioOnly.assertTracks("audio:opus");
		audioOnly.assertHealthy();
		Assertions.assertTrue(audioOnly.audio(0).lastPacketTime() > 2.5,
				"The file being recorded must already hold the first seconds of audio: " + audioOnly.audio(0));

		// the camera is published: the growing file announces it
		alice.addVideo();
		Thread.sleep(6000);
		playInPlace(egressId);
		Recording withVideo = snapshotRecordingInProgress(egressId);
		withVideo.assertInProgress();
		withVideo.assertTracks("audio:opus", "video:vp8");
		withVideo.assertHealthy();
		withVideo.assertAvSync(3);

		// the camera is unpublished: the file goes on growing with the audio
		alice.unpublishVideo();
		Thread.sleep(4000);
		playInPlace(egressId);
		Recording withoutVideo = snapshotRecordingInProgress(egressId);
		withoutVideo.assertInProgress();
		withoutVideo.assertTracks("audio:opus", "video:vp8");
		withoutVideo.assertHealthy();
		Assertions.assertTrue(withoutVideo.audio(0).lastPacketTime() > withVideo.audio(0).lastPacketTime() + 2,
				"The file being recorded must keep growing: " + withVideo.audio(0) + " / " + withoutVideo.audio(0));

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertAvSync(4);
	}

	@Test
	@DisplayName("Playable while recording WebM")
	void playableWhileRecordingWebmTest() throws Exception {
		log.info("Participant Passthrough: playable while recording WebM");
		String room = uniqueRoom("playable-webm");
		joinPublisher("chrome", room, "alice", "vp9", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "webm"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		double previous = 0;
		for (int i = 0; i < 3; i++) {
			Thread.sleep(3000);
			playInPlace(egressId);
			Recording snapshot = snapshotRecordingInProgress(egressId);
			snapshot.assertDocType("webm");
			snapshot.assertInProgress();
			snapshot.assertTracks("audio:opus", "video:vp9");
			snapshot.assertHealthy();
			double end = snapshot.audio(0).lastPacketTime();
			Assertions.assertTrue(end > previous + 1.5, "The file being recorded must keep growing: " + end
					+ " s of audio after " + previous + " s");
			previous = end;
		}

		Recording recording = stopAndGetRecording(egressId);
		recording.assertDocType("webm");
		recording.assertFinalized();
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(6);
	}

	// ------------------------------------------------------------------------
	// Recording lifecycle
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Participant leaving ends the recording")
	void participantLeavesTest() throws Exception {
		log.info("Participant Passthrough: participant leaving ends the recording");
		String room = uniqueRoom("leaves");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(8000);
		alice.leave();

		Recording recording = getRecording(waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40));
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(5);
	}

	@Test
	@DisplayName("Room deleted ends the recording")
	void roomDeletedTest() throws Exception {
		log.info("Participant Passthrough: room deleted ends the recording");
		String room = uniqueRoom("room-deleted");
		joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(8000);
		JsonObject deleteRoom = new JsonObject();
		deleteRoom.addProperty("room", room);
		twirp("RoomService", "DeleteRoom", deleteRoom);

		Recording recording = getRecording(waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40));
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(5);
	}

	@Test
	@DisplayName("Short recording")
	void shortRecordingTest() throws Exception {
		log.info("Participant Passthrough: short recording");
		String room = uniqueRoom("short");
		joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(2000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
	}

	/**
	 * Records for 65 s, or for -DLONG_RECORDING_S seconds (a soak test).
	 */
	@Test
	@DisplayName("Long recording keeps A/V sync")
	void longRecordingKeepsSyncTest() throws Exception {
		long seconds = Long.getLong("LONG_RECORDING_S", (long) SYNC_CONVERGENCE_S + 40);
		log.info("Participant Passthrough: long recording keeps A/V sync ({} s)", seconds);
		String room = uniqueRoom("long");
		joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(seconds * 1000);

		// the offset once the sync engine has settled stays until the end
		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		List<double[]> settled = pairsInside(recording.assertAvSync(50),
				new double[] { SYNC_CONVERGENCE_S, Double.MAX_VALUE });
		Assertions.assertTrue(settled.size() >= 30,
				"At least 30 A/V pairs expected after the sync engine settled: " + offsets(settled));
		double start = settled.subList(0, 5).stream().mapToDouble(o -> o[1]).average().orElseThrow();
		double end = settled.subList(settled.size() - 5, settled.size()).stream().mapToDouble(o -> o[1]).average()
				.orElseThrow();
		Assertions.assertTrue(Math.abs(end - start) <= MAX_AV_DRIFT_MS, String.format(Locale.ROOT,
				"A/V offset drifts from %+.0f ms (at %.0f s) to %+.0f ms (at most %.0f ms allowed)", start,
				SYNC_CONVERGENCE_S, end, MAX_AV_DRIFT_MS));
	}

	// ------------------------------------------------------------------------
	// Network conditions
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Packet loss from the SFU to the egress VP8")
	void egressPacketLossVp8Test() throws Exception {
		log.info("Participant Passthrough: packet loss from the SFU to the egress VP8");
		networkTrouble(Trouble.EGRESS_LOSS, "vp8");
	}

	@Test
	@DisplayName("Packet loss from the SFU to the egress VP9")
	void egressPacketLossVp9Test() throws Exception {
		log.info("Participant Passthrough: packet loss from the SFU to the egress VP9");
		networkTrouble(Trouble.EGRESS_LOSS, "vp9");
	}

	@Test
	@DisplayName("Packet loss from the SFU to the egress H264")
	void egressPacketLossH264Test() throws Exception {
		log.info("Participant Passthrough: packet loss from the SFU to the egress H264");
		networkTrouble(Trouble.EGRESS_LOSS, "h264");
	}

	@Test
	@DisplayName("Packet loss from the SFU to the egress AV1")
	void egressPacketLossAv1Test() throws Exception {
		log.info("Participant Passthrough: packet loss from the SFU to the egress AV1");
		networkTrouble(Trouble.EGRESS_LOSS, "av1");
	}

	@Test
	@DisplayName("Packet loss on the publisher's uplink VP8")
	void publisherPacketLossVp8Test() throws Exception {
		log.info("Participant Passthrough: packet loss on the publisher's uplink VP8");
		networkTrouble(Trouble.PUBLISHER_LOSS, "vp8");
	}

	@Test
	@DisplayName("Packet loss on the publisher's uplink VP9")
	void publisherPacketLossVp9Test() throws Exception {
		log.info("Participant Passthrough: packet loss on the publisher's uplink VP9");
		networkTrouble(Trouble.PUBLISHER_LOSS, "vp9");
	}

	@Test
	@DisplayName("Packet loss on the publisher's uplink H264")
	void publisherPacketLossH264Test() throws Exception {
		log.info("Participant Passthrough: packet loss on the publisher's uplink H264");
		networkTrouble(Trouble.PUBLISHER_LOSS, "h264");
	}

	@Test
	@DisplayName("Packet loss on the publisher's uplink AV1")
	void publisherPacketLossAv1Test() throws Exception {
		log.info("Participant Passthrough: packet loss on the publisher's uplink AV1");
		networkTrouble(Trouble.PUBLISHER_LOSS, "av1");
	}

	@Test
	@DisplayName("Publisher's uplink congested VP8")
	void publisherCongestionVp8Test() throws Exception {
		log.info("Participant Passthrough: publisher's uplink congested VP8");
		networkTrouble(Trouble.PUBLISHER_CONGESTION, "vp8");
	}

	@Test
	@DisplayName("Publisher's uplink congested VP9")
	void publisherCongestionVp9Test() throws Exception {
		log.info("Participant Passthrough: publisher's uplink congested VP9");
		networkTrouble(Trouble.PUBLISHER_CONGESTION, "vp9");
	}

	@Test
	@DisplayName("Publisher's uplink congested H264")
	void publisherCongestionH264Test() throws Exception {
		log.info("Participant Passthrough: publisher's uplink congested H264");
		networkTrouble(Trouble.PUBLISHER_CONGESTION, "h264");
	}

	@Test
	@DisplayName("Publisher's uplink congested AV1")
	void publisherCongestionAv1Test() throws Exception {
		log.info("Participant Passthrough: publisher's uplink congested AV1");
		networkTrouble(Trouble.PUBLISHER_CONGESTION, "av1");
	}

	@Test
	@DisplayName("Jitter on the publisher's uplink VP8")
	void publisherJitterVp8Test() throws Exception {
		log.info("Participant Passthrough: jitter on the publisher's uplink VP8");
		networkTrouble(Trouble.PUBLISHER_JITTER, "vp8");
	}

	@Test
	@DisplayName("Jitter on the publisher's uplink H264")
	void publisherJitterH264Test() throws Exception {
		log.info("Participant Passthrough: jitter on the publisher's uplink H264");
		networkTrouble(Trouble.PUBLISHER_JITTER, "h264");
	}

	@Test
	@DisplayName("Jitter on the publisher's uplink VP9")
	void publisherJitterVp9Test() throws Exception {
		log.info("Participant Passthrough: jitter on the publisher's uplink VP9");
		networkTrouble(Trouble.PUBLISHER_JITTER, "vp9");
	}

	@Test
	@DisplayName("Jitter on the publisher's uplink AV1")
	void publisherJitterAv1Test() throws Exception {
		log.info("Participant Passthrough: jitter on the publisher's uplink AV1");
		networkTrouble(Trouble.PUBLISHER_JITTER, "av1");
	}

	@Test
	@DisplayName("Short outage of the publisher's uplink")
	void publisherShortOutageTest() throws Exception {
		log.info("Participant Passthrough: short outage of the publisher's uplink");
		networkTrouble(Trouble.PUBLISHER_SHORT_OUTAGE, "vp8");
	}

	@Test
	@DisplayName("Long outage of the publisher's uplink")
	void publisherLongOutageTest() throws Exception {
		log.info("Participant Passthrough: long outage of the publisher's uplink");
		networkTrouble(Trouble.PUBLISHER_LONG_OUTAGE, "vp8");
	}

	/**
	 * A participant on a poor uplink (BAD_NETWORK) from the moment it joins: the
	 * recording starts on that network, which lasts BAD_NETWORK_S. It must stay
	 * intact throughout, as in networkTrouble, and heal once the network is fine:
	 * with no time before the trouble to compare with, healed means in sync, the
	 * video without holes and the top layer back.
	 */
	@Test
	@DisplayName("Publisher's uplink bad from the start")
	void publisherBadNetworkFromTheStartTest() throws Exception {
		log.info("Participant Passthrough: publisher's uplink bad from the start");
		String room = uniqueRoom("bad-network-from-the-start");
		OpenViduTestappUser bridged = setupNetemBrowserUser(prepareNetemBrowsers());
		((JavascriptExecutor) bridged.getDriver()).executeScript(syncMediaScript);
		String egressId;
		long active;
		Publisher alice;
		try {
			NetworkConditioner.applyOutboundNetem(getNetemContainerName(bridged), SFU_MEDIA_PORTS, BAD_NETWORK);
			alice = addPublisherInstance(bridged, room, "alice", "vp8", true, true, true);
			egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
			waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 30);
			active = System.currentTimeMillis();
			Thread.sleep(BAD_NETWORK_S * 1000L);
		} finally {
			NetworkConditioner.clear();
		}
		double troubleTo = secondsSince(active);
		log.info("Bad network until {} s after the egress became active",
				String.format(Locale.ROOT, "%.1f", troubleTo));
		TopLayerWatch sent = watchCamera(alice, active, NETWORK_RECOVERY_S + NETWORK_HEALED_S, true);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertDecodesWithoutErrors();
		recording.assertPicturesIntact();
		recording.assertAudioContinuous();
		recording.assertNoTinyVideoFrames();
		recording.assertStartTogether();
		recording.assertRecovered(null, new double[] { troubleTo + NETWORK_RECOVERY_S, Double.MAX_VALUE });
		recording.video(0).assertTopLayerBack(troubleTo, sent);
	}

	// ------------------------------------------------------------------------
	// Dynacast
	// ------------------------------------------------------------------------

	/**
	 * A participant that nobody watched for a while: dynacast paused all its
	 * simulcast layers, since no subscriber needed them. The egress subscribing
	 * makes the SFU ask the publisher for them again.
	 */
	@Test
	@DisplayName("Dynacast paused all layers")
	void dynacastPausedAllLayersTest() throws Exception {
		log.info("Participant Passthrough: dynacast paused all layers");
		String room = uniqueRoom("dynacast-all");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		waitForEncodings(alice, "every layer paused", e -> e.stream().noneMatch(Encoding::active));
		recordPausedLayers(alice, room);
	}

	/**
	 * A participant watched by a viewer that asked for its low layer only:
	 * dynacast paused the layers above. The egress subscribing makes the SFU ask
	 * the publisher for the top layer again, while the viewer keeps the low one.
	 */
	@Test
	@DisplayName("Dynacast paused the top layer for a low quality viewer")
	void dynacastPausedTopLayerTest() throws Exception {
		log.info("Participant Passthrough: dynacast paused the top layer for a low quality viewer");
		String room = uniqueRoom("dynacast-top");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		OpenViduTestappUser user = alice.user;
		this.addSubscriber(user, false);
		int viewer = user.getDriver().findElements(By.cssSelector("app-openvidu-instance")).size() - 1;
		WebElement roomInput = user.getDriver().findElement(By.id("room-name-input-" + viewer));
		roomInput.clear();
		roomInput.sendKeys(room);
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + viewer + " .connect-btn"))
				.sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches(viewer, "trackSubscribed", "RoomEvent", 2);
		((JavascriptExecutor) user.getDriver()).executeScript("const p = [...window.room_" + viewer
				+ ".remoteParticipants.values()].find(p => p.identity === 'alice');"
				+ "[...p.videoTrackPublications.values()][0].setVideoQuality(0);");
		waitForEncodings(alice, "the top layer paused, the low one sent",
				e -> e.size() > 1 && e.get(0).active() && !e.get(e.size() - 1).active());
		recordPausedLayers(alice, room);
	}

	// ------------------------------------------------------------------------
	// Screen share
	// ------------------------------------------------------------------------

	// ----- The files of a participant: camera, screen and one per other track -----
	//
	// A whole-participant recording has no file with more than one track of a
	// kind, so that every file plays complete in a plain HTML element: the camera
	// file (the request's path: the first camera and the first microphone), the
	// screen file ("-screen": the first screen share and its audio) and a file for
	// every other track ("-<source>-<track id>"). A track published again
	// continues its file when it has the same source and codec; a second track of
	// a kind while the first is published, or one with another codec, gets a file
	// of its own. The files line up on the manifest's wall clock.

	@Test
	@DisplayName("Two cameras at once")
	void twoCamerasTest() throws Exception {
		log.info("Participant Passthrough: two cameras at once");
		String room = uniqueRoom("two-cameras");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(4000);
		alice.addVideo();
		long added = System.currentTimeMillis();
		// both cameras recorded at their captured size for 3 s at least, 8 s in all
		waitForCamerasSending(alice, 2, CAMERA_WIDTH, 30);
		Thread.sleep(Math.max(8000 - (System.currentTimeMillis() - added), 3000));
		// the second camera, published while the first is, goes to a file of its own
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "track:camera");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertStartTogether();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		FileTrack first = camera.named("camera");
		first.assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		first.assertMarkers(9);
		first.assertNoGaps();
		Recording own = recordings.track("camera");
		own.assertFinalized();
		own.assertTracks("video:vp8");
		own.assertHealthy();
		own.assertDefaults("camera", null);
		FileTrack second = own.named("camera");
		second.assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		second.assertMarkers(5);
		Assertions.assertTrue(own.duration > 5 && own.duration < camera.duration - 2,
				"The file of the second camera, published about 4 s into the recording: " + own.duration + " s of "
						+ camera.duration + " s");
		recordings.assertStartsAfter("track:camera", "camera", 1.5, 5);
		recordings.assertAvSyncAcross("camera", "track:camera", 3);
	}

	@Test
	@DisplayName("Two microphones at once")
	void twoMicrophonesTest() throws Exception {
		log.info("Participant Passthrough: two microphones at once");
		String room = uniqueRoom("two-mics");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(4000);
		alice.addAudio();
		Thread.sleep(8000);
		// the second microphone goes to a file of its own; both carry the beeps
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "track:microphone");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertStartTogether();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		camera.named("microphone").assertMarkers(9);
		Recording own = recordings.track("microphone");
		own.assertFinalized();
		own.assertTracks("audio:opus");
		own.assertHealthy();
		own.assertDefaults(null, "microphone");
		own.named("microphone").assertMarkers(5);
		recordings.assertStartsAfter("track:microphone", "camera", 1.5, 5);
		recordings.assertAvSyncAcross("track:microphone", "camera", 3);
	}

	@Test
	@DisplayName("First camera unpublished, the second stays in its own file, a third continues the first")
	void firstCameraUnpublishedSecondStaysTest() throws Exception {
		log.info("Participant Passthrough: first camera unpublished while a second one goes on");
		String room = uniqueRoom("first-camera-off");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.addVideo();
		Thread.sleep(4000);
		alice.unpublishVideo(0);
		Thread.sleep(4000);
		alice.addVideo();
		Thread.sleep(5000);
		// the camera file's video ends with the first camera and continues with the
		// third; the second camera stays in its own file throughout
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "track:camera");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		FileTrack first = camera.named("camera");
		List<double[]> gaps = first.gaps(1);
		Assertions.assertEquals(1, gaps.size(),
				"The camera file's video must have one gap, between the first camera and the third: " + first);
		double gap = gaps.get(0)[1] - gaps.get(0)[0];
		Assertions.assertTrue(gap > 2 && gap < 7, "The gap must last about 4 s, not " + gap + " s: " + first);
		Assertions.assertTrue(first.lastPacketTime() > camera.duration - 1.5,
				"The third camera must continue the camera file's video to the end: " + first + ", duration "
						+ camera.duration);
		Recording own = recordings.track("camera");
		own.assertFinalized();
		own.assertTracks("video:vp8");
		own.assertHealthy();
		FileTrack second = own.named("camera");
		Assertions.assertTrue(second.gaps(1).isEmpty(), "The second camera must go on throughout: " + second);
		Assertions.assertTrue(own.duration > 10, "The second camera lasts to the end: " + own.duration + " s");
		recordings.assertAvSyncAcross("camera", "track:camera", 5);
		JsonObject manifest = getManifest(egressId);
		Assertions.assertEquals(2, manifestTrack(manifest, "camera", "video").getAsJsonArray("track_ids").size(),
				"Two LiveKit tracks wrote the camera file's video: " + manifest);
	}

	@Test
	@DisplayName("Two named cameras published again in the other order keep their files")
	void namedCamerasKeepTheirFilesTest() throws Exception {
		log.info("Participant Passthrough: two named cameras published again in the other order");
		String room = uniqueRoom("named-cameras");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, false);
		alice.nameNextTracks("front");
		alice.addVideo();
		String front = alice.cameraSid(0);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.nameNextTracks("back");
		alice.addVideo();
		String back = alice.cameraSid(1);
		Thread.sleep(4000);
		// both go away and come back in the other order, as after a reconnection,
		// where they come back at once: the back camera's first keyframe arrives
		// first, and the camera file, free, must still wait for the front camera
		alice.unpublishVideo(0);
		alice.unpublishVideo(0);
		Thread.sleep(2000);
		alice.addVideo();
		String back2 = alice.cameraSid(0);
		Thread.sleep(2000);
		alice.nameNextTracks("front");
		alice.addVideo();
		String front2 = alice.cameraSid(1);
		Thread.sleep(5000);
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "track:camera");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertDefaults("camera", "microphone");
		FileTrack first = camera.named("camera");
		Assertions.assertTrue(first.lastPacketTime() > camera.duration - 1.5,
				"The front camera must continue the camera file's video to the end: " + first + ", duration "
						+ camera.duration);
		Recording own = recordings.track("camera");
		own.assertFinalized();
		own.assertTracks("video:vp8");
		own.assertHealthy();
		own.assertDefaults("camera", null);
		FileTrack second = own.named("camera");
		Assertions.assertTrue(second.lastPacketTime() > own.duration - 1.5,
				"The back camera must continue its file to the end: " + second + ", duration " + own.duration);
		JsonObject manifest = getManifest(egressId);
		Assertions.assertEquals(List.of(front, front2), trackIds(manifestTrack(manifest, "camera", "video")),
				"The front camera, before and after, in the camera file: " + manifest);
		Assertions.assertEquals(List.of(back, back2), trackIds(manifestTrack(manifest, "track", "video")),
				"The back camera, before and after, in its own file: " + manifest);
	}

	@Test
	@DisplayName("Two screen shares keep their files across a full reconnection")
	void screenSharesKeepTheirFilesAcrossAReconnectionTest() throws Exception {
		log.info("Participant Passthrough: two screen shares across a full reconnection");
		String room = uniqueRoom("screens-reconnect");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		alice.addScreen();
		Map<String, String> one = alice.screenShares();
		String first = one.keySet().iterator().next();
		Thread.sleep(3000);
		alice.addScreen();
		String second = alice.screenShares().keySet().stream().filter(sid -> !sid.equals(first)).findFirst()
				.orElseThrow();
		Map<String, String> clientIds = alice.screenShares();
		Thread.sleep(4000);
		// the first screen muted, so that the second one sends first after the
		// reconnection, which publishes both again under new track IDs and the same
		// client track ids (a browser captures a screen share once): the second must
		// continue its own file, and the first the screen file once unmuted
		alice.muteScreenShare(first);
		Thread.sleep(1000);
		alice.fullReconnect();
		Map<String, String> after = alice.screenShares();
		String first2 = alice.sidOfClientId(after, clientIds.get(first));
		String second2 = alice.sidOfClientId(after, clientIds.get(second));
		Thread.sleep(4000);
		alice.unmuteScreenShare(first2);
		Thread.sleep(6000);
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen", "track:screen_share");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertHealthy();
		Recording own = recordings.track("screen_share");
		own.assertFinalized();
		own.assertTracks("video:vp8");
		own.assertHealthy();
		JsonObject manifest = getManifest(egressId);
		Assertions.assertEquals(List.of(first, first2), trackIds(manifestTrack(manifest, "screen", "video")),
				"The first screen share, before and after, in the screen file: " + manifest);
		Assertions.assertEquals(List.of(second, second2), trackIds(manifestTrack(manifest, "track", "video")),
				"The second screen share, before and after, in its own file: " + manifest);
		Assertions.assertEquals(2, trackIds(manifestTrack(manifest, "camera", "video")).size(),
				"The camera, alone of its kind, continues the camera file: " + manifest);
	}

	@Test
	@DisplayName("First microphone unpublished, the second stays in its own file")
	void firstMicrophoneUnpublishedTest() throws Exception {
		log.info("Participant Passthrough: first microphone unpublished while a second one goes on");
		String room = uniqueRoom("first-mic-off");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.addAudio();
		Thread.sleep(4000);
		alice.unpublishAudio(0);
		Thread.sleep(6000);
		// the camera file's audio is silence from then on; the second microphone
		// keeps its beeps in its own file
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "track:microphone");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		FileTrack first = camera.named("microphone");
		double firstLastBeep = first.markers.get(first.markers.size() - 1);
		Assertions.assertTrue(firstLastBeep > 5 && firstLastBeep < 9,
				"The first microphone beeps until it is unpublished, about 7 s in: " + first);
		Assertions.assertTrue(first.lastPacketTime() > camera.duration - 1.5,
				"The camera file's audio must be filled to the end: " + first + ", duration " + camera.duration);
		Recording own = recordings.track("microphone");
		own.assertFinalized();
		own.assertTracks("audio:opus");
		own.assertHealthy();
		FileTrack second = own.named("microphone");
		second.assertMarkers(6);
		Assertions.assertTrue(second.markers.get(second.markers.size() - 1) > own.duration - 2,
				"The second microphone must beep on to the end: " + second + ", duration " + own.duration);
		recordings.assertAvSyncAcross("track:microphone", "camera", 5);
	}

	@Test
	@DisplayName("Camera, microphone, screen and its audio published before the recording starts")
	void everythingAtOnceTest() throws Exception {
		log.info("Participant Passthrough: every track published before the recording starts");
		String room = uniqueRoom("everything");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.addScreen(true);
		Thread.sleep(2000);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);
		// the four tracks are subscribed at start: two files that start together
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertStartTogether();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("audio:opus", "video:vp8");
		screen.assertHealthy();
		screen.assertStartTogether();
		screen.assertAvSync(5);
		screen.assertDefaults("screen_share", "screen_share_audio");
		for (FileTrack track : camera.streams) {
			track.assertMarkers(6);
		}
		for (FileTrack track : screen.streams) {
			track.assertMarkers(6);
		}
		recordings.assertStartsTogether("screen", "camera", 3.5);
	}

	@Test
	@DisplayName("Six tracks: two cameras, two microphones, screen and its audio")
	void sixTracksTest() throws Exception {
		log.info("Participant Passthrough: six tracks");
		String room = uniqueRoom("six-tracks");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.addVideo();
		alice.addAudio();
		alice.addScreen(true);
		Thread.sleep(2000);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(12000);
		// the camera and screen files, and a file for the second camera and for the
		// second microphone, all on one timeline
		Recordings recordings = stopAndGetRecordings(egressId);
		// (both created as the recording starts: their order is that of their first frames)
		recordings.assertFilesTracksInAnyOrder("camera", "screen", "track:camera", "track:microphone");
		recordings.camera().assertDefaults("camera", "microphone");
		recordings.screen().assertDefaults("screen_share", "screen_share_audio");
		recordings.track("camera").assertDefaults("camera", null);
		recordings.track("microphone").assertDefaults(null, "microphone");
		recordings.screen().named("screen_share").assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
		recordings.camera().assertTracks("audio:opus", "video:vp8");
		recordings.screen().assertTracks("audio:opus", "video:vp8");
		recordings.track("camera").assertTracks("video:vp8");
		recordings.track("microphone").assertTracks("audio:opus");
		for (Recording file : recordings.files.values()) {
			file.assertFinalized();
			file.assertHealthy();
			for (FileTrack track : file.streams) {
				track.assertMarkers(6);
			}
		}
		recordings.camera().assertAvSync(5);
		recordings.screen().assertAvSync(5);
		recordings.assertAvSyncAcross("track:microphone", "track:camera", 5);
		recordings.assertAvSyncAcross("track:microphone", "camera", 5);
	}

	// ----- Order of arrival -----

	@Test
	@DisplayName("Screen shared before the camera is published")
	void screenBeforeCameraTest() throws Exception {
		log.info("Participant Passthrough: screen shared before the camera");
		String room = uniqueRoom("screen-first");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, false);
		alice.addScreen();
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.addVideo();
		Thread.sleep(8000);
		// the camera joins the microphone in the camera file 5 s in, whatever the
		// screen file did before
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		FileTrack cameraTrack = camera.named("camera");
		Assertions.assertTrue(cameraTrack.firstPacketTime() > camera.named("microphone").firstPacketTime() + 3,
				"The camera starts after the microphone: " + cameraTrack + " / " + camera.named("microphone"));
		cameraTrack.assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertHealthy();
		screen.assertDefaults("screen_share", null);
		screen.named("screen_share").assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
		screen.named("screen_share").assertMarkers(10);
	}

	@Test
	@DisplayName("Screen audio before the microphone is published")
	void tabAudioBeforeMicrophoneTest() throws Exception {
		log.info("Participant Passthrough: screen audio before the microphone");
		String room = uniqueRoom("tab-audio-first");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, false, false);
		alice.addScreen(true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.addAudio();
		Thread.sleep(8000);
		// the microphone opens the camera file 5 s in; the screen's audio is the
		// screen file's audio from the start
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus");
		camera.assertHealthy();
		camera.assertDefaults(null, "microphone");
		camera.named("microphone").assertMarkers(5);
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("audio:opus", "video:vp8");
		screen.assertHealthy();
		screen.assertStartTogether();
		screen.assertAvSync(5);
		screen.assertDefaults("screen_share", "screen_share_audio");
		screen.named("screen_share_audio").assertMarkers(9);
		recordings.assertStartsAfter("camera", "screen", 2.5, 4);
	}

	@Test
	@DisplayName("Participant with a screen share only")
	void screenOnlyParticipantTest() throws Exception {
		log.info("Participant Passthrough: screen share and its audio only");
		String room = uniqueRoom("screen-only");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, false, false);
		alice.addScreen(true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);
		// no camera file: a file without tracks cannot be played
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("screen");
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("audio:opus", "video:vp8");
		screen.assertHealthy();
		screen.assertStartTogether();
		screen.assertAvSync(5);
		screen.assertDefaults("screen_share", "screen_share_audio");
		screen.named("screen_share").assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
	}

	@Test
	@DisplayName("Playable while recording, the camera arriving after the screen")
	void playableWhileRecordingMultiTrackTest() throws Exception {
		log.info("Participant Passthrough: playable while recording with the camera after the screen");
		String room = uniqueRoom("playable-multi");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, false);
		alice.addScreen();
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		// the screen file, and the camera file with the microphone alone so far
		playInPlace(egressId, "screen");
		Recording screenOnly = snapshotRecordingInProgress(egressId, "screen");
		screenOnly.assertInProgress();
		screenOnly.assertTracks("video:vp8");
		screenOnly.assertDefaults("screen_share", null);
		playInPlace(egressId, "camera");
		Recording audioOnly = snapshotRecordingInProgress(egressId, "camera");
		audioOnly.assertInProgress();
		audioOnly.assertTracks("audio:opus");
		// the camera is published: the growing camera file already shows it
		alice.addVideo();
		Thread.sleep(6000);
		playInPlace(egressId, "camera");
		Recording withCamera = snapshotRecordingInProgress(egressId, "camera");
		withCamera.assertInProgress();
		withCamera.assertTracks("audio:opus", "video:vp8");
		withCamera.assertHealthy();
		withCamera.assertDefaults("camera", "microphone");
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		recordings.screen().assertFinalized();
		recordings.screen().assertTracks("video:vp8");
		recordings.screen().assertHealthy();
	}

	// ----- Lifecycle of the screen file -----

	@Test
	@DisplayName("Screen share muted and unmuted")
	void screenMutedUnmutedTest() throws Exception {
		log.info("Participant Passthrough: screen share muted and unmuted");
		String room = uniqueRoom("screen-mute");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.addScreen();
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(4000);
		alice.muteScreen();
		Thread.sleep(5000);
		alice.unmuteScreen();
		Thread.sleep(5000);
		// a gap in the screen file only
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		Assertions.assertTrue(camera.named("camera").gaps(1).isEmpty(),
				"The camera must go on throughout: " + camera.named("camera"));
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertHealthy();
		FileTrack screenTrack = screen.named("screen_share");
		List<double[]> gaps = screenTrack.gaps(1);
		Assertions.assertEquals(1, gaps.size(), "The screen track must have one gap, while it was muted: " + screenTrack);
		double gap = gaps.get(0)[1] - gaps.get(0)[0];
		Assertions.assertTrue(gap > 3 && gap < 8, "The gap must last about 5 s, not " + gap + " s: " + screenTrack);
	}

	@Test
	@DisplayName("Camera and microphone unpublished while the screen share goes on")
	void defaultTracksEndWhileScreenGoesOnTest() throws Exception {
		log.info("Participant Passthrough: camera and microphone unpublished while the screen share goes on");
		String room = uniqueRoom("defaults-end");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.addScreen(true);
		Thread.sleep(5000);
		alice.unpublishVideo();
		alice.unpublishAudio();
		Thread.sleep(8000);
		// the camera file ends with its last track, when the camera and the microphone
		// are unpublished; the screen file goes on to the end of the recording
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		FileTrack cameraTrack = camera.named("camera");
		FileTrack microphone = camera.named("microphone");
		// both lasted until they were unpublished, the screen was shared for 8 s more
		Assertions.assertTrue(cameraTrack.lastPacketTime() > 6,
				"The camera must last until it is unpublished: " + cameraTrack);
		double micLastBeep = microphone.markers.get(microphone.markers.size() - 1);
		Assertions.assertTrue(micLastBeep > 6, "The microphone must beep until it is unpublished: " + microphone);
		recordings.assertEndsBefore("camera", "screen", 6);
		Assertions.assertTrue(microphone.lastPacketTime() > camera.duration - 1.5,
				"The camera file's audio must be filled to the end: " + microphone + ", duration " + camera.duration);
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("audio:opus", "video:vp8");
		screen.assertHealthy();
		screen.assertAvSync(5);
		screen.assertDefaults("screen_share", "screen_share_audio");
		FileTrack screenTrack = screen.named("screen_share");
		FileTrack tabAudio = screen.named("screen_share_audio");
		Assertions.assertTrue(screen.duration > 11, "The screen file lasts the 13 s the screen was shared: " + screen.duration);
		Assertions.assertTrue(screenTrack.lastPacketTime() > screen.duration - 1.5,
				"The screen must run to the end of its file: " + screenTrack + ", duration " + screen.duration);
		Assertions.assertTrue(tabAudio.markers.get(tabAudio.markers.size() - 1) > screen.duration - 2,
				"The screen audio must beep on to the end: " + tabAudio + ", duration " + screen.duration);
	}

	@Test
	@DisplayName("Screen share with another codec than the camera")
	void screenWithAnotherCodecTest() throws Exception {
		log.info("Participant Passthrough: screen share with another codec than the camera");
		String room = uniqueRoom("screen-codec");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.setVideoCodec("h264");
		alice.addScreen();
		Thread.sleep(8000);
		// each file has the container its codecs need: the camera file stays WebM
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		camera.assertContainer("webm");
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:h264");
		screen.assertHealthy();
		screen.assertContainer("matroska");
		screen.named("screen_share").assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
	}

	@Test
	@DisplayName("Camera republished with another codec during a screen share")
	void cameraCodecChangeDuringShareTest() throws Exception {
		log.info("Participant Passthrough: camera republished with another codec during a screen share");
		String room = uniqueRoom("camera-codec-share");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.addScreen();
		Thread.sleep(4000);
		alice.unpublishVideo();
		alice.setVideoCodec("h264");
		alice.addVideo();
		Thread.sleep(6000);
		// the H.264 camera cannot continue the VP8 one: it goes to a file of its own,
		// which is Matroska; the camera file ends its video at the unpublish
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen", "track:camera");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		camera.assertContainer("webm");
		FileTrack first = camera.named("camera");
		Assertions.assertTrue(first.lastPacketTime() > 5 && first.lastPacketTime() < 10,
				"The VP8 camera ends when it is unpublished, about 7 s in: " + first);
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertHealthy();
		screen.assertContainer("webm");
		Recording own = recordings.track("camera");
		own.assertFinalized();
		own.assertTracks("video:h264");
		own.assertHealthy();
		own.assertContainer("matroska");
		FileTrack second = own.named("camera");
		second.assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		second.assertMarkers(4);
		// the H.264 camera is published after the screen share and the codec dialogs
		recordings.assertStartsAfter("track:camera", "camera", 5, 3);
		recordings.assertAvSyncAcross("camera", "track:camera", 3);
	}

	@Test
	@DisplayName("Camera unpublished and published again at once continues the camera file")
	void quickRepublishContinuesTheCameraFileTest() throws Exception {
		log.info("Participant Passthrough: camera unpublished and published again at once");
		String room = uniqueRoom("quick-republish");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(4000);
		alice.unpublishVideo();
		alice.addVideo();
		Thread.sleep(6000);
		// the new camera continues the camera file's video: no other file, whatever
		// the egress was still draining of the old one
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertStartTogether();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		FileTrack cameraTrack = camera.named("camera");
		Assertions.assertTrue(cameraTrack.lastPacketTime() > camera.duration - 1.5,
				"The camera must run to the end: " + cameraTrack + ", duration " + camera.duration);
		JsonObject manifest = getManifest(egressId);
		Assertions.assertEquals(2, manifestTrack(manifest, "camera", "video").getAsJsonArray("track_ids").size(),
				"Two LiveKit tracks wrote the camera file's video: " + manifest);
	}

	// ----- Request modes -----

	@Test
	@DisplayName("screen_share mode with a screen share and its audio")
	void screenShareModeWithTabAudioTest() throws Exception {
		log.info("Participant Passthrough: screen_share mode with the screen's audio");
		String room = uniqueRoom("screen-mode-audio");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.addScreen(true);
		// the screen share and its audio, not the camera or the microphone
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"), true);
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);
		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(5);
		recording.assertDefaults("screen_share", "screen_share_audio");
		recording.named("screen_share").assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
		assertChosenTracksManifest(egressId, 2, 0);
	}

	@Test
	@DisplayName("MediaSource audio route by identity with the microphone and the screen's audio")
	void mediaSourceMicrophoneAndTabAudioTest() throws Exception {
		log.info("Participant Passthrough: MediaSource with the microphone and the screen's audio");
		String room = uniqueRoom("media-two-audios");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.addScreen(true);
		// the screen by track id: participant_video with an audio route of the same
		// identity would be the whole participant
		JsonObject media = new JsonObject();
		media.addProperty("video_track_id", publishedTrack(room, "alice", TrackSource.SCREEN_SHARE).getSid());
		media.add("audio", audioRoutes(audioRoute("participant_identity", "alice")));
		String egressId = startMediaRecording(room, media, filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);
		// the route matches both audio tracks: the requested file takes the
		// microphone, whichever reached the egress first, and the screen's audio gets
		// a file of its own, on the same timeline
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "track:screen_share_audio");
		Recording recording = recordings.camera();
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertAvSync(5);
		recording.assertDefaults("screen_share", "microphone");
		recording.named("microphone").assertMarkers(6);
		Recording tabAudio = recordings.track("screen_share_audio");
		tabAudio.assertFinalized();
		tabAudio.assertTracks("audio:opus");
		tabAudio.assertHealthy();
		tabAudio.named("screen_share_audio").assertMarkers(6);
		recordings.assertAvSyncAcross("track:screen_share_audio", "camera", 5);
		assertChosenTracksManifest(egressId, 2, 1);
	}

	@Test
	@DisplayName("Template variables in the filepath")
	void filepathTemplateTest() throws Exception {
		log.info("Participant Passthrough: filepath with template variables");
		String room = uniqueRoom("template");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		// the room, the participant and the start time in the directory and the name,
		// with an extension that is not the file's: it is replaced
		String egressId = startParticipantRecording(room, "alice",
				"passthrough/{room_name}/{publisher_identity}-{room_id}-{time}.mp4");
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.addScreen();
		Thread.sleep(5000);
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		recordings.camera().assertFinalized();
		recordings.camera().assertTracks("audio:opus", "video:vp8");
		recordings.screen().assertFinalized();
		recordings.screen().assertTracks("video:vp8");

		String roomId = getEgress(egressId).get("room_id").getAsString();
		String cameraKey = recordings.keys.get(0);
		String screenKey = recordings.keys.get(1);
		Assertions.assertTrue(
				Pattern.matches("passthrough/" + Pattern.quote(room) + "/alice-" + Pattern.quote(roomId)
						+ "-\\d{4}-\\d{2}-\\d{2}T\\d{6}\\.webm", cameraKey),
				"Every variable must be expanded in the camera file, with the container's extension: " + cameraKey);
		Assertions.assertEquals(cameraKey.replaceAll("\\.webm$", "-screen.webm"), screenKey,
				"The screen file is named after the expanded camera file");
		// the manifest names the files as they were stored
		for (JsonElement file : recordings.manifest.getAsJsonArray("files")) {
			String filename = file.getAsJsonObject().get("filename").getAsString();
			Assertions.assertTrue(recordings.keys.contains(filename),
					"The manifest lists " + filename + ", not among " + recordings.keys);
		}
		for (JsonElement track : recordings.manifest.getAsJsonArray("tracks")) {
			String filename = track.getAsJsonObject().get("file").getAsString();
			Assertions.assertTrue(recordings.keys.contains(filename),
					"A manifest track is in " + filename + ", not among " + recordings.keys);
		}
	}

	// ----- Robustness -----

	@Test
	@DisplayName("WebM with four tracks")
	void webmMultiTrackTest() throws Exception {
		log.info("Participant Passthrough: WebM with camera, microphone, screen and its audio");
		String room = uniqueRoom("webm-multi");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.addScreen(true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "webm"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		recordings.camera().assertDefaults("camera", "microphone");
		recordings.screen().assertDefaults("screen_share", "screen_share_audio");
		for (Recording file : recordings.files.values()) {
			file.assertFinalized();
			file.assertContainer("webm");
			file.assertTracks("audio:opus", "video:vp8");
			file.assertHealthy();
			file.assertAvSync(5);
		}
	}

	@Test
	@DisplayName("Packet loss on the publisher's uplink with the camera and a screen share")
	void publisherPacketLossMultiTrackTest() throws Exception {
		log.info("Participant Passthrough: packet loss on the publisher's uplink with two video tracks");
		String room = uniqueRoom("loss-multi");
		OpenViduTestappUser bridged = setupNetemBrowserUser(prepareNetemBrowsers());
		((JavascriptExecutor) bridged.getDriver()).executeScript(syncMediaScript);
		Publisher alice = addPublisherInstance(bridged, room, "alice", "vp8", true, true, true);
		alice.addScreen();
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		long active = System.currentTimeMillis();
		Thread.sleep(15000);
		double troubleFrom = secondsSince(active);
		try {
			NetworkConditioner.applyLossToOutboundPackets(getNetemContainerName(bridged), SFU_MEDIA_PORTS,
					PUBLISHER_PACKET_LOSS_PERCENT, 40);
			Thread.sleep(10000);
		} finally {
			NetworkConditioner.clear();
		}
		double troubleTo = secondsSince(active);
		log.info("PUBLISHER_LOSS with two video tracks from {} s to {} s after the egress became active",
				String.format(Locale.ROOT, "%.1f", troubleFrom), String.format(Locale.ROOT, "%.1f", troubleTo));
		TopLayerWatch cameraSent = new TopLayerWatch(alice, VideoSource.CAMERA, active);
		TopLayerWatch screenSent = new TopLayerWatch(alice, VideoSource.SCREEN, active);
		watchTopLayers(20, true, cameraSent, screenSent);
		// both video tracks drop frames until a keyframe on their own: neither decodes
		// into a corrupted picture, both come back at their size if the browser sent
		// their top layers again (see TopLayerWatch)
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertDecodesWithoutErrors();
		camera.assertPicturesIntact();
		camera.assertAudioContinuous();
		camera.assertNoTinyVideoFrames();
		camera.assertDefaults("camera", "microphone");
		camera.named("camera").assertTopLayerBack(troubleTo, cameraSent);
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertDecodesWithoutErrors();
		screen.assertPicturesIntact();
		screen.assertNoTinyVideoFrames();
		screen.named("screen_share").assertTopLayerBack(troubleTo, screenSent);
	}

	@Test
	@DisplayName("The manifest lists the tracks of every file")
	void manifestTracksTest() throws Exception {
		log.info("Participant Passthrough: the manifest lists the tracks");
		String room = uniqueRoom("manifest");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.addScreen(true);
		Thread.sleep(3000);
		alice.addAudio();
		Thread.sleep(4000);
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen", "track:microphone");
		recordings.camera().assertFinalized();
		recordings.screen().assertFinalized();
		recordings.track("microphone").assertFinalized();
		JsonObject manifest = getManifest(egressId);
		Assertions.assertEquals("alice", manifest.get("publisher_identity").getAsString(), "Manifest: " + manifest);
		JsonArray files = manifest.getAsJsonArray("files");
		Assertions.assertEquals(recordings.keys, files.asList().stream()
				.map(f -> f.getAsJsonObject().get("filename").getAsString()).collect(Collectors.toList()),
				"The manifest lists the files: " + manifest);
		JsonArray tracks = manifest.getAsJsonArray("tracks");
		Assertions.assertNotNull(tracks, "The manifest must list the tracks: " + manifest);
		Map<String, String> codecs = Map.of("V_VP8", "vp8", "V_VP9", "vp9", "V_MPEG4/ISO/AVC", "h264", "V_AV1", "av1",
				"A_OPUS", "opus");
		int entries = 0;
		for (String label : recordings.files.keySet()) {
			Recording file = recordings.file(label);
			String key = recordings.keyOf.get(label);
			List<JsonObject> ofFile = tracks.asList().stream().map(JsonElement::getAsJsonObject)
					.filter(e -> key.equals(e.get("file").getAsString())).collect(Collectors.toList());
			Assertions.assertEquals(file.streams.size(), ofFile.size(), "One manifest entry per track of the " + label
					+ " file: " + manifest);
			for (int i = 0; i < ofFile.size(); i++) {
				JsonObject entry = ofFile.get(i);
				FileTrack track = file.streams.get(i);
				entries++;
				Assertions.assertEquals(label.startsWith("track:") ? "track" : label, entry.get("group").getAsString(),
						"The group of the track: " + entry);
				Assertions.assertEquals(i + 1, entry.get("number").getAsInt(), "Track number: " + entry);
				Assertions.assertEquals(track.type, entry.get("kind").getAsString(), "Track kind: " + entry + " / " + track);
				Assertions.assertEquals(track.codec, codecs.get(entry.get("codec").getAsString()),
						"Track codec: " + entry + " / " + track);
				Assertions.assertEquals(track.name, entry.get("source").getAsString(),
						"Track source: " + entry + " / " + track);
				Assertions.assertEquals(track.isDefault, entry.get("default").getAsBoolean(),
						"Default flag: " + entry + " / " + track);
				JsonArray ids = entry.getAsJsonArray("track_ids");
				Assertions.assertTrue(ids != null && ids.size() == 1 && ids.get(0).getAsString().startsWith("TR_"),
						"One LiveKit track id per file track: " + entry);
				// where the track starts and ends in its file, as the file says
				double start = entry.get("start_ms").getAsLong() / 1000.0;
				double end = entry.get("end_ms").getAsLong() / 1000.0;
				Assertions.assertEquals(track.firstPacketTime(), start, 0.1, "start_ms of " + entry + " / " + track);
				Assertions.assertEquals(track.lastPacketTime(), end, 0.1, "end_ms of " + entry + " / " + track);
				// and on the wall clock
				long firstFrameAt = entry.get("first_frame_at").getAsLong();
				Assertions.assertTrue(firstFrameAt > 0 && entry.get("last_frame_at").getAsLong() > firstFrameAt,
						"Wall-clock instants of " + entry);
			}
		}
		Assertions.assertEquals(tracks.size(), entries, "Every manifest entry belongs to a file: " + manifest);
		// the screen was shared 3 s into the recording, for 7 s; the second
		// microphone 3 s later, for 4 s
		recordings.assertStartsAfter("screen", "camera", 1, 4);
		recordings.assertStartsAfter("track:microphone", "screen", 1, 2);
	}

	@Test
	@DisplayName("Screen share next to the camera")
	void screenShareNextToCameraTest() throws Exception {
		log.info("Participant Passthrough: screen share next to the camera");
		String room = uniqueRoom("screen-camera");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.addScreen();
		// the screen file is listed as soon as it has a frame, not only at the end
		JsonObject live = waitForFiles(egressId,
				names -> names.size() == 2 && names.get(1).startsWith("passthrough/" + room + "/alice-screen."),
				"list the screen file while recording");
		Assertions.assertEquals("EGRESS_ACTIVE", status(live), "Listed while recording: " + live);
		// the camera file first, WebM for VP8 and Opus whatever the requested extension
		Assertions.assertEquals(filepath(room, "alice", "webm"), fileNames(live).get(0), "The camera file first: " + live);
		Thread.sleep(8000);
		// the screen opens the screen file 5 s in; the camera file goes on
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertStartTogether();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		FileTrack cameraTrack = camera.named("camera");
		cameraTrack.assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		cameraTrack.assertMarkers(10);
		Assertions.assertTrue(cameraTrack.lastPacketTime() > camera.duration - 1.5,
				"The camera must go on while the screen is shared: " + cameraTrack + ", duration " + camera.duration);
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertHealthy();
		screen.assertDefaults("screen_share", null);
		FileTrack screenTrack = screen.named("screen_share");
		screenTrack.assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
		screenTrack.assertMarkers(5);
		recordings.assertStartsAfter("screen", "camera", 2.5, 5);
	}

	@Test
	@DisplayName("Screen share with its audio next to the camera and the microphone")
	void screenShareWithAudioNextToCameraTest() throws Exception {
		log.info("Participant Passthrough: screen share with its audio next to the camera and the microphone");
		String room = uniqueRoom("screen-audio");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.addScreen(true);
		Thread.sleep(8000);
		// the screen and its audio are the screen file's two tracks
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertStartTogether();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		Assertions.assertTrue(camera.named("microphone").lastPacketTime() > camera.duration - 1.5,
				"The microphone must go on while the screen is shared: " + camera.named("microphone"));
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("audio:opus", "video:vp8");
		screen.assertHealthy();
		screen.assertStartTogether();
		// every beep of the screen's audio sounds when the screen shows a flash
		screen.assertAvSync(4);
		screen.assertDefaults("screen_share", "screen_share_audio");
		screen.named("screen_share").assertMarkers(5);
		screen.named("screen_share_audio").assertMarkers(5);
		recordings.assertStartsAfter("screen", "camera", 2.5, 5);
	}

	@Test
	@DisplayName("Screen share stopped and shared again")
	void screenShareStopsAndResumesTest() throws Exception {
		log.info("Participant Passthrough: screen share stopped and shared again");
		String room = uniqueRoom("screen-again");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		alice.addScreen();
		Thread.sleep(5000);
		alice.unpublishScreen();
		Thread.sleep(3000);
		alice.addScreen();
		Thread.sleep(5000);
		// the second share continues the screen file's video: one screen track,
		// with a gap while it was not shared
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		Assertions.assertTrue(camera.named("camera").gaps(1).isEmpty(),
				"The camera must go on throughout: " + camera.named("camera"));
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertHealthy();
		FileTrack screenTrack = screen.named("screen_share");
		Assertions.assertEquals(1, screenTrack.gaps(1).size(),
				"The screen track must have one gap, while the screen was not shared: " + screenTrack);
		screenTrack.assertMarkers(8);
		JsonObject manifest = getManifest(egressId);
		Assertions.assertEquals(2, manifestTrack(manifest, "screen", "video").getAsJsonArray("track_ids").size(),
				"Two LiveKit tracks wrote the screen file's video: " + manifest);
	}

	@Test
	@DisplayName("Screen share while the camera is off")
	void screenShareWhileCameraOffTest() throws Exception {
		log.info("Participant Passthrough: screen share while the camera is off");
		String room = uniqueRoom("screen-camera-off");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(4000);
		alice.unpublishVideo();
		Thread.sleep(2000);
		alice.addScreen();
		Thread.sleep(5000);
		alice.addVideo();
		Thread.sleep(5000);
		// the screen does not take the camera's place while the camera is off: the
		// camera file's video keeps a gap there, and the camera published again
		// continues it
		Recordings recordings = stopAndGetRecordings(egressId);
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertAvSync(5);
		camera.assertDefaults("camera", "microphone");
		FileTrack cameraTrack = camera.named("camera");
		List<double[]> gaps = cameraTrack.gaps(1);
		Assertions.assertEquals(1, gaps.size(),
				"The camera track must have one gap, while the camera was off: " + cameraTrack);
		double gap = gaps.get(0)[1] - gaps.get(0)[0];
		Assertions.assertTrue(gap > 5 && gap < 10, "The gap must last about 7 s, not " + gap + " s: " + cameraTrack);
		cameraTrack.assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertHealthy();
		screen.named("screen_share").assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
		recordings.assertStartsAfter("screen", "camera", 3.5, 5);
	}

	@Test
	@DisplayName("Screen share")
	void screenShareTest() throws Exception {
		log.info("Participant Passthrough: screen share");
		String room = uniqueRoom("screen");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.addScreen();

		// the screen share and its audio, which it has not: not the camera or the
		// microphone
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"), true);
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("video:vp8");
		recording.assertHealthy();
		recording.video(0).assertMarkers(6);
		recording.video(0).assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
		assertChosenTracksManifest(egressId, 1, 0);
	}

	// ------------------------------------------------------------------------
	// StartEgress with a MediaSource
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Deprecated StartParticipantEgress records the whole participant too")
	void deprecatedStartParticipantEgressTest() throws Exception {
		log.info("Participant Passthrough: deprecated StartParticipantEgress");
		String room = uniqueRoom("deprecated-request");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.addScreen();

		String egressId = startDeprecatedParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		// the participant's tracks as they come and go, until the participant leaves
		alice.unpublishVideo();
		Thread.sleep(3000);
		alice.addVideo();
		Thread.sleep(5000);
		alice.leave();

		Recordings recordings = getRecordings(waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40));
		recordings.assertFiles("camera", "screen");
		Recording camera = recordings.camera();
		camera.assertFinalized();
		camera.assertTracks("audio:opus", "video:vp8");
		camera.assertHealthy();
		camera.assertStartTogether();
		camera.video(0).assertOneGap(2.5, 7);
		camera.assertAvSync(6);
		Recording screen = recordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertHealthy();
		screen.named("screen_share").assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
	}

	@Test
	@DisplayName("MediaSource: video track id and audio track id")
	void mediaSourceTrackIdsTest() throws Exception {
		log.info("Participant Passthrough: MediaSource with video track id and audio track id");
		String room = uniqueRoom("media-track-ids");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String videoTrackId = publishedTrack(room, "alice", TrackSource.CAMERA).getSid();
		String audioTrackId = publishedTrack(room, "alice", TrackSource.MICROPHONE).getSid();

		JsonObject media = new JsonObject();
		media.addProperty("video_track_id", videoTrackId);
		media.add("audio", audioRoutes(audioRoute("track_id", audioTrackId)));
		String egressId = startMediaRecording(room, media, filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(6000);
		// a new publication is another track id: not recorded
		alice.unpublishVideo();
		alice.addVideo();
		Thread.sleep(6000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(4);
		double videoEnd = recording.video(0).lastPacketTime();
		double audioEnd = recording.audio(0).lastPacketTime();
		Assertions.assertTrue(audioEnd - videoEnd > 4, "Only the selected video track must be recorded: video until "
				+ videoEnd + ", audio until " + audioEnd);
	}

	@Test
	@DisplayName("MediaSource: participant video only")
	void mediaSourceParticipantVideoOnlyTest() throws Exception {
		log.info("Participant Passthrough: MediaSource with participant video only");
		String room = uniqueRoom("media-video-only");
		joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		JsonObject media = new JsonObject();
		media.add("participant_video", participantVideo("alice", false));
		String egressId = startMediaRecording(room, media, filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(8000);

		// the participant's microphone is not selected
		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("video:vp8");
		recording.assertHealthy();
		recording.video(0).assertMarkers(6);
	}

	@Test
	@DisplayName("MediaSource: participant audio only")
	void mediaSourceParticipantAudioOnlyTest() throws Exception {
		log.info("Participant Passthrough: MediaSource with participant audio only");
		String room = uniqueRoom("media-audio-only");
		joinPublisher("chrome", room, "alice", "vp8", true, true, true);

		JsonObject media = new JsonObject();
		media.add("audio", audioRoutes(audioRoute("participant_identity", "alice")));
		String egressId = startMediaRecording(room, media, filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(8000);

		// the participant's camera is not selected
		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus");
		recording.assertHealthy();
		recording.audio(0).assertMarkers(6);
	}

	@Test
	@DisplayName("MediaSource: screen share and microphone")
	void mediaSourceScreenShareAndMicrophoneTest() throws Exception {
		log.info("Participant Passthrough: MediaSource with screen share and microphone");
		String room = uniqueRoom("media-screen");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		alice.addScreen();

		JsonObject media = new JsonObject();
		media.addProperty("video_track_id", publishedTrack(room, "alice", TrackSource.SCREEN_SHARE).getSid());
		media.add("audio", audioRoutes(audioRoute("participant_identity", "alice")));
		String egressId = startMediaRecording(room, media, filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		// the screen, not the camera, in sync with the microphone
		recording.video(0).assertReachedSize(SCREEN_WIDTH, SCREEN_HEIGHT);
		recording.assertAvSync(6);
	}

	// ------------------------------------------------------------------------
	// Track selection
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Only the recorded participant's tracks")
	void onlyRecordedParticipantTracksTest() throws Exception {
		log.info("Participant Passthrough: only the recorded participant's tracks");
		String room = uniqueRoom("selection");
		Publisher bob = joinPublisher("chrome", room, "bob", "vp8", true, true, true);
		Publisher alice = addPublisherInstance(bob.user, room, "alice", "vp8", true, true, false);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(4000);
		// changes of other participants do not reach the recording
		bob.unpublishVideo();
		bob.addVideo();
		Thread.sleep(3000);
		alice.addVideo();
		Thread.sleep(6000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertAvSync(4);
		double videoStart = recording.video(0).firstPacketTime() - recording.audio(0).firstPacketTime();
		Assertions.assertTrue(videoStart > 5, "The video must be alice's, published 7 s after the recording started:"
				+ " it starts " + videoStart + " s after the audio");
	}

	// ------------------------------------------------------------------------
	// Requests
	// ------------------------------------------------------------------------

	@Test
	@DisplayName("Requests Participant Passthrough cannot serve are rejected")
	void invalidRequestsRejectedTest() throws Exception {
		log.info("Participant Passthrough: requests Participant Passthrough cannot serve are rejected");
		String room = uniqueRoom("invalid");
		JsonObject createRoom = new JsonObject();
		createRoom.addProperty("name", room);
		twirp("RoomService", "CreateRoom", createRoom);

		String rtmp = "rtmp://localhost/live/key";
		String path = filepath(room, "alice", "mkv");

		// StartParticipantEgress: one file output of the default file type
		JsonObject mp4 = participantRecordingRequest(room, "alice", "passthrough/" + room + "/alice.mp4");
		mp4.getAsJsonArray("file_outputs").get(0).getAsJsonObject().addProperty("file_type", "MP4");
		assertRejected("StartParticipantEgress", mp4, "file_type");

		JsonObject twoFiles = participantRecordingRequest(room, "alice", path);
		twoFiles.getAsJsonArray("file_outputs").add(fileOutput("passthrough/" + room + "/alice-2.mkv"));
		assertRejected("StartParticipantEgress", twoFiles, "file outputs");

		JsonObject fileAndStream = participantRecordingRequest(room, "alice", path);
		fileAndStream.add("stream_outputs", streamOutputs(rtmp));
		assertRejected("StartParticipantEgress", fileAndStream, "passthrough outputs");

		JsonObject streamOnly = participantRecordingRequest(room, "alice", path);
		streamOnly.remove("file_outputs");
		streamOnly.add("stream_outputs", streamOutputs(rtmp));
		assertRejected("StartParticipantEgress", streamOnly, "passthrough outputs");

		JsonObject segments = participantRecordingRequest(room, "alice", path);
		segments.remove("file_outputs");
		JsonObject segmentOutput = new JsonObject();
		segmentOutput.addProperty("filename_prefix", "passthrough/" + room + "/alice");
		JsonArray segmentOutputs = new JsonArray();
		segmentOutputs.add(segmentOutput);
		segments.add("segment_outputs", segmentOutputs);
		assertRejected("StartParticipantEgress", segments, "passthrough outputs");

		// StartEgress with a MediaSource: one file output of the default file type,
		// and at most one audio route
		JsonObject participantVideo = new JsonObject();
		participantVideo.add("participant_video", participantVideo("alice", false));

		JsonObject mediaMp4 = mediaRecordingRequest(room, participantVideo, "passthrough/" + room + "/alice.mp4");
		mediaMp4.getAsJsonArray("outputs").get(0).getAsJsonObject().getAsJsonObject("file").addProperty("file_type",
				"MP4");
		assertRejected("StartEgress", mediaMp4, "file_type");

		JsonObject mediaTwoFiles = mediaRecordingRequest(room, participantVideo, path);
		JsonObject secondFile = new JsonObject();
		secondFile.add("file", fileOutput("passthrough/" + room + "/alice-2.mkv"));
		mediaTwoFiles.getAsJsonArray("outputs").add(secondFile);
		assertRejected("StartEgress", mediaTwoFiles, "file outputs");

		JsonObject mediaStream = mediaRecordingRequest(room, participantVideo, path);
		JsonObject stream = new JsonObject();
		stream.add("stream", new JsonObject());
		stream.getAsJsonObject("stream").add("urls", new JsonArray());
		stream.getAsJsonObject("stream").getAsJsonArray("urls").add(rtmp);
		mediaStream.add("outputs", new JsonArray());
		mediaStream.getAsJsonArray("outputs").add(stream);
		assertRejected("StartEgress", mediaStream, "passthrough outputs");

		JsonObject twoRoutes = new JsonObject();
		twoRoutes.add("audio", audioRoutes(audioRoute("participant_identity", "alice"),
				audioRoute("participant_identity", "bob")));
		assertRejected("StartEgress", mediaRecordingRequest(room, twoRoutes, path), "audio routes");

		JsonObject captureAll = new JsonObject();
		captureAll.add("participant_video", participantVideo("alice", false));
		JsonObject allAudio = new JsonObject();
		allAudio.addProperty("capture_all", true);
		captureAll.add("audio", allAudio);
		assertRejected("StartEgress", mediaRecordingRequest(room, captureAll, path), "participant_video");

		// nothing was started
		JsonObject list = new JsonObject();
		list.addProperty("room_name", room);
		JsonArray items = egressApi("ListEgress", list).getAsJsonArray("items");
		Assertions.assertTrue(items == null || items.isEmpty(), "No egress must have been started: " + items);
	}

	// ------------------------------------------------------------------------
	// Auto Egress: every participant of a room recorded with Participant Passthrough
	// ------------------------------------------------------------------------

	// The filepath of an Auto Egress: a name of its own for every participant and
	// recording
	private static final String AUTO_FILEPATH = "passthrough/{room_name}/{publisher_identity}-{time}";
	// A file name an Auto Egress gives, without the suffix of the screen file or of
	// a single track's file
	private static final String AUTO_FILE_NAME = "-\\d{4}-\\d{2}-\\d{2}T\\d{6}";

	@Test
	@DisplayName("Auto Egress records every participant who publishes")
	void autoEgressRecordsEveryParticipantTest() throws Exception {
		log.info("Participant Passthrough: Auto Egress records every participant who publishes");
		String room = uniqueRoom("auto");
		createRoomWithAutoPassthrough(room, AUTO_FILEPATH);
		List<String> egresses = new ArrayList<>();

		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String aliceEgress = waitForAutoEgress(room, "alice", egresses);
		// carol joins without publishing, and dave never publishes
		Publisher carol = addPublisherInstance(alice.user, room, "carol", "vp8", true, false, false);
		addPublisherInstance(alice.user, room, "dave", "vp8", true, false, false);
		Thread.sleep(3000);
		Publisher bob = addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		long bobJoined = System.currentTimeMillis();
		String bobEgress = waitForAutoEgress(room, "bob", egresses);
		Thread.sleep(2000);
		// a participant is recorded from their first track, not from joining
		Assertions.assertEquals(List.of("alice", "bob"), recordedIdentities(room),
				"Only the participants who publish are recorded: " + roomEgresses(room));
		carol.addAudio();
		String carolEgress = waitForAutoEgress(room, "carol", egresses);
		Thread.sleep(6000);
		// a recording ends when its participant leaves, the others when the room ends
		bob.leave();
		JsonObject bobInfo = waitUntilEgressStatus(bobEgress, "EGRESS_COMPLETE", 40);
		long bobLeft = System.currentTimeMillis();
		Assertions.assertEquals("EGRESS_ACTIVE", status(getEgress(aliceEgress)), "Alice's recording goes on");
		Thread.sleep(3000);
		deleteRoom(room);
		JsonObject aliceInfo = waitUntilEgressStatus(aliceEgress, "EGRESS_COMPLETE", 40);
		JsonObject carolInfo = waitUntilEgressStatus(carolEgress, "EGRESS_COMPLETE", 40);
		Assertions.assertEquals(List.of("alice", "bob", "carol"), recordedIdentities(room),
				"One recording per participant who published: " + roomEgresses(room));

		Recordings aliceRecordings = autoRecordings(aliceInfo, room, "alice");
		Recordings bobRecordings = autoRecordings(bobInfo, room, "bob");
		Recordings carolRecordings = autoRecordings(carolInfo, room, "carol");
		for (Recordings recordings : List.of(aliceRecordings, bobRecordings)) {
			recordings.assertFiles("camera");
			Recording camera = recordings.camera();
			camera.assertFinalized();
			camera.assertTracks("audio:opus", "video:vp8");
			camera.assertHealthy();
			camera.assertStartTogether();
			camera.assertAvSync(5);
		}
		carolRecordings.assertFiles("camera");
		Recording carolFile = carolRecordings.camera();
		carolFile.assertFinalized();
		carolFile.assertTracks("audio:opus");
		carolFile.assertHealthy();
		carolFile.audio(0).assertMarkers(5);

		// bob's file lies inside alice's on the wall clock, from his joining to his
		// leaving
		double bobStart = bobRecordings.startOffset("camera", aliceRecordings, "camera");
		double bobEnd = bobStart + bobRecordings.camera().duration;
		double expectedEnd = bobStart + (bobLeft - bobJoined) / 1000.0;
		Assertions.assertTrue(bobStart >= 2.5 && bobEnd <= aliceRecordings.camera().duration - 2, String.format(
				Locale.ROOT, "Bob's file must start at least 2.5 s after alice's and end at least 2 s before it: %.2f s to"
						+ " %.2f s of %.2f s",
				bobStart, bobEnd, aliceRecordings.camera().duration));
		Assertions.assertTrue(bobEnd <= expectedEnd + 1, String.format(Locale.ROOT,
				"Bob's file must end when he leaves: at %.2f s, he left at %.2f s at the latest", bobEnd, expectedEnd));
		// and every file lines up with the others: what each participant sent at the
		// same instant is at the same instant of the room
		Recordings.assertAvSyncAcross(aliceRecordings, "camera", bobRecordings, "camera", 5);
		Recordings.assertAvSyncAcross(bobRecordings, "camera", aliceRecordings, "camera", 5);
		Recordings.assertAvSyncAcross(carolRecordings, "camera", aliceRecordings, "camera", 5);
		Recordings.assertAvSyncAcross(carolRecordings, "camera", bobRecordings, "camera", 3);
	}

	@Test
	@DisplayName("Auto Egress records a participant who joins again in a new recording")
	void autoEgressParticipantJoinsAgainTest() throws Exception {
		log.info("Participant Passthrough: Auto Egress records a participant who joins again in a new recording");
		String room = uniqueRoom("auto-again");
		createRoomWithAutoPassthrough(room, AUTO_FILEPATH);
		List<String> egresses = new ArrayList<>();

		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String aliceEgress = waitForAutoEgress(room, "alice", egresses);
		Publisher bob = addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		String firstEgress = waitForAutoEgress(room, "bob", egresses);
		Thread.sleep(8000);
		bob.leave();
		JsonObject first = waitUntilEgressStatus(firstEgress, "EGRESS_COMPLETE", 40);
		Thread.sleep(3000);
		addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		String secondEgress = waitForAutoEgress(room, "bob", egresses);
		Thread.sleep(8000);
		deleteRoom(room);
		JsonObject aliceInfo = waitUntilEgressStatus(aliceEgress, "EGRESS_COMPLETE", 40);
		JsonObject second = waitUntilEgressStatus(secondEgress, "EGRESS_COMPLETE", 40);
		Assertions.assertEquals(List.of("alice", "bob", "bob"), recordedIdentities(room),
				"Bob's two sessions must be two recordings: " + roomEgresses(room));

		Recordings aliceRecordings = autoRecordings(aliceInfo, room, "alice");
		Recordings firstRecordings = autoRecordings(first, room, "bob");
		Recordings secondRecordings = autoRecordings(second, room, "bob");
		for (Recordings recordings : List.of(aliceRecordings, firstRecordings, secondRecordings)) {
			recordings.assertFiles("camera");
			Recording camera = recordings.camera();
			camera.assertFinalized();
			camera.assertTracks("audio:opus", "video:vp8");
			camera.assertHealthy();
			camera.assertStartTogether();
			// each of bob's 8 s sessions: the start gate may hold the first 2 s of an
			// Opus/DTX track (see assertStartTogether)
			camera.assertAvSync(recordings == aliceRecordings ? 5 : 4);
		}
		Assertions.assertTrue(Collections.disjoint(firstRecordings.keys, secondRecordings.keys),
				"Each recording of bob must have files of its own: " + firstRecordings.keys + " and "
						+ secondRecordings.keys);
		// the second starts after the first ended, at least the 3 s bob was away
		double gap = secondRecordings.startOffset("camera", firstRecordings, "camera")
				- firstRecordings.camera().duration;
		Assertions.assertTrue(gap >= 2.5, String.format(Locale.ROOT,
				"Bob's second recording must start at least 2.5 s after the first ends, not %.2f s", gap));
		Recordings.assertAvSyncAcross(aliceRecordings, "camera", firstRecordings, "camera", 4);
		Recordings.assertAvSyncAcross(aliceRecordings, "camera", secondRecordings, "camera", 5);
		Recordings.assertAvSyncAcross(secondRecordings, "camera", aliceRecordings, "camera", 5);
	}

	@ParameterizedTest(name = "Auto Egress {0} keeps one recording of a participant across a full reconnection")
	@ValueSource(strings = { "PASSTHROUGH", "H264_720P_60" })
	void autoEgressFullReconnectionTest(String preset) throws Exception {
		log.info("Auto Egress {}: one recording of a participant across a full reconnection", preset);
		String room = uniqueRoom("auto-reconnect");
		createRoomWithAutoEgress(room, preset, AUTO_FILEPATH);

		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = waitForAutoEgress(room, "alice", new ArrayList<>(), preset);
		Thread.sleep(5000);
		// the new session used to start a second recording of alice while the first
		// one went on recording her: she must be recorded once
		alice.fullReconnect();
		Thread.sleep(8000);
		Assertions.assertEquals(List.of("alice"), recordedIdentities(room),
				"A full reconnection must not start a second recording: " + roomEgresses(room));
		Assertions.assertEquals("EGRESS_ACTIVE", status(getEgress(egressId)), "The recording goes on");
		deleteRoom(room);

		// the one recording follows alice to the end: flashes and beeps in its last 2.5 s
		JsonObject info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
		Recording file = Recording.analyze(downloadRecording(info));
		for (FileTrack track : List.of(file.video(0), file.audio(0))) {
			double last = track.markers.isEmpty() ? -1 : track.markers.get(track.markers.size() - 1);
			Assertions.assertTrue(last > file.duration - 2.5, String.format(Locale.ROOT,
					"The %s of the recording (%.1f s) must have alice's markers until its end: %s", track.type,
					file.duration, track.markers));
		}
		if ("PASSTHROUGH".equals(preset)) {
			// the camera file goes on with the tracks of the new session
			Recordings recordings = autoRecordings(info, room, "alice");
			recordings.assertFiles("camera");
			Recording camera = recordings.camera();
			camera.assertFinalized();
			camera.assertTracks("audio:opus", "video:vp8");
			camera.assertHealthy();
			camera.assertAvSync(8);
			for (String kind : List.of("audio", "video")) {
				Assertions.assertEquals(2, trackIds(manifestTrack(recordings.manifest, "camera", kind)).size(),
						"The " + kind + " track before and after the reconnection, in the camera file: "
								+ recordings.manifest);
			}
		}
	}

	@Test
	@DisplayName("Auto Egress without a file name names every file after its participant")
	void autoEgressDefaultFileNamesTest() throws Exception {
		log.info("Participant Passthrough: Auto Egress without a file name");
		String room = uniqueRoom("auto-names");
		// a directory: the egress names the files
		String directory = "passthrough/" + room + "/";
		createRoomWithAutoPassthrough(room, directory);
		List<String> egresses = new ArrayList<>();

		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String aliceEgress = waitForAutoEgress(room, "alice", egresses);
		addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		String bobEgress = waitForAutoEgress(room, "bob", egresses);
		// long enough for 4 A/V pairs after the start gate (see assertStartTogether)
		Thread.sleep(8000);
		deleteRoom(room);

		Map<String, Recordings> recordings = new LinkedHashMap<>();
		recordings.put("alice", getRecordings(waitUntilEgressStatus(aliceEgress, "EGRESS_COMPLETE", 40)));
		recordings.put("bob", getRecordings(waitUntilEgressStatus(bobEgress, "EGRESS_COMPLETE", 40)));
		for (Map.Entry<String, Recordings> entry : recordings.entrySet()) {
			Recordings r = entry.getValue();
			r.assertFiles("camera");
			String key = r.keyOf.get("camera");
			// "{publisher_identity}-{time}", as a transcoding Participant Egress names it:
			// a name of the room alone would be the same for participants who start
			// publishing in the same second
			Assertions.assertTrue(
					Pattern.matches(Pattern.quote(directory + entry.getKey()) + AUTO_FILE_NAME + "\\.webm", key),
					"The file of " + entry.getKey() + " must be named after them, in the directory: " + key);
			Assertions.assertEquals(entry.getKey(), r.manifest.get("publisher_identity").getAsString(),
					"Manifest: " + r.manifest);
			r.camera().assertFinalized();
			r.camera().assertTracks("audio:opus", "video:vp8");
			r.camera().assertAvSync(4);
		}
	}

	@Test
	@DisplayName("Auto Egress lines up participants in different browsers")
	void autoEgressAcrossBrowsersTest() throws Exception {
		log.info("Participant Passthrough: Auto Egress lines up participants in different browsers");
		String room = uniqueRoom("auto-browsers");
		createRoomWithAutoPassthrough(room, AUTO_FILEPATH);
		List<String> egresses = new ArrayList<>();

		// two browsers, two page clocks: they share the host's clock only
		joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String aliceEgress = waitForAutoEgress(room, "alice", egresses);
		joinPublisher("firefox", room, "bob", "vp8", true, true, true);
		String bobEgress = waitForAutoEgress(room, "bob", egresses);
		Thread.sleep(10000);
		deleteRoom(room);

		Recordings alice = autoRecordings(waitUntilEgressStatus(aliceEgress, "EGRESS_COMPLETE", 40), room, "alice");
		Recordings bob = autoRecordings(waitUntilEgressStatus(bobEgress, "EGRESS_COMPLETE", 40), room, "bob");
		for (Recordings recordings : List.of(alice, bob)) {
			recordings.assertFiles("camera");
			recordings.camera().assertFinalized();
			recordings.camera().assertTracks("audio:opus", "video:vp8");
			recordings.camera().assertHealthy();
			recordings.camera().assertAvSync(6);
		}
		Recordings.assertAvSyncAcross(alice, "camera", bob, "camera", 6);
		Recordings.assertAvSyncAcross(bob, "camera", alice, "camera", 6);
	}

	@Test
	@DisplayName("Auto Egress: the room rebuilt from the recordings of its participants")
	void autoEgressRoomRebuiltTest() throws Exception {
		log.info("Participant Passthrough: the room rebuilt from the Auto Egress recordings of its participants");
		String room = uniqueRoom("auto-rebuilt");
		createRoomWithAutoPassthrough(room, AUTO_FILEPATH);
		List<String> egresses = new ArrayList<>();

		// alice from the start; bob later, who shares his screen for a while and
		// leaves; carol, with H.264 (a Matroska file), last
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		long aliceJoined = System.currentTimeMillis();
		String aliceEgress = waitForAutoEgress(room, "alice", egresses);
		Thread.sleep(3000);
		Publisher bob = addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		long bobJoined = System.currentTimeMillis();
		String bobEgress = waitForAutoEgress(room, "bob", egresses);
		Thread.sleep(3000);
		bob.addScreen();
		Thread.sleep(3000);
		addPublisherInstance(alice.user, room, "carol", "h264", true, true, true);
		long carolJoined = System.currentTimeMillis();
		String carolEgress = waitForAutoEgress(room, "carol", egresses);
		Thread.sleep(4000);
		bob.unpublishScreen();
		Thread.sleep(2000);
		bob.leave();
		Thread.sleep(4000);
		deleteRoom(room);

		Recordings aliceRecordings = autoRecordings(waitUntilEgressStatus(aliceEgress, "EGRESS_COMPLETE", 40), room,
				"alice");
		Recordings bobRecordings = autoRecordings(waitUntilEgressStatus(bobEgress, "EGRESS_COMPLETE", 40), room, "bob");
		Recordings carolRecordings = autoRecordings(waitUntilEgressStatus(carolEgress, "EGRESS_COMPLETE", 40), room,
				"carol");
		aliceRecordings.assertFiles("camera");
		bobRecordings.assertFiles("camera", "screen");
		carolRecordings.assertFiles("camera");
		for (Recording camera : List.of(aliceRecordings.camera(), bobRecordings.camera(), carolRecordings.camera())) {
			camera.assertFinalized();
			camera.assertHealthy();
			camera.assertStartTogether();
			camera.assertAvSync(4);
		}
		carolRecordings.camera().assertContainer("matroska");
		carolRecordings.camera().assertTracks("audio:opus", "video:h264");
		Recording screen = bobRecordings.screen();
		screen.assertFinalized();
		screen.assertTracks("video:vp8");
		screen.assertHealthy();

		// every file lines up with the others on the wall clock of the manifests
		Recordings.assertAvSyncAcross(aliceRecordings, "camera", bobRecordings, "camera", 5);
		Recordings.assertAvSyncAcross(bobRecordings, "camera", aliceRecordings, "camera", 5);
		Recordings.assertAvSyncAcross(aliceRecordings, "camera", bobRecordings, "screen", 3);
		Recordings.assertAvSyncAcross(aliceRecordings, "camera", carolRecordings, "camera", 4);
		Recordings.assertAvSyncAcross(carolRecordings, "camera", aliceRecordings, "camera", 4);
		Recordings.assertAvSyncAcross(carolRecordings, "camera", bobRecordings, "camera", 2);

		// The room on one timeline: it starts with the first file
		long roomStart = Math.min(aliceRecordings.fileStart("camera"),
				Math.min(bobRecordings.fileStart("camera"), carolRecordings.fileStart("camera")));
		RoomFile aliceCamera = roomFile(aliceRecordings, "camera", roomStart);
		RoomFile bobCamera = roomFile(bobRecordings, "camera", roomStart);
		RoomFile bobScreen = roomFile(bobRecordings, "screen", roomStart);
		RoomFile carolCamera = roomFile(carolRecordings, "camera", roomStart);
		List<RoomFile> cells = List.of(aliceCamera, bobCamera, bobScreen, carolCamera);
		List<RoomFile> voices = List.of(aliceCamera, bobCamera, carolCamera);
		double duration = cells.stream().mapToDouble(RoomFile::end).max().orElseThrow();
		log.info("The room on one timeline ({} s): {}", String.format(Locale.ROOT, "%.3f", duration),
				cells.stream().map(f -> String.format(Locale.ROOT, "%s %.3f-%.3f s", f.name(), f.start(), f.end()))
						.collect(Collectors.joining(", ")));
		// each participant joins when the test made them join, give or take the time
		// the egress takes to start recording them
		Assertions.assertEquals(0, aliceCamera.start(), 0.001, "Alice's file starts the room");
		Assertions.assertEquals((bobJoined - aliceJoined) / 1000.0, bobCamera.start(), 3,
				"Bob's file starts when he joined");
		Assertions.assertEquals((carolJoined - aliceJoined) / 1000.0, carolCamera.start(), 3,
				"Carol's file starts when she joined");

		assertRoomRebuilt(cells, voices, duration);
	}

	/**
	 * Rebuilds a room from the files of its participants (rebuildRoom) and checks
	 * the result: it decodes without errors and lasts as long as the room, every
	 * cell shows its file, frame by frame, where its manifest puts it and is black
	 * outside it, and every cell is in sync with the voices of everyone.
	 */
	private void assertRoomRebuilt(List<RoomFile> cells, List<RoomFile> voices, double duration) throws Exception {
		Path rebuilt = rebuildRoom(cells, voices, duration);
		Recording whole = Recording.analyze(rebuilt);
		whole.assertDecodesWithoutErrors();
		Assertions.assertEquals(duration, whole.duration, 0.3, "The rebuilt room lasts as long as the room");
		for (int i = 0; i < cells.size(); i++) {
			RoomFile file = cells.get(i);
			// the picture of each file in its cell, where its manifest puts it, and in
			// sync with the voices of everyone
			Recording cell = Recording.analyze(cellOf(rebuilt, i));
			FileTrack video = cell.video(0);
			FileTrack original = file.recording().video(0);
			Assertions.assertFalse(video.bar.isEmpty(), "The " + file.name() + " cell shows nothing: " + video);
			// every frame of the cell shows what the file shows at that instant of the
			// room: its placement (time minus the page time it shows) is the file's plus
			// where the file starts in the room. Placements are the lowest in the
			// BAR_WINDOW_S around each frame, which leaves out how long the grid holds a
			// frame (until the file's next one) and how late the page drew it
			List<double[]> frames = original.steadyPlacements();
			double from = file.start() + original.firstPacketTime() + BAR_WINDOW_S;
			double to = file.start() + original.lastPacketTime() - BAR_WINDOW_S;
			List<String> misplaced = new ArrayList<>();
			int compared = 0;
			double lowest = Double.MAX_VALUE;
			double highest = -Double.MAX_VALUE;
			int k = 0;
			for (double[] shown : video.steadyPlacements()) {
				double t = shown[0];
				if (t < from || t > to) {
					continue;
				}
				double u = t - file.start();
				while (k + 1 < frames.size()
						&& Math.abs(frames.get(k + 1)[0] - u) <= Math.abs(frames.get(k)[0] - u)) {
					k++;
				}
				if (Math.abs(frames.get(k)[0] - u) > 0.1) {
					continue; // a flash, or a hole in the file
				}
				compared++;
				double offset = shown[1] - (file.start() * 1000 + frames.get(k)[1]);
				lowest = Math.min(lowest, offset);
				highest = Math.max(highest, offset);
				if (Math.abs(offset) > ROOM_CELL_TOLERANCE_MS) {
					misplaced.add(String.format(Locale.ROOT, "%.3f s: %+.0f ms", t, offset));
				}
			}
			long expected = frames.stream().filter(f -> f[0] + file.start() >= from && f[0] + file.start() <= to)
					.count();
			Assertions.assertTrue(compared >= 0.6 * expected && compared >= 10 && misplaced.isEmpty(), String.format(
					Locale.ROOT,
					"The %s cell must show its file from %.2f s of the room, frame by frame: %d frames of the cell"
							+ " compared (the file has %d), misplaced by more than %.0f ms: %s",
					file.name(), file.start(), compared, expected, ROOM_CELL_TOLERANCE_MS, misplaced));
			// from the file's first picture to its last one: ffmpeg rebuilds the filter
			// graph whenever a file changes size (the layer the SFU forwards), and each
			// cell lost its frames until then unless that is disabled (rebuildRoom)
			double[] first = { video.bar.get(0)[0], file.start() + original.bar.get(0)[0] };
			double[] last = { video.bar.get(video.bar.size() - 1)[0],
					file.start() + original.bar.get(original.bar.size() - 1)[0] };
			Assertions.assertTrue(Math.abs(first[0] - first[1]) <= 0.15 && Math.abs(last[0] - last[1]) <= 0.15,
					String.format(Locale.ROOT,
							"The %s cell must show its file from %.2f s to %.2f s of the room: it shows it from %.2f s to"
									+ " %.2f s",
							file.name(), first[1], last[1], first[0], last[0]));
			// and nothing before the file starts or after it ends
			for (double t : new double[] { file.start() - 0.5, file.end() + 0.5 }) {
				if (t > 0.5 && t < duration - 0.5) {
					Assertions.assertNull(video.pageTimeAt(t), String.format(Locale.ROOT,
							"The %s cell must be black at %.2f s of the room, outside its file (%.2f s to %.2f s)",
							file.name(), t, file.start(), file.end()));
				}
			}
			log.info("Rebuilt room, the {} cell: {} frames in place, {} to {} ms from where its file puts them",
					file.name(), compared, String.format(Locale.ROOT, "%+.0f", lowest),
					String.format(Locale.ROOT, "%+.0f", highest));
			// The grid shows the last frame of a file until its next one. So the cell's
			// page time is taken from its steady placement, which a frame shown for longer
			// does not move, and a beep in a hole of the file is left out: the cell shows a
			// still picture then (seen: Chrome drew nothing for 0.9 s when a screen share
			// started on a slow machine)
			List<double[]> pairs = new ArrayList<>();
			int inHoles = 0;
			for (double beep : Recording.markersOf(cell.ofType("audio"))) {
				Double page = video.steadyPageTimeAt(beep);
				if (page != null && original.pageTimeAt(beep - file.start()) != null) {
					pairs.add(new double[] { beep, page - Math.rint(page / 1000) * 1000 });
				} else if (page != null) {
					inHoles++;
				}
			}
			cell.assertAvSync(pairs, 3);
			log.info("Rebuilt room, the {} cell against everyone's voices: {} A/V pairs, {} beeps in holes of the file",
					file.name(), pairs.size(), inHoles);
		}
	}

	// ------------------------------------------------------------------------
	// Room Composite with Participant Passthrough: StartRoomCompositeEgress with
	// layout PARTICIPANT_PASSTHROUGH records the Room as Participant Passthrough
	// files, one set per participant, instead of one composited file. It is one
	// egress, as any Room Composite: the participants' recordings run inside it,
	// are no egresses of their own and only show in its file_results and manifest
	// ------------------------------------------------------------------------

	private static final String ROOM_PASSTHROUGH_LAYOUT = "PARTICIPANT_PASSTHROUGH";

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH: the room must exist")
	void roomCompositePassthroughRoomNotFoundTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH: the room must exist");
		TwirpException e = Assertions.assertThrows(TwirpException.class,
				() -> startRoomPassthrough(uniqueRoom("rcp-none"), AUTO_FILEPATH));
		Assertions.assertEquals(404, e.httpStatus, "A room that does not exist: " + e.getMessage());
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH: what it cannot honour is refused")
	void roomCompositePassthroughRejectsTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH: what it cannot honour is refused");
		String room = uniqueRoom("rcp-rejects");
		createRoom(room, 0);
		String path = AUTO_FILEPATH;
		String rtmp = "rtmp://localhost:1935/live/rcp";

		JsonObject mp4 = roomPassthroughRequest(room, path);
		mp4.getAsJsonArray("file_outputs").get(0).getAsJsonObject().addProperty("file_type", "MP4");
		assertRejected("StartRoomCompositeEgress", mp4, "invalid field");

		JsonObject twoFiles = roomPassthroughRequest(room, path);
		twoFiles.getAsJsonArray("file_outputs").add(fileOutput("other/{publisher_identity}"));
		assertRejected("StartRoomCompositeEgress", twoFiles, "invalid field");

		JsonObject fileAndStream = roomPassthroughRequest(room, path);
		fileAndStream.add("stream_outputs", streamOutputs(rtmp));
		assertRejected("StartRoomCompositeEgress", fileAndStream, "invalid field");

		JsonObject segments = roomPassthroughRequest(room, path);
		segments.remove("file_outputs");
		JsonObject segmentOutput = new JsonObject();
		segmentOutput.addProperty("filename_prefix", "passthrough/" + room + "/{publisher_identity}");
		JsonArray segmentOutputs = new JsonArray();
		segmentOutputs.add(segmentOutput);
		segments.add("segment_outputs", segmentOutputs);
		assertRejected("StartRoomCompositeEgress", segments, "invalid field");

		JsonObject images = roomPassthroughRequest(room, path);
		JsonObject imageOutput = new JsonObject();
		imageOutput.addProperty("capture_interval", 5);
		imageOutput.addProperty("filename_prefix", "passthrough/" + room + "/{publisher_identity}");
		JsonArray imageOutputs = new JsonArray();
		imageOutputs.add(imageOutput);
		images.add("image_outputs", imageOutputs);
		assertRejected("StartRoomCompositeEgress", images, "invalid field");

		for (String flag : List.of("audio_only", "video_only")) {
			JsonObject request = roomPassthroughRequest(room, path);
			request.addProperty(flag, true);
			assertRejected("StartRoomCompositeEgress", request, "invalid field");
		}

		JsonObject customBaseUrl = roomPassthroughRequest(room, path);
		customBaseUrl.addProperty("custom_base_url", "https://localhost/template");
		assertRejected("StartRoomCompositeEgress", customBaseUrl, "invalid field");

		JsonObject advanced = roomPassthroughRequest(room, path);
		JsonObject encoding = new JsonObject();
		encoding.addProperty("width", 640);
		advanced.add("advanced", encoding);
		assertRejected("StartRoomCompositeEgress", advanced, "invalid field");

		// one file for everyone would be overwritten by each participant
		assertRejected("StartRoomCompositeEgress", roomPassthroughRequest(room, "passthrough/" + room + "/room.webm"),
				"invalid field");

		// a preset other than PASSTHROUGH promises a transcoding that never happens
		JsonObject preset = roomPassthroughRequest(room, path);
		preset.addProperty("preset", "H264_720P_30");
		assertRejected("StartRoomCompositeEgress", preset, "invalid field");
		JsonObject templatePreset = roomPassthroughTemplateRequest(room, path);
		templatePreset.addProperty("preset", "H264_1080P_30");
		assertRejected("StartEgress", templatePreset, "invalid field");
		JsonObject templateAdvanced = roomPassthroughTemplateRequest(room, path);
		JsonObject templateEncoding = new JsonObject();
		templateEncoding.addProperty("width", 640);
		templateAdvanced.add("advanced", templateEncoding);
		assertRejected("StartEgress", templateAdvanced, "invalid field");

		JsonObject templateStream = roomPassthroughTemplateRequest(room, path);
		JsonObject stream = new JsonObject();
		stream.add("stream", streamOutputs(rtmp).get(0));
		templateStream.add("outputs", new JsonArray());
		templateStream.getAsJsonArray("outputs").add(stream);
		assertRejected("StartEgress", templateStream, "invalid field");

		Assertions.assertTrue(roomEgresses(room).isEmpty(), "No egress must have been started: " + roomEgresses(room));
		deleteRoom(room);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH waits for the first participant who publishes")
	void roomCompositePassthroughWaitsForFirstPublisherTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH waits for the first participant who publishes");
		String room = uniqueRoom("rcp-waits");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, false, false);
		// the PASSTHROUGH preset is taken as no preset at all
		JsonObject request = roomPassthroughRequest(room, AUTO_FILEPATH);
		request.addProperty("preset", "PASSTHROUGH");
		JsonObject response = egressApi("StartRoomCompositeEgress", request);
		String egressId = response.get("egress_id").getAsString();
		// the response: a Room Composite that is starting, with no files yet, as no
		// participant has any, and no browser
		Assertions.assertEquals("EGRESS_STARTING", status(response), "The response: " + response);
		Assertions.assertTrue(fileNames(response).isEmpty(), "No files at the start: " + response);
		Assertions.assertEquals(ROOM_PASSTHROUGH_LAYOUT,
				response.getAsJsonObject("room_composite").get("layout").getAsString(), "The request: " + response);
		Assertions.assertEquals("EGRESS_SOURCE_TYPE_SDK", response.get("source_type").getAsString(),
				"No browser: " + response);
		// starting, with no time limit, while there is nothing to record
		Thread.sleep(6000);
		JsonObject info = getEgress(egressId);
		Assertions.assertEquals("EGRESS_STARTING", status(info), "Nobody publishes yet: " + info);
		Assertions.assertTrue(fileNames(info).isEmpty(), "No files yet: " + info);
		// the first file is the start signal
		alice.addAudio();
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "alice")), "get alice's file");
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		deleteRoom(room);
		waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH records every participant who publishes, from then on")
	void roomCompositePassthroughRecordsFromNowOnTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH records every participant who publishes, from then on");
		String room = uniqueRoom("rcp");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		Publisher bob = addPublisherInstance(alice.user, room, "bob", "vp8", true, false, false);
		Thread.sleep(4000);
		long requested = System.currentTimeMillis();
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();

		// alice at once, being already a publisher: her camera file
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "alice")), "get alice's file");
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(3000);
		JsonObject info = getEgress(egressId);
		Assertions.assertTrue(fileNames(info).stream().allMatch(isFileOf(room, "alice")),
				"Only who publishes is recorded: " + fileNames(info));
		assertOnlyEgress(room, egressId);
		// bob from his first track, carol as soon as she joins and publishes, each
		// added to the same egress's files as they are created
		bob.addAudio();
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "bob")), "get bob's file");
		addPublisherInstance(alice.user, room, "carol", "vp8", true, true, true);
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "carol")), "get carol's file");
		// long enough for carol's file to have 4 beeps after its first 2 s (the start gate)
		Thread.sleep(9000);
		// one egress in the API: the participants' recordings are not egresses
		assertOnlyEgress(room, egressId);
		// the room ends it
		deleteRoom(room);
		info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
		assertFilesComplete(info);

		Map<String, Recordings> recordings = roomRecordings(info);
		Assertions.assertEquals(List.of("alice", "bob", "carol"), new ArrayList<>(recordings.keySet()),
				"The participants recorded: " + fileNames(info));
		for (String identity : List.of("alice", "carol")) {
			Recordings r = recordings.get(identity);
			r.assertFiles("camera");
			r.camera().assertFinalized();
			r.camera().assertTracks("audio:opus", "video:vp8");
			r.camera().assertHealthy();
			r.camera().assertAvSync(4);
		}
		recordings.get("bob").assertFiles("camera");
		recordings.get("bob").camera().assertTracks("audio:opus");
		// alice is recorded from the request on, not from when she started publishing
		double afterRequest = (recordings.get("alice").fileStart("camera") / 1e6 - requested) / 1000.0;
		Assertions.assertTrue(afterRequest > -0.5, String.format(Locale.ROOT,
				"Alice's file must start with the request, not %.2f s before it", -afterRequest));
		// one timeline: what each participant sent at the same instant is at the same
		// instant of the room
		Recordings.assertAvSyncAcross(recordings.get("alice"), "camera", recordings.get("carol"), "camera", 4);
		Recordings.assertAvSyncAcross(recordings.get("bob"), "camera", recordings.get("alice"), "camera", 4);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH updates its files in real time")
	void roomCompositePassthroughFilesInRealTimeTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH updates its files in real time");
		String room = uniqueRoom("rcp-files");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		Publisher bob = addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 2, "be alice's and bob's camera files");
		Thread.sleep(3000);

		// a screen share adds a file
		bob.addScreen();
		JsonObject info = waitForFiles(egressId,
				names -> names.stream().anyMatch(n -> isFileOf(room, "bob").test(n) && n.contains("-screen.")),
				"get bob's screen file");
		Assertions.assertEquals(3, fileNames(info).size(), "Files: " + fileNames(info));
		// a republished microphone continues alice's camera file: no new file
		alice.unpublishAudio();
		Thread.sleep(1500);
		alice.addAudio();
		Thread.sleep(3000);
		Assertions.assertEquals(3, fileNames(getEgress(egressId)).size(),
				"A republished track continues its file: " + fileNames(getEgress(egressId)));
		// bob leaves: his files stay, completed, while the egress goes on
		bob.leave();
		long deadline = System.currentTimeMillis() + 30000;
		while (!bobFilesComplete(getEgress(egressId), room) && System.currentTimeMillis() < deadline) {
			Thread.sleep(500);
		}
		info = getEgress(egressId);
		Assertions.assertTrue(bobFilesComplete(info, room), "Bob's files must be completed when he leaves: " + info);
		Assertions.assertEquals("EGRESS_ACTIVE", status(info), "The egress goes on: " + info);
		Assertions.assertEquals(3, fileNames(info).size(), "Files are never removed: " + fileNames(info));
		// alice leaves and joins again: files of their own for her new stay
		List<String> before = fileNames(info);
		alice.leave();
		Thread.sleep(2000);
		addPublisherInstance(alice.user, room, "alice", "vp8", true, true, true);
		info = waitForFiles(egressId, names -> names.size() == 4, "get alice's second stay");
		Assertions.assertEquals(before, fileNames(info).subList(0, 3), "Files keep their order: " + fileNames(info));
		Assertions.assertTrue(isFileOf(room, "alice").test(fileNames(info).get(3)),
				"Alice's new file: " + fileNames(info));
		Thread.sleep(3000);
		deleteRoom(room);
		info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
		Assertions.assertEquals(4, fileNames(info).size(), "Files: " + fileNames(info));
		assertFilesComplete(info);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH names the files after their participant")
	void roomCompositePassthroughDefaultNamesTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH names the files after their participant");
		String room = uniqueRoom("rcp-names");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		// a directory: the egress names each participant's files
		String directory = "passthrough/" + room + "/";
		String egressId = startRoomPassthrough(room, directory).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 2, "be alice's and bob's files");
		Thread.sleep(4000);
		stopEgress(egressId);
		JsonObject info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 30);
		for (String identity : List.of("alice", "bob")) {
			Assertions.assertTrue(fileNames(info).stream().anyMatch(
					name -> Pattern.matches(Pattern.quote(directory + identity) + AUTO_FILE_NAME + "\\.webm", name)),
					"A file named after " + identity + ", in the directory: " + fileNames(info));
		}
		deleteRoom(room);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH stopped before anyone publishes is aborted")
	void roomCompositePassthroughAbortedTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH stopped before anyone publishes is aborted");
		String room = uniqueRoom("rcp-aborted");
		createRoom(room, 0);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		Thread.sleep(4000);
		stopEgress(egressId);
		// as a Room Composite that never got anything to record
		JsonObject info = waitUntilEgressStatus(egressId, "EGRESS_ABORTED", 30);
		Assertions.assertEquals("Start signal not received", info.get("error").getAsString(), "The egress: " + info);
		Assertions.assertTrue(fileNames(info).isEmpty(), "No files: " + info);
		deleteRoom(room);
	}

	@Test
	@DisplayName("Stopping a Room Composite PARTICIPANT_PASSTHROUGH finalizes every participant's files")
	void roomCompositePassthroughStopTest() throws Exception {
		log.info("Stopping a Room Composite PARTICIPANT_PASSTHROUGH finalizes every participant's files");
		String room = uniqueRoom("rcp-stop");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		Publisher bob = addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 2, "be alice's and bob's files");
		Thread.sleep(6000);
		// the egress's own id, as any Room Composite
		stopEgress(egressId);
		JsonObject info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 30);
		// every file is finalized and uploaded, while alice and bob stay in the room
		assertFilesComplete(info);
		Map<String, Recordings> recordings = roomRecordings(info);
		for (String identity : List.of("alice", "bob")) {
			recordings.get(identity).assertFiles("camera");
			recordings.get(identity).camera().assertFinalized();
			recordings.get(identity).camera().assertHealthy();
		}
		// and nothing more is recorded: neither a new participant nor a new track
		addPublisherInstance(alice.user, room, "dave", "vp8", true, true, true);
		bob.addScreen();
		Thread.sleep(6000);
		Assertions.assertEquals(fileNames(info), fileNames(getEgress(egressId)), "Nothing after the stop");
		assertOnlyEgress(room, egressId);
		// as any ended egress
		TwirpException again = Assertions.assertThrows(TwirpException.class, () -> stopEgress(egressId));
		Assertions.assertEquals(412, again.httpStatus, "An ended egress cannot be stopped: " + again.getMessage());
		deleteRoom(room);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH does not keep its room alive")
	void roomCompositePassthroughDoesNotKeepRoomAliveTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH does not keep its room alive");
		String room = uniqueRoom("rcp-alive");
		createRoom(room, 2);
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 1, "be alice's file");
		Thread.sleep(4000);
		// alice leaves: the room, with nobody but the egress in it, closes after its
		// departure timeout, which ends the egress
		alice.leave();
		JsonObject info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
		assertFilesComplete(info);
		Assertions.assertFalse(roomExists(room), "The room must have closed");
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH continues a participant's files across a full reconnection")
	void roomCompositePassthroughFullReconnectionTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH continues a participant's files across a full reconnection");
		String room = uniqueRoom("rcp-reconnect");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 1, "be alice's file");
		Thread.sleep(5000);
		alice.fullReconnect();
		Thread.sleep(8000);
		JsonObject info = getEgress(egressId);
		Assertions.assertEquals(1, fileNames(info).size(), "The same file goes on: " + fileNames(info));
		Assertions.assertEquals("EGRESS_ACTIVE", status(info), "The egress goes on: " + info);
		deleteRoom(room);
		info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
		Recordings recordings = roomRecordings(info).get("alice");
		recordings.assertFiles("camera");
		recordings.camera().assertFinalized();
		recordings.camera().assertHealthy();
		recordings.camera().assertAvSync(8);
		for (String kind : List.of("audio", "video")) {
			Assertions.assertEquals(2, trackIds(manifestTrack(recordings.manifest, "camera", kind)).size(),
					"The " + kind + " track before and after the reconnection, in the camera file: "
							+ recordings.manifest);
		}
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH: no streams, and no layout to change")
	void roomCompositePassthroughUpdatesTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH: no streams, and no layout to change");
		String room = uniqueRoom("rcp-updates");
		joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 1, "be alice's file");
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		// it has no streams to add
		JsonObject updateStream = new JsonObject();
		updateStream.addProperty("egress_id", egressId);
		JsonArray urls = new JsonArray();
		urls.add("rtmp://localhost:1935/live/rcp");
		updateStream.add("add_output_urls", urls);
		TwirpException e = Assertions.assertThrows(TwirpException.class, () -> egressApi("UpdateStream", updateStream));
		Assertions.assertTrue(e.httpStatus >= 400 && e.httpStatus < 500, "Refused: " + e.getMessage());
		// the server accepts a new layout, which only sets the egress participant's
		// metadata: the egress ignores it
		JsonObject updateLayout = new JsonObject();
		updateLayout.addProperty("egress_id", egressId);
		updateLayout.addProperty("layout", "grid");
		egressApi("UpdateLayout", updateLayout);
		Thread.sleep(4000);
		JsonObject info = getEgress(egressId);
		Assertions.assertEquals("EGRESS_ACTIVE", status(info), "The egress goes on: " + info);
		Assertions.assertEquals(ROOM_PASSTHROUGH_LAYOUT, info.getAsJsonObject("room_composite").get("layout").getAsString(),
				"The request is the same: " + info);
		Assertions.assertEquals(1, fileNames(info).size(), "The same files: " + fileNames(info));
		deleteRoom(room);
		waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH is independent of other egresses")
	void roomCompositePassthroughIndependentEgressesTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH is independent of other egresses");
		String room = uniqueRoom("rcp-independent");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		// alice's own Participant Passthrough Egress, and two of these Room Composites
		String own = startParticipantRecording(room, "alice", "passthrough/" + room + "/own/alice");
		String first = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		String second = startRoomPassthrough(room, "passthrough/{room_name}/second/{publisher_identity}-{time}")
				.get("egress_id").getAsString();
		waitUntilEgressStatus(own, "EGRESS_ACTIVE", 20);
		waitForFiles(first, names -> names.size() == 1, "be alice's file");
		waitForFiles(second, names -> names.size() == 1, "be alice's file");
		Assertions.assertEquals(3, roomEgresses(room).size(), "Three egresses: " + roomEgresses(room));
		Thread.sleep(3000);
		// stopping one leaves the others recording
		stopEgress(first);
		waitUntilEgressStatus(first, "EGRESS_COMPLETE", 30);
		Assertions.assertEquals("EGRESS_ACTIVE", status(getEgress(second)), "The second Room Composite goes on");
		Assertions.assertEquals("EGRESS_ACTIVE", status(getEgress(own)), "Alice's own egress goes on");
		// a newcomer is recorded by the one still active
		addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		waitForFiles(second, names -> names.stream().anyMatch(n -> n.contains("/second/bob-")), "get bob's file");
		Thread.sleep(3000);
		Assertions.assertEquals(1, fileNames(getEgress(first)).size(), "The stopped one records nobody more");
		stopEgress(second);
		stopEgress(own);
		waitUntilEgressStatus(second, "EGRESS_COMPLETE", 30);
		waitUntilEgressStatus(own, "EGRESS_COMPLETE", 30);
		deleteRoom(room);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH: the room rebuilt from its files")
	void roomCompositePassthroughRoomRebuiltTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH: the room rebuilt from its files");
		String room = uniqueRoom("rcp-rebuilt");
		// the recording starts in the middle of the meeting...
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		Publisher bob = addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		Thread.sleep(3000);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 2, "be alice's and bob's files");
		Thread.sleep(3000);
		bob.addScreen();
		Thread.sleep(3000);
		addPublisherInstance(alice.user, room, "carol", "h264", true, true, true);
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "carol")), "get carol's file");
		Thread.sleep(4000);
		bob.unpublishScreen();
		Thread.sleep(2000);
		bob.leave();
		Thread.sleep(3000);
		// ...and stops before the meeting ends: its files and its manifest are all it
		// takes to rebuild the room
		stopEgress(egressId);
		JsonObject info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
		deleteRoom(room);
		Map<String, Recordings> recordings = roomRecordings(info);
		recordings.get("bob").assertFiles("camera", "screen");
		recordings.get("carol").camera().assertTracks("audio:opus", "video:h264");

		long roomStart = Math.min(recordings.get("alice").fileStart("camera"),
				Math.min(recordings.get("bob").fileStart("camera"), recordings.get("carol").fileStart("camera")));
		RoomFile aliceCamera = roomFile(recordings.get("alice"), "camera", roomStart);
		RoomFile bobCamera = roomFile(recordings.get("bob"), "camera", roomStart);
		RoomFile carolCamera = roomFile(recordings.get("carol"), "camera", roomStart);
		List<RoomFile> cells = List.of(aliceCamera, bobCamera, roomFile(recordings.get("bob"), "screen", roomStart),
				carolCamera);
		double duration = cells.stream().mapToDouble(RoomFile::end).max().orElseThrow();
		// alice and bob, both publishing when it started, start the recording together
		Assertions.assertEquals(aliceCamera.start(), bobCamera.start(), 1.5,
				"Alice and bob are recorded from the start: " + aliceCamera + ", " + bobCamera);
		assertRoomRebuilt(cells, List.of(aliceCamera, bobCamera, carolCamera), duration);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH through StartEgress with a template")
	void roomCompositePassthroughStartEgressTemplateTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH through StartEgress with a template");
		String room = uniqueRoom("rcp-template");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = egressApi("StartEgress", roomPassthroughTemplateRequest(room, AUTO_FILEPATH))
				.get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "alice")), "get alice's file");
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "bob")), "get bob's file");
		assertOnlyEgress(room, egressId);
		Thread.sleep(4000);
		stopEgress(egressId);
		JsonObject info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 30);
		Assertions.assertEquals(2, fileNames(info).size(), "Files: " + fileNames(info));
		assertFilesComplete(info);
		deleteRoom(room);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH: audio first, H.264 later, one file that becomes Matroska")
	void roomCompositePassthroughAudioFirstThenH264Test() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH: audio first, H.264 later, one file that becomes Matroska");
		String room = uniqueRoom("rcp-audio-first");
		Publisher alice = joinPublisher("chrome", room, "alice", "h264", true, true, false);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		JsonObject info = waitForFiles(egressId, names -> names.size() == 1, "be alice's camera file");
		String webm = fileNames(info).get(0);
		Assertions.assertTrue(webm.endsWith(".webm"), "Opus alone fits WebM: " + webm);
		Thread.sleep(3000);
		// H.264 has no place in WebM: the same entry, its extension changed
		alice.addVideo();
		info = waitForFiles(egressId, names -> names.stream().anyMatch(n -> n.endsWith(".mkv")),
				"name alice's camera file .mkv");
		String mkv = webm.substring(0, webm.length() - ".webm".length()) + ".mkv";
		Assertions.assertEquals(List.of(mkv), fileNames(info), "The same entry, renamed: " + fileNames(info));
		Thread.sleep(8000);
		stopEgress(egressId);
		info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 30);
		Assertions.assertEquals(List.of(mkv), fileNames(info), "One file: " + fileNames(info));
		assertFilesComplete(info);
		Recordings recordings = roomRecordings(info).get("alice");
		recordings.assertFiles("camera");
		recordings.camera().assertFinalized();
		recordings.camera().assertTracks("audio:opus", "video:h264");
		recordings.camera().assertHealthy();
		deleteRoom(room);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH: a participant who only shares a screen")
	void roomCompositePassthroughScreenOnlyTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH: a participant who only shares a screen");
		String room = uniqueRoom("rcp-screen-only");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, false, false);
		alice.addScreen(true);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> !names.isEmpty(), "be alice's screen file");
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(8000);
		// the screen file alone: never a camera file, not even an empty one
		JsonObject info = getEgress(egressId);
		Assertions.assertEquals(1, fileNames(info).size(), "Files: " + fileNames(info));
		String screen = fileNames(info).get(0);
		Assertions.assertTrue(isFileOf(room, "alice").test(screen) && screen.contains("-screen."),
				"Alice's screen file: " + screen);
		stopEgress(egressId);
		info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 30);
		Assertions.assertEquals(List.of(screen), fileNames(info), "Files: " + fileNames(info));
		assertFilesComplete(info);
		Recordings recordings = roomRecordings(info).get("alice");
		recordings.assertFiles("screen");
		recordings.screen().assertFinalized();
		recordings.screen().assertTracks("audio:opus", "video:vp8");
		recordings.screen().assertHealthy();
		deleteRoom(room);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH started with its room (RoomEgress.room)")
	void roomCompositePassthroughRoomEgressTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH started with its room (RoomEgress.room)");
		String room = uniqueRoom("rcp-room-egress");
		createRoomWithRoomEgress(room, AUTO_FILEPATH);
		// the server starts it with the room, which nobody has joined yet
		long deadline = System.currentTimeMillis() + 20000;
		while (roomEgresses(room).isEmpty() && System.currentTimeMillis() < deadline) {
			Thread.sleep(250);
		}
		Assertions.assertEquals(1, roomEgresses(room).size(), "The room's egress: " + roomEgresses(room));
		JsonObject egress = roomEgresses(room).get(0);
		String egressId = egress.get("egress_id").getAsString();
		Assertions.assertEquals(ROOM_PASSTHROUGH_LAYOUT, egress.getAsJsonObject("room_composite").get("layout").getAsString(),
				"The room's egress: " + egress);
		Assertions.assertEquals("EGRESS_STARTING", status(getEgress(egressId)), "Nobody publishes yet");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "alice")), "get alice's file");
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "bob")), "get bob's file");
		assertOnlyEgress(room, egressId);
		Thread.sleep(4000);
		deleteRoom(room);
		JsonObject info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
		assertFilesComplete(info);
		Assertions.assertEquals(List.of("alice", "bob"), new ArrayList<>(roomRecordings(info).keySet()),
				"The participants recorded: " + fileNames(info));
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH: the manifest of whoever left, while it records")
	void roomCompositePassthroughManifestWhileActiveTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH: the manifest of whoever left, while it records");
		String room = uniqueRoom("rcp-manifest");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		Publisher bob = addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 2, "be alice's and bob's camera files");
		Thread.sleep(5000);
		// bob leaves: his stay is in the manifest, uploaded while the egress goes on
		bob.leave();
		long deadline = System.currentTimeMillis() + 30000;
		JsonObject info = getEgress(egressId);
		// the manifest is uploaded just after the stay's files are completed: wait for
		// its location, which the info always has, empty until then
		while (!(bobFilesComplete(info, room) && !manifestLocation(info).isEmpty())
				&& System.currentTimeMillis() < deadline) {
			Thread.sleep(500);
			info = getEgress(egressId);
		}
		Assertions.assertFalse(manifestLocation(info).isEmpty(), "The manifest, once bob's stay ended: " + info);
		Assertions.assertEquals("EGRESS_ACTIVE", status(info), "The egress goes on: " + info);
		String location = info.get("manifest_location").getAsString();
		JsonObject manifest = roomManifest(info);
		Assertions.assertEquals(egressId, manifest.get("egress_id").getAsString(), "Manifest: " + manifest);
		List<String> bobs = fileNames(info).stream().filter(isFileOf(room, "bob")).collect(Collectors.toList());
		List<String> listed = new ArrayList<>();
		for (JsonElement f : manifest.getAsJsonArray("files")) {
			JsonObject file = f.getAsJsonObject();
			Assertions.assertEquals("bob", file.get("publisher_identity").getAsString(),
					"Only bob's stay has ended: " + manifest);
			Assertions.assertFalse(file.get("location").getAsString().isEmpty(), "Uploaded: " + file);
			listed.add(file.get("filename").getAsString());
		}
		Assertions.assertEquals(bobs, listed, "Bob's files: " + manifest);
		JsonArray tracks = manifest.getAsJsonArray("tracks");
		Assertions.assertEquals(2, tracks.size(), "Bob's audio and video: " + manifest);
		for (JsonElement t : tracks) {
			Assertions.assertEquals("bob", t.getAsJsonObject().get("publisher_identity").getAsString(),
					"Manifest: " + manifest);
		}
		Assertions.assertFalse(manifest.has("errors"), "No failure: " + manifest);
		// at the end, the same manifest with everyone
		Thread.sleep(3000);
		stopEgress(egressId);
		info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 30);
		Assertions.assertEquals(location, info.get("manifest_location").getAsString(), "The same manifest");
		Map<String, Recordings> recordings = roomRecordings(info);
		Assertions.assertEquals(List.of("alice", "bob"), new ArrayList<>(recordings.keySet()),
				"Everyone in the final manifest: " + fileNames(info));
		deleteRoom(room);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH: one participant's recording removed from the room")
	void roomCompositePassthroughRecordingRemovedTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH: one participant's recording removed from the room");
		String room = uniqueRoom("rcp-removed");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 1, "be alice's camera file");
		// bob after alice: alice's recording is the egress's first, <egress id>_1
		Publisher bob = addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		waitForFiles(egressId, names -> names.stream().anyMatch(isFileOf(room, "bob")), "get bob's file");
		Thread.sleep(4000);
		// each recording is a hidden participant of the room: removed, alice's ends by
		// itself, and only hers
		removeParticipant(room, egressId + "_1");
		long deadline = System.currentTimeMillis() + 30000;
		JsonObject info = getEgress(egressId);
		while (!fileComplete(info, 0) && System.currentTimeMillis() < deadline) {
			Thread.sleep(500);
			info = getEgress(egressId);
		}
		Assertions.assertTrue(fileComplete(info, 0), "Alice's file must be completed: " + info);
		Assertions.assertTrue(isFileOf(room, "alice").test(fileNames(info).get(0)), "Alice's file: " + fileNames(info));
		Assertions.assertEquals("EGRESS_ACTIVE", status(info), "The egress goes on: " + info);
		Assertions.assertFalse(fileComplete(info, 1), "Bob's recording goes on: " + info);
		// alice's next track starts a new stay, with files of its own
		alice.addScreen();
		info = waitForFiles(egressId, names -> names.stream().filter(isFileOf(room, "alice")).count() == 3,
				"get the camera and screen files of alice's new stay");
		Assertions.assertEquals(4, fileNames(info).size(), "Files: " + fileNames(info));
		Thread.sleep(3000);
		bob.leave();
		stopEgress(egressId);
		info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 30);
		Assertions.assertEquals(4, fileNames(info).size(), "Files: " + fileNames(info));
		assertFilesComplete(info);
		deleteRoom(room);
	}

	@Test
	@DisplayName("Room Composite PARTICIPANT_PASSTHROUGH: the egress itself removed from the room")
	void roomCompositePassthroughRemovedFromRoomTest() throws Exception {
		log.info("Room Composite PARTICIPANT_PASSTHROUGH: the egress itself removed from the room");
		String room = uniqueRoom("rcp-egress-removed");
		Publisher alice = joinPublisher("chrome", room, "alice", "vp8", true, true, true);
		addPublisherInstance(alice.user, room, "bob", "vp8", true, true, true);
		String egressId = startRoomPassthrough(room, AUTO_FILEPATH).get("egress_id").getAsString();
		waitForFiles(egressId, names -> names.size() == 2, "be alice's and bob's files");
		Thread.sleep(5000);
		// its own connection, whose identity is the egress ID: as when the room ends
		removeParticipant(room, egressId);
		JsonObject info = waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 40);
		Assertions.assertEquals("End reason: Source closed", info.get("details").getAsString(), "The egress: " + info);
		Assertions.assertEquals(2, fileNames(info).size(), "Files: " + fileNames(info));
		assertFilesComplete(info);
		Map<String, Recordings> recordings = roomRecordings(info);
		for (String identity : List.of("alice", "bob")) {
			recordings.get(identity).assertFiles("camera");
			recordings.get(identity).camera().assertFinalized();
			recordings.get(identity).camera().assertHealthy();
		}
		deleteRoom(room);
	}

	/**
	 * The recordings of an egress started by Auto Egress, downloaded: the
	 * manifest's, and their names, are those of the participant.
	 */
	private Recordings autoRecordings(JsonObject egressInfo, String room, String identity) throws Exception {
		Recordings recordings = getRecordings(egressInfo);
		Assertions.assertEquals(identity, recordings.manifest.get("publisher_identity").getAsString(),
				"Manifest: " + recordings.manifest);
		Assertions.assertEquals(room, recordings.manifest.get("room_name").getAsString(),
				"Manifest: " + recordings.manifest);
		for (String key : recordings.keys) {
			Assertions.assertTrue(
					Pattern.matches(
							Pattern.quote("passthrough/" + room + "/" + identity) + AUTO_FILE_NAME + ".*\\.(webm|mkv)",
							key),
					"The files of " + identity + " must be named after the room's filepath: " + key);
		}
		return recordings;
	}

	// ------------------------------------------------------------------------
	// AV1 Track Egress
	// ------------------------------------------------------------------------

	@ParameterizedTest(name = "AV1 Track Egress {0}")
	@ValueSource(strings = { "L1T1", "L3T3" })
	void av1TrackEgressTest(String scalabilityMode) throws Exception {
		this.trackEgressVideoCodec("av1", scalabilityMode);
	}

	// ------------------------------------------------------------------------
	// Scenarios
	// ------------------------------------------------------------------------

	private Recording audioAndVideoFromTheStart(String browser, String codec, boolean simulcast, String extension)
			throws Exception {
		String room = uniqueRoom("av-" + browser + "-" + codec + "-" + extension);
		joinPublisher(browser, room, "alice", codec, simulcast, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", extension));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);

		Recording recording = stopAndGetRecording(egressId);
		// the container is not the request's choice: WebM, which browsers play,
		// unless a codec has no place in it (H.264); the requested extension is replaced
		recording.assertContainer("h264".equals(codec) ? "matroska" : "webm");
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:" + codec);
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(6);
		// simulcast: the egress may start on a low layer, and moves up to the captured
		// size
		recording.video(0).assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		Assertions.assertTrue(recording.duration > 8, "Recording too short: " + recording.duration + " s");
		return recording;
	}

	private void audioFirstThenVideo(String codec) throws Exception {
		String room = uniqueRoom("audio-first-" + codec);
		Publisher alice = joinPublisher("chrome", room, "alice", codec, true, true, false);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		long active = System.currentTimeMillis();
		Thread.sleep(4000);
		alice.addVideo();
		double videoPublished = secondsSince(active);
		// The video must reach its captured size. With H264, Chrome stops sending its
		// top simulcast layer half a second after a camera joins a connection that only
		// carried audio (its bandwidth estimate drops), and sends it again some 4 s later;
		// LiveKit's SFU forwards a layer that stopped only after 10 s of packets, so the
		// top layer reaches the egress about 13.5 s after the camera is published
		Thread.sleep("h264".equals(codec) ? 20000 : 8000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:" + codec);
		recording.assertHealthy();
		recording.assertAvSync(5);
		recording.video(0).assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		assertStartsAfter(recording.video(0), recording.audio(0), videoPublished);
	}

	private static double secondsSince(long millis) {
		return (System.currentTimeMillis() - millis) / 1000.0;
	}

	/**
	 * A track published publishedAfter seconds after another starts about that
	 * much after it in the file: its first frame takes a few seconds more to
	 * arrive (subscription, keyframe), and the other may itself start up to two
	 * seconds late (the start gate holds an Opus/DTX track). Their exact relative
	 * placement is what the A/V sync check verifies.
	 */
	private static void assertStartsAfter(FileTrack later, FileTrack earlier, double publishedAfter) {
		double start = later.firstPacketTime() - earlier.firstPacketTime();
		Assertions.assertTrue(start > publishedAfter - 2.5 && start < publishedAfter + 3.5,
				String.format(Locale.ROOT,
						"The %s track, published %.1f s after the %s track, must start about that much after it in the"
								+ " file: it starts %.3f s after",
						later.type, publishedAfter, earlier.type, start));
	}

	/**
	 * Mutes the tracks of the recorded participant along the way: the video on its
	 * own, then both, then the audio on its own, the audio once more, and the video
	 * until the end.
	 *
	 * <pre>
	 * video  on 5 s | muted 4 s | muted 4 s | on 4 s    | on 5 s | on 4 s    | on 5 s | muted 4 s
	 * audio  on 5 s | on 4 s    | muted 4 s | muted 4 s | on 5 s | muted 4 s | on 5 s | on 4 s
	 * </pre>
	 *
	 * A muted track reaches the egress as nothing: the video track has a hole
	 * (players hold its last frame) and the audio track goes on with silence. Each
	 * mute is found in the file from the track itself (the hole in the video, the
	 * stretches without beeps in the audio). The other track must go on through it,
	 * and lose its pairs only there; whenever both tracks are on, from the start
	 * and after every unmute, they are in sync.
	 */
	private void muteAtDifferentTimes(String codec) throws Exception {
		String room = uniqueRoom("mute-" + codec);
		Publisher alice = joinPublisher("chrome", room, "alice", codec, true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.muteVideo();
		Thread.sleep(4000);
		alice.muteAudio();
		Thread.sleep(4000);
		alice.unmuteVideo();
		Thread.sleep(4000);
		alice.unmuteAudio();
		Thread.sleep(5000);
		alice.muteAudio();
		Thread.sleep(4000);
		alice.unmuteAudio();
		Thread.sleep(5000);
		alice.muteVideo();
		Thread.sleep(4000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:" + codec);
		// it decodes, the audio is continuous (silence while muted), and every flash
		// and beep keeps its original timestamp across the mutes
		recording.assertHealthy();
		recording.assertStartTogether();
		FileTrack audio = recording.audio(0);
		FileTrack video = recording.video(0);

		// the video has one hole, its first mute (8 s), and ends with the second one
		video.assertOneGap(6.5, 10.5);
		double[] videoMuted = video.gaps(1).get(0);
		double videoEnd = video.lastPacketTime();
		double audioEnd = audio.lastPacketTime();
		Assertions.assertTrue(audioEnd - videoEnd > 2.5, String.format(Locale.ROOT,
				"The video, muted until the end, must end about 4 s before the audio: video until %.3f, audio until %.3f",
				videoEnd, audioEnd));

		// the audio has no beeps during its two mutes (8 s, then 4 s)
		List<double[]> audioMuted = audio.markerGaps(2.5);
		Assertions.assertEquals(2, audioMuted.size(),
				"The audio must have two stretches without beeps: " + FileTrack.format(audioMuted));
		assertLasts("The first audio mute", audioMuted.get(0), 7, 11);
		assertLasts("The second audio mute", audioMuted.get(1), 3, 7);

		// the first mutes overlap as they were made: the video was muted first, then
		// both were for a while, and the video came back first
		double[] bothMuted = { audioMuted.get(0)[0], videoMuted[1] };
		Assertions.assertTrue(videoMuted[0] < audioMuted.get(0)[0] && videoMuted[1] < audioMuted.get(0)[1],
				"The video must be muted and come back before the audio: video hole "
						+ FileTrack.format(List.of(videoMuted))
						+ ", first audio mute " + FileTrack.format(audioMuted.subList(0, 1)));
		assertLasts("The time both tracks are muted", bothMuted, 2.5, 7);

		// the other track goes on through each mute
		assertMarkersInside(audio, videoMuted, 2, "while the video is muted");
		assertMarkersInside(video, audioMuted.get(0), 2, "while the audio is muted");
		assertMarkersInside(video, audioMuted.get(1), 2, "while the audio is muted again");
		assertMarkersInside(audio, new double[] { videoEnd, audioEnd }, 2, "after the video is muted until the end");

		// and only there are markers missing their pair (the first frame after the
		// hole is never taken for a flash's onset: a beep just after it may lack one)
		List<Double> strayBeeps = recording.unpairedBeeps().stream()
				.filter(b -> b < videoMuted[0] || b > videoMuted[1] + 0.5).collect(Collectors.toList());
		Assertions.assertTrue(strayBeeps.isEmpty(), "Beeps without a flash while the video is on: " + strayBeeps);
		List<Double> strayFlashes = recording.unpairedFlashes().stream()
				.filter(f -> audioMuted.stream().noneMatch(m -> f > m[0] && f < m[1])).collect(Collectors.toList());
		Assertions.assertTrue(strayFlashes.isEmpty(), "Flashes without a beep while the audio is on: " + strayFlashes);

		// in sync whenever both tracks are on: before the first mute, and after
		// each unmute
		List<double[]> pairs = recording.assertAvSync(8);
		assertPairsInside(pairs, new double[] { 0, videoMuted[0] }, 2, "before the first mute");
		assertPairsInside(pairs, new double[] { audioMuted.get(0)[1], audioMuted.get(1)[0] }, 3,
				"after both tracks are unmuted");
		assertPairsInside(pairs, new double[] { audioMuted.get(1)[1], videoEnd }, 3,
				"after the audio is unmuted again");
	}

	/** window, as [from, to] in seconds, lasts between min and max seconds. */
	private static void assertLasts(String what, double[] window, double min, double max) {
		double length = window[1] - window[0];
		Assertions.assertTrue(length >= min && length <= max,
				String.format(Locale.ROOT, "%s lasts %.3f s (%.3f-%.3f), between %.1f and %.1f s expected", what,
						length, window[0], window[1], min, max));
	}

	/** track has at least min markers inside window, as [from, to] in seconds. */
	private static void assertMarkersInside(FileTrack track, double[] window, int min, String when) {
		long found = track.markers.stream().filter(m -> m > window[0] && m < window[1]).count();
		Assertions.assertTrue(found >= min,
				String.format(Locale.ROOT, "At least %d %s expected %s (%.3f-%.3f), %d found: %s", min,
						track.markerName(), when, window[0], window[1], found, track));
	}

	/** The A/V pairs (from avPairs) whose beep is inside window, as [from, to] in seconds. */
	private static List<double[]> pairsInside(List<double[]> pairs, double[] window) {
		return pairs.stream().filter(p -> p[0] >= window[0] && p[0] <= window[1]).collect(Collectors.toList());
	}

	/** A/V pairs as "beep time:offset in ms". */
	private static String offsets(List<double[]> pairs) {
		return pairs.stream().map(p -> String.format(Locale.ROOT, "%.2f:%+.0f", p[0], p[1]))
				.collect(Collectors.joining(" "));
	}

	/**
	 * At least min A/V pairs (from assertAvSync) are inside window, as
	 * [from, to] in seconds, widened by the pairing window: its edges are markers
	 * of one track, and the other's pair may land just outside.
	 */
	private static void assertPairsInside(List<double[]> pairs, double[] window, int min, String when) {
		long found = pairs.stream()
				.filter(p -> p[0] >= window[0] - MARKER_PAIR_WINDOW && p[0] <= window[1] + MARKER_PAIR_WINDOW)
				.count();
		Assertions.assertTrue(found >= min, String.format(Locale.ROOT,
				"At least %d A/V pairs expected %s (%.3f-%.3f), %d found", min, when, window[0], window[1],
				found));
	}

	private void unpublishRepublishVideo(String codec) throws Exception {
		String room = uniqueRoom("republish-video-" + codec);
		Publisher alice = joinPublisher("chrome", room, "alice", codec, true, true, true);

		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(5000);
		alice.unpublishVideo();
		Thread.sleep(4000);
		alice.addVideo();
		Thread.sleep(6000);

		// the new publication continues the video track
		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:" + codec);
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.video(0).assertOneGap(3.5, 8);
		recording.video(0).assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
		recording.assertAvSync(6);
		recording.assertUnpairedBeeps(3, 8);
	}

	/** Network trouble a network test puts a recording through. */
	private enum Trouble {
		/**
		 * Packets from the SFU to the egress lost, EGRESS_PACKET_LOSS_PERCENT of them:
		 * more than NACKs recover, so frames are lost for good.
		 */
		EGRESS_LOSS(NETWORK_TROUBLE_S),
		/**
		 * Packets of the publisher lost on its uplink, PUBLISHER_PACKET_LOSS_PERCENT of
		 * them: NACKs recover nearly all of them.
		 */
		PUBLISHER_LOSS(NETWORK_TROUBLE_S),
		/**
		 * The publisher's uplink limited to CONGESTED_RATE: its browser stops sending
		 * its top layer, and the SFU forwards a lower one.
		 */
		PUBLISHER_CONGESTION(NETWORK_TROUBLE_S),
		/**
		 * The publisher's packets delayed by PUBLISHER_JITTER_DELAY_MS +-
		 * PUBLISHER_JITTER_MS, and reordered.
		 */
		PUBLISHER_JITTER(NETWORK_TROUBLE_S),
		/** The publisher's media uplink cut for SHORT_OUTAGE_S. */
		PUBLISHER_SHORT_OUTAGE(SHORT_OUTAGE_S),
		/**
		 * The publisher's media uplink cut until its client starts to reconnect, which
		 * restarts ICE: LONG_OUTAGE_MAX_S at most.
		 */
		PUBLISHER_LONG_OUTAGE(LONG_OUTAGE_MAX_S);

		/** How long the trouble lasts, or may last (PUBLISHER_LONG_OUTAGE). */
		final int seconds;

		Trouble(int seconds) {
			this.seconds = seconds;
		}

		boolean outage() {
			return this == PUBLISHER_SHORT_OUTAGE || this == PUBLISHER_LONG_OUTAGE;
		}

		/** Whether the recording must show the camera's top layer again after it. */
		boolean topLayerBack() {
			return this == PUBLISHER_CONGESTION || this == PUBLISHER_JITTER || outage();
		}
	}

	/**
	 * Puts the recording of a participant through network trouble, and checks that
	 * the recording comes through it and recovers once the network does. The
	 * trouble on the publisher's link is made in a bridged browser, the only ones
	 * NetworkConditioner can impair.
	 *
	 * During the trouble, the recording must stay intact: it decodes, every frame
	 * shows the picture that was captured (a frame that refers to a lost one decodes
	 * into a corrupted picture, which decoders do not report: the egress drops such
	 * frames until a keyframe, and the video freezes instead), the audio is
	 * continuous, and both tracks go on. Its timing may move: the sync engine of the
	 * SDK egress follows the delay of a congested link and loses its sender reports
	 * with the packets (seen: the A/V offset moving up to 370 ms, with both SFU
	 * engines). Once the network has been fine for
	 * NETWORK_RECOVERY_S (OUTAGE_RECOVERY_S after an outage), it must be healed
	 * (see Recording.assertRecovered): the
	 * video without holes, every frame and beep where the others put it, in sync,
	 * with the A/V offset back to what it was before the trouble, and the top layer
	 * forwarded again (after congestion, jitter and outages) if the publisher's
	 * browser sent it again (see TopLayerWatch).
	 *
	 * An outage leaves holes in the video during it only, which shows again at
	 * most OUTAGE_VIDEO_BACK_S after the network is back, while the audio goes on
	 * (as silence, but for what the client queued); the egress keeps recording
	 * the same tracks throughout.
	 */
	private void networkTrouble(Trouble trouble, String codec) throws Exception {
		String room = uniqueRoom(trouble.name().toLowerCase(Locale.ROOT).replace('_', '-') + "-" + codec);
		OpenViduTestappUser bridged = null;
		Publisher alice;
		if (trouble == Trouble.EGRESS_LOSS) {
			NetworkConditioner.pullImages();
			alice = joinPublisher("chrome", room, "alice", codec, true, true, true);
		} else {
			bridged = setupNetemBrowserUser(prepareNetemBrowsers());
			((JavascriptExecutor) bridged.getDriver()).executeScript(syncMediaScript);
			alice = addPublisherInstance(bridged, room, "alice", codec, true, true, true);
		}
		String since = Instant.now().minusSeconds(5).toString();
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		long active = System.currentTimeMillis();
		Thread.sleep((long) (NETWORK_TROUBLE_AT_S * 1000));

		// Times since the egress became active, which file times run ahead of by up to
		// a second or two (the session starts with the first packets): the time before
		// the trouble ends 3 s before it starts, and the trouble takes a moment to set in
		double troubleFrom = secondsSince(active);
		try {
			// Pumba reverts it by itself after that, should clear() never run (the
			// iptables rules of an outage only go with clear())
			int revertAfter = trouble.seconds + 30;
			switch (trouble) {
			case EGRESS_LOSS:
				NetworkConditioner.applyLossToInboundPackets(EGRESS_CONTAINER, NetworkConditioner.Protocol.UDP,
						NetworkConditioner.SFU_RTC_PORT_RANGE, EGRESS_PACKET_LOSS_PERCENT, revertAfter);
				break;
			case PUBLISHER_LOSS:
				NetworkConditioner.applyLossToOutboundPackets(getNetemContainerName(bridged), SFU_MEDIA_PORTS,
						PUBLISHER_PACKET_LOSS_PERCENT, revertAfter);
				break;
			case PUBLISHER_CONGESTION:
				NetworkConditioner.applyRateLimitToOutboundPackets(getNetemContainerName(bridged), SFU_MEDIA_PORTS,
						CONGESTED_RATE, revertAfter);
				break;
			case PUBLISHER_JITTER:
				NetworkConditioner.applyDelay(getNetemContainerName(bridged), PUBLISHER_JITTER_DELAY_MS,
						PUBLISHER_JITTER_MS, revertAfter, SFU_MEDIA_PORTS);
				break;
			// An outage cuts the media ports, ICE-TCP and TURN, so that the client cannot
			// escape it. It is over when these return
			case PUBLISHER_SHORT_OUTAGE:
				NetworkConditioner.blackoutOutboundUntil(getNetemContainerName(bridged),
						NetworkConditioner.SFU_RTC_PORT_RANGE, null, trouble.seconds);
				break;
			case PUBLISHER_LONG_OUTAGE:
				CompletableFuture<JsonObject> reconnecting = new CompletableFuture<>();
				for (String event : List.of("signalReconnecting", "reconnecting")) {
					bridged.getEventManager().on(0, event, "RoomEvent", reconnecting::complete);
				}
				Assertions.assertTrue(
						NetworkConditioner.blackoutOutboundUntil(getNetemContainerName(bridged),
								NetworkConditioner.SFU_RTC_PORT_RANGE, reconnecting, trouble.seconds),
						"The publisher did not start to reconnect within " + trouble.seconds
								+ " s of losing its network");
				break;
			}
			if (!trouble.outage()) {
				Thread.sleep(trouble.seconds * 1000L);
			}
		} finally {
			NetworkConditioner.clear();
		}
		double troubleTo = secondsSince(active);
		log.info("{} from {} s to {} s after the egress became active", trouble,
				String.format(Locale.ROOT, "%.1f", troubleFrom), String.format(Locale.ROOT, "%.1f", troubleTo));
		int recovery = trouble.outage() ? OUTAGE_RECOVERY_S : NETWORK_RECOVERY_S;
		TopLayerWatch sent = watchCamera(alice, active, recovery + NETWORK_HEALED_S, trouble.topLayerBack());

		if (trouble.outage()) {
			// whether the client resumed its session or left and joined again
			log.info(
					"Publisher events after the outage: signalReconnecting {}, reconnecting {}, reconnected {},"
							+ " localTrackPublished {}",
					bridged.getEventManager().getNumEvents("signalReconnecting-RoomEvent").get(),
					bridged.getEventManager().getNumEvents("reconnecting-RoomEvent").get(),
					bridged.getEventManager().getNumEvents("reconnected-RoomEvent").get(),
					bridged.getEventManager().getNumEvents("localTrackPublished-RoomEvent").get());
			Assertions.assertEquals("EGRESS_ACTIVE", status(getEgress(egressId)), "The recording must go on through "
					+ trouble + ": " + getEgress(egressId));
		}
		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:" + codec);
		recording.assertDecodesWithoutErrors();
		recording.assertPicturesIntact();
		recording.assertAudioContinuous();
		recording.assertNoTinyVideoFrames();
		recording.assertStartTogether();
		recording.assertRecovered(new double[] { troubleFrom - 12, troubleFrom - 3 },
				new double[] { troubleTo + recovery, Double.MAX_VALUE });
		switch (trouble) {
		case EGRESS_LOSS:
			// The egress drops the frames that follow one lost for good until a keyframe
			// (videoLosses counts those runs), which leaves a hole in the video. NACKs
			// may also get every packet back: mediasoup resends a packet as often as it
			// is asked, and an AV1 track of the synthetic camera takes few packets per
			// frame (seen in CI, 2026-11-02: no frame lost in 15 s, where LiveKit's SFU
			// lost 12). Then the video must not have lost a frame either. File
			// times run ahead of times since the egress became active by up to 2 s
			int losses = remuxFinalizedCount(egressId, since, "videoLosses");
			List<double[]> lostFrames = recording.video(0).gaps(EGRESS_LOSS_HOLE_S).stream()
					.filter(g -> g[1] >= troubleFrom && g[0] <= troubleTo + 2).collect(Collectors.toList());
			log.info("Packet loss to the egress: videoLosses {}, holes in the video during it: [{}]", losses,
					FileTrack.format(lostFrames));
			Assertions.assertTrue(losses > 0 || lostFrames.isEmpty(), String.format(Locale.ROOT,
					"The egress counted no video frame lost for good during the packet loss (videoLosses 0), but the"
							+ " video has holes during it (%.1f-%.1f s): %s",
					troubleFrom, troubleTo, FileTrack.format(lostFrames)));
			break;
		case PUBLISHER_CONGESTION:
			if (sent.topLayerSent("the camera dropping to a lower layer and getting back to its top one")) {
				recording.video(0).assertDropsAndRecovers(CAMERA_WIDTH, CAMERA_HEIGHT, 3);
			}
			break;
		case PUBLISHER_JITTER:
			recording.video(0).assertTopLayerBack(troubleTo, sent);
			break;
		case PUBLISHER_SHORT_OUTAGE:
		case PUBLISHER_LONG_OUTAGE:
			// The video has holes during the outage only, and shows again at most
			// OUTAGE_VIDEO_BACK_S after it. Not necessarily a single hole: what the
			// client queued during the outage and sends once its network is back is
			// written at the time it was captured, and fills part of it. File times run
			// ahead of times since the egress became active by up to 2 s
			FileTrack video = recording.video(0);
			List<double[]> holes = video.gaps(1);
			double outageFrom = troubleFrom - 1;
			double videoBackBy = troubleTo + OUTAGE_VIDEO_BACK_S + 2;
			Assertions.assertTrue(holes.stream().allMatch(h -> h[0] >= outageFrom && h[1] <= videoBackBy),
					String.format(Locale.ROOT,
							"The video may only have holes during the outage (%.1f-%.1f s), and must show again"
									+ " at most %d s after it (by %.1f s): it has %s",
							troubleFrom, troubleTo, OUTAGE_VIDEO_BACK_S, videoBackBy,
							FileTrack.format(holes)));
			video.assertTopLayerBack(troubleTo, sent);
			break;
		default:
			break;
		}
	}

	/**
	 * Records a participant whose layers dynacast paused: the egress subscribing
	 * gets the top layer sent again, and the recording has both tracks from the
	 * start, in sync, and reaches the captured size.
	 */
	private void recordPausedLayers(Publisher alice, String room) throws Exception {
		String egressId = startParticipantRecording(room, "alice", filepath(room, "alice", "mkv"));
		waitForEncodings(alice, "the top layer sent again", e -> !e.isEmpty() && e.get(e.size() - 1).active());
		waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 20);
		Thread.sleep(10000);

		Recording recording = stopAndGetRecording(egressId);
		recording.assertFinalized();
		recording.assertTracks("audio:opus", "video:vp8");
		recording.assertHealthy();
		recording.assertStartTogether();
		recording.assertAvSync(6);
		recording.video(0).assertReachedSize(CAMERA_WIDTH, CAMERA_HEIGHT);
	}

	// ------------------------------------------------------------------------
	// Publishers (openvidu-testapp)
	// ------------------------------------------------------------------------

	/** A simulcast encoding of a video track of the publisher, as its browser sends it. */
	private record Encoding(String rid, boolean active) {
		@Override
		public String toString() {
			return rid + (active ? " sent" : " paused");
		}
	}

	private static final String ENCODINGS_SCRIPT = "const done = arguments[arguments.length - 1];"
			+ "const pub = [...window.room_%d.localParticipant.videoTrackPublications.values()]"
			+ ".find(p => p.source === '%s');"
			+ "done(pub.track.sender.getParameters().encodings.map(e => (e.rid || '-') + (e.active ? '+' : '-'))"
			+ ".join(' '));";

	/** The encodings of the publisher's camera, lowest layer first. */
	private List<Encoding> encodings(Publisher p) {
		return encodings(p, VideoSource.CAMERA);
	}

	/** The encodings of the publisher's first video track of that source, lowest layer first. */
	private List<Encoding> encodings(Publisher p, VideoSource source) {
		String result = String.valueOf(((JavascriptExecutor) p.user.getDriver())
				.executeAsyncScript(String.format(ENCODINGS_SCRIPT, p.instance, source.source)));
		List<String> order = List.of("q", "h", "f");
		List<Encoding> encodings = new ArrayList<>();
		for (String e : result.trim().split(" ")) {
			if (e.length() > 1) {
				encodings.add(new Encoding(e.substring(0, e.length() - 1), e.endsWith("+")));
			}
		}
		encodings.sort((a, b) -> Integer.compare(order.indexOf(a.rid()), order.indexOf(b.rid())));
		return encodings;
	}

	private void waitForEncodings(Publisher p, String what, Predicate<List<Encoding>> condition) throws Exception {
		long deadline = System.currentTimeMillis() + 45000;
		List<Encoding> encodings = encodings(p);
		while (!condition.test(encodings)) {
			Assertions.assertTrue(System.currentTimeMillis() < deadline,
					"The camera of " + p.identity + " never got to " + what + ": " + encodings);
			Thread.sleep(250);
			encodings = encodings(p);
		}
		log.info("Camera of {}: {} ({})", p.identity, encodings, what);
	}

	// Every layer each video track of a source (camera, screen_share) of the
	// publisher sends, as its browser reports it: tracks separated by " | ", layers
	// as rid:WIDTHxHEIGHT@FPS(quality limitation reason), and the outgoing bitrate
	// the browser estimates
	private static final String VIDEOS_SENDING_SCRIPT = "const done = arguments[arguments.length - 1];"
			+ "const pubs = [...window.room_%d.localParticipant.videoTrackPublications.values()]"
			+ ".filter(p => p.source === '%s' && p.track && p.track.sender);"
			+ "Promise.all(pubs.map(p => p.track.sender.getStats().then(stats => {"
			+ "  const layers = []; let out = '';"
			+ "  stats.forEach(s => {"
			+ "    if (s.type === 'outbound-rtp' && s.kind === 'video') layers.push((s.rid || '-') + ':'"
			+ "      + (s.frameWidth || 0) + 'x' + (s.frameHeight || 0) + '@' + Math.round(s.framesPerSecond || 0)"
			+ "      + '(' + (s.qualityLimitationReason || '?') + ')');"
			+ "    if (s.type === 'candidate-pair' && s.nominated && s.availableOutgoingBitrate)"
			+ "      out = ' out ' + Math.round(s.availableOutgoingBitrate / 1000) + ' kbps';"
			+ "  });"
			+ "  return layers.sort().join(' ') + out;"
			+ "}))).then(r => done(r.join(' | '))).catch(e => done('error: ' + e));";
	private static final Pattern SENT_LAYER = Pattern.compile(":(\\d+)x\\d+@(\\d+)");
	// A layer sent at fewer frames per second than this (the synthetic camera gives
	// some 20) is one the browser is starting or dropping
	private static final int SENT_LAYER_MIN_FPS = 10;

	/**
	 * Waits until each of the publisher's cameras sends a layer as wide as width,
	 * as its browser reports it: the egress can only record what the publisher
	 * sends. A browser adding a second camera may send both on their low layer for
	 * a while, limited by the bandwidth it estimates (seen in CI with LiveKit's SFU,
	 * 2026-10-27 and 2026-11-02: 240x180 for the 7 s left of the recording),
	 * whatever the SFU forwards.
	 */
	private void waitForCamerasSending(Publisher p, int cameras, int width, int timeoutSeconds) throws Exception {
		long start = System.currentTimeMillis();
		String sending = camerasSending(p);
		while (!camerasSend(sending, cameras, width)) {
			Assertions.assertTrue(System.currentTimeMillis() - start < timeoutSeconds * 1000L,
					String.format(Locale.ROOT, "The browser of %s did not send %d cameras %d wide within %d s, so no"
							+ " recording can have them: %s", p.identity, cameras, width, timeoutSeconds, sending));
			Thread.sleep(500);
			sending = camerasSending(p);
		}
		log.info("Cameras of {} after {} ms: {}", p.identity, System.currentTimeMillis() - start, sending);
	}

	private String camerasSending(Publisher p) {
		return videosSending(p, VideoSource.CAMERA);
	}

	private String videosSending(Publisher p, VideoSource source) {
		return String.valueOf(((JavascriptExecutor) p.user.getDriver())
				.executeAsyncScript(String.format(VIDEOS_SENDING_SCRIPT, p.instance, source.source)));
	}

	private static boolean camerasSend(String sending, int cameras, int width) {
		String[] perCamera = sending.split(" \\| ");
		if (sending.startsWith("error") || perCamera.length != cameras) {
			return false;
		}
		for (String camera : perCamera) {
			boolean sent = false;
			Matcher layer = SENT_LAYER.matcher(camera);
			while (layer.find()) {
				sent |= Integer.parseInt(layer.group(1)) >= width
						&& Integer.parseInt(layer.group(2)) >= SENT_LAYER_MIN_FPS;
			}
			if (!sent) {
				return false;
			}
		}
		return true;
	}

	/** A synthetic video of a publisher: its source in livekit-client and the size of its top layer. */
	private enum VideoSource {
		CAMERA("camera", "camera", CAMERA_WIDTH, CAMERA_HEIGHT),
		SCREEN("screen_share", "screen share", SCREEN_WIDTH, SCREEN_HEIGHT);

		final String source;
		final String name;
		final int width;
		final int height;

		VideoSource(String source, String name, int width, int height) {
			this.source = source;
			this.name = name;
			this.width = width;
			this.height = height;
		}
	}

	/**
	 * What the browser of a publisher sent of its camera, or of its screen share,
	 * while its recording recovered from network trouble, in seconds since the
	 * egress became active. A recording can only have what the publisher sends, and
	 * after trouble on its uplink a browser sends the top layer of a video again
	 * when the bandwidth it estimates allows it: the network being fine again does
	 * not decide it. So the checks that need the top layer back are made when the
	 * browser sent it for TOP_LAYER_FORWARDED_S without a pause, time enough for
	 * the SFU to forward it again, and then the recording must have it. When the
	 * browser did not, the check cannot be made, which the log says ("NOT
	 * CHECKED"), unless the SFU is what keeps the layer from being sent: dynacast
	 * must not pause the top layer of a video that an egress records, and that
	 * fails the test.
	 */
	private final class TopLayerWatch {
		private final Publisher publisher;
		private final VideoSource video;
		private final long active;
		private double from = Double.NaN;
		private double to;
		// the run of samples with the top layer that the last sample belongs to, and
		// the longest one
		private double runFrom = Double.NaN;
		private double longestFrom = Double.NaN;
		private double longest;
		private String last = "";
		// whether the top encoding was paused when the watch ended, while the egress
		// was still subscribed
		private boolean topPaused;

		TopLayerWatch(Publisher publisher, VideoSource video, long active) {
			this.publisher = publisher;
			this.video = video;
			this.active = active;
		}

		void sample() {
			String sending;
			try {
				sending = videosSending(publisher, video);
			} catch (WebDriverException e) {
				sending = "error: " + e.getMessage();
			}
			boolean top = camerasSend(sending, 1, video.width);
			to = secondsSince(active);
			boolean first = Double.isNaN(from);
			if (first) {
				from = to;
			}
			// the first sample, and whenever the browser starts or stops sending the
			// layer
			if (first || top == Double.isNaN(runFrom)) {
				log.info("The {} of {} {} s after the egress became active: {}", video.name, publisher.identity,
						String.format(Locale.ROOT, "%.1f", to), sending);
			}
			if (!top) {
				runFrom = Double.NaN;
			} else if (Double.isNaN(runFrom)) {
				runFrom = to;
			}
			if (top && to - runFrom >= longest) {
				longest = to - runFrom;
				longestFrom = runFrom;
			}
			last = sending;
		}

		boolean topLayerSent() {
			return longest >= TOP_LAYER_FORWARDED_S;
		}

		/**
		 * Reads, while the egress is still subscribed, whether dynacast has the top
		 * layer paused.
		 */
		void end() {
			if (!topLayerSent()) {
				try {
					List<Encoding> encodings = encodings(publisher, video);
					topPaused = !encodings.isEmpty() && !encodings.get(encodings.size() - 1).active();
					last += ", encodings " + encodings;
				} catch (WebDriverException e) {
					last += ", encodings unknown (" + e.getMessage() + ")";
				}
			}
			log.info("While its recording recovered, {}", this);
		}

		/**
		 * Whether the check can be made, saying so in the log when it cannot. Fails if
		 * the browser did not send the top layer because the SFU had it paused.
		 */
		boolean topLayerSent(String check) {
			if (!topLayerSent()) {
				Assertions.assertFalse(topPaused, "The SFU must not keep the top layer of a " + video.name
						+ " paused (dynacast) while an egress records it: " + this);
				log.warn("NOT CHECKED on this machine: {}, since {}: a recording can only have what the publisher"
						+ " sends", check, this);
			}
			return topLayerSent();
		}

		@Override
		public String toString() {
			String watched = String.format(Locale.ROOT, "from %.1f s to %.1f s", from, to);
			if (topLayerSent()) {
				return String.format(Locale.ROOT, "the browser of %s, watched %s, sent a layer %d wide of its %s for"
						+ " %.0f s without a pause from %.1f s on", publisher.identity, watched, video.width,
						video.name, longest, longestFrom);
			}
			return String.format(Locale.ROOT, "the browser of %s, watched %s, never sent a layer %d wide of its %s"
					+ " for %d s without a pause (%.0f s at most; at the end: %s)", publisher.identity, watched,
					video.width, video.name, TOP_LAYER_FORWARDED_S, longest, last);
		}
	}

	/**
	 * Waits seconds, the time a recording is given to recover from network trouble,
	 * watching what the publisher's browser sends of its camera. With
	 * waitForTopLayer, up to TOP_LAYER_EXTRA_WAIT_S longer while the browser has not
	 * sent its top layer for TOP_LAYER_FORWARDED_S without a pause.
	 */
	private TopLayerWatch watchCamera(Publisher p, long active, int seconds, boolean waitForTopLayer)
			throws Exception {
		TopLayerWatch watch = new TopLayerWatch(p, VideoSource.CAMERA, active);
		watchTopLayers(seconds, waitForTopLayer, watch);
		return watch;
	}

	/** The same wait for several videos: the extra time lasts while any of them lacks its top layer. */
	private void watchTopLayers(int seconds, boolean waitForTopLayer, TopLayerWatch... watches) throws Exception {
		long until = System.currentTimeMillis() + seconds * 1000L;
		long atMost = until + (waitForTopLayer ? TOP_LAYER_EXTRA_WAIT_S * 1000L : 0);
		boolean sent = false;
		while (System.currentTimeMillis() < until || (!sent && System.currentTimeMillis() < atMost)) {
			sent = true;
			for (TopLayerWatch watch : watches) {
				watch.sample();
				sent &= watch.topLayerSent();
			}
			long end = sent ? until : atMost;
			Thread.sleep(Math.max(0, Math.min(2000, end - System.currentTimeMillis())));
		}
		for (TopLayerWatch watch : watches) {
			watch.end();
		}
	}

	private static String uniqueRoom(String name) {
		return "passthrough-" + name + "-" + Long.toString(System.nanoTime() % 1_000_000_000L, 36);
	}

	private static String filepath(String room, String identity, String extension) {
		return "passthrough/" + room + "/" + identity + "." + extension;
	}

	/**
	 * A testapp instance publishing the synchronized synthetic media.
	 */
	private class Publisher {
		final OpenViduTestappUser user;
		final int instance;
		final String identity;
		int published;
		int unpublished;
		int mutes;
		int unmutes;
		// the <video>/<audio> element ids of the published cameras and microphones, in
		// publication order (the testapp lists tracks by sid, which is random)
		final List<String> cameras = new ArrayList<>();
		final List<String> microphones = new ArrayList<>();

		Publisher(OpenViduTestappUser user, int instance, String identity, int published) {
			this.user = user;
			this.instance = instance;
			this.identity = identity;
			this.published = published;
		}

		private void click(String css) {
			waitAndClick(user, "#openvidu-instance-" + instance + " " + css);
		}

		private void waitForEvent(String event, int count) throws Exception {
			user.getEventManager().waitUntilEventReaches(instance, event, "RoomEvent", count);
		}

		void addVideo() throws Exception {
			List<String> before = localIds("video", "camera");
			if (cameras.isEmpty()) {
				cameras.addAll(before);
			}
			publishCamera(user, instance, ++published);
			cameras.add(newId("video", "camera", before));
			parkMouse();
		}

		/**
		 * Moves the mouse off the button just clicked: its tooltip stays while the
		 * mouse is on it, and covers the controls of the track above it.
		 */
		private void parkMouse() {
			new Actions(user.getDriver()).moveToElement(user.getDriver().findElement(By.tagName("body")), 0, 300)
					.perform();
		}

		/** The element ids of the local tracks of that source, in the testapp's order. */
		private List<String> localIds(String kind, String source) {
			String selector = "#openvidu-instance-" + instance + " " + kind + ".local[id*='--" + source + "--']";
			return user.getDriver().findElements(By.cssSelector(selector)).stream().map(e -> e.getAttribute("id"))
					.collect(Collectors.toList());
		}

		private String newId(String kind, String source, List<String> before) throws InterruptedException {
			for (int attempt = 0; attempt < 40; attempt++) {
				for (String id : localIds(kind, source)) {
					if (!before.contains(id)) {
						return id;
					}
				}
				Thread.sleep(250);
			}
			throw new AssertionError("No new " + source + " track element appeared in instance " + instance);
		}

		void addAudio() throws Exception {
			List<String> before = localIds("audio", "microphone");
			if (microphones.isEmpty()) {
				microphones.addAll(before);
			}
			click(".add-audio-btn");
			waitForEvent("localTrackPublished", ++published);
			microphones.add(newId("audio", "microphone", before));
			parkMouse();
		}

		void addScreen() throws Exception {
			addScreen(false);
		}

		/** Shares the synthetic screen, with its audio too when asked (two tracks). */
		void addScreen(boolean audio) throws Exception {
			if (audio) {
				click(".options-screen-btn");
				Thread.sleep(300);
				// ScreenShareCaptureOptions: custom, video and audio
				clickXPath(user, "//a[contains(@href,'ScreenShareCaptureOptions')]/ancestor::div[1]"
						+ "//mat-radio-button[contains(., 'Custom')]");
				waitAndClick(user, "#screenShare-audio");
				waitAndClick(user, "#close-dialog-btn");
				Thread.sleep(300);
			}
			click(".add-screen-btn");
			published += audio ? 2 : 1;
			waitForEvent("localTrackPublished", published);
			parkMouse();
		}

		void unpublishScreen() throws Exception {
			click(SCREEN + " .publish-unpublish-video");
			waitForEvent("localTrackUnpublished", ++unpublished);
		}

		void muteScreen() throws Exception {
			click(SCREEN + " .mute-unmute-video");
			waitForEvent("trackMuted", ++mutes);
		}

		void unmuteScreen() throws Exception {
			click(SCREEN + " .mute-unmute-video");
			waitForEvent("trackUnmuted", ++unmutes);
		}

		/**
		 * Unpublishes the n-th camera still published (0-based, in publication order),
		 * which the list then forgets.
		 */
		void unpublishVideo(int n) throws Exception {
			if (cameras.isEmpty()) {
				cameras.addAll(localIds("video", "camera"));
			}
			String id = cameras.remove(n);
			click("app-video-track:has(video.local[id*='" + sidPart(id, "camera") + "']) .publish-unpublish-video");
			waitForEvent("localTrackUnpublished", ++unpublished);
		}

		/** Unpublishes the n-th microphone still published (0-based, in publication order). */
		void unpublishAudio(int n) throws Exception {
			if (microphones.isEmpty()) {
				microphones.addAll(localIds("audio", "microphone"));
			}
			String id = microphones.remove(n);
			click("app-audio-track:has(audio.local[id*='" + sidPart(id, "microphone")
					+ "']) mat-icon[aria-label='Unpublish track']");
			waitForEvent("localTrackUnpublished", ++unpublished);
		}

		/**
		 * The "--source--sid" part of a track element id: the id ends with the media
		 * stream id when it differs from the sid, and that one can change.
		 */
		private static String sidPart(String elementId, String source) {
			String marker = "--" + source + "--";
			int from = elementId.indexOf(marker);
			Assertions.assertTrue(from >= 0, "Not a " + source + " element id: " + elementId);
			int to = elementId.indexOf("--", from + marker.length());
			return to < 0 ? elementId.substring(from) : elementId.substring(from, to);
		}

		void unpublishVideo() throws Exception {
			unpublishCamera(user, instance, ++unpublished);
		}

		/**
		 * Names the tracks published from now on (TrackPublishOptions.name, which a
		 * reconnection keeps). The client gives none by default.
		 */
		void nameNextTracks(String name) throws Exception {
			click(".options-track-publish-btn");
			Thread.sleep(300);
			WebElement input = user.getDriver().findElement(By.id("trackPublish-name"));
			input.clear();
			input.sendKeys(name);
			waitAndClick(user, "#close-dialog-btn");
			Thread.sleep(300);
			parkMouse();
		}

		/** The LiveKit track id of the n-th camera still published (0-based, in publication order). */
		String cameraSid(int n) {
			return sidPart(cameras.get(n), "camera").substring("--camera--".length());
		}

		/**
		 * The screen shares published, LiveKit track id to client track id (the
		 * MediaStreamTrack id, which livekit-client publishes as the track's cid).
		 */
		Map<String, String> screenShares() {
			@SuppressWarnings("unchecked")
			List<List<String>> pairs = (List<List<String>>) ((JavascriptExecutor) user.getDriver())
					.executeScript("return [...window.room_" + instance + ".localParticipant.trackPublications.values()]"
							+ ".filter(p => p.source === 'screen_share' && p.track && p.trackSid)"
							+ ".map(p => [p.trackSid, p.track.mediaStreamTrack.id]);");
			Map<String, String> screens = new LinkedHashMap<>();
			pairs.forEach(pair -> screens.put(pair.get(0), pair.get(1)));
			return screens;
		}

		/** The LiveKit track id of the screen share of that client track id. */
		String sidOfClientId(Map<String, String> screens, String clientId) {
			return screens.entrySet().stream().filter(e -> e.getValue().equals(clientId)).map(Map.Entry::getKey)
					.findFirst().orElseThrow(() -> new AssertionError(
							"No screen share kept its client track id " + clientId + ": " + screens));
		}

		void muteScreenShare(String sid) throws Exception {
			((JavascriptExecutor) user.getDriver()).executeScript("return window.room_" + instance
					+ ".localParticipant.trackPublications.get(arguments[0]).mute().then(() => null);", sid);
			waitForEvent("trackMuted", ++mutes);
		}

		void unmuteScreenShare(String sid) throws Exception {
			((JavascriptExecutor) user.getDriver()).executeScript("return window.room_" + instance
					+ ".localParticipant.trackPublications.get(arguments[0]).unmute().then(() => null);", sid);
			waitForEvent("trackUnmuted", ++unmutes);
		}

		/**
		 * A full reconnection of livekit-client (it leaves and joins again), which
		 * publishes every track again under a new track id: returns once all are.
		 */
		void fullReconnect() throws Exception {
			String tracks = "[...window.room_" + instance + ".localParticipant.trackPublications.values()]";
			@SuppressWarnings("unchecked")
			List<String> before = (List<String>) ((JavascriptExecutor) user.getDriver())
					.executeScript("return " + tracks + ".map(p => p.trackSid);");
			((JavascriptExecutor) user.getDriver())
					.executeScript("window.room_" + instance + ".simulateScenario('full-reconnect');");
			long deadline = System.currentTimeMillis() + 30000;
			while (true) {
				@SuppressWarnings("unchecked")
				List<String> now = (List<String>) ((JavascriptExecutor) user.getDriver())
						.executeScript("return " + tracks + ".map(p => p.trackSid || '');");
				if (now.size() == before.size() && now.stream().noneMatch(sid -> sid.isEmpty() || before.contains(sid))) {
					break;
				}
				Assertions.assertTrue(System.currentTimeMillis() < deadline,
						"The tracks were not published again after a full reconnection: " + before + " -> " + now);
				Thread.sleep(250);
			}
			published += before.size();
		}

		void unpublishAudio() throws Exception {
			click(MICROPHONE + " mat-icon[aria-label='Unpublish track']");
			waitForEvent("localTrackUnpublished", ++unpublished);
		}

		void muteVideo() throws Exception {
			click(CAMERA + " .mute-unmute-video");
			waitForEvent("trackMuted", ++mutes);
		}

		void unmuteVideo() throws Exception {
			click(CAMERA + " .mute-unmute-video");
			waitForEvent("trackUnmuted", ++unmutes);
		}

		void muteAudio() throws Exception {
			click(MICROPHONE + " mat-icon[aria-label='Mute/Unmute audio']");
			waitForEvent("trackMuted", ++mutes);
		}

		void unmuteAudio() throws Exception {
			click(MICROPHONE + " mat-icon[aria-label='Mute/Unmute audio']");
			waitForEvent("trackUnmuted", ++unmutes);
		}

		/** The video codec of the tracks published from now on. */
		void setVideoCodec(String codec) throws Exception {
			click(".options-track-publish-btn");
			Thread.sleep(300);
			selectVideoCodec(user, codec);
			waitAndClick(user, "#close-dialog-btn");
			Thread.sleep(300);
		}

		void leave() throws Exception {
			click(".disconnect-btn");
			waitForEvent("disconnected", 1);
		}
	}

	/**
	 * Opens a browser with the testapp, replaces its camera, screen and microphone
	 * by the synchronized synthetic media, and joins room as identity publishing
	 * the given tracks (codec is the video codec, without backup codec).
	 */
	private Publisher joinPublisher(String browser, String room, String identity, String codec, boolean simulcast,
			boolean audio, boolean video) throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp(browser);
		((JavascriptExecutor) user.getDriver()).executeScript(syncMediaScript);
		return addPublisherInstance(user, room, identity, codec, simulcast, audio, video);
	}

	private Publisher addPublisherInstance(OpenViduTestappUser user, String room, String identity, String codec,
			boolean simulcast, boolean audio, boolean video) throws Exception {
		int instance = user.getDriver().findElements(By.cssSelector("app-openvidu-instance")).size();
		this.addPublisher(user, false, simulcast, true, false, audio, video, null, null, null);
		this.waitAndClick(user, "#room-options-btn-" + instance);
		Thread.sleep(300);
		// enabled by default: the recording must see the selected codec only
		user.getDriver().findElement(By.id("trackPublish-backupCodec")).click();
		this.selectVideoCodec(user, codec);
		this.waitAndClick(user, "#close-dialog-btn");
		Thread.sleep(300);
		WebElement roomInput = user.getDriver().findElement(By.id("room-name-input-" + instance));
		roomInput.clear();
		roomInput.sendKeys(room);
		WebElement identityInput = user.getDriver().findElement(By.id("participant-name-input-" + instance));
		identityInput.clear();
		identityInput.sendKeys(identity);
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + instance + " .connect-btn"))
				.sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches(instance, "connected", "RoomEvent", 1);
		Publisher publisher = new Publisher(user, instance, identity, (audio ? 1 : 0) + (video ? 1 : 0));
		if (publisher.published > 0) {
			publisher.waitForEvent("localTrackPublished", publisher.published);
		}
		if (audio) {
			publishedTrack(room, identity, TrackSource.MICROPHONE);
		}
		if (video) {
			publishedTrack(room, identity, TrackSource.CAMERA);
		}
		return publisher;
	}

	/**
	 * Selects the video codec in the open publish options dialog, verifying the
	 * selection (option ids are lower case, the select shows them upper case).
	 */
	private void clickXPath(OpenViduTestappUser user, String xpath) {
		user.getWaiter().until(ExpectedConditions.elementToBeClickable(By.xpath(xpath))).click();
	}

	private void selectVideoCodec(OpenViduTestappUser user, String codec) throws InterruptedException {
		String expected = codec.toUpperCase(Locale.ROOT);
		By select = By.cssSelector("#trackPublish-videoCodec mat-select");
		for (int attempt = 1; attempt <= 5; attempt++) {
			this.waitAndClick(user, "#trackPublish-videoCodec");
			this.waitAndClick(user, "#mat-option-" + codec.toLowerCase(Locale.ROOT));
			Thread.sleep(300);
			if (expected.equals(user.getDriver().findElement(select).getText().trim())) {
				return;
			}
			if (!user.getDriver().findElements(By.cssSelector(".cdk-overlay-backdrop")).isEmpty()) {
				new Actions(user.getDriver()).sendKeys(Keys.ESCAPE).perform();
				Thread.sleep(300);
			}
		}
		Assertions.fail("Could not select video codec " + expected);
	}

	/**
	 * The track of the given source published by the participant, as the server
	 * sees it: once its media arrives, which is when subscribers such as the
	 * egress see it.
	 */
	private TrackInfo publishedTrack(String room, String identity, TrackSource source) throws Exception {
		for (int attempt = 0; attempt < 120; attempt++) {
			ParticipantInfo participant = LK.getParticipant(room, identity).execute().body();
			if (participant != null) {
				for (TrackInfo track : participant.getTracksList()) {
					if (track.getSource() == source) {
						return track;
					}
				}
			}
			Thread.sleep(250);
		}
		throw new AssertionError(identity + " has no " + source + " track in room " + room);
	}

	// ------------------------------------------------------------------------
	// Egress API (Twirp JSON: the Java server SDK predates the PASSTHROUGH preset)
	// ------------------------------------------------------------------------

	private static class TwirpException extends IOException {
		final int httpStatus;

		TwirpException(int httpStatus, String body) {
			super("HTTP " + httpStatus + ": " + body);
			this.httpStatus = httpStatus;
		}
	}

	private JsonObject twirp(String service, String method, JsonObject body) throws IOException {
		AccessToken token = new AccessToken(LIVEKIT_API_KEY, LIVEKIT_API_SECRET);
		token.setIdentity("participant-passthrough-e2e");
		token.addGrants(new RoomRecord(true), new RoomCreate(true), new RoomList(true));
		if (body.has("room")) {
			// RemoveParticipant and the like: admin of that room
			token.addGrants(new RoomAdmin(true), new RoomName(body.get("room").getAsString()));
		}
		Request request = new Request.Builder().url(LIVEKIT_HTTP_URL + "twirp/livekit." + service + "/" + method)
				.header("Authorization", "Bearer " + token.toJwt()).post(RequestBody.create(body.toString(), JSON))
				.build();
		try (Response response = LK_HTTP_CLIENT.newCall(request).execute()) {
			String text = response.body().string();
			if (!response.isSuccessful()) {
				throw new TwirpException(response.code(), text);
			}
			return JsonParser.parseString(text).getAsJsonObject();
		}
	}

	private JsonObject egressApi(String method, JsonObject body) throws IOException {
		return twirp("Egress", method, body);
	}

	private void assertRejected(String method, JsonObject body, String reason) throws IOException {
		try {
			JsonObject info = egressApi(method, body);
			Assertions.fail(method + " must be rejected, it started egress " + info + " for " + body);
		} catch (TwirpException e) {
			Assertions.assertEquals(400, e.httpStatus, "Unexpected rejection of " + body + ": " + e.getMessage());
			Assertions.assertTrue(e.getMessage().contains(reason),
					"The rejection of " + body + " must mention '" + reason + "': " + e.getMessage());
			log.info("Rejected as expected: {}", e.getMessage());
		}
	}

	private static JsonObject fileOutput(String filepath) {
		JsonObject file = new JsonObject();
		file.addProperty("filepath", filepath);
		return file;
	}

	private static JsonArray streamOutputs(String url) {
		JsonObject stream = new JsonObject();
		JsonArray urls = new JsonArray();
		urls.add(url);
		stream.add("urls", urls);
		JsonArray streams = new JsonArray();
		streams.add(stream);
		return streams;
	}

	private static JsonObject participantRecordingRequest(String room, String identity, String filepath) {
		JsonObject request = new JsonObject();
		request.addProperty("room_name", room);
		request.addProperty("identity", identity);
		request.addProperty("preset", "PASSTHROUGH");
		JsonArray files = new JsonArray();
		files.add(fileOutput(filepath));
		request.add("file_outputs", files);
		return request;
	}

	/**
	 * StartEgress with preset PASSTHROUGH and a MediaSource naming a whole
	 * participant: participant_video and an audio route of the same identity.
	 */
	private String startParticipantRecording(String room, String identity, String filepath) throws IOException {
		return startParticipantRecording(room, identity, filepath, false);
	}

	private String startParticipantRecording(String room, String identity, String filepath, boolean screenShare)
			throws IOException {
		JsonObject media = new JsonObject();
		media.add("participant_video", participantVideo(identity, screenShare));
		media.add("audio", audioRoutes(audioRoute("participant_identity", identity)));
		String egressId = egressApi("StartEgress", mediaRecordingRequest(room, media, filepath)).get("egress_id")
				.getAsString();
		log.info("Started Participant Passthrough egress {} of {} in room {}", egressId, identity, room);
		return egressId;
	}

	/**
	 * The deprecated StartParticipantEgress with preset PASSTHROUGH, which Auto
	 * Egress sends.
	 */
	private String startDeprecatedParticipantRecording(String room, String identity, String filepath)
			throws IOException {
		String egressId = egressApi("StartParticipantEgress", participantRecordingRequest(room, identity, filepath))
				.get("egress_id").getAsString();
		log.info("Started Participant Passthrough egress {} of {} in room {} with StartParticipantEgress", egressId,
				identity, room);
		return egressId;
	}

	private static JsonObject participantVideo(String identity, boolean preferScreenShare) {
		JsonObject video = new JsonObject();
		video.addProperty("identity", identity);
		if (preferScreenShare) {
			video.addProperty("prefer_screen_share", true);
		}
		return video;
	}

	private static JsonObject audioRoute(String match, String value) {
		JsonObject route = new JsonObject();
		route.addProperty(match, value);
		return route;
	}

	private static JsonObject audioRoutes(JsonObject... routes) {
		JsonObject audio = new JsonObject();
		JsonArray array = new JsonArray();
		Arrays.stream(routes).forEach(array::add);
		audio.add("routes", array);
		return audio;
	}

	private static JsonObject mediaRecordingRequest(String room, JsonObject media, String filepath) {
		JsonObject request = new JsonObject();
		request.addProperty("room_name", room);
		request.add("media", media);
		request.addProperty("preset", "PASSTHROUGH");
		JsonObject output = new JsonObject();
		output.add("file", fileOutput(filepath));
		JsonArray outputs = new JsonArray();
		outputs.add(output);
		request.add("outputs", outputs);
		return request;
	}

	/**
	 * StartEgress with a MediaSource of chosen tracks and preset PASSTHROUGH.
	 */
	private String startMediaRecording(String room, JsonObject media, String filepath) throws IOException {
		String egressId = egressApi("StartEgress", mediaRecordingRequest(room, media, filepath)).get("egress_id")
				.getAsString();
		log.info("Started Participant Passthrough egress {} of {} in room {}", egressId, media, room);
		return egressId;
	}

	private JsonObject getEgress(String egressId) throws IOException {
		JsonObject request = new JsonObject();
		request.addProperty("egress_id", egressId);
		JsonArray items = egressApi("ListEgress", request).getAsJsonArray("items");
		return items == null || items.isEmpty() ? null : items.get(0).getAsJsonObject();
	}

	private static String status(JsonObject info) {
		return info == null || !info.has("status") ? "unknown" : info.get("status").getAsString();
	}

	private JsonObject waitUntilEgressStatus(String egressId, String status, int timeoutSeconds) throws Exception {
		long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
		JsonObject info = null;
		while (System.currentTimeMillis() < deadline) {
			info = getEgress(egressId);
			String current = status(info);
			if (status.equals(current)) {
				return info;
			}
			if (List.of("EGRESS_FAILED", "EGRESS_ABORTED").contains(current)) {
				Assertions.fail("Egress " + egressId + " ended as " + current + " waiting for " + status + ": " + info);
			}
			Thread.sleep(250);
		}
		Assertions.fail("Timeout waiting for egress " + egressId + " to reach " + status + ", last seen: " + info);
		return null;
	}

	private JsonObject waitUntilEgressEnds(String egressId, int timeoutSeconds) throws Exception {
		long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
		JsonObject info = null;
		while (System.currentTimeMillis() < deadline) {
			info = getEgress(egressId);
			if (List.of("EGRESS_COMPLETE", "EGRESS_FAILED", "EGRESS_ABORTED", "EGRESS_LIMIT_REACHED")
					.contains(status(info))) {
				return info;
			}
			Thread.sleep(250);
		}
		Assertions.fail("Timeout waiting for egress " + egressId + " to end, last seen: " + info);
		return null;
	}

	private JsonObject stopEgress(String egressId) throws IOException {
		JsonObject request = new JsonObject();
		request.addProperty("egress_id", egressId);
		return egressApi("StopEgress", request);
	}

	private void stopAllActiveEgresses() {
		try {
			JsonObject request = new JsonObject();
			request.addProperty("active", true);
			JsonArray items = egressApi("ListEgress", request).getAsJsonArray("items");
			if (items == null) {
				return;
			}
			for (JsonElement item : items) {
				String egressId = item.getAsJsonObject().get("egress_id").getAsString();
				log.info("Stopping leftover egress {}", egressId);
				try {
					stopEgress(egressId);
				} catch (IOException e) {
					log.warn("Could not stop egress {}: {}", egressId, e.getMessage());
				}
			}
		} catch (IOException e) {
			log.warn("Could not list active egresses: {}", e.getMessage());
		}
	}

	/**
	 * CreateRoom with an Auto Egress (RoomEgress) that records every participant
	 * who publishes, from their first track, with Participant Passthrough (preset
	 * PASSTHROUGH) into filepath.
	 */
	private void createRoomWithAutoPassthrough(String room, String filepath) throws IOException {
		createRoomWithAutoEgress(room, "PASSTHROUGH", filepath);
	}

	/** The same with any preset of a Participant Egress. */
	private void createRoomWithAutoEgress(String room, String preset, String filepath) throws IOException {
		JsonObject participant = new JsonObject();
		participant.addProperty("preset", preset);
		JsonArray files = new JsonArray();
		files.add(fileOutput(filepath));
		participant.add("file_outputs", files);
		JsonObject egress = new JsonObject();
		egress.add("participant", participant);
		JsonObject createRoom = new JsonObject();
		createRoom.addProperty("name", room);
		createRoom.add("egress", egress);
		twirp("RoomService", "CreateRoom", createRoom);
		log.info("Created room {} with Auto Egress {}", room, egress);
	}

	private void removeParticipant(String room, String identity) throws IOException {
		JsonObject remove = new JsonObject();
		remove.addProperty("room", room);
		remove.addProperty("identity", identity);
		twirp("RoomService", "RemoveParticipant", remove);
		log.info("Removed {} from room {}", identity, room);
	}

	/** Whether the n-th file of an egress is finalized and uploaded. */
	private static boolean fileComplete(JsonObject info, int n) {
		JsonArray files = info.getAsJsonArray("file_results");
		if (files == null || files.size() <= n) {
			return false;
		}
		JsonObject file = files.get(n).getAsJsonObject();
		return file.has("ended_at") && file.get("ended_at").getAsLong() > 0 && file.has("location")
				&& !file.get("location").getAsString().isEmpty();
	}

	/** CreateRoom with a Room Composite PARTICIPANT_PASSTHROUGH started with it. */
	private void createRoomWithRoomEgress(String room, String filepath) throws IOException {
		JsonObject composite = new JsonObject();
		composite.addProperty("layout", ROOM_PASSTHROUGH_LAYOUT);
		JsonArray files = new JsonArray();
		files.add(fileOutput(filepath));
		composite.add("file_outputs", files);
		JsonObject egress = new JsonObject();
		egress.add("room", composite);
		JsonObject createRoom = new JsonObject();
		createRoom.addProperty("name", room);
		createRoom.add("egress", egress);
		twirp("RoomService", "CreateRoom", createRoom);
		log.info("Created room {} with a Room Composite {}", room, egress);
	}

	/** CreateRoom, with a departure timeout in seconds when above 0. */
	private void createRoom(String room, int departureTimeout) throws IOException {
		JsonObject createRoom = new JsonObject();
		createRoom.addProperty("name", room);
		if (departureTimeout > 0) {
			createRoom.addProperty("departure_timeout", departureTimeout);
		}
		twirp("RoomService", "CreateRoom", createRoom);
	}

	private void deleteRoom(String room) throws IOException {
		JsonObject deleteRoom = new JsonObject();
		deleteRoom.addProperty("room", room);
		twirp("RoomService", "DeleteRoom", deleteRoom);
	}

	private boolean roomExists(String room) throws IOException {
		JsonObject listRooms = new JsonObject();
		JsonArray names = new JsonArray();
		names.add(room);
		listRooms.add("names", names);
		JsonArray rooms = twirp("RoomService", "ListRooms", listRooms).getAsJsonArray("rooms");
		return rooms != null && !rooms.isEmpty();
	}

	/** StartRoomCompositeEgress with the reserved layout PARTICIPANT_PASSTHROUGH. */
	private static JsonObject roomPassthroughRequest(String room, String filepath) {
		JsonObject request = new JsonObject();
		request.addProperty("room_name", room);
		request.addProperty("layout", ROOM_PASSTHROUGH_LAYOUT);
		JsonArray files = new JsonArray();
		files.add(fileOutput(filepath));
		request.add("file_outputs", files);
		return request;
	}

	/** The same through StartEgress, with a template source. */
	private static JsonObject roomPassthroughTemplateRequest(String room, String filepath) {
		JsonObject template = new JsonObject();
		template.addProperty("layout", ROOM_PASSTHROUGH_LAYOUT);
		JsonObject request = new JsonObject();
		request.addProperty("room_name", room);
		request.add("template", template);
		JsonObject output = new JsonObject();
		output.add("file", fileOutput(filepath));
		JsonArray outputs = new JsonArray();
		outputs.add(output);
		request.add("outputs", outputs);
		return request;
	}

	/**
	 * Starts a Room Composite with layout PARTICIPANT_PASSTHROUGH: every participant
	 * who publishes is recorded with Participant Passthrough into filepath. Returns
	 * the call's response.
	 */
	private JsonObject startRoomPassthrough(String room, String filepath) throws IOException {
		JsonObject info = egressApi("StartRoomCompositeEgress", roomPassthroughRequest(room, filepath));
		log.info("Started Room Composite PARTICIPANT_PASSTHROUGH {} in room {}", info.get("egress_id").getAsString(),
				room);
		return info;
	}

	/** The names of the files of an egress, in its order. */
	private static List<String> fileNames(JsonObject info) {
		JsonArray files = info.getAsJsonArray("file_results");
		List<String> names = new ArrayList<>();
		if (files != null) {
			files.forEach(f -> names.add(f.getAsJsonObject().get("filename").getAsString()));
		}
		return names;
	}

	/** A file of a participant, named after AUTO_FILEPATH. */
	private static Predicate<String> isFileOf(String room, String identity) {
		return name -> name.startsWith("passthrough/" + room + "/" + identity + "-");
	}

	/** Waits until the files of an egress satisfy a condition: returns its EgressInfo. */
	private JsonObject waitForFiles(String egressId, Predicate<List<String>> condition, String what) throws Exception {
		long deadline = System.currentTimeMillis() + 30000;
		JsonObject info = getEgress(egressId);
		while (!condition.test(fileNames(info))) {
			Assertions.assertTrue(System.currentTimeMillis() < deadline,
					"The files of " + egressId + " must " + what + ": " + fileNames(info) + " in " + info);
			Thread.sleep(250);
			info = getEgress(egressId);
		}
		return info;
	}

	/** Every file of an egress finalized and uploaded. */
	private static void assertFilesComplete(JsonObject info) {
		Assertions.assertFalse(fileNames(info).isEmpty(), "Files expected: " + info);
		for (JsonElement f : info.getAsJsonArray("file_results")) {
			JsonObject file = f.getAsJsonObject();
			Assertions.assertTrue(file.has("ended_at") && file.get("ended_at").getAsLong() > 0,
					"Finalized: " + file);
			Assertions.assertTrue(file.has("location") && !file.get("location").getAsString().isEmpty(),
					"Uploaded: " + file);
		}
	}

	/** Whether bob's files of an egress are all finalized. */
	private static boolean bobFilesComplete(JsonObject info, String room) {
		for (JsonElement f : info.getAsJsonArray("file_results")) {
			JsonObject file = f.getAsJsonObject();
			if (isFileOf(room, "bob").test(file.get("filename").getAsString())
					&& (!file.has("ended_at") || file.get("ended_at").getAsLong() == 0)) {
				return false;
			}
		}
		return true;
	}

	/** ListEgress of the room lists that egress alone. */
	private void assertOnlyEgress(String room, String egressId) throws IOException {
		List<JsonObject> egresses = roomEgresses(room);
		Assertions.assertEquals(List.of(egressId),
				egresses.stream().map(info -> info.get("egress_id").getAsString()).collect(Collectors.toList()),
				"ListEgress must list the Room Composite alone: " + egresses);
	}

	/** The egress's manifest_location, empty until its first upload. */
	private static String manifestLocation(JsonObject info) {
		return info.has("manifest_location") ? info.get("manifest_location").getAsString() : "";
	}

	/**
	 * The manifest of a Room Composite with layout PARTICIPANT_PASSTHROUGH, at its
	 * manifest_location.
	 */
	private JsonObject roomManifest(JsonObject info) throws Exception {
		String location = manifestLocation(info);
		Assertions.assertFalse(location.isEmpty(), "The egress must give its manifest's location: " + info);
		int bucket = location.indexOf(MINIO_BUCKET + "/");
		String key = bucket >= 0 ? location.substring(bucket + MINIO_BUCKET.length() + 1) : location;
		Path local = newDownloadDir("room-composite-passthrough")
				.resolve(info.get("egress_id").getAsString() + ".json");
		minio.downloadObject(DownloadObjectArgs.builder().bucket(MINIO_BUCKET).object(key).filename(local.toString())
				.build());
		return JsonParser.parseString(new String(Files.readAllBytes(local), StandardCharsets.UTF_8)).getAsJsonObject();
	}

	/**
	 * The files of a Room Composite with layout PARTICIPANT_PASSTHROUGH, downloaded
	 * and grouped by participant (one stay each), in name order: each with that
	 * participant's part of the manifest, as their own Participant Passthrough
	 * Egress would have it.
	 */
	private Map<String, Recordings> roomRecordings(JsonObject info) throws Exception {
		JsonObject manifest = roomManifest(info);
		Assertions.assertEquals(info.get("egress_id").getAsString(), manifest.get("egress_id").getAsString(),
				"The manifest of the egress: " + manifest);
		Map<String, String> participantOf = new LinkedHashMap<>();
		for (JsonElement f : manifest.getAsJsonArray("files")) {
			JsonObject file = f.getAsJsonObject();
			participantOf.put(file.get("filename").getAsString(), file.get("publisher_identity").getAsString());
		}
		Assertions.assertEquals(new java.util.TreeSet<>(fileNames(info)), new java.util.TreeSet<>(participantOf.keySet()),
				"The manifest must list every file of the egress: " + manifest);
		Map<String, Recordings> recordings = new java.util.TreeMap<>();
		Path dir = newDownloadDir("room-composite-passthrough");
		for (String key : fileNames(info)) {
			Path local = dir.resolve(Paths.get(key).getFileName());
			minio.downloadObject(DownloadObjectArgs.builder().bucket(MINIO_BUCKET).object(key)
					.filename(local.toString()).build());
			recordings.computeIfAbsent(participantOf.get(key), identity -> new Recordings()).add(key,
					Recording.analyze(local));
		}
		for (Map.Entry<String, Recordings> participant : recordings.entrySet()) {
			JsonObject own = new JsonObject();
			own.addProperty("publisher_identity", participant.getKey());
			own.addProperty("room_name", manifest.get("room_name").getAsString());
			JsonArray tracks = new JsonArray();
			for (JsonElement track : manifest.getAsJsonArray("tracks")) {
				if (participant.getKey().equals(track.getAsJsonObject().get("publisher_identity").getAsString())) {
					tracks.add(track);
				}
			}
			own.add("tracks", tracks);
			participant.getValue().manifest = own;
		}
		return recordings;
	}

	/** Every egress of a room, active or ended. */
	private List<JsonObject> roomEgresses(String room) throws IOException {
		JsonObject request = new JsonObject();
		request.addProperty("room_name", room);
		JsonArray items = egressApi("ListEgress", request).getAsJsonArray("items");
		List<JsonObject> egresses = new ArrayList<>();
		if (items != null) {
			items.forEach(item -> egresses.add(item.getAsJsonObject()));
		}
		return egresses;
	}

	/** The participant a Participant egress records, null for another kind of egress. */
	private static String recordedIdentity(JsonObject info) {
		return info.has("participant") ? info.getAsJsonObject("participant").get("identity").getAsString() : null;
	}

	/** The participants the Participant egresses of a room record, sorted: once per egress. */
	private List<String> recordedIdentities(String room) throws IOException {
		return roomEgresses(room).stream().map(OpenViduTestAppE2eEgressProTest::recordedIdentity)
				.filter(Objects::nonNull).sorted().collect(Collectors.toList());
	}

	/**
	 * Waits for Auto Egress to start recording identity in room, with an egress
	 * not among known (which it is added to), and for that egress to be active:
	 * returns its id. The request is the room's: a Participant Passthrough one.
	 */
	private String waitForAutoEgress(String room, String identity, List<String> known) throws Exception {
		return waitForAutoEgress(room, identity, known, "PASSTHROUGH");
	}

	/** The same for a room whose Auto Egress has another preset. */
	private String waitForAutoEgress(String room, String identity, List<String> known, String preset) throws Exception {
		long deadline = System.currentTimeMillis() + 30000;
		while (System.currentTimeMillis() < deadline) {
			for (JsonObject info : roomEgresses(room)) {
				String egressId = info.get("egress_id").getAsString();
				if (identity.equals(recordedIdentity(info)) && !known.contains(egressId)) {
					known.add(egressId);
					JsonObject request = info.getAsJsonObject("participant");
					Assertions.assertTrue(request.has("preset") && preset.equals(request.get("preset").getAsString()),
							"Auto Egress must record " + identity + " with the room's " + preset + " request: " + info);
					waitUntilEgressStatus(egressId, "EGRESS_ACTIVE", 30);
					log.info("Auto Egress {} records {} in room {}", egressId, identity, room);
					return egressId;
				}
			}
			Thread.sleep(250);
		}
		Assertions.fail("Auto Egress did not start recording " + identity + " in room " + room + ": "
				+ roomEgresses(room));
		return null;
	}

	// ------------------------------------------------------------------------
	// Recordings
	// ------------------------------------------------------------------------

	/**
	 * A count the egress logged when it finalized the file of egressId ("remux file
	 * finalized"), read from its container log since the given instant.
	 */
	private static int remuxFinalizedCount(String egressId, String since, String field) throws Exception {
		Exec logs = Exec.run(60, "sh", "-c", "docker logs --since " + since + " " + EGRESS_CONTAINER
				+ " 2>&1 | grep -F '\"egressID\": \"" + egressId + "\"' | grep -F 'remux file finalized'");
		Matcher m = Pattern.compile("\"" + field + "\": (\\d+)").matcher(logs.stdout);
		Assertions.assertTrue(m.find(), "The egress logged no \"remux file finalized\" with " + field + " for "
				+ egressId + ": " + logs.stdout + logs.stderr);
		return Integer.parseInt(m.group(1));
	}

	/**
	 * Stops the egress and downloads its file: a recording with a single file (the
	 * camera file, or the requested file of a request for chosen tracks).
	 */
	private Recording stopAndGetRecording(String egressId) throws Exception {
		stopEgress(egressId);
		return getRecording(waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 30));
	}

	/** Stops the egress and downloads every file of it. */
	private Recordings stopAndGetRecordings(String egressId) throws Exception {
		stopEgress(egressId);
		return getRecordings(waitUntilEgressStatus(egressId, "EGRESS_COMPLETE", 30));
	}

	/** The storage keys of the files of an egress, the camera file first. */
	private static List<String> fileKeys(JsonObject egressInfo) {
		JsonArray files = egressInfo.getAsJsonArray("file_results");
		if (files != null && !files.isEmpty()) {
			return files.asList().stream().map(f -> f.getAsJsonObject().get("filename").getAsString())
					.collect(Collectors.toList());
		}
		Assertions.assertTrue(egressInfo.has("file"), "The egress has no file: " + egressInfo);
		return List.of(egressInfo.getAsJsonObject("file").get("filename").getAsString());
	}

	/** The storage key of the first file of an egress: the camera file. */
	private static String fileKey(JsonObject egressInfo) {
		return fileKeys(egressInfo).get(0);
	}

	/**
	 * Downloads the only file of a completed egress from MinIO: the test expects
	 * no screen file and no file of a single track.
	 */
	private Recording getRecording(JsonObject egressInfo) throws Exception {
		Recordings recordings = getRecordings(egressInfo);
		recordings.assertFiles("camera");
		return recordings.camera();
	}

	/**
	 * Downloads every file of a completed egress from MinIO, and its manifest.
	 */
	private Recordings getRecordings(JsonObject egressInfo) throws Exception {
		Recordings recordings = new Recordings();
		Path dir = newDownloadDir("participant-passthrough");
		for (String key : fileKeys(egressInfo)) {
			Path local = dir.resolve(Paths.get(key).getFileName());
			minio.downloadObject(DownloadObjectArgs.builder().bucket(MINIO_BUCKET).object(key)
					.filename(local.toString()).build());
			recordings.add(key, Recording.analyze(local));
		}
		recordings.manifest = getManifest(egressInfo.get("egress_id").getAsString());
		return recordings;
	}

	/**
	 * Downloads the manifest of a completed egress from MinIO: it sits next to the
	 * files, named after the egress id.
	 */
	private JsonObject getManifest(String egressId) throws Exception {
		String key = fileKey(getEgress(egressId));
		String manifestKey = key.substring(0, key.lastIndexOf('/') + 1) + egressId + ".json";
		Path local = newDownloadDir("participant-passthrough").resolve(egressId + ".json");
		minio.downloadObject(DownloadObjectArgs.builder().bucket(MINIO_BUCKET).object(manifestKey)
				.filename(local.toString()).build());
		return JsonParser.parseString(new String(Files.readAllBytes(local), StandardCharsets.UTF_8)).getAsJsonObject();
	}

	/**
	 * The manifest of a request for chosen tracks (screen_share, a MediaSource):
	 * the tracks in the requested file, whose group says what the track is (a
	 * screen share is "screen"), not which file the request put it in, and the
	 * tracks in files of their own (group "track").
	 */
	private void assertChosenTracksManifest(String egressId, int requested, int own) throws Exception {
		JsonObject manifest = getManifest(egressId);
		String key = fileKey(getEgress(egressId));
		JsonArray entries = manifest.getAsJsonArray("tracks");
		Assertions.assertEquals(requested + own, entries.size(), "Manifest tracks: " + manifest);
		int inRequested = 0;
		for (JsonElement entry : entries) {
			JsonObject track = entry.getAsJsonObject();
			String source = track.get("source").getAsString();
			if (key.equals(track.get("file").getAsString())) {
				inRequested++;
				Assertions.assertEquals(source.startsWith("screen_share") ? "screen" : "camera",
						track.get("group").getAsString(), "The group of the " + source + " track: " + manifest);
			} else {
				Assertions.assertEquals("track", track.get("group").getAsString(),
						"A track in a file of its own: " + manifest);
				Assertions.assertTrue(
						Recordings.suffixOf(track.get("file").getAsString()).startsWith("-" + source + "-TR_"),
						"The file of a single track is named after its source and track id: " + manifest);
			}
		}
		Assertions.assertEquals(requested, inRequested, "Tracks in the requested file: " + manifest);
	}

	/** The LiveKit tracks that wrote a manifest track, in order. */
	private static List<String> trackIds(JsonObject track) {
		List<String> ids = new ArrayList<>();
		track.getAsJsonArray("track_ids").forEach(id -> ids.add(id.getAsString()));
		return ids;
	}

	/** The first manifest track of a file and kind. */
	private static JsonObject manifestTrack(JsonObject manifest, String group, String kind) {
		JsonArray tracks = manifest.getAsJsonArray("tracks");
		Assertions.assertNotNull(tracks, "The manifest must list the tracks: " + manifest);
		for (JsonElement e : tracks) {
			JsonObject track = e.getAsJsonObject();
			if (group.equals(track.get("group").getAsString()) && kind.equals(track.get("kind").getAsString())) {
				return track;
			}
		}
		Assertions.fail("No " + kind + " track of the " + group + " file in the manifest: " + manifest);
		return null;
	}

	/**
	 * Where an active egress writes the file of a label (see Recordings), inside
	 * the egress container: the camera file is the one the egress reports while
	 * active, the others are next to it.
	 */
	private String fileBeingRecorded(String egressId, String group) throws Exception {
		String name = Paths.get(fileKey(getEgress(egressId))).getFileName().toString();
		String dir = EGRESS_TMP_DIR + "/" + egressId;
		if ("camera".equals(group)) {
			return dir + "/" + name;
		}
		String base = name.substring(0, name.lastIndexOf('.'))
				+ (group.startsWith("track:") ? "-" + group.substring("track:".length()) + "-TR_" : "-" + group + ".");
		Exec ls = Exec.run(30, "docker", "exec", EGRESS_CONTAINER, "ls", dir);
		for (String entry : ls.stdout.split("\\s+")) {
			if (entry.startsWith(base)) {
				return dir + "/" + entry;
			}
		}
		Assertions.fail("No " + group + " file being recorded in " + dir + ": " + ls.stdout + ls.stderr);
		return null;
	}

	/**
	 * Copies the camera file an active egress is writing, from the egress
	 * container.
	 */
	private Recording snapshotRecordingInProgress(String egressId) throws Exception {
		return snapshotRecordingInProgress(egressId, "camera");
	}

	/** Copies the file of a group an active egress is writing. */
	private Recording snapshotRecordingInProgress(String egressId, String group) throws Exception {
		String remote = fileBeingRecorded(egressId, group);
		Path local = newDownloadDir("participant-passthrough-live").resolve(Paths.get(remote).getFileName());
		Exec copy = Exec.run(60, "docker", "cp", EGRESS_CONTAINER + ":" + remote, local.toString());
		Assertions.assertEquals(0, copy.exitCode, "Could not copy the file being recorded: " + copy.stderr);
		return Recording.analyze(local);
	}

	/**
	 * Plays (demuxes and decodes every track of) the camera file an active egress
	 * is writing, in place, with GStreamer inside the egress container.
	 */
	private void playInPlace(String egressId) throws Exception {
		playInPlace(egressId, "camera");
	}

	/** Plays the file of a group an active egress is writing, in place. */
	private void playInPlace(String egressId, String group) throws Exception {
		String remote = fileBeingRecorded(egressId, group);
		Exec play = Exec.run(120, "docker", "exec", EGRESS_CONTAINER, "gst-launch-1.0", "-q", "playbin",
				"uri=file://" + remote, "video-sink=fakesink", "audio-sink=fakesink");
		log.info("Played {} while recording: exit {} {}", remote, play.exitCode, play.stderr.trim());
		Assertions.assertEquals(0, play.exitCode,
				"GStreamer could not play the file being recorded: " + play.stdout + play.stderr);
		Assertions.assertFalse((play.stdout + play.stderr).contains("ERROR"),
				"GStreamer reported errors playing the file being recorded: " + play.stdout + play.stderr);
	}

	// ------------------------------------------------------------------------
	// A room rebuilt from the recordings of its participants
	// ------------------------------------------------------------------------

	// The cells of a rebuilt room: the camera's size, which the screen (4:3 too) is
	// scaled to
	private static final int CELL_WIDTH = CAMERA_WIDTH;
	private static final int CELL_HEIGHT = CAMERA_HEIGHT;
	// How far the placement of a cell's frames may be from its file's, moved to where
	// the file starts in the room: the grid shows a frame up to 33 ms after the file
	// (30 fps), the bar is read on two encodings of the same picture, the screen
	// scaled, and a low layer is 240 px wide (8 ms per pixel)
	private static final double ROOM_CELL_TOLERANCE_MS = 50;

	/**
	 * A file of a participant of a room, and where it starts on the room's
	 * timeline: its start on the wall clock its manifest gives (first_frame_at
	 * minus start_ms) minus the room's, the first file's.
	 */
	private record RoomFile(String name, Recording recording, double start) {
		double end() {
			return start + recording.duration;
		}
	}

	/** The file of a label of a recording, on the timeline of a room that starts at roomStart (unix ns). */
	private static RoomFile roomFile(Recordings recordings, String label, long roomStart) {
		return new RoomFile(recordings.name(label), recordings.file(label),
				(recordings.fileStart(label) - roomStart) / 1e9);
	}

	/**
	 * Rebuilds a room as one file, the way an application rebuilds it from the
	 * recordings of its participants: the video of every cell file in a cell of a
	 * two-column grid, black while that file has no picture, and the audio of
	 * every audio file mixed, each file placed on the room's timeline where its
	 * manifest puts it. H.264 and Opus in Matroska.
	 */
	private Path rebuildRoom(List<RoomFile> cells, List<RoomFile> audio, double duration) throws Exception {
		Path out = newDownloadDir("room-rebuilt").resolve("room.mkv");
		List<Path> inputs = new ArrayList<>();
		for (RoomFile f : cells) {
			if (!inputs.contains(f.recording().file)) {
				inputs.add(f.recording().file);
			}
		}
		for (RoomFile f : audio) {
			if (!inputs.contains(f.recording().file)) {
				inputs.add(f.recording().file);
			}
		}
		int rows = (cells.size() + 1) / 2;
		StringBuilder graph = new StringBuilder(String.format(Locale.ROOT, "color=c=black:s=%dx%d:r=30:d=%.3f[grid0];",
				2 * CELL_WIDTH, rows * CELL_HEIGHT, duration));
		for (int i = 0; i < cells.size(); i++) {
			RoomFile f = cells.get(i);
			// the file's own timestamps (-copyts), moved to where it starts in the room
			graph.append(String.format(Locale.ROOT, "[%d:v:0]setpts=PTS+%.6f/TB,scale=%d:%d,setsar=1[cell%d];",
					inputs.indexOf(f.recording().file), f.start(), CELL_WIDTH, CELL_HEIGHT, i));
			graph.append(String.format(Locale.ROOT,
					"[grid%d][cell%d]overlay=x=%d:y=%d:eof_action=pass:repeatlast=0[grid%d];", i, i,
					(i % 2) * CELL_WIDTH, (i / 2) * CELL_HEIGHT, i + 1));
		}
		StringBuilder mix = new StringBuilder();
		for (int i = 0; i < audio.size(); i++) {
			RoomFile f = audio.get(i);
			// silence from the room's start until the file's audio starts, and in its
			// holes (async), so that every voice keeps its place in the mix
			graph.append(String.format(Locale.ROOT, "[%d:a:0]asetpts=PTS+%.6f/TB,aresample=48000:async=1:first_pts=0[a%d];",
					inputs.indexOf(f.recording().file), f.start(), i));
			mix.append("[a").append(i).append("]");
		}
		graph.append(mix).append("amix=inputs=").append(audio.size())
				.append(":duration=longest:dropout_transition=0:normalize=0[mix]");
		List<String> command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-v", "error", "-copyts"));
		for (Path input : inputs) {
			// A file's picture changes size with the layer the SFU forwards (a
			// simulcast camera starts on its lowest layer), and ffmpeg rebuilds the
			// whole filter graph at each change by default: every cell lost the frames
			// before it, and every voice was padded from the room's start again, which
			// wrote seconds of audio at one timestamp. scale takes each size as it comes
			command.addAll(List.of("-reinit_filter", "0", "-i", input.toString()));
		}
		command.addAll(List.of("-filter_complex", graph.toString(), "-map", "[grid" + cells.size() + "]", "-map",
				"[mix]", "-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-pix_fmt", "yuv420p", "-c:a", "libopus",
				"-b:a", "96k", "-t", String.format(Locale.ROOT, "%.3f", duration), out.toString()));
		log.info("Rebuilding the room: {}", String.join(" ", command));
		Exec rebuild = Exec.run(600, Ffmpeg.command(command));
		Assertions.assertEquals(0, rebuild.exitCode, "ffmpeg could not rebuild the room: " + rebuild.stderr);
		return out;
	}

	/**
	 * One cell of a rebuilt room, with the room's mixed audio, as a file of its
	 * own: Recording.analyze reads it like the file of a participant.
	 */
	private static Path cellOf(Path room, int cell) throws Exception {
		Path out = room.resolveSibling("cell-" + cell + ".mkv");
		Exec crop = Exec.run(600,
				Ffmpeg.command("ffmpeg", "-nostdin", "-y", "-v", "error", "-i", room.toString(), "-map", "0:v:0", "-map",
						"0:a:0", "-filter:v",
						String.format(Locale.ROOT, "crop=%d:%d:%d:%d", CELL_WIDTH, CELL_HEIGHT, (cell % 2) * CELL_WIDTH,
								(cell / 2) * CELL_HEIGHT),
						"-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-c:a", "copy", out.toString()));
		Assertions.assertEquals(0, crop.exitCode, "ffmpeg could not crop cell " + cell + ": " + crop.stderr);
		return out;
	}

	// ------------------------------------------------------------------------
	// Media analysis (ffprobe / ffmpeg)
	// ------------------------------------------------------------------------

	private static class Exec {
		final int exitCode;
		final String stdout;
		final String stderr;

		private Exec(int exitCode, String stdout, String stderr) {
			this.exitCode = exitCode;
			this.stdout = stdout;
			this.stderr = stderr;
		}

		static Exec run(int timeoutSeconds, String... command) throws IOException, InterruptedException {
			Path out = Files.createTempFile("exec", ".out");
			Path err = Files.createTempFile("exec", ".err");
			try {
				Process process = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile())
						.start();
				if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
					process.destroyForcibly();
					throw new IOException("Timeout running " + String.join(" ", command));
				}
				return new Exec(process.exitValue(), Files.readString(out, StandardCharsets.UTF_8),
						Files.readString(err, StandardCharsets.UTF_8));
			} finally {
				Files.deleteIfExists(out);
				Files.deleteIfExists(err);
			}
		}
	}

	private static class FileTrack {
		int index;
		String type;
		String codec;
		boolean isDefault;
		// the track's name: the source of the LiveKit track it carries
		String name = "";
		List<Double> packets = new ArrayList<>();
		// onsets of the white flashes (video) or of the beeps (audio)
		List<Double> markers = new ArrayList<>();
		// [file time in s, page time in ms within BAR_PERIOD_MS] of every video frame
		// that shows the bar
		List<double[]> bar = new ArrayList<>();
		private List<double[]> placements;
		int tinyFrames;
		int maxWidth;
		int maxHeight;
		int minWidth = Integer.MAX_VALUE;
		int minHeight = Integer.MAX_VALUE;
		// [file time in s, width, height] of every video frame
		List<double[]> frameSizes = new ArrayList<>();
		// video frames whose picture is not intact (see readVideo), and where
		int brokenPictures;
		List<String> brokenAt = new ArrayList<>();
		// the size the header of the file gives the track
		int headerWidth;
		int headerHeight;

		double firstPacketTime() {
			return packets.isEmpty() ? 0 : packets.get(0);
		}

		double lastPacketTime() {
			return packets.isEmpty() ? 0 : packets.get(packets.size() - 1);
		}

		/** Holes between consecutive packets longer than seconds, as [from, to]. */
		List<double[]> gaps(double seconds) {
			List<double[]> gaps = new ArrayList<>();
			for (int i = 1; i < packets.size(); i++) {
				if (packets.get(i) - packets.get(i - 1) > seconds) {
					gaps.add(new double[] { packets.get(i - 1), packets.get(i) });
				}
			}
			return gaps;
		}

		/**
		 * Stretches longer than seconds between consecutive markers, as [from, to]:
		 * where the other markers stop, as when the track is muted.
		 */
		List<double[]> markerGaps(double seconds) {
			List<double[]> gaps = new ArrayList<>();
			for (int i = 1; i < markers.size(); i++) {
				if (markers.get(i) - markers.get(i - 1) > seconds) {
					gaps.add(new double[] { markers.get(i - 1), markers.get(i) });
				}
			}
			return gaps;
		}

		static String format(List<double[]> gaps) {
			return gaps.stream().map(g -> String.format(Locale.ROOT, "%.3f-%.3f", g[0], g[1]))
					.collect(Collectors.joining(", "));
		}

		void assertReachedSize(int width, int height) {
			Assertions.assertTrue(maxWidth == width && maxHeight == height, "Video track " + index
					+ " should reach " + width + "x" + height + ", its largest frame is " + maxWidth + "x" + maxHeight);
		}

		void assertConstantSize(int width, int height) {
			Assertions.assertTrue(
					minWidth == width && minHeight == height && maxWidth == width && maxHeight == height,
					"Every frame of video track " + index + " should be " + width + "x" + height + ", they go from "
							+ minWidth + "x" + minHeight + " to " + maxWidth + "x" + maxHeight);
		}

		/** Consecutive frames of the same size, as [from, to, width, height]. */
		List<double[]> sizeRuns() {
			List<double[]> runs = new ArrayList<>();
			for (double[] f : frameSizes) {
				double[] last = runs.isEmpty() ? null : runs.get(runs.size() - 1);
				if (last != null && last[2] == f[1] && last[3] == f[2]) {
					last[1] = f[0];
				} else {
					runs.add(new double[] { f[0], f[0], f[1], f[2] });
				}
			}
			return runs;
		}

		String formatSizeRuns() {
			return sizeRuns().stream().map(r -> String.format(Locale.ROOT, "%.0fx%.0f %.3f-%.3f", r[2], r[3], r[0], r[1]))
					.collect(Collectors.joining(", "));
		}

		/**
		 * The track drops from width x height to a smaller size (a lower layer) for at
		 * least seconds, and later gets back to width x height.
		 */
		void assertDropsAndRecovers(int width, int height, double seconds) {
			boolean reached = false;
			boolean dropped = false;
			for (double[] r : sizeRuns()) {
				boolean top = r[2] == width && r[3] == height;
				if (top && dropped) {
					return;
				}
				if (top) {
					reached = true;
				} else if (reached && r[2] * r[3] < width * height && r[1] - r[0] >= seconds) {
					dropped = true;
				}
			}
			Assertions.fail("Video track " + index + " should drop from " + width + "x" + height
					+ " to a smaller size for " + seconds + " s or more, and get back to " + width + "x" + height + ": "
					+ formatSizeRuns());
		}

		/**
		 * The track, the video that was watched, shows its top layer again after
		 * network trouble that ended seconds into the file, if the browser sent it
		 * again for long enough (see TopLayerWatch).
		 */
		void assertTopLayerBack(double seconds, TopLayerWatch sent) {
			int width = sent.video.width;
			int height = sent.video.height;
			if (sent.topLayerSent("the top layer of the " + sent.video.name + " back in the recording")) {
				Assertions.assertTrue(
						frameSizes.stream().anyMatch(f -> f[0] >= seconds && f[1] == width && f[2] == height),
						String.format(Locale.ROOT, "Video track %d should get back to %dx%d after %.1f s, since %s: %s",
								index, width, height, seconds, sent, formatSizeRuns()));
			}
		}

		void assertMarkers(int min) {
			Assertions.assertTrue(markers.size() >= min,
					"Track " + index + " should have at least " + min + " " + markerName() + ": " + this);
		}

		void assertNoGaps() {
			List<double[]> gaps = gaps(1);
			Assertions.assertTrue(gaps.isEmpty(), "Track " + index + " should have no gaps: " + format(gaps));
		}

		/** One hole in the track, between min and max seconds long. */
		void assertOneGap(double min, double max) {
			List<double[]> gaps = gaps(1);
			Assertions.assertEquals(1, gaps.size(), "Track " + index + " should have one gap: " + format(gaps));
			double length = gaps.get(0)[1] - gaps.get(0)[0];
			Assertions.assertTrue(length >= min && length <= max, String.format(Locale.ROOT,
					"The gap of track %d lasts %.3f s, between %.1f and %.1f s expected", index, length, min, max));
		}

		String markerName() {
			return "video".equals(type) ? "flashes" : "beeps";
		}

		/**
		 * [file time in s, placement in ms] of every frame that shows the bar: its file
		 * time minus the page time it shows. The bar gives the page time within its
		 * period, so each frame's is taken nearest to the previous frame's placement:
		 * a placement could only be misread if it jumped by half a period (1 s).
		 */
		List<double[]> placements() {
			if (placements == null) {
				placements = new ArrayList<>(bar.size());
				Double previous = null;
				for (double[] b : bar) {
					double placement = b[0] * 1000 - b[1];
					if (previous != null) {
						placement -= Math.rint((placement - previous) / BAR_PERIOD_MS) * BAR_PERIOD_MS;
					}
					placements.add(new double[] { b[0], placement });
					previous = placement;
				}
			}
			return placements;
		}

		/**
		 * The placement of every frame that shows the bar, as the lowest one in the
		 * BAR_WINDOW_S around it: a frame drawn late by the page shows older content
		 * (a higher placement), and so does a frame the egress moved forward a little.
		 */
		List<double[]> steadyPlacements() {
			List<double[]> all = placements();
			List<double[]> steady = new ArrayList<>(all.size());
			int from = 0;
			int to = 0;
			for (int i = 0; i < all.size(); i++) {
				double t = all.get(i)[0];
				while (all.get(from)[0] < t - BAR_WINDOW_S / 2) {
					from++;
				}
				while (to + 1 < all.size() && all.get(to + 1)[0] <= t + BAR_WINDOW_S / 2) {
					to++;
				}
				double lowest = Double.MAX_VALUE;
				for (int j = from; j <= to; j++) {
					lowest = Math.min(lowest, all.get(j)[1]);
				}
				steady.add(new double[] { t, lowest });
			}
			return steady;
		}

		/**
		 * The page time in ms that the video shows at file time t, interpolated
		 * between the frames around t that show the bar (a flash hides it for 100 ms),
		 * or null without such frames less than 0.25 s apart.
		 */
		Double pageTimeAt(double t) {
			List<double[]> all = placements();
			int after = 0;
			while (after < all.size() && all.get(after)[0] < t) {
				after++;
			}
			if (after == 0 || after == all.size()) {
				return null;
			}
			double[] p1 = all.get(after - 1);
			double[] p2 = all.get(after);
			if (p2[0] - p1[0] > 0.25) {
				return null;
			}
			double placement = p1[1] + (t - p1[0]) * (p2[1] - p1[1]) / (p2[0] - p1[0]);
			return t * 1000 - placement;
		}

		/**
		 * The page time in ms that the video shows at file time t by its steady
		 * placement (steadyPlacements) at the frame nearest to t, or null without a
		 * frame that shows the bar less than 0.25 s from t.
		 */
		Double steadyPageTimeAt(double t) {
			double[] nearest = null;
			for (double[] p : steadyPlacements()) {
				if (nearest == null || Math.abs(p[0] - t) < Math.abs(nearest[0] - t)) {
					nearest = p;
				}
			}
			return nearest == null || Math.abs(nearest[0] - t) > 0.25 ? null : t * 1000 - nearest[1];
		}

		/**
		 * The timestamps are the original ones, whatever happened to the track in
		 * between: every frame of a video track keeps the place the bar gives it on
		 * the page clock, and every beep of an audio track lands on the same fraction
		 * of a second (the beeps are on whole seconds of the page clock).
		 */
		void assertOriginalTimestamps() {
			assertOriginalTimestamps(null);
		}

		/** The same, only inside windows (as [from, to] in seconds). */
		void assertOriginalTimestamps(List<double[]> windows) {
			if ("video".equals(type)) {
				assertPlacementsSteady(windows);
			} else {
				assertMarkersOnWholeSeconds(
						markers.stream().filter(m -> inside(windows, m)).collect(Collectors.toList()));
			}
		}

		private static boolean inside(List<double[]> windows, double t) {
			return windows == null || windows.stream().anyMatch(w -> t >= w[0] && t <= w[1]);
		}

		private void assertPlacementsSteady(List<double[]> windows) {
			// the bar must be found: a frame without it is a flash or a frame of nothing
			Assertions.assertTrue(packets.size() < 30 || bar.size() >= packets.size() / 2, String.format(Locale.ROOT,
					"Video track %d: the moving bar is found in only %d of %d frames", index, bar.size(), packets.size()));
			List<double[]> checked = steadyPlacements().stream().filter(p -> inside(windows, p[0]))
					.collect(Collectors.toList());
			if (checked.size() < 2) {
				return;
			}
			List<Double> sorted = checked.stream().map(p -> p[1]).sorted().collect(Collectors.toList());
			double median = sorted.get(sorted.size() / 2);
			List<String> off = new ArrayList<>();
			int count = 0;
			for (double[] p : checked) {
				double deviation = p[1] - median;
				if (Math.abs(deviation) > VIDEO_PLACEMENT_TOLERANCE_MS) {
					if (off.size() < 10) {
						off.add(String.format(Locale.ROOT, "%.3f (%+.0f ms)", p[0], deviation));
					}
					count++;
				}
			}
			Assertions.assertTrue(count == 0, String.format(Locale.ROOT,
					"The frames of video track %d must keep the place the bar gives them on the page clock (within"
							+ " %.0f ms of the median), %d of %d do not: %s%s",
					index, VIDEO_PLACEMENT_TOLERANCE_MS, count, checked.size(), String.join(", ", off),
					count > off.size() ? ", ..." : ""));
		}

		/**
		 * Every beep of the list lands on the same fraction of a second as the others,
		 * within AUDIO_PHASE_TOLERANCE_MS of their median.
		 */
		private void assertMarkersOnWholeSeconds(List<Double> checked) {
			if (checked.size() < 2) {
				return;
			}
			double tolerance = AUDIO_PHASE_TOLERANCE_MS;
			List<Double> phases = new ArrayList<>();
			for (double m : checked) {
				double d = m - checked.get(0);
				phases.add((d - Math.rint(d)) * 1000);
			}
			List<Double> sorted = new ArrayList<>(phases);
			Collections.sort(sorted);
			double median = sorted.get(sorted.size() / 2);
			List<String> off = new ArrayList<>();
			for (int i = 0; i < checked.size(); i++) {
				if (Math.abs(phases.get(i) - median) > tolerance) {
					off.add(String.format(Locale.ROOT, "%.3f (%+.0f ms)", checked.get(i), phases.get(i) - median));
				}
			}
			Assertions.assertTrue(off.isEmpty(), String.format(Locale.ROOT,
					"The %s of track %d must land on whole seconds (within %.0f ms), these do not: %s", markerName(),
					index, tolerance, String.join(", ", off)));
		}

		@Override
		public String toString() {
			return String.format(Locale.ROOT, "#%d %s:%s%s%s %d packets %.3f-%.3f, %d %s%s%s%s", index, type, codec,
					"video".equals(type) ? " " + minWidth + "x" + minHeight + " to " + maxWidth + "x" + maxHeight : "",
					(name.isEmpty() ? "" : " \"" + name + "\"") + (isDefault ? " (default)" : ""), packets.size(),
					firstPacketTime(), lastPacketTime(),
					markers.size(), markerName(), "video".equals(type) ? ", " + bar.size() + " with the bar" : "",
					tinyFrames > 0 ? ", " + tinyFrames + " tiny frames" : "",
					brokenPictures > 0 ? ", " + brokenPictures + " broken pictures" : "");
		}
	}

	/**
	 * The files of a Participant Passthrough egress, by label, in the egress's
	 * order: the camera file ("camera", the requested path), the screen file
	 * ("screen", "-screen") and the file of every other track ("track:<source>",
	 * "-<source>-<track id>"; "track:<source>#2" for a second file of the same
	 * source), with the manifest. No file holds more than one track of a kind.
	 */
	private static class Recordings {
		/**
		 * The suffix of the file of a single track: its source and its LiveKit track
		 * id, and "-2", "-3"... for a second file of the same track (a codec change).
		 */
		private static final Pattern TRACK_FILE = Pattern
				.compile("-(camera|microphone|screen_share_audio|screen_share|unknown)-(TR_[A-Za-z0-9]+)(-\\d+)?$");

		final List<String> keys = new ArrayList<>();
		final Map<String, Recording> files = new LinkedHashMap<>();
		final Map<String, String> keyOf = new LinkedHashMap<>(); // label -> storage key
		JsonObject manifest;

		/** What the name of a file adds to the requested path's, before the extension. */
		static String suffixOf(String key) {
			String name = key.substring(key.lastIndexOf('/') + 1);
			String base = name.substring(0, name.lastIndexOf('.'));
			Matcher track = TRACK_FILE.matcher(base);
			if (track.find()) {
				return track.group();
			}
			return base.endsWith("-screen") ? "-screen" : "";
		}

		/** The label of a file, from its name, before numbering. */
		static String labelOf(String key) {
			String suffix = suffixOf(key);
			if (suffix.isEmpty()) {
				return "camera";
			}
			if ("-screen".equals(suffix)) {
				return "screen";
			}
			Matcher track = TRACK_FILE.matcher(suffix);
			Assertions.assertTrue(track.find(), "Not the name of a file of a single track: " + key);
			return "track:" + track.group(1);
		}

		void add(String key, Recording recording) {
			String label = labelOf(key);
			if (label.startsWith("track:")) {
				String first = label;
				for (int n = 2; files.containsKey(label); n++) {
					label = first + "#" + n;
				}
			} else {
				Assertions.assertFalse(files.containsKey(label), "Two " + label + " files: " + keys + " and " + key);
			}
			keys.add(key);
			keyOf.put(label, key);
			files.put(label, recording);
		}

		Recording file(String label) {
			Recording r = files.get(label);
			Assertions.assertNotNull(r, "No " + label + " file among " + keys);
			return r;
		}

		Recording camera() {
			return file("camera");
		}

		Recording screen() {
			return file("screen");
		}

		/** The file of a single track of that source. */
		Recording track(String source) {
			return file("track:" + source);
		}

		/**
		 * Exactly these files, in this order, named after the requested path with the
		 * extension of their container, none with more than one track of a kind.
		 */
		void assertFiles(String... labels) {
			assertFiles(List.of(labels), new ArrayList<>(files.keySet()));
		}

		/**
		 * assertFiles where the files of single tracks may come in any order, as when
		 * they are created at the same moment: in the order their first frames came.
		 */
		void assertFilesTracksInAnyOrder(String... labels) {
			assertFiles(tracksSorted(List.of(labels)), tracksSorted(new ArrayList<>(files.keySet())));
		}

		private static List<String> tracksSorted(List<String> labels) {
			List<String> sorted = labels.stream().filter(l -> !l.startsWith("track:"))
					.collect(Collectors.toCollection(ArrayList::new));
			labels.stream().filter(l -> l.startsWith("track:")).sorted().forEach(sorted::add);
			return sorted;
		}

		private void assertFiles(List<String> expected, List<String> actual) {
			Assertions.assertEquals(expected, actual, "Files of the egress: " + keys);
			String base = null;
			for (Map.Entry<String, String> entry : keyOf.entrySet()) {
				String key = entry.getValue();
				String name = key.substring(0, key.lastIndexOf('.'));
				String fileBase = name.substring(0, name.length() - suffixOf(key).length());
				if (base == null) {
					base = fileBase;
				}
				Assertions.assertEquals(base, fileBase, "Every file is named after the requested path: " + keys);
				Recording file = files.get(entry.getKey());
				file.assertContainer(file.docType);
				for (String type : List.of("audio", "video")) {
					Assertions.assertTrue(file.ofType(type).size() <= 1,
							"No file holds more than one " + type + " track: " + key + " has " + file.streams);
				}
			}
		}

		/** The wall-clock instant (unix ns) of a file's time 0, from the manifest tracks of that file. */
		long fileStart(String label) {
			String key = keyOf.get(label);
			Assertions.assertNotNull(key, "No " + label + " file among " + keys);
			long start = Long.MAX_VALUE;
			for (JsonElement e : manifest.getAsJsonArray("tracks")) {
				JsonObject track = e.getAsJsonObject();
				if (key.equals(track.get("file").getAsString()) && track.has("first_frame_at")) {
					start = Math.min(start,
							track.get("first_frame_at").getAsLong() - track.get("start_ms").getAsLong() * 1_000_000L);
				}
			}
			Assertions.assertTrue(start < Long.MAX_VALUE, "No track of the " + label + " file in the manifest: " + manifest);
			return start;
		}

		/**
		 * The beeps of the audio of one file sound while the video of another file
		 * shows a whole second, within AV_SYNC_TOLERANCE_MS, once the two files are
		 * aligned on the manifest's wall clock as a player aligns them: the A/V check
		 * of Recording.assertAvSync across two files. At least minPairs such beeps.
		 */
		List<double[]> assertAvSyncAcross(String audioLabel, String videoLabel, int minPairs) {
			return assertAvSyncAcross(this, audioLabel, this, videoLabel, minPairs);
		}

		/**
		 * The same across the recordings of two egresses, the audio of one participant
		 * against the video of another: each file placed on the wall clock its own
		 * manifest gives, as an application places the files of the participants of a
		 * room to rebuild it. The synthetic media of every publisher beeps and flashes
		 * on the same whole seconds of the host's clock.
		 */
		static List<double[]> assertAvSyncAcross(Recordings audioOf, String audioLabel, Recordings videoOf,
				String videoLabel, int minPairs) {
			Recording audio = audioOf.file(audioLabel);
			Recording video = videoOf.file(videoLabel);
			String audioName = audioOf.name(audioLabel);
			String videoName = videoOf.name(videoLabel);
			// a time in the audio file is that much later in the video file
			double shift = (audioOf.fileStart(audioLabel) - videoOf.fileStart(videoLabel)) / 1e9;
			List<double[]> pairs = new ArrayList<>();
			for (double beep : Recording.markersOf(audio.ofType("audio"))) {
				for (FileTrack track : video.ofType("video")) {
					Double page = track.pageTimeAt(beep + shift);
					if (page != null) {
						pairs.add(new double[] { beep, page - Math.rint(page / 1000) * 1000 });
						break;
					}
				}
			}
			double worst = pairs.stream().mapToDouble(p -> Math.abs(p[1])).max().orElse(0);
			String report = offsets(pairs);
			log.info("A/V offsets (audio - video, ms) of the {} audio against the {} video: {}", audioName, videoName,
					report);
			Assertions.assertTrue(pairs.size() >= minPairs, "Only " + pairs.size() + " A/V pairs found between the "
					+ audioName + " audio and the " + videoName + " video (at least " + minPairs + " expected): " + report);
			Assertions.assertTrue(worst <= AV_SYNC_TOLERANCE_MS,
					"The " + audioName + " audio and the " + videoName + " video are out of sync on the manifests'"
							+ " wall clock, worst offset " + worst + " ms (tolerance " + AV_SYNC_TOLERANCE_MS + " ms): "
							+ report);
			return pairs;
		}

		/** A file in messages: its label, after the participant the recording is of when the manifest says. */
		String name(String label) {
			return manifest != null && manifest.has("publisher_identity")
					? manifest.get("publisher_identity").getAsString() + " " + label
					: label;
		}

		/**
		 * How long after the file of a group of another recording the file of a group
		 * of this one starts, in seconds, each on the wall clock of its own manifest.
		 */
		double startOffset(String group, Recordings reference, String referenceGroup) {
			return (fileStart(group) - reference.fileStart(referenceGroup)) / 1e9;
		}

		/** How long after the file of a reference group the file of a group starts, on the manifest's wall clock. */
		private double startOffset(String group, String reference) {
			return (fileStart(group) - fileStart(reference)) / 1e9;
		}

		/**
		 * The file of a group starts at least minSeconds after the file of another
		 * group, and at least overlapSeconds before that one ends, on the wall clock
		 * the manifest gives. The lower bound is the time the test waited before
		 * publishing the track. How much later the file starts is up to the browser
		 * (the dialogs, the capture, the first keyframe), which is slower on a CI
		 * runner, so the upper bound is not a delay but the end of the other file: they
		 * must overlap for as long as the track was recorded.
		 */
		void assertStartsAfter(String group, String reference, double minSeconds, double overlapSeconds) {
			double offset = startOffset(group, reference);
			double referenceDuration = file(reference).duration;
			Assertions.assertTrue(offset >= minSeconds && offset <= referenceDuration - overlapSeconds,
					String.format(Locale.ROOT,
							"The %s file must start between %.1f s and %.1f s after the %s file (which lasts %.1f s), not"
									+ " %.2f s: %s",
							group, minSeconds, referenceDuration - overlapSeconds, reference, referenceDuration, offset,
							manifest));
		}

		/**
		 * The file of a group ends at least minSeconds before the file of another
		 * group, on the wall clock the manifest gives. A file ends with its last
		 * track: it does not wait for the other files of the recording.
		 */
		void assertEndsBefore(String group, String reference, double minSeconds) {
			double end = startOffset(group, reference) + file(group).duration;
			double referenceEnd = file(reference).duration;
			Assertions.assertTrue(referenceEnd - end >= minSeconds, String.format(Locale.ROOT,
					"The %s file must end at least %.1f s before the %s file, not %.2f s: ends at %.2f s and %.2f s"
							+ " after the start of the %s file: %s",
					group, minSeconds, reference, referenceEnd - end, end, referenceEnd, reference, manifest));
		}

		/** The files of two groups, published together, start within tolerance of each other. */
		void assertStartsTogether(String group, String reference, double tolerance) {
			double offset = startOffset(group, reference);
			Assertions.assertTrue(Math.abs(offset) <= tolerance, String.format(Locale.ROOT,
					"The %s and %s files must start together (within %.1f s), not %.2f s apart: %s", group, reference,
					tolerance, offset, manifest));
		}
	}

	private static class Recording {
		final Path file;
		String formatName;
		String docType;
		Double duration; // null while recording: written when the file is finalized
		List<FileTrack> streams = new ArrayList<>();
		String decodeErrors;

		private Recording(Path file) {
			this.file = file;
		}

		static Recording analyze(Path file) throws Exception {
			Recording r = new Recording(file);
			r.readHeader();
			r.probe();
			for (FileTrack s : r.streams) {
				// ffprobe numbers the streams in the order of the header's track entries
				if (s.index < r.headerSizes.size()) {
					s.headerWidth = r.headerSizes.get(s.index)[0];
					s.headerHeight = r.headerSizes.get(s.index)[1];
				}
			}
			r.readPackets();
			r.decode();
			for (FileTrack s : r.streams) {
				if ("video".equals(s.type)) {
					r.readVideo(s);
				} else if ("audio".equals(s.type)) {
					r.readAudio(s);
				}
			}
			log.info("Recording {}: {} ({}), duration {}\n  {}", file.getFileName(), r.formatName, r.docType,
					r.duration, r.streams.stream().map(FileTrack::toString).collect(Collectors.joining("\n  ")));
			return r;
		}

		private void readHeader() throws IOException {
			// The EBML DocType is in the first bytes of the file, and the track entries in
			// the first kilobytes
			byte[] head;
			try (var in = Files.newInputStream(file)) {
				head = in.readNBytes(1 << 20);
			}
			String text = new String(head, 0, Math.min(64, head.length), StandardCharsets.ISO_8859_1);
			docType = text.contains("webm") ? "webm" : text.contains("matroska") ? "matroska" : "unknown";
			headerSizes = trackEntrySizes(head);
		}

		// [width, height] each track entry of the header gives its track (0 x 0 for
		// audio), in track order
		List<int[]> headerSizes = new ArrayList<>();

		private static List<int[]> trackEntrySizes(byte[] b) {
			List<int[]> sizes = new ArrayList<>();
			for (long[] top : ebmlChildren(b, 0, b.length)) {
				if (top[0] != 0x18538067L) { // Segment
					continue;
				}
				for (long[] element : ebmlChildren(b, (int) top[1], (int) top[2])) {
					if (element[0] != 0x1654AE6BL) { // Tracks
						continue;
					}
					for (long[] entry : ebmlChildren(b, (int) element[1], (int) element[2])) {
						if (entry[0] != 0xAEL) { // TrackEntry
							continue;
						}
						int[] size = { 0, 0 };
						for (long[] field : ebmlChildren(b, (int) entry[1], (int) entry[2])) {
							if (field[0] == 0xE0L) { // Video
								for (long[] v : ebmlChildren(b, (int) field[1], (int) field[2])) {
									if (v[0] == 0xB0L) { // PixelWidth
										size[0] = (int) ebmlUint(b, v);
									} else if (v[0] == 0xBAL) { // PixelHeight
										size[1] = (int) ebmlUint(b, v);
									}
								}
							}
						}
						sizes.add(size);
					}
					return sizes;
				}
			}
			return sizes;
		}

		/**
		 * The EBML elements in b[from, to), as [id, data start, data end]. An element
		 * of unknown size (the Segment of a file being recorded), or one that goes
		 * past to, ends at to. One whose header does not fit before to is left out.
		 */
		private static List<long[]> ebmlChildren(byte[] b, int from, int to) {
			List<long[]> elements = new ArrayList<>();
			int pos = from;
			while (pos + 2 <= to) {
				long[] id = ebmlVint(b, pos, true);
				if (pos + id[1] >= to) {
					break;
				}
				long[] size = ebmlVint(b, pos + (int) id[1], false);
				long data = pos + id[1] + size[1];
				if (data > to) {
					break;
				}
				boolean unknown = size[0] == (1L << (7 * size[1])) - 1;
				long end = unknown || data + size[0] > to ? to : data + size[0];
				elements.add(new long[] { id[0], data, end });
				pos = (int) end;
			}
			return elements;
		}

		/** An EBML variable size integer at pos, as [value, length in bytes]. */
		private static long[] ebmlVint(byte[] b, int pos, boolean keepMarker) {
			int first = b[pos] & 0xff;
			int length = 1;
			for (int mask = 0x80; length < 8 && (first & mask) == 0; mask >>= 1) {
				length++;
			}
			long value = keepMarker ? first : first & ((0x100 >> length) - 1);
			for (int i = 1; i < length && pos + i < b.length; i++) {
				value = (value << 8) | (b[pos + i] & 0xff);
			}
			return new long[] { value, length };
		}

		private static long ebmlUint(byte[] b, long[] element) {
			long value = 0;
			for (long i = element[1]; i < element[2]; i++) {
				value = (value << 8) | (b[(int) i] & 0xff);
			}
			return value;
		}

		private void probe() throws Exception {
			Exec probe = Exec.run(60, Ffmpeg.command("ffprobe", "-v", "error", "-show_format", "-show_streams", "-of",
					"json", file.toString()));
			Assertions.assertEquals(0, probe.exitCode, "ffprobe failed on " + file + ": " + probe.stderr);
			JsonObject json = JsonParser.parseString(probe.stdout).getAsJsonObject();
			JsonObject format = json.getAsJsonObject("format");
			formatName = format.get("format_name").getAsString();
			duration = format.has("duration") ? format.get("duration").getAsDouble() : null;
			for (JsonElement e : json.getAsJsonArray("streams")) {
				JsonObject o = e.getAsJsonObject();
				FileTrack s = new FileTrack();
				s.index = o.get("index").getAsInt();
				s.type = o.get("codec_type").getAsString();
				s.codec = o.has("codec_name") ? o.get("codec_name").getAsString() : "unknown";
				s.isDefault = o.getAsJsonObject("disposition").get("default").getAsInt() == 1;
				JsonObject tags = o.has("tags") ? o.getAsJsonObject("tags") : null;
				s.name = tags != null && tags.has("title") ? tags.get("title").getAsString() : "";
				streams.add(s);
			}
		}

		private void readPackets() throws Exception {
			Exec packets = Exec.run(120, Ffmpeg.command("ffprobe", "-v", "error", "-show_entries",
					"packet=stream_index,pts_time", "-of", "csv=p=0", file.toString()));
			Assertions.assertEquals(0, packets.exitCode, "ffprobe could not read the packets: " + packets.stderr);
			for (String line : packets.stdout.split("\n")) {
				String[] fields = line.trim().split(",");
				if (fields.length < 2 || fields[1].isEmpty() || "N/A".equals(fields[1])) {
					continue;
				}
				stream(Integer.parseInt(fields[0])).packets.add(Double.parseDouble(fields[1]));
			}
			for (FileTrack s : streams) {
				Collections.sort(s.packets);
			}
		}

		private void decode() throws Exception {
			// passthrough timestamps in the demuxer's time base: frames 33 +/- 1 ms apart
			// must not collide in a 1/30 s encoder time base
			Exec decode = Exec.run(300, Ffmpeg.command("ffmpeg", "-nostdin", "-v", "error", "-i", file.toString(), "-map",
					"0", "-fps_mode", "passthrough", "-enc_time_base", "demux", "-f", "null", "-"));
			decodeErrors = decode.exitCode == 0 ? decode.stderr.trim()
					: "exit " + decode.exitCode + ": " + decode.stderr;
		}

		private static final Pattern SHOWINFO_PTS = Pattern.compile("Parsed_showinfo.*?pts_time:\\s*(-?[0-9.]+)");
		private static final Pattern SILENCE = Pattern.compile("silence_(start|end): (-?[0-9.]+)");
		// A beep is a tone of 100 ms whose peaks are at about -6 dB from start to end.
		// A track that starts in the last ms of one has only its tail, which takes about
		// 110 ms to fade to -30 dB but is over this level for less than 30 ms
		private static final int BEEP_LEVEL_DB = -15;
		private static final double MIN_BEEP_S = 0.07;

		private void readVideo(FileTrack s) throws Exception {
			// One luma row across the middle of every frame, BAR_ROW_WIDTH wide whatever
			// the frame size: all white during a flash, and crossing the bar otherwise
			Path rows = Files.createTempFile("rows", ".gray");
			List<Double> times = new ArrayList<>();
			byte[] data;
			try {
				// ffmpeg's own VP9 decoder shows garbage around the spatial layer switches of
				// SVC streams: libvpx decodes them as browsers do
				List<String> command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y", "-copyts"));
				if ("vp9".equals(s.codec)) {
					command.addAll(List.of("-c:v", "libvpx-vp9"));
				}
				command.addAll(List.of("-i", file.toString(), "-map", "0:" + s.index, "-fps_mode", "passthrough", "-vf",
						"crop=iw:2:0:trunc(ih/4)*2,scale=" + BAR_ROW_WIDTH + ":1:flags=area,format=gray,showinfo",
						"-f", "rawvideo", rows.toString()));
				Exec frames = Exec.run(300, Ffmpeg.command(command));
				Assertions.assertEquals(0, frames.exitCode, "ffmpeg could not read the video: " + frames.stderr);
				Matcher pts = SHOWINFO_PTS.matcher(frames.stderr);
				while (pts.find()) {
					times.add(Double.parseDouble(pts.group(1)));
				}
				data = Files.readAllBytes(rows);
			} finally {
				Files.deleteIfExists(rows);
			}
			Double previousTime = null;
			double previousLuma = 0;
			int[] row = new int[BAR_ROW_WIDTH];
			// [time, runs] of every frame that is not a flash: the stretches of the row
			// as bright as the bar, null if nothing stands out
			List<Object[]> barRuns = new ArrayList<>();
			for (int i = 0; i < Math.min(times.size(), data.length / BAR_ROW_WIDTH); i++) {
				double time = times.get(i);
				long sum = 0;
				for (int x = 0; x < BAR_ROW_WIDTH; x++) {
					row[x] = data[i * BAR_ROW_WIDTH + x] & 0xff;
					sum += row[x];
				}
				double luma = (double) sum / BAR_ROW_WIDTH;
				// the first frame of the track, or after a hole, may be in the middle of a
				// flash: not an onset
				boolean continuous = previousTime != null && time - previousTime < 0.2;
				if (continuous && luma > 180 && previousLuma <= 180) {
					s.markers.add(time);
				}
				if (luma <= 180) {
					Double edge = barEdge(row);
					if (edge != null) {
						s.bar.add(new double[] { time, edge / BAR_ROW_WIDTH * BAR_PERIOD_MS });
					}
					// a row with flash white is part of a flash: one the encoder, short of
					// bits, only partly drew, leaving blocks of the dark frame before it
					if (!showsFlashWhite(row)) {
						barRuns.add(new Object[] { time, brightRuns(row) });
					}
				}
				previousLuma = luma;
				previousTime = time;
			}
			s.bar.sort((a, b) -> Double.compare(a[0], b[0]));
			countBrokenPictures(s, barRuns);
			Exec sizes = Exec.run(300, Ffmpeg.command("ffprobe", "-v", "error", "-select_streams",
					String.valueOf(s.index), "-show_entries", "frame=pts_time,width,height", "-of", "csv=p=0",
					file.toString()));
			Assertions.assertEquals(0, sizes.exitCode, "ffprobe could not read the frame sizes: " + sizes.stderr);
			for (String line : sizes.stdout.split("\n")) {
				String[] fields = line.trim().split(",");
				if (fields.length != 3 || fields[1].isEmpty() || fields[2].isEmpty()) {
					continue;
				}
				int w = Integer.parseInt(fields[1]);
				int h = Integer.parseInt(fields[2]);
				if (!fields[0].isEmpty() && !"N/A".equals(fields[0])) {
					s.frameSizes.add(new double[] { Double.parseDouble(fields[0]), w, h });
				}
				if (w < MIN_VIDEO_SIDE || h < MIN_VIDEO_SIDE) {
					s.tinyFrames++;
				}
				if (w * h > s.maxWidth * s.maxHeight) {
					s.maxWidth = w;
					s.maxHeight = h;
				}
				if (w * h < s.minWidth * (long) s.minHeight) {
					s.minWidth = w;
					s.minHeight = h;
				}
			}
		}

		/**
		 * The left edge of the bar in a luma row, in pixels with a fraction, or null if
		 * the row does not cross it: the first of three pixels brighter than halfway
		 * between the background (the median) and the brightest pixel.
		 */
		private static Double barEdge(int[] row) {
			int[] sorted = row.clone();
			Arrays.sort(sorted);
			int background = sorted[sorted.length / 2];
			int brightest = sorted[sorted.length - 1];
			if (brightest - background < 30) {
				return null;
			}
			double threshold = (background + brightest) / 2.0;
			for (int x = 0; x + 2 < row.length; x++) {
				if (row[x] >= threshold && row[x + 1] >= threshold && row[x + 2] >= threshold) {
					if (x == 0) {
						return 0.0;
					}
					double before = row[x - 1];
					double at = row[x];
					return x - 1 + (at > before ? (threshold - before) / (at - before) : 1);
				}
			}
			return null;
		}

		/** Whether a luma row has three pixels in a row at FLASH_WHITE or more. */
		private static boolean showsFlashWhite(int[] row) {
			int white = 0;
			for (int value : row) {
				white = value >= FLASH_WHITE ? white + 1 : 0;
				if (white >= 3) {
					return true;
				}
			}
			return false;
		}

		/**
		 * The stretches of a luma row, of 3 pixels or more, brighter than halfway
		 * between the background (the median) and the brightest pixel, as [start,
		 * width]; null if nothing stands out of the background. Stretches at most
		 * BAR_SEAM_PX apart are one.
		 */
		private static List<int[]> brightRuns(int[] row) {
			int[] sorted = row.clone();
			Arrays.sort(sorted);
			int background = sorted[sorted.length / 2];
			int brightest = sorted[sorted.length - 1];
			if (brightest - background < 40) {
				return null;
			}
			double threshold = (background + brightest) / 2.0;
			List<int[]> runs = new ArrayList<>();
			int start = -1;
			for (int x = 0; x <= row.length; x++) {
				boolean bright = x < row.length && row[x] >= threshold;
				if (bright && start < 0) {
					start = x;
				} else if (!bright && start >= 0) {
					if (x - start >= 3) {
						int[] last = runs.isEmpty() ? null : runs.get(runs.size() - 1);
						if (last != null && start - (last[0] + last[1]) <= BAR_SEAM_PX) {
							last[1] = x - last[0];
						} else {
							runs.add(new int[] { start, x - start });
						}
					}
					start = -1;
				}
			}
			return runs;
		}

		/**
		 * Counts the frames whose picture is not intact. The row of an intact frame
		 * crosses one bar, as wide as in every other frame of the track, unless the
		 * edge of the canvas cuts it, or shows nothing of it at the end of its period,
		 * as it leaves (BAR_EXIT_MS). A frame decoded from a reference that was lost
		 * does not show what was captured: decoders report no error, but the bar is
		 * smeared, doubled, or where an older frame had it.
		 */
		private static void countBrokenPictures(FileTrack s, List<Object[]> barRuns) {
			List<Integer> widths = new ArrayList<>();
			for (Object[] f : barRuns) {
				@SuppressWarnings("unchecked")
				List<int[]> runs = (List<int[]>) f[1];
				if (runs != null && runs.size() == 1 && runs.get(0)[0] > 0
						&& runs.get(0)[0] + runs.get(0)[1] < BAR_ROW_WIDTH - 1) {
					widths.add(runs.get(0)[1]);
				}
			}
			if (widths.isEmpty()) {
				return;
			}
			Collections.sort(widths);
			int median = widths.get(widths.size() / 2);
			int tolerance = Math.max(8, median / 6);
			for (Object[] f : barRuns) {
				@SuppressWarnings("unchecked")
				List<int[]> runs = (List<int[]>) f[1];
				boolean intact;
				if (runs == null) {
					// nothing stands out: intact only as the bar leaves the canvas, under a
					// pixel of it on the right edge
					Double page = pageTimeInPeriod(s, (double) f[0]);
					intact = page != null && (page >= BAR_PERIOD_MS - BAR_EXIT_MS - BAR_PAGE_TIME_ERROR_MS
							|| page <= BAR_PAGE_TIME_ERROR_MS);
				} else if (runs.isEmpty()) {
					// the bar leaving the canvas, a sliver of less than 3 pixels
					intact = true;
				} else if (runs.size() > 1) {
					intact = false;
				} else {
					int[] r = runs.get(0);
					boolean cut = r[0] == 0 || r[0] + r[1] >= BAR_ROW_WIDTH - 1;
					intact = Math.abs(r[1] - median) <= tolerance || (cut && r[1] <= median + tolerance);
				}
				if (!intact) {
					s.brokenPictures++;
					if (s.brokenAt.size() < 10) {
						s.brokenAt.add(String.format(Locale.ROOT, "%.3f %s", (double) f[0], runs == null ? "no bar"
								: runs.stream().map(r -> r[0] + "+" + r[1]).collect(Collectors.joining(" "))));
					}
				}
			}
		}

		/**
		 * The page time within BAR_PERIOD_MS of a file time, from the closest frame
		 * that shows the bar, null if none is within BAR_WINDOW_S: the page clock and
		 * the file's run together.
		 */
		private static Double pageTimeInPeriod(FileTrack s, double time) {
			double[] closest = null;
			for (double[] b : s.bar) {
				if (closest == null || Math.abs(b[0] - time) < Math.abs(closest[0] - time)) {
					closest = b;
				}
			}
			if (closest == null || Math.abs(closest[0] - time) > BAR_WINDOW_S) {
				return null;
			}
			double page = (closest[1] + (time - closest[0]) * 1000) % BAR_PERIOD_MS;
			return page < 0 ? page + BAR_PERIOD_MS : page;
		}

		private void readAudio(FileTrack s) throws Exception {
			Exec beeps = Exec.run(300, Ffmpeg.command("ffmpeg", "-nostdin", "-copyts", "-i", file.toString(), "-map",
					"0:" + s.index, "-af", "silencedetect=n=" + BEEP_LEVEL_DB + "dB:d=0.3", "-f", "null", "-"));
			Assertions.assertEquals(0, beeps.exitCode, "ffmpeg could not read the audio: " + beeps.stderr);
			// A beep is sound between a silence_end and the next silence_start. One cut
			// short (the track started, or resumed after silence, in the middle of a
			// beep) does not start at the beep's onset. A silence_end without a
			// silence_start after it is the end of the file (silencedetect ends the
			// trailing silence there)
			Matcher m = SILENCE.matcher(beeps.stderr);
			Double soundFrom = null;
			while (m.find()) {
				double t = Double.parseDouble(m.group(2));
				if ("end".equals(m.group(1))) {
					soundFrom = t;
				} else if (soundFrom != null) {
					if (t - soundFrom >= MIN_BEEP_S) {
						s.markers.add(soundFrom);
					}
					soundFrom = null;
				}
			}
		}

		FileTrack stream(int index) {
			return streams.stream().filter(s -> s.index == index).findFirst()
					.orElseThrow(() -> new IllegalStateException("No stream " + index));
		}

		List<FileTrack> ofType(String type) {
			return streams.stream().filter(s -> type.equals(s.type)).collect(Collectors.toList());
		}

		FileTrack audio(int n) {
			return ofType("audio").get(n);
		}

		FileTrack video(int n) {
			return ofType("video").get(n);
		}

		/** The track named after the source of the LiveKit track it carries. */
		FileTrack named(String name) {
			return named(name, 0);
		}

		/** The n-th track (0-based, in track order) named after that source. */
		FileTrack named(String name, int n) {
			List<FileTrack> named = allNamed(name);
			Assertions.assertTrue(named.size() > n, "No track #" + n + " named " + name + ": " + streams);
			return named.get(n);
		}

		List<FileTrack> allNamed(String name) {
			return streams.stream().filter(s -> name.equals(s.name)).collect(Collectors.toList());
		}

		/**
		 * Exactly one video and one audio track are flagged default, and they are the
		 * ones named so (null: the file has no track of that kind).
		 */
		void assertDefaults(String video, String audio) {
			for (String type : new String[] { "video", "audio" }) {
				String expected = "video".equals(type) ? video : audio;
				List<FileTrack> defaults = ofType(type).stream().filter(s -> s.isDefault).collect(Collectors.toList());
				if (expected == null) {
					Assertions.assertTrue(ofType(type).isEmpty(), "No " + type + " track expected: " + streams);
					continue;
				}
				Assertions.assertEquals(1, defaults.size(), "Exactly one default " + type + " track expected: " + streams);
				Assertions.assertEquals(expected, defaults.get(0).name, "The default " + type + " track: " + streams);
			}
		}

		FileTrack videoWithCodec(String codec) {
			return ofType("video").stream().filter(s -> codec.equals(s.codec)).findFirst()
					.orElseThrow(() -> new AssertionError("No " + codec + " video track: " + streams));
		}

		private static List<Double> markersOf(List<FileTrack> tracks) {
			List<Double> markers = new ArrayList<>();
			tracks.forEach(s -> markers.addAll(s.markers));
			Collections.sort(markers);
			return markers;
		}

		private static Double nearest(List<Double> candidates, double to) {
			Double nearest = null;
			for (double c : candidates) {
				if (nearest == null || Math.abs(c - to) < Math.abs(nearest - to)) {
					nearest = c;
				}
			}
			return nearest == null || Math.abs(nearest - to) > MARKER_PAIR_WINDOW ? null : nearest;
		}

		/**
		 * Whether t is inside one of the tracks, far enough from its ends for a marker
		 * to be detected there: before a track starts (the start gate holds an
		 * Opus/DTX track for a second or two) there is nothing to pair with, and a
		 * beep is only found with 0.3 s of silence on both sides.
		 */
		private static boolean within(List<FileTrack> tracks, double t) {
			return tracks.stream().anyMatch(s -> !s.packets.isEmpty() && t >= s.firstPacketTime() + 0.5
					&& t <= s.lastPacketTime() - 0.5);
		}

		/** Flashes without a beep while there is audio, as when the audio is muted. */
		List<Double> unpairedFlashes() {
			List<FileTrack> audio = ofType("audio");
			List<Double> beeps = markersOf(audio);
			return markersOf(ofType("video")).stream().filter(f -> within(audio, f) && nearest(beeps, f) == null)
					.collect(Collectors.toList());
		}

		/** Beeps without a flash while there is video, as when the video is muted. */
		List<Double> unpairedBeeps() {
			List<FileTrack> video = ofType("video");
			List<Double> flashes = markersOf(video);
			return markersOf(ofType("audio")).stream().filter(b -> within(video, b) && nearest(flashes, b) == null)
					.collect(Collectors.toList());
		}

		// ----- assertions -----

		/** The doc type of the file, and the extension that goes with it. */
		void assertContainer(String docType) {
			assertDocType(docType);
			String extension = "webm".equals(docType) ? ".webm" : ".mkv";
			Assertions.assertTrue(file.getFileName().toString().endsWith(extension),
					"A " + docType + " file must be named " + extension + ": " + file.getFileName());
		}

		void assertDocType(String expected) {
			Assertions.assertEquals(expected, docType, "EBML DocType of " + file.getFileName());
		}

		/**
		 * The tracks of the file as "type:codec", in any order: tracks are numbered
		 * as their first frame arrives.
		 */
		void assertTracks(String... expected) {
			List<String> actual = streams.stream().map(s -> s.type + ":" + s.codec).sorted()
					.collect(Collectors.toList());
			List<String> wanted = Arrays.stream(expected).sorted().collect(Collectors.toList());
			Assertions.assertEquals(wanted, actual, "Tracks of " + file.getFileName());
		}

		void assertFinalized() {
			Assertions.assertNotNull(duration, "A finalized recording has a duration");
			// whatever size its first frames had (a simulcast track often starts on its
			// low layer), the header of a finalized file gives every video track its
			// largest picture: the size tools that read the header report
			for (FileTrack s : ofType("video")) {
				Assertions.assertTrue(s.headerWidth == s.maxWidth && s.headerHeight == s.maxHeight,
						"The header of " + file.getFileName() + " must give video track " + s.index
								+ " its largest picture, " + s.maxWidth + "x" + s.maxHeight + ": it gives "
								+ s.headerWidth + "x" + s.headerHeight);
			}
		}

		void assertInProgress() {
			Assertions.assertNull(duration, "A file still being recorded has no duration yet");
			Assertions.assertTrue(streams.stream().allMatch(s -> !s.packets.isEmpty()),
					"Every track of the file being recorded must have packets: " + streams);
		}

		/**
		 * What every recording must be, whatever happened to its tracks: it decodes
		 * without errors, every video frame shows the picture that was captured, its
		 * audio is continuous, it has no SFU blank frames, and its timestamps are the
		 * original ones.
		 */
		void assertHealthy() {
			assertDecodesWithoutErrors();
			assertPicturesIntact();
			assertAudioContinuous();
			assertNoTinyVideoFrames();
			streams.forEach(FileTrack::assertOriginalTimestamps);
		}

		/**
		 * Every video frame shows the bar as it was drawn. Decoders report no error for
		 * a frame that refers to one that was lost, they decode it from a wrong
		 * reference into a corrupted picture: the egress must not write such frames.
		 */
		void assertPicturesIntact() {
			for (FileTrack s : ofType("video")) {
				Assertions.assertEquals(0, s.brokenPictures, "Video track " + s.index + " of " + file.getFileName()
						+ " has frames with a corrupted picture (time, bright stretches of the row): " + s.brokenAt);
			}
		}

		void assertDecodesWithoutErrors() {
			Assertions.assertEquals("", decodeErrors, "Decoding " + file.getFileName() + " reported errors");
		}

		void assertAudioContinuous() {
			for (FileTrack s : ofType("audio")) {
				List<double[]> gaps = s.gaps(MAX_AUDIO_GAP_MS / 1000);
				Assertions.assertTrue(gaps.isEmpty(),
						"Audio track " + s.index + " has holes: " + FileTrack.format(gaps));
			}
		}

		void assertNoTinyVideoFrames() {
			for (FileTrack s : ofType("video")) {
				Assertions.assertEquals(0, s.tinyFrames, "Video track " + s.index + " has frames smaller than "
						+ MIN_VIDEO_SIDE + "px (the SFU's blank frames)");
			}
		}

		/**
		 * Audio and video published together start together in the file, up to a few
		 * seconds apart either way as in assertStartsAfter: the start gate holds an
		 * Opus/DTX track for a second or two, and the first keyframe takes a moment. A
		 * video starting later is video lost; the egress logs "remux video track
		 * records nothing" when its publication was not muted meanwhile.
		 */
		void assertStartTogether() {
			double start = video(0).firstPacketTime() - audio(0).firstPacketTime();
			Assertions.assertTrue(start > -2.5 && start < 3.5, String.format(Locale.ROOT,
					"Audio and video, published together, must start together in %s: the video starts %.3f s after"
							+ " the audio. Look for \"remux video track\" in the egress log",
					file.getFileName(), start));
		}

		void assertUnpairedFlashes(int min, int max) {
			List<Double> unpaired = unpairedFlashes();
			Assertions.assertTrue(unpaired.size() >= min && unpaired.size() <= max, "Between " + min + " and " + max
					+ " flashes without a beep expected in " + file.getFileName() + ": " + unpaired);
		}

		void assertUnpairedBeeps(int min, int max) {
			List<Double> unpaired = unpairedBeeps();
			Assertions.assertTrue(unpaired.size() >= min && unpaired.size() <= max, "Between " + min + " and " + max
					+ " beeps without a flash expected in " + file.getFileName() + ": " + unpaired);
		}

		/**
		 * Every beep that sounds while the video shows the bar is within
		 * AV_SYNC_TOLERANCE_MS of a whole second of what the video shows, and there are
		 * at least minPairs such beeps. Returns the pairs as [beep time, offset in ms].
		 */
		List<double[]> assertAvSync(int minPairs) {
			return assertAvSync(avPairs(), minPairs);
		}

		/** The same with the pairs given, as [beep time, offset in ms]. */
		List<double[]> assertAvSync(List<double[]> pairs, int minPairs) {
			double worst = pairs.stream().mapToDouble(p -> Math.abs(p[1])).max().orElse(0);
			String report = offsets(pairs);
			log.info("A/V offsets (audio - video, ms) of {}: {}", file.getFileName(), report);
			Assertions.assertTrue(pairs.size() >= minPairs, "Only " + pairs.size() + " A/V pairs found in "
					+ file.getFileName() + " (at least " + minPairs + " expected): " + report);
			Assertions.assertTrue(worst <= AV_SYNC_TOLERANCE_MS, "Audio and video out of sync in " + file.getFileName()
					+ ", worst offset " + worst + " ms (tolerance " + AV_SYNC_TOLERANCE_MS + " ms): " + report);
			return pairs;
		}

		/**
		 * The recording is back, in after, to what it was in before, with a
		 * disturbance in between: in after, the video without holes until the end,
		 * the timestamps of each track consistent (assertOriginalTimestamps), every
		 * A/V offset within HEALED_AV_TOLERANCE_MS of the range the offsets spanned in
		 * before and within HEALED_AV_MAX_MS, and their median within
		 * HEALED_AV_TOLERANCE_MS of that range too. Before is only the reference for
		 * the A/V offset: neither the offsets nor the timestamps are compared across
		 * the two, since the sync engine moves the tracks of a recording by itself
		 * (see NETWORK_TROUBLE_AT_S). A null before (no time without trouble) skips
		 * that comparison, and every A/V offset in after must then be within
		 * AV_SYNC_TOLERANCE_MS.
		 */
		void assertRecovered(double[] before, double[] after) {
			List<double[]> pairs = avPairs();
			List<double[]> pairsBefore = before == null ? List.of() : pairsInside(pairs, before);
			List<double[]> pairsAfter = pairsInside(pairs, after);
			log.info("A/V offsets (audio - video, ms) of {} before the disturbance: {}; during it and its recovery: {};"
					+ " after: {}", file.getFileName(), offsets(pairsBefore),
					offsets(pairsInside(pairs, new double[] { before == null ? 0 : before[1], after[0] })),
					offsets(pairsAfter));

			for (FileTrack track : streams) {
				track.assertOriginalTimestamps(List.of(after));
			}
			for (FileTrack video : ofType("video")) {
				List<double[]> holes = video.gaps(1).stream().filter(g -> g[1] > after[0]).collect(Collectors.toList());
				Assertions.assertTrue(holes.isEmpty() && video.lastPacketTime() > duration - 2, String.format(Locale.ROOT,
						"Video track %d of %s must go on without holes from %.1f s to the end (%.1f s): it has %s, and its"
								+ " last frame is at %.3f s",
						video.index, file.getFileName(), after[0], duration, FileTrack.format(holes),
						video.lastPacketTime()));
			}

			Assertions.assertTrue(before == null || pairsBefore.size() >= 5, "At least 5 A/V pairs expected in "
					+ file.getFileName() + " before the disturbance: " + offsets(pairsBefore));
			Assertions.assertTrue(pairsAfter.size() >= 5, "At least 5 A/V pairs expected in " + file.getFileName()
					+ " after the disturbance: " + offsets(pairsAfter));
			if (before == null) {
				double worstAfter = pairsAfter.stream().mapToDouble(p -> Math.abs(p[1])).max().getAsDouble();
				Assertions.assertTrue(worstAfter <= AV_SYNC_TOLERANCE_MS, String.format(Locale.ROOT,
						"Audio and video out of sync in %s after the disturbance, worst offset %.0f ms (tolerance %.0f ms):"
								+ " %s",
						file.getFileName(), worstAfter, AV_SYNC_TOLERANCE_MS, offsets(pairsAfter)));
				return;
			}
			DoubleSummaryStatistics range = pairsBefore.stream().mapToDouble(p -> p[1]).summaryStatistics();
			double low = range.getMin() - HEALED_AV_TOLERANCE_MS;
			double high = range.getMax() + HEALED_AV_TOLERANCE_MS;
			List<double[]> outside = pairsAfter.stream()
					.filter(p -> p[1] < low || p[1] > high || Math.abs(p[1]) > HEALED_AV_MAX_MS)
					.collect(Collectors.toList());
			Assertions.assertTrue(outside.isEmpty(), String.format(Locale.ROOT,
					"Audio and video out of sync in %s after the disturbance: every A/V offset must be within %.0f ms of"
							+ " the %+.0f..%+.0f ms it had before it, and within %.0f ms, these are not: %s (after: %s)",
					file.getFileName(), HEALED_AV_TOLERANCE_MS, range.getMin(), range.getMax(), HEALED_AV_MAX_MS,
					offsets(outside), offsets(pairsAfter)));
			List<Double> healed = pairsAfter.stream().map(p -> p[1]).sorted().collect(Collectors.toList());
			double median = healed.get(healed.size() / 2);
			double off = Math.max(range.getMin() - median, median - range.getMax());
			Assertions.assertTrue(off <= HEALED_AV_TOLERANCE_MS, String.format(Locale.ROOT,
					"The A/V offset of %s must get back to the %+.0f..%+.0f ms it had before the disturbance (within"
							+ " %.0f ms): it is %+.0f ms (median) after the disturbance: %s",
					file.getFileName(), range.getMin(), range.getMax(), HEALED_AV_TOLERANCE_MS, median,
					offsets(pairsAfter)));
		}

		/**
		 * The beeps of every audio track that sound while a video track shows the bar,
		 * as [beep time, offset in ms]: how far from a whole second the page time that
		 * the video shows then is, positive when the audio is late. Nothing pairs a
		 * beep while the video is muted or not published, or a flash while the audio
		 * is.
		 */
		List<double[]> avPairs() {
			List<double[]> pairs = new ArrayList<>();
			for (double beep : markersOf(ofType("audio"))) {
				for (FileTrack video : ofType("video")) {
					Double page = video.pageTimeAt(beep);
					if (page != null) {
						pairs.add(new double[] { beep, page - Math.rint(page / 1000) * 1000 });
						break;
					}
				}
			}
			return pairs;
		}
	}
}
