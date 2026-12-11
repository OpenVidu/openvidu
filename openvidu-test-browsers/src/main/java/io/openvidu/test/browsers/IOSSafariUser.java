package io.openvidu.test.browsers;

import java.time.Duration;
import java.util.Map;
import java.util.regex.Pattern;

import org.openqa.selenium.WebDriverException;
import org.openqa.selenium.remote.CapabilityType;
import org.openqa.selenium.remote.http.ClientConfig;
import org.openqa.selenium.remote.http.Contents;
import org.openqa.selenium.remote.http.Filter;
import org.openqa.selenium.remote.http.HttpMethod;
import org.openqa.selenium.safari.SafariDriver;
import org.openqa.selenium.safari.SafariDriverService;
import org.openqa.selenium.safari.SafariOptions;

/**
 * Safari for iOS, in an iPhone of the iOS Simulator of the Mac that runs the
 * tests. The Mac must allow remote automation ("safaridriver --enable") and have
 * Xcode with an iOS Simulator runtime: safaridriver drives the Safari of a
 * Simulator device. With a device UDID, that device, which should be booted
 * already (booting one takes about a minute); without one, a Simulator device
 * of safaridriver's choosing.
 *
 * Like {@link SafariUser}, it accepts no insecure certificate, so the page under
 * test must be served over plain http, and its WebDriver session captures from
 * mock devices without asking for permission. The Simulator shares the network
 * of the Mac, so the page is reached at the Mac's own localhost. A Safari for
 * iOS session can run next to a {@link SafariUser}: each has its own
 * safaridriver process. Its window has the size of the device's screen, which
 * WebDriver cannot change.
 */
public class IOSSafariUser extends BrowserUser {

	private static final Pattern PLATFORM_NAME = Pattern.compile("(\"platformName\"\\s*:\\s*)\"IOS\"");

	public IOSSafariUser(String userName, int timeOfWaitInSeconds, String deviceUdid) {
		super(userName, timeOfWaitInSeconds);

		SafariOptions options = new SafariOptions();
		options.setCapability(CapabilityType.PLATFORM_NAME, "iOS");
		options.setCapability("safari:useSimulator", true);
		if (deviceUdid != null && !deviceUdid.isBlank()) {
			options.setCapability("safari:deviceUDID", deviceUdid);
		}
		// Capture on a plain http page, and ICE host candidates without a capture
		// in progress (a subscriber-only participant)
		options.setCapability("webkit:WebRTC",
				Map.of("DisableInsecureMediaCapture", true, "DisableICECandidateFiltering", true));

		log.info("Using Safari for iOS in the iOS Simulator, device {}",
				deviceUdid == null || deviceUdid.isBlank() ? "of safaridriver's choosing" : deviceUdid);
		this.driver = newSafariDriver(options, timeOfWaitInSeconds);
		this.configureDriver();
	}

	/**
	 * Selenium sends the platform name of the capabilities as "IOS", its own name
	 * for it, and safaridriver documents "iOS": the request of a new session gets
	 * "iOS" back.
	 */
	private static ClientConfig clientConfig() {
		final Filter platformName = next -> request -> {
			if (request.getMethod() == HttpMethod.POST && request.getUri().endsWith("/session")) {
				request.setContent(Contents.utf8String(
						PLATFORM_NAME.matcher(Contents.string(request)).replaceAll("$1\"iOS\"")));
			}
			return next.execute(request);
		};
		return ClientConfig.defaultConfig().withFilter(platformName);
	}

	/**
	 * The first session after Safari starts in the Simulator fails: safaridriver
	 * gives up after about 40 seconds of "finding or launching a compatible
	 * remote", while Safari is still starting, and the next attempt gets it. Like
	 * Safari on the Mac, Safari for iOS also refuses a new session for some time
	 * after the previous one ended.
	 */
	private static SafariDriver newSafariDriver(SafariOptions options, int timeOfWaitInSeconds) {
		final int attempts = 5;
		for (int attempt = 1;; attempt++) {
			SafariDriver driver = null;
			try {
				driver = new SafariDriver(SafariDriverService.createDefaultService(), options, clientConfig());
				driver.manage().timeouts().scriptTimeout(Duration.ofSeconds(timeOfWaitInSeconds));
				return driver;
			} catch (WebDriverException e) {
				if (driver != null) {
					try {
						driver.quit();
					} catch (WebDriverException ignored) {
						// Its session is already gone
					}
				}
				if (attempt == attempts) {
					throw e;
				}
				log.warn("Safari for iOS gave no usable WebDriver session (attempt {} of {}), retrying: {}", attempt,
						attempts, String.valueOf(e.getMessage()).lines().findFirst().orElse(""));
				try {
					Thread.sleep(5000);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw e;
				}
			}
		}
	}

}
