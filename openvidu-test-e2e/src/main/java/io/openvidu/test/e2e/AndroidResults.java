package io.openvidu.test.e2e;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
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
 * opening one is listed apart. What a test did not take as a failure is listed
 * too, with the platforms of its test: a check that it could not make on the
 * machine (see {@link #notChecked(String)}), and a crash of an Android app in
 * its LiveKit SDK that it recovered from (see {@link #appCrashed(String)}). A
 * failure that came after the emulator lost its network says so (see
 * {@link #failedAfterNetworkOutage(String)}).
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
	private static final Map<Note, Map<Platform, List<String>>> notes = new EnumMap<>(Note.class);
	private static final List<Map.Entry<Note, String>> notesInTest = new ArrayList<>();
	// The failed tests, by name, that failed after the emulator lost its network, and how it lost it
	private static final Map<String, String> failedAfterOutage = new HashMap<>();
	private static String outageBeforeFailure;

	/** What a test did not take as a failure, listed under the table */
	private enum Note {
		NOT_CHECKED("check not made", "checks not made", "Not checked on this machine (not failures)"),
		APP_CRASH("app crash recovered from", "app crashes recovered from",
				"Crashes of an Android app in its LiveKit SDK, recovered from by reopening the app (not failures)"),
		NETWORK_OUTAGE("network outage waited out", "network outages waited out",
				"Losses of the emulator's network that an Android app reconnected through, waited out by the test (not failures)"),
		SDK_REJOIN("extra join of an SDK", "extra joins of an SDK",
				"Reconnections that an Android app's SDK completed by joining once more, within its own reconnection window (not failures)"),
		EMULATOR_REPLACED("emulator replaced", "emulators replaced",
				"Android emulators replaced before a test because their Wi-Fi did not come up (not failures)");

		private final String one, many, heading;

		Note(String one, String many, String heading) {
			this.one = one;
			this.many = many;
			this.heading = heading;
		}
	}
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

	/**
	 * The test that is running could not make this check on the machine: what it
	 * depends on did not happen there (a publisher in the emulator never sent the
	 * layer to check, for instance), which is not a failure of what the test
	 * checks. The test goes on, and the table lists it
	 */
	public static void notChecked(String check) {
		notesInTest.add(Map.entry(Note.NOT_CHECKED, check));
	}

	/**
	 * The Android app crashed in its LiveKit SDK (native code that the SDK ships,
	 * such as WebRTC), not because of anything the test checks, and the test
	 * reopened it and went on
	 */
	public static void appCrashed(String crash) {
		notesInTest.add(Map.entry(Note.APP_CRASH, crash));
	}

	/**
	 * The emulator lost its network during the test that is running (its Wi-Fi
	 * went down, not because the test turned it off), an Android app reconnected,
	 * and the test waited for it again
	 */
	public static void networkOutage(String outage) {
		notesInTest.add(Map.entry(Note.NETWORK_OUTAGE, outage));
	}

	/**
	 * The test that is running fails after the emulator lost its network during it
	 * (its Wi-Fi went down, not because the test turned it off), which the tests of
	 * the Android browsers do not wait out. It is still a failure: the table says
	 * so next to it, to tell it apart from one with the network up
	 */
	public static void failedAfterNetworkOutage(String outage) {
		outageBeforeFailure = outage;
	}

	/**
	 * An Android app's LiveKit SDK did not complete a reconnection with its first
	 * join and joined once more, as it does on its own within its reconnection
	 * window, and the test waited for it
	 */
	public static void sdkRejoined(String rejoin) {
		notesInTest.add(Map.entry(Note.SDK_REJOIN, rejoin));
	}

	/**
	 * The emulator that the test that is running was given had no Wi-Fi network
	 * after waiting for it, and the test booted a new one, before it did anything
	 */
	static void emulatorReplaced(String replacement) {
		notesInTest.add(Map.entry(Note.EMULATOR_REPLACED, replacement));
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
		notes.clear();
		notesInTest.clear();
		failedAfterOutage.clear();
		outageBeforeFailure = null;
	}

	@Override
	public void beforeEach(ExtensionContext context) {
		opened.clear();
		notesInTest.clear();
		outageBeforeFailure = null;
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
		if (outageBeforeFailure != null) {
			failedAfterOutage.put(context.getDisplayName(), outageBeforeFailure);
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
			for (Map.Entry<Note, String> note : notesInTest) {
				notes.computeIfAbsent(note.getKey(), n -> new EnumMap<>(Platform.class))
						.computeIfAbsent(platform, p -> new ArrayList<>())
						.add(context.getDisplayName() + ": " + note.getValue());
			}
		}
		opened.clear();
		notesInTest.clear();
		outageBeforeFailure = null;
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
			List<String> counts = new ArrayList<>();
			long afterOutage = failed.getOrDefault(platform, List.of()).stream().filter(failedAfterOutage::containsKey)
					.count();
			if (afterOutage > 0) {
				counts.add(afterOutage + " after a network outage of the emulator");
			}
			for (Note note : Note.values()) {
				int count = size(notes.getOrDefault(note, Map.of()), platform);
				if (count > 0) {
					counts.add(count + " " + (count == 1 ? note.one : note.many));
				}
			}
			md.append(row(platform.label, version(platform),
					result(size(passed, platform), size(failed, platform), size(skipped, platform))
							+ (counts.isEmpty() ? "" : " (" + String.join(", ", counts) + ")")));
		}
		List<String> failures = new ArrayList<>();
		for (Platform platform : Platform.values()) {
			for (String test : failed.getOrDefault(platform, List.of())) {
				failures.add(test + " (" + platform.label + ")" + afterOutage(test));
			}
		}
		for (String test : failedWithoutPlatform) {
			failures.add(test + " (before opening an Android platform)" + afterOutage(test));
		}
		if (!failures.isEmpty()) {
			md.append("\nFailed:\n");
			failures.stream().distinct().forEach(test -> md.append("- ").append(test).append('\n'));
		}
		for (Note note : Note.values()) {
			List<String> items = new ArrayList<>();
			for (Platform platform : Platform.values()) {
				for (String item : notes.getOrDefault(note, Map.of()).getOrDefault(platform, List.of())) {
					items.add(item + " (" + platform.label + ")");
				}
			}
			if (!items.isEmpty()) {
				md.append('\n').append(note.heading).append(":\n");
				items.stream().distinct().forEach(item -> md.append("- ").append(item).append('\n'));
			}
		}
		return md.toString();
	}

	// How a failed test that failed after the emulator lost its network lost it, or nothing
	private static String afterOutage(String test) {
		String outage = failedAfterOutage.get(test);
		return outage == null ? "" : ": after the emulator lost its network (" + outage + ")";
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
