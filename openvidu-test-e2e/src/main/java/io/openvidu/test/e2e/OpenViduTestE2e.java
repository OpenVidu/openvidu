package io.openvidu.test.e2e;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.tuple.Triple;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.openqa.selenium.WebDriverException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.startupcheck.OneShotStartupCheckStrategy;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.containers.wait.strategy.WaitStrategy;
import org.testcontainers.utility.DockerImageName;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.model.Device;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;

import io.appium.java_client.android.options.UiAutomator2Options;
import io.livekit.server.AccessToken;
import io.livekit.server.CanPublish;
import io.livekit.server.IngressServiceClient;
import io.livekit.server.RoomJoin;
import io.livekit.server.RoomName;
import io.livekit.server.RoomServiceClient;
import io.openvidu.test.browsers.AndroidAppUser;
import io.openvidu.test.browsers.AndroidChromeUser;
import io.openvidu.test.browsers.AndroidFirefoxUser;
import io.openvidu.test.browsers.BrowserUser;
import io.openvidu.test.browsers.ChromeUser;
import io.openvidu.test.browsers.EdgeUser;
import io.openvidu.test.browsers.FirefoxUser;
import io.openvidu.test.browsers.IOSSafariUser;
import io.openvidu.test.browsers.SafariUser;
import io.openvidu.test.browsers.utils.BrowserNames;
import io.openvidu.test.browsers.utils.CommandLineExecutor;
import io.openvidu.test.browsers.utils.Ffmpeg;
import io.openvidu.test.browsers.utils.PinnedImages;
import livekit.LivekitIngress.IngressInfo;
import livekit.LivekitModels.Room;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import retrofit2.Response;

public class OpenViduTestE2e {

	private final static WaitStrategy waitBrowser = Wait.forLogMessage("^.*Started Selenium Standalone.*$", 1);

	protected static String RTSP_SERVER_IMAGE = PinnedImages.get(OpenViduTestE2e.class, "images.Dockerfile",
			"mediamtx");

	// Android emulator with an Appium server (docker/openvidu-test-e2e-android), which
	// also builds the Android apps of src/test/resources (see AndroidApp)
	protected static String ANDROID_IMAGE = "openvidu/openvidu-test-e2e-android:17";
	protected static final String ANDROID_APP_PACKAGE = "io.openvidu.test.android";

	/**
	 * The Android apps of src/test/resources, one per LiveKit SDK for Android, which
	 * the Android tests build in a container of {@link #ANDROID_IMAGE} (see
	 * {@link #prepareAndroidApp}), install in the emulator and open (see
	 * {@link #setupAndroidApp}): the native app (android-app, LiveKit Android SDK),
	 * a debug build, and the simplest apps of the React Native SDK
	 * (react-native-app) and the Flutter SDK (flutter-app), release builds, which
	 * carry their JavaScript bundle or their compiled Dart code. Each with the
	 * directory of its program, its package, the command that builds it in /work
	 * (where it copies the APK to {@link #apk()}), and the environment that keeps
	 * the downloads of its build tools in the "android" cache volume.
	 */
	protected enum AndroidApp {
		NATIVE("Android", "android-app", ANDROID_APP_PACKAGE,
				"rm -rf .gradle build app/build local.properties"
						+ " && sh gradlew --no-daemon --console=plain assembleDebug"
						+ " && cp app/build/outputs/apk/debug/app-debug.apk ",
				Map.of()),
		// Only for the emulator's ABI: each one compiles C++ code
		REACT_NATIVE("React Native", "react-native-app", "io.openvidu.test.reactnative",
				"rm -rf node_modules android/.gradle android/build android/app/build android/app/.cxx"
						+ " android/local.properties && npm ci --no-audit --no-fund --loglevel=error && cd android"
						+ " && sh gradlew --no-daemon --console=plain assembleRelease -PreactNativeArchitectures=x86_64"
						+ " && cp app/build/outputs/apk/release/app-release.apk ",
				Map.of("npm_config_cache", "/cache/npm")),
		FLUTTER("Flutter", "flutter-app", "io.openvidu.test.flutter",
				"rm -rf build .dart_tool android/.gradle android/local.properties && cat /opt/flutter/versions"
						+ " && flutter pub get --enforce-lockfile"
						+ " && flutter build apk --release --target-platform android-x64"
						+ " && cp build/app/outputs/flutter-apk/app-release.apk ",
				Map.of("PUB_CACHE", "/cache/pub"));

		private final String sdk;
		final String directory;
		final String packageName;
		private final String buildCommand;
		private final Map<String, String> env;

		AndroidApp(String sdk, String directory, String packageName, String buildCommand, Map<String, String> env) {
			this.sdk = sdk;
			this.directory = directory;
			this.packageName = packageName;
			this.buildCommand = buildCommand;
			this.env = env;
		}

		/** The APK as the build leaves it in the "android" cache volume, mounted at /cache */
		String apk() {
			return "/cache/" + this.directory + "/app.apk";
		}

		/** The name of the LiveKit SDK the app is built with: "Android", "React Native" or "Flutter" */
		@Override
		public String toString() {
			return this.sdk;
		}
	}

	// Key is the common name of the video codec. It must match the output log of
	// the RTSP server when receiving it.
	// Value is a pair with:
	// 1. The flag value of the ffmpeg command
	// 2. Any extra flags needed for that codec to work
	// Key is the common name of the video codec. Value is a triple with:
	// 1. The flag value of the ffmpeg command
	// 2. Any extra flags needed for that codec to work
	// 3. The string expected to appear on the server log when the stream starts
	final protected static Map<String, Triple<String, String, String>> FFMPEG_VIDEO_CODEC_NAMES = new HashMap<>() {
		{
			put("H264", Triple.of("libx264", "", "H264"));
			put("VP8", Triple.of("libvpx", "", "VP8"));
			put("VP9", Triple.of("libvpx-vp9", "", "VP9"));
			put("MPEG-4", Triple.of("mpeg4", "", "MPEG-4"));
			put("M-JPEG", Triple.of("mjpeg", "-force_duplicated_matrix:v 1 -huffman:v 0", "M-JPEG"));
			// put("AV1", Triple.of("libaom-av1", "", "AV1")); // NOT SUPPORTED BY THE RTSP
			// SERVER
			// (maybe gstreamer?)
			// put("H265", Triple.of("libx265", "", "H265")); // NOT SUPPORTED BY INGRESS
		}
	};

	// Key is the common name of the video codec. It must match the output log of
	// the RTSP server when receiving it.
	// Value is a triple with:
	// 1. The flag value of the ffmpeg command
	// 2. Any extra flags needed for that codec to work
	// 3. The string expected to appear on the server log when the stream starts
	final protected static Map<String, Triple<String, String, String>> FFMPEG_AUDIO_CODEC_NAMES = new HashMap<>() {
		{
			put("AAC", Triple.of("aac", "-ac 2 -b:a 128k", "MPEG-4 Audio"));
			put("AC3", Triple.of("ac3", "-b:a 128k", null));
			put("OPUS", Triple.of("libopus", "-ac 2", "Opus"));
			put("MP3", Triple.of("libmp3lame", "", "MPEG-1/2 Audio"));
			put("VORBIS", Triple.of("libvorbis", "", null));
			put("G711", Triple.of("pcm_mulaw", "", "G711"));
		}
	};

	protected static String LIVEKIT_API_KEY = "devkey";
	protected static String LIVEKIT_API_SECRET = "secret";
	protected static String LIVEKIT_URL = "ws://localhost:7880/";
	protected static String APP_URL = "https://localhost:4200/";

	protected static String OPENVIDU_PRO_LICENSE = "not_valid";
	protected static String OPENVIDU_PRO_LICENSE_API = "not_valid";

	// https://hub.docker.com/r/selenium/standalone-chrome/tags
	protected static String CHROME_VERSION = "latest";
	// https://hub.docker.com/r/selenium/standalone-firefox/tags
	protected static String FIREFOX_VERSION = "latest";
	// https://hub.docker.com/r/selenium/standalone-edge/tags
	protected static String EDGE_VERSION = "latest";

	protected static Exception ex = null;
	protected final Object lock = new Object();

	protected static final Logger log = LoggerFactory.getLogger(OpenViduTestE2e.class);
	protected static final CommandLineExecutor commandLine = new CommandLineExecutor();
	protected static final String RECORDING_IMAGE = "openvidu/openvidu-recording";

	protected Collection<BrowserUser> browserUsers = ConcurrentHashMap.newKeySet();
	protected static Collection<GenericContainer<?>> containers = ConcurrentHashMap.newKeySet();

	protected final int CONNECTION_QUALITY_OBSERVATION_MS = 22000;
	protected static final int CONNECTION_QUALITY_STABLE_MS = 18000;

	// Connection Quality Group 2: tracking for the isolated "chromeNetwork"
	// browsers. Several can run at once (e.g. an impaired peer + a clean peer in
	// the same test), so each gets a UNIQUE container name — keyed by its
	// BrowserUser so a test can resolve the right one for Pumba via
	// getNetemContainerName(user) — and its OWN docker network. All networks are
	// closed in dispose().
	protected Map<BrowserUser, String> netemContainerNames = new ConcurrentHashMap<>();
	protected Collection<Network> netemNetworks = ConcurrentHashMap.newKeySet();
	private final AtomicInteger netemContainerCounter = new AtomicInteger();

	// Host name pinned in /etc/hosts of the bridged ("chromeNetwork") browsers, and
	// the address it resolved to. See pinHostForNetemBrowser.
	private static String netemPinnedHostName;
	private static String netemPinnedHostAddress;

	// Resolved once per JVM, so that after the first success a later DNS outage
	// cannot stop a bridged browser from being pinned.
	private static final Map<String, String> resolvedHostAddresses = new ConcurrentHashMap<>();

	// Media of the RTSP and SRT ingress tests. Each file is downloaded once per test
	// execution, the first time a test needs it, into a temporary directory that is
	// deleted when the JVM exits, and ffmpeg reads it from there: streaming it from S3
	// during the test made any network problem break the stream (e.g. ffmpeg timing
	// out connecting to S3 and the test failing on the RTSP server never starting).
	private static final String INGRESS_MEDIA_URL = "https://s3.eu-west-1.amazonaws.com/public.openvidu.io/";
	private static final int INGRESS_MEDIA_DOWNLOAD_ATTEMPTS = 6;
	private static Path ingressMediaDir;
	private static final Map<String, Path> ingressMediaFiles = new ConcurrentHashMap<>();

	protected static RoomServiceClient LK;
	protected static IngressServiceClient LK_INGRESS;

	// HTTP(S) base URL of LIVEKIT_URL (always ending with "/") and an HTTP client
	// trusting self-signed certificates (to call the endpoints of the server not
	// covered by the server SDKs)
	protected static String LIVEKIT_HTTP_URL;
	protected static OkHttpClient LK_HTTP_CLIENT;

	protected static void pullFfmpegImage() {
		try {
			DockerImages.await(Ffmpeg.IMAGE);
		} catch (Exception e) {
			Assertions.fail("Could not pull the ffmpeg image " + Ffmpeg.IMAGE + ": " + e.getMessage());
		}
		log.info("ffmpeg and ffprobe run in Docker image {}", Ffmpeg.IMAGE);
	}

	/**
	 * Queues in the background the pull of the Selenium images of these browsers,
	 * in this order, for those that run in Docker here (REMOTE_URL_* set). Call it
	 * after {@link #loadEnvironmentVariables()}, which sets the browser versions.
	 */
	protected static void prePullRemoteBrowserImages(BrowserNames... browsers) {
		for (BrowserNames browser : browsers) {
			if (isRemote(browser)) {
				DockerImages.prePull(browserImage(browser));
			}
		}
	}

	private static String browserImage(BrowserNames browser) {
		switch (browser) {
			case CHROME:
				return "selenium/standalone-chrome:" + CHROME_VERSION;
			case FIREFOX:
				return "selenium/standalone-firefox:" + FIREFOX_VERSION;
			case EDGE:
				return "selenium/standalone-edge:" + EDGE_VERSION;
			default:
				throw new IllegalArgumentException("No Selenium image for browser " + browser);
		}
	}

	private GenericContainer<?> chromeContainer(String image, long shmSize, int maxBrowserSessions, boolean headless) {
		if (isRemote(BrowserNames.CHROME)) {
			DockerImages.await(image);
		}
		Map<String, String> map = new HashMap<>();
		map.put("SE_OPTS", "--port 4444");
		map.put("SE_EVENT_BUS_PUBLISH_PORT", "4542");
		map.put("SE_EVENT_BUS_SUBSCRIBE_PORT", "4543");
		if (headless) {
			map.put("START_XVFB", "false");
		}
		if (maxBrowserSessions > 1) {
			map.put("SE_NODE_OVERRIDE_MAX_SESSIONS", "true");
			map.put("SE_NODE_MAX_SESSIONS", String.valueOf(maxBrowserSessions));
		}
		GenericContainer<?> chrome = new GenericContainer<>(DockerImageName.parse(image)).withSharedMemorySize(shmSize)
				.withFileSystemBind("/opt/openvidu", "/opt/openvidu").withEnv(map).withNetworkMode("host")
				.waitingFor(waitBrowser);
		return chrome;
	}

	// Connection Quality Group 2: a Chrome container on its OWN isolated network
	// namespace so Pumba
	// can apply netem to ONLY this client's traffic (NOT host networking, which
	// would impair the
	// whole host, SFU included). It joins a DEDICATED, uniquely-named docker
	// network created just
	// for this test (not the shared default bridge), so the impairment never
	// touches any other
	// docker network. Each network is tracked in `netemNetworks` and closed in
	// dispose().
	//
	// The client does NOT need to share the SFU's docker network. Signalling
	// reaches the secure
	// wss://<host-LAN-IP>:7443 URL (host-published by caddy-proxy), and WebRTC
	// media reaches the
	// SFU's advertised host LAN IP candidate (e.g. 10.10.1.203:7900-7999/udp),
	// which the SFU
	// publishes to the host. Any docker bridge can reach a host-published port via
	// the host IP +
	// DNAT — docker's inter-bridge isolation only blocks direct container↔container
	// routing, not
	// the published-port path — and the SFU being ICE-lite means the client just
	// sends to that one
	// candidate and gets replies back via UDP conntrack. So full network isolation
	// works.
	//
	// The WebDriver port 4444 is published to a mapped host port for the
	// RemoteWebDriver, and
	// host.docker.internal (host-gateway) reaches the host-published testapp.
	private GenericContainer<?> chromeContainerNetem(String image, long shmSize, int maxBrowserSessions,
			boolean headless, String containerName) {
		DockerImages.await(image);
		Map<String, String> map = new HashMap<>();
		map.put("SE_OPTS", "--port 4444");
		map.put("SE_EVENT_BUS_PUBLISH_PORT", "4542");
		map.put("SE_EVENT_BUS_SUBSCRIBE_PORT", "4543");
		if (headless) {
			map.put("START_XVFB", "false");
		}
		if (maxBrowserSessions > 1) {
			map.put("SE_NODE_OVERRIDE_MAX_SESSIONS", "true");
			map.put("SE_NODE_MAX_SESSIONS", String.valueOf(maxBrowserSessions));
		}
		Network netemNetwork = Network.builder()
				.createNetworkCmdModifier(cmd -> cmd.withName(containerName + "-net"))
				.build();
		this.netemNetworks.add(netemNetwork);
		GenericContainer<?> chrome = new GenericContainer<>(DockerImageName.parse(image)).withSharedMemorySize(shmSize)
				.withFileSystemBind("/opt/openvidu", "/opt/openvidu").withEnv(map)
				.withNetwork(netemNetwork)
				.withExposedPorts(4444)
				.withExtraHost("host.docker.internal", "host-gateway")
				.withCreateContainerCmdModifier(cmd -> cmd.withName(containerName))
				.waitingFor(waitBrowser);
		if (netemPinnedHostName != null) {
			log.info("Pinning {} to {} in the /etc/hosts of bridged browser {}", netemPinnedHostName,
					netemPinnedHostAddress, containerName);
			chrome.withExtraHost(netemPinnedHostName, netemPinnedHostAddress);
		}
		return chrome;
	}

	/**
	 * Pins the host of {@code url} to its current address in the /etc/hosts of
	 * every bridged ("chromeNetwork") browser created from now on, so that the
	 * browser never has to resolve it.
	 *
	 * Those browsers sit in their own Docker network and reach the SFU through the
	 * deployment's public wildcard name
	 * ({@code <ip-with-dashes>.openvidu-local.dev}, which the TLS certificate is
	 * issued for, so the name cannot simply be replaced by the address). Resolving
	 * it is a real DNS query, and it is the only thing in the connection-quality
	 * tests that depends on the runner having working external DNS at connect
	 * time: every other browser in the suite talks to localhost. When that DNS
	 * blinks, the browser never opens the signaling WebSocket and the test fails
	 * 50 s later waiting for "connected", with the connectivity dump reporting
	 * "bad address" for a name Docker's own resolver still had cached (CI run
	 * 35203642658, where a 3-minute outage also stretched a 3 s "docker pull" to
	 * 171 s).
	 *
	 * Best-effort: if the name cannot be resolved right now (and was not resolved
	 * earlier in this JVM), nothing is pinned and the browser resolves it itself,
	 * exactly as before.
	 */
	protected static void pinHostForNetemBrowser(String url) {
		netemPinnedHostName = null;
		netemPinnedHostAddress = null;
		if (url == null || url.isBlank()) {
			return;
		}
		String host;
		try {
			host = URI.create(url.trim()).getHost();
		} catch (IllegalArgumentException e) {
			log.warn("Not a URL, so nothing to pin for the bridged browsers: {}", url);
			return;
		}
		if (host == null || host.isBlank()) {
			return;
		}
		String address = resolvedHostAddresses.get(host);
		if (address == null) {
			try {
				address = InetAddress.getByName(host).getHostAddress();
				resolvedHostAddresses.put(host, address);
			} catch (UnknownHostException e) {
				log.warn("Could not resolve {} to pin it in the bridged browsers' /etc/hosts ({}). They will have to"
						+ " resolve it through DNS themselves.", host, e.toString());
				return;
			}
		}
		netemPinnedHostName = host;
		netemPinnedHostAddress = address;
	}

	protected String getNetemContainerName(BrowserUser browserUser) {
		return this.netemContainerNames.get(browserUser);
	}

	// scheme://host[:port] of a URL (drops any path/trailing slash), for use as a
	// browser origin.
	private static String originOf(String url) {
		java.net.URI u = java.net.URI.create(url.trim());
		return u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
	}

	private GenericContainer<?> firefoxContainer(String image, long shmSize, int maxBrowserSessions, boolean headless) {
		if (isRemote(BrowserNames.FIREFOX)) {
			DockerImages.await(image);
		}
		Map<String, String> map = new HashMap<>();
		map.put("SE_OPTS", "--port 4445");
		map.put("SE_EVENT_BUS_PUBLISH_PORT", "4544");
		map.put("SE_EVENT_BUS_SUBSCRIBE_PORT", "4545");
		if (headless) {
			map.put("START_XVFB", "false");
		}
		if (maxBrowserSessions > 1) {
			map.put("SE_NODE_OVERRIDE_MAX_SESSIONS", "true");
			map.put("SE_NODE_MAX_SESSIONS", String.valueOf(maxBrowserSessions));
		}
		GenericContainer<?> firefox = new GenericContainer<>(DockerImageName.parse(image)).withSharedMemorySize(shmSize)
				.withFileSystemBind("/opt/openvidu", "/opt/openvidu").withEnv(map).withNetworkMode("host")
				.waitingFor(waitBrowser);
		return firefox;
	}

	private GenericContainer<?> edgeContainer(String image, long shmSize, int maxBrowserSessions, boolean headless) {
		if (isRemote(BrowserNames.EDGE)) {
			DockerImages.await(image);
		}
		Map<String, String> map = new HashMap<>();
		map.put("SE_OPTS", "--port 4446");
		map.put("SE_EVENT_BUS_PUBLISH_PORT", "4546");
		map.put("SE_EVENT_BUS_SUBSCRIBE_PORT", "4547");
		if (headless) {
			map.put("START_XVFB", "false");
		}
		if (maxBrowserSessions > 1) {
			map.put("SE_NODE_OVERRIDE_MAX_SESSIONS", "true");
			map.put("SE_NODE_MAX_SESSIONS", String.valueOf(maxBrowserSessions));
		}
		GenericContainer<?> edge = new GenericContainer<>(DockerImageName.parse(image)).withSharedMemorySize(shmSize)
				.withFileSystemBind("/opt/openvidu", "/opt/openvidu").withEnv(map).withNetworkMode("host")
				.waitingFor(waitBrowser);
		return edge;
	}

	/**
	 * @return the rtsp URI where the stream is served
	 */
	public String startRtspServer(String videoCodec, String audioCodec) throws Exception {

		int rtspPort;
		try (ServerSocket socket = new ServerSocket(0)) {
			rtspPort = socket.getLocalPort();
		}

		DockerImages.await(RTSP_SERVER_IMAGE);
		GenericContainer<?> rtspServerContainer = new GenericContainer<>(DockerImageName.parse(RTSP_SERVER_IMAGE))
				.withCreateContainerCmdModifier(cmd -> cmd.withName("rtsp-" + Math.random() * 100000))
				.withEnv(Map.of("MTX_LOGLEVEL", "info", "MTX_RTSPTRANSPORTS", "tcp", "MTX_RTSPADDRESS", ":" + rtspPort,
						"MTX_HLS", "no", "MTX_RTSP", "yes", "MTX_WEBRTC", "no", "MTX_SRT", "no", "MTX_RTMP", "no",
						"MTX_MOQ", "no", "MTX_API", "no"))
				.withNetworkMode("host")
				.waitingFor(Wait.forLogMessage("^.*\\[RTSP\\] started with listeners on :" + rtspPort + ".*$", 1));

		rtspServerContainer.start();
		containers.add(rtspServerContainer);

		final String RTSP_PATH = "live";
		String mediaFile = getMediaFile(videoCodec != null, audioCodec != null, true);
		String codecs = getCodecs(videoCodec, audioCodec);
		String rtspServerIp = "host.docker.internal";

		// -re paces the publisher at native frame rate, like the live camera it
		// simulates. Without it, cheap codecs (MJPEG, MPEG-4) encode the whole file
		// many times faster than realtime on fast runners: mediamtx discards most
		// frames and, when ffmpeg finishes early and exits, terminates the reader
		// session, killing the ingress mid-test.
		String ffmpegCommand = "ffmpeg -re -i " + mediaFile + " " + codecs + " "
				+ " -async 50 -strict -2 -f rtsp -rtsp_transport tcp rtsp://" + rtspServerIp + ":" + rtspPort + "/"
				+ RTSP_PATH;

		// Clean adjacent white spaces or the ffmpeg command will fail
		ffmpegCommand = ffmpegCommand.trim().replaceAll(" +", " ");

		DockerImages.await(RTSP_SERVER_IMAGE);
		GenericContainer<?> ffmpegPublishContainer = new GenericContainer<>(DockerImageName.parse(RTSP_SERVER_IMAGE))
				.withCreateContainerCmdModifier(cmd -> cmd.withName("ffmpeg-" + Math.random() * 100000))
				.withFileSystemBind(ingressMediaDir.toString(), "/media", BindMode.READ_ONLY)
				.withEnv("MTX_PATHS_RTSP_RUNONINIT", ffmpegCommand)
				.withExtraHost("host.docker.internal", "host-gateway")
				.waitingFor(Wait.forLogMessage(".*Press \\[q\\] to stop.*", 1));

		ffmpegPublishContainer.start();
		containers.add(ffmpegPublishContainer);

		// e.g. "[path live] stream is available and online, 2 tracks (H264, Opus)"
		if (videoCodec != null) {
			String expectedVideoCodecLogValue = FFMPEG_VIDEO_CODEC_NAMES.get(videoCodec).getRight();
			String regex = ".*\\[path " + RTSP_PATH + "\\] stream is available.*\\(.*(?i)(" + expectedVideoCodecLogValue
					+ ").*\\).*";
			waitUntilLog(rtspServerContainer, regex, 15);
		}
		if (audioCodec != null) {
			String expectedValue = FFMPEG_AUDIO_CODEC_NAMES.get(audioCodec).getRight();
			String regex = ".*\\[path " + RTSP_PATH + "\\] stream is available.*\\(.*(?i)(" + expectedValue
					+ ").*\\).*";
			waitUntilLog(rtspServerContainer, regex, 15);
		}

		return "rtsp://host.docker.internal:" + rtspPort + "/" + RTSP_PATH;
	}

	/**
	 * @return the srt URI where the stream is served
	 */
	public String startSrtServer(String videoCodec, String audioCodec) throws Exception {

		int srtPort;
		try (DatagramSocket socket = new DatagramSocket(0)) {
			srtPort = socket.getLocalPort();
		}
		String hostGatewayIp = getDockerHostGatewayIp();
		int unusedRtspPort;
		try (ServerSocket socket = new ServerSocket(0)) {
			unusedRtspPort = socket.getLocalPort();
		}

		String mediaFile = getMediaFile(videoCodec != null, audioCodec != null, true);
		String codecs = getCodecs(videoCodec, audioCodec);

		// -re: see startRtspServer.
		String ffmpegCommand = "ffmpeg -re -i " + mediaFile + " " + codecs + " -strict -2 -f mpegts srt://"
				+ hostGatewayIp
				+ ":" + srtPort + "?mode=listener";

		// Clean adjacent white spaces or the ffmpeg command will fail
		ffmpegCommand = ffmpegCommand.trim().replaceAll(" +", " ");

		DockerImages.await(RTSP_SERVER_IMAGE);
		GenericContainer<?> srtServerContainer = new GenericContainer<>(DockerImageName.parse(RTSP_SERVER_IMAGE))
				.withCreateContainerCmdModifier(cmd -> cmd.withName("ffmpeg-" + Math.random() * 100000))
				.withEnv(Map.ofEntries(Map.entry("MTX_LOGLEVEL", "info"), Map.entry("MTX_RTSPTRANSPORTS", "tcp"),
						Map.entry("MTX_RTSPADDRESS", ":" + unusedRtspPort), Map.entry("MTX_HLS", "no"),
						Map.entry("MTX_RTSP", "yes"), Map.entry("MTX_WEBRTC", "no"), Map.entry("MTX_SRT", "no"),
						Map.entry("MTX_RTMP", "no"), Map.entry("MTX_MOQ", "no"), Map.entry("MTX_API", "no"),
						Map.entry("MTX_PATHS_RTSP_RUNONINIT", ffmpegCommand)))
				.withFileSystemBind(ingressMediaDir.toString(), "/media", BindMode.READ_ONLY)
				.withNetworkMode("host")
				.waitingFor(Wait.forLogMessage(".*" + Pattern.quote(mediaFile) + ".+", 1));

		srtServerContainer.start();
		containers.add(srtServerContainer);

		return "srt://host.docker.internal:" + srtPort;
	}

	/**
	 * Starts a WHIP client: ffmpeg's WHIP muxer, sending a test pattern as H.264
	 * and a 440 Hz tone as Opus until the container is stopped. Returns once its
	 * WHIP session is established (the offer answered and DTLS connected).
	 *
	 * @param whipEndpoint where the client posts its offer: for a WHIP ingress,
	 *                     its URL, a slash and its stream key
	 */
	public GenericContainer<?> startWhipPublisher(String whipEndpoint) {
		// The WHIP muxer only sends H.264 without B-frames and Opus at 48 kHz in
		// stereo. It answers a NACK with a retransmission but ignores a PLI (a muxer
		// cannot ask the encoder for a keyframe), so the video has a keyframe every
		// second (-g 30 at 30 fps), where a subscriber starts decoding. With libx264
		// it announces the Baseline profile (profile-level-id 4200xx), not the
		// Constrained Baseline one of the browsers (42e0xx).
		// "-loglevel verbose" is what makes it log the line this method waits for
		String[] ffmpegArgs = { "-hide_banner", "-nostats", "-loglevel", "verbose",
				"-re", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30",
				"-re", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000",
				"-c:v", "libx264", "-profile:v", "baseline", "-pix_fmt", "yuv420p", "-bf", "0", "-g", "30",
				"-tune", "zerolatency",
				"-c:a", "libopus", "-ar", "48000", "-ac", "2",
				"-f", "whip", whipEndpoint };

		// The ffmpeg of the tests (Ffmpeg.IMAGE). Its WHIP muxer (in 8.1 and 9.1)
		// tries only the first host candidate of the answer and gives up when it is
		// not UDP ("Protocol tcp is not supported by RTC"); the server lists the
		// candidates of a WHIP answer by priority, UDP first, since
		// OpenVidu/openvidu-livekit#37, so its ICE-TCP candidate never comes first.
		// On the host network, as a client on this machine: the endpoint is the one
		// the server gives (http://localhost:8085/whip in openvidu-local-deployment),
		// and the media goes to an ICE candidate of the server or of the ingress
		// service
		DockerImages.await(Ffmpeg.IMAGE);
		GenericContainer<?> whipPublisherContainer = new GenericContainer<>(DockerImageName.parse(Ffmpeg.IMAGE))
				.withCreateContainerCmdModifier(
						cmd -> cmd.withName("whip-" + Math.random() * 100000).withEntrypoint("/ffmpeg"))
				.withCommand(ffmpegArgs)
				.withNetworkMode("host")
				.waitingFor(Wait.forLogMessage(".*DTLS handshake is done.*", 1));

		whipPublisherContainer.start();
		containers.add(whipPublisherContainer);

		return whipPublisherContainer;
	}

	/**
	 * Stops a WHIP client the way a client ends its stream: ffmpeg gets a SIGTERM
	 * and deletes its WHIP session (HTTP DELETE) before it exits.
	 */
	public void stopWhipPublisher(GenericContainer<?> whipPublisherContainer) {
		DockerClientFactory.instance().client().stopContainerCmd(whipPublisherContainer.getContainerId())
				.withTimeout(10).exec();
	}

	/**
	 * The host address that host.docker.internal resolves to inside containers
	 * created with host-gateway: the gateway of Docker's default bridge network.
	 */
	private String getDockerHostGatewayIp() {
		return DockerClientFactory.instance().client().inspectNetworkCmd().withNetworkId("bridge").exec().getIpam()
				.getConfig().get(0).getGateway();
	}

	public void startServerSdkPublisher(String sdk, String roomName, String codec) throws Exception {
		startServerSdkPublisher(sdk, roomName, codec, 1);
	}

	// Dependency cache volumes of the server SDK publishers, one per SDK, created
	// on first use and alive only for this JVM.
	private static final Map<String, String> SDK_CACHE_VOLUMES = new ConcurrentHashMap<>();

	/**
	 * Name of the dependency cache volume of the given SDK for this JVM, creating
	 * it on first use. The volume carries the Testcontainers session labels, so
	 * Ryuk removes it when the JVM ends, the same way it removes the containers;
	 * a shutdown hook removes it too for the runs that disable Ryuk.
	 */
	private static String sdkCacheVolume(String sdk) {
		return SDK_CACHE_VOLUMES.computeIfAbsent(sdk, s -> {
			String name = "openvidu-e2e-sdk-cache-" + s + "-" + DockerClientFactory.SESSION_ID;
			Map<String, String> labels = new HashMap<>(DockerClientFactory.DEFAULT_LABELS);
			labels.put(DockerClientFactory.TESTCONTAINERS_SESSION_ID_LABEL, DockerClientFactory.SESSION_ID);
			DockerClientFactory.instance().client().createVolumeCmd().withName(name).withLabels(labels).exec();
			Runtime.getRuntime().addShutdownHook(new Thread(() -> {
				try {
					DockerClientFactory.instance().client().removeVolumeCmd(name).exec();
				} catch (Exception e) {
					// Already removed by Ryuk, or still used by a container Ryuk is
					// about to remove together with the volume
				}
			}));
			return name;
		});
	}

	/**
	 * How the publisher program of a server SDK is built and run: its runtime
	 * image (a stage of src/test/resources/sdk-publishers.Dockerfile, which
	 * Dependabot keeps up to date), the command that installs its toolchain and
	 * dependencies and compiles it into the /cache volume, the command that runs
	 * it (which still does both, from the cache), how many minutes each may take
	 * and the environment of both.
	 */
	private record SdkPublisher(String image, String prepareCommand, String runCommand, int timeoutMinutes,
			Map<String, String> env) {
	}

	// The server SDKs with a publisher program in src/test/resources/<sdk>-publisher
	protected static final List<String> SERVER_SDKS = List.of("go", "node", "python", "rust", "dotnet");

	protected static String[] serverSdkPublisherImages() {
		return SERVER_SDKS.stream().map(sdk -> sdkPublisher(sdk).image()).distinct().toArray(String[]::new);
	}

	private static SdkPublisher sdkPublisher(String sdk) {
		String image = PinnedImages.get(OpenViduTestE2e.class, "/sdk-publishers.Dockerfile", sdk);
		Map<String, String> env = new HashMap<>();
		switch (sdk) {
			case "go":
				env.put("GOMODCACHE", "/cache/gomod");
				env.put("GOCACHE", "/cache/gobuild");
				return new SdkPublisher(image, "go build -o /dev/null .", "go run .", 5, env);
			case "node":
				env.put("npm_config_cache", "/cache/npm");
				String npmInstall = "npm install --no-audit --no-fund --loglevel=error";
				return new SdkPublisher(image, npmInstall, npmInstall + " && node main.mjs", 5, env);
			case "python":
				env.put("PIP_CACHE_DIR", "/cache/pip");
				String pipInstall = "pip install -q -r requirements.txt";
				return new SdkPublisher(image, pipInstall, pipInstall + " && python main.py", 5, env);
			case "rust":
				// webrtc-sys links a prebuilt libwebrtc that requires clang++ >= 21
				// (apt.llvm.org); the first build compiles the whole livekit crate
				// graph
				String clang = "apt-get update -qq >/dev/null && apt-get install -y -qq lsb-release gnupg >/dev/null"
						+ " && wget -qO /tmp/llvm.sh https://apt.llvm.org/llvm.sh && bash /tmp/llvm.sh 21 >/dev/null 2>&1";
				env.put("CARGO_HOME", "/cache/cargo");
				env.put("CARGO_TARGET_DIR", "/cache/cargo-target");
				env.put("CC", "clang-21");
				env.put("CXX", "clang++-21");
				return new SdkPublisher(image, clang + " && cargo build --release --locked",
						clang + " && cargo run --release --locked", 30, env);
			case "dotnet":
				env.put("NUGET_PACKAGES", "/cache/nuget");
				env.put("DOTNET_CLI_TELEMETRY_OPTOUT", "1");
				return new SdkPublisher(image, "dotnet build -c Release", "dotnet run -c Release", 10, env);
			default:
				throw new IllegalArgumentException("Unknown server SDK publisher: " + sdk);
		}
	}

	/**
	 * A container of the given SDK's image that mounts its publisher program
	 * read-only at /app and the SDK's cache volume at /cache, copies the program to
	 * /work and runs the command there. Its output is logged as [&lt;sdk&gt;-&lt;role&gt;].
	 */
	private GenericContainer<?> sdkPublisherContainer(String sdk, String role, String image, Map<String, String> env,
			String command) {
		DockerImages.await(image);
		String programDir = Paths.get("src/test/resources/" + sdk + "-publisher").toAbsolutePath().toString();
		String cacheVolume = sdkCacheVolume(sdk);
		return new GenericContainer<>(DockerImageName.parse(image))
				.withCreateContainerCmdModifier(
						cmd -> cmd.withName(sdk + "-" + role + "-" + (int) (Math.random() * 100000)))
				.withCreateContainerCmdModifier(cmd -> mountVolume(cmd, cacheVolume, "/cache", false))
				.withNetworkMode("host").withFileSystemBind(programDir, "/app", BindMode.READ_ONLY).withEnv(env)
				.withCommand("sh", "-c", "mkdir -p /work && cp -r /app/. /work && cd /work && " + command)
				.withLogConsumer(frame -> log.info("[{}-{}] {}", sdk, role, frame.getUtf8String().stripTrailing()));
	}

	// Mounts a Docker volume in the container. Not withFileSystemBind: it resolves
	// its first argument as a host path
	private static void mountVolume(CreateContainerCmd cmd, String volume, String target, boolean readOnly) {
		List<Mount> mounts = new ArrayList<>();
		if (cmd.getHostConfig().getMounts() != null) {
			mounts.addAll(cmd.getHostConfig().getMounts());
		}
		mounts.add(new Mount().withType(MountType.VOLUME).withSource(volume).withTarget(target).withReadOnly(readOnly));
		cmd.getHostConfig().withMounts(mounts);
	}

	// Server SDKs whose publisher program is already prepared in this JVM
	private static final Set<String> PREPARED_SDK_PUBLISHERS = ConcurrentHashMap.newKeySet();

	/**
	 * Pulls the image of the given SDK's publisher program and runs its prepare
	 * command (toolchain, dependencies and compilation into the SDK's cache volume),
	 * once per JVM. Call it before creating the room the publisher will join: the
	 * first preparation of an SDK takes minutes (rust: image pull, clang install and
	 * the build of the whole livekit crate graph), and OpenVidu in evaluation mode
	 * closes every room after 5 minutes. Fails if the command does not exit with 0.
	 */
	public void prepareServerSdkPublisher(String sdk) {
		synchronized (PREPARED_SDK_PUBLISHERS) {
			if (PREPARED_SDK_PUBLISHERS.contains(sdk)) {
				return;
			}
			SdkPublisher publisher = sdkPublisher(sdk);
			long start = System.currentTimeMillis();
			try (GenericContainer<?> container = sdkPublisherContainer(sdk, "prepare", publisher.image(),
					publisher.env(), publisher.prepareCommand())
					.withStartupCheckStrategy(new OneShotStartupCheckStrategy()
							.withTimeout(Duration.ofMinutes(publisher.timeoutMinutes())))) {
				container.start();
			}
			log.info("{} SDK publisher prepared in {} s", sdk, (System.currentTimeMillis() - start) / 1000);
			PREPARED_SDK_PUBLISHERS.add(sdk);
		}
	}

	/**
	 * Starts a LiveKit server RTC SDK participant (a minimal program at
	 * src/test/resources/&lt;sdk&gt;-publisher) in a plain runtime container
	 * that joins the given room and publishes a single video track with the
	 * given codec (vp8, h264, vp9 or av1) as one plain RTP encoding: without
	 * simulcast for VP8/H264 and without SVC (scalabilityMode L1T1) for VP9/AV1.
	 *
	 * The container mounts the program read-only at /app, copies it to /work and
	 * runs it there. /cache is a Docker volume that exists only for the current
	 * test JVM (see {@link #sdkCacheVolume}): nothing of a previous run or of
	 * another job on the same machine reaches the program, while the publishers
	 * of one SDK still share their downloads (and the rust build, which takes up
	 * to 30 minutes from cold) within the run. Run
	 * {@link #prepareServerSdkPublisher} before creating the room, so that the
	 * room does not wait for that. Returns once the program logs TRACK_PUBLISHED.
	 * The container is stopped automatically on test dispose.
	 */
	public void startServerSdkPublisher(String sdk, String roomName, String codec, int layers) throws Exception {
		if (layers < 1 || layers > 3) {
			throw new IllegalArgumentException("Unsupported number of video layers: " + layers);
		}
		SdkPublisher publisher = sdkPublisher(sdk);
		Map<String, String> env = new HashMap<>(publisher.env());
		// Publishers receive a ready-made token: it keeps the programs shorter
		// (no per-SDK token dependency) and works with any api secret length
		AccessToken accessToken = new AccessToken(LIVEKIT_API_KEY, LIVEKIT_API_SECRET);
		accessToken.setIdentity(sdk + "-publisher");
		accessToken.addGrants(new RoomJoin(true), new RoomName(roomName), new CanPublish(true));
		env.put("LIVEKIT_URL", LIVEKIT_URL);
		env.put("LIVEKIT_TOKEN", accessToken.toJwt());
		env.put("VIDEO_CODEC", codec);
		env.put("VIDEO_LAYERS", String.valueOf(layers));

		GenericContainer<?> publisherContainer = sdkPublisherContainer(sdk, "publisher", publisher.image(), env,
				publisher.runCommand())
				.waitingFor(Wait.forLogMessage("^.*TRACK_PUBLISHED.*$", 1)
						.withStartupTimeout(Duration.ofMinutes(publisher.timeoutMinutes())));

		if ("go".equals(sdk)) {
			// The Go SDK sends pre-encoded media: loop a real (decodable) 5s
			// file generated with the host's ffmpeg (Annex-B for H264, IVF for
			// VP8/VP9/AV1). The FFI-based SDKs (node, python, rust, dotnet)
			// encode raw frames themselves.
			final String encoder;
			switch (codec) {
				case "h264":
					encoder = "-c:v libx264 -profile:v baseline -level 3.1 -x264-params keyint=30:scenecut=0 -f h264";
					break;
				case "vp8":
					encoder = "-c:v libvpx -g 30 -f ivf";
					break;
				case "vp9":
					encoder = "-c:v libvpx-vp9 -g 30 -f ivf";
					break;
				case "av1":
					encoder = "-c:v libaom-av1 -usage realtime -cpu-used 8 -g 30 -f ivf";
					break;
				default:
					throw new IllegalArgumentException("Unknown video codec: " + codec);
			}
			Path mediaDir = Files.createTempDirectory("go-publisher-media");
			// One file per layer: the single encoding or the simulcast layers
			// (must match the sizes declared by go-publisher/main.go)
			final Map<String, String> layerSizes;
			switch (layers) {
				case 1:
					layerSizes = Map.of("VIDEO_FILE", "640x480");
					break;
				case 2:
					layerSizes = Map.of("VIDEO_FILE_LOW", "320x240", "VIDEO_FILE_HIGH", "640x480");
					break;
				default:
					layerSizes = Map.of("VIDEO_FILE_LOW", "320x180", "VIDEO_FILE_MEDIUM", "640x360", "VIDEO_FILE_HIGH",
							"1280x720");
					break;
			}
			for (Map.Entry<String, String> layer : layerSizes.entrySet()) {
				Path videoFile = mediaDir
						.resolve("test-video-" + layer.getValue() + "." + ("h264".equals(codec) ? "h264" : "ivf"));
				commandLine.executeCommand(Ffmpeg.shellCommand("ffmpeg", "-y -f lavfi -i testsrc=size="
						+ layer.getValue() + ":rate=30 -t 5 -pix_fmt yuv420p " + encoder + " " + videoFile), 120);
				if (!Files.exists(videoFile) || Files.size(videoFile) == 0) {
					Assertions.fail("ffmpeg could not generate the " + codec + " test file " + videoFile);
				}
				publisherContainer.withEnv(layer.getKey(), "/media/" + videoFile.getFileName());
			}
			publisherContainer.withFileSystemBind(mediaDir.toString(), "/media", BindMode.READ_ONLY);
		}

		publisherContainer.start();
		containers.add(publisherContainer);
	}

	// The address at which the emulator reaches the loopback interface of its host
	private static final String ANDROID_EMULATOR_HOST_LOOPBACK = "10.0.2.2";
	private static final int APPIUM_PORT = 4723;
	private static final Object ANDROID_APP_BUILD_LOCK = new Object();
	// The apps already built in this JVM
	private static final Set<AndroidApp> androidAppsBuilt = ConcurrentHashMap.newKeySet();

	// The browsers of ANDROID_IMAGE, with their WebDriver servers and their versions
	// (docker/openvidu-test-e2e-android/Dockerfile)
	private static final String ANDROID_BROWSERS_DIR = "/opt/browsers";

	// The Android emulator, shared by the tests of the JVM (see prepareAndroidEmulator)
	private static GenericContainer<?> androidEmulator;
	// Whether the next test may use it: not from the start of a test until its app
	// or browser is open, nor after a test that failed with it
	private static volatile boolean androidEmulatorReusable = false;
	// The APKs installed in it, which a new emulator has none of
	private static final Set<String> androidEmulatorApks = ConcurrentHashMap.newKeySet();
	/** The emulator's default network, its Wi-Fi, as {@link #androidNetworkChange()} last saw it */
	private static volatile String androidNetwork = "none";

	/**
	 * Whether this host can run the Android emulator, which needs KVM: without it,
	 * booting would take tens of minutes. The device only has to exist: the
	 * emulator runs as root in its container, which Docker gives the device, so the
	 * user running the tests needs no access to it (a CI runner's user may not be in
	 * the kvm group)
	 */
	protected static boolean isAndroidEmulatorSupported() {
		return Files.exists(Paths.get("/dev/kvm"));
	}

	/**
	 * Queues in the background the pull of {@link #ANDROID_IMAGE} (about 5.6 GB), on
	 * hosts that can run the emulator only. Call it after
	 * {@link #loadEnvironmentVariables()}, which may override the image.
	 */
	protected static void prePullAndroidImage() {
		if (isAndroidEmulatorSupported()) {
			DockerImages.prePull(ANDROID_IMAGE);
		}
	}

	/**
	 * Builds the APK of the Android app (src/test/resources/&lt;directory&gt;) in a
	 * container of {@link #ANDROID_IMAGE}, once per JVM, one app at a time. Like
	 * the server SDK publishers, the program is mounted read-only at /app and built
	 * in /work, and the "android" cache volume (see {@link #sdkCacheVolume}) keeps
	 * the downloads of its build (Gradle's, npm's, pub's) and the APK for the rest
	 * of the run. The first build of an app downloads its build tools and its
	 * LiveKit SDK, and the React Native app compiles C++ code, which takes minutes:
	 * {@link #setupAndroidApp} calls it before any Room exists.
	 */
	protected void prepareAndroidApp(AndroidApp app) {
		synchronized (ANDROID_APP_BUILD_LOCK) {
			if (androidAppsBuilt.contains(app)) {
				return;
			}
			DockerImages.await(ANDROID_IMAGE);
			String appDir = Paths.get("src/test/resources/" + app.directory).toAbsolutePath().toString();
			String cacheVolume = sdkCacheVolume("android");
			// Without the output and the SDK path of a build made on the developer's machine
			String build = "mkdir -p /work " + Paths.get(app.apk()).getParent() + " && cp -r /app/. /work && cd /work && "
					+ app.buildCommand + app.apk();
			String logName = app.directory + "-build";
			long start = System.currentTimeMillis();
			try (GenericContainer<?> builder = new GenericContainer<>(DockerImageName.parse(ANDROID_IMAGE))
					.withCreateContainerCmdModifier(cmd -> cmd.withName(logName + "-" + (int) (Math.random() * 100000)))
					.withCreateContainerCmdModifier(cmd -> mountVolume(cmd, cacheVolume, "/cache", false))
					.withNetworkMode("host").withFileSystemBind(appDir, "/app", BindMode.READ_ONLY)
					.withEnv("GRADLE_USER_HOME", "/cache/gradle").withEnv(app.env).withCommand("bash", "-c", build)
					.withLogConsumer(frame -> log.info("[{}] {}", logName, frame.getUtf8String().stripTrailing()))
					.withStartupCheckStrategy(new OneShotStartupCheckStrategy().withTimeout(Duration.ofMinutes(20)))) {
				builder.start();
			}
			log.info("{} app built in {} s", app, (System.currentTimeMillis() - start) / 1000);
			androidAppsBuilt.add(app);
		}
	}

	/** Opens the native Android app (see {@link #setupAndroidApp(AndroidApp)}) */
	protected AndroidAppUser setupAndroidApp() throws Exception {
		return this.setupAndroidApp(AndroidApp.NATIVE);
	}

	/**
	 * Opens the Android app through Appium, in the Android emulator that the tests
	 * of this JVM share (see {@link #prepareAndroidEmulator()}), where it is
	 * installed with every permission granted. Its process is killed before, and
	 * Appium opens it again, so it starts with no Room and with the switches of its
	 * layout. The test is skipped (not failed) on a host without KVM, where the
	 * emulator would need tens of minutes to boot.
	 *
	 * Like the browsers, the emulator shares the host's network: the app reaches
	 * the host's localhost at 10.0.2.2 (see {@link #livekitUrlForAndroidEmulator()}),
	 * and the WebRTC media leaves through the emulator's NAT towards the candidates
	 * the server advertises.
	 */
	protected AndroidAppUser setupAndroidApp(AndroidApp app) throws Exception {
		AndroidResults.appOpened(app);
		Assumptions.assumeTrue(isAndroidEmulatorSupported(),
				"The Android emulator needs KVM, and /dev/kvm is missing on this host");
		prepareAndroidApp(app);
		prepareAndroidEmulator();
		installInAndroidEmulator(app.apk(), true);

		UiAutomator2Options options = new UiAutomator2Options().setAppPackage(app.packageName)
				.setAppActivity(".MainActivity").setNoReset(true).setNewCommandTimeout(Duration.ofMinutes(10))
				// On a new emulator, Appium installs its UiAutomator2 server first
				.setUiautomator2ServerInstallTimeout(Duration.ofMinutes(2))
				.setUiautomator2ServerLaunchTimeout(Duration.ofMinutes(2)).setAdbExecTimeout(Duration.ofMinutes(1));
		// The app keeps drawing video and its status, so it is never idle: by default
		// UiAutomator2 would wait up to 10 s for it before every command
		options.setCapability("appium:settings[waitForIdleTimeout]", 0);
		AndroidAppUser user = new AndroidAppUser("AndroidUser", 50,
				URI.create("http://localhost:" + APPIUM_PORT).toURL(), options);
		this.browserUsers.add(user);
		androidEmulatorReusable = true;
		return user;
	}

	/**
	 * Opens a browser of the Android emulator that the tests of this JVM share (see
	 * {@link #prepareAndroidEmulator()}): "chrome" (Google Chrome) or "firefox"
	 * (Firefox for Android), which {@link #ANDROID_IMAGE} has, with the WebDriver
	 * server of each, and which is installed in the emulator the first time a test
	 * needs it. Appium drives it, and every session starts it anew with no data of
	 * an earlier one. Skipped (not failed) on a host without KVM.
	 *
	 * The browser reaches the testapp and the server at the URLs of the desktop
	 * browsers, APP_URL and LIVEKIT_URL: when their host is localhost, which inside
	 * the emulator is the emulator itself, their ports are forwarded to the host's
	 * localhost (adb reverse), which keeps the page a secure context, as only
	 * localhost is over plain http, and lets it open a ws:// connection.
	 */
	protected BrowserUser setupAndroidBrowser(String browser) throws Exception {
		AndroidResults.browserOpened(browser);
		Assumptions.assumeTrue(isAndroidEmulatorSupported(),
				"The Android emulator needs KVM, and /dev/kvm is missing on this host");
		DockerImages.await(ANDROID_IMAGE);
		prepareAndroidEmulator();
		for (String url : List.of(APP_URL, LIVEKIT_URL)) {
			reverseLocalhostPortInAndroidEmulator(url);
		}
		final URL appium = URI.create("http://localhost:" + APPIUM_PORT).toURL();
		BrowserUser user;
		switch (browser) {
			case "chrome":
				// The Chrome of some system images runs on a static library of its own,
				// which goes first. The image has it only for a Chrome that needs it
				final String trichrome = ANDROID_BROWSERS_DIR + "/trichrome-library.apk";
				if (androidEmulator.execInContainer("test", "-f", trichrome).getExitCode() == 0) {
					installInAndroidEmulator(trichrome, false);
				}
				installInAndroidEmulator(ANDROID_BROWSERS_DIR + "/chrome.apk", true);
				user = new AndroidChromeUser("TestUser", 50, appium, ANDROID_BROWSERS_DIR + "/chromedriver");
				grantLocalNetworkPermissionInAndroidEmulator(AndroidChromeUser.PACKAGE);
				break;
			case "firefox":
				installInAndroidEmulator(ANDROID_BROWSERS_DIR + "/firefox.apk", true);
				user = new AndroidFirefoxUser("TestUser", 50, appium);
				grantLocalNetworkPermissionInAndroidEmulator(AndroidFirefoxUser.PACKAGE);
				break;
			default:
				throw new IllegalArgumentException("No Android browser " + browser);
		}
		ExecResult versions = androidEmulator.execInContainer("cat", ANDROID_BROWSERS_DIR + "/versions");
		AndroidResults.browserVersions(versions.getStdout());
		log.info("Android {} open in the emulator. Browsers of the image: {}", browser,
				versions.getStdout().strip().replace('\n', ' '));
		androidEmulatorReusable = true;
		return user;
	}

	/**
	 * Gives the test the Android emulator that the tests of this JVM share
	 * ({@link #ANDROID_IMAGE}, with an Appium server). The first test boots it,
	 * which takes about a minute. Every later test gets it as the first one did:
	 * the Android apps and the browsers are stopped, its only network, the Wi-Fi,
	 * is up (see {@link #useOnlyWifiInAndroidEmulator()}; the reconnection test
	 * turns it off and on) and its logcat is empty. An emulator that stopped
	 * answering, or that a failed test was using (see
	 * {@link #discardAndroidEmulator()}), is replaced by a new one, whatever state
	 * it was left in, and so is, once, an emulator whose Wi-Fi does not come up:
	 * in CI run 48128315242 the first emulator of the job, booted in 183 s, had no
	 * network at all 60 s later, and the next test's emulator had its Wi-Fi in
	 * 9 s. {@link #stopAndroidEmulator()} stops it after the tests.
	 */
	private void prepareAndroidEmulator() throws Exception {
		boolean reuse = androidEmulatorReusable && isAndroidEmulatorHealthy();
		androidEmulatorReusable = false;
		if (reuse) {
			List<String> packages = new ArrayList<>(List.of(AndroidChromeUser.PACKAGE, AndroidFirefoxUser.PACKAGE));
			for (AndroidApp app : AndroidApp.values()) {
				packages.add(app.packageName);
			}
			for (String app : packages) {
				androidShell("am", "force-stop", app);
			}
			androidShell("cmd", "connectivity", "airplane-mode", "disable");
			androidShell("logcat", "-b", "all", "-c");
			log.info("Android emulator reused: apps and browsers stopped, logcat cleared");
		} else {
			stopAndroidEmulator();
			startAndroidEmulator();
		}
		try {
			useOnlyWifiInAndroidEmulator();
		} catch (AssertionError e) {
			String replaced = e.getMessage() + " (" + androidWifiState() + "): a new emulator was booted";
			log.warn(replaced);
			AndroidResults.emulatorReplaced(replaced);
			stopAndroidEmulator();
			startAndroidEmulator();
			useOnlyWifiInAndroidEmulator();
		}
	}

	/**
	 * Has the emulator stay on its Wi-Fi when the machine is too busy for it. The
	 * kernel takes an access point for gone when it misses 7 beacons in a row (0.7
	 * s) and then gets no answer to a probe in 0.5 s, and an emulator short of CPU
	 * does miss them, although its access point is virtual and always there. Its
	 * Wi-Fi was then down for 5 to 25 s in the middle of a test
	 * ("CTRL-EVENT-BEACON-LOSS" and "CTRL-EVENT-DISCONNECTED ... reason=4
	 * locally_generated=1" of wpa_supplicant, in the diagnostics of CI runs
	 * 52991816445 and 52991820979). The probe now has 30 s to be answered.
	 */
	private void keepWifiOfBusyAndroidEmulator() throws Exception {
		androidShell("su", "root", "sh", "-c", "'echo 30000 > /sys/module/mac80211/parameters/probe_wait_ms'");
	}

	/** What the emulator says of its Wi-Fi, for the log: cmd wifi status and wlan0 */
	private String androidWifiState() {
		try {
			String state = androidShell("cmd", "wifi", "status") + "\n"
					+ androidShell("ip", "-brief", "address", "show", "wlan0");
			state = state.strip().replaceAll("\\s*\\R\\s*", "; ").replaceAll(" {2,}", " ");
			return state.length() > 600 ? state.substring(0, 600) + "..." : state;
		} catch (Exception | AssertionError e) {
			return "its Wi-Fi state could not be read: " + e.getMessage();
		}
	}

	/**
	 * Leaves the emulator with a single network, its Wi-Fi, and waits until that is
	 * its default network, validated. The emulator boots with two: mobile data
	 * (eth0, 10.0.2.15) and Wi-Fi (wlan0, 10.0.2.16), which becomes the default
	 * network once validated, a few seconds after mobile data, while mobile data
	 * stays up behind it. Whenever Android re-evaluated the Wi-Fi and found it
	 * without internet (its validation probe to Google, a data stall), it moved
	 * the default network to mobile data, and back later, and every LiveKit SDK in
	 * the emulator reconnected in the middle of a test, as on a phone that changes
	 * networks: the Flutter app resumed its session on "cellular" 10 s after
	 * joining in CI run 47515095753, then joined again, and the test ran out of
	 * time; in CI run 47515099811 the apps joined on "cellular" for 20 minutes
	 * before the Wi-Fi took over. With mobile data off there is nothing to move
	 * to, and captive_portal_mode 0 has Android take the Wi-Fi as validated
	 * without probing it. After the reconnection test's airplane mode, the Wi-Fi
	 * is back in about 4 s.
	 */
	private void useOnlyWifiInAndroidEmulator() throws Exception {
		keepWifiOfBusyAndroidEmulator();
		androidShell("settings", "put", "global", "captive_portal_mode", "0");
		androidShell("svc", "data", "disable");
		final long start = System.currentTimeMillis();
		final long deadline = start + Duration.ofSeconds(60).toMillis();
		final Pattern defaultNetwork = Pattern.compile("(?m)^Active default network: (\\S+)");
		final Pattern network = Pattern.compile("^  NetworkAgentInfo\\{network\\{(\\d+)\\}.*?ni\\{(\\w+)[^ ]* (\\w+)");
		String networks;
		String wifiNetwork;
		while (true) {
			String dump = androidShell("dumpsys", "connectivity");
			Matcher defaultMatcher = defaultNetwork.matcher(dump);
			String defaultId = defaultMatcher.find() ? defaultMatcher.group(1) : "none";
			wifiNetwork = defaultId;
			List<String> current = new ArrayList<>();
			boolean wifiDefault = false;
			for (String line : dump.split("\\R")) {
				Matcher matcher = network.matcher(line);
				if (matcher.find()) {
					boolean validated = line.contains("IS_VALIDATED");
					current.add(matcher.group(1) + " " + matcher.group(2) + " " + matcher.group(3)
							+ (validated ? " validated" : " not validated"));
					wifiDefault |= matcher.group(1).equals(defaultId) && matcher.group(2).equals("WIFI")
							&& matcher.group(3).equals("CONNECTED") && validated;
				}
			}
			networks = "default network " + defaultId + ", networks " + current;
			if (wifiDefault && current.size() == 1) {
				break;
			}
			if (System.currentTimeMillis() > deadline) {
				Assertions.fail("The Android emulator's Wi-Fi is not its only network, validated, after 60 s: "
						+ networks);
			}
			Thread.sleep(500);
		}
		androidNetwork = wifiNetwork;
		log.info("Android emulator on Wi-Fi only ({}, after {} ms)", networks, System.currentTimeMillis() - start);
	}

	/**
	 * How the emulator's network changed since the test started, or since this was
	 * last asked, if it did: its default network is no longer the Wi-Fi network it
	 * was then. When the emulator's Wi-Fi goes down, Android brings it back as a new
	 * network, with a new id. Null if the network did not change, or if the
	 * emulator does not say.
	 */
	protected String androidNetworkChange() {
		try {
			Matcher matcher = Pattern.compile("(?m)^Active default network: (\\S+)")
					.matcher(androidShell("dumpsys", "connectivity"));
			String now = matcher.find() ? matcher.group(1) : "none";
			String before = androidNetwork;
			if (now.equals(before)) {
				return null;
			}
			androidNetwork = now;
			return "its default network was " + before + " and is " + now;
		} catch (Exception | AssertionError e) {
			log.warn("Could not read the network of the Android emulator: {}", e.toString());
			return null;
		}
	}

	/**
	 * {@link #androidNetworkChange()} for a change that the test did not make: it
	 * also logs {@link #androidNetworkEvents()}, so that the log of a test that
	 * waited out the outage, and passed, says how the emulator lost its network
	 */
	protected String androidNetworkOutage() {
		String change = androidNetworkChange();
		if (change != null) {
			log.warn("The Android emulator lost its network: {}\n{}", change, androidNetworkEvents());
		}
		return change;
	}

	/*
	 * The lines of the logcat that tell how the emulator's Wi-Fi went down and came
	 * back: the supplicant's connection events (with the reason of a
	 * disconnection), Android's Wi-Fi state machine, DHCP and the networks that
	 * ConnectivityService connects, disconnects and makes the default one. In CI
	 * run 47548732714 the Wi-Fi went down for 19 s in the middle of a test, and
	 * nothing in the diagnostics said why.
	 */
	private static final Pattern ANDROID_NETWORK_EVENT = Pattern.compile("\\s([VDIWEF]\\s+("
			+ "wpa_supplicant: .*CTRL-EVENT-(?!DSCP|SCAN|BSS|SUBNET|REGDOM)" + "|ConnectivityService: "
			+ "|NetworkMonitor/\\d+: "
			+ "|IpClient/wlan0: .*(LinkStateChanged: ifindex \\d+ down|addressRemoved|(?i:provision|lost))"
			+ "|DhcpClient: "
			+ "|WifiClientModeImpl\\[[^\\]]*\\]: .*((?i:disconnect|lost|reason)|Supplicant State change|Entering L|Connecting with)"
			+ "|WifiActiveModeWarden: .*wifi state" + "|(WifiDataStall|WifiHealthMonitor): .*(?i:stall))"
			+ "|[IWEF]\\s+WifiLastResortWatchdog: )");
	private static final Pattern ANDROID_NETWORK_NOISE = Pattern.compile(
			"handleScreenStateChanged|setSuspendOptimizationsNative|Setting DNS servers|NetReassign \\[no changes"
					+ "|enqueued for agent|checkAndRenewResourceConfig|DhcpClient: Scheduling");
	// "at okhttp3.RealCall.execute(RealCall.kt:42)" and "... 18 more", the Caused by lines kept
	private static final Pattern LOGCAT_STACK_FRAME = Pattern.compile(":\\s+(at \\S+\\(.*\\)|\\.\\.\\. \\d+ more)\\s*$");

	/**
	 * What the emulator's logcat says of its network since the logcat was last
	 * cleared (once per test), the last 150 lines: none while the Wi-Fi stays up
	 */
	protected String androidNetworkEvents() {
		try {
			List<String> events = androidEmulator.execInContainer("adb", "logcat", "-d", "-v", "threadtime")
					.getStdout().lines().filter(l -> ANDROID_NETWORK_EVENT.matcher(l).find())
					.filter(l -> !ANDROID_NETWORK_NOISE.matcher(l).find())
					.filter(l -> !LOGCAT_STACK_FRAME.matcher(l).find()).toList();
			return "Network of the Android emulator during the test, "
					+ (events.size() > 150 ? "the last 150 lines of " + events.size() : events.size() + " lines")
					+ ":\n" + String.join("\n", events.subList(Math.max(0, events.size() - 150), events.size()))
					+ "\n";
		} catch (Exception e) {
			return "Could not read the network of the Android emulator: " + e + "\n";
		}
	}

	/**
	 * Installs the APK, a path in the emulator's container, in the shared Android
	 * emulator, with every permission it asks for granted, unless it is already
	 * installed there
	 */
	private void installInAndroidEmulator(String apk, boolean grantPermissions) throws Exception {
		if (androidEmulatorApks.contains(apk)) {
			return;
		}
		long start = System.currentTimeMillis();
		ExecResult install = grantPermissions ? androidEmulator.execInContainer("adb", "install", "-r", "-g", apk)
				: androidEmulator.execInContainer("adb", "install", "-r", apk);
		if (install.getExitCode() != 0 || !install.getStdout().contains("Success")) {
			Assertions.fail("Could not install " + apk + " in the Android emulator (exit code "
					+ install.getExitCode() + "): " + install.getStdout() + install.getStderr());
		}
		androidEmulatorApks.add(apk);
		log.info("{} installed in the Android emulator in {} s", apk, (System.currentTimeMillis() - start) / 1000);
	}

	/**
	 * Grants the app the local network permission of Android 17 if the app
	 * requests it and does not hold it. The WebDriver servers of both Android
	 * browsers clear the browser's data when they open a session (pm clear), which
	 * takes back the permissions that its install granted, and a browser that
	 * targets Android 17, as Firefox for Android 161 does, asks for this one when
	 * the page joins a Room: a dialog that the browser keeps running paused behind,
	 * its video at about one frame per second. Granted before the page opens, it is
	 * never asked for
	 */
	private void grantLocalNetworkPermissionInAndroidEmulator(String packageName) throws Exception {
		final String permission = "android.permission.ACCESS_LOCAL_NETWORK";
		if (androidShell("dumpsys", "package", packageName).contains(permission + ": granted=false")) {
			androidShell("pm", "grant", packageName, permission);
			log.info("{} granted to {} in the Android emulator", permission, packageName);
		}
	}

	/**
	 * Has the shared Android emulator forward the port of the URL to the same port
	 * of the host's localhost, if the URL's host is localhost
	 */
	private void reverseLocalhostPortInAndroidEmulator(String url) throws Exception {
		URI uri = URI.create(url);
		if (!"localhost".equals(uri.getHost()) && !uri.getHost().startsWith("127.")) {
			return;
		}
		int port = uri.getPort() != -1 ? uri.getPort()
				: ("https".equals(uri.getScheme()) || "wss".equals(uri.getScheme())) ? 443 : 80;
		ExecResult reverse = androidEmulator.execInContainer("adb", "reverse", "tcp:" + port, "tcp:" + port);
		if (reverse.getExitCode() != 0) {
			Assertions.fail("Could not forward port " + port + " of the Android emulator to the host (exit code "
					+ reverse.getExitCode() + "): " + reverse.getStdout() + reverse.getStderr());
		}
	}

	/**
	 * Boots the shared Android emulator. Not in {@link #containers}, which the
	 * dispose of every test stops
	 */
	private static void startAndroidEmulator() throws Exception {
		String cacheVolume = sdkCacheVolume("android");
		GenericContainer<?> emulator = new GenericContainer<>(DockerImageName.parse(ANDROID_IMAGE))
				.withCreateContainerCmdModifier(
						cmd -> cmd.withName("openvidu-test-android-" + (int) (Math.random() * 100000)))
				.withCreateContainerCmdModifier(cmd -> {
					mountVolume(cmd, cacheVolume, "/cache", true);
					cmd.getHostConfig().withDevices(Device.parse("/dev/kvm"));
				}).withNetworkMode("host")
				// The image's health check: booted, animations off and Appium answering
				.waitingFor(Wait.forHealthcheck().withStartupTimeout(Duration.ofMinutes(10)));
		androidEmulator = emulator;
		long start = System.currentTimeMillis();
		emulator.start();
		log.info("Android emulator ready in {} s", (System.currentTimeMillis() - start) / 1000);
		AndroidResults.androidVersion(
				emulator.execInContainer("adb", "shell", "getprop", "ro.build.version.release").getStdout(),
				emulator.execInContainer("adb", "shell", "getprop", "ro.build.version.sdk").getStdout());
		// A logcat buffer that keeps a whole test for androidDiagnostics(): Appium's logs
		// of the status the tests poll fill the default 256 KB in about two minutes
		ExecResult logcatSize = emulator.execInContainer("adb", "logcat", "-G", "16M");
		if (logcatSize.getExitCode() != 0) {
			log.warn("Could not enlarge the emulator's logcat buffer: {}", logcatSize.getStderr());
		}
		androidEmulatorApks.clear();
	}

	// Running, and its health check passes: booted and Appium answering
	private static boolean isAndroidEmulatorHealthy() {
		try {
			return androidEmulator != null && androidEmulator.isRunning() && androidEmulator.isHealthy();
		} catch (Exception e) {
			log.warn("Could not check the Android emulator: {}", e.toString());
			return false;
		}
	}

	/**
	 * Has the next test boot a new Android emulator instead of reusing this one:
	 * for a test that failed while using it, which may have left it in any state
	 */
	protected static void discardAndroidEmulator() {
		androidEmulatorReusable = false;
	}

	/** Stops the shared Android emulator, if any: in the AfterAll of its tests */
	protected static void stopAndroidEmulator() {
		androidEmulatorReusable = false;
		if (androidEmulator != null) {
			try {
				androidEmulator.stop();
			} catch (Exception e) {
				log.warn("Could not stop the Android emulator: {}", e.toString());
			}
			androidEmulator = null;
		}
	}

	/**
	 * The warnings and errors of the process of the Android app with this package
	 * since the logcat was last cleared (once per test), the last 300, without
	 * those WebRTC logs for every candidate pair or every frame, and without the
	 * frames of the stack traces: the native app's failed reconnection attempts in
	 * CI run 47635757063 logged about 30 lines each, and left in the last 300 only
	 * the 15 s before the app joined again
	 */
	private String androidAppWarnings(String packageName) {
		try {
			String pid = androidEmulator.execInContainer("adb", "shell", "pidof", packageName).getStdout().strip()
					.split("\\s+")[0];
			if (pid.isEmpty()) {
				return "No process of " + packageName + " to read its warnings from\n";
			}
			// Lines of "adb logcat" (threadtime): date, time, pid, tid, level, tag: message
			Pattern line = Pattern.compile("^\\S+\\s+\\S+\\s+" + Pattern.quote(pid) + "\\s+\\d+\\s+[WEF]\\s");
			List<String> warnings = androidEmulator.execInContainer("adb", "logcat", "-d", "*:W").getStdout().lines()
					.filter(l -> line.matcher(l).find())
					.filter(l -> !l.contains("connection.cc") && !l.contains("not connected to a VideoSink"))
					.filter(l -> !LOGCAT_STACK_FRAME.matcher(l).find()).toList();
			return "Warnings and errors of " + packageName + " (pid " + pid + ") during the test, "
					+ (warnings.size() > 300 ? "the last 300 of " + warnings.size() : warnings.size()) + ":\n"
					+ String.join("\n", warnings.subList(Math.max(0, warnings.size() - 300), warnings.size())) + "\n";
		} catch (Exception e) {
			return "Could not read the warnings of " + packageName + ": " + e + "\n";
		}
	}

	/**
	 * The native crash dump of the Android app with this package, if the app crashed
	 * in native code since the logcat was last cleared (once per test, see
	 * {@link #prepareAndroidEmulator()}) and is not running any more; null
	 * otherwise. Android's debuggerd writes the dump, with its abort message, to the
	 * logcat's crash buffer, headed by "pid: ..., name: ... >>> package <<<".
	 */
	protected String androidAppNativeCrash(String packageName) {
		try {
			if (androidEmulator == null || !androidEmulator.isRunning()) {
				return null;
			}
			String crashes = androidEmulator.execInContainer("adb", "logcat", "-d", "-b", "crash").getStdout();
			if (!crashes.contains(">>> " + packageName + " <<<")) {
				return null;
			}
			ExecResult pid = androidEmulator.execInContainer("adb", "shell", "pidof", packageName);
			return pid.getStdout().isBlank() ? crashes : null;
		} catch (Exception e) {
			log.warn("Could not read the crashes of the Android emulator: {}", e.toString());
			return null;
		}
	}

	/**
	 * Runs a shell command in the shared Android emulator (adb shell)
	 * and returns its output, failing if it does not exit with 0
	 */
	protected String androidShell(String... command) throws Exception {
		String[] adbShell = new String[command.length + 2];
		adbShell[0] = "adb";
		adbShell[1] = "shell";
		System.arraycopy(command, 0, adbShell, 2, command.length);
		ExecResult result = androidEmulator.execInContainer(adbShell);
		if (result.getExitCode() != 0) {
			Assertions.fail("adb shell " + String.join(" ", command) + " exited with " + result.getExitCode() + ": "
					+ result.getStdout() + result.getStderr());
		}
		return result.getStdout();
	}

	/**
	 * {@link #LIVEKIT_URL} as the Android emulator reaches it: inside the emulator
	 * "localhost" is the emulator itself, and the host's localhost is 10.0.2.2.
	 */
	protected static String livekitUrlForAndroidEmulator() {
		URI uri = URI.create(LIVEKIT_URL);
		String host = uri.getHost();
		if (!"localhost".equals(host) && !host.startsWith("127.")) {
			return LIVEKIT_URL;
		}
		try {
			return new URI(uri.getScheme(), uri.getUserInfo(), ANDROID_EMULATOR_HOST_LOOPBACK, uri.getPort(),
					uri.getPath(), uri.getQuery(), uri.getFragment()).toString();
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException("Wrong LIVEKIT_URL " + LIVEKIT_URL, e);
		}
	}

	/**
	 * The last lines of the emulator's logcat (the app and the LiveKit SDK log
	 * there) and of the container's own output (emulator and Appium), to explain a
	 * failure of an Android test.
	 */
	protected String androidDiagnostics() {
		return androidDiagnostics(null);
	}

	/**
	 * {@link #androidDiagnostics()}, preceded by the warnings and errors that the
	 * process of the Android app with this package logged during the whole test,
	 * where its LiveKit SDK reports what went wrong (livekit-client's console.warn
	 * in the React Native app, for instance). The last lines of the logcat cover
	 * only the last seconds of a test, after the wait that failed: in CI run
	 * 47530004368 the React Native app never subscribed to a video, and those
	 * lines held nothing of when it should have.
	 */
	protected String androidDiagnostics(String packageName) {
		if (androidEmulator == null || !androidEmulator.isRunning()) {
			return "No Android emulator running";
		}
		StringBuilder diagnostics = new StringBuilder();
		if (packageName != null) {
			diagnostics.append(androidAppWarnings(packageName));
		}
		try {
			// The crashes since the logcat was last cleared, whole: a native crash dump
			// (its abort message and backtrace) is far more than the last lines of the
			// main buffer can hold
			ExecResult crashes = androidEmulator.execInContainer("adb", "logcat", "-d", "-b", "crash");
			if (!crashes.getStdout().isBlank()) {
				diagnostics.append("logcat crash buffer:\n").append(crashes.getStdout().strip()).append('\n');
			}
		} catch (Exception e) {
			diagnostics.append("Could not read the logcat's crash buffer: ").append(e).append('\n');
		}
		diagnostics.append(androidNetworkEvents());
		try {
			// Without Appium's server in the emulator, which logs every response to a
			// command (the status, twice a second), adbd, which logs every connection of
			// the health check, the guest's audio HAL, which logs every read of the
			// emulator's microphone that fails, as most do without host audio, and the
			// warning WebRTC logs for every frame of a video stream with no sink, only
			// counted
			ExecResult logcat = androidEmulator.execInContainer("adb", "logcat", "-d", "appium:S", "adbd:S", "*:I");
			final String noSink = "VideoReceiveStreamInterface not connected to a VideoSink";
			List<String> all = logcat.getStdout().lines().filter(line -> !line.contains("impl.ranchu")).toList();
			List<String> lines = all.stream().filter(line -> !line.contains(noSink)).toList();
			diagnostics.append("logcat:\n")
					.append(String.join("\n", lines.subList(Math.max(0, lines.size() - 400), lines.size())))
					.append('\n').append(logcat.getStderr());
			if (all.size() > lines.size()) {
				diagnostics.append("(").append(all.size() - lines.size()).append(" lines \"").append(noSink)
						.append("\" left out)\n");
			}
		} catch (Exception e) {
			diagnostics.append("Could not read the logcat: ").append(e).append('\n');
		}
		List<String> lines = androidEmulator.getLogs().lines().toList();
		diagnostics.append("Emulator and Appium output:\n")
				.append(String.join("\n", lines.subList(Math.max(0, lines.size() - 100), lines.size())));
		return diagnostics.toString();
	}

	/**
	 * Logs the last lines printed by each running container that serves media to an
	 * ingress (see {@link #startRtspServer} and {@link #startSrtServer}).
	 */
	protected static void logIngressSources() {
		for (GenericContainer<?> container : containers) {
			if (!RTSP_SERVER_IMAGE.equals(container.getDockerImageName())) {
				continue;
			}
			try {
				List<String> lines = container.getLogs().lines().filter(line -> !line.isBlank()).toList();
				log.info("Last lines of ingress source {}:\n{}", container.getContainerName(),
						String.join("\n", lines.subList(Math.max(0, lines.size() - 40), lines.size())));
			} catch (Exception e) {
				log.warn("Could not read the log of ingress source {}: {}", container.getContainerId(), e.toString());
			}
		}
	}

	private void waitUntilLog(GenericContainer<?> container, String regex, int secondsTimeout) {
		int t = secondsTimeout * 2; // We wait half a second between retries
		Pattern pattern = Pattern.compile(regex);
		while (t > 0) {
			String logs = container.getLogs();
			if (pattern.matcher(logs).find()) {
				break;
			}
			try {
				Thread.sleep(500);
			} catch (InterruptedException e) {
				e.printStackTrace();
			}
			t--;
		}
		String logs = container.getLogs();
		if (!pattern.matcher(logs).find()) {
			System.err.println("Container logs:\n" + logs + "\nEnd of container logs\n");
			Assertions.fail("RTSP server has not published media in " + secondsTimeout + " seconds. Looking for regex "
					+ regex);
		}
	}

	private String getCodecs(String videoCodec, String audioCodec) {
		String codecs = " ";
		if (videoCodec != null) {
			String ffmpegVideoCodecFlag = FFMPEG_VIDEO_CODEC_NAMES.get(videoCodec).getLeft();
			codecs += " -vcodec " + ffmpegVideoCodecFlag + " ";
			codecs += FFMPEG_VIDEO_CODEC_NAMES.get(videoCodec).getMiddle() + " ";
		}
		if (audioCodec != null) {
			String ffmpegAudioCodecFlag = FFMPEG_AUDIO_CODEC_NAMES.get(audioCodec).getLeft();
			codecs += " -acodec " + ffmpegAudioCodecFlag + " ";
			codecs += FFMPEG_AUDIO_CODEC_NAMES.get(audioCodec).getMiddle() + " ";
		}
		codecs = codecs.trim().replaceAll(" +", " ");
		return " " + codecs + " ";
	}

	/**
	 * @return the path of the media file inside a container that binds
	 *         ingressMediaDir to /media
	 */
	private String getMediaFile(boolean withVideo, boolean withAudio, boolean lossless) throws Exception {
		String fileName;
		if (withAudio && withVideo) {
			fileName = lossless ? "bbb_sunflower_640x360_30fps_normal_fastdecode.mkv"
					: "bbb_sunflower_1080p_60fps_normal.mp4";
		} else if (!withAudio && withVideo) {
			fileName = lossless ? "bbb_sunflower_640x360_30fps_normal_noaudio_fastdecode.mkv"
					: "bbb_sunflower_1080p_60fps_normal_noaudio.mp4";
		} else if (withAudio) {
			fileName = lossless ? "bbb_sunflower_1080p_60fps_normal_onlyaudio_fastdecode.flac"
					: "bbb_sunflower_1080p_60fps_normal_onlyaudio.mp3";
		} else {
			throw new Exception("Must have audio or video");
		}
		downloadIngressMedia(fileName);
		return "/media/" + fileName;
	}

	/**
	 * Downloads an ingress media file into ingressMediaDir, once per test execution.
	 */
	private static synchronized Path downloadIngressMedia(String fileName) throws Exception {
		Path file = ingressMediaFiles.get(fileName);
		if (file != null) {
			return file;
		}
		if (ingressMediaDir == null) {
			Path dir = Files.createTempDirectory("ingress-media");
			Runtime.getRuntime().addShutdownHook(new Thread(() -> FileUtils.deleteQuietly(dir.toFile())));
			ingressMediaDir = dir;
		}
		file = ingressMediaDir.resolve(fileName);
		downloadFile(INGRESS_MEDIA_URL + fileName, file, INGRESS_MEDIA_DOWNLOAD_ATTEMPTS);
		ingressMediaFiles.put(fileName, file);
		return file;
	}

	/**
	 * Downloads url into file. A failed attempt is retried with an increasing delay,
	 * resuming from the bytes already received (HTTP Range), and a connection that
	 * stops sending data for 60 s counts as failed. The file only gets its final name
	 * once its size matches the one announced by the server.
	 */
	private static void downloadFile(String url, Path file, int attempts) throws Exception {
		Path part = file.resolveSibling(file.getFileName() + ".part");
		OkHttpClient client = new OkHttpClient.Builder().connectTimeout(Duration.ofSeconds(20))
				.readTimeout(Duration.ofSeconds(60)).build();
		log.info("Downloading {} into {}", url, file.getParent());
		long start = System.currentTimeMillis();
		for (int attempt = 1;; attempt++) {
			try {
				long received = Files.exists(part) ? Files.size(part) : 0;
				Request.Builder request = new Request.Builder().url(url);
				if (received > 0) {
					request.header("Range", "bytes=" + received + "-");
				}
				try (okhttp3.Response response = client.newCall(request.build()).execute()) {
					long total;
					boolean append;
					if (response.code() == 206) {
						// "bytes <first>-<last>/<total>"
						String range = response.header("Content-Range", "");
						if (!range.startsWith("bytes " + received + "-")) {
							Files.deleteIfExists(part);
							throw new IOException("unexpected Content-Range '" + range + "' resuming from byte " + received);
						}
						total = Long.parseLong(range.substring(range.indexOf('/') + 1));
						append = true;
					} else if (response.code() == 200) {
						total = response.body().contentLength();
						append = false;
					} else {
						throw new IOException("HTTP " + response.code());
					}
					try (InputStream in = response.body().byteStream();
							OutputStream out = Files.newOutputStream(part, StandardOpenOption.CREATE,
									StandardOpenOption.WRITE,
									append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING)) {
						in.transferTo(out);
					}
					long size = Files.size(part);
					if (total >= 0 && size != total) {
						throw new IOException("received " + size + " of " + total + " bytes");
					}
				}
				Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
				long seconds = Math.max(1, (System.currentTimeMillis() - start) / 1000);
				log.info("Downloaded {} ({} MB) in {} s, {} attempt(s)", url, Files.size(file) / 1048576, seconds,
						attempt);
				return;
			} catch (IOException e) {
				long received = Files.exists(part) ? Files.size(part) : 0;
				if (attempt == attempts) {
					throw new IOException("Could not download " + url + " after " + attempt + " attempts ("
							+ received / 1048576 + " MB received)", e);
				}
				long delaySeconds = Math.min(5L << (attempt - 1), 60);
				log.warn("Download of {} failed (attempt {}/{}, {} MB received so far): {}. Retrying in {} s", url,
						attempt, attempts, received / 1048576, e.toString(), delaySeconds);
				Thread.sleep(delaySeconds * 1000);
			}
		}
	}

	protected static void setUpLiveKitClient() throws NoSuchAlgorithmException {
		URI uri = null;
		try {
			uri = new URI(LIVEKIT_URL);
		} catch (URISyntaxException e) {
			Assertions.fail("Wrong LIVEKIT_URL");
		}
		String url = (("wss".equals(uri.getScheme()) || "https".equals(uri.getScheme())) ? "https" : "http") + "://"
				+ uri.getAuthority() + uri.getPath();

		LIVEKIT_HTTP_URL = url.endsWith("/") ? url : url + "/";
		LK_HTTP_CLIENT = okHttpClientBuilder(new OkHttpClient.Builder());

		LK = RoomServiceClient.create(url.toString(), LIVEKIT_API_KEY, LIVEKIT_API_SECRET, false,
				(okHttpClientBuilder) -> okHttpClientBuilder(okHttpClientBuilder));
		LK_INGRESS = IngressServiceClient.create(url.toString(), LIVEKIT_API_KEY, LIVEKIT_API_SECRET, false);
	}

	private static OkHttpClient okHttpClientBuilder(okhttp3.OkHttpClient.Builder okHttpClientBuilder) {
		TrustManager[] trustAllCerts = new TrustManager[] { new X509TrustManager() {
			@Override
			public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {
			}

			@Override
			public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) {
			}

			@Override
			public java.security.cert.X509Certificate[] getAcceptedIssuers() {
				return new java.security.cert.X509Certificate[] {};
			}
		} };
		SSLContext sslContext = null;
		try {
			sslContext = SSLContext.getInstance("SSL");
			sslContext.init(null, trustAllCerts, new java.security.SecureRandom());
		} catch (KeyManagementException | NoSuchAlgorithmException e) {
			// TODO Auto-generated catch block
			e.printStackTrace();
		}
		okHttpClientBuilder.sslSocketFactory(sslContext.getSocketFactory(), (X509TrustManager) trustAllCerts[0]);
		okHttpClientBuilder.hostnameVerifier((hostname, session) -> true);
		return okHttpClientBuilder.build();
	}

	protected static void loadEnvironmentVariables() {
		String appUrl = System.getProperty("APP_URL");
		if (appUrl != null) {
			APP_URL = appUrl;
		}
		log.info("Using URL {} to connect to openvidu-testapp", APP_URL);

		String livekitUrl = System.getProperty("LIVEKIT_URL");
		if (livekitUrl != null) {
			LIVEKIT_URL = livekitUrl;
		}
		log.info("Using URL {} to connect to livekit-server", LIVEKIT_URL);

		String livekitApiKey = System.getProperty("LIVEKIT_API_KEY");
		if (livekitApiKey != null) {
			LIVEKIT_API_KEY = livekitApiKey;
		}
		log.info("Using api key {} to connect to livekit-server", LIVEKIT_API_KEY);

		String livekitApiSecret = System.getProperty("LIVEKIT_API_SECRET");
		if (livekitApiSecret != null) {
			LIVEKIT_API_SECRET = livekitApiSecret;
		}
		log.info("Using api secret {} to connect to livekit-server", LIVEKIT_API_SECRET);

		String chromeVersion = System.getProperty("CHROME_VERSION");
		if (chromeVersion != null && !chromeVersion.isBlank()) {
			CHROME_VERSION = chromeVersion;
		}
		log.info("Using Chrome {}", CHROME_VERSION);

		String firefoxVersion = System.getProperty("FIREFOX_VERSION");
		if (firefoxVersion != null && !firefoxVersion.isBlank()) {
			FIREFOX_VERSION = firefoxVersion;
		}
		log.info("Using Firefox {}", FIREFOX_VERSION);

		String edgeVersion = System.getProperty("EDGE_VERSION");
		if (edgeVersion != null && !edgeVersion.isBlank()) {
			EDGE_VERSION = edgeVersion;
		}
		log.info("Using Edge {}", EDGE_VERSION);

		String androidImage = System.getProperty("ANDROID_IMAGE");
		if (androidImage != null && !androidImage.isBlank()) {
			ANDROID_IMAGE = androidImage;
		}

		String openviduProLicense = System.getProperty("OPENVIDU_PRO_LICENSE");
		if (openviduProLicense != null) {
			OPENVIDU_PRO_LICENSE = openviduProLicense;
		}

		String openviduProLicenseApi = System.getProperty("OPENVIDU_PRO_LICENSE_API");
		if (openviduProLicenseApi != null) {
			OPENVIDU_PRO_LICENSE_API = openviduProLicenseApi;
		}
	}

	protected BrowserUser setupBrowser(String browser) throws Exception {

		BrowserUser browserUser = null;
		GenericContainer<?> container;
		Path path;
		boolean headless = false;

		switch (browser) {
			case "chrome":
				container = chromeContainer("selenium/standalone-chrome:" + CHROME_VERSION, 2147483648L, 1, headless);
				setupBrowserAux(BrowserNames.CHROME, container, false);
				browserUser = new ChromeUser("TestUser", 50, headless);
				break;
			case "chromeTwoInstances":
				container = chromeContainer("selenium/standalone-chrome:" + CHROME_VERSION, 2147483648L, 2, headless);
				setupBrowserAux(BrowserNames.CHROME, container, false);
				browserUser = new ChromeUser("TestUser", 50, headless);
				break;
			case "chromeNetwork":
				// Bridged Chrome (in its own isolated Docker network) targetable by Pumba
				String netemContainerName = "openvidu-test-chrome-netem-" + System.currentTimeMillis() + "-"
						+ this.netemContainerCounter.incrementAndGet();
				container = chromeContainerNetem("selenium/standalone-chrome:" + CHROME_VERSION, 2147483648L, 1,
						headless,
						netemContainerName);
				container.start();
				containers.add(container);
				// Point the RemoteWebDriver at this container's mapped WebDriver port setting
				// REMOTE_URL_CHROME. Restore the property afterwards
				String previousRemoteUrlChrome = System.getProperty("REMOTE_URL_CHROME");
				System.setProperty("REMOTE_URL_CHROME", "http://localhost:" + container.getMappedPort(4444));
				// The netem browser reaches the testapp via host.docker.internal; over plain
				// HTTP that is an insecure context (no mediaDevices / Web Crypto). Mark that
				// origin as secure for this browser.
				String netemAppOrigin = originOf(APP_URL.replace("localhost", "host.docker.internal"));
				String previousSecureOrigin = System.getProperty("CHROME_TREAT_INSECURE_ORIGIN_AS_SECURE");
				System.setProperty("CHROME_TREAT_INSECURE_ORIGIN_AS_SECURE", netemAppOrigin);
				try {
					browserUser = new ChromeUser("TestUser", 50, headless);
				} finally {
					if (previousRemoteUrlChrome == null) {
						System.clearProperty("REMOTE_URL_CHROME");
					} else {
						System.setProperty("REMOTE_URL_CHROME", previousRemoteUrlChrome);
					}
					if (previousSecureOrigin == null) {
						System.clearProperty("CHROME_TREAT_INSECURE_ORIGIN_AS_SECURE");
					} else {
						System.setProperty("CHROME_TREAT_INSECURE_ORIGIN_AS_SECURE", previousSecureOrigin);
					}
				}
				this.netemContainerNames.put(browserUser, netemContainerName);
				break;
			case "chromeAlternateScreenShare":
				container = chromeContainer("selenium/standalone-chrome:" + CHROME_VERSION, 2147483648L, 1, false);
				setupBrowserAux(BrowserNames.CHROME, container, false);
				browserUser = new ChromeUser("TestUser", 50, "OpenVidu TestApp");
				break;
			case "chromeAlternateFakeVideo":
				container = chromeContainer("selenium/standalone-chrome:" + CHROME_VERSION, 2147483648L, 1, false);
				setupBrowserAux(BrowserNames.CHROME, container, false);
				path = Paths.get("/opt/openvidu/barcode.y4m");
				checkMediafilePath(path);
				browserUser = new ChromeUser("TestUser", 50, path);
				break;
			case "chromeFakeAudio":
				container = chromeContainer("selenium/standalone-chrome:" + CHROME_VERSION, 2147483648L, 1, false);
				setupBrowserAux(BrowserNames.CHROME, container, false);
				path = new File("/opt/openvidu/test.wav").toPath();
				try {
					checkMediafilePath(path);
				} catch (Exception e) {
					try {
						FileUtils.copyURLToFile(
								new URL("https://openvidu-loadtest-mediafiles.s3.amazonaws.com/interview.wav"),
								new File("/opt/openvidu/test.wav"), 60000, 60000);
					} catch (FileNotFoundException e2) {
						e2.printStackTrace();
						System.err.println("exception on: downLoadFile() function: " + e.getMessage());
					}
				}
				browserUser = new ChromeUser("TestUser", 50, null, path, headless);
				break;
			case "chromeDtxAudio":
				container = chromeContainer("selenium/standalone-chrome:" + CHROME_VERSION, 2147483648L, 1, false);
				setupBrowserAux(BrowserNames.CHROME, container, false);
				path = new File("/opt/openvidu/dtx_test_audio.wav").toPath();
				checkMediafilePath(path);
				browserUser = new ChromeUser("TestUser", 50, null, path, headless);
				break;
			case "chromeVirtualBackgroundFakeVideo":
				container = chromeContainer("selenium/standalone-chrome:" + CHROME_VERSION, 2147483648L, 1, false);
				setupBrowserAux(BrowserNames.CHROME, container, false);
				path = Paths.get("/opt/openvidu/girl.mjpeg");
				checkMediafilePath(path);
				browserUser = new ChromeUser("TestUser", 50, path, false);
				break;
			case "firefox":
				container = firefoxContainer("selenium/standalone-firefox:" + FIREFOX_VERSION, 2147483648L, 1, false);
				setupBrowserAux(BrowserNames.FIREFOX, container, false);
				browserUser = new FirefoxUser("TestUser", 50, false, headless);
				break;
			case "firefoxDisabledOpenH264":
				container = firefoxContainer("selenium/standalone-firefox:" + FIREFOX_VERSION, 2147483648L, 1, true);
				setupBrowserAux(BrowserNames.FIREFOX, container, false);
				browserUser = new FirefoxUser("TestUser", 50, true, headless);
				break;
			case "edge":
				container = edgeContainer("selenium/standalone-edge:" + EDGE_VERSION, 2147483648L, 1, false);
				setupBrowserAux(BrowserNames.EDGE, container, false);
				browserUser = new EdgeUser("TestUser", 50, headless);
				break;
			case "safari":
				// Always the Safari of this machine, a Mac: it has no container image
				browserUser = new SafariUser("TestUser", 50);
				break;
			case "iosSafari":
				// Safari for iOS in the iOS Simulator of this machine, a Mac: in the device
				// IOS_SIMULATOR_UDID if set
				browserUser = new IOSSafariUser("TestUser", 50, System.getProperty("IOS_SIMULATOR_UDID"));
				break;
			case "androidChrome":
				browserUser = this.setupAndroidBrowser("chrome");
				break;
			case "androidFirefox":
				browserUser = this.setupAndroidBrowser("firefox");
				break;
			default:
				log.error("Browser {} not recognized", browser);
		}

		this.browserUsers.add(browserUser);
		return browserUser;
	}

	private static final Map<BrowserNames, Object> browserSetupLocks = new ConcurrentHashMap<>();

	private static boolean setupBrowserAux(BrowserNames browser, GenericContainer<?> container, boolean forceRestart) {
		if (isRemote(browser)) {
			synchronized (browserSetupLocks.computeIfAbsent(browser, b -> new Object())) {
				String dockerImage = container.getDockerImageName();
				// Only a container on the host network serves the remote URL on localhost,
				// like the one started here. Another container of the same image, such as a
				// bridged browser or one of another job on the same Docker host, does not.
				String ps = commandLine.executeCommand(
						"docker ps --filter network=host --format '{{.Image}}' | grep -F " + dockerImage, 30);
				boolean containerAlreadyRunning = container.isRunning() || !ps.isBlank();
				if (forceRestart && containerAlreadyRunning) {
					container.stop();
				}
				if (!containerAlreadyRunning) {
					container.start();
					containers.add(container);
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isRemote(BrowserNames browser) {
		String remoteUrl = null;
		switch (browser) {
			case CHROME:
				remoteUrl = System.getProperty("REMOTE_URL_CHROME");
				break;
			case FIREFOX:
				remoteUrl = System.getProperty("REMOTE_URL_FIREFOX");
				break;
			case OPERA:
				remoteUrl = System.getProperty("REMOTE_URL_OPERA");
				break;
			case EDGE:
				remoteUrl = System.getProperty("REMOTE_URL_EDGE");
				break;
			case ANDROID:
				return true;
		}
		return remoteUrl != null;
	}

	@AfterEach
	protected void dispose() {
		List<RuntimeException> failures = new ArrayList<>();

		// Close all remaining Rooms
		this.closeAllRooms(LK);

		// Dispose all browsers users. A browser that fails to quit must not stop the
		// cleanup: its container would stay up and the next test would reuse it
		Iterator<BrowserUser> it1 = browserUsers.iterator();
		while (it1.hasNext()) {
			BrowserUser u = it1.next();
			runCleanupStep(failures, "browser user", u::dispose);
			it1.remove();
		}

		// Stop and remove all containers
		Iterator<GenericContainer<?>> it2 = containers.iterator();
		while (it2.hasNext()) {
			GenericContainer<?> c = it2.next();
			runCleanupStep(failures, "container " + c.getDockerImageName(), () -> {
				c.stop();
				c.close();
			});
			it2.remove();
		}

		// Remove the dedicated netem docker networks (created in chromeContainerNetem),
		// now that their
		// containers have been stopped.
		Iterator<Network> itNet = this.netemNetworks.iterator();
		while (itNet.hasNext()) {
			Network net = itNet.next();
			try {
				net.close();
			} catch (Exception e) {
				log.warn("Error closing netem docker network: {}", e.getMessage());
			}
			itNet.remove();
		}
		this.netemContainerNames.clear();

		throwCleanupFailures(failures);
	}

	/**
	 * Runs one step of a dispose, recording its failure instead of throwing it so
	 * that the remaining steps still run. A browser that took too long to close
	 * ({@link #isDriverShutdownTimeout}) is only logged
	 */
	protected static void runCleanupStep(List<RuntimeException> failures, String what, Runnable step) {
		try {
			step.run();
		} catch (RuntimeException e) {
			if (isDriverShutdownTimeout(e)) {
				log.warn("Disposing {}: the browser's driver did not exit within 3 s and its Selenium node killed it ({})",
						what, e.getMessage().lines().findFirst().orElse(""));
				return;
			}
			log.error("Error disposing {}: {}", what, e.getMessage());
			failures.add(e);
		}
	}

	/**
	 * The quit of a remote browser that its Selenium node reports as "Timed out
	 * waiting for driver server to shutdown". The node closes the session, gives
	 * the driver (chromedriver) 3 s to exit and then kills it before reporting this
	 * (DriverService.stop()), so neither the session nor the driver outlive it, and
	 * the dispose stops the browser's container anyway. It only says that the
	 * browser was slow to close, which Chrome is when the disk of the machine is
	 * busy: a test that passed must not fail for it
	 */
	private static boolean isDriverShutdownTimeout(RuntimeException e) {
		return e instanceof WebDriverException && e.getMessage() != null
				&& e.getMessage().contains("Timed out waiting for driver server to shutdown");
	}

	/**
	 * Once the whole dispose has run, reports its failures: the first one is
	 * thrown with the others suppressed
	 */
	protected static void throwCleanupFailures(List<RuntimeException> failures) {
		if (!failures.isEmpty()) {
			RuntimeException first = failures.get(0);
			failures.subList(1, failures.size()).forEach(first::addSuppressed);
			throw first;
		}
	}

	protected void closeAllRooms(RoomServiceClient client) {
		try {
			Response<List<Room>> response = client.listRooms().execute();
			if (response.isSuccessful()) {
				List<Room> roomList = response.body();
				if (roomList != null) {
					client.listRooms().execute().body().forEach(r -> {
						log.info("Closing existing room " + r.getName());
						try {
							log.info("Response: " + client.deleteRoom(r.getName()).execute().code());
						} catch (IOException e) {
							log.error("Error closing room " + r.getName(), e);
						}
					});
				}
			} else {
				log.error("Error listing rooms: " + response.errorBody());
			}
		} catch (Exception e) {
			log.error("Error closing rooms: {}", e.getMessage());
		}
	}

	protected void deleteAllIngresses(IngressServiceClient client) {
		try {
			Response<List<IngressInfo>> response = client.listIngress().execute();
			if (response.isSuccessful()) {
				List<IngressInfo> ingressList = response.body();
				if (ingressList != null) {
					client.listIngress().execute().body().forEach(i -> {
						log.info("Deleting existing ingress " + i.getName());
						try {
							log.info("Response: " + client.deleteIngress(i.getIngressId()).execute().code());
						} catch (IOException e) {
							log.error("Error deleting ingress " + i.getName(), e);
						}
					});
				}
			} else {
				log.error("Error listing ingresses: " + response.errorBody());
			}
		} catch (Exception e) {
			log.error("Error deleting ingresses: {}", e.getMessage());
		}
	}

	private void checkMediafilePath(Path path) throws Exception {
		if (!Files.exists(path)) {
			throw new Exception("File " + path.toAbsolutePath().toString() + " does not exist");
		} else if (!Files.isReadable(path)) {
			throw new Exception("File " + path.toAbsolutePath().toString() + " exists but is not readable");
		}
	}
}
