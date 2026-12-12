package io.openvidu.test.e2e;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.TakesScreenshot;
import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.remote.RemoteWebDriver;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.livekit.server.AccessToken;
import io.livekit.server.CanPublish;
import io.livekit.server.CanSubscribe;
import io.livekit.server.RoomJoin;
import io.livekit.server.RoomName;
import io.openvidu.test.browsers.utils.BrowserNames;
import livekit.LivekitModels.ParticipantInfo;
import livekit.LivekitModels.ParticipantPermission;
import livekit.LivekitModels.TrackInfo;
import livekit.LivekitModels.TrackSource;

/**
 * E2E tests of a native Android app built with the official LiveKit Android SDK
 * (src/test/resources/android-app), running in an Android emulator and driven
 * through Appium, in the same Room as openvidu-testapp in Chrome and Firefox.
 * Most of those tests run as well with the simplest apps built with the LiveKit
 * React Native SDK and the LiveKit Flutter SDK
 * (src/test/resources/react-native-app and flutter-app), with the same steps
 * and checks: media in both directions, connection quality, mute and unmute,
 * data messages, reconnection, adaptive stream, simulcast with dynacast. SVC
 * and the SDK's events are tested with the native app only. And of
 * openvidu-testapp in Chrome and Firefox for Android, in that emulator (the
 * androidBrowser* tests): media, video codecs, data, simulcast with dynacast,
 * adaptive stream and SVC.
 *
 * Kept apart from {@link OpenViduTestAppE2eTest} because they need the image
 * openvidu/openvidu-test-e2e-android (see docker/openvidu-test-e2e-android) and
 * a host with KVM, where they are skipped otherwise, and because they need
 * minutes before the first one starts: the APK of each app is built (see
 * OpenViduTestE2e.AndroidApp) and the emulator they share is booted (about 1
 * minute), then each test gets the app or the browser as a new process (see
 * setupAndroidApp and setupAndroidBrowser). Run them with
 * {@code mvn -Dtest=OpenViduAndroidE2eTest test}.
 *
 * The emulator's camera gives a few frames per second, so the videos the app
 * sends and receives are held to {@link #ANDROID_MIN_VIDEO_FPS}, not to
 * MIN_FRAMES_DECODED_FPS: these tests check that video and audio flow and play
 * in both directions, not their quality. The video the app receives is judged
 * by the frames WebRTC decodes, as in the browsers (see {@link DecodedFrames}).
 * The emulator's microphone records silence: the native app mixes 440 Hz beeps
 * into it ("Test tone"), as the fake microphone of a browser produces one, and
 * the React Native and Flutter apps send that silence: the browsers check that
 * their audio arrives and plays, not that it is audible (see
 * waitUntilTestappPlaysAndroidAudio). The apps' README
 * (src/test/resources/README.md) explains the rest of what they do to run in an
 * emulator.
 */
@Tag("e2e")
@DisplayName("E2E tests for the Android app")
@ExtendWith(SpringExtension.class)
@ExtendWith(AndroidResults.class)
public class OpenViduAndroidE2eTest extends AbstractOpenViduTestappE2eTest {

	private static final String ROOM = "TestRoom"; // The testapp's default Room
	private static final String ANDROID = "AndroidUser";

	// A video that keeps decoding new frames at this rate is playing: frozen ones
	// decode none
	private static final long ANDROID_MIN_VIDEO_FPS = 1;

	// What an audio track must sustain to count as sound: in the Android app,
	// samples (any sample rate is at least 8 kHz) whose level (RMS of the 16-bit
	// samples over about 2 s) is far above silence and Opus comfort noise; in a
	// browser, a mean square of the audio level (the rate at which totalAudioEnergy
	// grows) of an audible sound, which is 1e-4 for an RMS of 1% of full scale
	private static final long ANDROID_MIN_AUDIO_SAMPLES_PER_SECOND = 8000;
	private static final long ANDROID_MIN_AUDIO_LEVEL = 300;
	// Audio that may be silence keeps arriving if it brings this many packets per
	// second: Opus with DTX, LiveKit's default, sends one every 400 ms of silence
	private static final long ANDROID_MIN_AUDIO_PACKETS_PER_SECOND = 1;

	private static final Duration ANDROID_WAIT = Duration.ofSeconds(30);
	/**
	 * How long a LiveKit SDK may take to reconnect: the native SDK (2.31.0) gives a
	 * reconnection 60 s (RTCEngine's MAX_RECONNECT_TIMEOUT)
	 */
	private static final Duration ANDROID_RECONNECTION_WINDOW = Duration.ofSeconds(60);
	/**
	 * How many times a wait for the testapp to play the app's video moves to the
	 * video that the app publishes after its SDK joined the Room once more (see
	 * {@link #waitUntilTestappPlaysAndroidApp(OpenViduTestappUser, OpenViduAndroidAppUser, TrackInfo, Instant)})
	 */
	private static final int MAX_REJOIN_RESTARTS = 2;

	// How long a publisher in the emulator must have been sending a layer without
	// a subscriber receiving it for the test to fail (see
	// waitUntilSubscriberReceivesLayerIfSent): the server switches a subscriber to
	// a layer within seconds of its arrival (3.6 s at most in CI)
	private static final Duration ANDROID_LAYER_STEADY = Duration.ofSeconds(10);

	// Where a failed test with an Android browser leaves a screenshot of the page
	private static final Path ANDROID_SCREENSHOTS_DIR = Path.of("target", "android-screenshots").toAbsolutePath();

	@BeforeAll()
	protected static void setupAll() throws Exception {
		loadEnvironmentVariables();
		setUpLiveKitClient();
		prePullAndroidImage();
		prePullRemoteBrowserImages(BrowserNames.CHROME, BrowserNames.FIREFOX);
	}

	@AfterAll()
	protected static void teardownAll() {
		stopAndroidEmulator();
	}

	@BeforeEach()
	protected void setupEach() {
		this.closeAllRooms(LK);
	}

	@AfterEach()
	protected void finishEach() {
		this.closeAllRooms(LK);
	}

	/**
	 * The Android app joins a Room, publishing its camera and microphone, and a
	 * Chrome and a Firefox testapp join it too. Each of the three plays the video
	 * and the audio of the other two, the server has the three of them with their
	 * tracks, every participant sees the connection quality of the others, and the
	 * browsers hear the app as an active speaker. Then the app leaves and
	 * everybody sees it go. The React Native and Flutter apps send the silence of
	 * the emulator's microphone, so they are no active speaker.
	 */
	@ParameterizedTest(name = "{0} app, Chrome and Firefox: video and audio in both directions")
	@EnumSource(AndroidApp.class)
	@DisplayName("Android app, Chrome and Firefox: video and audio in both directions")
	void androidAppChromeFirefoxTest(AndroidApp app) throws Exception {
		log.info("{} app, Chrome and Firefox: video and audio in both directions", app);
		// The slow part goes first, before the Room exists (OpenVidu in evaluation
		// mode closes Rooms after 5 minutes): building the app and booting the
		// emulator take minutes
		OpenViduAndroidAppUser android = setupAndroidAppUser(app);
		final Map<OpenViduTestappUser, String> browsers = new LinkedHashMap<>();
		browsers.put(setupBrowserAndConnectToOpenViduTestapp("chrome"), "ChromeUser");
		browsers.put(setupBrowserAndConnectToOpenViduTestapp("firefox"), "FirefoxUser");

		withAndroidDiagnostics(android, () -> {
			connectAndroidApp(android, null, true);
			for (Entry<OpenViduTestappUser, String> browser : browsers.entrySet()) {
				browser.getKey().getDriver().findElement(By.id("add-user-btn")).click();
				connectTestappInstance(browser.getKey(), browser.getValue());
			}
			for (OpenViduTestappUser user : browsers.keySet()) {
				waitUntilTestappConnected(user, true, 2);
			}

			// The server has the three participants, and the app publishes its camera
			// and its microphone unmuted
			List<ParticipantInfo> participants = LK.listParticipants(ROOM).execute().body();
			Assertions.assertNotNull(participants, "Could not list the participants of Room " + ROOM);
			Assertions.assertEquals(List.of(ANDROID, "ChromeUser", "FirefoxUser"),
					participants.stream().map(ParticipantInfo::getIdentity).sorted().toList(),
					"Wrong participants in Room " + ROOM);
			Assertions.assertTrue(
					participants.stream().allMatch(p -> p.getState() == ParticipantInfo.State.ACTIVE),
					"Every participant should be ACTIVE: " + participants);
			TrackInfo androidVideo = androidTrack(TrackSource.CAMERA);
			TrackInfo androidAudio = androidTrack(TrackSource.MICROPHONE);
			Assertions.assertFalse(androidVideo.getMuted(), "The Android app's camera track is muted");
			Assertions.assertFalse(androidAudio.getMuted(), "The Android app's microphone track is muted");
			log.info("The {} app publishes {} {}x{} ({} layers) and {}", app, androidVideo.getMimeType(),
					androidVideo.getWidth(), androidVideo.getHeight(), videoLayers(androidVideo),
					androidAudio.getMimeType());

			// Both browsers play the app's video and audio, and the app plays theirs
			for (OpenViduTestappUser user : browsers.keySet()) {
				androidVideo = waitUntilTestappPlaysAndroidApp(user, android, androidVideo);
			}
			waitUntilAndroidAppPlays(android, browsers.values());

			// Connection quality, as every participant sees it
			android.waitUntilStatus("its own connection quality and that of " + browsers.values()
					+ " to be EXCELLENT or GOOD",
					status -> isGoodQuality(status.get("connectionQuality").getAsString())
							&& browsers.values().stream().allMatch(identity -> isGoodQuality(OpenViduAndroidAppUser
									.remoteParticipant(status, identity).get("connectionQuality").getAsString())),
					ANDROID_WAIT);
			Assertions.assertTrue(android.getStatus().getAsJsonObject("events").has("ConnectionQualityChanged"),
					"The Android app never received a ConnectionQualityChanged event");
			for (OpenViduTestappUser user : browsers.keySet()) {
				waitUntilTestapp(user, "the connection quality of " + ANDROID + " to be excellent or good",
						"return window['room_0'].remoteParticipants.get(arguments[0])?.connectionQuality;",
						quality -> "excellent".equals(quality) || "good".equals(quality), ANDROID);
			}

			// The native app's test tone makes it an active speaker
			if (app == AndroidApp.NATIVE) {
				for (OpenViduTestappUser user : browsers.keySet()) {
					waitUntilTestapp(user, ANDROID + " to be an active speaker",
							"return window['room_0'].activeSpeakers.map(p => p.identity).join(',');",
							speakers -> List.of(String.valueOf(speakers).split(",")).contains(ANDROID), ANDROID);
				}
			}

			// The app leaves, and the browsers and the server see it go
			android.disconnect();
			android.waitUntilStatus("the Room to be disconnected",
					status -> "DISCONNECTED".equals(OpenViduAndroidAppUser.state(status)), ANDROID_WAIT);
			for (OpenViduTestappUser user : browsers.keySet()) {
				user.getEventManager().waitUntilEventReaches("participantDisconnected", "RoomEvent", 1);
				user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.cssSelector("video.remote"), 1));
			}
			waitUntilParticipantIdentities(List.of("ChromeUser", "FirefoxUser"), "after the Android app left");
		});
	}

	/**
	 * The Android app and a Chrome testapp in a Room: the app turns its camera and
	 * its microphone off and on again, which Chrome and the server see as the
	 * tracks being muted and unmuted, and Chrome plays them again once unmuted.
	 * Then the app and Chrome send each other a data message.
	 */
	@ParameterizedTest(name = "{0} app: mute and unmute, and data messages")
	@EnumSource(AndroidApp.class)
	@DisplayName("Android app: mute and unmute, and data messages")
	void androidAppMuteAndDataTest(AndroidApp app) throws Exception {
		log.info("{} app: mute and unmute, and data messages", app);
		OpenViduAndroidAppUser android = setupAndroidAppUser(app);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		withAndroidDiagnostics(android, () -> {
			connectAndroidApp(android, null, true);
			chrome.getDriver().findElement(By.id("add-user-btn")).click();
			connectTestappInstance(chrome, "ChromeUser");
			waitUntilTestappConnected(chrome, true, 1);
			TrackInfo androidVideo = waitUntilTestappPlaysAndroidApp(chrome, android,
					androidTrack(TrackSource.CAMERA));
			TrackInfo androidAudio = androidTrack(TrackSource.MICROPHONE);

			// Camera off and on
			android.setSwitch("camera", false);
			chrome.getEventManager().waitUntilEventReaches("trackMuted", "RoomEvent", 1);
			waitUntilServerSeesMuted(androidVideo, true);
			android.waitUntilStatus("its camera track to be muted",
					status -> OpenViduAndroidAppUser.localTrack(status, "video").get("muted").getAsBoolean(),
					ANDROID_WAIT);
			android.setSwitch("camera", true);
			chrome.getEventManager().waitUntilEventReaches("trackUnmuted", "RoomEvent", 1);
			waitUntilServerSeesMuted(androidVideo, false);
			waitUntilSubscriberFramesDecodedIncrease(chrome, testappVideoOf(chrome, androidVideo),
					ANDROID_MIN_VIDEO_FPS);

			// Microphone off and on
			android.setSwitch("microphone", false);
			chrome.getEventManager().waitUntilEventReaches("trackMuted", "RoomEvent", 2);
			waitUntilServerSeesMuted(androidAudio, true);
			android.waitUntilStatus("its microphone track to be muted",
					status -> OpenViduAndroidAppUser.localTrack(status, "audio").get("muted").getAsBoolean(),
					ANDROID_WAIT);
			android.setSwitch("microphone", true);
			chrome.getEventManager().waitUntilEventReaches("trackUnmuted", "RoomEvent", 2);
			waitUntilServerSeesMuted(androidAudio, false);
			waitUntilTestappPlaysAndroidAudio(chrome, android);

			// Data, from the app to Chrome
			CompletableFuture<String> received = new CompletableFuture<>();
			chrome.getEventManager().on("dataReceived", "RoomEvent",
					event -> received.complete(event.get("eventDescription").getAsString()));
			android.tap("send_data");
			String dataReceived;
			try {
				dataReceived = received.get(15, TimeUnit.SECONDS);
			} catch (TimeoutException e) {
				dataReceived = null;
			}
			Assertions.assertEquals("Hello from " + app + " (kind: RELIABLE)", dataReceived,
					"Wrong data message received by Chrome from the Android app (null: none in 15 s)");
			chrome.getEventManager().off("dataReceived", "RoomEvent");

			// And from Chrome to the app
			((JavascriptExecutor) chrome.getDriver()).executeScript("window['room_0'].localParticipant.publishData("
					+ "new TextEncoder().encode('Hello from Chrome'), { reliable: true, topic: 'openvidu-e2e' });");
			android.waitUntilStatus("the data message from Chrome", status -> {
				for (JsonElement message : status.getAsJsonArray("data")) {
					JsonObject m = message.getAsJsonObject();
					if ("ChromeUser".equals(stringOrNull(m, "from")) && "Hello from Chrome".equals(stringOrNull(m, "text"))
							&& "openvidu-e2e".equals(stringOrNull(m, "topic"))) {
						return true;
					}
				}
				return false;
			}, ANDROID_WAIT);
		});
	}

	/**
	 * The Android app and a Chrome testapp in a Room, and the emulator loses its
	 * network for a few seconds (airplane mode). The app reconnects on its own,
	 * resuming its session or joining again, as the server decides, and then
	 * Chrome plays its video and audio again and the app plays Chrome's. The test
	 * waits for the app to publish again as long as its SDK may take to reconnect
	 * (see {@link #androidCameraAfterReconnection}).
	 */
	@ParameterizedTest(name = "{0} app: reconnection after a network outage")
	@EnumSource(AndroidApp.class)
	@DisplayName("Android app: reconnection after a network outage")
	void androidAppReconnectionTest(AndroidApp app) throws Exception {
		log.info("{} app: reconnection after a network outage", app);
		OpenViduAndroidAppUser android = setupAndroidAppUser(app);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		withAndroidDiagnostics(android, () -> {
			connectAndroidApp(android, null, true);
			chrome.getDriver().findElement(By.id("add-user-btn")).click();
			connectTestappInstance(chrome, "ChromeUser");
			waitUntilTestappConnected(chrome, true, 1);
			waitUntilTestappPlaysAndroidApp(chrome, android, androidTrack(TrackSource.CAMERA));
			waitUntilAndroidAppPlays(android, List.of("ChromeUser"));

			// No network for a few seconds
			androidShell("cmd", "connectivity", "airplane-mode", "enable");
			android.waitUntilStatus("the app to notice the outage (Reconnecting)",
					status -> status.getAsJsonObject("events").has("Reconnecting"), ANDROID_WAIT);
			Thread.sleep(5000);
			androidShell("cmd", "connectivity", "airplane-mode", "disable");
			JsonObject status = android.waitUntilStatus("the app to reconnect (Reconnected)",
					s -> "CONNECTED".equals(OpenViduAndroidAppUser.state(s))
							&& s.getAsJsonObject("events").has("Reconnected"),
					Duration.ofSeconds(60));
			final Instant rejoinsUntil = Instant.now().plus(ANDROID_RECONNECTION_WINDOW);
			log.info("The {} app reconnected. Its events: {}", app, status.getAsJsonObject("events"));
			// The outage brought the emulator a new Wi-Fi network: what the waits from now
			// on compare with, so that a reconnection over it is not taken for an outage
			androidNetworkChange();

			// The media flows again both ways, through the tracks the app publishes now
			TrackInfo androidVideo = androidCameraAfterReconnection(android);
			chrome.getWaiter().until(ExpectedConditions.presenceOfElementLocated(
					By.cssSelector("video.remote[id*='--" + androidVideo.getSid() + "']")));
			waitUntilTestappPlaysAndroidApp(chrome, android, androidVideo, rejoinsUntil);
			waitUntilAndroidAppPlays(android, List.of("ChromeUser"));
			Assertions.assertEquals(List.of(ANDROID, "ChromeUser"), participantIdentities(),
					"Wrong participants in Room " + ROOM + " after the Android app reconnected");
		});
	}

	/**
	 * The Android app receives Chrome's 1080p simulcast video with adaptive stream,
	 * as LiveKit recommends for apps: the server sends the layer that fits the size
	 * of the app's video view (360p in a small view, 1080p in a large one) and
	 * nothing while the view is hidden. Chrome's encoder follows with dynacast: it
	 * pauses the layers that the app does not receive.
	 */
	@ParameterizedTest(name = "{0} app: adaptive stream")
	@EnumSource(AndroidApp.class)
	@DisplayName("Android app: adaptive stream")
	void androidAppAdaptiveStreamTest(AndroidApp app) throws Exception {
		log.info("{} app: adaptive stream", app);
		OpenViduAndroidAppUser android = setupAndroidAppUser(app);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		withAndroidDiagnostics(android, () -> {
			connectAndroidApp(android, null, true);
			chrome.getDriver().findElement(By.id("add-user-btn")).click();
			connectTestappInstance(chrome, "ChromeUser");
			waitUntilTestappConnected(chrome, true, 1);
			final WebElement chromeVideo = chrome.getDriver()
					.findElement(By.cssSelector("#openvidu-instance-0 video.local"));

			// A small view (90 dp high): the 360p layer, so Chrome pauses its 1080p one
			waitUntilAndroidAppReceivesVideoHeight(android, "ChromeUser", 360);
			waitUntilAndroidAppDecodes(android, "ChromeUser");
			waitUntilPublisherLayerActive(chrome, chromeVideo, "f", false);

			// A large view (180 dp high): the 1080p layer, which Chrome sends again
			android.setSwitch("large_videos", true);
			waitUntilAndroidAppReceivesVideoHeight(android, "ChromeUser", 1080);
			waitUntilAndroidAppDecodes(android, "ChromeUser");
			waitUntilPublisherLayerActive(chrome, chromeVideo, "f", true);

			// No view on screen: no video at all, and Chrome pauses every layer
			android.setSwitch("show_videos", false);
			waitUntilAndroidAppStopsReceiving(android, "ChromeUser");
			waitUntilPublisherLayerActive(chrome, chromeVideo, "q", false);

			// The view back: Chrome sends its 1080p layer again, and the app decodes it
			// (in this order: the size of the last frame decoded is still 1080p)
			android.setSwitch("show_videos", true);
			waitUntilPublisherLayerActive(chrome, chromeVideo, "f", true);
			waitUntilAndroidAppDecodes(android, "ChromeUser");
			waitUntilAndroidAppReceivesVideoHeight(android, "ChromeUser", 1080);
		});
	}

	/**
	 * The Android app publishes its camera with three VP8 simulcast layers (the
	 * React Native and Flutter apps with their SDK's defaults, which are those), and
	 * a Chrome testapp without adaptive stream subscribes to it at a chosen maximum
	 * quality. Chrome receives the smaller or the larger layer, and the app's
	 * encoder follows with dynacast: it sends only the layers someone receives.
	 */
	@ParameterizedTest(name = "{0} app: simulcast and dynacast")
	@EnumSource(AndroidApp.class)
	@DisplayName("Android app: simulcast and dynacast")
	void androidAppSimulcastDynacastTest(AndroidApp app) throws Exception {
		log.info("{} app: simulcast and dynacast", app);
		OpenViduAndroidAppUser android = setupAndroidAppUser(app);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		withAndroidDiagnostics(android, () -> {
			connectAndroidApp(android, "vp8", true);
			// Nobody receives its video yet: dynacast pauses every layer
			android.waitUntilStatus("its three simulcast layers to be paused (dynacast, no subscriber)",
					status -> activeLayers(status).isEmpty()
							&& OpenViduAndroidAppUser.localVideoLayers(status).size() == 3,
					ANDROID_WAIT);
			TrackInfo androidVideo = androidTrack(TrackSource.CAMERA);
			Assertions.assertEquals("video/VP8", androidVideo.getMimeType(), "Wrong codec of the " + app + " app");
			Assertions.assertEquals(3, videoLayers(androidVideo),
					"The " + app + " app should publish 3 simulcast layers: " + androidVideo);

			this.addSubscriber(chrome, false);
			connectTestappInstance(chrome, "ChromeUser");
			waitUntilTestappConnected(chrome, false, 1);
			final String instance = "#openvidu-instance-0";
			final WebElement video = testappVideoOf(chrome, androidVideo);
			waitUntilSubscriberFramesDecodedIncrease(chrome, video, ANDROID_MIN_VIDEO_FPS);

			// LOW: the lowest layer only
			this.selectSubscriberVideoQuality(chrome, instance, "LOW");
			waitUntilAndroidAppSendsLayers(android, List.of("q"));
			final int lowWidth = waitUntilSubscriberFrameWidthSettles(chrome, video);

			// MEDIUM: the two lower layers
			final String who = "the " + app + " app";
			this.selectSubscriberVideoQuality(chrome, instance, "MEDIUM");
			waitUntilAndroidAppSendsLayers(android, List.of("h", "q"));
			waitUntilSubscriberReceivesLayerIfSent(chrome, video, (int) (1.5 * lowWidth), "h", who,
					androidAppLayer(android, "h"));

			// HIGH: every layer, and Chrome receives the top one: the camera captures 720p,
			// four times as wide as the lowest layer and twice as wide as the middle one
			this.selectSubscriberVideoQuality(chrome, instance, "HIGH");
			waitUntilAndroidAppSendsLayers(android, List.of("f", "h", "q"));
			waitUntilSubscriberReceivesLayerIfSent(chrome, video, 3 * lowWidth, "f", who,
					androidAppLayer(android, "f"));
			waitUntilSubscriberFramesDecodedIncrease(chrome, video, ANDROID_MIN_VIDEO_FPS);
		});
	}

	/**
	 * The Android app publishes its camera with an SVC codec (three spatial and
	 * three temporal layers, L3T3_KEY), and a Chrome testapp without adaptive
	 * stream plays it, receiving fewer spatial layers at a lower maximum quality.
	 * Chrome publishes the same SVC codec, which the app decodes.
	 */
	@ParameterizedTest(name = "Android app: SVC {0}")
	@ValueSource(strings = { "vp9", "av1" })
	@DisplayName("Android app: SVC")
	void androidAppSvcTest(String codec) throws Exception {
		log.info("Android app: SVC {}", codec);
		final String mimeType = "video/" + codec.toUpperCase();
		OpenViduAndroidAppUser android = setupAndroidAppUser();
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		withAndroidDiagnostics(android, () -> {
			connectAndroidApp(android, codec, true);
			android.waitUntilStatus("its camera to be encoded with " + mimeType + " L3T3_KEY", status -> {
				JsonObject layer = OpenViduAndroidAppUser.localVideoLayers(status).isEmpty() ? null
						: OpenViduAndroidAppUser.localVideoLayers(status).get(0).getAsJsonObject();
				return layer != null && mimeType.equals(stringOrNull(layer, "codec"))
						&& "L3T3_KEY".equals(stringOrNull(layer, "scalabilityMode"));
			}, ANDROID_WAIT);
			TrackInfo androidVideo = androidTrack(TrackSource.CAMERA);
			Assertions.assertEquals(mimeType, androidVideo.getMimeType(), "Wrong codec of the Android app");

			// Chrome publishes the same codec, and subscribes without adaptive stream
			this.addPublisher(chrome, true, true, true, false, true, true, null, null, null);
			this.forceCodec(chrome, 0, codec, false);
			connectTestappInstance(chrome, "ChromeUser");
			waitUntilTestappConnected(chrome, true, 1);

			final String instance = "#openvidu-instance-0";
			final WebElement video = testappVideoOf(chrome, androidVideo);
			Assertions.assertEquals(mimeType, this.getSubscriberVideoCodec(chrome, video),
					"Wrong codec received by Chrome from the Android app");
			waitUntilSubscriberFramesDecodedIncrease(chrome, video, ANDROID_MIN_VIDEO_FPS);

			// Fewer spatial layers at LOW: a frame at least twice as narrow as at HIGH
			this.selectSubscriberVideoQuality(chrome, instance, "LOW");
			final int lowWidth = waitUntilSubscriberFrameWidthSettles(chrome, video);
			this.selectSubscriberVideoQuality(chrome, instance, "HIGH");
			waitUntilSubscriberReceivesLayerIfSent(chrome, video, 2 * lowWidth, "upper spatial", "the Android app",
					androidAppLayer(android, null));
			waitUntilSubscriberFramesDecodedIncrease(chrome, video, ANDROID_MIN_VIDEO_FPS);

			// The app decodes Chrome's SVC video
			android.waitUntilStatus("Chrome's video to be received as " + mimeType,
					status -> mimeType.equals(
							stringOrNull(OpenViduAndroidAppUser.remoteTrack(status, "ChromeUser", "video"), "codec")),
					ANDROID_WAIT);
			waitUntilAndroidAppDecodes(android, "ChromeUser");
		});
	}

	/**
	 * The Android app receives the events of the LiveKit Android SDK: Room events,
	 * the participant events of the local participant and of a remote one (Chrome's
	 * testapp), and the track events of Chrome's camera. Each step triggers some of
	 * them, through the app, Chrome or the server API, and waits until every one
	 * has reached the app since the step began: 23 of the 32 Room events (and
	 * Reconnecting and Reconnected in androidAppReconnectionTest), 19 of the 23
	 * participant events and 2 of the 3 track events. Left out, as hard to trigger
	 * here: stream state changes (the server only sends them when it pauses a video
	 * for lack of bandwidth, and with pion only), the recording status (egress),
	 * data tracks, E2EE and transcriptions. And participant state changes but the
	 * local participant's own StateChanged: SDK 2.30.0 never emits the Room's
	 * ParticipantStateChanged of the local participant (the emitWhenConnected call
	 * is missing in Room#setupLocalParticipantEventHandling), and a remote
	 * participant reaches the app ACTIVE already, a state the SDK sets as it
	 * creates the participant, before anything listens to it, and that it does not
	 * change when the participant leaves.
	 *
	 * Chrome plays test.wav as its microphone: the beeps of its default fake
	 * microphone are too short to make it a speaker.
	 */
	@Test
	@DisplayName("Android app: SDK events")
	void androidAppEventsTest() throws Exception {
		log.info("Android app: SDK events");
		final String CHROME = "ChromeUser";
		OpenViduAndroidAppUser android = setupAndroidAppUser();
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chromeFakeAudio");

		withAndroidDiagnostics(android, () -> {
			// A token the server refuses
			JsonObject status = android.waitUntilStatus("its first status", s -> true, ANDROID_WAIT);
			AccessToken wrongToken = new AccessToken(LIVEKIT_API_KEY, "not-the-api-secret-of-the-openvidu-server");
			wrongToken.setIdentity(ANDROID);
			wrongToken.addGrants(new RoomJoin(true), new RoomName(ROOM));
			android.connect(livekitUrlForAndroidEmulator(), wrongToken.toJwt(), null, true);
			status = waitUntilEvents(android, "a token the server refuses", status, roomEvent("FailedToConnect"));
			Assertions.assertEquals("DISCONNECTED", OpenViduAndroidAppUser.state(status),
					"The Android app should not be connected after FailedToConnect");

			// The app joins, publishing its camera and its microphone, where its test tone
			// makes it speak
			connectAndroidApp(android, null, true);
			status = waitUntilEvents(android, "the app joins", status, roomEvent("Connected"),
					localEvent("LocalTrackPublished", 2), localEvent("StateChanged"), localEvent("SpeakingChanged"),
					roomEvent("ActiveSpeakersChanged"));

			// Chrome joins and publishes its camera and its microphone, which the app
			// subscribes to and shows, and subscribes to the app's
			status = android.getStatus();
			chrome.getDriver().findElement(By.id("add-user-btn")).click();
			connectTestappInstance(chrome, CHROME);
			waitUntilTestappConnected(chrome, true, 1);
			status = waitUntilEvents(android, "Chrome joins", status, roomEvent("ParticipantConnected"),
					roomEvent("TrackSubscribed", 2),
					remoteEvent(CHROME, "TrackSubscribed", 2), roomEvent("LocalTrackSubscribed", 2),
					localEvent("LocalTrackSubscribed", 2), remoteEvent(CHROME, "SpeakingChanged"),
					roomEvent("ConnectionQualityChanged"));
			// Adaptive stream reports the view of Chrome's camera (TrackEvents)
			status = android.waitUntilStatus("the view of Chrome's camera to be reported visible, with a size",
					s -> Boolean.TRUE.equals(cameraVisible(s, CHROME)) && cameraViewWidth(s, CHROME) > 0,
					ANDROID_WAIT);

			// The server API changes the Room's metadata, and the name, the metadata and
			// the attributes of Chrome and of the app
			serverCall(LK.updateRoomMetadata(ROOM, "Room metadata"));
			status = waitUntilEvents(android, "the Room's metadata changes", status, roomEvent("RoomMetadataChanged"));
			Assertions.assertEquals("Room metadata", status.get("roomMetadata").getAsString(),
					"Wrong Room metadata in the Android app");
			for (String identity : List.of(CHROME, ANDROID)) {
				boolean local = ANDROID.equals(identity);
				status = android.getStatus();
				serverCall(LK.updateParticipant(ROOM, identity, identity + " name", identity + " metadata", null,
						Map.of("e2e", identity)));
				status = waitUntilEvents(android, "the name, metadata and attributes of " + identity + " change",
						status, roomEvent("ParticipantNameChanged"), roomEvent("ParticipantMetadataChanged"),
						roomEvent("ParticipantAttributesChanged"),
						local ? localEvent("NameChanged") : remoteEvent(identity, "NameChanged"),
						local ? localEvent("MetadataChanged") : remoteEvent(identity, "MetadataChanged"),
						local ? localEvent("AttributesChanged") : remoteEvent(identity, "AttributesChanged"));
				JsonObject participant = local ? OpenViduAndroidAppUser.localParticipant(status)
						: OpenViduAndroidAppUser.remoteParticipant(status, identity);
				Assertions.assertEquals(identity + " name", stringOrNull(participant, "name"),
						"Wrong name of " + identity + " in the Android app");
				Assertions.assertEquals(identity + " metadata", stringOrNull(participant, "metadata"),
						"Wrong metadata of " + identity + " in the Android app");
				Assertions.assertEquals(identity, stringOrNull(participant.getAsJsonObject("attributes"), "e2e"),
						"Wrong attributes of " + identity + " in the Android app");
			}

			// Chrome mutes and unmutes its camera, and the app its own
			status = android.getStatus();
			testappRun(chrome, "return window['room_0'].localParticipant.setCameraEnabled(false);");
			status = waitUntilEvents(android, "Chrome mutes its camera", status, roomEvent("TrackMuted"),
					remoteEvent(CHROME, "TrackMuted"));
			testappRun(chrome, "return window['room_0'].localParticipant.setCameraEnabled(true);");
			status = waitUntilEvents(android, "Chrome unmutes its camera", status, roomEvent("TrackUnmuted"),
					remoteEvent(CHROME, "TrackUnmuted"));
			android.setSwitch("camera", false);
			status = waitUntilEvents(android, "the app mutes its camera", status, roomEvent("TrackMuted"),
					localEvent("TrackMuted"));
			android.setSwitch("camera", true);
			status = waitUntilEvents(android, "the app unmutes its camera", status, roomEvent("TrackUnmuted"),
					localEvent("TrackUnmuted"));

			// Chrome sends a data message
			status = android.getStatus();
			testappRun(chrome, "return window['room_0'].localParticipant.publishData("
					+ "new TextEncoder().encode('Hello from Chrome'), { reliable: true, topic: 'openvidu-e2e' });");
			status = waitUntilEvents(android, "Chrome sends data", status, roomEvent("DataReceived"),
					remoteEvent(CHROME, "DataReceived"));

			// The view of Chrome's camera grows, is hidden and is shown again (TrackEvents)
			final int smallWidth = cameraViewWidth(status, CHROME);
			android.setSwitch("large_videos", true);
			status = waitUntilEvents(android, "the video views grow", status,
					cameraEvent(CHROME, "VideoDimensionsChanged"));
			status = android.waitUntilStatus("the view of Chrome's camera to be reported larger than " + smallWidth,
					s -> cameraViewWidth(s, CHROME) > smallWidth, ANDROID_WAIT);
			android.setSwitch("show_videos", false);
			status = waitUntilEvents(android, "the video views are hidden", status,
					cameraEvent(CHROME, "VisibilityChanged"));
			status = android.waitUntilStatus("the view of Chrome's camera to be reported hidden",
					s -> Boolean.FALSE.equals(cameraVisible(s, CHROME)), ANDROID_WAIT);
			android.setSwitch("show_videos", true);
			status = waitUntilEvents(android, "the video views are shown", status,
					cameraEvent(CHROME, "VisibilityChanged"));
			status = android.waitUntilStatus("the view of Chrome's camera to be reported visible",
					s -> Boolean.TRUE.equals(cameraVisible(s, CHROME)), ANDROID_WAIT);

			// Chrome forbids subscribing to its tracks, and then allows it again
			testappRun(chrome, "window['room_0'].localParticipant.setTrackSubscriptionPermissions(false, []);");
			status = waitUntilEvents(android, "Chrome forbids its subscription", status,
					roomEvent("TrackSubscriptionPermissionChanged", 2),
					remoteEvent(CHROME, "TrackSubscriptionPermissionChanged", 2));
			testappRun(chrome, "window['room_0'].localParticipant.setTrackSubscriptionPermissions(true, []);");
			status = waitUntilEvents(android, "Chrome allows its subscription", status,
					roomEvent("TrackSubscriptionPermissionChanged", 2),
					remoteEvent(CHROME, "TrackSubscriptionPermissionChanged", 2), roomEvent("TrackSubscribed", 2),
					remoteEvent(CHROME, "TrackSubscribed", 2));
			waitUntilAndroidAppDecodes(android, CHROME);

			// Chrome publishes an H.264 video, without a backup codec, and unpublishes it.
			// The app cannot subscribe to it: it decodes in software on an emulator, and
			// WebRTC's software decoders have no H.264 (SE_CODEC_UNSUPPORTED)
			status = android.getStatus();
			testappRun(chrome, "const canvas = document.createElement('canvas');"
					+ "canvas.width = 320; canvas.height = 180;"
					+ "const context = canvas.getContext('2d');"
					+ "window.e2eCanvasTimer = setInterval(() => {"
					+ "  context.fillStyle = '#' + Math.floor(Math.random() * 0xffffff).toString(16).padStart(6, '0');"
					+ "  context.fillRect(0, 0, 320, 180); }, 100);"
					+ "return window['room_0'].localParticipant.publishTrack(canvas.captureStream(10).getVideoTracks()[0],"
					+ "  { name: 'e2e-h264', source: 'screen_share', videoCodec: 'h264', simulcast: false,"
					+ "    backupCodec: false }).then(publication => { window.e2eH264 = publication; });");
			status = waitUntilEvents(android, "Chrome publishes an H.264 video", status, roomEvent("TrackPublished"),
					remoteEvent(CHROME, "TrackPublished"), roomEvent("TrackSubscriptionFailed"),
					remoteEvent(CHROME, "TrackSubscriptionFailed"));
			testappRun(chrome, "clearInterval(window.e2eCanvasTimer);"
					+ "return window['room_0'].localParticipant.unpublishTrack(window.e2eH264.track);");
			status = waitUntilEvents(android, "Chrome unpublishes its H.264 video", status,
					roomEvent("TrackUnpublished"), remoteEvent(CHROME, "TrackUnpublished"));

			// The server takes the app's permission to publish: its tracks are unpublished,
			// and publishing its camera again fails
			serverCall(LK.updateParticipant(ROOM, ANDROID, null, null, ParticipantPermission.newBuilder()
					.setCanSubscribe(true).setCanPublish(false).setCanPublishData(true).build(), null));
			status = waitUntilEvents(android, "the app loses its permission to publish", status,
					roomEvent("ParticipantPermissionsChanged"), localEvent("ParticipantPermissionsChanged"),
					localEvent("LocalTrackUnpublished", 2));
			Assertions.assertFalse(
					OpenViduAndroidAppUser.localParticipant(status).get("canPublish").getAsBoolean(),
					"The Android app should not be allowed to publish");
			android.setSwitch("camera", false);
			android.setSwitch("camera", true);
			status = waitUntilEvents(android, "the app publishes its camera without permission", status,
					roomEvent("TrackPublicationFailed"), localEvent("LocalTrackPublicationFailed"));

			// Chrome leaves, and then the app
			testappRun(chrome, "return window['room_0'].disconnect();");
			status = waitUntilEvents(android, "Chrome leaves", status, roomEvent("ParticipantDisconnected"),
					roomEvent("TrackUnsubscribed", 2), remoteEvent(CHROME, "TrackUnsubscribed", 2),
					roomEvent("TrackUnpublished", 2), remoteEvent(CHROME, "TrackUnpublished", 2));
			android.disconnect();
			status = waitUntilEvents(android, "the app leaves", status, roomEvent("Disconnected"));
			Assertions.assertEquals("DISCONNECTED", OpenViduAndroidAppUser.state(status),
					"The Android app should be disconnected");
		});
	}

	/**
	 * openvidu-testapp in a browser of the emulator, Chrome or Firefox for Android,
	 * and in Chrome on the desktop, in a Room, with the testapp's defaults: each
	 * publishes its camera and its microphone (the fake devices of the browser)
	 * and plays the video and the audio of the other, and the server has both, with
	 * their two tracks. Then the Android browser leaves, and Chrome and the server
	 * see it go. A check that Chrome and Firefox for Android still join, publish
	 * and subscribe, not of the quality of their media: the emulator encodes and
	 * decodes video in software, at a few frames per second.
	 */
	@ParameterizedTest(name = "Android browser: {0}")
	@ValueSource(strings = { "Chrome", "Firefox" })
	@DisplayName("Android browsers: video and audio in both directions")
	void androidBrowserTest(String browser) throws Exception {
		log.info("Android browser: {}", browser);
		final String identity = "Android" + browser + "User";
		// The slow part goes first, before the Room exists: booting the emulator and
		// installing the browser take minutes
		OpenViduTestappUser android = setupBrowserAndConnectToOpenViduTestapp("android" + browser);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		final String who = "Android " + browser;
		withAndroidBrowserDiagnostics(who, android, () -> {
			assertPageRunsInAndroid(android, browser);
			joinTestapp(android, identity, true);
			joinTestapp(chrome, "ChromeUser", true);
			waitUntilTestappConnected(chrome, true, 1);
			waitUntilTestappConnected(android, true, 1);

			// The server has both, each with its camera and its microphone
			List<ParticipantInfo> participants = LK.listParticipants(ROOM).execute().body();
			Assertions.assertNotNull(participants, "Could not list the participants of Room " + ROOM);
			Assertions.assertEquals(List.of(identity, "ChromeUser"),
					participants.stream().map(ParticipantInfo::getIdentity).sorted().toList(),
					"Wrong participants in Room " + ROOM);
			for (ParticipantInfo participant : participants) {
				Assertions.assertEquals(List.of(TrackSource.CAMERA, TrackSource.MICROPHONE),
						participant.getTracksList().stream().map(TrackInfo::getSource).sorted().toList(),
						"Wrong tracks of " + participant.getIdentity());
			}

			// Each plays the video (VP8, livekit-client's default) and the audio of the
			// other
			waitUntilSubscriberDecodes(chrome, 0, "video/VP8", 0, ANDROID_MIN_VIDEO_FPS);
			waitUntilRemoteAudioIsAudible(chrome, identity);
			waitUntilRemoteVideoIsDecoded(android, who, "ChromeUser", null, "video/VP8");
			waitUntilRemoteAudioIsAudible(android, "ChromeUser");

			// The Android browser leaves
			android.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .disconnect-btn")).click();
			android.getEventManager().waitUntilEventReaches("disconnected", "RoomEvent", 1);
			chrome.getEventManager().waitUntilEventReaches("participantDisconnected", "RoomEvent", 1);
			waitUntilParticipantIdentities(List.of("ChromeUser"), "after " + identity + " left");
		});
	}

	/**
	 * The video codecs of Chrome and Firefox for Android. openvidu-testapp in the
	 * Android browser and in Chrome on the desktop join a Room without publishing,
	 * and each in turn publishes a video track with one codec, which the other
	 * decodes with that codec: no backup codec, no simulcast, and livekit-client's
	 * default for VP9 and AV1 (SVC, L3T3_KEY). Chrome for Android sends and
	 * receives VP8, H.264, VP9 and AV1. Firefox for Android sends VP8 only:
	 * livekit-client publishes VP9 and AV1 as VP8 in Firefox, and the server's
	 * client configuration turns H.264 off for publishers in Firefox for Android.
	 * It receives VP8, H.264 and VP9: the server turns AV1 off for Firefox.
	 */
	@ParameterizedTest(name = "Android browser: {0} video codecs")
	@ValueSource(strings = { "Chrome", "Firefox" })
	@DisplayName("Android browsers: video codecs")
	void androidBrowserCodecsTest(String browser) throws Exception {
		log.info("Android browser: {} video codecs", browser);
		final String identity = "Android" + browser + "User";
		final boolean firefox = "Firefox".equals(browser);
		final List<String> sent = firefox ? List.of("vp8") : List.of("vp8", "h264", "vp9", "av1");
		final List<String> received = firefox ? List.of("vp8", "h264", "vp9") : List.of("vp8", "h264", "vp9", "av1");
		OpenViduTestappUser android = setupBrowserAndConnectToOpenViduTestapp("android" + browser);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		final String who = "Android " + browser;
		withAndroidBrowserDiagnostics(who, android, () -> {
			assertPageRunsInAndroid(android, browser);
			joinTestapp(android, identity, false);
			joinTestapp(chrome, "ChromeUser", false);
			waitUntilRemoteParticipants(android, 1);
			waitUntilRemoteParticipants(chrome, 1);

			for (String codec : sent) {
				final String mimeType = "video/" + codec.toUpperCase();
				final String name = "android-" + codec;
				publishVideoTrack(android, name, codec, 640, 360, null);
				Assertions.assertEquals(mimeType, serverTrack(identity, name).getMimeType(),
						"Wrong codec of the track " + name + " of " + identity);
				waitUntilRemoteVideoIsDecoded(chrome, "Chrome", identity, name, mimeType);
				unpublishVideoTrack(android, identity, name);
			}
			for (String codec : received) {
				final String mimeType = "video/" + codec.toUpperCase();
				final String name = "chrome-" + codec;
				publishVideoTrack(chrome, name, codec, 640, 360, null);
				Assertions.assertEquals(mimeType, serverTrack("ChromeUser", name).getMimeType(),
						"Wrong codec of the track " + name + " of ChromeUser");
				waitUntilRemoteVideoIsDecoded(android, who, "ChromeUser", name, mimeType);
				unpublishVideoTrack(chrome, "ChromeUser", name);
			}
		});
	}

	/**
	 * Data between Chrome or Firefox for Android and Chrome on the desktop, both in
	 * a Room with openvidu-testapp, publishing their camera and microphone: a
	 * reliable and a lossy data message each way, through the PeerConnection that
	 * carries their media, and a data track each way (published, its frames
	 * received, unpublished).
	 */
	@ParameterizedTest(name = "Android browser: {0} data")
	@ValueSource(strings = { "Chrome", "Firefox" })
	@DisplayName("Android browsers: data messages and data tracks")
	void androidBrowserDataTest(String browser) throws Exception {
		log.info("Android browser: {} data", browser);
		final String identity = "Android" + browser + "User";
		OpenViduTestappUser android = setupBrowserAndConnectToOpenViduTestapp("android" + browser);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		final String who = "Android " + browser;
		withAndroidBrowserDiagnostics(who, android, () -> {
			assertPageRunsInAndroid(android, browser);
			final List<String> androidReceived = Collections.synchronizedList(new ArrayList<>());
			final List<String> chromeReceived = Collections.synchronizedList(new ArrayList<>());
			android.getEventManager().on("dataReceived", "RoomEvent",
					event -> androidReceived.add(event.get("eventDescription").getAsString()));
			chrome.getEventManager().on("dataReceived", "RoomEvent",
					event -> chromeReceived.add(event.get("eventDescription").getAsString()));
			joinTestapp(android, identity, true);
			joinTestapp(chrome, "ChromeUser", true);
			waitUntilTestappConnected(chrome, true, 1);
			waitUntilTestappConnected(android, true, 1);

			// Data messages, the testapp's own: a reliable and a lossy one each way
			for (boolean reliable : List.of(true, false)) {
				sendDataMessageUntilReceived(android, identity, reliable, chromeReceived, "Chrome");
				sendDataMessageUntilReceived(chrome, "ChromeUser", reliable, androidReceived, who);
			}

			// A data track each way
			sendThroughDataTrack(android, identity, chrome, "Chrome");
			sendThroughDataTrack(chrome, "ChromeUser", android, who);
		});
	}

	/**
	 * Chrome or Firefox for Android publishes its camera with openvidu-testapp's
	 * defaults (VP8 with three simulcast layers and dynacast), captured at 720p,
	 * and a Chrome testapp without adaptive stream subscribes to it at a chosen
	 * maximum quality. Chrome receives the smaller or the larger layer, and the
	 * Android browser's encoder follows with dynacast: it sends only the layers
	 * someone receives. 720p rather than the testapp's 1080p: the top layer of a
	 * 1080p camera needs an estimate of 1.8 Mbps or more from Firefox for Android
	 * (1.2 Mbps for the layer, 0.6 Mbps for the two below it), which the emulator's
	 * network now and then denies it for tens of seconds; that of a 720p camera
	 * needs about 1.2 Mbps in all. Even so, the test checks a layer only if the
	 * browser sends it (see waitUntilSubscriberReceivesLayerIfSent).
	 */
	@ParameterizedTest(name = "Android browser: {0} simulcast and dynacast")
	@ValueSource(strings = { "Chrome", "Firefox" })
	@DisplayName("Android browsers: simulcast and dynacast")
	void androidBrowserSimulcastDynacastTest(String browser) throws Exception {
		log.info("Android browser: {} simulcast and dynacast", browser);
		final String identity = "Android" + browser + "User";
		OpenViduTestappUser android = setupBrowserAndConnectToOpenViduTestapp("android" + browser);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		final String who = "Android " + browser;
		withAndroidBrowserDiagnostics(who, android, () -> {
			assertPageRunsInAndroid(android, browser);
			joinTestapp(android, identity, 1280, 720);
			TrackInfo androidVideo = serverTrack(identity, TrackSource.CAMERA);
			Assertions.assertEquals("video/VP8", androidVideo.getMimeType(), "Wrong codec of " + who);
			Assertions.assertEquals(3, videoLayers(androidVideo),
					who + " should publish 3 simulcast layers: " + androidVideo);
			final PublisherLayerReader middleLayer = androidBrowserLayer(android, "h", null);
			final PublisherLayerReader topLayer = androidBrowserLayer(android, "f", null);

			this.addSubscriber(chrome, false);
			connectTestappInstance(chrome, "ChromeUser");
			waitUntilTestappConnected(chrome, false, 1);
			final String instance = "#openvidu-instance-0";
			final WebElement video = testappVideoOf(chrome, androidVideo);
			waitUntilSubscriberFramesDecodedIncrease(chrome, video, ANDROID_MIN_VIDEO_FPS);

			// LOW: the lowest layer only
			this.selectSubscriberVideoQuality(chrome, instance, "LOW");
			waitUntilAndroidBrowserSendsLayers(android, who, List.of("q"));
			final int lowWidth = waitUntilSubscriberFrameWidthSettles(chrome, video);

			// MEDIUM: the two lower layers
			this.selectSubscriberVideoQuality(chrome, instance, "MEDIUM");
			waitUntilAndroidBrowserSendsLayers(android, who, List.of("h", "q"));
			waitUntilSubscriberReceivesLayerIfSent(chrome, video, (int) (1.5 * lowWidth), "h", who, middleLayer);

			// HIGH: every layer, and Chrome receives the top one: the camera captures
			// 720p, which is four times as wide as the lowest layer and twice as wide as
			// the middle one
			this.selectSubscriberVideoQuality(chrome, instance, "HIGH");
			waitUntilAndroidBrowserSendsLayers(android, who, List.of("f", "h", "q"));
			waitUntilSubscriberReceivesLayerIfSent(chrome, video, 3 * lowWidth, "f", who, topLayer);
			waitUntilSubscriberFramesDecodedIncrease(chrome, video, ANDROID_MIN_VIDEO_FPS);
		});
	}

	/**
	 * Chrome or Firefox for Android receives the 1080p simulcast video of a Chrome
	 * testapp with adaptive stream, on in openvidu-testapp by default: the server
	 * sends the layer that fits the size of the video element (a low one in the
	 * testapp's small element, the top one in a large element) and nothing while
	 * the element is hidden. Chrome's encoder follows with dynacast: it pauses the
	 * layers that the Android browser does not receive. livekit-client counts two
	 * device pixels per CSS pixel on a phone.
	 */
	@ParameterizedTest(name = "Android browser: {0} adaptive stream")
	@ValueSource(strings = { "Chrome", "Firefox" })
	@DisplayName("Android browsers: adaptive stream")
	void androidBrowserAdaptiveStreamTest(String browser) throws Exception {
		log.info("Android browser: {} adaptive stream", browser);
		final String identity = "Android" + browser + "User";
		OpenViduTestappUser android = setupBrowserAndConnectToOpenViduTestapp("android" + browser);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		final String who = "Android " + browser;
		withAndroidBrowserDiagnostics(who, android, () -> {
			assertPageRunsInAndroid(android, browser);
			joinTestapp(android, identity, false);
			joinTestapp(chrome, "ChromeUser", true);
			final WebElement chromeVideo = chrome.getDriver()
					.findElement(By.cssSelector("#openvidu-instance-0 video.local"));

			// The testapp's video element, 120 CSS pixels wide: a low layer, so Chrome
			// pauses its top one
			waitUntilRemoteVideoIsDecoded(android, who, "ChromeUser", null, "video/VP8");
			final int smallWidth = waitUntilRemoteVideoWidthSettles(android, who, "ChromeUser");
			waitUntilPublisherLayerActive(chrome, chromeVideo, "f", false);

			// An element 960 CSS pixels wide: the top layer, which Chrome sends again (at
			// least three times as wide as the lower layer: 1080p is three times as wide
			// as the middle layer and six times as wide as the lowest one)
			styleRemoteVideo(android, "ChromeUser", "960px", "");
			waitUntilPublisherLayerActive(chrome, chromeVideo, "f", true);
			waitUntilRemoteVideoWidthAtLeast(android, who, "ChromeUser", 3 * smallWidth);

			// The element hidden: no video at all, and Chrome pauses every layer
			styleRemoteVideo(android, "ChromeUser", "960px", "none");
			waitUntilRemoteVideoStops(android, who, "ChromeUser");
			waitUntilPublisherLayerActive(chrome, chromeVideo, "q", false);

			// The element back: Chrome sends its top layer again, and the Android browser
			// decodes it
			styleRemoteVideo(android, "ChromeUser", "960px", "");
			waitUntilPublisherLayerActive(chrome, chromeVideo, "f", true);
			waitUntilRemoteVideoWidthAtLeast(android, who, "ChromeUser", 3 * smallWidth);
		});
	}

	/**
	 * SVC (three spatial and three temporal layers, L3T3_KEY) with Chrome for
	 * Android. A Chrome testapp publishes its camera with the codec, and Chrome for
	 * Android receives it with adaptive stream: fewer spatial layers in the
	 * testapp's small video element than in a large one. Chrome for Android
	 * publishes a camera track with the codec too, which Chrome, without adaptive
	 * stream, receives with fewer spatial layers at a lower maximum quality.
	 *
	 * Not with Firefox for Android, which publishes VP8 only and does not receive
	 * AV1 (see androidBrowserCodecsTest), and whose VP9 decoder shows only the
	 * lowest spatial layer: Firefox for Android decodes VP9 with Android's own
	 * decoder (MediaCodec; c2.goldfish.vp9.decoder in the emulator), which in the
	 * emulator kept giving 480x270 frames from Chrome's 1080p video while the
	 * server forwarded every spatial layer to it, with both RTC engines. Desktop
	 * Firefox switches between 480x270 and 1920x1080 in the same Room. androidBrowserCodecsTest checks that
	 * Firefox for Android does decode a VP9 SVC video.
	 */
	@ParameterizedTest(name = "Android browser: Chrome SVC {0}")
	@ValueSource(strings = { "vp9", "av1" })
	@DisplayName("Android browsers: SVC")
	void androidBrowserSvcTest(String codec) throws Exception {
		log.info("Android browser: Chrome SVC {}", codec);
		final String browser = "Chrome";
		final String identity = "Android" + browser + "User";
		final String mimeType = "video/" + codec.toUpperCase();
		OpenViduTestappUser android = setupBrowserAndConnectToOpenViduTestapp("android" + browser);
		OpenViduTestappUser chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");

		final String who = "Android " + browser;
		withAndroidBrowserDiagnostics(who, android, () -> {
			assertPageRunsInAndroid(android, browser);
			joinTestapp(android, identity, false);
			// Chrome publishes its camera at 1080p with the codec (L3T3_KEY,
			// livekit-client's default for it), and subscribes without adaptive stream.
			// At 1080p Chrome encodes the three spatial layers. At the testapp's default
			// 640x480 subscribers only ever got 320x240 and 640x480 frames, the middle
			// layer's size at MEDIUM: Chrome encodes two spatial layers there (its lowest
			// would be 160x120), while the server counts the three that L3T3 announces
			this.addPublisher(chrome, true, true, true, false, true, true, 1920, 1080, null);
			this.forceCodec(chrome, 0, codec, false);
			connectTestappInstance(chrome, "ChromeUser");
			chrome.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
			chrome.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
			Assertions.assertEquals(mimeType, serverTrack("ChromeUser", TrackSource.CAMERA).getMimeType(),
					"Wrong codec of ChromeUser");

			// The Android browser receives it: fewer spatial layers in the small element,
			// a frame at least twice as narrow as in an element 960 CSS pixels wide
			waitUntilRemoteVideoIsDecoded(android, who, "ChromeUser", null, mimeType);
			final int smallWidth = waitUntilRemoteVideoWidthSettles(android, who, "ChromeUser");
			styleRemoteVideo(android, "ChromeUser", "960px", "");
			waitUntilRemoteVideoWidthAtLeast(android, who, "ChromeUser", 2 * smallWidth);

			// Chrome for Android publishes a 720p camera track with the codec
			final String name = "android-svc";
			publishVideoTrack(android, name, codec, 1280, 720, "L3T3_KEY");
			TrackInfo androidVideo = serverTrack(identity, name);
			Assertions.assertEquals(mimeType, androidVideo.getMimeType(), "Wrong codec of " + who);
			waitUntilTestapp(android, who + " to encode " + name + " with L3T3_KEY",
					"const publication = Array.from(window['room_0'].localParticipant.videoTrackPublications.values())"
							+ "  .find(p => p.trackName === arguments[0]);"
							+ "const sender = publication && publication.track && publication.track.sender;"
							+ "return sender ? sender.getParameters().encodings[0].scalabilityMode : null;",
					"L3T3_KEY"::equals, name);

			// Fewer spatial layers at LOW: a frame at least twice as narrow as at HIGH
			final String instance = "#openvidu-instance-0";
			chrome.getWaiter().until(ExpectedConditions
					.presenceOfElementLocated(By.cssSelector("video.remote[id*='--" + androidVideo.getSid() + "']")));
			final WebElement video = testappVideoOf(chrome, androidVideo);
			Assertions.assertEquals(mimeType, this.getSubscriberVideoCodec(chrome, video),
					"Wrong codec received by Chrome from " + who);
			waitUntilSubscriberFramesDecodedIncrease(chrome, video, ANDROID_MIN_VIDEO_FPS);
			this.selectSubscriberVideoQuality(chrome, instance, "LOW");
			final int lowWidth = waitUntilSubscriberFrameWidthSettles(chrome, video);
			this.selectSubscriberVideoQuality(chrome, instance, "HIGH");
			waitUntilSubscriberReceivesLayerIfSent(chrome, video, 2 * lowWidth, "upper spatial", who,
					androidBrowserLayer(android, null, name));
			waitUntilSubscriberFramesDecodedIncrease(chrome, video, ANDROID_MIN_VIDEO_FPS);
		});
	}

	// Android browser helpers

	/** Checks that the page runs in the given browser of Android */
	private void assertPageRunsInAndroid(OpenViduTestappUser android, String browser) {
		final String userAgent = (String) ((JavascriptExecutor) android.getDriver())
				.executeScript("return navigator.userAgent;");
		log.info("User agent of the Android browser: {}", userAgent);
		Assertions.assertTrue(userAgent.contains("Android") && userAgent.contains(browser + "/"),
				"The page does not run in " + browser + " for Android: " + userAgent);
	}

	/**
	 * Adds a testapp instance (index 0) and connects it to the Room with the given
	 * identity, publishing its camera and its microphone (the testapp's default)
	 * or nothing, and waits until it is connected and has published
	 */
	private void joinTestapp(OpenViduTestappUser user, String identity, boolean publishes) throws Exception {
		joinTestapp(user, identity, publishes, 0, 0);
	}

	/**
	 * Like {@link #joinTestapp(OpenViduTestappUser, String, boolean)}, publishing
	 * the camera captured at this size instead of the testapp's 1920x1080, and
	 * checking that the camera track has that size
	 */
	private void joinTestapp(OpenViduTestappUser user, String identity, int captureWidth, int captureHeight)
			throws Exception {
		joinTestapp(user, identity, true, captureWidth, captureHeight);
	}

	private void joinTestapp(OpenViduTestappUser user, String identity, boolean publishes, int captureWidth,
			int captureHeight) throws Exception {
		user.getDriver().findElement(By.id("add-user-btn")).click();
		final String publisherCheckbox = "#openvidu-instance-0 .publisher-checkbox input";
		user.getWaiter().until(ExpectedConditions.presenceOfElementLocated(By.cssSelector(publisherCheckbox)));
		if (!publishes) {
			// The checkbox's own input, through JavaScript: the same in every browser,
			// whatever covers it on a phone's small screen
			((JavascriptExecutor) user.getDriver()).executeScript("document.querySelector(arguments[0]).click();",
					publisherCheckbox);
			waitUntilTestapp(user, "the testapp instance to be set not to publish",
					"return document.querySelector(arguments[0]).checked;", Boolean.FALSE::equals, publisherCheckbox);
		}
		if (captureWidth > 0) {
			setTestappCameraCapture(user, captureWidth, captureHeight);
		}
		connectTestappInstance(user, identity);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		if (publishes) {
			user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
		}
		if (captureWidth > 0) {
			final String size = captureWidth + "x" + captureHeight;
			waitUntilTestapp(user, "the camera to be captured at " + size,
					"const publication = Array.from(window['room_0'].localParticipant.videoTrackPublications.values())"
							+ "  .find(p => p.source === 'camera');"
							+ "const settings = publication && publication.track"
							+ "  && publication.track.mediaStreamTrack.getSettings();"
							+ "return settings ? settings.width + 'x' + settings.height : null;",
					size::equals);
		}
	}

	/**
	 * Sets the size at which testapp instance 0 captures its camera, in its options
	 * dialog, driven from JavaScript because it does not fit a phone's screen: the
	 * dialog opens with the testapp's custom capture options (1920x1080), whose
	 * width and height Angular takes from the input events of their fields
	 */
	private static void setTestappCameraCapture(OpenViduTestappUser user, int width, int height) {
		testappRun(user, """
				const until = (selector, present = true) => new Promise((resolve, reject) => {
					const deadline = Date.now() + 10000;
					const poll = () => {
						const element = document.querySelector(selector);
						if (!!element === present) {
							resolve(element);
						} else if (Date.now() > deadline) {
							reject(new Error((present ? 'no ' : 'still a ') + selector));
						} else {
							setTimeout(poll, 100);
						}
					};
					poll();
				});
				const setNumber = async (selector, value) => {
					const input = await until(selector);
					input.value = String(value);
					input.dispatchEvent(new Event('input', { bubbles: true }));
				};
				const [width, height] = [arguments[0], arguments[1]];
				return (async () => {
					(await until('#room-options-btn-0')).click();
					await setNumber('#resolution-video-capture-options-width', width);
					await setNumber('#resolution-video-capture-options-height', height);
					(await until('#close-dialog-btn')).click();
					await until('#close-dialog-btn', false);
				})();
				""", width, height);
	}

	/** Waits until testapp instance 0 has this many remote participants */
	private void waitUntilRemoteParticipants(OpenViduTestappUser user, int count) throws InterruptedException {
		waitUntilTestapp(user, count + " remote participants",
				"return window['room_0'] ? window['room_0'].remoteParticipants.size : -1;",
				value -> value instanceof Number number && number.intValue() == count);
	}

	/**
	 * Testapp instance 0 publishes a new video track from the camera, captured at
	 * the given size, with the given codec, no backup codec and no simulcast, and
	 * with the given scalability mode if not null (livekit-client's default for an
	 * SVC codec otherwise)
	 */
	private static void publishVideoTrack(OpenViduTestappUser user, String name, String codec, int width,
			int height, String scalabilityMode) {
		testappRun(user, "const [name, codec, width, height, scalabilityMode] = arguments;"
				+ "const options = { name, videoCodec: codec, backupCodec: false, simulcast: false };"
				+ "if (scalabilityMode) { options.scalabilityMode = scalabilityMode; }"
				+ "return navigator.mediaDevices.getUserMedia({ video: { width, height } })"
				+ "  .then(stream => window['room_0'].localParticipant.publishTrack(stream.getVideoTracks()[0], options));",
				name, codec, width, height, scalabilityMode);
	}

	/**
	 * Testapp instance 0 unpublishes its video track of that name, and stops it,
	 * and the server sees it go
	 */
	private void unpublishVideoTrack(OpenViduTestappUser user, String identity, String name) throws Exception {
		testappRun(user, "const participant = window['room_0'].localParticipant;"
				+ "const publication = Array.from(participant.videoTrackPublications.values())"
				+ "  .find(p => p.trackName === arguments[0]);"
				+ "return participant.unpublishTrack(publication.track, true);", name);
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		while (serverTracks(identity).stream().anyMatch(track -> name.equals(track.getName()))) {
			Assertions.assertTrue(System.currentTimeMillis() < deadline,
					"The server still has the track " + name + " of " + identity + " after it was unpublished");
			Thread.sleep(250);
		}
	}

	/**
	 * Sends a data message with the testapp's own button (instance 0), reliable or
	 * lossy, until the other testapp receives it. A reliable message is sent once;
	 * a lossy one, which can be lost on the way, every 2 seconds until it arrives
	 */
	private void sendDataMessageUntilReceived(OpenViduTestappUser sender, String senderIdentity, boolean reliable,
			List<String> received, String receiverWho) throws InterruptedException {
		final String kind = reliable ? "RELIABLE" : "LOSSY";
		final String expected = "Message from " + senderIdentity + " to all room (kind: " + kind + ")";
		final String button = reliable ? ".message-reliable-btn" : ".message-lossy-btn";
		final long start = System.currentTimeMillis();
		final long deadline = start + ANDROID_WAIT.toMillis();
		long nextSend = 0;
		int sent = 0;
		while (!received.contains(expected)) {
			Assertions.assertTrue(System.currentTimeMillis() < deadline, receiverWho + ": timeout waiting for the "
					+ kind + " data message of " + senderIdentity + ". Received: " + received);
			if (System.currentTimeMillis() >= nextSend) {
				clickInTestapp(sender, button);
				sent++;
				nextSend = reliable ? Long.MAX_VALUE : System.currentTimeMillis() + 2000;
			}
			Thread.sleep(100);
		}
		log.info("{} receives the {} data message of {} (sent {} times, after {})", receiverWho, kind,
				senderIdentity, sent, secondsSince(start));
	}

	/**
	 * The publisher (testapp instance 0) publishes a data track and pushes a frame
	 * every half second through it until the subscriber has received three, each
	 * with the publisher's payload, and then unpublishes it, and the subscriber sees
	 * it go. A frame pushed before the subscriber has subscribed to the track is
	 * lost, as data tracks do
	 */
	private void sendThroughDataTrack(OpenViduTestappUser publisher, String publisherIdentity,
			OpenViduTestappUser subscriber, String subscriberWho) throws Exception {
		clickInTestapp(publisher, ".add-data-track-btn");
		publisher.getEventManager().waitUntilEventReaches("localDataTrackPublished", "RoomEvent", 1);
		subscriber.getEventManager().waitUntilEventReaches("dataTrackPublished", "RoomEvent", 1);

		final String received = "const count = document.querySelector('#openvidu-instance-0 .data-track-frame-count');"
				+ "const payload = document.querySelector('#openvidu-instance-0 .data-track-last-payload');"
				+ "return count ? [parseInt(count.textContent), payload.textContent.trim()] : [0, ''];";
		final JavascriptExecutor js = (JavascriptExecutor) subscriber.getDriver();
		final long start = System.currentTimeMillis();
		final long deadline = start + ANDROID_WAIT.toMillis();
		List<?> last = List.of(0L, "");
		int sent = 0;
		while (((Number) last.get(0)).intValue() < 3) {
			Assertions.assertTrue(System.currentTimeMillis() < deadline, subscriberWho
					+ ": timeout waiting for 3 frames of the data track of " + publisherIdentity + ". Last: " + last);
			clickInTestapp(publisher, ".send-data-frame-btn");
			sent++;
			Thread.sleep(500);
			last = (List<?>) js.executeScript(received);
		}
		Assertions.assertEquals("DataTrackFrame from " + publisherIdentity, last.get(1),
				subscriberWho + " received a wrong payload through the data track of " + publisherIdentity);
		log.info("{} receives frames through the data track of {} ({} sent, after {}): {}", subscriberWho,
				publisherIdentity, sent, secondsSince(start), last);

		clickInTestapp(publisher, ".unpublish-data-track-btn");
		publisher.getEventManager().waitUntilEventReaches("localDataTrackUnpublished", "RoomEvent", 1);
		subscriber.getEventManager().waitUntilEventReaches("dataTrackUnpublished", "RoomEvent", 1);
	}

	/**
	 * Clicks the element of testapp instance 0 through JavaScript, once it is
	 * there: a WebDriver click on a phone's small screen can land on another
	 * element covering it
	 */
	private void clickInTestapp(OpenViduTestappUser user, String selector) {
		final String cssSelector = "#openvidu-instance-0 " + selector;
		user.getWaiter().until(ExpectedConditions.presenceOfElementLocated(By.cssSelector(cssSelector)));
		((JavascriptExecutor) user.getDriver()).executeScript("document.querySelector(arguments[0]).click();",
				cssSelector);
	}

	/**
	 * Waits until the camera of testapp instance 0 sends only the given simulcast
	 * layers: its encodings that dynacast leaves active (livekit-client pauses a
	 * layer nobody receives, in Firefox lowering its resolution, bitrate and frame
	 * rate as well)
	 */
	private void waitUntilAndroidBrowserSendsLayers(OpenViduTestappUser android, String who, List<String> rids)
			throws InterruptedException {
		final String expected = rids.stream().sorted().collect(Collectors.joining(","));
		final long start = System.currentTimeMillis();
		waitUntilTestapp(android, who + " to send only the simulcast layers " + rids + " (dynacast)",
				"const publication = Array.from(window['room_0'].localParticipant.videoTrackPublications.values())"
						+ "  .find(p => p.source === 'camera');"
						+ "const sender = publication && publication.track && publication.track.sender;"
						+ "return sender ? sender.getParameters().encodings.filter(e => e.active !== false)"
						+ "  .map(e => e.rid).sort().join(',') : null;",
				expected::equals);
		log.info("{} has only the simulcast layers {} enabled (after {})", who, rids, secondsSince(start));
	}

	/**
	 * Sets the width and the display of the video element where testapp instance 0
	 * plays the camera of the remote participant
	 */
	private static void styleRemoteVideo(OpenViduTestappUser user, String identity, String width, String display) {
		testappRun(user, "const participant = window['room_0'].remoteParticipants.get(arguments[0]);"
				+ "const publication = Array.from(participant.videoTrackPublications.values())"
				+ "  .find(p => p.source === 'camera');"
				+ "publication.track.attachedElements.forEach(e => {"
				+ "  e.style.width = arguments[1]; e.style.display = arguments[2]; });", identity, width, display);
	}

	/**
	 * Runs the body of a test with an Android browser, and if it fails saves a
	 * screenshot of the page in the browser (see {@link #ANDROID_SCREENSHOTS_DIR}),
	 * logs the emulator's logcat and output, and has the next test boot a new
	 * emulator, before failing. A failure after the emulator lost its network says
	 * so, in its message and in the results table: the tests of the Android
	 * browsers do not wait that out, as the app tests do, because a wait started
	 * again halfway through a test could leave its later steps on stale state, and
	 * because a real failure that happened at the same time would pass. In CI run
	 * 48977128933 the emulator's Wi-Fi went down (beacon loss) 3 s after Chrome for
	 * Android published its camera, on a runner where the emulator took 268 s to
	 * boot, and the server never had the camera
	 */
	private void withAndroidBrowserDiagnostics(String who, OpenViduTestappUser android, AndroidTestBody body)
			throws Exception {
		try {
			body.run();
		} catch (Exception | AssertionError e) {
			// No test of an Android browser changes the emulator's network, so any change
			// since the test started is an outage. It logs how the Wi-Fi went down
			final String outage = androidNetworkOutage();
			try {
				Files.createDirectories(ANDROID_SCREENSHOTS_DIR);
				Path screenshot = ANDROID_SCREENSHOTS_DIR
						.resolve(who.replace(' ', '-') + "-" + System.currentTimeMillis() + ".png");
				Files.write(screenshot, ((TakesScreenshot) android.getDriver()).getScreenshotAs(OutputType.BYTES));
				log.error("The Android browser test failed. Screenshot of the page: {}", screenshot);
			} catch (Exception screenshotError) {
				log.error("The Android browser test failed. No screenshot of the page: {}",
						screenshotError.getMessage());
			}
			try {
				log.error("PeerConnections of the Android browser's testapp:\n{}",
						((JavascriptExecutor) android.getDriver()).executeAsyncScript(PEER_CONNECTIONS_SCRIPT));
			} catch (Exception scriptError) {
				log.error("No PeerConnections of the Android browser's testapp: {}", scriptError.getMessage());
			}
			log.error("Android diagnostics:\n{}", androidDiagnostics());
			discardAndroidEmulator();
			if (outage != null) {
				AndroidResults.failedAfterNetworkOutage(outage);
				// A TimeoutException of a wait has no message: its class says what happened
				throw new AssertionError("Failed after the Android emulator lost its network during the test ("
						+ outage + "): " + (e.getMessage() != null ? e.getMessage() : e.toString()), e);
			}
			throw e;
		}
	}

	/**
	 * The receiving end of a video of a remote participant in testapp instance 0,
	 * read from the WebRTC stats of the track's receiver, as
	 * {@link #waitUntilRemoteAudioIsAudible} does, and not from the testapp's info
	 * dialog, which the small screen of a phone hides or covers: the codec and the
	 * framesDecoded, packetsReceived, frameWidth and frameHeight of its inbound-rtp
	 * stats, as JSON, or why there are none. The video track named arguments[1],
	 * or the camera if that is null. The video element is scrolled into view
	 * first: adaptive stream, on in the testapp by default, sends no video to an
	 * element out of the view.
	 */
	private static final String REMOTE_VIDEO_STATS_SCRIPT = "const done = arguments[arguments.length - 1];"
			+ "const identity = arguments[0], trackName = arguments[1];"
			+ "const participant = window['room_0'].remoteParticipants.get(identity);"
			+ "const publication = participant && Array.from(participant.videoTrackPublications.values())"
			+ "  .find(p => trackName ? p.trackName === trackName : p.source === 'camera');"
			+ "const track = publication && publication.track;"
			+ "if (!track || !track.receiver) {"
			+ "  done('no video track ' + (trackName || 'camera') + ' of ' + identity); return; }"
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

		/** Whether both readings have stats, and this one more frames decoded */
		boolean decodedMoreThan(RemoteVideoStats previous) {
			return this.stats != null && previous != null && previous.stats != null
					&& this.get("framesDecoded") > previous.get("framesDecoded");
		}

		@Override
		public String toString() {
			return this.raw;
		}
	}

	private static RemoteVideoStats remoteVideoStats(OpenViduTestappUser user, String identity, String trackName) {
		final String raw = String.valueOf(((JavascriptExecutor) user.getDriver())
				.executeAsyncScript(REMOTE_VIDEO_STATS_SCRIPT, identity, trackName));
		return new RemoteVideoStats(raw, raw.startsWith("{") ? JsonParser.parseString(raw).getAsJsonObject() : null);
	}

	/**
	 * Waits until testapp instance 0 decodes the video of the remote participant
	 * (its track named trackName, or its camera if that is null), received with
	 * the given codec, at ANDROID_MIN_VIDEO_FPS or more over a window of at least
	 * MIN_FRAMES_DECODED_WINDOW_MILLIS
	 */
	private void waitUntilRemoteVideoIsDecoded(OpenViduTestappUser user, String who, String remoteIdentity,
			String trackName, String codec) throws InterruptedException {
		final String video = (trackName == null ? "the camera" : "the video track " + trackName) + " of "
				+ remoteIdentity;
		final long start = System.currentTimeMillis();
		final long deadline = start + ANDROID_WAIT.toMillis();
		RemoteVideoStats first = null;
		RemoteVideoStats last = null;
		long windowStart = 0;
		while (System.currentTimeMillis() < deadline) {
			last = remoteVideoStats(user, remoteIdentity, trackName);
			if (last.stats() != null) {
				if (first == null) {
					first = last;
					windowStart = System.currentTimeMillis();
				} else {
					long windowMillis = System.currentTimeMillis() - windowStart;
					long frames = last.get("framesDecoded") - first.get("framesDecoded");
					if (windowMillis >= MIN_FRAMES_DECODED_WINDOW_MILLIS
							&& frames * 1000 >= ANDROID_MIN_VIDEO_FPS * windowMillis) {
						Assertions.assertTrue(codec.equalsIgnoreCase(stringOrNull(last.stats(), "codec")),
								who + " receives " + video + " with " + stringOrNull(last.stats(), "codec")
										+ ", not " + codec);
						log.info("{} decodes {} at {} fps (after {}): {}", who, video,
								String.format("%.1f", frames * 1000d / windowMillis), secondsSince(start), last);
						return;
					}
				}
			}
			Thread.sleep(500);
		}
		Assertions.fail(who + ": timeout waiting to decode " + video + " at " + ANDROID_MIN_VIDEO_FPS
				+ " fps or more. First stats: " + first + ". Last stats: " + last);
	}

	/**
	 * Waits until the frame width of the camera of the remote participant that
	 * testapp instance 0 decodes is the same in three readings in a row, a second
	 * apart, each with new frames decoded, and returns it
	 */
	private int waitUntilRemoteVideoWidthSettles(OpenViduTestappUser user, String who, String remoteIdentity)
			throws InterruptedException {
		final long start = System.currentTimeMillis();
		final long deadline = start + ANDROID_WAIT.toMillis();
		RemoteVideoStats previous = null;
		RemoteVideoStats last = null;
		long width = -1;
		int readings = 0;
		while (readings < 3 && System.currentTimeMillis() < deadline) {
			last = remoteVideoStats(user, remoteIdentity, null);
			if (last.decodedMoreThan(previous)) {
				readings = (last.get("frameWidth") == width) ? readings + 1 : 1;
				width = last.get("frameWidth");
			} else {
				readings = 0;
			}
			previous = last;
			Thread.sleep(1000);
		}
		Assertions.assertEquals(3, readings,
				who + ": the frame width of the camera of " + remoteIdentity + " never settled. Last stats: " + last);
		log.info("{} receives the camera of {} {} pixels wide (after {})", who, remoteIdentity, width,
				secondsSince(start));
		return (int) width;
	}

	/**
	 * Waits until testapp instance 0 decodes new frames of the camera of the
	 * remote participant at least this wide
	 */
	private void waitUntilRemoteVideoWidthAtLeast(OpenViduTestappUser user, String who, String remoteIdentity,
			int width) throws InterruptedException {
		final long start = System.currentTimeMillis();
		final long deadline = start + ANDROID_WAIT.toMillis();
		RemoteVideoStats previous = null;
		RemoteVideoStats last = null;
		while (System.currentTimeMillis() < deadline) {
			last = remoteVideoStats(user, remoteIdentity, null);
			if (last.decodedMoreThan(previous) && last.get("frameWidth") >= width) {
				log.info("{} receives the camera of {} {} pixels wide (at least {}, after {})", who, remoteIdentity,
						last.get("frameWidth"), width, secondsSince(start));
				return;
			}
			previous = last;
			Thread.sleep(500);
		}
		Assertions.fail(who + ": timeout waiting for frames of the camera of " + remoteIdentity + " at least "
				+ width + " pixels wide. Last stats: " + last);
	}

	/**
	 * Waits until testapp instance 0 decodes no new frame of the camera of the
	 * remote participant for 3 seconds
	 */
	private void waitUntilRemoteVideoStops(OpenViduTestappUser user, String who, String remoteIdentity)
			throws InterruptedException {
		final long start = System.currentTimeMillis();
		final long deadline = start + ANDROID_WAIT.toMillis();
		RemoteVideoStats since = null;
		RemoteVideoStats last = null;
		long sinceMillis = 0;
		while (System.currentTimeMillis() < deadline) {
			last = remoteVideoStats(user, remoteIdentity, null);
			if (last.stats() == null || since == null || last.decodedMoreThan(since)) {
				since = last.stats() == null ? null : last;
				sinceMillis = System.currentTimeMillis();
			} else if (System.currentTimeMillis() - sinceMillis >= 3000) {
				log.info("{} receives no video of the camera of {} (after {}): {}", who, remoteIdentity,
						secondsSince(start), last);
				return;
			}
			Thread.sleep(500);
		}
		Assertions.fail(who + ": timeout waiting for the camera of " + remoteIdentity + " to stop. Last stats: "
				+ last);
	}

	// Android app helpers

	private OpenViduAndroidAppUser setupAndroidAppUser() throws Exception {
		return androidAppOpened(new OpenViduAndroidAppUser(this.setupAndroidApp()));
	}

	private OpenViduAndroidAppUser setupAndroidAppUser(AndroidApp app) throws Exception {
		return androidAppOpened(new OpenViduAndroidAppUser(this.setupAndroidApp(app), app));
	}

	/**
	 * The app of a new Appium session, once its controls can be found. They exist
	 * once it writes its status, half a second after it starts, but the session's
	 * first command can reach UiAutomator2 before the app's window is in the
	 * accessibility tree, and then finds none of its views: in CI run 47708023804
	 * the React Native app's url field was not found 8 s after the app was
	 * displayed, as the session's first command, and its status was half a second
	 * later. waitUntilStatus asks again until it finds the status.
	 */
	private OpenViduAndroidAppUser androidAppOpened(OpenViduAndroidAppUser android) throws Exception {
		android.setNetworkChangeCheck(this::androidNetworkOutage);
		android.waitUntilStatus("the app to be open", status -> status.has("state"), ANDROID_WAIT);
		return android;
	}

	/** A token to join {@link #ROOM} as {@link #ANDROID}, publishing and subscribing */
	private static String androidToken() {
		AccessToken token = new AccessToken(LIVEKIT_API_KEY, LIVEKIT_API_SECRET);
		token.setIdentity(ANDROID);
		token.addGrants(new RoomJoin(true), new RoomName(ROOM), new CanPublish(true), new CanSubscribe(true));
		return token.toJwt();
	}

	private interface AndroidTestBody {
		void run() throws Exception;
	}

	/**
	 * Runs the body of a test, and if it fails logs the app's status, its logcat
	 * and the emulator's output, and has the next test boot a new emulator, before
	 * failing
	 */
	private void withAndroidDiagnostics(OpenViduAndroidAppUser android, AndroidTestBody body) throws Exception {
		try {
			body.run();
		} catch (Exception | AssertionError e) {
			String status;
			try {
				status = android.getStatus().toString();
			} catch (Exception statusError) {
				status = "unavailable (" + statusError.getMessage() + ")";
			}
			log.error("The Android test failed. Status of the Android app: {}", status);
			// What was on screen, which the status cannot tell when the app's views were
			// not found
			try {
				Files.createDirectories(ANDROID_SCREENSHOTS_DIR);
				Path screenshot = ANDROID_SCREENSHOTS_DIR.resolve(
						android.app().toString().replace(' ', '-') + "-app-" + System.currentTimeMillis() + ".png");
				Files.write(screenshot, android.getDriver().getScreenshotAs(OutputType.BYTES));
				log.error("Screenshot of the Android emulator: {}", screenshot);
			} catch (Exception screenshotError) {
				log.error("No screenshot of the Android emulator: {}", screenshotError.getMessage());
			}
			try {
				log.error("Views on screen, as UiAutomator2 sees them:\n{}", android.getDriver().getPageSource());
			} catch (Exception sourceError) {
				log.error("No views on screen from UiAutomator2: {}", sourceError.getMessage());
			}
			log.error("Android diagnostics:\n{}", androidDiagnostics(android.app().packageName));
			discardAndroidEmulator();
			throw e;
		}
	}

	/**
	 * Connects the app to {@link #ROOM} as {@link #ANDROID}, publishing its camera
	 * and its microphone. The native app with its test tone on and its camera with
	 * the given codec (null for the SDK's default, VP8), with simulcast or not, and
	 * waits until both capture. The React Native and Flutter apps publish with
	 * their SDK's defaults, VP8 with simulcast, and give no counters of what they
	 * capture: it waits until both tracks are published.
	 *
	 * An app that crashes in native code while it connects is opened again and
	 * connects again, once: the native app crashed in a CI run inside the WebRTC of
	 * its LiveKit SDK (Android SDK 2.31.0), right after its microphone started
	 * (a libc++ hardening abort, "span&lt;T&gt;::operator[](index): index out of
	 * range", on WebRTC's capture path: AudioRecordJni, AudioDeviceBuffer,
	 * AudioTransportImpl, the resampling of an empty frame), before anything the
	 * test checks. The test logs the crash dump and {@link AndroidResults} lists
	 * the crash; a second crash, or any other failure, fails the test.
	 */
	private void connectAndroidApp(OpenViduAndroidAppUser android, String videoCodec, boolean simulcast)
			throws Exception {
		final String packageName = android.app().packageName;
		try {
			connectAndroidAppOnce(android, videoCodec, simulcast);
		} catch (Exception | AssertionError e) {
			final String crash = androidAppNativeCrash(packageName);
			if (crash == null) {
				throw e;
			}
			final Matcher abort = Pattern.compile("Abort message: '(.*)'").matcher(crash);
			final String what = "the " + android.app() + " app crashed in native code while connecting ("
					+ (abort.find() ? abort.group(1).strip() : "no abort message") + ") and was opened again";
			log.warn("{}. The test goes on. Crash dump:\n{}", what, crash);
			AndroidResults.appCrashed(what);
			androidShell("logcat", "-b", "all", "-c");
			android.getDriver().activateApp(packageName);
			// Its controls exist once it writes its status, half a second after it starts
			android.waitUntilStatus("the app to be open again", status -> status.has("state"), ANDROID_WAIT);
			connectAndroidAppOnce(android, videoCodec, simulcast);
		}
	}

	private void connectAndroidAppOnce(OpenViduAndroidAppUser android, String videoCodec, boolean simulcast)
			throws Exception {
		if (android.app() != AndroidApp.NATIVE) {
			Assertions.assertTrue((videoCodec == null || "vp8".equals(videoCodec)) && simulcast,
					"The " + android.app() + " app publishes VP8 with simulcast only");
			android.connect(livekitUrlForAndroidEmulator(), androidToken());
			JsonObject status = android.waitUntilStatus(
					"the Room to be connected with the camera and microphone published",
					s -> "CONNECTED".equals(OpenViduAndroidAppUser.state(s))
							&& OpenViduAndroidAppUser.localTrack(s, "video") != null
							&& OpenViduAndroidAppUser.localTrack(s, "audio") != null,
					ANDROID_WAIT);
			log.info("The {} app is connected: {}", android.app(), status);
			return;
		}
		android.setSwitch("test_tone", true);
		android.connect(livekitUrlForAndroidEmulator(), androidToken(), videoCodec, simulcast);
		android.waitUntilStatus("the Room to be connected with the camera and microphone published",
				status -> "CONNECTED".equals(OpenViduAndroidAppUser.state(status))
						&& OpenViduAndroidAppUser.localTrack(status, "video") != null
						&& OpenViduAndroidAppUser.localTrack(status, "audio") != null,
				ANDROID_WAIT);
		// What the others must receive: the images of the emulator's camera and the
		// test tone mixed into its microphone
		android.waitUntilStatus("the emulator's camera and microphone to capture (microphone level "
				+ ANDROID_MIN_AUDIO_LEVEL + " or more)",
				status -> OpenViduAndroidAppUser.localTrackCounter(status, "video", "frames") > 0
						&& OpenViduAndroidAppUser.localTrackCounter(status, "audio",
								"level") >= ANDROID_MIN_AUDIO_LEVEL,
				ANDROID_WAIT);
	}

	/**
	 * Waits until the app plays the video and the audio of every one of the
	 * remote participants: WebRTC decodes their video at ANDROID_MIN_VIDEO_FPS or
	 * more, and the app their audio in real time, over a window of at least
	 * MIN_FRAMES_DECODED_WINDOW_MILLIS, and the audio is not silence. The video is
	 * judged by the WebRTC stats, as in the browsers (see {@link DecodedFrames}).
	 * The React Native and Flutter apps, by the WebRTC stats alone (see
	 * waitUntilCrossPlatformAppPlays).
	 */
	private void waitUntilAndroidAppPlays(OpenViduAndroidAppUser android, Collection<String> identities)
			throws InterruptedException {
		if (android.app() != AndroidApp.NATIVE) {
			for (String identity : identities) {
				waitUntilCrossPlatformAppPlays(android, identity);
			}
			return;
		}
		final JsonObject first = android.waitUntilStatus(
				"the app to subscribe to the video and audio of " + identities + " and decode them",
				status -> identities.stream()
						.allMatch(identity -> OpenViduAndroidAppUser.remoteVideoInbound(status, identity,
								"framesDecoded") > 0
								&& OpenViduAndroidAppUser.remoteTrackCounter(status, identity, "audio", "samples") > 0),
				ANDROID_WAIT);
		final Map<String, DecodedFrames> decoded = new LinkedHashMap<>();
		identities.forEach(identity -> decoded.put(identity, new DecodedFrames(first, identity)));
		final long windowStart = System.currentTimeMillis();
		JsonObject last = android.waitUntilStatus(
				"the app to keep decoding the video (" + ANDROID_MIN_VIDEO_FPS + " fps or more) and the audio (level "
						+ ANDROID_MIN_AUDIO_LEVEL + " or more) of " + identities,
				status -> {
					long windowMillis = System.currentTimeMillis() - windowStart;
					return windowMillis >= MIN_FRAMES_DECODED_WINDOW_MILLIS
							&& identities.stream().allMatch(identity -> {
								long frames = decoded.get(identity).update(status);
								long samples = counterDelta(status, first, identity, "audio", "samples");
								long level = OpenViduAndroidAppUser.remoteTrackCounter(status, identity, "audio",
										"level");
								return frames * 1000 >= ANDROID_MIN_VIDEO_FPS * windowMillis
										&& samples * 1000 >= ANDROID_MIN_AUDIO_SAMPLES_PER_SECOND * windowMillis
										&& level >= ANDROID_MIN_AUDIO_LEVEL;
							});
				}, ANDROID_WAIT);
		for (String identity : identities) {
			Assertions.assertTrue(OpenViduAndroidAppUser.remoteVideoInbound(last, identity, "frameWidth") > 0
					&& OpenViduAndroidAppUser.remoteVideoInbound(last, identity, "frameHeight") > 0,
					"The Android app decodes video frames of " + identity + " without a size: " + last);
			warnIfFramesNotDelivered(first, last, identity);
		}
		log.info("The Android app plays every remote participant: {}", last);
	}

	/**
	 * Waits until the React Native or Flutter app plays the video and the audio of
	 * the remote participant, as the WebRTC stats tell, since those SDKs give an
	 * app no frames or samples: over a window of at least
	 * MIN_FRAMES_DECODED_WINDOW_MILLIS, WebRTC decodes frames of the video, with a
	 * size, at ANDROID_MIN_VIDEO_FPS or more, and keeps receiving packets of the
	 * audio and playing it out (at least half of the window), with the mean square
	 * of its audio level of an audible sound, as in the browsers
	 */
	private void waitUntilCrossPlatformAppPlays(OpenViduAndroidAppUser android, String identity)
			throws InterruptedException {
		final JsonObject first = android.waitUntilStatus(
				"the app to subscribe to the video and audio of " + identity + " and receive them",
				status -> OpenViduAndroidAppUser.remoteVideoInbound(status, identity, "framesDecoded") > 0
						&& OpenViduAndroidAppUser.remoteInbound(status, identity, "audio", "packetsReceived") > 0,
				ANDROID_WAIT);
		final DecodedFrames decoded = new DecodedFrames(first, identity);
		final long windowStart = System.currentTimeMillis();
		final double[] audio = { 0, 0 }; // seconds played, mean square of the level
		JsonObject last = android.waitUntilStatus("the app to keep decoding the video (" + ANDROID_MIN_VIDEO_FPS
				+ " fps or more) and playing the audio (mean square of the level " + BROWSER_MIN_AUDIO_MEAN_SQUARE
				+ " or more) of " + identity, status -> {
					long windowMillis = System.currentTimeMillis() - windowStart;
					double packets = audioInboundDelta(status, first, identity, "packetsReceived");
					audio[0] = audioInboundDelta(status, first, identity, "totalSamplesDuration");
					audio[1] = audio[0] > 0 ? audioInboundDelta(status, first, identity, "totalAudioEnergy") / audio[0]
							: 0;
					return windowMillis >= MIN_FRAMES_DECODED_WINDOW_MILLIS
							&& decoded.update(status) * 1000 >= ANDROID_MIN_VIDEO_FPS * windowMillis && packets > 0
							&& audio[0] * 1000 >= windowMillis / 2d && audio[1] >= BROWSER_MIN_AUDIO_MEAN_SQUARE;
				}, ANDROID_WAIT);
		Assertions.assertTrue(OpenViduAndroidAppUser.remoteVideoInbound(last, identity, "frameWidth") > 0
				&& OpenViduAndroidAppUser.remoteVideoInbound(last, identity, "frameHeight") > 0,
				"The Android app decodes video frames of " + identity + " without a size: " + last);
		log.info("The {} app plays {}: {} video frames decoded, {} s of audio with a mean square of {}: {}",
				android.app(), identity, decoded.update(last), String.format("%.1f", audio[0]), audio[1], last);
	}

	private static double audioInboundDelta(JsonObject status, JsonObject first, String identity, String field) {
		return OpenViduAndroidAppUser.remoteInbound(status, identity, "audio", field)
				- Math.max(0, OpenViduAndroidAppUser.remoteInbound(first, identity, "audio", field));
	}

	/**
	 * Waits until the testapp (instance 0) plays the audio of the remote
	 * participant, which may be silence: over a window of at least
	 * MIN_FRAMES_DECODED_WINDOW_MILLIS, its inbound-rtp stats receive
	 * ANDROID_MIN_AUDIO_PACKETS_PER_SECOND or more and play it out (at least half
	 * of the window)
	 */
	private void waitUntilTestappPlaysSilentAudio(OpenViduTestappUser user, String identity)
			throws InterruptedException {
		final JavascriptExecutor js = (JavascriptExecutor) user.getDriver();
		final long deadline = System.currentTimeMillis() + ANDROID_WAIT.toMillis();
		JsonObject first = null;
		long windowStart = 0;
		String last = "none";
		while (System.currentTimeMillis() < deadline) {
			last = String.valueOf(js.executeAsyncScript(REMOTE_AUDIO_STATS_SCRIPT, identity, 0));
			if (last.startsWith("{")) {
				JsonObject stats = JsonParser.parseString(last).getAsJsonObject();
				long now = System.currentTimeMillis();
				if (first == null) {
					first = stats;
					windowStart = now;
				} else {
					long windowMillis = now - windowStart;
					double packets = audioStat(stats, "packetsReceived") - audioStat(first, "packetsReceived");
					double seconds = audioStat(stats, "totalSamplesDuration")
							- audioStat(first, "totalSamplesDuration");
					if (windowMillis >= MIN_FRAMES_DECODED_WINDOW_MILLIS
							&& packets * 1000 >= ANDROID_MIN_AUDIO_PACKETS_PER_SECOND * windowMillis
							&& seconds * 1000 >= windowMillis / 2d) {
						double energy = audioStat(stats, "totalAudioEnergy") - audioStat(first, "totalAudioEnergy");
						log.info("{} plays the audio of {}: {} packets and {} s in {} ms, mean square of the level {}",
								user.getBrowserUser().getClass().getSimpleName(), identity, (long) packets,
								String.format("%.1f", seconds), windowMillis, energy / seconds);
						return;
					}
				}
			}
			Thread.sleep(500);
		}
		Assertions.fail(user.getBrowserUser().getClass().getSimpleName() + ": timeout waiting to play the audio of "
				+ identity + " (" + ANDROID_MIN_AUDIO_PACKETS_PER_SECOND + " packets per second or more). First stats: "
				+ first + ". Last stats: " + last);
	}

	/**
	 * Waits until WebRTC keeps decoding the video of the remote participant in the
	 * app at ANDROID_MIN_VIDEO_FPS or more, over a window of at least
	 * MIN_FRAMES_DECODED_WINDOW_MILLIS
	 */
	private void waitUntilAndroidAppDecodes(OpenViduAndroidAppUser android, String identity)
			throws InterruptedException {
		final JsonObject first = android.getStatus();
		final DecodedFrames decoded = new DecodedFrames(first, identity);
		final long windowStart = System.currentTimeMillis();
		final long[] windowMillis = { 0 };
		JsonObject last = android.waitUntilStatus(
				"the app to keep decoding the video of " + identity + " at " + ANDROID_MIN_VIDEO_FPS + " fps or more",
				status -> {
					windowMillis[0] = System.currentTimeMillis() - windowStart;
					return windowMillis[0] >= MIN_FRAMES_DECODED_WINDOW_MILLIS
							&& decoded.update(status) * 1000 >= ANDROID_MIN_VIDEO_FPS * windowMillis[0];
				}, ANDROID_WAIT);
		log.info("The {} app decodes the video of {} at {} fps", android.app(), identity,
				String.format("%.1f", decoded.update(last) * 1000d / windowMillis[0]));
		// Only the native app counts the frames that reach it
		if (android.app() == AndroidApp.NATIVE) {
			warnIfFramesNotDelivered(first, last, identity);
		}
	}

	/**
	 * Waits until the frames WebRTC decodes from the video of the remote
	 * participant in the app have the given height: the layer adaptive stream
	 * receives it at
	 */
	private void waitUntilAndroidAppReceivesVideoHeight(OpenViduAndroidAppUser android, String identity, int height)
			throws InterruptedException {
		JsonObject status = android.waitUntilStatus(
				"the app to receive the video of " + identity + " " + height + " pixels high",
				s -> OpenViduAndroidAppUser.remoteVideoInbound(s, identity, "frameHeight") == height, ANDROID_WAIT);
		log.info("The {} app receives the video of {}: {}", android.app(), identity,
				OpenViduAndroidAppUser.remoteTrack(status, identity, "video"));
	}

	/**
	 * Waits until WebRTC decodes no new frame of the video of the remote
	 * participant in the app for 3 s in a row
	 */
	private void waitUntilAndroidAppStopsReceiving(OpenViduAndroidAppUser android, String identity)
			throws InterruptedException {
		final long[] previous = { -1, 0 }; // frames decoded, since
		android.waitUntilStatus("the app to stop receiving the video of " + identity + " for 3 s", status -> {
			long frames = OpenViduAndroidAppUser.remoteVideoInbound(status, identity, "framesDecoded");
			long now = System.currentTimeMillis();
			if (frames != previous[0]) {
				previous[0] = frames;
				previous[1] = now;
				return false;
			}
			return now - previous[1] >= 3000;
		}, ANDROID_WAIT);
	}

	/**
	 * The frames WebRTC decodes from the video of a remote participant in the app,
	 * from its inbound-rtp stats, accumulated across their restarts.
	 *
	 * The app's own VideoSink counts the frames that reach it as well ("frames"),
	 * but the tests do not rely on it. With adaptive stream, the LiveKit Android
	 * SDK makes WebRTC stop and recreate the receive stream of a video every time
	 * it stops receiving it and back (RemoteTrackPublication calls
	 * VideoTrack.setShouldReceive, from a coroutine of its IO dispatcher while that
	 * native call belongs to the signaling thread), and in about 4 of 10 runs, on
	 * pion and mediasoup alike, the recreated stream decodes frames that reach no
	 * sink ("VideoReceiveStreamInterface not connected to a VideoSink" in logcat):
	 * a problem of the SDK, not of the server. Then the browsers' criterion, frames
	 * decoded, is what tells the server delivered the video.
	 */
	private static final class DecodedFrames {
		private final String identity;
		private long last;
		private long total = 0;

		private DecodedFrames(JsonObject status, String identity) {
			this.identity = identity;
			this.last = OpenViduAndroidAppUser.remoteVideoInbound(status, identity, "framesDecoded");
		}

		// The frames decoded since the first status, given a later one
		private long update(JsonObject status) {
			long current = OpenViduAndroidAppUser.remoteVideoInbound(status, this.identity, "framesDecoded");
			if (current >= 0) {
				if (this.last >= 0) {
					this.total += current >= this.last ? current - this.last : current;
				} else {
					this.total += current;
				}
				this.last = current;
			}
			return this.total;
		}
	}

	/**
	 * Logs a warning if WebRTC decoded frames of the video of the remote
	 * participant between the two statuses but none reached the app (see
	 * {@link DecodedFrames})
	 */
	private void warnIfFramesNotDelivered(JsonObject first, JsonObject last, String identity) {
		long delivered = counterDelta(last, first, identity, "video", "frames");
		if (delivered <= 0) {
			log.warn("WebRTC decodes the video of {} in the Android app, but the LiveKit Android SDK delivers"
					+ " none of those frames to the app (a problem of the SDK with adaptive stream, see"
					+ " DecodedFrames): {}", identity, OpenViduAndroidAppUser.remoteTrack(last, identity, "video"));
		}
	}

	/**
	 * Waits until the app has exactly the given simulcast layers (rids, sorted)
	 * enabled and the others paused, as dynacast asks it to: the "active" flag of
	 * its outbound streams, which says what the encoder is asked to send, not what
	 * it sends (see waitUntilSubscriberReceivesLayerIfSent)
	 */
	private void waitUntilAndroidAppSendsLayers(OpenViduAndroidAppUser android, List<String> rids)
			throws InterruptedException {
		JsonObject status = android.waitUntilStatus(
				"its encoder to send only the simulcast layers " + rids + " (dynacast)",
				s -> activeLayers(s).equals(rids), ANDROID_WAIT);
		log.info("The {} app has only the simulcast layers {} enabled: {}", android.app(), rids,
				OpenViduAndroidAppUser.localVideoLayers(status));
	}

	/**
	 * An event the app counts (see {@link OpenViduAndroidAppUser}): a Room event,
	 * a participant event of the local participant or of a remote one, or a track
	 * event of the camera of a remote participant, which a step expects at least
	 * this many times
	 */
	private record AndroidEvent(String kind, Function<JsonObject, JsonObject> counts, String name, int times) {

		long count(JsonObject status) {
			JsonObject events;
			try {
				events = this.counts.apply(status);
			} catch (RuntimeException e) {
				events = null; // No such participant or track (yet)
			}
			return (events == null || !events.has(this.name)) ? 0 : events.get(this.name).getAsLong();
		}

		@Override
		public String toString() {
			return this.kind + " " + this.name + (this.times > 1 ? " x" + this.times : "");
		}
	}

	private static AndroidEvent roomEvent(String name) {
		return roomEvent(name, 1);
	}

	private static AndroidEvent roomEvent(String name, int times) {
		return new AndroidEvent("RoomEvent", status -> status.getAsJsonObject("events"), name, times);
	}

	private static AndroidEvent localEvent(String name) {
		return localEvent(name, 1);
	}

	private static AndroidEvent localEvent(String name, int times) {
		return new AndroidEvent("ParticipantEvent (local)",
				status -> OpenViduAndroidAppUser.localParticipant(status).getAsJsonObject("events"), name, times);
	}

	private static AndroidEvent remoteEvent(String identity, String name) {
		return remoteEvent(identity, name, 1);
	}

	private static AndroidEvent remoteEvent(String identity, String name, int times) {
		return new AndroidEvent("ParticipantEvent (" + identity + ")",
				status -> status.getAsJsonObject("remoteEvents").getAsJsonObject(identity), name, times);
	}

	private static AndroidEvent cameraEvent(String identity, String name) {
		return new AndroidEvent("TrackEvent (camera of " + identity + ")",
				status -> OpenViduAndroidAppUser.remoteTrackOfSource(status, identity, "CAMERA").getAsJsonObject("events"),
				name, 1);
	}

	/**
	 * Waits until the app has received every one of the events, as many times as
	 * each expects, since the status taken before the step that triggers them, and
	 * returns the status then
	 */
	private JsonObject waitUntilEvents(OpenViduAndroidAppUser android, String step, JsonObject before,
			AndroidEvent... events) throws InterruptedException {
		final long deadline = System.currentTimeMillis() + ANDROID_WAIT.toMillis();
		List<AndroidEvent> missing = List.of(events);
		JsonObject status = before;
		while (true) {
			try {
				final JsonObject current = android.getStatus();
				status = current;
				missing = Arrays.stream(events).filter(e -> e.count(current) - e.count(before) < e.times()).toList();
				if (missing.isEmpty()) {
					break;
				}
			} catch (RuntimeException e) {
				// The status is not JSON yet
			}
			if (System.currentTimeMillis() > deadline) {
				Assertions.fail("Android app, " + step + ": timeout after " + ANDROID_WAIT.toSeconds()
						+ " s waiting for " + missing + ". Last status: " + status);
			}
			Thread.sleep(500);
		}
		final JsonObject after = status;
		log.info("Android app, {}: {}", step, Arrays.stream(events)
				.map(e -> e + " (" + (e.count(after) - e.count(before)) + ")").collect(Collectors.joining(", ")));
		return status;
	}

	// What the last VisibilityChanged of the camera of the remote participant said, or null
	private static Boolean cameraVisible(JsonObject status, String identity) {
		JsonObject camera = OpenViduAndroidAppUser.remoteTrackOfSource(status, identity, "CAMERA");
		return (camera == null || !camera.has("visible") || camera.get("visible").isJsonNull()) ? null
				: camera.get("visible").getAsBoolean();
	}

	// The width of the views of the camera of the remote participant, as the last
	// VideoDimensionsChanged said, or 0
	private static int cameraViewWidth(JsonObject status, String identity) {
		String size = stringOrNull(OpenViduAndroidAppUser.remoteTrackOfSource(status, identity, "CAMERA"), "viewSize");
		return size == null ? 0 : Integer.parseInt(size.substring(0, size.indexOf('x')));
	}

	private static long counterDelta(JsonObject status, JsonObject first, String identity, String kind,
			String field) {
		return OpenViduAndroidAppUser.remoteTrackCounter(status, identity, kind, field)
				- OpenViduAndroidAppUser.remoteTrackCounter(first, identity, kind, field);
	}

	// The rids of the app's simulcast layers that are being sent, sorted
	private static List<String> activeLayers(JsonObject status) {
		return OpenViduAndroidAppUser.localVideoLayers(status).asList().stream().map(JsonElement::getAsJsonObject)
				.filter(layer -> layer.get("active").isJsonPrimitive() && layer.get("active").getAsBoolean())
				.map(layer -> stringOrNull(layer, "rid")).sorted().toList();
	}

	private static String stringOrNull(JsonObject json, String field) {
		return (json == null || !json.has(field) || json.get(field).isJsonNull()) ? null
				: json.get(field).getAsString();
	}

	// The layers of the track's first codec as the server has them (TrackInfo's own
	// layers are deprecated), 0 if it has no codec
	private static int videoLayers(TrackInfo track) {
		return track.getCodecsCount() == 0 ? 0 : track.getCodecs(0).getLayersCount();
	}

	private static boolean isGoodQuality(String quality) {
		return "EXCELLENT".equals(quality) || "GOOD".equals(quality);
	}

	// Server helpers

	private static <T> T serverCall(retrofit2.Call<T> call) throws IOException {
		retrofit2.Response<T> response = call.execute();
		Assertions.assertTrue(response.isSuccessful(),
				"Server API call failed: " + response.code() + " " + response.message());
		return response.body();
	}

	/** The app's published track of the given source, once the server has it */
	private TrackInfo androidTrack(TrackSource source) throws Exception {
		return serverTrack(ANDROID, source);
	}

	/**
	 * The camera that the app publishes again after it reported Reconnected, once
	 * the server has it, waiting as long as a reconnection of its SDK may last
	 * ({@link #ANDROID_RECONNECTION_WINDOW}). An app reports Reconnected as soon as
	 * its Room is connected again, before it publishes again, and an SDK whose
	 * publisher PeerConnection does not connect after joining again joins once more:
	 * the native SDK (2.31.0) waits 20 s for it (RTCEngine's
	 * MAX_ICE_CONNECT_TIMEOUT_MS) and keeps trying for 60 s (MAX_RECONNECT_TIMEOUT).
	 * In CI run 47635757063 the native app joined again right after the airplane
	 * mode, as the emulator's Wi-Fi came back, and its new publisher PeerConnection
	 * never connected: the server got its candidates and no offer for it, so it
	 * gathered no candidate of its own there. The likely cause is in the SDK:
	 * PeerConnectionTransport.negotiate is a debounce that cancels the offer in
	 * progress when another negotiation is requested (joining again requests one,
	 * and so does the renegotiationneeded event of the new data channels). A
	 * cancellation that comes while setLocalDescription runs leaves the offer set,
	 * so the candidates are sent, but never sends the offer, and the next request
	 * only waits for an answer that never comes. The camera came only with the
	 * SDK's next join, after the 20 s that the test waited then. Thirty local runs
	 * never hit it. {@link AndroidResults} lists a camera published under another
	 * participant than the one that reported Reconnected.
	 */
	private TrackInfo androidCameraAfterReconnection(OpenViduAndroidAppUser android) throws Exception {
		final long start = System.currentTimeMillis();
		final long deadline = start + ANDROID_RECONNECTION_WINDOW.toMillis();
		final String reconnectedSid = serverParticipantSid(LK.getParticipant(ROOM, ANDROID).execute().body());
		while (true) {
			// The sid and the tracks of one answer: the SDK may join again between two
			final ParticipantInfo participant = LK.getParticipant(ROOM, ANDROID).execute().body();
			final String sid = serverParticipantSid(participant);
			final List<TrackInfo> tracks = participant == null ? List.of() : participant.getTracksList();
			for (TrackInfo track : tracks) {
				if (track.getSource() == TrackSource.CAMERA) {
					if (!Objects.equals(sid, reconnectedSid)) {
						final String what = "the " + android.app() + " app published its camera again "
								+ (System.currentTimeMillis() - start) / 1000 + " s after it reported Reconnected, as "
								+ sid + ", after its SDK joined once more (it had reconnected as " + reconnectedSid
								+ ")";
						log.warn("{}", what);
						AndroidResults.sdkRejoined(what);
					}
					return track;
				}
			}
			if (System.currentTimeMillis() > deadline) {
				Assertions.fail(ANDROID + " has not published its camera again in Room " + ROOM + " "
						+ ANDROID_RECONNECTION_WINDOW.toSeconds() + " s after the " + android.app()
						+ " app reported Reconnected (participant " + reconnectedSid + ", now " + sid + "): " + tracks);
			}
			Thread.sleep(250);
		}
	}

	/** The sid of the participant as the server gave it, or null if it was not in the Room */
	private static String serverParticipantSid(ParticipantInfo participant) {
		return participant == null ? null : participant.getSid();
	}

	/** The participant's published track of the given source, once the server has it */
	private TrackInfo serverTrack(String identity, TrackSource source) throws Exception {
		return serverTrack(identity, source.toString(), track -> track.getSource() == source);
	}

	/** The participant's published track of that name, once the server has it */
	private TrackInfo serverTrack(String identity, String name) throws Exception {
		return serverTrack(identity, name, track -> name.equals(track.getName()));
	}

	private TrackInfo serverTrack(String identity, String description, Predicate<TrackInfo> filter)
			throws Exception {
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		while (true) {
			List<TrackInfo> tracks = serverTracks(identity);
			for (TrackInfo track : tracks) {
				if (filter.test(track)) {
					return track;
				}
			}
			if (System.currentTimeMillis() > deadline) {
				Assertions.fail(identity + " has no published " + description + " track in Room " + ROOM + ": "
						+ tracks);
			}
			Thread.sleep(250);
		}
	}

	/** The participant's published tracks, as the server has them */
	private static List<TrackInfo> serverTracks(String identity) throws IOException {
		ParticipantInfo participant = LK.getParticipant(ROOM, identity).execute().body();
		return participant == null ? List.of() : participant.getTracksList();
	}

	private void waitUntilServerSeesMuted(TrackInfo track, boolean muted) throws Exception {
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		TrackInfo current = androidTrack(track.getSource());
		while (current.getMuted() != muted && System.currentTimeMillis() < deadline) {
			Thread.sleep(250);
			current = androidTrack(track.getSource());
		}
		Assertions.assertEquals(muted, current.getMuted(),
				"The server should see the Android app's " + track.getSource() + " track " + (muted ? "" : "un")
						+ "muted");
	}

	/** Waits until the server has exactly these participants in {@link #ROOM}, sorted */
	private static void waitUntilParticipantIdentities(List<String> expected, String when) throws Exception {
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		List<String> identities = participantIdentities();
		while (!expected.equals(identities) && System.currentTimeMillis() < deadline) {
			Thread.sleep(250);
			identities = participantIdentities();
		}
		Assertions.assertEquals(expected, identities, "Wrong participants in Room " + ROOM + " " + when);
	}

	private static List<String> participantIdentities() throws IOException {
		List<ParticipantInfo> participants = LK.listParticipants(ROOM).execute().body();
		return participants == null ? List.of()
				: participants.stream().map(ParticipantInfo::getIdentity).sorted().toList();
	}

	// Testapp helpers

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
	 * Names the last added testapp instance (index 0) and connects it to the Room
	 */
	private void connectTestappInstance(OpenViduTestappUser user, String name) {
		WebElement participantNameInput = user.getDriver().findElement(By.id("participant-name-input-0"));
		participantNameInput.clear();
		participantNameInput.sendKeys(name);
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .connect-btn")).click();
	}

	/**
	 * Waits until testapp instance 0 is connected, has published its camera and
	 * microphone (if it publishes) and plays the video and the audio of the given
	 * number of remote participants
	 */
	private void waitUntilTestappConnected(OpenViduTestappUser user, boolean publishes, int remoteParticipants)
			throws Exception {
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		if (publishes) {
			user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
		}
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2 * remoteParticipants);
		user.getWaiter().until(
				ExpectedConditions.numberOfElementsToBe(By.cssSelector("video.remote"), remoteParticipants));
		user.getWaiter().until(
				ExpectedConditions.numberOfElementsToBe(By.cssSelector("audio.remote"), remoteParticipants));
	}

	/** The video element of the testapp that plays the given track */
	private WebElement testappVideoOf(OpenViduTestappUser user, TrackInfo track) {
		return user.getDriver().findElement(By.cssSelector("video.remote[id*='--" + track.getSid() + "']"));
	}

	/**
	 * Waits until the testapp plays the app's video (at ANDROID_MIN_VIDEO_FPS or
	 * more) and its audio (see waitUntilTestappPlaysAndroidAudio), and returns the
	 * video track it played: a new one if the app joined the Room once more because
	 * the emulator lost its network (see the method below)
	 */
	private TrackInfo waitUntilTestappPlaysAndroidApp(OpenViduTestappUser user, OpenViduAndroidAppUser android,
			TrackInfo androidVideo) throws Exception {
		return waitUntilTestappPlaysAndroidApp(user, android, androidVideo, null);
	}

	/**
	 * Same, when the app's SDK may still join the Room once more until
	 * rejoinsUntil: the end of its reconnection window after an outage that the
	 * test made.
	 *
	 * When the SDK joins once more, the server takes the app's tracks for new ones
	 * and the testapp drops the video element that the wait reads. If that happens
	 * before rejoinsUntil, or because the emulator lost its network, the wait moves
	 * to the video that the app publishes now, up to MAX_REJOIN_RESTARTS times, and
	 * {@link AndroidResults} lists it. In CI run 47858396911 the native app joined
	 * once more 11 s after joining, before the test turned the network off: the
	 * emulator had lost its Wi-Fi on its own for 4 s and the SDK's resume failed
	 * with ENETUNREACH. The Flutter app did 12 s after it reported Reconnected from
	 * the test's outage: a second resume that it attempted failed
	 * (SIGNAL_SOURCE_CLOSE). A join while the emulator kept its network, outside
	 * such a window, fails the test.
	 */
	private TrackInfo waitUntilTestappPlaysAndroidApp(OpenViduTestappUser user, OpenViduAndroidAppUser android,
			TrackInfo androidVideo, Instant rejoinsUntil) throws Exception {
		TrackInfo video = androidVideo;
		for (int restarts = 0;; restarts++) {
			try {
				waitUntilSubscriberFramesDecodedIncrease(user, testappVideoOf(user, video), ANDROID_MIN_VIDEO_FPS);
				break;
			} catch (AssertionError | WebDriverException e) {
				TrackInfo now = restarts < MAX_REJOIN_RESTARTS ? androidTrackOrNull(video.getSource()) : null;
				if (now == null || now.getSid().equals(video.getSid())) {
					throw e;
				}
				final String outage = androidNetworkOutage();
				if (outage == null && (rejoinsUntil == null || !androidJoinedBefore(rejoinsUntil))) {
					throw e;
				}
				final String what = "the " + android.app() + " app published its " + video.getSource()
						+ " again as " + now.getSid() + " (it was " + video.getSid() + ") while " + browserName(user)
						+ " waited to play it, after its SDK joined once more"
						+ (outage == null ? "" : " because the emulator lost its network (" + outage + ")")
						+ ", and the wait moved to it";
				log.warn("{}", what);
				if (outage == null) {
					AndroidResults.sdkRejoined(what);
				} else {
					AndroidResults.networkOutage(what);
				}
				user.getWaiter().until(ExpectedConditions
						.presenceOfElementLocated(By.cssSelector("video.remote[id*='--" + now.getSid() + "']")));
				video = now;
			}
		}
		waitUntilTestappPlaysAndroidAudio(user, android);
		return video;
	}

	/**
	 * The app's published track of the given source, once the server has it, or
	 * null if it has none after WAIT_UNTIL_MAX_MILLIS
	 */
	private TrackInfo androidTrackOrNull(TrackSource source) throws Exception {
		try {
			return serverTrack(ANDROID, source);
		} catch (AssertionError none) {
			return null;
		}
	}

	/**
	 * Whether the app's session in the Room, as the server has it, started before
	 * the given instant: a new one when its SDK joined once more
	 */
	private static boolean androidJoinedBefore(Instant instant) throws IOException {
		ParticipantInfo participant = LK.getParticipant(ROOM, ANDROID).execute().body();
		return participant != null && participant.getJoinedAtMs() > 0
				&& Instant.ofEpochMilli(participant.getJoinedAtMs()).isBefore(instant);
	}

	/**
	 * Waits until the testapp plays the app's audio: audible, the native app's test
	 * tone; arriving and playing out, the silence of the emulator's microphone that
	 * the React Native and Flutter apps send
	 */
	private void waitUntilTestappPlaysAndroidAudio(OpenViduTestappUser user, OpenViduAndroidAppUser android)
			throws InterruptedException {
		if (android.app() == AndroidApp.NATIVE) {
			waitUntilRemoteAudioIsAudible(user, ANDROID);
		} else {
			waitUntilTestappPlaysSilentAudio(user, ANDROID);
		}
	}

	/**
	 * Waits until the script, run in the testapp with the given arguments, returns
	 * a value that fulfils the condition
	 */
	private void waitUntilTestapp(OpenViduTestappUser user, String description, String script,
			Predicate<Object> condition, Object... arguments) throws InterruptedException {
		final JavascriptExecutor js = (JavascriptExecutor) user.getDriver();
		final long deadline = System.currentTimeMillis() + ANDROID_WAIT.toMillis();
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

	/**
	 * Waits until the frame width of the remote video is the same in three samples
	 * in a row, a second apart, and returns it. Within ANDROID_WAIT, like the
	 * other waits on video that the emulator encodes
	 */
	private int waitUntilSubscriberFrameWidthSettles(OpenViduTestappUser user, WebElement video)
			throws InterruptedException {
		final long start = System.currentTimeMillis();
		final long deadline = start + ANDROID_WAIT.toMillis();
		int width = -1;
		int samples = 0;
		while (samples < 3 && System.currentTimeMillis() < deadline) {
			int current = this.getSubscriberVideoFrameWidth(user, video);
			samples = (current == width) ? samples + 1 : 1;
			width = current;
			Thread.sleep(1000);
		}
		Assertions.assertEquals(3, samples, "The frame width of the remote video never settled (last " + width + ")");
		log.info("{} receives the Android video {} pixels wide (after {})", browserName(user), width,
				secondsSince(start));
		return width;
	}

	/**
	 * What a publisher in the emulator encodes of one layer of a video, in two
	 * readings of its WebRTC stats a second or more apart: whether it sends new
	 * frames of the layer at least as wide as asked, whether the layer is enabled
	 * (dynacast pauses the layers nobody receives), and every outbound stream of
	 * the video for the log
	 */
	private record PublisherLayer(boolean sending, boolean enabled, String description) {
	}

	@FunctionalInterface
	private interface PublisherLayerReader {
		PublisherLayer read(int width) throws Exception;
	}

	/**
	 * Waits until the subscriber receives the video of a publisher in the emulator
	 * at least this wide: a layer that the publisher sends only while its estimate
	 * of its bandwidth allows it. The emulator's network now and then keeps that
	 * estimate under what the layer needs for tens of seconds (Firefox for
	 * Android's fell from 3.2 Mbps to 1.2-1.9 Mbps when the top layer of a 1080p
	 * camera came back, which needs 1.8 Mbps with the two below it), and then the
	 * publisher does not send the layer and there is nothing for the server to
	 * forward. So the test reads what the publisher encodes as well (a reading
	 * takes a second or two):
	 * <ul>
	 * <li>the subscriber receives the layer: done;</li>
	 * <li>the publisher has been sending the layer for the last
	 * ANDROID_LAYER_STEADY, or the layer is paused (dynacast, which must send every
	 * layer a subscriber receives), and the subscriber does not receive it within
	 * ANDROID_WAIT of the publisher's first frames of it: the server does not
	 * forward it, and the test fails;</li>
	 * <li>the publisher never sends the layer within ANDROID_WAIT, or not steadily:
	 * the check is not made on this machine. It says so in the log ("NOT CHECKED")
	 * and in the table of {@link AndroidResults}, and the test goes on.</li>
	 * </ul>
	 */
	private void waitUntilSubscriberReceivesLayerIfSent(OpenViduTestappUser subscriber, WebElement video, int width,
			String layer, String publisher, PublisherLayerReader reader) throws InterruptedException {
		final String check = browserName(subscriber) + " receives the " + layer + " layer of " + publisher + " ("
				+ width + " pixels wide or more)";
		final long start = System.currentTimeMillis();
		long deadline = start + ANDROID_WAIT.toMillis();
		long sendingSince = -1;
		boolean sent = false;
		PublisherLayer sample = null;
		JsonObject received;
		while (true) {
			received = this.readSubscriberVideoLayer(subscriber, video);
			if (this.getLayerCounter(received, "frameWidth") >= width) {
				log.info("{}: {} pixels wide (after {})", check, this.getLayerCounter(received, "frameWidth"),
						secondsSince(start));
				return;
			}
			final long sampleStart = System.currentTimeMillis();
			sample = readPublisherLayer(reader, width);
			final long now = System.currentTimeMillis();
			if (sample.sending()) {
				if (sendingSince < 0) {
					sendingSince = sampleStart;
				}
				if (!sent) {
					sent = true;
					deadline = now + ANDROID_WAIT.toMillis();
				}
			} else {
				sendingSince = -1;
			}
			if (now >= deadline) {
				break;
			}
		}
		received = this.readSubscriberVideoLayer(subscriber, video);
		if (this.getLayerCounter(received, "frameWidth") >= width) {
			log.info("{}: {} pixels wide (after {})", check, this.getLayerCounter(received, "frameWidth"),
					secondsSince(start));
			return;
		}
		final long steadyMillis = sendingSince < 0 ? 0 : System.currentTimeMillis() - sendingSince;
		final String state = "Received: " + describeSubscriberVideoLayer(received) + ". Sent: " + sample.description();
		Assertions.assertTrue(sample.enabled(),
				"Timeout waiting until " + check + ": the layer is paused (dynacast). " + state);
		Assertions.assertTrue(steadyMillis < ANDROID_LAYER_STEADY.toMillis(), "Timeout waiting until " + check
				+ ": " + publisher + " has been sending it for the last " + steadyMillis / 1000 + " s. " + state);
		final String why = sent ? publisher + " sent it now and then only" : publisher + " never sent it";
		log.warn("NOT CHECKED on this machine: {}. {}, as much as its estimate of its bandwidth allowed. {}", check,
				why, state);
		AndroidResults.notChecked(check + ": " + why);
	}

	// The subscriber's stats of the video, empty if the info dialog was not ready
	private JsonObject readSubscriberVideoLayer(OpenViduTestappUser subscriber, WebElement video) {
		try {
			return this.getSubscriberVideoLayer(subscriber, video);
		} catch (Exception e) {
			return new JsonObject();
		}
	}

	// A reading that failed counts as a layer not sent, still enabled
	private static PublisherLayer readPublisherLayer(PublisherLayerReader reader, int width)
			throws InterruptedException {
		try {
			return reader.read(width);
		} catch (InterruptedException e) {
			throw e;
		} catch (Exception e) {
			Thread.sleep(1000);
			return new PublisherLayer(false, true, "could not read the publisher's stats: " + e);
		}
	}

	/**
	 * Reads what testapp instance 0 in an Android browser encodes of the given
	 * simulcast layer (rid, null with SVC) of a video track (by name, null for the
	 * camera): its outbound-rtp stats a second apart. A layer that the stats do not
	 * name (with SVC, or a browser that leaves out the rid) is any stream at least
	 * as wide as asked, since the lower layers are narrower
	 */
	private static PublisherLayerReader androidBrowserLayer(OpenViduTestappUser android, String rid,
			String trackName) {
		return width -> {
			final String json = String.valueOf(((JavascriptExecutor) android.getDriver()).executeAsyncScript(
					ANDROID_BROWSER_LAYERS_SCRIPT, trackName));
			final JsonObject stats = JsonParser.parseString(json).getAsJsonObject();
			if (stats.has("error")) {
				throw new IllegalStateException(stats.get("error").getAsString());
			}
			boolean named = false, sending = false, enabled = true;
			final List<String> streams = new ArrayList<>();
			for (JsonElement element : stats.getAsJsonArray("layers")) {
				final JsonObject stream = element.getAsJsonObject();
				named |= rid != null && rid.equals(stringOrNull(stream, "rid"));
			}
			for (JsonElement element : stats.getAsJsonArray("layers")) {
				final JsonObject stream = element.getAsJsonObject();
				final boolean isLayer = !named || rid.equals(stringOrNull(stream, "rid"));
				sending |= isLayer && longOrZero(stream, "width") >= width && longOrZero(stream, "newFrames") > 0;
				streams.add(stream.toString());
			}
			if (rid != null) {
				for (JsonElement encoding : stats.getAsJsonArray("encodings")) {
					final JsonObject e = encoding.getAsJsonObject();
					if (rid.equals(stringOrNull(e, "rid"))) {
						enabled = e.get("active").getAsBoolean();
					}
				}
			}
			return new PublisherLayer(sending, enabled, String.join(", ", streams) + ", encodings "
					+ stats.getAsJsonArray("encodings") + ", availableOutgoingBitrate "
					+ stringOrNull(stats, "availableOutgoingBitrate"));
		};
	}

	// For executeAsyncScript in testapp instance 0, when a test fails: each of its
	// PeerConnections (one, or a publisher and a subscriber), with its states, its
	// transceivers, the media lines of both descriptions (m=, mid, direction,
	// msid, ssrc, rid, rtpmap and extmap), which say what the browser was told to
	// receive on each m-section, and its inbound-rtp stats, which say what it
	// received on each: in CI runs 47548732714 and 47548743442 Firefox for Android
	// had no inbound-rtp stats for a video on an m-section that the answer gave
	// it, and nothing told whether its packets went to another receiver
	private static final String PEER_CONNECTIONS_SCRIPT = """
			const done = arguments[arguments.length - 1];
			const room = window['room_0'];
			if (!room || !room.engine || !room.engine.pcManager) { done('no Room in testapp instance 0'); return; }
			const media = /^(m=|a=(mid|msid|ssrc|ssrc-group|rid|simulcast|rtpmap|extmap|sendrecv|sendonly|recvonly|inactive)[:\\r]?)/;
			const lines = sdp => (sdp || '').split(/\\r?\\n/).filter(l => media.test(l)).map(l => '    ' + l).join('\\n');
			(async () => {
				const out = [];
				for (const name of ['publisher', 'subscriber']) {
					const transport = room.engine.pcManager[name];
					const pc = transport && (transport.pc || transport._pc);
					if (!pc) { continue; }
					out.push(name + ': connection ' + pc.connectionState + ', ICE ' + pc.iceConnectionState
							+ ', signaling ' + pc.signalingState);
					pc.getTransceivers().forEach(t => out.push('  transceiver mid ' + t.mid + ' ' + t.direction
							+ ' (current ' + t.currentDirection + '), receiver track ' + (t.receiver.track && t.receiver.track.id)
							+ ', sender track ' + (t.sender.track && t.sender.track.id)));
					out.push('  local description (' + (pc.localDescription && pc.localDescription.type) + '):\\n'
							+ lines(pc.localDescription && pc.localDescription.sdp));
					out.push('  remote description (' + (pc.remoteDescription && pc.remoteDescription.type) + '):\\n'
							+ lines(pc.remoteDescription && pc.remoteDescription.sdp));
					try {
						const stats = await pc.getStats();
						const codecs = {};
						stats.forEach(s => { if (s.type === 'codec') { codecs[s.id] = s.mimeType + ' ' + s.payloadType; } });
						const inbound = [];
						stats.forEach(s => {
							if (s.type === 'inbound-rtp') {
								inbound.push('    ' + s.kind + ' mid ' + s.mid + ', ssrc ' + s.ssrc + ', '
										+ (codecs[s.codecId] || 'no codec') + ', packetsReceived ' + s.packetsReceived
										+ ', framesDecoded ' + s.framesDecoded + ', track ' + s.trackIdentifier);
							}
						});
						out.push('  inbound-rtp stats:' + (inbound.length ? '\\n' + inbound.join('\\n') : ' none'));
					} catch (e) {
						out.push('  getStats failed: ' + e);
					}
				}
				done(out.join('\\n'));
			})();
			""";

	// For executeAsyncScript in testapp instance 0: the outbound-rtp stats of a
	// local video track (arguments[0], its name, or null for the camera), read
	// twice a second apart, with the frames encoded and the kbps sent in between,
	// and its encodings as dynacast leaves them
	private static final String ANDROID_BROWSER_LAYERS_SCRIPT = """
			const done = arguments[arguments.length - 1];
			const name = arguments[0];
			const publication = Array.from(window['room_0'].localParticipant.videoTrackPublications.values())
				.find(p => name ? p.trackName === name : p.source === 'camera');
			const sender = publication && publication.track && publication.track.sender;
			if (!sender) {
				done(JSON.stringify({ error: 'no sender of ' + (name || 'the camera') }));
				return;
			}
			const read = async () => {
				const streams = {};
				let available = null;
				(await sender.getStats()).forEach(s => {
					if (s.type === 'outbound-rtp') {
						streams[s.ssrc] = { rid: s.rid ?? null, width: s.frameWidth ?? null, height: s.frameHeight ?? null,
							framesEncoded: s.framesEncoded ?? 0, bytesSent: s.bytesSent ?? 0, fps: s.framesPerSecond ?? null,
							limitation: s.qualityLimitationReason ?? null, targetBitrate: s.targetBitrate ?? null };
					}
					if (s.type === 'candidate-pair' && s.nominated && s.availableOutgoingBitrate !== undefined) {
						available = s.availableOutgoingBitrate;
					}
				});
				return { streams, available };
			};
			(async () => {
				const first = await read();
				await new Promise(resolve => setTimeout(resolve, 1000));
				const second = await read();
				const layers = Object.entries(second.streams).map(([ssrc, stream]) => {
					const before = first.streams[ssrc];
					return { rid: stream.rid, width: stream.width, height: stream.height, fps: stream.fps,
						newFrames: before ? stream.framesEncoded - before.framesEncoded : 0,
						kbps: before ? Math.round((stream.bytesSent - before.bytesSent) * 8 / 1000) : null,
						limitation: stream.limitation, targetBitrate: stream.targetBitrate };
				});
				const encodings = sender.getParameters().encodings.map(e => ({ rid: e.rid ?? null, active: e.active !== false }));
				done(JSON.stringify({ layers, encodings, availableOutgoingBitrate: second.available }));
			})().catch(e => done(JSON.stringify({ error: String(e) })));
			""";

	/**
	 * Reads what the Android app encodes of the given simulcast layer (rid, null
	 * with SVC) of its camera: the outbound layers of its status two seconds apart
	 * (the apps read their stats every second). With SVC, or without a layer of
	 * that rid, the layer is any one at least as wide as asked
	 */
	private static PublisherLayerReader androidAppLayer(OpenViduAndroidAppUser android, String rid) {
		return width -> {
			final JsonObject first = android.getStatus();
			Thread.sleep(2000);
			final JsonObject second = android.getStatus();
			final Map<String, Long> framesBefore = new LinkedHashMap<>();
			for (JsonElement element : OpenViduAndroidAppUser.localVideoLayers(first)) {
				final JsonObject layer = element.getAsJsonObject();
				framesBefore.put(String.valueOf(stringOrNull(layer, "rid")), longOrZero(layer, "framesEncoded"));
			}
			final JsonArray layers = OpenViduAndroidAppUser.localVideoLayers(second);
			boolean named = false, sending = false, enabled = true;
			for (JsonElement element : layers) {
				named |= rid != null && rid.equals(stringOrNull(element.getAsJsonObject(), "rid"));
			}
			for (JsonElement element : layers) {
				final JsonObject layer = element.getAsJsonObject();
				final String layerRid = stringOrNull(layer, "rid");
				final boolean isLayer = !named || rid.equals(layerRid);
				final Long before = framesBefore.get(String.valueOf(layerRid));
				final long newFrames = before == null ? 0 : longOrZero(layer, "framesEncoded") - before;
				sending |= isLayer && longOrZero(layer, "width") >= width && newFrames > 0;
				if (named && rid.equals(layerRid) && layer.has("active") && layer.get("active").isJsonPrimitive()) {
					enabled = layer.get("active").getAsBoolean();
				}
			}
			return new PublisherLayer(sending, enabled, layers.toString());
		};
	}

	private static long longOrZero(JsonObject json, String field) {
		return (json == null || !json.has(field) || json.get(field).isJsonNull()) ? 0 : json.get(field).getAsLong();
	}

	/** The seconds since the given instant, for the logs of a wait: how close it came to its timeout */
	private static String secondsSince(long startMillis) {
		return String.format("%.1f s", (System.currentTimeMillis() - startMillis) / 1000d);
	}

	private static String browserName(OpenViduTestappUser user) {
		return ((RemoteWebDriver) user.getDriver()).getCapabilities().getBrowserName();
	}

}
