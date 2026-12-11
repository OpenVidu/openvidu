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
import io.appium.java_client.ios.IOSDriver;
import io.openvidu.test.browsers.IOSAppUser;

/**
 * The iOS app of src/test/resources/ios-app, built with the LiveKit Swift SDK,
 * driven through Appium (XCUITest) by the accessibility identifiers of its
 * views, as {@link OpenViduAndroidAppUser} drives the Android app: it types the
 * LiveKit URL and token into the app, taps its buttons and switches, and reads
 * the JSON status the app shows as the accessibility value of its "status" view.
 * The status has the fields of the native Android app's, with "sdk" ("swift")
 * and "sdkVersion", and the inbound-rtp stats of the remote audio as well
 * ("inbound" of each remote track): read it with the static helpers of
 * {@link OpenViduAndroidAppUser}.
 *
 * In the iOS Simulator the app's camera track sends a generated picture
 * (640x360 at 15 fps, VP8 simulcast in two layers) and its microphone track the test tone, when it is on:
 * the Simulator has no camera, and the app's audio uses no device of the Mac.
 */
public class OpenViduIOSAppUser {

	private static final Logger log = LoggerFactory.getLogger(OpenViduIOSAppUser.class);

	private static final long POLL_INTERVAL_MILLIS = 500;

	/** How long a tap on a switch has to change its value */
	private static final long SWITCH_WAIT_MILLIS = 2000;

	private final IOSAppUser appUser;

	public OpenViduIOSAppUser(IOSAppUser appUser) {
		this.appUser = appUser;
	}

	public IOSDriver getDriver() {
		return this.appUser.getIOSDriver();
	}

	/**
	 * Sets the publishing options, types the LiveKit URL and the access token and
	 * taps "Connect". The app then publishes its camera with the given video codec
	 * ("vp8", "vp9" or "av1"; null for the SDK's default, VP8) and its microphone.
	 */
	public void connect(String livekitUrl, String token, String videoCodec, boolean simulcast) {
		if (videoCodec != null) {
			this.type("codec", videoCodec);
		}
		this.setSwitch("simulcast", simulcast);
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
	 * "test_tone" (the tone mixed into what the microphone track sends) apply when
	 * connecting; "camera" and "microphone" mute and unmute the published tracks;
	 * and "large_videos" (320x180 points instead of 160x90) and "show_videos"
	 * resize and hide the remote videos, which adaptive stream follows.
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
				+ String.join(", ", gestures.keySet()));
	}

	private static boolean isOn(WebElement toggle) {
		// The value of a UISwitch is "1" or "0"
		return "1".equals(toggle.getAttribute("value"));
	}

	/** Taps a button of the app: "connect", "disconnect" or "send_data" */
	public void tap(String id) {
		this.view(id).click();
	}

	public JsonObject getStatus() {
		return JsonParser.parseString(this.view("status").getAttribute("value")).getAsJsonObject();
	}

	/**
	 * Waits until the app's status fulfils the condition and returns it. Fails
	 * after the timeout, quoting the last status.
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
	 * keyboard of iOS can change what is typed (the app turns its corrections off)
	 */
	private void type(String id, String text) {
		WebElement input = this.view(id);
		input.clear();
		if (text != null && !text.isEmpty()) {
			input.sendKeys(text);
		}
		Assertions.assertEquals(text == null ? "" : text, valueOf(this.view(id)),
				"The field " + id + " of the iOS app does not hold what was typed");
	}

	/** The text of a field: its value, which is its placeholder when it is empty */
	private static String valueOf(WebElement input) {
		final String value = input.getAttribute("value");
		final String placeholder = input.getAttribute("placeholderValue");
		return value == null || value.equals(placeholder) ? "" : value;
	}

}
