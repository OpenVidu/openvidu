package io.openvidu.test.e2e;

import java.time.Duration;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.junit.jupiter.api.Assertions;
import org.openqa.selenium.WebElement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.appium.java_client.AppiumBy;
import io.appium.java_client.android.AndroidDriver;
import io.openvidu.test.browsers.AndroidAppUser;

/**
 * The Android app of src/test/resources/android-app, driven through Appium: it
 * types the LiveKit URL and token into the app, taps its buttons and reads the
 * JSON status the app shows (see the app's MainActivity#showStatus):
 *
 * <pre>
 * {"state":"CONNECTED", "identity":"...", "error":null, "connectionQuality":"EXCELLENT", "speaking":true,
 *  "activeSpeakers":["..."], "events":{"Connected":1, ...}, "data":[{"from":"...", "topic":"...", "text":"..."}],
 *  "roomMetadata":"...", "localParticipant":{"name":"...", "metadata":"...", "attributes":{...}, "state":"ACTIVE",
 *                                            "canPublish":true, "events":{"LocalTrackPublished":2, ...}},
 *  "remoteEvents":{"<identity>":{"TrackSubscribed":2, ...}, ...},
 *  "local":[{"sid":"TR_...", "kind":"video", "source":"CAMERA", "muted":false, "frames":300, "width":720,
 *            "height":1280, "layers":[{"rid":"f", "active":true, "codec":"video/VP8", ...}, ...]},
 *           {"sid":"TR_...", "kind":"audio", "source":"MICROPHONE", "muted":false, "samples":96000, "level":5792}],
 *  "remote":[{"identity":"...", "connectionQuality":"EXCELLENT", "speaking":false, "name":"...", "metadata":"...",
 *    "attributes":{...}, "state":"ACTIVE", "tracks":[
 *    {"sid":"TR_...", "kind":"video", ..., "subscribed":true, "streamState":"ACTIVE", "frames":120,
 *     "width":640, "height":360, "codec":"video/VP8", "decoder":"libvpx",
 *     "inbound":{"ssrc":..., "packetsReceived":..., "framesDecoded":..., "frameWidth":..., ...},
 *     "events":{"VisibilityChanged":1, ...}, "visible":true, "viewSize":"420x236"},
 *    {"sid":"TR_...", "kind":"audio", ..., "subscribed":true, "samples":96000, "level":3000}]}]}
 * </pre>
 *
 * "frames" and "samples" count what each local track captured and what the app
 * decoded from each remote track, "level" is the RMS of the 16-bit audio samples
 * of the last complete window of about 2 s, and "layers" and "inbound" come from
 * the WebRTC stats of the app's publisher and subscriber (see
 * {@link #localVideoLayers} and {@link #remoteVideoInbound}). Each "events"
 * counts by name the events the app received: Room events at the top, the
 * participant events of the local participant, and the track events of each
 * remote video, whose last ones give "visible" and "viewSize" (the size of its
 * views). "remoteEvents" counts the participant events of each remote
 * participant, by identity, also after it left.
 *
 * Or the simplest app of the React Native SDK or the Flutter SDK
 * (src/test/resources/react-native-app, flutter-app), with the views "url",
 * "token", "connect", "disconnect", "send_data", "camera", "microphone",
 * "large_videos", "show_videos" and "status". Both create their Room with
 * adaptive stream and dynacast, as the native app does, and publish with their
 * SDK's defaults (VP8 with simulcast). Their status has the same fields as the
 * native app's, with the name of the SDK, but fewer: no counters of the app's
 * own audio and video processing ("frames", "samples", "level"...), which those
 * SDKs do not give, no speakers and no participant or track events, and of the
 * Room events only ConnectionQualityChanged, Reconnecting (the start of a resume
 * or of a full reconnection, which the native SDK reports as one event) and
 * Reconnected. What the app receives comes from the WebRTC stats only, as in the
 * browsers:
 *
 * <pre>
 * {"sdk":"flutter", "state":"CONNECTED", "identity":"...", "error":null, "connectionQuality":"EXCELLENT",
 *  "events":{"ConnectionQualityChanged":1, "Reconnecting":1, "Reconnected":1},
 *  "local":[{"sid":"TR_...", "kind":"video", "source":"CAMERA", "muted":false,
 *            "layers":[{"rid":"f", "active":true, "codec":"video/VP8", ...}, ...]}, ...],
 *  "remote":[{"identity":"...", "connectionQuality":"EXCELLENT", "tracks":[{"sid":"TR_...", "kind":"video",
 *    "source":"CAMERA", "muted":false, "subscribed":true, "inbound":{"codec":"video/VP8", "packetsReceived":...,
 *    "framesDecoded":..., "frameWidth":..., "frameHeight":..., "decoderImplementation":"libvpx", ...}},
 *    {"sid":"TR_...", "kind":"audio", ..., "inbound":{"codec":"audio/opus", "packetsReceived":...,
 *    "totalSamplesDuration":..., "totalAudioEnergy":..., "audioLevel":..., ...}}]}],
 *  "data":[{"from":"...", "topic":"...", "text":"..."}]}
 * </pre>
 */
public class OpenViduAndroidAppUser {

	private static final Logger log = LoggerFactory.getLogger(OpenViduAndroidAppUser.class);

	private static final long POLL_INTERVAL_MILLIS = 500;

	/** How long {@link #setSwitch} waits for a switch to show the state it was clicked into */
	private static final long SWITCH_WAIT_MILLIS = 3000;

	private static final long SWITCH_POLL_INTERVAL_MILLIS = 200;

	/** How many times one wait starts again after a loss of the emulator's network */
	private static final int MAX_WAIT_RESTARTS = 2;

	private final AndroidAppUser appUser;
	private final OpenViduTestE2e.AndroidApp app;
	private Supplier<String> networkChange = () -> null;

	/** The native app */
	public OpenViduAndroidAppUser(AndroidAppUser appUser) {
		this(appUser, OpenViduTestE2e.AndroidApp.NATIVE);
	}

	public OpenViduAndroidAppUser(AndroidAppUser appUser, OpenViduTestE2e.AndroidApp app) {
		this.appUser = appUser;
		this.app = app;
	}

	public AndroidDriver getDriver() {
		return this.appUser.getAndroidDriver();
	}

	/**
	 * How {@link #waitUntilStatus} tells that the emulator lost its network: the
	 * supplier says how the emulator's network changed since it last asked (see
	 * OpenViduTestE2e#androidNetworkChange), or gives null if it did not
	 */
	public void setNetworkChangeCheck(Supplier<String> networkChange) {
		this.networkChange = networkChange;
	}

	/** The app: the native one, or the React Native or Flutter one */
	public OpenViduTestE2e.AndroidApp app() {
		return this.app;
	}

	/**
	 * Sets the publishing options, types the LiveKit URL and the access token and
	 * taps "Connect". The app then publishes its camera with the given video codec
	 * ("vp8", "h264", "vp9" or "av1"; VP9 and AV1 with SVC, L3T3_KEY; null for the
	 * SDK's default, VP8) and its microphone.
	 */
	public void connect(String livekitUrl, String token, String videoCodec, boolean simulcast) {
		this.type("codec", videoCodec);
		this.setSwitch("simulcast", simulcast);
		this.connect(livekitUrl, token);
	}

	/**
	 * Types the LiveKit URL and the access token and taps "Connect": the app then
	 * publishes its camera and its microphone with the SDK's default options, and
	 * the native app with those it has set
	 */
	public void connect(String livekitUrl, String token) {
		this.type("url", livekitUrl);
		this.type("token", token);
		this.tap("connect");
	}

	/** Taps "Disconnect" */
	public void disconnect() {
		this.tap("disconnect");
	}

	/**
	 * Turns a switch of the app on or off, and checks that it is. The switches:
	 * "simulcast" and "test_tone" (the tone the app mixes into its microphone audio,
	 * as the fake microphone of a browser produces one) apply when connecting, in
	 * the native app only; "camera" and "microphone" mute and unmute the published
	 * tracks; and "large_videos" (320x180 dp instead of 160x90 dp) and "show_videos"
	 * resize and hide the remote videos, which adaptive stream follows.
	 */
	public void setSwitch(String id, boolean on) {
		WebElement view = this.view(id);
		if (Boolean.parseBoolean(view.getAttribute("checked")) == on) {
			return;
		}
		view.click();
		// Flutter updates the semantics tree that UiAutomator2 reads on its next frame, so right after the click
		// the switch may still show its old state. Wait for the new one, and never click again: a second click on
		// a switch whose new state is only late to show would turn it back
		final long start = System.currentTimeMillis();
		String checked = this.view(id).getAttribute("checked");
		while (!String.valueOf(on).equals(checked) && System.currentTimeMillis() - start < SWITCH_WAIT_MILLIS) {
			try {
				Thread.sleep(SWITCH_POLL_INTERVAL_MILLIS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
			checked = this.view(id).getAttribute("checked");
			if (String.valueOf(on).equals(checked)) {
				log.info("Switch {} of the {} app showed it is {} {} ms after the click", id, this.app, on ? "on" : "off",
						System.currentTimeMillis() - start);
			}
		}
		Assertions.assertEquals(String.valueOf(on), checked, "Could not turn " + (on ? "on" : "off") + " switch " + id
				+ " of the Android app: " + SWITCH_WAIT_MILLIS + " ms after the click it still shows the old state");
	}

	/** Taps a button of the app: "connect", "disconnect" or "send_data" */
	public void tap(String id) {
		WebElement view = this.view(id);
		if (this.app == OpenViduTestE2e.AndroidApp.FLUTTER) {
			// The node of the identifier wraps the button's own, which takes the tap
			view = view.findElement(AppiumBy.className("android.widget.Button"));
		}
		view.click();
	}

	public JsonObject getStatus() {
		WebElement status = this.view("status");
		// Flutter gives the text of a widget as the description of its node
		String json = this.app == OpenViduTestE2e.AndroidApp.FLUTTER ? status.getAttribute("content-desc")
				: status.getText();
		return JsonParser.parseString(json).getAsJsonObject();
	}

	/**
	 * Waits until the app's status fulfils the condition and returns it. Fails
	 * after the timeout, quoting the last status.
	 *
	 * If the app reconnects during the wait (its Reconnecting events grow) because
	 * the emulator lost its network, the wait starts again once the app is
	 * connected, up to {@link #MAX_WAIT_RESTARTS} times, and {@link AndroidResults}
	 * lists it. With no airplane mode, the emulator's Wi-Fi went down for 19 s in
	 * CI run 47548732714 (the Flutter app's packets failed with ENETUNREACH, and
	 * Android brought the Wi-Fi back as a new network): the app joined again 13 s
	 * before the wait for its dynacast layers ran out, too soon for the server to
	 * pause them. A reconnection while the emulator kept its network does not
	 * extend the wait: that is for the test to catch.
	 */
	public JsonObject waitUntilStatus(String description, Predicate<JsonObject> condition, Duration timeout)
			throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeout.toMillis();
		String lastStatus = "none";
		RuntimeException lastError = null;
		long reconnections = -1;
		boolean reconnected = false;
		int restarts = 0;
		while (true) {
			try {
				JsonObject status = this.getStatus();
				lastStatus = status.toString();
				lastError = null;
				final long count = eventCount(status, "Reconnecting");
				reconnected |= reconnections >= 0 && count > reconnections;
				reconnections = count;
				if (condition.test(status)) {
					return status;
				}
				if (reconnected && "CONNECTED".equals(state(status))) {
					reconnected = false;
					final String change = restarts < MAX_WAIT_RESTARTS ? this.networkChange.get() : null;
					if (change != null) {
						restarts++;
						deadline = System.currentTimeMillis() + timeout.toMillis();
						final String what = "the " + this.app + " app reconnected while the test waited for "
								+ description + ", because the emulator lost its network (" + change
								+ "), and the wait started again";
						log.warn("{}", what);
						AndroidResults.networkOutage(what);
					}
				}
			} catch (RuntimeException e) {
				// Not yet: the status is not JSON until the app writes its first one, half a
				// second after starting, and the condition may look for what it lacks yet
				lastError = e;
			}
			if (System.currentTimeMillis() > deadline) {
				Assertions.fail(this.app + " app: timeout after " + timeout.toSeconds() + " s waiting for " + description
						+ ". Last status: " + lastStatus + (lastError == null ? "" : ". Last error: " + lastError),
						lastError);
			}
			Thread.sleep(POLL_INTERVAL_MILLIS);
		}
	}

	/** How many times the app received the Room event of that name, as its status counts them */
	public static long eventCount(JsonObject status, String event) {
		JsonObject events = status.getAsJsonObject("events");
		return events != null && events.has(event) ? events.get(event).getAsLong() : 0;
	}

	public static String state(JsonObject status) {
		return status.get("state").getAsString();
	}

	/** The local track of the given kind ("audio" or "video"), or null */
	public static JsonObject localTrack(JsonObject status, String kind) {
		for (JsonElement track : status.getAsJsonArray("local")) {
			if (kind.equals(track.getAsJsonObject().get("kind").getAsString())) {
				return track.getAsJsonObject();
			}
		}
		return null;
	}

	/**
	 * The outbound video layers of the local camera track, as the app's WebRTC
	 * stats give them: one per simulcast layer ("rid" q, h and f), or one with SVC.
	 * Each with "active", "codec", "scalabilityMode", "encoder", "width", "height",
	 * "framesEncoded", "fps" and "limitation".
	 */
	public static JsonArray localVideoLayers(JsonObject status) {
		JsonObject video = localTrack(status, "video");
		return (video == null || !video.has("layers")) ? new JsonArray() : video.getAsJsonArray("layers");
	}

	/**
	 * The remote participant, with its "identity", "connectionQuality", "speaking"
	 * and "tracks", or null
	 */
	public static JsonObject remoteParticipant(JsonObject status, String identity) {
		for (JsonElement participant : status.getAsJsonArray("remote")) {
			JsonObject p = participant.getAsJsonObject();
			if (!p.get("identity").isJsonNull() && identity.equals(p.get("identity").getAsString())) {
				return p;
			}
		}
		return null;
	}

	/** The local participant, with its "name", "metadata", "attributes", "state", "canPublish" and "events" */
	public static JsonObject localParticipant(JsonObject status) {
		return status.getAsJsonObject("localParticipant");
	}

	/**
	 * The track of the given source ("CAMERA", "MICROPHONE", "SCREEN_SHARE"...) of
	 * the remote participant, or null
	 */
	public static JsonObject remoteTrackOfSource(JsonObject status, String identity, String source) {
		JsonObject participant = remoteParticipant(status, identity);
		if (participant != null) {
			for (JsonElement track : participant.getAsJsonArray("tracks")) {
				if (source.equals(track.getAsJsonObject().get("source").getAsString())) {
					return track.getAsJsonObject();
				}
			}
		}
		return null;
	}

	/** The track of the given kind ("audio" or "video") of the remote participant, or null */
	public static JsonObject remoteTrack(JsonObject status, String identity, String kind) {
		JsonObject participant = remoteParticipant(status, identity);
		if (participant != null) {
			for (JsonElement track : participant.getAsJsonArray("tracks")) {
				if (kind.equals(track.getAsJsonObject().get("kind").getAsString())) {
					return track.getAsJsonObject();
				}
			}
		}
		return null;
	}

	/**
	 * A numeric field ("frames", "samples", "level", "width"...) of the local track
	 * of the given kind, or -1 if there is no such track or it has captured nothing
	 * yet
	 */
	public static long localTrackCounter(JsonObject status, String kind, String field) {
		JsonObject track = localTrack(status, kind);
		return (track == null || !track.has(field)) ? -1 : track.get(field).getAsLong();
	}

	/**
	 * A numeric field ("framesDecoded", "frameWidth", "frameHeight",
	 * "packetsReceived"...) of the inbound-rtp WebRTC stats of the video of the
	 * remote participant, or -1 if there are none yet. WebRTC restarts them
	 * whenever it recreates the receive stream, as adaptive stream does every time
	 * it stops and resumes receiving the video.
	 */
	public static long remoteVideoInbound(JsonObject status, String identity, String field) {
		return (long) remoteInbound(status, identity, "video", field);
	}

	/**
	 * A numeric field of the inbound-rtp WebRTC stats of the track of the given
	 * kind of the remote participant ("packetsReceived", "totalSamplesDuration",
	 * "totalAudioEnergy"...), or -1 if there are none yet
	 */
	public static double remoteInbound(JsonObject status, String identity, String kind, String field) {
		JsonObject track = remoteTrack(status, identity, kind);
		if (track == null || !track.has("inbound") || !track.get("inbound").isJsonObject()) {
			return -1;
		}
		JsonElement value = track.getAsJsonObject("inbound").get(field);
		return (value == null || value.isJsonNull()) ? -1 : value.getAsDouble();
	}

	/**
	 * A numeric field ("frames", "samples", "level", "width"...) of the track of the
	 * given kind of the remote participant, or -1 if there is no such track or the
	 * app has not decoded anything from it yet
	 */
	public static long remoteTrackCounter(JsonObject status, String identity, String kind, String field) {
		JsonObject track = remoteTrack(status, identity, kind);
		return (track == null || !track.has(field)) ? -1 : track.get(field).getAsLong();
	}

	private WebElement view(String id) {
		if (this.app == OpenViduTestE2e.AndroidApp.NATIVE) {
			return this.getDriver().findElement(AppiumBy.id(this.app.packageName + ":id/" + id));
		}
		// The testID of a React Native view and the semantics identifier of a Flutter
		// widget are the resource-id of its node as they are, without the package
		return this.getDriver()
				.findElement(AppiumBy.androidUIAutomator("new UiSelector().resourceId(\"" + id + "\")"));
	}

	private void type(String id, String text) {
		WebElement input = this.view(id);
		if (this.app == OpenViduTestE2e.AndroidApp.FLUTTER) {
			// Flutter takes the text that Appium sets only into a focused field: into any
			// other, its node shows it but the app never gets it
			input.click();
		}
		input.clear();
		if (text != null && !text.isEmpty()) {
			input.sendKeys(text);
		}
	}

}
