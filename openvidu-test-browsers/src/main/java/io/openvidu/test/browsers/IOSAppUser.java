package io.openvidu.test.browsers;

import java.net.URL;

import io.appium.java_client.ios.IOSDriver;
import io.appium.java_client.ios.options.XCUITestOptions;

/**
 * A native iOS app in an iPhone of the iOS Simulator, driven through an Appium
 * server (XCUITest driver), which installs and launches the app the options
 * name. It is a {@link BrowserUser} so that the tests dispose of it like any
 * browser, ending the Appium session.
 */
public class IOSAppUser extends BrowserUser {

	public IOSAppUser(String userName, int timeOfWaitInSeconds, URL appiumUrl, XCUITestOptions options) {
		super(userName, timeOfWaitInSeconds);
		waitForRemoteWebDriverReady(appiumUrl, "iOS");
		this.driver = new IOSDriver(appiumUrl, options);
		this.logRemoteSessionCreated("iOS");
		// Not configureDriver(): page load timeouts do not exist for native apps
		this.newWaiter(timeOfWaitInSeconds);
	}

	public IOSDriver getIOSDriver() {
		return (IOSDriver) this.driver;
	}

}
