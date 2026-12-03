package io.openvidu.test.e2e;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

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
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.OutputType;
import org.openqa.selenium.TakesScreenshot;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import livekit.LivekitModels.ParticipantInfo;
import livekit.LivekitModels.VideoLayer;
import livekit.LivekitModels.VideoQuality;

/**
 * E2E tests of openvidu-testapp in Safari: two participants of a Room, each a
 * testapp instance of the same Safari window.
 *
 * Kept apart from {@link OpenViduTestAppE2eTest} because they only run on a
 * Mac, where they are skipped otherwise: Safari has no container image, so the
 * tests drive the Safari of the machine they run on. The Mac must allow remote
 * automation ("sudo safaridriver --enable"), and the testapp must be served
 * over plain http (-DAPP_URL=http://localhost:4200/), because Safari accepts no
 * insecure certificate. Run them with
 * {@code mvn -Dtest=OpenViduSafariE2eTest test}.
 *
 * Both participants are in Safari, and not one in Chrome, for two reasons.
 * Safari runs one WebDriver session at a time, so a test has a single Safari
 * window. And on the macOS runners of CI the server is in a virtual machine,
 * part of the local network for macOS, which asks in a dialog whether an
 * application that is not Apple's may reach it: nobody answers it there, so
 * another browser never connects its media, and the dialog stays over every
 * window. What these tests are for is Safari against the server, as a
 * publisher and as a subscriber, and that needs no other browser.
 *
 * Safari captures from the mock camera and microphone it gives a WebDriver
 * session: a moving pattern and beeps, as the fake devices of Chrome.
 *
 * The tests are short on purpose. In CI they run against a server in
 * evaluation mode, which closes a Room 5 minutes after it is created, and on a
 * machine that emulates the server's CPU: they check that Safari connects,
 * negotiates and plays in both directions, not the quality of the media.
 */
@Tag("e2e")
@DisplayName("E2E tests for Safari")
@ExtendWith(SpringExtension.class)
@EnabledOnOs(OS.MAC)
public class OpenViduSafariE2eTest extends AbstractOpenViduTestappE2eTest {

	private static final String ROOM = "TestRoom"; // The testapp's default Room
	// The default names of the two testapp instances
	private static final String[] PARTICIPANT = { "TestParticipant0", "TestParticipant1" };

	// A video that keeps decoding new frames at this rate is playing: a frozen one
	// decodes none. Not MIN_FRAMES_DECODED_FPS: against the emulated server of CI a
	// video now and then plays at 1 or 2 frames per second for its first seconds
	private static final long SAFARI_MIN_VIDEO_FPS = 1;

	// These tests cannot be reproduced without a Mac: a failed one leaves pictures
	// of the screen and of the page, taken before Safari is closed
	private static final Path SCREENSHOTS_DIR = Path.of("target", "safari-screenshots").toAbsolutePath();

	private OpenViduTestappUser safari;

	// Whether a participant has already published in this run (see warmUpServer)
	private static boolean serverWarmedUp = false;

	@RegisterExtension
	final TestExecutionExceptionHandler evidenceOfFailedTest = (context, throwable) -> {
		this.saveScreenshots(context.getRequiredTestMethod().getName());
		throw throwable;
	};

	@BeforeAll()
	protected static void setupAll() throws Exception {
		loadEnvironmentVariables();
		setUpLiveKitClient();
	}

	@BeforeEach()
	protected void setupEach() throws Exception {
		safari = null;
		this.closeAllRooms(LK);
		if (!serverWarmedUp) {
			this.warmUpServer();
			serverWarmedUp = true;
		}
	}

	@AfterEach()
	protected void finishEach() {
		this.closeAllRooms(LK);
	}

	/**
	 * Two Safari participants join a Room with a single peer connection each,
	 * livekit-client's default, publishing a camera and a microphone. Each plays
	 * the video and the audio of the other, data messages go both ways, both mute
	 * and unmute, and the server API lists them and removes one.
	 */
	@Test
	@DisplayName("Safari with a single peer connection")
	void safariSinglePeerConnectionTest() throws Exception {
		log.info("Safari with a single peer connection");
		this.mediaDataAndMute(true);
	}

	/** The same with two peer connections each: both participants untick the option. */
	@Test
	@DisplayName("Safari with two peer connections")
	void safariTwoPeerConnectionsTest() throws Exception {
		log.info("Safari with two peer connections");
		this.mediaDataAndMute(false);
	}

	private void mediaDataAndMute(boolean single) throws Exception {
		this.joinTwoParticipants(single, null);
		this.assertMediaBothWays("video/VP8");

		// Data messages: a reliable and a lossy one each way
		this.waitAndClick(safari, instance(0) + " .message-reliable-btn");
		safari.getEventManager().waitUntilEventReaches(1, "dataReceived", "RoomEvent", 1);
		this.waitAndClick(safari, instance(0) + " .message-lossy-btn");
		safari.getEventManager().waitUntilEventReaches(1, "dataReceived", "RoomEvent", 2);
		this.waitAndClick(safari, instance(1) + " .message-reliable-btn");
		safari.getEventManager().waitUntilEventReaches(0, "dataReceived", "RoomEvent", 1);
		this.waitAndClick(safari, instance(1) + " .message-lossy-btn");
		safari.getEventManager().waitUntilEventReaches(0, "dataReceived", "RoomEvent", 2);

		// Each mutes and unmutes its camera and then its microphone
		for (int publisher = 0; publisher < 2; publisher++) {
			final int subscriber = 1 - publisher;
			// A Room also emits the mute events of its own tracks: count from here
			safari.getEventManager().clearAllCurrentEvents(subscriber);
			final String camera = instance(publisher) + " " + LOCAL_CAMERA_TRACK + " .mute-unmute-video";
			this.waitAndClick(safari, camera);
			safari.getEventManager().waitUntilEventReaches(subscriber, "trackMuted", "RoomEvent", 1);
			this.waitAndClick(safari, camera);
			safari.getEventManager().waitUntilEventReaches(subscriber, "trackUnmuted", "RoomEvent", 1);
			this.waitUntilSubscriberFramesDecodedIncrease(safari, remoteVideo(subscriber), SAFARI_MIN_VIDEO_FPS);
			this.setMicrophoneEnabled(publisher, false);
			safari.getEventManager().waitUntilEventReaches(subscriber, "trackMuted", "RoomEvent", 2);
			this.setMicrophoneEnabled(publisher, true);
			safari.getEventManager().waitUntilEventReaches(subscriber, "trackUnmuted", "RoomEvent", 2);
			this.waitUntilRemoteAudioIsAudible(safari, subscriber, PARTICIPANT[publisher]);
		}

		// The server API lists both participants, with two tracks each, and removes one
		List<ParticipantInfo> participants = LK.listParticipants(ROOM).execute().body();
		Assertions.assertNotNull(participants, "Could not list the participants of " + ROOM);
		Assertions.assertEquals(List.of(PARTICIPANT),
				participants.stream().map(ParticipantInfo::getIdentity).sorted().toList(),
				"Wrong participants in " + ROOM);
		for (ParticipantInfo participant : participants) {
			Assertions.assertEquals(2, participant.getTracksCount(),
					"Wrong number of tracks of " + participant.getIdentity());
		}
		LK.removeParticipant(ROOM, PARTICIPANT[1]).execute();
		safari.getEventManager().waitUntilEventReaches(1, "disconnected", "RoomEvent", 1);
		safari.getEventManager().waitUntilEventReaches(0, "participantDisconnected", "RoomEvent", 1);

		this.leave(0);
	}

	/**
	 * A Safari participant publishes its camera with simulcast and another one,
	 * subscribed to it, asks for its lowest layer and then for the highest again:
	 * Safari as the publisher of the layers and as the subscriber that switches
	 * between them.
	 */
	@Test
	@DisplayName("Safari: simulcast layers")
	void safariSimulcastTest() throws Exception {
		log.info("Safari: simulcast layers");
		this.joinPublisherAndSubscriber(false, false);

		final int low = this.lowestLayerWidth();

		// With no layer asked for, the subscriber gets the highest the server can send it
		this.assertSubscriberGetsHigherLayerIfSent(low, "before asking for any layer");
		this.selectSubscriberVideoQuality(safari, instance(1), "LOW");
		this.waitUntilSubscriberFrameWidthIs(safari, this.remoteVideo(1), low);
		this.selectSubscriberVideoQuality(safari, instance(1), "HIGH");
		this.assertSubscriberGetsHigherLayerIfSent(low, "after asking for HIGH");

		this.leave(1);
		this.leave(0);
	}

	/**
	 * What an application has by default, adaptive stream and dynacast. A Safari
	 * participant publishes its camera with simulcast and dynacast, and another
	 * one subscribes to it with adaptive stream. The video element of the testapp
	 * is small, so the subscriber gets the lowest layer and the server has the
	 * publisher disable the encoding of the highest, which nobody needs. Once the
	 * element is made bigger, the server has the publisher enable it again, and
	 * the subscriber gets the wider layer.
	 */
	@Test
	@DisplayName("Safari: adaptive stream and dynacast")
	void safariAdaptiveStreamAndDynacastTest() throws Exception {
		log.info("Safari: adaptive stream and dynacast");
		this.joinPublisherAndSubscriber(true, true);

		final int low = this.lowestLayerWidth();
		this.waitUntilSubscriberFrameWidthIs(safari, this.remoteVideo(1), low);
		this.waitUntilHighestEncodingIs(false);

		this.changeElementSize(safari, this.remoteVideo(1), 640, 480);
		this.scrollIntoView(this.remoteVideo(1));
		this.waitUntilHighestEncodingIs(true);
		this.assertSubscriberGetsHigherLayerIfSent(low, "after making its video element bigger");

		this.leave(1);
		this.leave(0);
	}

	/**
	 * What makes a single peer connection renegotiate, where the client makes
	 * every offer: a participant unpublishes its camera and publishes one again, a
	 * new track for the other, which then unsubscribes from that video and
	 * subscribes to it again. Then it loses its signal connection and resumes the
	 * session, and media keeps flowing both ways.
	 */
	@Test
	@DisplayName("Safari: renegotiation and reconnection")
	void safariRenegotiationAndReconnectionTest() throws Exception {
		log.info("Safari: renegotiation and reconnection");
		this.joinTwoParticipants(true, null);
		this.assertMediaBothWays("video/VP8");

		// TestParticipant0 unpublishes its camera and publishes one again
		this.unpublishCamera(safari, 0, 1);
		safari.getEventManager().waitUntilEventReaches(1, "trackUnpublished", "RoomEvent", 1);
		this.publishCamera(safari, 0, 3);
		safari.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 3);
		this.waitUntilSubscriberDecodes(safari, 1, "video/VP8", 0, SAFARI_MIN_VIDEO_FPS);

		// TestParticipant1 unsubscribes from that video and subscribes to it again
		this.waitAndClick(safari, instance(1) + " .toggle-video-subscribed");
		safari.getEventManager().waitUntilEventReaches(1, "trackUnsubscribed", "ParticipantEvent", 2);
		this.waitAndClick(safari, instance(1) + " .toggle-video-subscribed");
		safari.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 4);
		this.waitUntilSubscriberDecodes(safari, 1, "video/VP8", 0, SAFARI_MIN_VIDEO_FPS);

		// And loses its signal connection and resumes the session
		this.simulateScenario(safari, 1, "signal-reconnect", 1);
		this.assertPeerConnections(safari, 1, true);
		this.assertMediaBothWays("video/VP8");

		this.leave(1);
		this.leave(0);
	}

	/**
	 * Both publish H.264, the codec Safari encodes and decodes in hardware.
	 *
	 * VP8 and H.264 are the codecs a Safari participant can publish today. Safari
	 * lists VP9 and AV1 too, but the server tells it not to use them, in the
	 * client configuration of its answer to the join (pkg/clientconfiguration,
	 * LiveKit's own rules): no VP9 publication for a Safari above 18.3, no AV1 in
	 * either direction for any Safari. livekit-client then publishes VP8 where it
	 * was asked for VP9. LiveKit has lifted the VP9 rule for livekit-client 2.13.1
	 * and later (livekit/livekit#5171), after its release 1.13.11, which is the
	 * one the server is built on: a VP9 test belongs here once the server has
	 * that change. Safari can already receive VP9, from a publisher that is not
	 * Safari, which these tests do not have.
	 */
	@Test
	@DisplayName("Safari: H.264")
	void safariH264Test() throws Exception {
		log.info("Safari: H.264");
		this.joinTwoParticipants(true, "h264");
		this.assertMediaBothWays("video/H264");

		for (String identity : PARTICIPANT) {
			Assertions.assertEquals("video/h264",
					this.getPublishedVideoTrackInfo(ROOM, identity).getMimeType().toLowerCase(),
					"Codec of the video published by " + identity);
		}

		this.leave(1);
		this.leave(0);
	}

	/**
	 * A participant joins and publishes, in a new Safari each time, until the
	 * server lets it do so in a few seconds. The server of CI runs on an emulated
	 * CPU, where it answers its API minutes before it can serve a participant at
	 * its usual pace: without this, the first tests of a run joined too slowly or
	 * lost their connection.
	 */
	private void warmUpServer() throws Exception {
		final int attempts = 10;
		for (int attempt = 1; attempt <= attempts; attempt++) {
			final OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("safari");
			boolean published = false;
			try {
				this.addPublisher(user, true, true, false, false, true, true, null, null, null);
				this.setConnectionSettings(user);
				this.waitAndClick(user, instance(0) + " .connect-btn");
				user.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 2, 12, false);
				published = true;
			} catch (Exception e) {
				log.info("Warm-up {} of {}: the participant did not publish in time", attempt, attempts);
			} finally {
				this.testappUsers.remove(user);
				this.browserUsers.remove(user.getBrowserUser());
				user.dispose();
				this.closeAllRooms(LK);
			}
			if (published) {
				log.info("Warm-up {} of {}: the participant published", attempt, attempts);
				return;
			}
			Thread.sleep(15000);
		}
		log.warn("No participant published in time during the warm-up: the tests run anyway");
	}

	/**
	 * The server's URL for the testapp: TESTAPP_LIVEKIT_URL, else the one of the
	 * tests. On the macOS runners of CI they differ: the server is in a virtual
	 * machine, whose address Safari reaches, while macOS keeps the JVM of the tests
	 * out of the local network ("No route to host"), so their own calls to the
	 * server API go through a port forwarded to localhost.
	 */
	private static String testappLivekitUrl() {
		return System.getProperty("TESTAPP_LIVEKIT_URL", LIVEKIT_URL);
	}

	private static String instance(int index) {
		return "#openvidu-instance-" + index;
	}

	/** The remote video of the testapp instance, which the page adds a moment after the track is subscribed. */
	private WebElement remoteVideo(int instance) {
		return safari.getWaiter().until(
				ExpectedConditions.presenceOfElementLocated(By.cssSelector(instance(instance) + " video.remote")));
	}

	/**
	 * Two testapp instances of Safari join the Room, each publishing a camera with
	 * simulcast and a microphone and subscribed to the other, without dynacast or
	 * adaptive stream, with a single peer connection or with two. With a codec,
	 * both publish their video with it and without a backup codec.
	 */
	private void joinTwoParticipants(boolean single, String codec) throws Exception {
		safari = setupBrowserAndConnectToOpenViduTestapp("safari");
		for (int i = 0; i < 2; i++) {
			this.addPublisher(safari, true, true, false, false, true, true, null, null, null);
			if (codec != null) {
				this.forceCodec(safari, i, codec);
			}
			if (!single) {
				this.disableSinglePeerConnection(safari, i);
			}
		}
		this.connect(0);
		safari.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 2);
		this.connect(1);
		safari.getEventManager().waitUntilEventReaches(1, "localTrackPublished", "RoomEvent", 2);
		safari.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 2);
		safari.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 2);
		this.assertPeerConnections(safari, 0, single);
		this.assertPeerConnections(safari, 1, single);
	}

	private void connect(int instance) throws Exception {
		this.setConnectionSettings(safari);
		this.waitAndClick(safari, instance(instance) + " .connect-btn");
		safari.getEventManager().waitUntilEventReaches(instance, "connected", "RoomEvent", 1);
	}

	/**
	 * Writes the server's URL, API key and API secret in the page through the page
	 * itself, right before a participant connects, and checks them. The harness
	 * types them when it opens the testapp, and in Safari the API key now and then
	 * is not what it typed by the time a participant connects: the testapp then
	 * signs its token with an API key the server does not know, which answers 401
	 * "invalid API key".
	 */
	private void setConnectionSettings(OpenViduTestappUser user) {
		final String url = testappLivekitUrl();
		final List<?> found = (List<?>) ((JavascriptExecutor) user.getDriver()).executeScript("""
				const set = (id, value) => {
					const input = document.getElementById(id);
					const found = input.value;
					if (found !== value) {
						Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, value);
						input.dispatchEvent(new Event('input', { bubbles: true }));
					}
					if (input.value !== value) {
						throw new Error('Could not set ' + id);
					}
					return found;
				};
				set('livekit-url', arguments[0]);
				const key = set('livekit-api-key', arguments[1]);
				const secret = set('livekit-api-secret', arguments[2]);
				return [null, key, secret === arguments[2]];
				""", url, LIVEKIT_API_KEY, LIVEKIT_API_SECRET);
		if (!LIVEKIT_API_KEY.equals(found.get(1)) || !Boolean.TRUE.equals(found.get(2))) {
			log.warn("The connection settings of the page were not what the harness typed (API key: \"{}\","
					+ " API secret right: {}): they are set now", found.get(1), found.get(2));
		}
	}

	/** Each plays the video of the other, with the given codec, and hears it. */
	private void assertMediaBothWays(String codec) throws Exception {
		for (int subscriber = 0; subscriber < 2; subscriber++) {
			this.waitUntilSubscriberDecodes(safari, subscriber, codec, 0, SAFARI_MIN_VIDEO_FPS);
			this.waitUntilRemoteAudioIsAudible(safari, subscriber, PARTICIPANT[1 - subscriber]);
		}
	}

	private void setMicrophoneEnabled(int instance, boolean enabled) {
		((JavascriptExecutor) safari.getDriver()).executeScript(
				"window['room_' + arguments[0]].localParticipant.setMicrophoneEnabled(arguments[1]);", instance,
				enabled);
	}

	private void leave(int instance) throws Exception {
		this.waitAndClick(safari, instance(instance) + " .disconnect-btn");
		safari.getEventManager().waitUntilEventReaches(instance, "disconnected", "RoomEvent", 1);
	}

	/**
	 * TestParticipant0 publishes a camera with simulcast and a microphone, and
	 * TestParticipant1 only subscribes to them, both with a single peer connection.
	 */
	private void joinPublisherAndSubscriber(boolean dynacast, boolean adaptiveStream) throws Exception {
		safari = setupBrowserAndConnectToOpenViduTestapp("safari");
		this.addPublisher(safari, false, true, dynacast, false, true, true, null, null, null);
		this.addSubscriber(safari, adaptiveStream);
		this.connect(0);
		safari.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 2);
		this.connect(1);
		safari.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 2);
		this.assertPeerConnections(safari, 0, true);
		this.assertPeerConnections(safari, 1, true);
		// Adaptive stream sends nothing to a video element out of the page's view
		this.scrollIntoView(this.remoteVideo(1));
		this.waitUntilSubscriberDecodes(safari, 1, "video/VP8", 0, SAFARI_MIN_VIDEO_FPS);
		this.waitUntilRemoteAudioIsAudible(safari, 1, PARTICIPANT[0]);
	}

	private void scrollIntoView(WebElement element) {
		((JavascriptExecutor) safari.getDriver()).executeScript("arguments[0].scrollIntoView({ block: 'center' });",
				element);
	}

	/** The width of the lowest simulcast layer of the camera of TestParticipant0, as the server has it. */
	private int lowestLayerWidth() throws Exception {
		final List<VideoLayer> layers = this.getPublishedVideoTrackInfo(ROOM, PARTICIPANT[0]).getCodecs(0)
				.getLayersList();
		Assertions.assertTrue(layers.size() >= 2, "Simulcast layers of the camera of " + PARTICIPANT[0] + ": " + layers);
		return layers.stream().filter(layer -> layer.getQuality() == VideoQuality.LOW).mapToInt(VideoLayer::getWidth)
				.findFirst().orElseThrow();
	}

	/**
	 * Waits until the highest simulcast encoding of the camera of TestParticipant0
	 * is enabled, or disabled. Dynacast is the server telling the publisher which
	 * layers somebody needs, and livekit-client enabling only those: this is what
	 * the server asked for, whatever the publisher can afford to send.
	 */
	private void waitUntilHighestEncodingIs(boolean enabled) throws Exception {
		final String script = "const camera = [...window['room_0'].localParticipant.videoTrackPublications.values()][0];"
				+ "const encodings = camera.track.sender.getParameters().encodings;"
				+ "const highest = encodings.find(e => e.rid === 'f') || encodings.find(e => e.rid === 'h');"
				+ "return highest ? highest.active : null;";
		final long deadline = System.currentTimeMillis() + 60000;
		Object active = null;
		while (System.currentTimeMillis() < deadline) {
			active = ((JavascriptExecutor) safari.getDriver()).executeScript(script);
			if (Boolean.valueOf(enabled).equals(active)) {
				log.info("The highest encoding of the camera of {} is {}", PARTICIPANT[0],
						enabled ? "enabled" : "disabled");
				return;
			}
			Thread.sleep(500);
		}
		Assertions.fail("After a minute, the highest encoding of the camera of " + PARTICIPANT[0] + " is "
				+ (active == null ? "missing" : Boolean.TRUE.equals(active) ? "still enabled" : "still disabled")
				+ ". " + this.layerDiagnostics());
	}

	/** Whether TestParticipant0 is sending a layer above the lowest: it encodes frames of it over 3 seconds. */
	private boolean publisherSendsHigherLayer() throws Exception {
		final WebElement camera = safari.getDriver().findElement(By.cssSelector(instance(0) + " video.local"));
		final long before = this.framesEncodedOfHighestLayer(camera);
		Thread.sleep(3000);
		final long after = this.framesEncodedOfHighestLayer(camera);
		this.closeInfoDialog();
		return after > before;
	}

	/**
	 * Frames encoded so far of the highest simulcast layer in the stats of the
	 * camera: "f", else "h" (a 640x480 camera has two layers, "q" and "h"). -1 if
	 * the stats have no layer above the lowest.
	 */
	private long framesEncodedOfHighestLayer(WebElement camera) {
		JsonObject highest = null;
		for (JsonElement layer : this.getLayersAsJsonArray(safari, camera)) {
			final JsonObject stats = layer.getAsJsonObject();
			final String rid = stats.has("rid") && !stats.get("rid").isJsonNull() ? stats.get("rid").getAsString() : "";
			if ("f".equals(rid) || ("h".equals(rid) && highest == null)) {
				highest = stats;
			}
		}
		return highest != null && highest.has("framesEncoded") && !highest.get("framesEncoded").isJsonNull()
				? highest.get("framesEncoded").getAsLong()
				: -1;
	}

	/**
	 * TestParticipant1 must receive the camera of TestParticipant0 wider than its
	 * lowest layer, within a minute, as long as TestParticipant0 sends a wider
	 * one. Against the emulated server of CI, Safari's estimate of the bandwidth
	 * now and then stays near its starting 300 kbps, where it sends its lowest
	 * layer only: there is nothing wider to receive then. That is logged, with
	 * the words the workflow looks for, and not taken as a failure of the server.
	 * Not as wide as the highest layer either: a publisher short of CPU stops
	 * encoding it.
	 */
	private void assertSubscriberGetsHigherLayerIfSent(int low, String when) throws Exception {
		final WebElement video = this.remoteVideo(1);
		final long deadline = System.currentTimeMillis() + 60000;
		int width = low;
		while (System.currentTimeMillis() < deadline
				&& (width = this.getSubscriberVideoFrameWidth(safari, video)) <= low) {
			Thread.sleep(500);
		}
		this.closeInfoDialog();
		if (width > low) {
			log.info("{} receives the camera of {} {} pixels wide {} (lowest layer: {})", PARTICIPANT[1],
					PARTICIPANT[0], width, when, low);
			return;
		}
		if (this.publisherSendsHigherLayer()) {
			Assertions.fail("A minute " + when + ", " + PARTICIPANT[1] + " receives the camera of " + PARTICIPANT[0]
					+ " " + width + " pixels wide, no wider than its lowest layer (" + low + "), although "
					+ PARTICIPANT[0] + " sends a higher one. " + this.layerDiagnostics());
		}
		log.warn("NOT CHECKED on this machine: a layer above the lowest {}. {} sends only its lowest layer. {}", when,
				PARTICIPANT[0], this.layerDiagnostics());
	}

	/**
	 * Why a subscriber may not get a higher layer, as the page knows it: which
	 * encodings the publisher has enabled (dynacast disables the ones nobody
	 * needs), what limits each one and how much the publisher thinks it can send,
	 * and what the subscriber's adaptive stream last asked for.
	 */
	private String layerDiagnostics() {
		final String script = """
				const done = arguments[arguments.length - 1];
				(async () => {
					const out = {};
					const camera = [...window['room_0'].localParticipant.videoTrackPublications.values()][0];
					const sender = camera.track.sender;
					out.encodings = sender.getParameters().encodings.map(e => (e.rid || '-') + ':' + e.active);
					out.sent = [];
					(await sender.getStats()).forEach(s => {
						if (s.type === 'outbound-rtp') {
							out.sent.push((s.rid || '-') + ' limited by ' + s.qualityLimitationReason + ', target '
								+ s.targetBitrate + ', ' + s.framesPerSecond + ' fps');
						}
						if (s.type === 'candidate-pair' && s.availableOutgoingBitrate !== undefined) {
							out.availableOutgoingBitrate = s.availableOutgoingBitrate;
						}
					});
					const remote = window['room_1'].remoteParticipants.get(arguments[0]);
					const publication = remote && [...remote.videoTrackPublications.values()][0];
					const track = publication && publication.videoTrack;
					out.subscriber = publication ? {
						desired: publication.isDesired, enabled: publication.isEnabled,
						quality: publication.videoQuality, dimensions: track && track.lastDimensions,
						visible: track && track.lastVisible,
					} : null;
					return JSON.stringify(out);
				})().then(done, e => done('unavailable: ' + e));
				""";
		try {
			return "Diagnostics: " + ((JavascriptExecutor) safari.getDriver()).executeAsyncScript(script, PARTICIPANT[0]);
		} catch (Exception e) {
			return "Diagnostics: unavailable (" + e.getMessage() + ")";
		}
	}

	private void closeInfoDialog() throws InterruptedException {
		if (!safari.getDriver().findElements(By.cssSelector("#close-dialog-btn")).isEmpty()) {
			this.waitAndClick(safari, "#close-dialog-btn");
			Thread.sleep(300);
		}
	}

	private void saveScreenshots(String test) {
		try {
			Files.createDirectories(SCREENSHOTS_DIR);
			// The whole screen, with any dialog of the system or of Safari
			new ProcessBuilder("screencapture", "-x", SCREENSHOTS_DIR.resolve(test + "-screen.png").toString())
					.inheritIO().start().waitFor(15, TimeUnit.SECONDS);
			if (safari != null) {
				Files.write(SCREENSHOTS_DIR.resolve(test + "-safari.png"),
						((TakesScreenshot) safari.getDriver()).getScreenshotAs(OutputType.BYTES));
			}
			log.info("Screenshots of the failed test {} saved in {}", test, SCREENSHOTS_DIR);
		} catch (Exception e) {
			log.warn("Could not save the screenshots of the failed test {}: {}", test, e.getMessage());
		}
	}

}
