package io.openvidu.test.browsers;

import java.net.URL;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.appium.java_client.gecko.options.GeckoOptions;

/**
 * Firefox for Android in an Android device or emulator, driven through an
 * Appium server (Gecko driver, which runs geckodriver against the device).
 * Firefox must already be installed on the device, and geckodriver must be in
 * the PATH of the Appium server, with adb. The Appium server must run on Linux
 * (the image of the Android tests does).
 *
 * Every session runs on a new profile that geckodriver pushes to the device,
 * with the preferences of the desktop {@link FirefoxUser}: fake devices (a
 * changing colour and a tone) granted without asking.
 */
public class AndroidFirefoxUser extends BrowserUser {

	public static final String PACKAGE = "org.mozilla.firefox";

	public AndroidFirefoxUser(String userName, int timeOfWaitInSeconds, URL appiumUrl) {
		super(userName, timeOfWaitInSeconds);
		GeckoOptions options = new GeckoOptions().setNewCommandTimeout(Duration.ofMinutes(10));
		// The system geckodriver runs on (the Appium server's, a Linux container), not
		// "android": Appium's Gecko driver passes it to geckodriver, which refuses a
		// session whose platformName is not its own. androidPackage is what makes it
		// drive Firefox on the device
		options.setPlatformName("linux");
		// The "automationtest" extra of the launch intent has Firefox skip its first-run
		// onboarding (Fenix's AutomatedLaunch, Firefox 156 on, where ADB is enabled),
		// which otherwise covers the page and leaves it with a viewport of 0x0. The
		// rest is geckodriver's default intent
		options.setMozFirefoxOptions(Map.of("androidPackage", PACKAGE, "androidIntentArguments",
				List.of("-a", "android.intent.action.VIEW", "-d", "about:blank", "--ez", "automationtest", "true"),
				"prefs", Map.of("media.navigator.permission.disabled", true, "media.navigator.streams.fake", true,
						"media.autoplay.default", 0)));
		options.setCapability("acceptInsecureCerts", true);
		this.driver = newRemoteWebDriver(appiumUrl, options, "Android Firefox");
		this.logRemoteSessionCreated("Android Firefox");
		this.configureDriver();
	}

}
