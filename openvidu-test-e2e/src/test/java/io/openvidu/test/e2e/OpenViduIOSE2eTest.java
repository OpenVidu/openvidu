package io.openvidu.test.e2e;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler;
import org.openqa.selenium.By;
import org.openqa.selenium.Capabilities;
import org.openqa.selenium.HasCapabilities;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.TakesScreenshot;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import livekit.LivekitModels.ParticipantInfo;
import livekit.LivekitModels.TrackInfo;
import livekit.LivekitModels.TrackSource;

/**
 * E2E tests of iOS: openvidu-testapp in Safari for iOS, in an iPhone of the iOS
 * Simulator, in a Room with openvidu-testapp in Safari on the Mac.
 *
 * They only run on a Mac with Xcode and an iOS Simulator runtime, and are
 * skipped anywhere else. The Mac must allow remote automation ("sudo
 * safaridriver --enable"), and the testapp must be served over plain http
 * (-DAPP_URL=http://localhost:4200/), because Safari accepts no insecure
 * certificate: the Simulator shares the network of the Mac, so Safari for iOS
 * opens the same URL. -DIOS_SIMULATOR_UDID names the Simulator device, best
 * booted beforehand ("xcrun simctl bootstatus UDID -b"). Run them with
 * {@code mvn -Dtest=OpenViduIOSE2eTest test}; in CI they run in the workflow
 * "OpenVidu E2E iOS tests", against the same deployment as the Safari tests
 * (see {@link OpenViduSafariE2eTest}).
 *
 * The other participant is Safari on the Mac, as Chrome on the desktop is in
 * the Android browser tests: on the macOS runners of CI no other browser
 * reaches the server (see {@link OpenViduSafariE2eTest}). Both Safaris capture
 * from the mock camera and microphone that WebKit gives a WebDriver session.
 *
 * The page of the testapp is driven through JavaScript, as in the Android
 * browser tests: on a phone's screen its dialogs do not fit and a WebDriver
 * click can land on the element that covers another one. The media is read
 * from the WebRTC stats of each track, not from the testapp's info dialog.
 *
 * The tests are the least that says a client works: it joins a Room, the
 * server has its camera and its microphone, it decodes the video of Safari on
 * the Mac and receives its audio, Safari on the Mac does the same with its
 * media, and a data message goes each way. Nothing is checked of the quality of
 * the media, which in CI is poor: a free macOS runner of GitHub, itself a
 * virtual machine with 4 processors, runs the iPhone of the Simulator and both
 * Safaris, and the server in a virtual machine nested in it (see the workflow).
 * So a video is taken as playing from 1 frame per second, the audio from its
 * packets and not from its level, and each client publishes a single small
 * video layer.
 */
@Tag("e2e")
@DisplayName("E2E tests for iOS")
@ExtendWith(SpringExtension.class)
@EnabledOnOs(OS.MAC)
public class OpenViduIOSE2eTest extends AbstractOpenViduTestappE2eTest {

	private static final String ROOM = "TestRoom"; // The testapp's default Room

	private static final String IOS = "IOSSafariUser";
	private static final String MAC = "MacSafariUser";
	private static final String IOS_WHO = "Safari for iOS";
	private static final String MAC_WHO = "Safari on the Mac";

	// A video that keeps decoding new frames at this rate is playing: in CI a
	// video now and then plays at 1 or 2 frames per second
	private static final long IOS_MIN_VIDEO_FPS = 1;

	// How long a wait on media may take: the server of CI runs in a nested virtual
	// machine
	private static final Duration IOS_WAIT = Duration.ofSeconds(60);

	// A failed test leaves pictures of the Simulator's screen and of both pages
	private static final Path SCREENSHOTS_DIR = Path.of("target", "ios-screenshots").toAbsolutePath();

	private OpenViduTestappUser ios;
	private OpenViduTestappUser mac;

	// Whether a participant has already published in this run (see warmUpServer)
	private static boolean serverWarmedUp = false;

	@RegisterExtension
	final TestExecutionExceptionHandler evidenceOfFailedTest = (context, throwable) -> {
		this.saveDiagnostics(context.getRequiredTestMethod().getName());
		throw throwable;
	};

	@BeforeAll()
	protected static void setupAll() throws Exception {
		loadEnvironmentVariables();
		setUpLiveKitClient();
	}

	@BeforeEach()
	protected void setupEach() throws Exception {
		ios = null;
		mac = null;
		this.closeAllRooms(LK);
		if (!serverWarmedUp) {
			// First with Safari on the Mac, which starts much faster than Safari for iOS
			this.warmUpServer("safari");
			this.warmUpServerWithIOS();
			serverWarmedUp = true;
		}
	}

	@AfterEach()
	protected void finishEach() {
		this.closeAllRooms(LK);
	}

	/**
	 * Safari for iOS and Safari on the Mac join a Room, each publishing its camera
	 * (one small layer, see joinTestapp) and its microphone. The server has both,
	 * with their two tracks, each decodes the video of the other and receives its
	 * audio, and a data message goes each way. Then Safari for iOS leaves the
	 * Room, and Safari on the Mac and the server see it go.
	 */
	@Test
	@DisplayName("Safari for iOS: video, audio and data in both directions")
	void iosSafariTest() throws Exception {
		log.info("Safari for iOS: video, audio and data in both directions");
		this.openBoth();
		final List<String> iosReceived = Collections.synchronizedList(new ArrayList<>());
		final List<String> macReceived = Collections.synchronizedList(new ArrayList<>());
		ios.getEventManager().on("dataReceived", "RoomEvent",
				event -> iosReceived.add(event.get("eventDescription").getAsString()));
		mac.getEventManager().on("dataReceived", "RoomEvent",
				event -> macReceived.add(event.get("eventDescription").getAsString()));
		this.joinBoth();

		// The server has both, each with its camera and its microphone
		this.waitUntilCamerasAndMicrophones(List.of(IOS, MAC));

		// Each decodes the video and receives the audio of the other
		this.waitUntilRemoteVideoIsDecoded(mac, MAC_WHO, IOS);
		this.waitUntilRemoteAudioArrives(mac, MAC_WHO, IOS);
		this.waitUntilRemoteVideoIsDecoded(ios, IOS_WHO, MAC);
		this.waitUntilRemoteAudioArrives(ios, IOS_WHO, MAC);

		// A data message each way, the testapp's own reliable one
		this.sendDataMessageUntilReceived(ios, IOS, macReceived, MAC_WHO);
		this.sendDataMessageUntilReceived(mac, MAC, iosReceived, IOS_WHO);

		// Safari for iOS leaves
		this.clickInTestapp(ios, ".disconnect-btn");
		ios.getEventManager().waitUntilEventReaches("disconnected", "RoomEvent", 1);
		mac.getEventManager().waitUntilEventReaches("participantDisconnected", "RoomEvent", 1);
		this.waitUntilParticipantIdentities(List.of(MAC), "after " + IOS + " left");
	}

	// Setup

	/**
	 * After {@link #warmUpServer(String)} with Safari on the Mac, Safari for iOS
	 * joins and publishes, in a new session each time, until it does so in 20
	 * seconds. In CI run 48304413605 Safari on the Mac had published only at its
	 * fourth warm-up, and in the first test Safari for iOS then waited more than
	 * 50 seconds for the tracks of Safari on the Mac. This also takes the slow
	 * first start of Safari in the Simulator (up to 2 minutes) out of the first
	 * test. If Safari for iOS cannot be opened at all (its WebDriver session has
	 * retries of its own), the warm-up ends there: the tests fail by themselves.
	 */
	private void warmUpServerWithIOS() throws Exception {
		final int attempts = 5;
		for (int attempt = 1; attempt <= attempts; attempt++) {
			final OpenViduTestappUser user;
			try {
				user = setupBrowserAndConnectToOpenViduTestapp("iosSafari");
			} catch (Exception e) {
				log.warn("iOS warm-up {} of {}: Safari for iOS could not be opened, no more iOS warm-up: {}", attempt,
						attempts, e.getMessage());
				return;
			}
			boolean published = false;
			try {
				clickByScript(user, "#add-user-btn");
				this.setConnectionSettings(user);
				this.clickInTestapp(user, ".connect-btn");
				user.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 2, 20, false);
				published = true;
			} catch (Exception e) {
				log.info("iOS warm-up {} of {}: Safari for iOS did not publish in time", attempt, attempts);
			} finally {
				this.testappUsers.remove(user);
				this.browserUsers.remove(user.getBrowserUser());
				user.dispose();
				this.closeAllRooms(LK);
			}
			if (published) {
				log.info("iOS warm-up {} of {}: Safari for iOS published", attempt, attempts);
				return;
			}
			Thread.sleep(15000);
		}
		log.warn("Safari for iOS did not publish in time during the warm-up: the tests run anyway");
	}

	/**
	 * Opens the testapp in Safari for iOS, the slow part, and then in Safari on the
	 * Mac, and checks that the first page does run in an iPhone
	 */
	private void openBoth() throws Exception {
		ios = setupBrowserAndConnectToOpenViduTestapp("iosSafari");
		mac = setupBrowserAndConnectToOpenViduTestapp("safari");
		final Capabilities capabilities = ((HasCapabilities) ios.getDriver()).getCapabilities();
		final String userAgent = (String) ((JavascriptExecutor) ios.getDriver())
				.executeScript("return navigator.userAgent;");
		log.info("Safari for iOS in {} (iOS {}), user agent: {}", capabilities.getCapability("safari:deviceName"),
				capabilities.getCapability("safari:platformVersion"), userAgent);
		Assertions.assertTrue("ios".equalsIgnoreCase(String.valueOf(capabilities.getCapability("platformName"))),
				"The session of Safari for iOS runs in " + capabilities.getCapability("platformName"));
		Assertions.assertTrue(userAgent.contains("iPhone"), "The page does not run in an iPhone: " + userAgent);
	}

	/**
	 * Safari for iOS and then Safari on the Mac join the Room, each publishing its
	 * camera and its microphone, and each waits until it has subscribed to those
	 * of the other, with a single peer connection
	 */
	private void joinBoth() throws Exception {
		this.joinTestapp(ios, IOS);
		this.joinTestapp(mac, MAC);
		this.waitUntilTestappConnected(ios, 1);
		this.waitUntilTestappConnected(mac, 1);
		this.assertPeerConnections(ios, 0, true);
		this.assertPeerConnections(mac, 0, true);
	}

	/**
	 * Adds a testapp instance (index 0), connects it to the Room with the given
	 * identity, and publishes its camera and its microphone, and waits until both
	 * are published. The camera is not the testapp's default, a simulcast of the
	 * mock camera's 640x480 at 30 fps, but a single layer of 320x240 at 15 fps: the
	 * least that the runner of CI has to encode, and its nested virtual machine to
	 * forward. Through JavaScript, the same in both pages; the connection settings
	 * too, which Safari's typing does not always get right (see
	 * setConnectionSettings)
	 */
	private void joinTestapp(OpenViduTestappUser user, String identity) throws Exception {
		clickByScript(user, "#add-user-btn");
		final String publisherCheckbox = "#openvidu-instance-0 .publisher-checkbox input";
		user.getWaiter().until(ExpectedConditions.presenceOfElementLocated(By.cssSelector(publisherCheckbox)));
		clickByScript(user, publisherCheckbox);
		this.waitUntilTestapp(user, "the testapp instance to be set not to publish on connecting",
				"return document.querySelector(arguments[0]).checked;", Boolean.FALSE::equals, publisherCheckbox);
		this.setConnectionSettings(user);
		testappRun(user, "const input = document.getElementById('participant-name-input-0');"
				+ "Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, arguments[0]);"
				+ "input.dispatchEvent(new Event('input', { bubbles: true }));"
				+ "if (input.value !== arguments[0]) { throw new Error('Could not set the participant name'); }",
				identity);
		this.clickInTestapp(user, ".connect-btn");
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		testappRun(user, "const participant = window['room_0'].localParticipant;"
				+ "return participant.setCameraEnabled(true, { resolution: { width: 320, height: 240, frameRate: 15 } },"
				+ "  { simulcast: false }).then(() => participant.setMicrophoneEnabled(true));");
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
	}

	/**
	 * Waits until testapp instance 0 is connected, has published its camera and
	 * microphone and has a video and an audio element for each of the given
	 * number of remote participants
	 */
	private void waitUntilTestappConnected(OpenViduTestappUser user, int remoteParticipants) throws Exception {
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2 * remoteParticipants);
		user.getWaiter().until(
				ExpectedConditions.numberOfElementsToBe(By.cssSelector("video.remote"), remoteParticipants));
		user.getWaiter().until(
				ExpectedConditions.numberOfElementsToBe(By.cssSelector("audio.remote"), remoteParticipants));
	}

	// Media

	/**
	 * The receiving end of the camera of a remote participant in testapp instance
	 * 0, read from the WebRTC stats of the track's receiver: the codec and the
	 * framesDecoded, packetsReceived, frameWidth and frameHeight of its inbound-rtp
	 * stats, as JSON, or why there are none. The video element is scrolled into
	 * view first: adaptive stream, on in the testapp, sends no video to an element
	 * out of the view.
	 */
	private static final String REMOTE_VIDEO_STATS_SCRIPT = "const done = arguments[arguments.length - 1];"
			+ "const identity = arguments[0];"
			+ "const participant = window['room_0'].remoteParticipants.get(identity);"
			+ "const publication = participant && Array.from(participant.videoTrackPublications.values())"
			+ "  .find(p => p.source === 'camera');"
			+ "const track = publication && publication.track;"
			+ "if (!track || !track.receiver) { done('no camera of ' + identity); return; }"
			+ "track.attachedElements.forEach(e => e.scrollIntoView({ block: 'center' }));"
			+ "track.receiver.getStats().then(stats => {"
			+ "  let inbound = null; const codecs = {};"
			+ "  stats.forEach(s => { if (s.type === 'codec') codecs[s.id] = s.mimeType; });"
			+ "  stats.forEach(s => { if (s.type === 'inbound-rtp') inbound = s; });"
			+ "  done(inbound ? JSON.stringify({ codec: codecs[inbound.codecId],"
			+ "    framesDecoded: inbound.framesDecoded || 0, packetsReceived: inbound.packetsReceived || 0,"
			+ "    frameWidth: inbound.frameWidth || 0, frameHeight: inbound.frameHeight || 0 })"
			+ "    : 'no inbound-rtp stats');"
			+ "}, e => done('getStats failed: ' + e));";

	/** One reading of {@link #REMOTE_VIDEO_STATS_SCRIPT}: its stats, or null */
	private record RemoteVideoStats(String raw, JsonObject stats) {

		long get(String field) {
			return this.stats.get(field).getAsLong();
		}

		@Override
		public String toString() {
			return this.raw;
		}
	}

	private static RemoteVideoStats remoteVideoStats(OpenViduTestappUser user, String identity) {
		final String raw = String.valueOf(((JavascriptExecutor) user.getDriver())
				.executeAsyncScript(REMOTE_VIDEO_STATS_SCRIPT, identity));
		return new RemoteVideoStats(raw, raw.startsWith("{") ? JsonParser.parseString(raw).getAsJsonObject() : null);
	}

	/**
	 * The sending end of the camera of testapp instance 0, as JSON: the capture
	 * settings, the sender's encodings and the codec, frames encoded, packets
	 * sent, frame size, encoder and quality limitation of each outbound-rtp
	 * stream. What a subscriber that receives nothing cannot tell: whether
	 * anything was sent
	 */
	private static String localVideoStats(OpenViduTestappUser user) {
		try {
			return String.valueOf(((JavascriptExecutor) user.getDriver()).executeAsyncScript("""
					const done = arguments[arguments.length - 1];
					const publication = [...window['room_0'].localParticipant.videoTrackPublications.values()]
						.find(p => p.source === 'camera');
					const track = publication && publication.track;
					if (!track || !track.sender) {
						done('no local camera');
						return;
					}
					const settings = track.mediaStreamTrack.getSettings();
					const out = { capture: settings.width + 'x' + settings.height + ' ' + track.mediaStreamTrack.readyState
						+ (track.mediaStreamTrack.muted ? ' muted' : ''),
						encodings: track.sender.getParameters().encodings.map(e => (e.rid || '-') + ':' + e.active),
						outbound: [] };
					track.sender.getStats().then(stats => {
						const codecs = {};
						stats.forEach(s => { if (s.type === 'codec') codecs[s.id] = s.mimeType + ' ' + (s.sdpFmtpLine || ''); });
						stats.forEach(s => {
							if (s.type === 'outbound-rtp') {
								out.outbound.push({ rid: s.rid, codec: codecs[s.codecId], framesEncoded: s.framesEncoded,
									packetsSent: s.packetsSent, frame: s.frameWidth + 'x' + s.frameHeight,
									encoder: s.encoderImplementation, limitation: s.qualityLimitationReason });
							}
						});
						done(JSON.stringify(out));
					}, e => done('getStats failed: ' + e));
					"""));
		} catch (Exception e) {
			return "unavailable (" + e.getMessage() + ")";
		}
	}

	/**
	 * Waits until testapp instance 0 decodes the camera of the remote participant
	 * at IOS_MIN_VIDEO_FPS or more over a window of at least
	 * MIN_FRAMES_DECODED_WINDOW_MILLIS
	 */
	private void waitUntilRemoteVideoIsDecoded(OpenViduTestappUser user, String who, String remoteIdentity)
			throws InterruptedException {
		final long start = System.currentTimeMillis();
		final long deadline = start + IOS_WAIT.toMillis();
		RemoteVideoStats first = null;
		RemoteVideoStats last = null;
		long windowStart = 0;
		while (System.currentTimeMillis() < deadline) {
			last = remoteVideoStats(user, remoteIdentity);
			if (last.stats() != null) {
				if (first == null) {
					first = last;
					windowStart = System.currentTimeMillis();
				} else {
					long windowMillis = System.currentTimeMillis() - windowStart;
					long frames = last.get("framesDecoded") - first.get("framesDecoded");
					if (windowMillis >= MIN_FRAMES_DECODED_WINDOW_MILLIS
							&& frames * 1000 >= IOS_MIN_VIDEO_FPS * windowMillis) {
						log.info("{} decodes the camera of {} at {} fps (after {} s): {}", who, remoteIdentity,
								String.format("%.1f", frames * 1000d / windowMillis), secondsSince(start), last);
						return;
					}
				}
			}
			Thread.sleep(500);
		}
		Assertions.fail(who + ": timeout waiting to decode the camera of " + remoteIdentity + " at "
				+ IOS_MIN_VIDEO_FPS + " fps or more. First stats: " + first + ". Last stats: " + last
				+ ". Subscriber: " + this.subscriberConnectionDiagnostics(user, 0) + ". Publisher: "
				+ localVideoStats(user == ios ? mac : ios));
	}

	/**
	 * Waits until testapp instance 0 receives the audio of the remote participant
	 * and plays it out: over a window of at least MIN_FRAMES_DECODED_WINDOW_MILLIS,
	 * packets of it arrive and the duration of the samples played out grows. How
	 * loud it is, is not checked
	 */
	private void waitUntilRemoteAudioArrives(OpenViduTestappUser user, String who, String remoteIdentity)
			throws InterruptedException {
		final JavascriptExecutor js = (JavascriptExecutor) user.getDriver();
		final long start = System.currentTimeMillis();
		final long deadline = start + IOS_WAIT.toMillis();
		JsonObject first = null;
		long windowStart = 0;
		String last = null;
		while (System.currentTimeMillis() < deadline) {
			last = String.valueOf(js.executeAsyncScript(REMOTE_AUDIO_STATS_SCRIPT, remoteIdentity, 0));
			if (last.startsWith("{")) {
				final JsonObject stats = JsonParser.parseString(last).getAsJsonObject();
				if (first == null) {
					first = stats;
					windowStart = System.currentTimeMillis();
				} else if (System.currentTimeMillis() - windowStart >= MIN_FRAMES_DECODED_WINDOW_MILLIS
						&& audioStat(stats, "packetsReceived") > audioStat(first, "packetsReceived")
						&& audioStat(stats, "totalSamplesDuration") > audioStat(first, "totalSamplesDuration")) {
					log.info("{} receives the audio of {} (after {} s): {} packets and {} s played in {} s", who,
							remoteIdentity, secondsSince(start),
							(long) (audioStat(stats, "packetsReceived") - audioStat(first, "packetsReceived")),
							String.format("%.1f",
									audioStat(stats, "totalSamplesDuration") - audioStat(first, "totalSamplesDuration")),
							secondsSince(windowStart));
					return;
				}
			}
			Thread.sleep(500);
		}
		Assertions.fail(who + ": timeout waiting to receive and play the audio of " + remoteIdentity
				+ ". First stats: " + first + ". Last stats: " + last);
	}

	// Data

	/**
	 * Sends a reliable data message with the testapp's own button (instance 0),
	 * once, and waits until the other testapp receives it
	 */
	private void sendDataMessageUntilReceived(OpenViduTestappUser sender, String senderIdentity,
			List<String> received, String receiverWho) throws InterruptedException {
		final String expected = "Message from " + senderIdentity + " to all room (kind: RELIABLE)";
		final long start = System.currentTimeMillis();
		final long deadline = start + IOS_WAIT.toMillis();
		this.clickInTestapp(sender, ".message-reliable-btn");
		while (!received.contains(expected)) {
			Assertions.assertTrue(System.currentTimeMillis() < deadline,
					receiverWho + ": timeout waiting for the data message of " + senderIdentity + ". Received: "
							+ received + ". Data channels of the sender: " + dataChannels(sender));
			Thread.sleep(100);
		}
		log.info("{} receives the data message of {} (after {} s)", receiverWho, senderIdentity, secondsSince(start));
	}

	/**
	 * The data channels of the livekit-client Room of testapp instance 0: state
	 * and bytes buffered of the reliable and the lossy one it sends through
	 */
	private static String dataChannels(OpenViduTestappUser user) {
		try {
			return String.valueOf(((JavascriptExecutor) user.getDriver()).executeScript("""
					const engine = window['room_0'].engine;
					const describe = dc => dc ? dc.label + ' ' + dc.readyState + ', ' + dc.bufferedAmount + ' bytes buffered'
						: 'none';
					return 'reliable: ' + describe(engine.reliableDC) + '; lossy: ' + describe(engine.lossyDC)
						+ '; Room ' + window['room_0'].state;
					"""));
		} catch (Exception e) {
			return "unavailable (" + e.getMessage() + ")";
		}
	}

	// Server

	/** Waits until the server has exactly these participants in {@link #ROOM}, sorted */
	private void waitUntilParticipantIdentities(List<String> expected, String when) throws Exception {
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		List<String> identities = participantIdentities();
		while (!expected.equals(identities) && System.currentTimeMillis() < deadline) {
			Thread.sleep(250);
			identities = participantIdentities();
		}
		Assertions.assertEquals(expected, identities, "Wrong participants in Room " + ROOM + " " + when);
	}

	/**
	 * Waits until the server has exactly these participants in {@link #ROOM},
	 * sorted, each with its camera and its microphone. The server lists a track
	 * once its media arrives, which can be seconds after the client has it
	 * published
	 */
	private void waitUntilCamerasAndMicrophones(List<String> identities) throws Exception {
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		Map<String, List<TrackSource>> expected = new TreeMap<>();
		identities.forEach(identity -> expected.put(identity, List.of(TrackSource.CAMERA, TrackSource.MICROPHONE)));
		Map<String, List<TrackSource>> sources = participantTrackSources();
		while (!expected.equals(sources) && System.currentTimeMillis() < deadline) {
			Thread.sleep(250);
			sources = participantTrackSources();
		}
		Assertions.assertEquals(expected, sources, "Wrong participants or tracks in Room " + ROOM);
	}

	/** The sources of the tracks of each participant in {@link #ROOM}, sorted */
	private static Map<String, List<TrackSource>> participantTrackSources() throws IOException {
		Map<String, List<TrackSource>> sources = new TreeMap<>();
		List<ParticipantInfo> participants = LK.listParticipants(ROOM).execute().body();
		if (participants != null) {
			participants.forEach(participant -> sources.put(participant.getIdentity(),
					participant.getTracksList().stream().map(TrackInfo::getSource).sorted().toList()));
		}
		return sources;
	}

	private static List<String> participantIdentities() throws IOException {
		List<ParticipantInfo> participants = LK.listParticipants(ROOM).execute().body();
		return participants == null ? List.of()
				: participants.stream().map(ParticipantInfo::getIdentity).sorted().toList();
	}

	// Testapp

	/**
	 * Runs the script in the testapp as the body of a function, with the given
	 * arguments in arguments[0], arguments[1]..., waits for the promise it may
	 * return, and fails if it throws or the promise rejects
	 */
	private static void testappRun(OpenViduTestappUser user, String script, Object... arguments) {
		Object result = ((JavascriptExecutor) user.getDriver())
				.executeAsyncScript("const done = arguments[arguments.length - 1];"
						+ "Promise.resolve().then(() => { " + script + " })"
						+ ".then(() => done('ok'), e => done('error: ' + e));", arguments);
		Assertions.assertEquals("ok", result, "Script failed in the testapp: " + script);
	}

	/**
	 * Clicks the element through JavaScript, once it is there: a WebDriver click
	 * on a phone's small screen can land on another element covering it
	 */
	private static void clickByScript(OpenViduTestappUser user, String cssSelector) {
		user.getWaiter().until(ExpectedConditions.presenceOfElementLocated(By.cssSelector(cssSelector)));
		((JavascriptExecutor) user.getDriver()).executeScript("document.querySelector(arguments[0]).click();",
				cssSelector);
	}

	/** Clicks the element of testapp instance 0 through JavaScript, once it is there */
	private void clickInTestapp(OpenViduTestappUser user, String selector) {
		clickByScript(user, "#openvidu-instance-0 " + selector);
	}

	/**
	 * Waits until the script, run in the testapp with the given arguments, returns
	 * a value that fulfils the condition
	 */
	private void waitUntilTestapp(OpenViduTestappUser user, String description, String script,
			Predicate<Object> condition, Object... arguments) throws InterruptedException {
		final JavascriptExecutor js = (JavascriptExecutor) user.getDriver();
		final long deadline = System.currentTimeMillis() + IOS_WAIT.toMillis();
		Object last = null;
		while (System.currentTimeMillis() < deadline) {
			last = js.executeScript(script, arguments);
			if (condition.test(last)) {
				return;
			}
			Thread.sleep(500);
		}
		Assertions.fail(user.getBrowserUser().getClass().getSimpleName() + ": timeout waiting for " + description
				+ ". Last value: " + last);
	}

	private static String secondsSince(long startMillis) {
		return String.format("%.1f", (System.currentTimeMillis() - startMillis) / 1000d);
	}

	// Diagnostics

	/**
	 * These tests cannot be reproduced without a Mac: a failed one leaves a
	 * picture of the Simulator's screen, with any dialog of iOS, and of both
	 * pages, and logs the peer connection of Safari for iOS, before the browsers
	 * are closed
	 */
	private void saveDiagnostics(String test) {
		try {
			Files.createDirectories(SCREENSHOTS_DIR);
			final String udid = System.getProperty("IOS_SIMULATOR_UDID", "booted");
			new ProcessBuilder("xcrun", "simctl", "io", udid.isBlank() ? "booted" : udid, "screenshot",
					SCREENSHOTS_DIR.resolve(test + "-simulator.png").toString()).inheritIO().start()
					.waitFor(30, TimeUnit.SECONDS);
			// The whole screen of the Mac, which shows whether the window of Safari on the
			// Mac was covered (macOS slows down the apps it does not show), and what was
			// taking the processors of the runner (4 on the Intel runner of CI): Safari on
			// the Mac has sent its camera at 3 to 4 fps in some runs
			new ProcessBuilder("screencapture", "-x", SCREENSHOTS_DIR.resolve(test + "-mac-screen.png").toString())
					.inheritIO().start().waitFor(30, TimeUnit.SECONDS);
			final Process ps = new ProcessBuilder("ps", "-Ao", "pcpu,pmem,comm", "-r").redirectErrorStream(true)
					.start();
			final List<String> processes = new String(ps.getInputStream().readAllBytes()).lines().limit(16)
					.toList();
			ps.waitFor(30, TimeUnit.SECONDS);
			log.error("Processes of the Mac taking the most processor time:\n{}", String.join("\n", processes));
			for (OpenViduTestappUser user : new OpenViduTestappUser[] { ios, mac }) {
				if (user != null) {
					Files.write(SCREENSHOTS_DIR.resolve(test + (user == ios ? "-ios" : "-mac") + ".png"),
							((TakesScreenshot) user.getDriver()).getScreenshotAs(OutputType.BYTES));
				}
			}
			log.info("Screenshots of the failed test {} saved in {}", test, SCREENSHOTS_DIR);
		} catch (Exception e) {
			log.warn("Could not save the screenshots of the failed test {}: {}", test, e.getMessage());
		}
		if (ios != null) {
			log.error("Peer connection of Safari for iOS: {}", this.subscriberConnectionDiagnostics(ios, 0));
		}
	}

}
