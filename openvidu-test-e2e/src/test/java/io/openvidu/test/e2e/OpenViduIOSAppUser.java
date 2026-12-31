package io.openvidu.test.e2e;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.junit.jupiter.api.Assertions;
import org.openqa.selenium.Rectangle;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.interactions.Pause;
import org.openqa.selenium.interactions.PointerInput;
import org.openqa.selenium.interactions.Sequence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.appium.java_client.AppiumBy;
import io.appium.java_client.appmanagement.ApplicationState;
import io.appium.java_client.ios.IOSDriver;
import io.openvidu.test.browsers.IOSAppUser;

/**
 * An iOS app of the tests ({@link IOSApp}), driven through Appium (XCUITest) by
 * the accessibility identifiers of its views, as {@link OpenViduAndroidAppUser}
 * drives the Android apps: it types the LiveKit URL and token into the app, taps
 * its buttons and switches, and reads the JSON status the app shows in its
 * "status" view. The status has the fields of the Android apps', and the
 * inbound-rtp stats of the remote audio as well ("inbound" of each remote
 * track): read it with the static helpers of {@link OpenViduAndroidAppUser}.
 *
 * In the iOS Simulator the native app's camera track sends a generated picture
 * (320x180 at 15 fps, a single layer as the tests publish it) and its
 * microphone track the test tone, when it is on: the Simulator has no camera,
 * and that app's audio uses no device of the Mac. The React Native and Flutter
 * apps capture from the devices, as on Android: they publish their microphone
 * only, which records silence in CI, and the test turns their camera off
 * before connecting.
 */
public class OpenViduIOSAppUser {

	/**
	 * The iOS apps of src/test/resources, each the same project as for Android
	 * (except the native one), built for the Simulator by the workflow of the iOS
	 * tests: the test of each is skipped when the system property that names its
	 * .app is not set. Its name is the SDK's, as in {@link OpenViduTestE2e.AndroidApp}, which the
	 * app's data message says ("Hello from iOS")
	 */
	public enum IOSApp {

		/** src/test/resources/ios-app, LiveKit Swift SDK */
		NATIVE("iOS", "IOS_APP", "ios-app", "OpenViduE2E", "io.openvidu.test.ios", true),
		/** src/test/resources/react-native-app, LiveKit React Native SDK */
		REACT_NATIVE("React Native", "IOS_REACT_NATIVE_APP", "react-native-app", "OpenViduE2E",
				"io.openvidu.test.reactnative", false),
		/** src/test/resources/flutter-app, LiveKit Flutter SDK */
		FLUTTER("Flutter", "IOS_FLUTTER_APP", "flutter-app", "Runner", "io.openvidu.test.flutter", false);

		private final String sdk;

		/** The system property with the path of the .app of a simulator build */
		public final String appProperty;

		/** Its directory in src/test/resources */
		public final String directory;

		/** The name of its process in the iPhone, for its log */
		public final String process;

		/** Its bundle identifier, for Appium to ask whether it runs and to open it */
		public final String bundleId;

		/**
		 * Whether it publishes a camera in the Simulator, which has none: only the
		 * native app, which draws a test pattern, and mixes a test tone into its
		 * microphone
		 */
		public final boolean publishesCamera;

		IOSApp(String sdk, String appProperty, String directory, String process, String bundleId,
				boolean publishesCamera) {
			this.sdk = sdk;
			this.appProperty = appProperty;
			this.directory = directory;
			this.process = process;
			this.bundleId = bundleId;
			this.publishesCamera = publishesCamera;
		}

		@Override
		public String toString() {
			return this.sdk;
		}
	}

	private static final Logger log = LoggerFactory.getLogger(OpenViduIOSAppUser.class);

	private static final long POLL_INTERVAL_MILLIS = 500;

	/** How long a tap on a switch has to change its value */
	private static final long SWITCH_WAIT_MILLIS = 2000;

	/** How many times a text is typed into a field that does not hold it afterwards */
	private static final int TYPE_ATTEMPTS = 3;

	private final IOSAppUser appUser;

	private final IOSApp app;

	public OpenViduIOSAppUser(IOSAppUser appUser, IOSApp app) {
		this.appUser = appUser;
		this.app = app;
	}

	public IOSApp app() {
		return this.app;
	}

	public IOSDriver getDriver() {
		return this.appUser.getIOSDriver();
	}

	/**
	 * Sets the publishing options, types the LiveKit URL and the access token and
	 * taps "Connect". The app then publishes its camera, if its switch is on, with
	 * the given video codec ("vp8", "vp9" or "av1"; null for the SDK's default,
	 * VP8), and its microphone. Only the native app has the codec and simulcast
	 * options: the others publish with the SDK's defaults
	 */
	public void connect(String livekitUrl, String token, String videoCodec, boolean simulcast) {
		if (this.app == IOSApp.NATIVE) {
			if (videoCodec != null) {
				this.type("codec", videoCodec);
			}
			this.setSwitch("simulcast", simulcast);
		} else {
			Assertions.assertTrue(videoCodec == null && !simulcast,
					"The " + this.app + " app has no codec nor simulcast option");
		}
		this.type("url", livekitUrl);
		this.type("token", token);
		this.tap("connect");
	}

	/** Taps "Disconnect" */
	public void disconnect() {
		this.tap("disconnect");
	}

	/**
	 * Turns a switch of the app on or off, and checks that it is: "simulcast" and
	 * "test_tone" (the tone mixed into what the microphone track sends) of the
	 * native app apply when connecting; "camera" and "microphone" mute and unmute
	 * the published tracks, and before connecting, say whether to publish them;
	 * and "large_videos" and "show_videos" resize and hide the remote videos,
	 * which adaptive stream follows.
	 */
	public void setSwitch(String id, boolean on) {
		if (isOn(this.view(id)) == on) {
			return;
		}
		// XCUITest's tap at the centre of a UISwitch of iOS 26 left it as it was (CI,
		// iPhone 17 with iOS 26.5): until it is known which gesture the switch takes
		// from XCUITest, each is tried in turn, as long as the switch keeps its value
		final Map<String, Consumer<WebElement>> gestures = new LinkedHashMap<>();
		gestures.put("a tap at its centre", WebElement::click);
		// At coordinates of the screen: Appium's elements are no Selenium
		// RemoteWebElement, whose id "mobile: tap" and an action's origin would take
		gestures.put("a tap on the side its knob goes to", view -> {
			final Rectangle rect = view.getRect();
			this.getDriver().executeScript("mobile: tap", Map.of("x", rect.getX() + (on ? rect.getWidth() - 8 : 8),
					"y", rect.getY() + rect.getHeight() / 2));
		});
		gestures.put("a press of 300 ms at its centre", view -> {
			final Rectangle rect = view.getRect();
			final PointerInput finger = new PointerInput(PointerInput.Kind.TOUCH, "finger");
			final Sequence press = new Sequence(finger, 0)
					.addAction(finger.createPointerMove(Duration.ZERO, PointerInput.Origin.viewport(),
							rect.getX() + rect.getWidth() / 2, rect.getY() + rect.getHeight() / 2))
					.addAction(finger.createPointerDown(PointerInput.MouseButton.LEFT.asArg()))
					.addAction(new Pause(finger, Duration.ofMillis(300)))
					.addAction(finger.createPointerUp(PointerInput.MouseButton.LEFT.asArg()));
			this.getDriver().perform(List.of(press));
		});
		for (Map.Entry<String, Consumer<WebElement>> gesture : gestures.entrySet()) {
			gesture.getValue().accept(this.view(id));
			final long deadline = System.currentTimeMillis() + SWITCH_WAIT_MILLIS;
			while (System.currentTimeMillis() < deadline) {
				if (isOn(this.view(id)) == on) {
					log.info("Switch {} of the iOS app turned {} with {}", id, on ? "on" : "off", gesture.getKey());
					return;
				}
				try {
					Thread.sleep(200);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(e);
				}
			}
			log.warn("Switch {} of the iOS app is still {} after {}", id, on ? "off" : "on", gesture.getKey());
		}
		Assertions.fail("Could not turn " + (on ? "on" : "off") + " switch " + id + " of the iOS app with "
				+ String.join(", ", gestures.keySet()) + ". Its value: " + this.view(id).getAttribute("value"));
	}

	private static boolean isOn(WebElement toggle) {
		// The value of a UISwitch is "1" or "0", and so is that of a Switch of React
		// Native (a UISwitch) and of Flutter (whose accessibility element is one)
		return "1".equals(toggle.getAttribute("value"));
	}

	/** Taps a button of the app: "connect", "disconnect" or "send_data" */
	public void tap(String id) {
		this.view(id).click();
	}

	/**
	 * The status of the app: the accessibility value of its "status" view in the
	 * native app, and the text of a Text in the React Native and Flutter apps,
	 * which iOS gives as its accessibility label
	 */
	public JsonObject getStatus() {
		final WebElement status = this.view("status");
		return JsonParser.parseString(status.getAttribute(this.app == IOSApp.NATIVE ? "value" : "label"))
				.getAsJsonObject();
	}

	/** Whether the app closed by itself, which is what a crash looks like from here */
	public boolean hasClosed() {
		try {
			return this.getDriver().queryAppState(this.app.bundleId) == ApplicationState.NOT_RUNNING;
		} catch (RuntimeException e) {
			log.warn("Appium does not tell whether the {} app runs: {}", this.app, e.getMessage());
			return false;
		}
	}

	/** Opens the app again once it has closed, and waits until it shows its status */
	public void openAgain(Duration timeout) throws InterruptedException {
		this.getDriver().activateApp(this.app.bundleId);
		this.waitUntilStatus("the app to be open again", status -> status.has("state"), timeout);
	}

	/**
	 * Waits until the app's status fulfils the condition and returns it. Fails
	 * after the timeout, or as soon as the app no longer runs, quoting the last
	 * status.
	 */
	public JsonObject waitUntilStatus(String description, Predicate<JsonObject> condition, Duration timeout)
			throws InterruptedException {
		final long deadline = System.currentTimeMillis() + timeout.toMillis();
		String lastStatus = "none";
		RuntimeException lastError = null;
		while (true) {
			try {
				JsonObject status = this.getStatus();
				lastStatus = status.toString();
				lastError = null;
				if (condition.test(status)) {
					return status;
				}
			} catch (RuntimeException e) {
				// Not yet: the status is not JSON until the app writes its first one, half a
				// second after starting, and the condition may look for what it lacks yet
				lastError = e;
				Assertions.assertFalse(this.hasClosed(), "iOS app: the " + this.app
						+ " app closed by itself while the test waited for " + description + ". Last status: "
						+ lastStatus);
			}
			if (System.currentTimeMillis() > deadline) {
				Assertions.fail("iOS app: timeout after " + timeout.toSeconds() + " s waiting for " + description
						+ ". Last status: " + lastStatus + (lastError == null ? "" : ". Last error: " + lastError),
						lastError);
			}
			Thread.sleep(POLL_INTERVAL_MILLIS);
		}
	}

	private WebElement view(String id) {
		return this.getDriver().findElement(AppiumBy.accessibilityId(id));
	}

	/**
	 * Types the text into the field and checks that it holds exactly that: the
	 * keyboard of iOS can change what is typed (the apps turn its corrections off),
	 * and on a busy Mac it loses characters (CI run 52328707972: "w7880/" was left
	 * of "ws://192.168.106.2:7880/"), so the text is typed again, up to
	 * TYPE_ATTEMPTS times, while the field holds anything else
	 */
	private void type(String id, String text) {
		final String expected = text == null ? "" : text;
		String typed = null;
		for (int attempt = 1; attempt <= TYPE_ATTEMPTS; attempt++) {
			this.typeOnce(id, expected);
			typed = valueOf(this.view(id));
			if (expected.equals(typed)) {
				return;
			}
			// Not what it holds: one of the fields takes the access token
			log.warn("The field {} of the iOS app holds {} characters after typing {} into it (attempt {} of {})", id,
					typed.length(), expected.length(), attempt, TYPE_ATTEMPTS);
		}
		Assertions.assertEquals(expected, typed, "The field " + id + " of the iOS app does not hold what was typed");
	}

	/**
	 * The field of a React Native or Flutter app is tapped first, as on Android,
	 * so that it has the keyboard's focus before XCUITest types
	 */
	private void typeOnce(String id, String text) {
		WebElement input = this.view(id);
		if (this.app != IOSApp.NATIVE) {
			input.click();
		}
		if (!valueOf(input).isEmpty()) {
			input.clear();
		}
		if (!text.isEmpty()) {
			input.sendKeys(text);
		}
	}

	/** The text of a field: its value, which is its placeholder when it is empty */
	private static String valueOf(WebElement input) {
		final String value = input.getAttribute("value");
		final String placeholder = input.getAttribute("placeholderValue");
		return value == null || value.equals(placeholder) ? "" : value;
	}

}
