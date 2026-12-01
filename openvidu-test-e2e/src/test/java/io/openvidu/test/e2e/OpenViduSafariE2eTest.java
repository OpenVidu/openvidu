package io.openvidu.test.e2e;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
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
import org.springframework.test.context.junit.jupiter.SpringExtension;

import livekit.LivekitModels.ParticipantInfo;
import livekit.LivekitModels.TrackInfo;
import livekit.LivekitModels.VideoLayer;
import livekit.LivekitModels.VideoQuality;

/**
 * E2E tests of openvidu-testapp in Safari, in the same Room as the testapp in
 * Chrome.
 *
 * Kept apart from {@link OpenViduTestAppE2eTest} because they only run on a
 * Mac, where they are skipped otherwise: Safari has no container image, so the
 * tests drive the Safari of the machine they run on, and Chrome runs there too
 * (no REMOTE_URL_CHROME). The Mac must allow remote automation ("sudo
 * safaridriver --enable"), and the testapp must be served over plain http
 * (-DAPP_URL=http://localhost:4200/), because Safari accepts no insecure
 * certificate. Run them with {@code mvn -Dtest=OpenViduSafariE2eTest test}.
 *
 * Safari runs one WebDriver session at a time, so each test has one Safari
 * participant. It captures from the mock camera and microphone that Safari
 * gives a WebDriver session: a moving pattern and beeps, as the fake devices of
 * Chrome.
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
	private static final String SAFARI = "SafariUser";
	private static final String CHROME = "ChromeUser";

	// Each browser has a single testapp instance
	private static final String INSTANCE = "#openvidu-instance-0";
	private static final By REMOTE_VIDEO = By.cssSelector(INSTANCE + " video.remote");

	private OpenViduTestappUser safari;
	private OpenViduTestappUser chrome;

	// These tests cannot be reproduced without a Mac: a failed one leaves pictures
	// of the screen and of both pages, taken before the browsers are closed
	private static final Path SCREENSHOTS_DIR = Path.of("target", "safari-screenshots").toAbsolutePath();

	@RegisterExtension
	final TestExecutionExceptionHandler screenshotsOfFailedTest = (context, throwable) -> {
		this.saveScreenshots(context.getRequiredTestMethod().getName());
		throw throwable;
	};

	@BeforeAll()
	protected static void setupAll() throws Exception {
		loadEnvironmentVariables();
		setUpLiveKitClient();
	}

	@BeforeEach()
	protected void setupEach() {
		safari = null;
		chrome = null;
		this.closeAllRooms(LK);
	}

	@AfterEach()
	protected void finishEach() {
		this.closeAllRooms(LK);
	}

	/**
	 * Safari and Chrome join a Room with a single peer connection each,
	 * livekit-client's default, publishing a camera and a microphone. Each plays
	 * the video and the audio of the other, data messages go both ways, both mute
	 * and unmute, and the server API lists them and removes the Safari one.
	 */
	@Test
	@DisplayName("Safari and Chrome with a single peer connection")
	void safariSinglePeerConnectionTest() throws Exception {
		log.info("Safari and Chrome with a single peer connection");
		this.safariAndChrome(true);
	}

	/** The same with two peer connections each: every participant unticks the option. */
	@Test
	@DisplayName("Safari and Chrome with two peer connections")
	void safariTwoPeerConnectionsTest() throws Exception {
		log.info("Safari and Chrome with two peer connections");
		this.safariAndChrome(false);
	}

	private void safariAndChrome(boolean single) throws Exception {
		this.joinSafariAndChrome(single, null);
		this.assertMediaBothWays("video/VP8");

		// Data messages: a reliable and a lossy one each way
		this.waitAndClick(safari, INSTANCE + " .message-reliable-btn");
		chrome.getEventManager().waitUntilEventReaches(0, "dataReceived", "RoomEvent", 1);
		this.waitAndClick(safari, INSTANCE + " .message-lossy-btn");
		chrome.getEventManager().waitUntilEventReaches(0, "dataReceived", "RoomEvent", 2);
		this.waitAndClick(chrome, INSTANCE + " .message-reliable-btn");
		safari.getEventManager().waitUntilEventReaches(0, "dataReceived", "RoomEvent", 1);
		this.waitAndClick(chrome, INSTANCE + " .message-lossy-btn");
		safari.getEventManager().waitUntilEventReaches(0, "dataReceived", "RoomEvent", 2);

		// Safari mutes and unmutes its camera and then its microphone
		final String camera = INSTANCE + " " + LOCAL_CAMERA_TRACK + " .mute-unmute-video";
		this.waitAndClick(safari, camera);
		chrome.getEventManager().waitUntilEventReaches(0, "trackMuted", "RoomEvent", 1);
		this.waitAndClick(safari, camera);
		chrome.getEventManager().waitUntilEventReaches(0, "trackUnmuted", "RoomEvent", 1);
		this.waitUntilSubscriberFramesDecodedIncrease(chrome, chrome.getDriver().findElement(REMOTE_VIDEO));
		this.setMicrophoneEnabled(safari, false);
		chrome.getEventManager().waitUntilEventReaches(0, "trackMuted", "RoomEvent", 2);
		this.setMicrophoneEnabled(safari, true);
		chrome.getEventManager().waitUntilEventReaches(0, "trackUnmuted", "RoomEvent", 2);
		this.waitUntilRemoteAudioIsAudible(chrome, SAFARI);

		// And Chrome does the same
		this.waitAndClick(chrome, camera);
		safari.getEventManager().waitUntilEventReaches(0, "trackMuted", "RoomEvent", 1);
		this.waitAndClick(chrome, camera);
		safari.getEventManager().waitUntilEventReaches(0, "trackUnmuted", "RoomEvent", 1);
		this.waitUntilSubscriberFramesDecodedIncrease(safari, safari.getDriver().findElement(REMOTE_VIDEO));
		this.setMicrophoneEnabled(chrome, false);
		safari.getEventManager().waitUntilEventReaches(0, "trackMuted", "RoomEvent", 2);
		this.setMicrophoneEnabled(chrome, true);
		safari.getEventManager().waitUntilEventReaches(0, "trackUnmuted", "RoomEvent", 2);
		this.waitUntilRemoteAudioIsAudible(safari, CHROME);

		// The server API lists both participants, with two tracks each, and removes
		// the Safari one
		List<ParticipantInfo> participants = LK.listParticipants(ROOM).execute().body();
		Assertions.assertNotNull(participants, "Could not list the participants of " + ROOM);
		Assertions.assertEquals(List.of(CHROME, SAFARI),
				participants.stream().map(ParticipantInfo::getIdentity).sorted().toList(),
				"Wrong participants in " + ROOM);
		for (ParticipantInfo participant : participants) {
			Assertions.assertEquals(2, participant.getTracksCount(),
					"Wrong number of tracks of " + participant.getIdentity());
		}
		LK.removeParticipant(ROOM, SAFARI).execute();
		safari.getEventManager().waitUntilEventReaches(0, "disconnected", "RoomEvent", 1);
		chrome.getEventManager().waitUntilEventReaches(0, "participantDisconnected", "RoomEvent", 1);

		gracefullyLeaveParticipants(chrome, 1);
	}

	/**
	 * Both publish their camera with simulcast, and each asks for the lowest layer
	 * of the other's video and then for the highest again: Safari as the publisher
	 * of the layers and as the subscriber that switches between them.
	 */
	@Test
	@DisplayName("Safari and Chrome: simulcast layers")
	void safariSimulcastTest() throws Exception {
		log.info("Safari and Chrome: simulcast layers");
		this.joinSafariAndChrome(true, null);
		this.assertMediaBothWays("video/VP8");

		this.switchSimulcastLayers(chrome, SAFARI);
		this.switchSimulcastLayers(safari, CHROME);

		gracefullyLeaveParticipants(safari, 1);
		gracefullyLeaveParticipants(chrome, 1);
	}

	/**
	 * What makes a single peer connection renegotiate, where the client makes
	 * every offer: each participant unpublishes its camera and publishes one
	 * again, a new track for the other, and unsubscribes from a video and
	 * subscribes to it again. Then Safari loses its signal connection and resumes
	 * the session, and media keeps flowing both ways.
	 */
	@Test
	@DisplayName("Safari and Chrome: renegotiation and reconnection")
	void safariRenegotiationAndReconnectionTest() throws Exception {
		log.info("Safari and Chrome: renegotiation and reconnection");
		this.joinSafariAndChrome(true, null);
		this.assertMediaBothWays("video/VP8");

		// Safari unpublishes its camera and publishes one again
		this.unpublishCamera(safari, 0, 1);
		chrome.getEventManager().waitUntilEventReaches(0, "trackUnpublished", "RoomEvent", 1);
		this.publishCamera(safari, 0, 3);
		chrome.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 3);
		this.waitUntilSubscriberDecodes(chrome, 0, "video/VP8");

		// And Chrome does the same
		this.unpublishCamera(chrome, 0, 1);
		safari.getEventManager().waitUntilEventReaches(0, "trackUnpublished", "RoomEvent", 1);
		this.publishCamera(chrome, 0, 3);
		safari.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 3);
		this.waitUntilSubscriberDecodes(safari, 0, "video/VP8");

		// Safari unsubscribes from Chrome's video and subscribes to it again
		this.waitAndClick(safari, INSTANCE + " .toggle-video-subscribed");
		safari.getEventManager().waitUntilEventReaches(0, "trackUnsubscribed", "ParticipantEvent", 2);
		this.waitAndClick(safari, INSTANCE + " .toggle-video-subscribed");
		safari.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 4);
		this.waitUntilSubscriberDecodes(safari, 0, "video/VP8");

		// Safari loses its signal connection and resumes the session
		this.simulateScenario(safari, 0, "signal-reconnect", 1);
		this.assertPeerConnections(safari, 0, true);
		this.assertMediaBothWays("video/VP8");

		gracefullyLeaveParticipants(safari, 1);
		gracefullyLeaveParticipants(chrome, 1);
	}

	/** Both publish H.264, the codec Safari encodes and decodes in hardware. */
	@Test
	@DisplayName("Safari and Chrome: H.264")
	void safariH264Test() throws Exception {
		log.info("Safari and Chrome: H.264");
		this.joinSafariAndChrome(true, "h264");
		this.assertMediaBothWays("video/H264");

		for (String identity : List.of(SAFARI, CHROME)) {
			Assertions.assertEquals("video/h264",
					this.getPublishedVideoTrackInfo(ROOM, identity).getMimeType().toLowerCase(),
					"Codec of the video published by " + identity);
		}

		gracefullyLeaveParticipants(safari, 1);
		gracefullyLeaveParticipants(chrome, 1);
	}

	/**
	 * Safari and Chrome join the Room, each publishing a camera with simulcast and
	 * a microphone and subscribed to the other, without dynacast or adaptive
	 * stream, with a single peer connection or with two. With a codec, both
	 * publish their video with it and without a backup codec.
	 */
	private void joinSafariAndChrome(boolean single, String codec) throws Exception {
		safari = setupBrowserAndConnectToOpenViduTestapp("safari");
		chrome = setupBrowserAndConnectToOpenViduTestapp("chrome");
		for (OpenViduTestappUser user : List.of(safari, chrome)) {
			this.addPublisher(user, true, true, false, false, true, true, null, null, null);
			if (codec != null) {
				this.forceCodec(user, 0, codec);
			}
			if (!single) {
				this.disableSinglePeerConnection(user, 0);
			}
			// The default name, TestParticipant0, would be the same in both browsers
			WebElement name = user.getDriver().findElement(By.id("participant-name-input-0"));
			name.clear();
			name.sendKeys(user == safari ? SAFARI : CHROME);
		}
		this.waitAndClick(safari, INSTANCE + " .connect-btn");
		safari.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 2);
		this.waitAndClick(chrome, INSTANCE + " .connect-btn");
		chrome.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 2);
		safari.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 2);
		this.assertPeerConnections(safari, 0, single);
		this.assertPeerConnections(chrome, 0, single);
	}

	/** Each plays the video of the other, with the given codec, and hears it. */
	private void assertMediaBothWays(String codec) throws Exception {
		this.waitUntilSubscriberDecodes(chrome, 0, codec);
		this.waitUntilSubscriberDecodes(safari, 0, codec);
		this.waitUntilRemoteAudioIsAudible(chrome, SAFARI);
		this.waitUntilRemoteAudioIsAudible(safari, CHROME);
	}

	private void saveScreenshots(String test) {
		try {
			Files.createDirectories(SCREENSHOTS_DIR);
			// The whole screen, with any dialog of the system or of a browser
			new ProcessBuilder("screencapture", "-x", SCREENSHOTS_DIR.resolve(test + "-screen.png").toString())
					.inheritIO().start().waitFor(15, TimeUnit.SECONDS);
		} catch (Exception e) {
			log.warn("Could not capture the screen: {}", e.getMessage());
		}
		for (OpenViduTestappUser user : Arrays.asList(safari, chrome)) {
			if (user == null) {
				continue;
			}
			final String browser = user == safari ? "safari" : "chrome";
			try {
				Files.write(SCREENSHOTS_DIR.resolve(test + "-" + browser + ".png"),
						((TakesScreenshot) user.getDriver()).getScreenshotAs(OutputType.BYTES));
			} catch (Exception e) {
				log.warn("Could not take a screenshot of {}: {}", browser, e.getMessage());
			}
		}
		log.info("Screenshots of the failed test {} saved in {}", test, SCREENSHOTS_DIR);
	}

	private void setMicrophoneEnabled(OpenViduTestappUser user, boolean enabled) {
		((JavascriptExecutor) user.getDriver())
				.executeScript("window['room_0'].localParticipant.setMicrophoneEnabled(arguments[0]);", enabled);
	}

	/**
	 * The subscriber asks for the LOW layer of the publisher's camera and gets a
	 * video as wide as the server says that layer is, then asks for HIGH and gets
	 * a wider one. Not the width of the highest layer: a publisher short of CPU
	 * stops encoding it.
	 */
	private void switchSimulcastLayers(OpenViduTestappUser subscriber, String publisher) throws Exception {
		final TrackInfo track = this.getPublishedVideoTrackInfo(ROOM, publisher);
		final List<VideoLayer> layers = track.getCodecs(0).getLayersList();
		Assertions.assertTrue(layers.size() >= 2, "Simulcast layers of the camera of " + publisher + ": " + layers);
		final int low = layers.stream().filter(layer -> layer.getQuality() == VideoQuality.LOW)
				.mapToInt(VideoLayer::getWidth).findFirst().orElseThrow();
		final WebElement video = subscriber.getDriver().findElement(REMOTE_VIDEO);
		this.selectSubscriberVideoQuality(subscriber, INSTANCE, "LOW");
		this.waitUntilSubscriberFrameWidthIs(subscriber, video, low);
		this.selectSubscriberVideoQuality(subscriber, INSTANCE, "HIGH");
		final int[] width = { low };
		this.waitUntilAux(subscriber, video, () -> {
			width[0] = this.getSubscriberVideoFrameWidth(subscriber, video);
			return width[0] > low;
		}, () -> "Timeout waiting for a layer of the camera of " + publisher + " wider than the lowest (" + low
				+ " pixels). Last frame width: " + width[0]);
		log.info("Switched from the {} pixel wide layer of the camera of {} to the {} pixel wide one", low, publisher,
				width[0]);
	}

}
