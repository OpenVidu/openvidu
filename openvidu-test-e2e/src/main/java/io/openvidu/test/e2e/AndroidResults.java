package io.openvidu.test.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openvidu.test.e2e.OpenViduTestE2e.AndroidApp;

/**
 * The result of the Android tests on each Android platform they test, with the
 * version of the platform: written when the test class ends to
 * {@link #RESULTS_FILE}, a Markdown table that the CI workflow shows in its job
 * summary, and to the log. A test counts for the platforms it opens, which
 * {@link OpenViduTestE2e#setupAndroidApp} and
 * {@link OpenViduTestE2e#setupAndroidBrowser} report before anything else, and
 * every Android test opens its platform first; a test that failed without
 * opening one is listed apart.
 */
public class AndroidResults implements BeforeAllCallback, BeforeEachCallback, TestWatcher, AfterAllCallback {

	private static final Logger log = LoggerFactory.getLogger(AndroidResults.class);

	public static final Path RESULTS_FILE = Path.of("target", "android-results.md").toAbsolutePath();

	private static final Path APPS_DIR = Path.of("src", "test", "resources");

	/** The Android platforms, in the order of the table */
	public enum Platform {
		NATIVE("Native Android app"), CHROME("Chrome for Android"), FIREFOX("Firefox for Android"),
		REACT_NATIVE("React Native app"), FLUTTER("Flutter app");

		private final String label;

		Platform(String label) {
			this.label = label;
		}
	}

	private static final Set<Platform> opened = EnumSet.noneOf(Platform.class);
	private static final Map<Platform, List<String>> passed = new EnumMap<>(Platform.class);
	private static final Map<Platform, List<String>> failed = new EnumMap<>(Platform.class);
	private static final Map<Platform, List<String>> skipped = new EnumMap<>(Platform.class);
	private static final List<String> failedWithoutPlatform = new ArrayList<>();
	private static final Map<Platform, String> browserVersions = new EnumMap<>(Platform.class);
	private static String androidVersion;

	/** The test that is running opens the app */
	static void appOpened(AndroidApp app) {
		opened.add(switch (app) {
			case NATIVE -> Platform.NATIVE;
			case REACT_NATIVE -> Platform.REACT_NATIVE;
			case FLUTTER -> Platform.FLUTTER;
		});
	}

	/** The test that is running opens the Android browser: "chrome" or "firefox" */
	static void browserOpened(String browser) {
		switch (browser) {
			case "chrome" -> opened.add(Platform.CHROME);
			case "firefox" -> opened.add(Platform.FIREFOX);
			default -> {
			}
		}
	}

	/** The browsers of the emulator's image: its versions file, lines of name=version */
	static void browserVersions(String versionsFile) {
		for (String line : versionsFile.split("\\R")) {
			String[] nameAndVersion = line.strip().split("=", 2);
			if (nameAndVersion.length == 2 && nameAndVersion[0].equals("chrome")) {
				browserVersions.put(Platform.CHROME, "Chrome " + nameAndVersion[1]);
			} else if (nameAndVersion.length == 2 && nameAndVersion[0].equals("firefox")) {
				browserVersions.put(Platform.FIREFOX, "Firefox " + nameAndVersion[1]);
			}
		}
	}

	/** The emulator's system: its Android release and API level */
	static void androidVersion(String release, String apiLevel) {
		androidVersion = "Android " + release.strip() + " (API " + apiLevel.strip() + ")";
	}

	@Override
	public void beforeAll(ExtensionContext context) {
		opened.clear();
		passed.clear();
		failed.clear();
		skipped.clear();
		failedWithoutPlatform.clear();
	}

	@Override
	public void beforeEach(ExtensionContext context) {
		opened.clear();
	}

	@Override
	public void testSuccessful(ExtensionContext context) {
		record(context, passed);
	}

	@Override
	public void testFailed(ExtensionContext context, Throwable cause) {
		if (opened.isEmpty()) {
			failedWithoutPlatform.add(context.getDisplayName());
		}
		record(context, failed);
	}

	@Override
	public void testAborted(ExtensionContext context, Throwable cause) {
		record(context, skipped);
	}

	private static void record(ExtensionContext context, Map<Platform, List<String>> outcome) {
		for (Platform platform : opened) {
			outcome.computeIfAbsent(platform, p -> new ArrayList<>()).add(context.getDisplayName());
		}
		opened.clear();
	}

	@Override
	public void afterAll(ExtensionContext context) {
		String table = table();
		log.info("Result of the Android tests:\n{}", table);
		try {
			Files.createDirectories(RESULTS_FILE.getParent());
			Files.writeString(RESULTS_FILE, table, StandardCharsets.UTF_8);
		} catch (IOException e) {
			log.warn("Could not write {}: {}", RESULTS_FILE, e.toString());
		}
	}

	private static String table() {
		StringBuilder md = new StringBuilder();
		md.append("| Android platform | Version tested | Result |\n");
		md.append("| --- | --- | --- |\n");
		int passedTests = count(passed), failedTests = count(failed) + failedWithoutPlatform.size(),
				skippedTests = count(skipped);
		md.append(row("Android", androidVersion != null ? androidVersion : "not started",
				result(passedTests, failedTests, skippedTests)));
		for (Platform platform : Platform.values()) {
			md.append(row(platform.label, version(platform),
					result(size(passed, platform), size(failed, platform), size(skipped, platform))));
		}
		List<String> failures = new ArrayList<>();
		for (Platform platform : Platform.values()) {
			for (String test : failed.getOrDefault(platform, List.of())) {
				failures.add(test + " (" + platform.label + ")");
			}
		}
		for (String test : failedWithoutPlatform) {
			failures.add(test + " (before opening an Android platform)");
		}
		if (!failures.isEmpty()) {
			md.append("\nFailed:\n");
			failures.stream().distinct().forEach(test -> md.append("- ").append(test).append('\n'));
		}
		return md.toString();
	}

	// Every test once, though it may count for several platforms
	private static int count(Map<Platform, List<String>> outcome) {
		return (int) outcome.values().stream().flatMap(List::stream).distinct().count();
	}

	private static int size(Map<Platform, List<String>> outcome, Platform platform) {
		return outcome.getOrDefault(platform, List.of()).size();
	}

	private static String row(String platform, String version, String result) {
		return "| " + platform + " | " + version + " | " + result + " |\n";
	}

	private static String result(int passedTests, int failedTests, int skippedTests) {
		int total = passedTests + failedTests + skippedTests;
		if (total == 0) {
			return "➖ not tested";
		}
		if (failedTests > 0) {
			return "❌ " + failedTests + " of " + total + " failed";
		}
		if (skippedTests > 0) {
			return "⚠️ " + skippedTests + " of " + total + " skipped";
		}
		return "✅ " + passedTests + (passedTests == 1 ? " test" : " tests") + " passed";
	}

	// The browsers' from the image; the apps', the LiveKit SDK each one is built with
	private static String version(Platform platform) {
		return switch (platform) {
			case CHROME, FIREFOX -> browserVersions.getOrDefault(platform, "not opened");
			case NATIVE -> find("android-app/app/build.gradle.kts", "\"io\\.livekit:livekit-android:([^\"]+)\"")
					.map(v -> "LiveKit Android SDK " + v).orElse("?");
			case REACT_NATIVE -> find("react-native-app/package.json", "\"@livekit/react-native\":\\s*\"([^\"]+)\"")
					.map(v -> "LiveKit React Native SDK " + v).orElse("?");
			// The version the lock file resolves
			case FLUTTER -> find("flutter-app/pubspec.lock", "(?m)^  livekit_client:\\n(?:    .*\\n)*?    version: \"([^\"]+)\"")
					.map(v -> "LiveKit Flutter SDK " + v).orElse("?");
		};
	}

	private static Optional<String> find(String file, String regex) {
		try {
			Matcher matcher = Pattern.compile(regex).matcher(Files.readString(APPS_DIR.resolve(file)));
			return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
		} catch (IOException e) {
			return Optional.empty();
		}
	}
}
