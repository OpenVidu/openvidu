package io.openvidu.test.browsers;

import java.time.Duration;
import java.util.Map;

import org.openqa.selenium.safari.SafariDriver;
import org.openqa.selenium.safari.SafariOptions;

/**
 * Safari on the machine that runs the tests, which must be a Mac with remote
 * automation allowed ("safaridriver --enable"): there is no Safari container
 * image. Safari runs one WebDriver session at a time, so a test can have only
 * one SafariUser; it has no headless mode and does not accept insecure
 * certificates, so the page under test must be served over plain http.
 *
 * A WebDriver session of Safari captures from mock devices (a camera with a
 * moving pattern and a microphone with beeps) without asking for permission.
 */
public class SafariUser extends BrowserUser {

	public SafariUser(String userName, int timeOfWaitInSeconds) {
		super(userName, timeOfWaitInSeconds);

		SafariOptions options = new SafariOptions();
		// Capture on a plain http page, and ICE host candidates without a capture
		// in progress (a subscriber-only participant)
		options.setCapability("webkit:WebRTC",
				Map.of("DisableInsecureMediaCapture", true, "DisableICECandidateFiltering", true));

		log.info("Using local web driver");
		this.driver = new SafariDriver(options);

		this.driver.manage().timeouts().scriptTimeout(Duration.ofSeconds(timeOfWaitInSeconds));
		this.configureDriver(new org.openqa.selenium.Dimension(1920, 1080));
	}

}
