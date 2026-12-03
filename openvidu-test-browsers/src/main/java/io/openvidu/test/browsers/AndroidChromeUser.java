package io.openvidu.test.browsers;

import java.net.URL;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.appium.java_client.android.options.UiAutomator2Options;

/**
 * Google Chrome in an Android device or emulator, driven through an Appium
 * server (UiAutomator2 driver, which runs chromedriver against the device's
 * Chrome). Chrome must already be installed on the device, and the chromedriver
 * executable on the machine of the Appium server must match its version.
 *
 * Chrome captures from its fake devices (a moving pattern and beeps, as on the
 * desktop) and grants them without asking. Chromedriver writes the flags to
 * Chrome's command-line file, which Chrome reads on a userdebug build of
 * Android, such as the emulator's system images, or when it is the debug app.
 */
public class AndroidChromeUser extends BrowserUser {

	public static final String PACKAGE = "com.android.chrome";

	public AndroidChromeUser(String userName, int timeOfWaitInSeconds, URL appiumUrl, String chromedriverExecutable) {
		super(userName, timeOfWaitInSeconds);
		UiAutomator2Options options = new UiAutomator2Options().withBrowserName("Chrome")
				.setChromedriverExecutable(chromedriverExecutable).setNewCommandTimeout(Duration.ofMinutes(10))
				.setAdbExecTimeout(Duration.ofMinutes(1));
		options.setCapability("goog:chromeOptions",
				Map.of("args",
						List.of("--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream",
								"--autoplay-policy=no-user-gesture-required", "--disable-fre", "--no-first-run",
								"--no-default-browser-check")));
		options.setCapability("acceptInsecureCerts", true);
		this.driver = newRemoteWebDriver(appiumUrl, options, "Android Chrome");
		this.logRemoteSessionCreated("Android Chrome");
		this.configureDriver();
	}

}
