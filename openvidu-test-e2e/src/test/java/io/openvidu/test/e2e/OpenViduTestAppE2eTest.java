/*
 * (C) Copyright 2017-2022 OpenVidu (https://openvidu.io)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package io.openvidu.test.e2e;

import io.openvidu.test.e2e.annotations.OnlyMediasoup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.openqa.selenium.By;
import org.openqa.selenium.JavascriptExecutor;
import org.openqa.selenium.Keys;
import org.openqa.selenium.StaleElementReferenceException;
import org.openqa.selenium.WebElement;
import org.openqa.selenium.support.ui.ExpectedConditions;
import org.openqa.selenium.support.ui.WebDriverWait;
import org.opentest4j.AssertionFailedError;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.testcontainers.containers.GenericContainer;

import com.google.common.collect.ImmutableList;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.livekit.server.AccessToken;
import io.livekit.server.RoomList;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.Result;
import io.minio.errors.MinioException;
import io.minio.messages.Item;
import io.openvidu.test.browsers.utils.BrowserNames;
import io.openvidu.test.browsers.utils.Ffmpeg;
import livekit.LivekitIngress.IngressInfo;
import livekit.LivekitIngress.IngressInput;
import livekit.LivekitIngress.IngressState;
import livekit.LivekitModels.ConnectionQuality;
import livekit.LivekitModels.ParticipantInfo;
import livekit.LivekitModels.SimulcastCodecInfo;
import livekit.LivekitModels.TrackInfo;
import livekit.LivekitModels.VideoLayer;
import okhttp3.Request;
import okhttp3.Response;

/**
 * E2E tests for openvidu-testapp.
 *
 * @author Pablo Fuente (pablofuenteperez@gmail.com)
 * @since 1.1.1
 */
@Tag("e2e")
@DisplayName("E2E tests for OpenVidu TestApp")
@ExtendWith(SpringExtension.class)
public class OpenViduTestAppE2eTest extends AbstractOpenViduTestappE2eTest {

	// A server node with older stats is considered dead. The server updates them
	// every second, and its own health check allows up to 4 seconds
	private final static int SERVER_NODE_STALE_HEARTBEAT_SECONDS = 15;

	@BeforeAll()
	protected static void setupAll() throws Exception {
		pullFfmpegImage();
		loadEnvironmentVariables();
		setUpLiveKitClient();
		// Most tests need Chrome: its image goes first
		prePullRemoteBrowserImages(BrowserNames.CHROME, BrowserNames.FIREFOX, BrowserNames.EDGE);
		NetworkConditioner.prePullImages();
		DockerImages.prePull(RTSP_SERVER_IMAGE);
	}

	@BeforeEach()
	protected void setupEach() {
		this.closeAllRooms(LK);
		this.deleteAllIngresses(LK_INGRESS);
	}

	@AfterEach()
	protected void finishEach() {
		this.closeAllRooms(LK);
		this.deleteAllIngresses(LK_INGRESS);
	}

	@Test
	@DisplayName("One2One Chrome")
	void oneToOneChrome() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		log.info("One2One Chrome");
		oneToOneAux(user);
	}

	@Test
	@DisplayName("One2One Firefox")
	void oneToOneFirefox() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");
		log.info("One2One Firefox");
		oneToOneAux(user);
	}

	@Test
	@DisplayName("One2One Edge")
	void oneToOneEdge() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("edge");
		log.info("One2One Edge");
		oneToOneAux(user);
	}

	private void oneToOneAux(OpenViduTestappUser user) throws Exception {
		user.getDriver().findElement(By.id("auto-join-checkbox")).click();
		user.getDriver().findElement(By.id("one2one-btn")).click();
		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("participantActive", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("active", "ParticipantEvent", 3);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "ParticipantEvent", 4);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "ParticipantEvent", 4);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 4);
		user.getEventManager().waitUntilEventReaches("trackSubscriptionStatusChanged", "RoomEvent", 8);
		user.getEventManager().waitUntilEventReaches("trackSubscriptionStatusChanged", "ParticipantEvent", 8);
		user.getEventManager().waitUntilEventReaches("visibilityChanged", "TrackEvent", 2);

		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 4));
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("audio"), 4));
		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(4, numberOfVideos, "Wrong number of videos");
		Assertions.assertEquals(4, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");
		Assertions.assertTrue(assertAllElementsHaveTracks(user, "audio.remote", true, false),
				"HTMLAudioElements were expected to have only one audio track");
		gracefullyLeaveParticipants(user, 2);
	}

	/**
	 * The testapp joins with a single peer connection, livekit-client's default,
	 * so every other test of this class runs that way with both engines. This one
	 * keeps two peer connections covered. Every participant unticks
	 * singlePeerConnection, which makes livekit-client join through /rtc with a
	 * publisher and a subscriber peer connection, as the clients that do not know
	 * /rtc/v1 do, and the test goes through the most common operations: audio and
	 * video both ways between two Chrome participants and towards a Firefox one,
	 * data messages, muting, a subscriber that disables a video, simulcast layers,
	 * a subscription toggled, a camera unpublished and published again, a screen
	 * share, a reconnection and the server API
	 */
	@Test
	@DisplayName("Two peer connections")
	void twoPeerConnectionsTest() throws Exception {
		log.info("Two peer connections");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		final JavascriptExecutor chromeJs = (JavascriptExecutor) chromeUser.getDriver();

		// TestParticipant0 publishes its microphone and its camera in HD with simulcast,
		// TestParticipant1 its microphone and its camera without simulcast, and each
		// subscribes to the other, without dynacast or adaptive stream
		this.addPublisher(chromeUser, true, true, false, false, true, true, 1920, 1080, null);
		this.disableSinglePeerConnection(chromeUser, 0);
		this.addPublisher(chromeUser, true, false, false, false, true, true, null, null, null);
		this.disableSinglePeerConnection(chromeUser, 1);
		// TestParticipant1 joins once TestParticipant0 has published its camera. Both
		// capture the same fake camera of the page, and the first capture fixes its
		// resolution: a later one that asks for more gets that one. Had the 640x480 of
		// TestParticipant1 come first, TestParticipant0 would publish 640x480 too, two
		// simulcast layers instead of three
		this.connectInstance(chromeUser, 0);
		chromeUser.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 2);
		this.connectInstance(chromeUser, 1);
		chromeUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 2);
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 2);
		this.assertPeerConnections(chromeUser, 0, false);
		this.assertPeerConnections(chromeUser, 1, false);

		// A Firefox participant subscribes to both
		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		final int firefox = this.addFirefoxSubscriber(firefoxUser, false);
		this.disableSinglePeerConnection(firefoxUser, firefox);
		this.connectInstance(firefoxUser, firefox);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "trackSubscribed", "ParticipantEvent", 4);
		this.assertPeerConnections(firefoxUser, firefox, false);

		// Audio and video both ways
		final By remoteVideosOf0 = By.cssSelector("#openvidu-instance-0 video.remote");
		final By remoteVideosOf1 = By.cssSelector("#openvidu-instance-1 video.remote");
		this.waitUntilSubscriberFramesDecodedIncrease(chromeUser, chromeUser.getDriver().findElement(remoteVideosOf0));
		this.waitUntilSubscriberFramesDecodedIncrease(chromeUser, chromeUser.getDriver().findElement(remoteVideosOf1));
		this.waitUntilSubscriberDecodes(firefoxUser, firefox, "video/VP8", 0);
		this.waitUntilSubscriberDecodes(firefoxUser, firefox, "video/VP8", 1);
		Assertions.assertTrue(assertAllElementsHaveTracks(chromeUser, "audio.remote", true, false),
				"The remote audio elements of Chrome were expected to have one audio track each");
		Assertions.assertTrue(assertAllElementsHaveTracks(firefoxUser, "audio.remote", true, false),
				"The remote audio elements of Firefox were expected to have one audio track each");

		// Data messages: a reliable one from TestParticipant0 and a lossy one from
		// TestParticipant1 reach the other two participants
		this.waitAndClick(chromeUser, "#openvidu-instance-0 .message-reliable-btn");
		chromeUser.getEventManager().waitUntilEventReaches(1, "dataReceived", "RoomEvent", 1);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "dataReceived", "RoomEvent", 1);
		this.waitAndClick(chromeUser, "#openvidu-instance-1 .message-lossy-btn");
		chromeUser.getEventManager().waitUntilEventReaches(0, "dataReceived", "RoomEvent", 1);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "dataReceived", "RoomEvent", 2);

		// TestParticipant0 mutes and unmutes its camera, TestParticipant1 its microphone
		final String localCameraOf0 = "#openvidu-instance-0 " + LOCAL_CAMERA_TRACK;
		this.waitAndClick(chromeUser, localCameraOf0 + " .mute-unmute-video");
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackMuted", "RoomEvent", 1);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "trackMuted", "RoomEvent", 1);
		this.waitAndClick(chromeUser, localCameraOf0 + " .mute-unmute-video");
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackUnmuted", "RoomEvent", 1);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "trackUnmuted", "RoomEvent", 1);
		this.waitUntilSubscriberFramesDecodedIncrease(chromeUser, chromeUser.getDriver().findElement(remoteVideosOf1));
		chromeJs.executeScript("window['room_1'].localParticipant.setMicrophoneEnabled(false);");
		chromeUser.getEventManager().waitUntilEventReaches(0, "trackMuted", "RoomEvent", 1);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "trackMuted", "RoomEvent", 2);
		chromeJs.executeScript("window['room_1'].localParticipant.setMicrophoneEnabled(true);");
		chromeUser.getEventManager().waitUntilEventReaches(0, "trackUnmuted", "RoomEvent", 1);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "trackUnmuted", "RoomEvent", 2);

		// TestParticipant1 disables the video it receives, and no more of it arrives
		// until it enables it again
		WebElement videoOf0In1 = chromeUser.getDriver().findElement(remoteVideosOf1);
		this.waitAndClick(chromeUser, "#openvidu-instance-1 .toggle-video-enabled");
		// The server applies it after a 100 ms debounce and the info dialog samples
		// getStats asynchronously: let both settle before the reference value
		Thread.sleep(1000);
		long bytesReceived = this.getSubscriberVideoBytesReceived(chromeUser, videoOf0In1);
		Thread.sleep(1250);
		Assertions.assertEquals(bytesReceived, this.getSubscriberVideoBytesReceived(chromeUser, videoOf0In1),
				"A disabled video kept arriving");
		this.waitAndClick(chromeUser, "#close-dialog-btn");
		Thread.sleep(300);
		this.waitAndClick(chromeUser, "#openvidu-instance-1 .toggle-video-enabled");
		this.waitUntilSubscriberBytesReceivedIncrease(chromeUser, videoOf0In1, bytesReceived);
		this.waitUntilSubscriberFramesDecodedIncrease(chromeUser, videoOf0In1);

		// TestParticipant1 asks for each simulcast layer of TestParticipant0's camera
		WebElement cameraOf0 = chromeUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));
		Assertions.assertEquals(3, countNumberOfPublishedLayers(chromeUser, cameraOf0),
				"Wrong number of published layers");
		for (String rid : new String[] { "f", "h", "q" }) {
			this.waitUntilPublisherLayerActive(chromeUser, cameraOf0, rid, true);
		}
		final int high = getPublisherVideoLayerAttribute(chromeUser, cameraOf0, "f", "frameWidth").getAsInt();
		final int medium = getPublisherVideoLayerAttribute(chromeUser, cameraOf0, "h", "frameWidth").getAsInt();
		final int low = getPublisherVideoLayerAttribute(chromeUser, cameraOf0, "q", "frameWidth").getAsInt();
		this.waitUntilSubscriberFrameWidthIs(chromeUser, videoOf0In1, high);
		this.selectSubscriberVideoQuality(chromeUser, "#openvidu-instance-1", "LOW");
		this.waitUntilSubscriberFrameWidthIs(chromeUser, videoOf0In1, low);
		this.selectSubscriberVideoQuality(chromeUser, "#openvidu-instance-1", "MEDIUM");
		this.waitUntilSubscriberFrameWidthIs(chromeUser, videoOf0In1, medium);
		this.selectSubscriberVideoQuality(chromeUser, "#openvidu-instance-1", "HIGH");
		this.waitUntilSubscriberFrameWidthIs(chromeUser, videoOf0In1, high);
		if (!chromeUser.getDriver().findElements(By.cssSelector("app-info-dialog")).isEmpty()) {
			this.waitAndClick(chromeUser, "#close-dialog-btn");
			Thread.sleep(300);
		}

		// TestParticipant1 unsubscribes from that video and subscribes to it again
		this.waitAndClick(chromeUser, "#openvidu-instance-1 .toggle-video-subscribed");
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackUnsubscribed", "ParticipantEvent", 1);
		this.waitAndClick(chromeUser, "#openvidu-instance-1 .toggle-video-subscribed");
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 3);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8");

		// TestParticipant0 unpublishes its camera and publishes one again, a new track
		this.unpublishCamera(chromeUser, 0, 1);
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackUnpublished", "RoomEvent", 1);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "trackUnpublished", "RoomEvent", 1);
		this.publishCamera(chromeUser, 0, 3);
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 4);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "trackSubscribed", "ParticipantEvent", 5);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8");

		// And shares its screen, a second video for the other two
		this.waitAndClick(chromeUser, "#openvidu-instance-0 .add-screen-btn");
		chromeUser.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 4);
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 5);
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "trackSubscribed", "ParticipantEvent", 6);
		chromeUser.getWaiter().until(ExpectedConditions.numberOfElementsToBe(remoteVideosOf1, 2));
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8", 0);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8", 1);

		// TestParticipant1 loses its signal connection and resumes the session: both of
		// its peer connections restart ICE, and media keeps flowing both ways
		this.simulateScenario(chromeUser, 1, "signal-reconnect", 1);
		this.assertPeerConnections(chromeUser, 1, false);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8", 0);
		this.waitUntilSubscriberFramesDecodedIncrease(chromeUser, chromeUser.getDriver().findElement(remoteVideosOf0));

		// The server API lists the three participants and removes the Firefox one
		final String firefoxIdentity = "FIREFOX_SUBSCRIBER_" + firefox;
		List<ParticipantInfo> participants = LK.listParticipants("TestRoom").execute().body();
		Assertions.assertNotNull(participants, "Could not list the participants of TestRoom");
		Assertions.assertEquals(List.of(firefoxIdentity, "TestParticipant0", "TestParticipant1"),
				participants.stream().map(ParticipantInfo::getIdentity).sorted().toList(),
				"Wrong participants in TestRoom");
		LK.removeParticipant("TestRoom", firefoxIdentity).execute();
		firefoxUser.getEventManager().waitUntilEventReaches(firefox, "disconnected", "RoomEvent", 1);
		chromeUser.getEventManager().waitUntilEventReaches(0, "participantDisconnected", "RoomEvent", 1);
		chromeUser.getEventManager().waitUntilEventReaches(1, "participantDisconnected", "RoomEvent", 1);

		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * A Chrome participant that already receives a video publishes its own camera
	 * with simulcast, and publishes it again. With a single peer connection the
	 * client makes every offer and the server answers: the answer for the
	 * m-section of the video it receives has to keep the header extensions of the
	 * offer, the RID ones among them. When it left them out, Chrome left them out
	 * of the simulcast m-section of the camera too, then refused its own offer
	 * ("negotiates simulcast but does not negotiate the RID RTP header
	 * extension"): livekit-client left the room and joined it again, once for
	 * each camera published, and that rejoin is what published it
	 */
	@Test
	@DisplayName("Camera published after subscribing")
	void cameraPublishedAfterSubscribingTest() throws Exception {
		log.info("Camera published after subscribing");
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		// TestParticipant0 publishes its microphone and its camera with simulcast,
		// TestParticipant1 only subscribes
		this.addPublisher(user, true, true, false, false, true, true, null, null, null);
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 2);
		this.assertPeerConnections(user, 0, true);
		this.assertPeerConnections(user, 1, true);
		this.waitUntilSubscriberDecodes(user, 1, "video/VP8");

		// TestParticipant1 publishes its camera, with simulcast, and TestParticipant0
		// receives it, with no reconnection on the way
		this.publishCamera(user, 1, 1);
		user.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(user, 0, "video/VP8");
		Assertions.assertEquals(0, user.getEventManager().getNumEvents(1, "reconnecting-RoomEvent").get(),
				"TestParticipant1 had to reconnect to publish its camera");

		// And publishes a new one, a new simulcast m-section
		this.unpublishCamera(user, 1, 1);
		user.getEventManager().waitUntilEventReaches(0, "trackUnpublished", "RoomEvent", 1);
		this.publishCamera(user, 1, 2);
		user.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 2);
		this.waitUntilSubscriberDecodes(user, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(user, 1, "video/VP8");
		for (int instance = 0; instance < 2; instance++) {
			Assertions.assertEquals(0,
					user.getEventManager().getNumEvents(instance, "reconnecting-RoomEvent").get(),
					"TestParticipant" + instance + " reconnected");
		}
		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Signal Reliable DataChannel")
	void signalReliableTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		log.info("Signal Reliable DataChannel");
		signalReliableLossyAux(user, true);
	}

	@Test
	@DisplayName("Signal Lossy DataChannel")
	void signalLossyTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		log.info("Signal Lossy DataChannel");
		signalReliableLossyAux(user, false);
	}

	private void signalReliableLossyAux(OpenViduTestappUser user, boolean reliable) throws Exception {
		final int expectedKind = reliable ? 0 : 1; // DataPacket_Kind: RELIABLE=0, LOSSY=1
		final String expectedKindStr = reliable ? "RELIABLE" : "LOSSY";
		final String btnClass = reliable ? ".message-reliable-btn" : ".message-lossy-btn";

		for (int i = 0; i < 2; i++) {
			WebElement addUserBtn = user.getDriver().findElement(By.id("add-user-btn"));
			addUserBtn.click();
			user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + i + " .subscriber-checkbox")).click();
			user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + i + " .publisher-checkbox")).click();
		}
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("participantActive", "RoomEvent", 1);

		Collection<Entry<String, String>> assertions = new ArrayList<>();
		List<Integer> kindAssertions = Collections.synchronizedList(new ArrayList<>());

		// Broadcast from TestParticipant0
		final CountDownLatch broadcastLatch0 = new CountDownLatch(2);

		user.getEventManager().on(1, "dataReceived", "RoomEvent", json -> {
			assertions.add(new AbstractMap.SimpleEntry<>(
					"Message from TestParticipant0 to all room (kind: " + expectedKindStr + ")",
					json.getAsJsonObject().get("eventDescription").getAsString()));
			kindAssertions.add(json.getAsJsonObject().get("eventContent").getAsJsonObject().get("kind").getAsInt());
			broadcastLatch0.countDown();
		});
		user.getEventManager().on(1, "dataReceived", "ParticipantEvent", json -> {
			assertions.add(new AbstractMap.SimpleEntry<>(
					"Message from TestParticipant0 to all room (kind: " + expectedKindStr + ")",
					json.getAsJsonObject().get("eventDescription").getAsString()));
			kindAssertions.add(json.getAsJsonObject().get("eventContent").getAsJsonObject().get("kind").getAsInt());
			broadcastLatch0.countDown();
		});

		user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 " + btnClass)).click();
		user.getEventManager().waitUntilEventReaches(1, "dataReceived", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "dataReceived", "ParticipantEvent", 1);
		// Do not trigger own signals
		Assertions.assertEquals(0, user.getEventManager().getNumEvents(0, "dataReceived-RoomEvent").get());
		Assertions.assertEquals(0, user.getEventManager().getNumEvents(0, "dataReceived-ParticipantEvent").get());

		if (!broadcastLatch0.await(3, TimeUnit.SECONDS)) {
			Assertions.fail("Timeout waiting for broadcast signal event from TestParticipant0");
		}
		assertions.forEach(assertion -> Assertions.assertEquals(assertion.getKey(), assertion.getValue()));
		kindAssertions.forEach(
				kind -> Assertions.assertEquals(expectedKind, kind, "Expected DataPacket_Kind " + expectedKind));
		user.getEventManager().off(1, "dataReceived", "RoomEvent");
		user.getEventManager().off(1, "dataReceived", "ParticipantEvent");
		assertions.clear();
		kindAssertions.clear();
		user.getEventManager().clearAllCurrentEvents();

		// Broadcast from TestParticipant1
		final CountDownLatch broadcastLatch1 = new CountDownLatch(2);

		user.getEventManager().on(0, "dataReceived", "RoomEvent", json -> {
			assertions.add(new AbstractMap.SimpleEntry<>(
					"Message from TestParticipant1 to all room (kind: " + expectedKindStr + ")",
					json.getAsJsonObject().get("eventDescription").getAsString()));
			kindAssertions.add(json.getAsJsonObject().get("eventContent").getAsJsonObject().get("kind").getAsInt());
			broadcastLatch1.countDown();
		});
		user.getEventManager().on(0, "dataReceived", "ParticipantEvent", json -> {
			assertions.add(new AbstractMap.SimpleEntry<>(
					"Message from TestParticipant1 to all room (kind: " + expectedKindStr + ")",
					json.getAsJsonObject().get("eventDescription").getAsString()));
			kindAssertions.add(json.getAsJsonObject().get("eventContent").getAsJsonObject().get("kind").getAsInt());
			broadcastLatch1.countDown();
		});
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 " + btnClass)).click();
		user.getEventManager().waitUntilEventReaches(0, "dataReceived", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "dataReceived", "ParticipantEvent", 1);
		// Do not trigger own signals
		Assertions.assertEquals(1, user.getEventManager().getNumEvents(0, "dataReceived-RoomEvent").get());
		Assertions.assertEquals(1, user.getEventManager().getNumEvents(0, "dataReceived-ParticipantEvent").get());

		if (!broadcastLatch1.await(3, TimeUnit.SECONDS)) {
			Assertions.fail("Timeout waiting for broadcast signal event from TestParticipant1");
		}
		assertions.forEach(assertion -> Assertions.assertEquals(assertion.getKey(), assertion.getValue()));
		kindAssertions.forEach(
				kind -> Assertions.assertEquals(expectedKind, kind, "Expected DataPacket_Kind " + expectedKind));
		user.getEventManager().off(0, "dataReceived", "RoomEvent");
		user.getEventManager().off(0, "dataReceived", "ParticipantEvent");
		assertions.clear();
		kindAssertions.clear();
		user.getEventManager().clearAllCurrentEvents();

		// Signal specific participant

		// Signal from TestParticipant0 to TestParticipant1
		final CountDownLatch directLatch0 = new CountDownLatch(2);

		user.getEventManager().on(1, "dataReceived", "RoomEvent", json -> {
			assertions.add(new AbstractMap.SimpleEntry<>(
					"Message from TestParticipant0 to TestParticipant1 (kind: " + expectedKindStr + ")",
					json.getAsJsonObject().get("eventDescription").getAsString()));
			kindAssertions.add(json.getAsJsonObject().get("eventContent").getAsJsonObject().get("kind").getAsInt());
			directLatch0.countDown();
		});
		user.getEventManager().on(1, "dataReceived", "ParticipantEvent", json -> {
			assertions.add(new AbstractMap.SimpleEntry<>(
					"Message from TestParticipant0 to TestParticipant1 (kind: " + expectedKindStr + ")",
					json.getAsJsonObject().get("eventDescription").getAsString()));
			kindAssertions.add(json.getAsJsonObject().get("eventContent").getAsJsonObject().get("kind").getAsInt());
			directLatch0.countDown();
		});
		user.getDriver()
				.findElement(
						By.cssSelector("#openvidu-instance-0 app-participant.remote-participant " + btnClass))
				.click();
		user.getEventManager().waitUntilEventReaches(1, "dataReceived", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "dataReceived", "ParticipantEvent", 1);
		// Do not trigger own signals
		Assertions.assertEquals(0, user.getEventManager().getNumEvents(0, "dataReceived-RoomEvent").get());
		Assertions.assertEquals(0, user.getEventManager().getNumEvents(0, "dataReceived-ParticipantEvent").get());

		if (!directLatch0.await(3, TimeUnit.SECONDS)) {
			Assertions.fail("Timeout waiting for direct signal event from TestParticipant0");
		}
		assertions.forEach(assertion -> Assertions.assertEquals(assertion.getKey(), assertion.getValue()));
		kindAssertions.forEach(
				kind -> Assertions.assertEquals(expectedKind, kind, "Expected DataPacket_Kind " + expectedKind));
		user.getEventManager().off(1, "dataReceived", "RoomEvent");
		user.getEventManager().off(1, "dataReceived", "ParticipantEvent");
		assertions.clear();
		kindAssertions.clear();
		user.getEventManager().clearAllCurrentEvents();

		// Signal from TestParticipant1 to TestParticipant0
		final CountDownLatch directLatch1 = new CountDownLatch(2);

		user.getEventManager().on(0, "dataReceived", "RoomEvent", json -> {
			assertions.add(new AbstractMap.SimpleEntry<>(
					"Message from TestParticipant1 to TestParticipant0 (kind: " + expectedKindStr + ")",
					json.getAsJsonObject().get("eventDescription").getAsString()));
			kindAssertions.add(json.getAsJsonObject().get("eventContent").getAsJsonObject().get("kind").getAsInt());
			directLatch1.countDown();
		});
		user.getEventManager().on(0, "dataReceived", "ParticipantEvent", json -> {
			assertions.add(new AbstractMap.SimpleEntry<>(
					"Message from TestParticipant1 to TestParticipant0 (kind: " + expectedKindStr + ")",
					json.getAsJsonObject().get("eventDescription").getAsString()));
			kindAssertions.add(json.getAsJsonObject().get("eventContent").getAsJsonObject().get("kind").getAsInt());
			directLatch1.countDown();
		});
		user.getDriver()
				.findElement(
						By.cssSelector("#openvidu-instance-1 app-participant.remote-participant " + btnClass))
				.click();
		user.getEventManager().waitUntilEventReaches(0, "dataReceived", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "dataReceived", "ParticipantEvent", 1);
		// Do not trigger own signals
		Assertions.assertEquals(0, user.getEventManager().getNumEvents(1, "dataReceived-RoomEvent").get());
		Assertions.assertEquals(0, user.getEventManager().getNumEvents(1, "dataReceived-ParticipantEvent").get());

		if (!directLatch1.await(3, TimeUnit.SECONDS)) {
			Assertions.fail("Timeout waiting for direct signal event from TestParticipant1");
		}
		assertions.forEach(assertion -> Assertions.assertEquals(assertion.getKey(), assertion.getValue()));
		kindAssertions.forEach(
				kind -> Assertions.assertEquals(expectedKind, kind, "Expected DataPacket_Kind " + expectedKind));

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("ConnectionQualityChanged")
	void connectionQualityChangedTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("ConnectionQualityChanged");

		user.getDriver().findElement(By.id("auto-join-checkbox")).click();
		user.getDriver().findElement(By.id("one2one-btn")).click();

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("connectionQualityChanged", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("connectionQualityChanged", "ParticipantEvent", 4);

		// Expect the connection quality events to include as text content: "excellent"
		user.getDriver().findElements(By.cssSelector(".connectionQualityChanged-TestParticipant0 .event-content"))
				.forEach(el -> Assertions.assertTrue(el.getText().contains("excellent"),
						"Expected connection quality to be excellent"));
		user.getDriver().findElements(By.cssSelector(".connectionQualityChanged-TestParticipant1 .event-content"))
				.forEach(el -> Assertions.assertTrue(el.getText().contains("excellent"),
						"Expected connection quality to be excellent"));

		gracefullyLeaveParticipants(user, 2);
	}

	private List<WebElement> getConnectionQualityEventContents(OpenViduTestappUser user, int numberOfUser,
			String participantName) {
		String xpath = "//*[@id='openvidu-instance-" + numberOfUser
				+ "']//mat-expansion-panel[.//mat-expansion-panel-header[contains(@class,'connectionQualityChanged-"
				+ participantName + "')]]//div[contains(@class,'event-content')]";
		return user.getDriver().findElements(By.xpath(xpath));
	}

	// Latest connection-quality level currently reported for a participant, or null
	// if none yet.
	private ConnectionQuality latestConnectionQuality(OpenViduTestappUser user, int numberOfUser,
			String participantName) {
		List<WebElement> contents = getConnectionQualityEventContents(user, numberOfUser, participantName);
		for (int i = contents.size() - 1; i >= 0; i--) {
			String text = contents.get(i).getAttribute("textContent");
			if (text == null) {
				continue;
			}
			text = text.toLowerCase().trim();
			if (text.contains("excellent")) {
				return ConnectionQuality.EXCELLENT;
			}
			if (text.contains("good")) {
				return ConnectionQuality.GOOD;
			}
			if (text.contains("poor")) {
				return ConnectionQuality.POOR;
			}
			if (text.contains("lost")) {
				return ConnectionQuality.LOST;
			}
		}
		return null;
	}

	private static int qualityRank(ConnectionQuality quality) {
		if (quality == null) {
			return Integer.MAX_VALUE;
		}
		switch (quality) {
			case LOST:
				return 0;
			case POOR:
				return 1;
			case GOOD:
				return 2;
			case EXCELLENT:
				return 3;
			default:
				return Integer.MAX_VALUE;
		}
	}

	private static ConnectionQuality worstQuality(ConnectionQuality a, ConnectionQuality b) {
		return qualityRank(b) < qualityRank(a) ? b : a;
	}

	// Holds the current impairment for `holdMillis` and records, for that loss
	// step, the WORST quality each participant reported at any point during it,
	// and the publisher's qualities reported for the first time during it.
	private void holdAndRecordWorstQuality(OpenViduTestappUser publisher, OpenViduTestappUser subscriber,
			long holdMillis, int lossPct, Map<Integer, ConnectionQuality> publisherQuality,
			Map<Integer, ConnectionQuality> subscriberQuality, Map<ConnectionQuality, Integer> publisherFirstReported)
			throws InterruptedException {
		final long sampleIntervalMillis = 1000;
		final long deadline = System.currentTimeMillis() + holdMillis;
		ConnectionQuality worstPublisher = null;
		ConnectionQuality worstSubscriber = null;
		do {
			final ConnectionQuality publisherNow = latestConnectionQuality(publisher, 0, "PunchbagUser");
			noteFirstReported(publisherFirstReported, publisherNow, lossPct);
			worstPublisher = worstQuality(worstPublisher, publisherNow);
			worstSubscriber = worstQuality(worstSubscriber, latestConnectionQuality(subscriber, 0, "RegularUser"));
			Thread.sleep(sampleIntervalMillis);
		} while (System.currentTimeMillis() < deadline);
		publisherQuality.put(lossPct, worstPublisher);
		subscriberQuality.put(lossPct, worstSubscriber);
	}

	// Notes the loss% at which a quality is reported for the first time. The map
	// keeps its qualities in the order they were first reported.
	private static void noteFirstReported(Map<ConnectionQuality, Integer> firstReported, ConnectionQuality quality,
			int lossPct) {
		if (quality != null) {
			firstReported.putIfAbsent(quality, lossPct);
		}
	}

	// Loss% at which `level` was reported for the first time, or -1 if it never
	// was. The worst quality of each loss step does not tell: a participant that
	// goes from EXCELLENT to GOOD and then to POOR within one step did report GOOD.
	private static int firstLossReaching(Map<ConnectionQuality, Integer> firstReported, ConnectionQuality level) {
		return firstReported.getOrDefault(level, -1);
	}

	// Whether both qualities were reported, `earlier` for the first time before
	// `later`.
	private static boolean firstReportedBefore(Map<ConnectionQuality, Integer> firstReported,
			ConnectionQuality earlier, ConnectionQuality later) {
		final List<ConnectionQuality> order = new ArrayList<>(firstReported.keySet());
		return order.contains(earlier) && order.contains(later) && order.indexOf(earlier) < order.indexOf(later);
	}

	// Render the ramp results (publisher vs subscriber-self quality per loss step)
	// + the band transitions as a single log table.
	private static String buildRampResultTable(Map<Integer, ConnectionQuality> publisher,
			Map<Integer, ConnectionQuality> subscriber, Map<ConnectionQuality, Integer> publisherFirstReported) {
		StringBuilder sb = new StringBuilder("\nConnectionQuality ramp-up results\n");
		sb.append("  loss% | PunchbagUser (publisher) | RegularUser (subscriber, self)\n");
		sb.append("  ------+--------------------------+-------------------------------\n");
		ConnectionQuality prev = null;
		for (Entry<Integer, ConnectionQuality> e : publisher.entrySet()) {
			int pct = e.getKey();
			ConnectionQuality pub = e.getValue();
			ConnectionQuality sub = subscriber.get(pct);
			String transition = (prev != null && pub != prev) ? "   <- " + prev + " -> " + pub : "";
			sb.append(String.format("  %4d%% | %-24s | %-30s%s%n", pct, String.valueOf(pub), String.valueOf(sub),
					transition));
			prev = pub;
		}
		sb.append("  transitions: EXCELLENT->GOOD @")
				.append(firstLossReaching(publisherFirstReported, ConnectionQuality.GOOD)).append("%, GOOD->POOR @")
				.append(firstLossReaching(publisherFirstReported, ConnectionQuality.POOR)).append("%, POOR->LOST @")
				.append(firstLossReaching(publisherFirstReported, ConnectionQuality.LOST)).append("%");
		sb.append("\n  publisher's qualities in the order first reported: ").append(publisherFirstReported.keySet());
		return sb.toString();
	}

	private void assertConnectionQualityNeverDegraded(OpenViduTestappUser user, int numberOfUser,
			String participantName) {
		List<WebElement> contents = getConnectionQualityEventContents(user, numberOfUser, participantName);
		Assertions.assertFalse(contents.isEmpty(), "Expected at least one connectionQualityChanged event for "
				+ participantName + " in openvidu-instance-" + numberOfUser);
		String latest = null;
		for (WebElement el : contents) {
			String quality = el.getAttribute("textContent");
			if (quality == null) {
				continue;
			}
			quality = quality.toLowerCase().trim();
			if (quality.isEmpty()) {
				continue;
			}
			Assertions.assertFalse(quality.contains("poor") || quality.contains("lost"),
					"Connection quality for " + participantName + " (openvidu-instance-" + numberOfUser
							+ ") must never be POOR or LOST under server-side-only conditions, but observed: '"
							+ quality
							+ "'");
			latest = quality;
		}
		Assertions.assertNotNull(latest,
				"No connection quality value found for " + participantName + " in openvidu-instance-" + numberOfUser);
		Assertions.assertTrue(latest.contains("excellent"),
				"Connection quality for " + participantName + " (openvidu-instance-" + numberOfUser
						+ ") should settle on EXCELLENT, but the latest value was: '" + latest + "'");
	}

	@Test
	@DisplayName("ConnectionQuality EXCELLENT with many published and subscribed tracks")
	void connectionQualityManyTracksAlwaysExcellentTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("ConnectionQuality EXCELLENT with many published and subscribed tracks");

		final int N = 3;
		user.getDriver().findElement(By.id("auto-join-checkbox")).click();
		WebElement nInput = user.getDriver().findElement(By.id("one2many-input"));
		nInput.clear();
		nInput.sendKeys(String.valueOf(N));
		user.getDriver().findElement(By.id("one2one-btn")).click();

		// N participants, each publishing audio+video and subscribing to all others
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", N);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2 * N);
		user.getEventManager().waitUntilEventReaches("connectionQualityChanged", "RoomEvent", N);

		// Let quality settle and give any (wrong) degradation time to surface
		Thread.sleep(CONNECTION_QUALITY_OBSERVATION_MS);

		for (int i = 0; i < N; i++) {
			assertConnectionQualityNeverDegraded(user, i, "TestParticipant" + i);
		}

		gracefullyLeaveParticipants(user, N);
	}

	@Test
	@DisplayName("ConnectionQuality EXCELLENT when publisher pauses a track")
	void connectionQualityPublisherPauseAlwaysExcellentTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("ConnectionQuality EXCELLENT when publisher pauses a track");

		user.getDriver().findElement(By.id("auto-join-checkbox")).click();
		user.getDriver().findElement(By.id("one2one-btn")).click();

		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("connectionQualityChanged", "RoomEvent", 2);

		// Publisher (instance 0) pauses (mutes) its video track -> the scorer heals to
		// EXCELLENT (mute -> cMaxScore), so quality must not degrade.
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .mute-unmute-video")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches("trackMuted", "RoomEvent", 2);

		Thread.sleep(CONNECTION_QUALITY_OBSERVATION_MS);

		assertConnectionQualityNeverDegraded(user, 0, "TestParticipant0");
		assertConnectionQualityNeverDegraded(user, 1, "TestParticipant1");

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("ConnectionQuality EXCELLENT when subscriber pauses a track")
	void connectionQualitySubscriberPauseAlwaysExcellentTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("ConnectionQuality EXCELLENT when subscriber pauses a track");

		user.getDriver().findElement(By.id("auto-join-checkbox")).click();
		user.getDriver().findElement(By.id("one2one-btn")).click();

		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("connectionQualityChanged", "RoomEvent", 2);

		// Subscriber (instance 1) disables playback of the subscribed video track ->
		// the
		// DownTrack forwarder is muted and the downstream scorer heals to EXCELLENT.
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-enabled")).sendKeys(Keys.ENTER);

		Thread.sleep(CONNECTION_QUALITY_OBSERVATION_MS);

		assertConnectionQualityNeverDegraded(user, 0, "TestParticipant0");
		assertConnectionQualityNeverDegraded(user, 1, "TestParticipant1");

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("ConnectionQuality EXCELLENT when Dynacast pauses an unsubscribed track")
	void connectionQualityDynacastPauseAlwaysExcellentTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("ConnectionQuality EXCELLENT when Dynacast pauses an unsubscribed track");

		// Instance 0: video-only publisher with Dynacast + simulcast enabled.
		this.addPublisher(user, false, true, true, false, false, true, null, null, null);
		// Instance 1: subscriber only.
		this.addSubscriber(user, true);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("connectionQualityChanged", "RoomEvent", 1);

		// Subscriber unsubscribes from the only track -> the publisher's track becomes
		// fully unwatched -> Dynacast pauses it -> the publisher stops sending and the
		// mediasoup Producer score would decay to 0. Connection quality MUST stay
		// EXCELLENT, NOT drop to POOR/LOST.
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-subscribed"))
				.sendKeys(Keys.ENTER);

		// Generous wait: Dynacast pause delay + producer inactivity (~1.5s) + EMA +
		// room ticks
		Thread.sleep(CONNECTION_QUALITY_OBSERVATION_MS + 10000);

		assertConnectionQualityNeverDegraded(user, 0, "TestParticipant0");

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("ConnectionQuality EXCELLENT when Adaptive Stream pauses a track")
	void connectionQualityAdaptiveStreamPauseAlwaysExcellentTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("ConnectionQuality EXCELLENT when Adaptive Stream pauses a track");

		// one2one publishes audio+video with Adaptive Stream enabled (testapp default).
		user.getDriver().findElement(By.id("auto-join-checkbox")).click();
		user.getDriver().findElement(By.id("one2one-btn")).click();

		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("connectionQualityChanged", "RoomEvent", 2);

		// Hide the remote video elements so Adaptive Stream pauses those subscriptions
		// (Adaptive Stream pauses tracks whose <video> element is not visible). Whether
		// or not the auto-pause triggers in headless, the quality must remain
		// EXCELLENT.
		((JavascriptExecutor) user.getDriver()).executeScript(
				"document.querySelectorAll('video.remote').forEach(v => v.style.display = 'none');");

		Thread.sleep(CONNECTION_QUALITY_OBSERVATION_MS);

		assertConnectionQualityNeverDegraded(user, 0, "TestParticipant0");
		assertConnectionQualityNeverDegraded(user, 1, "TestParticipant1");

		gracefullyLeaveParticipants(user, 2);
	}

	private void waitUntilConnectionQuality(OpenViduTestappUser user, int numberOfUser, String participantName,
			java.util.function.Predicate<String> matcher, int timeoutSeconds, String errMsg)
			throws InterruptedException {
		long start = System.currentTimeMillis();
		String latest = "<none>";
		while (System.currentTimeMillis() - start < timeoutSeconds * 1000L) {
			List<WebElement> contents = getConnectionQualityEventContents(user, numberOfUser, participantName);
			if (!contents.isEmpty()) {
				String text = contents.get(contents.size() - 1).getAttribute("textContent");
				if (text != null) {
					latest = text.toLowerCase().trim();
					if (matcher.test(latest)) {
						return;
					}
				}
			}
			Thread.sleep(1000);
		}
		Assertions.fail(errMsg + " (latest observed for " + participantName + ": '" + latest + "')");
	}

	/**
	 * Wait until a participant's connection quality SETTLES — no new
	 * connectionQualityChanged level-change event for
	 * {@link #CONNECTION_QUALITY_STABLE_MS} — and then assert the settled (latest)
	 * level is {@code expectedLevel} (LiveKit's {@link ConnectionQuality}).
	 *
	 * Unlike {@link #waitUntilConnectionQuality}, which returns the instant a level
	 * is merely OBSERVED, this checks the LAST event, so a transient pass-through
	 * (e.g. EXCELLENT -> GOOD -> POOR) is NOT mistaken for "settled at GOOD", and a
	 * quality that never degrades (stays EXCELLENT) is not mistaken either. Fails
	 * if it settles at a different level or never settles within
	 * {@code timeoutSeconds}.
	 */
	private void assertConnectionQualitySettlesAt(OpenViduTestappUser user, int numberOfUser, String participantName,
			ConnectionQuality expectedLevel, int timeoutSeconds, String errMsg)
			throws InterruptedException {
		long start = System.currentTimeMillis();
		String settledLevel = null;
		long stableSince = start;
		while (System.currentTimeMillis() - start < timeoutSeconds * 1000L) {
			List<WebElement> contents = getConnectionQualityEventContents(user, numberOfUser, participantName);
			String current = null;
			if (!contents.isEmpty()) {
				String text = contents.get(contents.size() - 1).getAttribute("textContent");
				if (text != null && !text.isBlank()) {
					current = text.toLowerCase().trim();
				}
			}
			if (current != null) {
				if (!current.equals(settledLevel)) {
					// A new (different) latest level resets the stabilization timer.
					settledLevel = current;
					stableSince = System.currentTimeMillis();
				} else if (System.currentTimeMillis() - stableSince >= CONNECTION_QUALITY_STABLE_MS) {
					Assertions.assertTrue(settledLevel.contains(expectedLevel.name().toLowerCase()),
							errMsg + " (connection quality for " + participantName + " settled at '" + settledLevel
									+ "', expected " + expectedLevel + ")");
					return;
				}
			}
			Thread.sleep(500);
		}
		Assertions.fail(errMsg + " (connection quality for " + participantName + " did not settle within "
				+ timeoutSeconds + "s; latest observed: '" + settledLevel + "')");
	}

	/** A task that may throw a checked exception, for {@link #runInParallel}. */
	@FunctionalInterface
	private interface ThrowingRunnable {
		void run() throws Exception;
	}

	/**
	 * Run the given tasks concurrently (one thread each), wait for all to finish,
	 * then propagate the first failure — AssertionError or any exception — to the
	 * caller's thread, so assertions inside the tasks actually fail the test (an
	 * AssertionError thrown in a worker thread would otherwise be lost). Every
	 * failure is logged and the ones after the first travel as suppressed
	 * exceptions of the propagated one, so no browser's error is masked by
	 * another's. Each task MUST drive a distinct WebDriver, since a Selenium driver
	 * is not thread-safe.
	 */
	private void runInParallel(ThrowingRunnable... tasks) throws Exception {
		ExecutorService executor = Executors.newFixedThreadPool(tasks.length);
		try {
			List<Callable<Void>> callables = new ArrayList<>();
			for (ThrowingRunnable task : tasks) {
				callables.add(() -> {
					task.run();
					return null;
				});
			}
			List<Throwable> failures = new ArrayList<>();
			int index = 0;
			for (Future<Void> future : executor.invokeAll(callables)) {
				index++;
				try {
					future.get();
				} catch (ExecutionException e) {
					Throwable cause = e.getCause() != null ? e.getCause() : e;
					log.error("Parallel task {} of {} failed", index, tasks.length, cause);
					failures.add(cause);
				}
			}
			if (!failures.isEmpty()) {
				Throwable cause = failures.get(0);
				for (int i = 1; i < failures.size(); i++) {
					cause.addSuppressed(failures.get(i));
				}
				if (cause instanceof Error) {
					throw (Error) cause;
				}
				if (cause instanceof Exception) {
					throw (Exception) cause;
				}
				throw new RuntimeException(cause);
			}
		} finally {
			executor.shutdownNow();
		}
	}

	/**
	 * Dump everything needed to understand why the bridged (netem) PunchbagUser
	 * can't reach the SFU via
	 * the LiveKit URL.
	 */
	private void dumpNetemEstablishmentDiagnostics(OpenViduTestappUser user, String livekitUrl) {
		try {
			log.error("===== PunchbagUser establishment FAILED; dumping diagnostics. LiveKit URL = {} =====",
					livekitUrl);
			String hostPort = livekitUrl.replaceFirst("^wss?://", "").replaceFirst("/.*$", "");
			String host = hostPort.contains(":") ? hostPort.substring(0, hostPort.indexOf(':')) : hostPort;
			int port = hostPort.contains(":") ? Integer.parseInt(hostPort.substring(hostPort.indexOf(':') + 1)) : 7443;

			// (1) SFU container view + host interfaces, from the docker host
			log.error("[sfu-diag] docker inspect openvidu Networks ->\n{}",
					commandLine.executeCommand("docker inspect -f '{{json .NetworkSettings.Networks}}' openvidu 2>&1",
							30));
			log.error("[sfu-diag] openvidu IP-related env (NODE_IP / LAN_*) ->\n{}", commandLine.executeCommand(
					"docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' openvidu 2>&1 | grep -iE 'NODE_IP|LAN_|EXTERNAL|_IP' || true",
					30));
			log.error("[sfu-diag] docker host interfaces ->\n{}",
					commandLine.executeCommand("ip -o addr 2>&1 || ifconfig -a 2>&1 || true", 30));

			// (2) Netem container network-side probes (inside its own netns)
			NetworkConditioner.logConnectivityDiagnostics(getNetemContainerName(user), host, port);

			// (3) Browser console (best-effort; may be empty without goog:loggingPrefs)
			try {
				org.openqa.selenium.logging.LogEntries entries = user.getDriver().manage().logs()
						.get(org.openqa.selenium.logging.LogType.BROWSER);
				StringBuilder sb = new StringBuilder();
				entries.forEach(en -> sb.append(en.getLevel()).append(' ').append(en.getMessage()).append('\n'));
				log.error("[browser-console] PunchbagUser ->\n{}", sb.length() == 0 ? "(empty)" : sb.toString());
			} catch (Exception ce) {
				log.error("[browser-console] unavailable: {}", ce.getMessage());
			}
		} catch (Exception diagEx) {
			log.error("Diagnostics dump itself failed (ignoring)", diagEx);
		}
	}

	private String getConnectedSfuPortForPublisherPC(OpenViduTestappUser user, int numberOfUser)
			throws InterruptedException {
		return extractConnectedSfuPort(readPcTransportsInfoJson(user, numberOfUser), "publisher");
	}

	private String getConnectedSfuPortForSubscriberPC(OpenViduTestappUser user, int numberOfUser)
			throws InterruptedException {
		return extractConnectedSfuPort(readPcTransportsInfoJson(user, numberOfUser), "subscriber");
	}

	private static String extractConnectedSfuPort(String json, String transport) {
		if (json == null) {
			return null;
		}
		// Locate the transport's object, e.g. "publisher": { ... }. Matching the object
		// form '{' (not '[') ignores the RTCIceCandidateStats arrays. No such element
		// => return null.
		java.util.regex.Matcher object = java.util.regex.Pattern.compile("\"" + transport + "\"\\s*:\\s*\\{([^}]*)\\}")
				.matcher(json);
		if (!object.find()) {
			return null;
		}
		// Within that object, read the connectedAddress port ("ip:port" or the empty-IP
		// ":port" form).
		java.util.regex.Matcher port = java.util.regex.Pattern.compile("\"connectedAddress\"\\s*:\\s*\"[^\"]*:(\\d+)\"")
				.matcher(object.group(1));
		return port.find() ? port.group(1) : null;
	}

	private String readPcTransportsInfoJson(OpenViduTestappUser user, int numberOfUser) throws InterruptedException {
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + numberOfUser + " .peer-info-btn")).click();
		final java.util.regex.Pattern addrPattern = java.util.regex.Pattern
				.compile("\"connectedAddress\"\\s*:\\s*\"[^\"]*:(\\d+)\"");
		String json = null;
		for (int i = 0; i < 10; i++) {
			try {
				json = user.getDriver().findElement(By.id("info-text-area")).getDomProperty("value");
				if (json != null && addrPattern.matcher(json).find()) {
					break;
				}
			} catch (org.openqa.selenium.NoSuchElementException ignored) {
			}
			Thread.sleep(500);
		}
		try {
			user.getDriver().findElement(By.id("close-dialog-btn")).click();
		} catch (org.openqa.selenium.NoSuchElementException ignored) {
		}
		return json;
	}

	private Pair<OpenViduTestappUser, OpenViduTestappUser> connectionQualityTest(boolean isPublisher,
			boolean isSubscriber, Integer outboundPacketLoss, Integer inboundPacketLoss) throws Exception {
		return connectionQualityTest(isPublisher, isSubscriber, outboundPacketLoss, inboundPacketLoss, false);
	}

	/**
	 * {@code videoOptimizations} means simulcast, dynacast and adaptiveStream
	 * enabled for both users with a 1280x720 camera, so the camera is published as
	 * three VP8 simulcast layers. Without them the camera is a single 640x480
	 * layer. Audio is the same in both cases (Opus with the livekit-client
	 * defaults, DTX and RED).
	 *
	 * The unique room name is because livekit-server stores an ICE config cache
	 * (`iceConfigCache`) of [roomName, participantIdentity] that can force a
	 * participant to use TCP candidates during 5 minutes. Both room names and
	 * participant identities can survive between different Room entities, so one
	 * test could affect the next.
	 */
	private Pair<OpenViduTestappUser, OpenViduTestappUser> connectionQualityTest(boolean isPublisher,
			boolean isSubscriber, Integer outboundPacketLoss, Integer inboundPacketLoss, boolean videoOptimizations)
			throws Exception {

		final String roomName = "ConnectionQuality" + System.currentTimeMillis();
		final Integer width = videoOptimizations ? 1280 : null;
		final Integer height = videoOptimizations ? 720 : null;

		final String secureLivekitUrlFromOpenViduLocalDeployment = prepareNetemBrowsers();

		// Both browsers are up before anyone joins: a Room lasts 5 minutes in the
		// evaluation mode of the server, and on a machine with a busy disk a browser's
		// container alone has taken 30 seconds to start
		OpenViduTestappUser punchbagUser = setupNetemBrowserUser(secureLivekitUrlFromOpenViduLocalDeployment);
		OpenViduTestappUser regularUser = setupNetemBrowserUser(secureLivekitUrlFromOpenViduLocalDeployment);

		if (!isPublisher && !isSubscriber) {
			throw new IllegalArgumentException("At least one of isPublisher or isSubscriber must be true");
		}
		if (isPublisher) {
			this.addPublisher(punchbagUser, isSubscriber, videoOptimizations, videoOptimizations, videoOptimizations,
					true, true, width, height, null);
		} else {
			// Publish audio only (and keep subscribing) so the OTHER user subscribes to
			// PunchbagUser and therefore also receives its connectionQualityChanged events
			// - a user only gets quality events for itself and the participants it is
			// subscribed to. PunchbagUser still subscribes to RegularUser's audio+video,
			// which is the downlink actually impaired in this scenario; the extra audio
			// uplink stays clean and does not affect its (min-based) quality.
			this.addPublisher(punchbagUser, true, videoOptimizations, videoOptimizations, videoOptimizations, true,
					false, null, null, null);
		}

		setParticipantAndRoomName(punchbagUser, "PunchbagUser", roomName);

		punchbagUser.getDriver().findElement(By.cssSelector(".connect-btn")).sendKeys(Keys.ENTER);
		try {
			punchbagUser.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		} catch (Exception e) {
			// The bridged (netem) PunchbagUser failed to establish (seen in CI). Dump why
			// before failing.
			dumpNetemEstablishmentDiagnostics(punchbagUser, secureLivekitUrlFromOpenViduLocalDeployment);
			throw e;
		}
		// PunchbagUser always publishes now: audio+video as a publisher, audio only as
		// a subscriber.
		punchbagUser.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", isPublisher ? 2 : 1);
		punchbagUser.getEventManager().waitUntilEventReaches("connectionQualityChanged", "RoomEvent", 1);
		punchbagUser.getEventManager().waitUntilEventReaches("connectionQualityChanged", "ParticipantEvent", 1);

		waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser", q -> q.contains("excellent"), 20,
				"Expected baseline connection quality to be EXCELLENT before impairment");

		if (isSubscriber) {
			this.addPublisher(regularUser, true, videoOptimizations, videoOptimizations, videoOptimizations, true, true,
					width, height, null);
		} else {
			this.addSubscriber(regularUser, videoOptimizations);
		}
		setParticipantAndRoomName(regularUser, "RegularUser", roomName);

		regularUser.getDriver().findElement(By.cssSelector(".connect-btn")).sendKeys(Keys.ENTER);
		if (isPublisher) {
			regularUser.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);
			punchbagUser.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 2);
		}
		if (isSubscriber) {
			punchbagUser.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);
			regularUser.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 2);
		}

		regularUser.getEventManager().waitUntilEventReaches("connectionQualityChanged", "RoomEvent", 2);
		regularUser.getEventManager().waitUntilEventReaches("connectionQualityChanged", "ParticipantEvent", 2);
		punchbagUser.getEventManager().waitUntilEventReaches("connectionQualityChanged", "RoomEvent", 1);
		punchbagUser.getEventManager().waitUntilEventReaches("connectionQualityChanged", "ParticipantEvent", 1);

		waitUntilConnectionQuality(regularUser, 0, "RegularUser", q -> q.contains("excellent"), 20,
				"Expected baseline connection quality to be EXCELLENT");
		waitUntilConnectionQuality(regularUser, 0, "PunchbagUser", q -> q.contains("excellent"), 20,
				"Expected baseline connection quality to be EXCELLENT");

		// Read the media port this client's publisher PC is connected to in
		// openvidu-server
		String publisherPortInSfu = getConnectedSfuPortForPublisherPC(punchbagUser, 0);
		Assertions.assertFalse(publisherPortInSfu == null || publisherPortInSfu.isBlank(),
				"Could not read the connected media port for the publisher PC");
		// Read the media port this client's subscriber PC is connected to in
		// openvidu-server
		String subscriberPortInSfue = getConnectedSfuPortForSubscriberPC(punchbagUser, 0);
		if (subscriberPortInSfue == null) {
			log.info("Single peer connection mode is in use. Only publisher PC available, using port "
					+ publisherPortInSfu);
		}

		punchbagUser.getEventManager().clearAllCurrentEvents();
		regularUser.getEventManager().clearAllCurrentEvents();

		if (outboundPacketLoss != null) {
			// Drop packets the client sends through the publisher PC. pion's ICE-TCP port
			// is impaired alike to avoid TCP fallbacks from the client side. mediasoup's
			// are
			// ports of the RTC range, one per transport, so they are cut altogether
			NetworkConditioner.applyLossToOutboundPackets(getNetemContainerName(punchbagUser),
					publisherPortInSfu + "," + NetworkConditioner.SFU_ICE_TCP_PORT, outboundPacketLoss, 10000);
			NetworkConditioner.blockOutboundPackets(getNetemContainerName(punchbagUser),
					NetworkConditioner.Protocol.TCP, NetworkConditioner.SFU_RTC_PORT_RANGE);
		}
		if (inboundPacketLoss != null) {
			// Drop packets the client receives through the subscriber PC (or publisher PC
			// if single-PC mode)
			NetworkConditioner.applyLossToInboundPackets(getNetemContainerName(punchbagUser),
					NetworkConditioner.Protocol.UDP,
					subscriberPortInSfue != null ? subscriberPortInSfue : publisherPortInSfu, inboundPacketLoss, 10000);
		}

		return new ImmutablePair<>(punchbagUser, regularUser);
	}

	private void setParticipantAndRoomName(OpenViduTestappUser user, String participantName, String roomName) {
		WebElement participantNameInput = user.getDriver().findElement(By.id("participant-name-input-0"));
		participantNameInput.clear();
		participantNameInput.sendKeys(participantName);
		WebElement roomNameInput = user.getDriver().findElement(By.id("room-name-input-0"));
		roomNameInput.clear();
		roomNameInput.sendKeys(roomName);
	}

	@Test
	@DisplayName("ConnectionQuality POOR publisher test")
	void connectionQualityPoorPublisherTest() throws Exception {

		log.info("ConnectionQuality POOR publisher test");

		Pair<OpenViduTestappUser, OpenViduTestappUser> users = connectionQualityTest(true, false, 75, null);
		OpenViduTestappUser punchbagUser = users.getLeft();
		OpenViduTestappUser regularUser = users.getRight();

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);

		// Quality must degrade BELOW EXCELLENT (to GOOD or POOR)
		runInParallel(
				() -> waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser",
						q -> q.contains("good") || q.contains("poor"), 45,
						"Expected connection quality to degrade to GOOD or POOR"),
				() -> waitUntilConnectionQuality(regularUser, 0, "PunchbagUser",
						q -> q.contains("good") || q.contains("poor"), 45,
						"Expected connection quality to degrade to GOOD or POOR"));

		// Remove the impairment; quality must recover OUT of POOR (to GOOD or better)
		NetworkConditioner.clear();

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 2);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 2);

		waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser", q -> q.contains("good") || q.contains("excellent"),
				45, "Expected connection quality to RECOVER (to GOOD or better) after clearing impairment");
		waitUntilConnectionQuality(regularUser, 0, "PunchbagUser", q -> q.contains("good") || q.contains("excellent"),
				45, "Expected connection quality to RECOVER (to GOOD or better) after clearing impairment");

		gracefullyLeaveParticipants(punchbagUser, 1);
	}

	@Test
	@DisplayName("ConnectionQuality GOOD publisher test")
	void connectionQualityGoodPublisherTest() throws Exception {

		log.info("ConnectionQuality GOOD publisher test");

		Pair<OpenViduTestappUser, OpenViduTestappUser> users = connectionQualityTest(true, false, 15, null);
		OpenViduTestappUser punchbagUser = users.getLeft();
		OpenViduTestappUser regularUser = users.getRight();

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);

		// Quality must SETTLE at GOOD
		runInParallel(
				() -> assertConnectionQualitySettlesAt(punchbagUser, 0, "PunchbagUser",
						ConnectionQuality.GOOD, 45, "Expected connection quality to settle at GOOD"),
				() -> assertConnectionQualitySettlesAt(regularUser, 0, "PunchbagUser",
						ConnectionQuality.GOOD, 45, "Expected connection quality to settle at GOOD"));

		// Remove the impairment; quality must recover toward EXCELLENT
		NetworkConditioner.clear();

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 2);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 2);

		waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser", q -> q.contains("excellent"), 45,
				"Expected connection quality to RECOVER to EXCELLENT after clearing impairment");
		waitUntilConnectionQuality(regularUser, 0, "PunchbagUser", q -> q.contains("excellent"), 45,
				"Expected connection quality to RECOVER to EXCELLENT after clearing impairment");

		gracefullyLeaveParticipants(punchbagUser, 1);
	}

	@Test
	@DisplayName("ConnectionQuality LOST publisher test")
	void connectionQualityLostPublisherTest() throws Exception {

		log.info("ConnectionQuality LOST publisher test");

		Pair<OpenViduTestappUser, OpenViduTestappUser> users = connectionQualityTest(true, false, null, null);
		OpenViduTestappUser punchbagUser = users.getLeft();
		OpenViduTestappUser regularUser = users.getRight();

		NetworkConditioner.blackoutOutbound(getNetemContainerName(punchbagUser),
				NetworkConditioner.SFU_RTC_PORT_RANGE, 120);

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);

		waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser", q -> q.contains("lost"), 45,
				"Expected connection quality to reach LOST");
		waitUntilConnectionQuality(regularUser, 0, "PunchbagUser", q -> q.contains("lost"), 45,
				"Expected connection quality to reach LOST");

		// Remove the impairment; quality must recover toward EXCELLENT
		NetworkConditioner.clear();

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 2);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 2);

		waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser", q -> q.contains("excellent"), 45,
				"Expected connection quality to RECOVER to EXCELLENT after clearing impairment");
		waitUntilConnectionQuality(regularUser, 0, "PunchbagUser", q -> q.contains("excellent"), 45,
				"Expected connection quality to RECOVER to EXCELLENT after clearing impairment");

		gracefullyLeaveParticipants(punchbagUser, 1);
	}

	@Test
	@DisplayName("ConnectionQuality LOST publisher does not make its subscriber LOST")
	void connectionQualityLostPublisherSubscriberNotLostTest() throws Exception {

		log.info("ConnectionQuality LOST publisher does not make its subscriber LOST");

		// Single-layer camera: both published tracks keep a frozen score in mediasoup
		lostPublisherDoesNotMakeSubscriberLost(false);
	}

	@Test
	@DisplayName("ConnectionQuality LOST publisher with video optimizations enabled does not make its subscriber LOST")
	void connectionQualityLostPublisherWithVideoOptimizationsSubscriberNotLostTest() throws Exception {

		log.info("ConnectionQuality LOST publisher with video optimizations enabled does not make its subscriber LOST");

		lostPublisherDoesNotMakeSubscriberLost(true);
	}

	private void lostPublisherDoesNotMakeSubscriberLost(boolean videoOptimizations) throws Exception {

		// PunchbagUser publishes audio and video, RegularUser only subscribes to them
		Pair<OpenViduTestappUser, OpenViduTestappUser> users = connectionQualityTest(true, false, null, null,
				videoOptimizations);
		OpenViduTestappUser punchbagUser = users.getLeft();
		OpenViduTestappUser regularUser = users.getRight();

		// Cut the publisher's media uplink at once while its quality is EXCELLENT,
		// keeping its signaling up: a sudden network outage on the publisher's side
		NetworkConditioner.blackoutOutbound(getNetemContainerName(punchbagUser),
				NetworkConditioner.SFU_RTC_PORT_RANGE, 120);
		try {
			waitUntilConnectionQuality(regularUser, 0, "PunchbagUser", q -> q.contains("lost"), 45,
					"Expected the publisher's connection quality to reach LOST");
			// Leave three more server quality ticks (every 5 s) to be reported. With a
			// single-layer camera the publisher goes LOST when its media is found stale,
			// in the same tick as a subscriber wrongly would. A silent simulcast camera is
			// LOST two ticks before that, when mediasoup zeroes its score
			Thread.sleep(15000);

			// RegularUser's own network is not impaired, so the publisher's outage must
			// not be reported as LOST for RegularUser itself. Its instance lists its own
			// ParticipantEvents ("lost") and the RoomEvents of every participant
			// ("<identity> (lost)"), PunchbagUser's included: only RegularUser's count
			List<String> qualities = new ArrayList<>();
			for (WebElement el : getConnectionQualityEventContents(regularUser, 0, "RegularUser")) {
				String text = el.getAttribute("textContent");
				if (text != null) {
					qualities.add(text.toLowerCase().trim());
				}
			}
			Assertions.assertFalse(qualities.stream().anyMatch(q -> q.equals("lost") || q.equals("regularuser (lost)")),
					"RegularUser only subscribes to the LOST publisher and its own network is not impaired, "
							+ "so its own connection quality must never be LOST. Observed: " + qualities);
		} finally {
			NetworkConditioner.clear();
		}

		gracefullyLeaveParticipants(punchbagUser, 1);
	}

	@Test
	@DisplayName("ConnectionQuality short publisher outage keeps its session")
	void connectionQualityShortPublisherOutageKeepsSessionTest() throws Exception {

		log.info("ConnectionQuality short publisher outage keeps its session");

		final int RECONNECTION_TIMEOUT_SECONDS = 45;

		// PunchbagUser publishes with video optimizations and RegularUser only
		// subscribes to it
		Pair<OpenViduTestappUser, OpenViduTestappUser> users = connectionQualityTest(true, false, null, null, true);
		OpenViduTestappUser punchbagUser = users.getLeft();
		OpenViduTestappUser regularUser = users.getRight();

		// Cut the publisher's media uplink, keeping its signaling up: a network outage
		// on the publisher's side that outlasts the ICE timeouts, so livekit-client
		// resumes the session (a new signaling connection and an ICE restart). Its
		// quality may well go LOST, but its session must go on (resumed, not left and
		// joined again). The outage ends as soon as the publisher starts to reconnect:
		// - The ICE restart of the resume must find the network back. LiveKit may limit
		// it to TCP and give it 5 s to connect (its fallback for an ICE connection that
		// fails in its first 90 s), and a restart that began while the network was
		// still cut ended in a full reconnection that only the test's timing caused.
		// - The resume cancels the full reconnection that livekit-client (>= 2.22)
		// makes 10 s after its own quality is LOST. An outage lifted before ICE fails
		// leaves that countdown racing the server's report of the recovery instead
		CompletableFuture<String> reconnection = new CompletableFuture<>();
		final List<String> reconnectionEvents = List.of("signalReconnecting", "reconnecting");
		for (String event : reconnectionEvents) {
			punchbagUser.getEventManager().on(0, event, "RoomEvent", e -> reconnection.complete(event));
		}
		final long outageStart = System.currentTimeMillis();
		NetworkConditioner.blackoutOutbound(getNetemContainerName(punchbagUser),
				NetworkConditioner.SFU_RTC_PORT_RANGE, RECONNECTION_TIMEOUT_SECONDS);
		final String firstReconnectionEvent;
		final long reconnectionMs;
		try {
			firstReconnectionEvent = reconnection.get(RECONNECTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
			reconnectionMs = System.currentTimeMillis() - outageStart;
		} catch (TimeoutException e) {
			Assertions.fail("PunchbagUser did not start to reconnect within " + RECONNECTION_TIMEOUT_SECONDS
					+ " s of losing its network");
			return;
		} finally {
			NetworkConditioner.clear();
			for (String event : reconnectionEvents) {
				punchbagUser.getEventManager().off(0, event, "RoomEvent");
			}
		}
		final long outageMs = System.currentTimeMillis() - outageStart;
		log.info("PunchbagUser started to reconnect ({}) {} ms into its outage, which ended {} ms after it began",
				firstReconnectionEvent, reconnectionMs, outageMs);

		waitUntilConnectionQuality(regularUser, 0, "PunchbagUser", q -> q.contains("good") || q.contains("excellent"),
				45, "Expected the publisher's connection quality to RECOVER after the outage");
		// Leave time for a late full reconnection: livekit-client makes it 10 s after
		// its own quality is LOST
		Thread.sleep(15000);

		int participantDisconnected = regularUser.getEventManager().getNumEvents("participantDisconnected-RoomEvent")
				.get();
		Assertions.assertEquals(0, participantDisconnected,
				"PunchbagUser left and joined again after a " + outageMs + " ms outage instead of keeping its "
						+ "session (localTrackPublished: "
						+ punchbagUser.getEventManager().getNumEvents("localTrackPublished-RoomEvent").get()
						+ ", signalReconnecting: "
						+ punchbagUser.getEventManager().getNumEvents("signalReconnecting-RoomEvent").get()
						+ ", reconnecting: "
						+ punchbagUser.getEventManager().getNumEvents("reconnecting-RoomEvent").get()
						+ ", reconnected: "
						+ punchbagUser.getEventManager().getNumEvents("reconnected-RoomEvent").get() + ")");

		gracefullyLeaveParticipants(punchbagUser, 1);
	}

	@Test
	@DisplayName("ConnectionQuality POOR subscriber test")
	void connectionQualityPoorSubscriberTest() throws Exception {
		log.info("ConnectionQuality POOR subscriber test");

		Pair<OpenViduTestappUser, OpenViduTestappUser> users = connectionQualityTest(false, true, null, 50);
		OpenViduTestappUser punchbagUser = users.getLeft();
		OpenViduTestappUser regularUser = users.getRight();

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);
		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "ParticipantEvent", 1);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "ParticipantEvent", 1);

		// Quality must SETTLE at POOR
		runInParallel(
				() -> assertConnectionQualitySettlesAt(punchbagUser, 0, "PunchbagUser",
						ConnectionQuality.POOR, 45, "Expected connection quality to settle at POOR"),
				() -> assertConnectionQualitySettlesAt(regularUser, 0, "PunchbagUser",
						ConnectionQuality.POOR, 45, "Expected connection quality to settle at POOR"));

		// Remove the impairment; quality must recover OUT of POOR (to GOOD or better)
		NetworkConditioner.clear();

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 3);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 3);
		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "ParticipantEvent", 3);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "ParticipantEvent", 3);

		waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser", q -> q.contains("good") || q.contains("excellent"),
				45, "Expected connection quality to RECOVER (to GOOD or better) after clearing impairment");
		waitUntilConnectionQuality(regularUser, 0, "PunchbagUser", q -> q.contains("good") || q.contains("excellent"),
				45, "Expected connection quality to RECOVER (to GOOD or better) after clearing impairment");

		gracefullyLeaveParticipants(punchbagUser, 1);
	}

	@Test
	@DisplayName("ConnectionQuality GOOD subscriber test")
	void connectionQualityGoodSubscriberTest() throws Exception {
		log.info("ConnectionQuality GOOD subscriber test");

		// Moderate inbound loss (22%) that degrades the subscriber below EXCELLENT
		Pair<OpenViduTestappUser, OpenViduTestappUser> users = connectionQualityTest(false, true, null, 22);
		OpenViduTestappUser punchbagUser = users.getLeft();
		OpenViduTestappUser regularUser = users.getRight();

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 1);
		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "ParticipantEvent", 1);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "ParticipantEvent", 1);

		// Quality must degrade to GOOD or POOR (engine-divergent level -- see above)
		runInParallel(
				() -> waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser",
						q -> q.contains("good") || q.contains("poor"), 45,
						"Expected connection quality to degrade to GOOD or POOR"),
				() -> waitUntilConnectionQuality(regularUser, 0, "PunchbagUser",
						q -> q.contains("good") || q.contains("poor"), 45,
						"Expected connection quality to degrade to GOOD or POOR"));

		// Remove the impairment; quality must recover toward EXCELLENT
		NetworkConditioner.clear();

		punchbagUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 2);
		regularUser.getEventManager().waitUntilEventReaches(0, "connectionQualityChanged", "RoomEvent", 2);

		waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser", q -> q.contains("excellent"), 45,
				"Expected connection quality to RECOVER to EXCELLENT after clearing impairment");
		waitUntilConnectionQuality(regularUser, 0, "PunchbagUser", q -> q.contains("excellent"), 45,
				"Expected connection quality to RECOVER to EXCELLENT after clearing impairment");

		gracefullyLeaveParticipants(punchbagUser, 1);
	}

	@Test
	@DisplayName("ConnectionQuality ramp up test")
	void connectionQualityRampUpTest() throws Exception {
		log.info("ConnectionQuality ramp up test");

		Pair<OpenViduTestappUser, OpenViduTestappUser> users = connectionQualityTest(true, false, 0, null);
		OpenViduTestappUser punchbagUser = users.getLeft();
		OpenViduTestappUser regularUser = users.getRight();

		// Quality must SETTLE at EXCELLENT
		runInParallel(
				() -> assertConnectionQualitySettlesAt(punchbagUser, 0, "PunchbagUser",
						ConnectionQuality.EXCELLENT, 45, "Expected connection quality to settle at EXCELLENT"),
				() -> assertConnectionQualitySettlesAt(regularUser, 0, "PunchbagUser",
						ConnectionQuality.EXCELLENT, 45, "Expected connection quality to settle at EXCELLENT"));

		String container = getNetemContainerName(punchbagUser);
		// Steps of 10% where the transitions to GOOD and POOR are expected, and one of
		// severe loss. Every step counts against the 5 minutes that the Room lasts in
		// the evaluation mode of the server: its hold, and the container that changes
		// the loss, which has taken up to 16 seconds on a machine with a busy disk
		final int[] LOSS_STEPS_PCT = { 10, 20, 30, 40, 50, 75 };
		final int HOLD_SECONDS = 16;

		// Ramp the PUBLISHER's uplink loss and record, at each step, the WORST
		// quality seen during the whole hold, for both the impaired publisher
		// (PunchbagUser) and the untouched subscriber's OWN quality (RegularUser).
		// The transitions of the publisher are read from the step in which it reports
		// each quality for the first time: it may report GOOD and then POOR within
		// one step, whose worst quality then says nothing of the GOOD.
		Map<Integer, ConnectionQuality> publisherQuality = new LinkedHashMap<>();
		Map<Integer, ConnectionQuality> subscriberQuality = new LinkedHashMap<>();
		Map<ConnectionQuality, Integer> publisherFirstReported = new LinkedHashMap<>();
		try {
			for (int pct : LOSS_STEPS_PCT) {
				log.info("Packet loss to " + pct + "%");
				NetworkConditioner.updateOutboundLossPercent(container, pct);
				holdAndRecordWorstQuality(punchbagUser, regularUser, HOLD_SECONDS * 1000L, pct, publisherQuality,
						subscriberQuality, publisherFirstReported);
			}

			// Final step: a TOTAL blackout (100% loss) across the WHOLE SFU media port
			// range (7900-7999)
			final int BLACKOUT_PCT = 100;
			NetworkConditioner.blackoutOutbound(container, NetworkConditioner.SFU_RTC_PORT_RANGE, 120);
			ConnectionQuality pubBlackout = latestConnectionQuality(punchbagUser, 0, "PunchbagUser");
			noteFirstReported(publisherFirstReported, pubBlackout, BLACKOUT_PCT);
			long lostDeadline = System.currentTimeMillis() + 45000L;
			while (pubBlackout != ConnectionQuality.LOST && System.currentTimeMillis() < lostDeadline) {
				Thread.sleep(1000L);
				pubBlackout = latestConnectionQuality(punchbagUser, 0, "PunchbagUser");
				noteFirstReported(publisherFirstReported, pubBlackout, BLACKOUT_PCT);
			}
			publisherQuality.put(BLACKOUT_PCT, pubBlackout);
			subscriberQuality.put(BLACKOUT_PCT, latestConnectionQuality(regularUser, 0, "RegularUser"));

			final String table = buildRampResultTable(publisherQuality, subscriberQuality, publisherFirstReported);
			log.info(table);

			int firstGood = firstLossReaching(publisherFirstReported, ConnectionQuality.GOOD);
			int firstPoor = firstLossReaching(publisherFirstReported, ConnectionQuality.POOR);
			int firstLost = firstLossReaching(publisherFirstReported, ConnectionQuality.LOST);
			Assertions.assertTrue(firstGood >= 10 && firstGood <= 20,
					"EXCELLENT->GOOD transition expected between 10% and 20% loss, but first GOOD was at " + firstGood
							+ "%" + table);
			Assertions.assertTrue(firstPoor >= 20 && firstPoor <= 50,
					"GOOD->POOR transition expected between 20% and 50% loss, but first POOR was at " + firstPoor
							+ "%" + table);
			Assertions.assertTrue(
					firstReportedBefore(publisherFirstReported, ConnectionQuality.GOOD, ConnectionQuality.POOR),
					"POOR must appear after GOOD (firstGood=" + firstGood + "%, firstPoor=" + firstPoor + "%)" + table);
			Assertions.assertTrue(firstLost >= 50,
					"POOR->LOST transition expected ONLY at severe loss (>=50%), but first LOST was at " + firstLost
							+ "%" + table);
			Assertions.assertTrue(
					firstReportedBefore(publisherFirstReported, ConnectionQuality.POOR, ConnectionQuality.LOST),
					"LOST must appear after POOR (firstPoor=" + firstPoor + "%, firstLost=" + firstLost + "%)" + table);

			// Subscriber's own network is always EXCELLENT
			for (Entry<Integer, ConnectionQuality> e : subscriberQuality.entrySet()) {
				ConnectionQuality sq = e.getValue();
				Assertions.assertFalse(
						sq == ConnectionQuality.GOOD || sq == ConnectionQuality.POOR || sq == ConnectionQuality.LOST,
						"RegularUser (subscriber) network is NOT impaired, so its own connection quality must stay "
								+ "EXCELLENT, but was " + sq + " at " + e.getKey() + "% publisher loss" + table);
			}
		} finally {
			NetworkConditioner.clear();
		}

		waitUntilConnectionQuality(punchbagUser, 0, "PunchbagUser",
				q -> q.contains("good") || q.contains("excellent"), 80,
				"Expected connection quality to RECOVER (to GOOD or better) after clearing impairment");
		waitUntilConnectionQuality(regularUser, 0, "PunchbagUser",
				q -> q.contains("good") || q.contains("excellent"), 80,
				"Expected connection quality to RECOVER (to GOOD or better) after clearing impairment");

		gracefullyLeaveParticipants(punchbagUser, 1);
	}

	/**
	 * Every way a client can reach the SFU of openvidu-local-deployment: a host
	 * candidate of the SFU over UDP ({@code rtc.port_range_*}) or over TCP
	 * ({@code rtc.tcp_port} with pion, a port of the RTC range per transport with
	 * mediasoup), or a relay candidate of the client allocated from the SFU's
	 * embedded TURN server over UDP ({@code turn.udp_port}, the only TURN listener
	 * it has). Each one knows the inbound packets to drop so that it is the only
	 * way left.
	 *
	 * The type of the client's selected local candidate is not enough to tell the
	 * paths apart: it is peer-reflexive on all of them whenever there is a NAT
	 * between the client and the SFU, like here, where both run in Docker bridge
	 * networks and the SFU gets the client's packets, directly or from the TURN
	 * relay, from the docker0 gateway through the published ports. A relayed
	 * candidate still carries the {@code relayProtocol} and {@code url} of the
	 * relay candidate it is based on.
	 */
	enum IceCandidateType {

		HOST_UDP(false, "udp"), HOST_TCP(false, "tcp"), RELAY_UDP(true, "udp");

		// The ICE-TCP ports of both engines
		static final String SFU_TCP_PORTS = NetworkConditioner.SFU_ICE_TCP_PORT + ","
				+ NetworkConditioner.SFU_RTC_PORT_RANGE;

		// Of the local candidate the client must end up connected through
		final boolean relay;
		final String protocol;

		IceCandidateType(boolean relay, String protocol) {
			this.relay = relay;
			this.protocol = protocol;
		}

		/**
		 * Drop every answer of the SFU on the other paths, so that the connectivity
		 * checks of their candidate pairs fail. The Pumba duration outlasts the test:
		 * {@link NetworkConditioner#clear()} removes the drops at its end.
		 */
		void blockTheOtherPaths(String container) {
			final int durationSec = 600;
			switch (this) {
				case HOST_UDP -> {
					NetworkConditioner.blockInboundPackets(container, NetworkConditioner.Protocol.TCP, SFU_TCP_PORTS,
							durationSec);
					NetworkConditioner.blockInboundPackets(container, NetworkConditioner.Protocol.UDP,
							NetworkConditioner.SFU_TURN_UDP_PORT, durationSec);
				}
				case HOST_TCP -> NetworkConditioner.blockInboundPackets(container, NetworkConditioner.Protocol.UDP,
						NetworkConditioner.SFU_RTC_PORT_RANGE + "," + NetworkConditioner.SFU_TURN_UDP_PORT,
						durationSec);
				case RELAY_UDP -> {
					NetworkConditioner.blockInboundPackets(container, NetworkConditioner.Protocol.UDP,
							NetworkConditioner.SFU_RTC_PORT_RANGE, durationSec);
					NetworkConditioner.blockInboundPackets(container, NetworkConditioner.Protocol.TCP, SFU_TCP_PORTS,
							durationSec);
				}
			}
		}
	}

	@ParameterizedTest(name = "ICE candidate type {0}")
	@EnumSource(IceCandidateType.class)
	void iceCandidateTypeTest(IceCandidateType iceCandidateType) throws Exception {

		log.info("ICE candidate type {}", iceCandidateType);

		// mediasoup transports listen for ICE-TCP on the RTC port range, which the
		// deployment only publishes over UDP
		final boolean publishTcpPortRange = iceCandidateType.protocol.equals("tcp");
		if (publishTcpPortRange) {
			setSfuTcpPortRangePublished(true);
		}
		try {
			final String secureLivekitUrl = prepareNetemBrowsers();
			// A room of its own, like connectionQualityTest: a failed ICE connection makes
			// LiveKit prefer TCP for the same room name and identity for a while
			final String roomName = "IceCandidateType" + System.currentTimeMillis();

			OpenViduTestappUser punchbagUser = setupNetemBrowserUser(secureLivekitUrl);
			try {
				// Before connecting: ICE checks all candidate pairs at once and keeps the
				// first one that works
				iceCandidateType.blockTheOtherPaths(getNetemContainerName(punchbagUser));

				// PunchbagUser publishes audio and video and subscribes to RegularUser's, so
				// that media goes both ways through the forced candidate
				this.addPublisher(punchbagUser, true, false, false, false, true, true, null, null, null);
				setParticipantAndRoomName(punchbagUser, "PunchbagUser", roomName);
				punchbagUser.getDriver().findElement(By.cssSelector(".connect-btn")).sendKeys(Keys.ENTER);
				try {
					punchbagUser.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
				} catch (Exception e) {
					Assertions.fail("PunchbagUser could not connect with only its " + iceCandidateType
							+ " candidates able to reach the SFU", e);
				}
				punchbagUser.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);

				OpenViduTestappUser regularUser = setupNetemBrowserUser(secureLivekitUrl);
				this.addPublisher(regularUser, true, false, false, false, true, true, null, null, null);
				setParticipantAndRoomName(regularUser, "RegularUser", roomName);
				regularUser.getDriver().findElement(By.cssSelector(".connect-btn")).sendKeys(Keys.ENTER);
				regularUser.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
				punchbagUser.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);
				regularUser.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);

				// Media plays both ways...
				waitUntilSubscriberFramesDecodedIncrease(punchbagUser,
						punchbagUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote")));
				waitUntilSubscriberFramesDecodedIncrease(regularUser,
						regularUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote")));
				Assertions.assertTrue(assertAllElementsHaveTracks(punchbagUser, "audio.remote", true, false),
						"PunchbagUser's HTMLAudioElements were expected to have only one audio track");
				// ...with nothing lost on the way
				assertConnectionQualityStaysExcellent(punchbagUser, regularUser, iceCandidateType);

				// ...and through the forced candidate
				assertConnectedThroughIceCandidateType(readPcTransportsInfoJson(punchbagUser, 0), iceCandidateType);
				Assertions.assertEquals(0,
						punchbagUser.getEventManager().getNumEvents("reconnecting-RoomEvent").get(),
						"PunchbagUser was expected to connect through " + iceCandidateType + " at the first attempt");

				// With no participants left, recreating openvidu stops it gracefully
				gracefullyLeaveParticipants(regularUser, 1);
			} finally {
				NetworkConditioner.clear();
			}

			gracefullyLeaveParticipants(punchbagUser, 1);
		} finally {
			if (publishTcpPortRange) {
				setSfuTcpPortRangePublished(false);
			}
		}
	}

	/**
	 * Switch the ICE candidates of a connected participant mid-call, the way
	 * LiveKit itself does after an ICE failure: livekit-client's
	 * room.simulateScenario("force-tcp" / "force-tls") makes LiveKit store an ICE
	 * preference for the participant, and then makes the client reconnect from
	 * scratch (new PeerConnections) with it. "force-tcp" drops every non-TCP
	 * candidate of the SFU, and "force-tls" forces a relay over TURN/TLS. LiveKit
	 * stores a forced preference only for a transport the node offers
	 * (livekit/livekit#5270, LiveKit v1.14.0). The local deployment has no
	 * TURN/TLS, so after "force-tls" the participant rejoins with the TCP
	 * preference that "force-tcp" stored.
	 */
	@Test
	@DisplayName("ICE candidate type switch")
	void iceCandidateTypeSwitchTest() throws Exception {

		log.info("ICE candidate type switch");

		// mediasoup transports listen for ICE-TCP on the RTC port range, which the
		// deployment only publishes over UDP
		setSfuTcpPortRangePublished(true);
		try {
			final String secureLivekitUrl = prepareNetemBrowsers();
			// A room of its own: LiveKit keeps the forced ICE preference of a room name
			// and identity for a while
			final String roomName = "IceCandidateTypeSwitch" + System.currentTimeMillis();

			// Both users publish audio and video and subscribe to each other's
			OpenViduTestappUser punchbagUser = setupNetemBrowserUser(secureLivekitUrl);
			this.addPublisher(punchbagUser, true, false, false, false, true, true, null, null, null);
			setParticipantAndRoomName(punchbagUser, "PunchbagUser", roomName);
			punchbagUser.getDriver().findElement(By.cssSelector(".connect-btn")).sendKeys(Keys.ENTER);
			punchbagUser.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
			punchbagUser.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);

			OpenViduTestappUser regularUser = setupNetemBrowserUser(secureLivekitUrl);
			this.addPublisher(regularUser, true, false, false, false, true, true, null, null, null);
			setParticipantAndRoomName(regularUser, "RegularUser", roomName);
			regularUser.getDriver().findElement(By.cssSelector(".connect-btn")).sendKeys(Keys.ENTER);
			regularUser.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);

			// UDP first: the candidates ICE prefers
			assertMediaThroughIceCandidateType(punchbagUser, regularUser, IceCandidateType.HOST_UDP, 1);

			simulateIceCandidateProtocolSwitch(punchbagUser, "force-tcp", 1);
			assertMediaThroughIceCandidateType(punchbagUser, regularUser, IceCandidateType.HOST_TCP, 2);

			// No TURN/TLS in the deployment: the participant stays on ICE-TCP
			simulateIceCandidateProtocolSwitch(punchbagUser, "force-tls", 2);
			assertMediaThroughIceCandidateType(punchbagUser, regularUser, IceCandidateType.HOST_TCP, 3);

			// With no participants left, recreating openvidu stops it gracefully
			gracefullyLeaveParticipants(punchbagUser, 1);
			gracefullyLeaveParticipants(regularUser, 1);
		} finally {
			setSfuTcpPortRangePublished(false);
		}
	}

	@Test
	@DisplayName("ICE restart Chrome")
	void iceRestartChromeTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		log.info("ICE restart Chrome");
		iceRestartAux(user);
	}

	@Test
	@DisplayName("ICE restart Firefox")
	void iceRestartFirefoxTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");
		log.info("ICE restart Firefox");
		iceRestartAux(user);
	}

	private void iceRestartAux(OpenViduTestappUser user) throws Exception {
		// Two participants that publish and subscribe to each other
		user.getDriver().findElement(By.id("auto-join-checkbox")).click();
		user.getDriver().findElement(By.id("one2one-btn")).click();
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 4);
		WebElement remoteVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		waitUntilSubscriberFramesDecodedIncrease(user, remoteVideo);

		// The ICE credentials of the SFU in TestParticipant0's publisher PeerConnection
		final JavascriptExecutor js = (JavascriptExecutor) user.getDriver();
		final String publisher = "window['room_0'].localParticipant.engine.pcManager.publisher";
		final String getSfuUfrag = "return " + publisher
				+ "._pc.remoteDescription.sdp.match(/a=ice-ufrag:(\\S+)/)[1];";
		final String sfuUfrag = (String) js.executeScript(getSfuUfrag);

		// The ICE restart livekit-client does to resume a session
		js.executeScript("window['room_0'].localParticipant.engine.pcManager.triggerIceRestart();");

		// The SFU answers with new ICE credentials, the PeerConnection connects with
		// them and TestParticipant1 keeps receiving TestParticipant0's media
		user.getWaiter().until(d -> !sfuUfrag.equals(js.executeScript(getSfuUfrag)));
		user.getWaiter()
				.until(d -> "connected".equals(js.executeScript("return " + publisher + ".getConnectionState();")));
		waitUntilSubscriberFramesDecodedIncrease(user, remoteVideo);
		Assertions.assertEquals(0, user.getEventManager().getNumEvents("reconnecting-RoomEvent").get(),
				"An ICE restart must not make livekit-client reconnect");
		Assertions.assertEquals(0, user.getEventManager().getNumEvents("participantDisconnected-RoomEvent").get(),
				"An ICE restart must not make any participant leave");

		gracefullyLeaveParticipants(user, 2);
	}

	/**
	 * Run room.simulateScenario(scenario) in the user's livekit-client and wait
	 * for the reconnection it triggers, the given one since the user connected.
	 */
	private void simulateIceCandidateProtocolSwitch(OpenViduTestappUser user, String scenario, int reconnection)
			throws Exception {
		log.info("Simulating scenario {} in livekit-client", scenario);
		((JavascriptExecutor) user.getDriver()).executeScript("window['room_0'].simulateScenario(arguments[0]);",
				scenario);
		user.getEventManager().waitUntilEventReaches("reconnected", "RoomEvent", reconnection);
	}

	/**
	 * Check that the media of PunchbagUser, a participant that has just
	 * connected or reconnected for the given time, goes both ways through
	 * {@code iceCandidateType} with nothing lost on the way.
	 */
	private void assertMediaThroughIceCandidateType(OpenViduTestappUser punchbagUser, OpenViduTestappUser regularUser,
			IceCandidateType iceCandidateType, int connection) throws Exception {
		// Every connection subscribes both users again to the other's audio and video.
		// RegularUser never reconnects, so its trackSubscribed RoomEvents add up; those
		// of PunchbagUser can go missing after a reconnection (see
		// waitUntilSubscribedToAudioAndVideo), so both users' subscriptions are also
		// read from livekit-client's own state
		regularUser.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2 * connection);
		waitUntilSubscribedToAudioAndVideo(punchbagUser, "RegularUser");
		waitUntilSubscribedToAudioAndVideo(regularUser, "PunchbagUser");

		// The PeerConnections of a reconnection are new: give them time to connect
		final long deadline = System.currentTimeMillis() + 30000;
		while (true) {
			try {
				assertConnectedThroughIceCandidateType(readPcTransportsInfoJson(punchbagUser, 0), iceCandidateType);
				break;
			} catch (AssertionFailedError e) {
				if (System.currentTimeMillis() > deadline) {
					throw e;
				}
				Thread.sleep(1000);
			}
		}

		for (OpenViduTestappUser user : List.of(punchbagUser, regularUser)) {
			user.getWaiter().until(
					ExpectedConditions.numberOfElementsToBe(By.cssSelector("#openvidu-instance-0 video.remote"), 1));
			waitUntilSubscriberFramesDecodedIncrease(user,
					user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote")));
		}
		assertConnectionQualityStaysExcellent(punchbagUser, regularUser, iceCandidateType);
	}

	/**
	 * Wait until the livekit-client of {@code user} is subscribed to the audio and
	 * the video of {@code remoteIdentity} through its current PeerConnections: the
	 * Room is connected, and both tracks are live and received over a connected
	 * DTLS transport, which the closed PeerConnections of a previous connection no
	 * longer have.
	 */
	private void waitUntilSubscribedToAudioAndVideo(OpenViduTestappUser user, String remoteIdentity) {
		// Empty when subscribed, what is missing otherwise
		final String script = "const room = window['room_0'];"
				+ "const who = room.localParticipant.identity + ' subscribing to ' + arguments[0] + ': ';"
				+ "if (room.state !== 'connected') return who + 'room ' + room.state;"
				+ "const participant = room.remoteParticipants.get(arguments[0]);"
				+ "if (!participant) return who + 'no such participant';"
				+ "const publications = Array.from(participant.trackPublications.values());"
				+ "const missing = ['audio', 'video'].filter(kind => !publications.some(pub => pub.kind === kind"
				+ "  && pub.isSubscribed && pub.track?.mediaStreamTrack.readyState === 'live'"
				+ "  && pub.track.receiver?.transport?.state === 'connected'));"
				+ "return missing.length ? who + 'no ' + missing.join(' or ')"
				+ "  + ' track received over a connected transport' : '';";
		final JavascriptExecutor js = (JavascriptExecutor) user.getDriver();
		try {
			user.getWaiter().until(d -> "".equals(js.executeScript(script, remoteIdentity)));
		} catch (org.openqa.selenium.TimeoutException e) {
			Assertions.fail(String.valueOf(js.executeScript(script, remoteIdentity)), e);
		}
	}

	/**
	 * Assert that the connection quality of PunchbagUser, the one the SFU reports
	 * to PunchbagUser itself and to RegularUser, is EXCELLENT and stays EXCELLENT
	 * for 15 seconds in a row: three of the SFU's reports, one every 5 seconds.
	 *
	 * <p>
	 * One report of GOOD does not fail the test: the 15 seconds start again with
	 * the next report, once. Measured with the mediasoup engine through RELAY_UDP,
	 * that is what one gap of 3 seconds in the packets that the SFU gets from
	 * PunchbagUser gives (CI has had one such report, between two of EXCELLENT),
	 * while a path that keeps losing packets gives more and fails: a gap of 6
	 * seconds in what PunchbagUser receives, or 12 seconds of it losing one packet
	 * in five, give two reports of GOOD in a row. Whenever the quality leaves
	 * EXCELLENT, the warning or the failure says what both browsers have sent,
	 * received and lost until then, to tell where the packets went missing.
	 */
	private void assertConnectionQualityStaysExcellent(OpenViduTestappUser punchbagUser,
			OpenViduTestappUser regularUser, IceCandidateType iceCandidateType) throws InterruptedException {
		final long firstUpdateTimeoutMillis = 20000;
		final long holdMillis = 15000;
		// One report of the SFU, with room for the two browsers getting it apart
		final long maxDipMillis = 8000;
		final JavascriptExecutor punchbagJs = (JavascriptExecutor) punchbagUser.getDriver();
		final JavascriptExecutor regularJs = (JavascriptExecutor) regularUser.getDriver();
		final String sid = (String) punchbagJs.executeScript("return window['room_0'].localParticipant.sid;");
		final String ownScript = "return window['room_0'].localParticipant.connectionQuality;";
		final String seenScript = "const participant = window['room_0'].remoteParticipants.get('PunchbagUser');"
				+ "return participant?.sid === arguments[0] ? participant.connectionQuality : 'unknown';";
		final Supplier<String> rtpStats = () -> "PunchbagUser: " + describeRtpStats(punchbagUser) + ". RegularUser: "
				+ describeRtpStats(regularUser);
		final long start = System.currentTimeMillis();
		long holdStart = -1;
		long dipStart = -1;
		boolean dipped = false;
		String rtpStatsAtFirstUpdate = null;
		while (true) {
			final String own = (String) punchbagJs.executeScript(ownScript);
			final String seen = (String) regularJs.executeScript(seenScript, sid);
			final long now = System.currentTimeMillis();
			final String levels = "own '" + own + "', seen by RegularUser '" + seen + "'";
			if (rtpStatsAtFirstUpdate == null) {
				// 'unknown' until the first update of the session reaches each browser
				if (!"unknown".equals(own) && !"unknown".equals(seen)) {
					holdStart = now;
					rtpStatsAtFirstUpdate = rtpStats.get();
					log.info("First connection quality reported for PunchbagUser through {}: {}", iceCandidateType,
							levels);
				} else if (now - start > firstUpdateTimeoutMillis) {
					Assertions.fail("No connection quality reported for PunchbagUser's session " + sid + " through "
							+ iceCandidateType + " (" + levels + ")");
				}
			}
			if (rtpStatsAtFirstUpdate != null) {
				final boolean excellent = "excellent".equals(own) && "excellent".equals(seen);
				final boolean goodAtLeast = List.of("excellent", "good").contains(own)
						&& List.of("excellent", "good").contains(seen);
				if (!excellent) {
					String failure = null;
					if (!goodAtLeast) {
						failure = "it fell below GOOD";
					} else if (dipStart < 0 && dipped) {
						failure = "it left EXCELLENT for the second time";
					} else if (dipStart >= 0 && now - dipStart > maxDipMillis) {
						failure = "it has been GOOD for " + (now - dipStart) / 1000
								+ " s, more than one report of the SFU";
					}
					if (failure != null || dipStart < 0) {
						final String measured = levels + ". What the browsers had measured at the first report: "
								+ rtpStatsAtFirstUpdate + ". And now: " + rtpStats.get();
						if (failure != null) {
							Assertions.fail("Expected PunchbagUser's connection quality to stay EXCELLENT through "
									+ iceCandidateType + ", but " + failure + ": " + measured);
						}
						log.warn("PunchbagUser's connection quality through {} left EXCELLENT {} s in. One report of "
								+ "GOOD is allowed: waiting for 15 s of EXCELLENT from the next one. It was {}",
								iceCandidateType, (now - holdStart) / 1000, measured);
						dipped = true;
						dipStart = now;
						holdStart = -1;
					}
				} else if (dipStart >= 0) {
					log.warn("PunchbagUser's connection quality through {} is EXCELLENT again {} s later",
							iceCandidateType, (now - dipStart) / 1000);
					dipStart = -1;
					holdStart = now;
				}
				if (holdStart >= 0 && now - holdStart >= holdMillis) {
					return;
				}
			}
			Thread.sleep(1000);
		}
	}

	/**
	 * What the browser of {@code user} has sent and received so far over the
	 * PeerConnections of its first testapp instance, and what the SFU told it
	 * about what it received, to tell why a connection quality fell.
	 */
	private String describeRtpStats(OpenViduTestappUser user) {
		final String script = """
				const done = arguments[arguments.length - 1];
				(async () => {
					const pcManager = window['room_0'].localParticipant.engine.pcManager;
					const ms = seconds => seconds === undefined ? '?' : Math.round(seconds * 1000);
					const out = [];
					for (const transport of [pcManager.publisher, pcManager.subscriber]) {
						if (!transport) {
							continue;
						}
						(await transport._pc.getStats()).forEach(s => {
							if (s.type === 'inbound-rtp') {
								out.push('received ' + s.kind + ': ' + s.packetsReceived + ' packets, ' + s.packetsLost
									+ ' lost' + (s.kind === 'video' ? ', ' + s.nackCount + ' NACKs sent' : '') + ', jitter '
									+ ms(s.jitter) + ' ms');
							} else if (s.type === 'outbound-rtp') {
								out.push('sent ' + s.kind + (s.rid ? ' ' + s.rid : '') + ': ' + s.packetsSent + ' packets'
									+ (s.kind === 'video' ? ', ' + s.retransmittedPacketsSent + ' retransmitted, ' + s.nackCount
										+ ' NACKs received' : ''));
							} else if (s.type === 'remote-inbound-rtp') {
								out.push('the SFU reported for the ' + s.kind + ' sent: ' + s.packetsLost + ' lost, jitter '
									+ ms(s.jitter) + ' ms, round trip ' + ms(s.roundTripTime) + ' ms');
							} else if (s.type === 'candidate-pair' && s.nominated) {
								out.push('candidate pair: round trip ' + ms(s.currentRoundTripTime) + ' ms');
							}
						});
					}
					return out.join('; ');
				})().then(done, e => done('no stats: ' + e));
				""";
		try {
			return String.valueOf(((JavascriptExecutor) user.getDriver()).executeAsyncScript(script));
		} catch (Exception e) {
			return "no stats: " + e.getMessage();
		}
	}

	/**
	 * Add/Remove the TCP port range from the "openvidu" container in the
	 * openvidu-local-deployment. It replicates the declared UDP port range.
	 */
	private void setSfuTcpPortRangePublished(boolean published) throws Exception {
		String[] labels = commandLine.executeCommand("docker inspect -f '"
				+ "{{index .Config.Labels \"com.docker.compose.project\"}}|"
				+ "{{index .Config.Labels \"com.docker.compose.project.working_dir\"}}|"
				+ "{{index .Config.Labels \"com.docker.compose.project.config_files\"}}' openvidu", 30).trim()
				.split("\\|");
		Assertions.assertEquals(3, labels.length, "The openvidu container was not started by Docker Compose");
		final String project = labels[0];
		final String workingDir = labels[1];
		final List<String> configFiles = List.of(labels[2].split(","));

		final String range = NetworkConditioner.SFU_RTC_PORT_RANGE;
		final String udpMapping = range + ":" + range + "/udp";
		final String tcpMapping = range + ":" + range + "/tcp";
		Path composeFile = null;
		for (String configFile : configFiles) {
			if (Files.readString(Path.of(configFile)).contains(udpMapping)) {
				composeFile = Path.of(configFile);
			}
		}
		Assertions.assertNotNull(composeFile, "No mapping " + udpMapping + " in " + configFiles);

		final String original = Files.readString(composeFile)
				.replaceAll("(?m)^[ \\t]*- " + java.util.regex.Pattern.quote(tcpMapping) + "\\R", "");
		String updated = original;
		if (published) {
			java.util.regex.Matcher udpLine = java.util.regex.Pattern
					.compile("(?m)^([ \\t]*- )" + java.util.regex.Pattern.quote(udpMapping) + "(\\R)")
					.matcher(original);
			Assertions.assertTrue(udpLine.find(), "No mapping " + udpMapping + " in " + composeFile);
			updated = new StringBuilder(original)
					.insert(udpLine.end(), udpLine.group(1) + tcpMapping + udpLine.group(2))
					.toString();
		}
		final List<String> oldNodes = new ArrayList<>();
		getServerNodes().forEach(node -> oldNodes.add(node.getAsJsonObject().get("id").getAsString()));
		log.info("{} port mapping {} in {} and recreating the openvidu service", published ? "Adding" : "Removing",
				tcpMapping, composeFile);
		Files.writeString(composeFile, updated);

		StringBuilder compose = new StringBuilder("docker compose -p ").append(project).append(" --project-directory ")
				.append(workingDir);
		configFiles.forEach(configFile -> compose.append(" -f ").append(configFile));
		// Compose only recreates the service if its configuration changed
		log.info("docker compose up result: {}",
				commandLine.executeCommand(compose + " up -d --no-deps openvidu 2>&1", 180));

		// An old node that was killed instead of shut down stays SERVING in Redis
		// until the new one detects it dead (~30 s), and rooms created meanwhile
		// can be allocated to it: wait until only the new node is left, serving
		final long deadline = System.currentTimeMillis() + 120000;
		JsonArray nodes = null;
		while (true) {
			try {
				nodes = getServerNodes();
				JsonObject node = nodes.size() == 1 ? nodes.get(0).getAsJsonObject() : null;
				// State 1 is SERVING (0, STARTING_UP, is absent in the JSON)
				if (node != null && !oldNodes.contains(node.get("id").getAsString()) && node.has("state")
						&& node.get("state").getAsInt() == 1) {
					log.info("openvidu recreated: node {} replaced {}", node.get("id").getAsString(), oldNodes);
					return;
				}
			} catch (IOException e) {
				// Not listening yet
			}
			if (System.currentTimeMillis() > deadline) {
				throw new IllegalStateException("openvidu did not come back after being recreated. Old nodes "
						+ oldNodes + ", current nodes " + nodes);
			}
			Thread.sleep(1000);
		}
	}

	/**
	 * Check in the peer-info JSON of {@link #readPcTransportsInfoJson} that every
	 * peer connection of the user is connected through a local candidate of
	 * {@code iceCandidateType}, paired with the SFU's host candidate of the same
	 * protocol.
	 */
	private void assertConnectedThroughIceCandidateType(String json, IceCandidateType iceCandidateType) {
		Assertions.assertNotNull(json, "Could not read the peer-info dialog");
		log.info("Peer-info of the user forced to {}: {}", iceCandidateType, json);
		JsonObject info = JsonParser.parseString(json).getAsJsonObject();
		JsonObject pcTransports = info.getAsJsonObject("PCTransports");
		JsonObject selectedLocalCandidates = info.getAsJsonObject("RTCIceCandidateStats");
		// Only the publisher PC exists in single peer connection mode
		for (String pc : pcTransports.keySet()) {
			final String context = " of the " + pc + " PC forced to " + iceCandidateType + ". Peer-info: " + json;
			JsonObject transport = pcTransports.getAsJsonObject(pc);
			Assertions.assertEquals("connected", transport.get("connectionState").getAsString(),
					"Wrong connectionState" + context);
			String iceConnectionState = transport.get("iceConnectionState").getAsString();
			Assertions.assertTrue(iceConnectionState.equals("connected") || iceConnectionState.equals("completed"),
					"Wrong iceConnectionState " + iceConnectionState + context);

			JsonArray selected = selectedLocalCandidates.getAsJsonArray(pc);
			Assertions.assertEquals(1, selected.size(), "Expected exactly one selected local candidate" + context);
			JsonObject local = selected.get(0).getAsJsonObject();
			final String candidateType = local.get("candidateType").getAsString();
			Assertions.assertTrue(
					iceCandidateType.relay ? List.of("relay", "prflx").contains(candidateType)
							: List.of("host", "srflx", "prflx").contains(candidateType),
					"Wrong type " + candidateType + " of the selected local candidate" + context);
			Assertions.assertEquals(iceCandidateType.protocol, local.get("protocol").getAsString(),
					"Wrong protocol of the selected local candidate" + context);
			if (iceCandidateType.relay) {
				Assertions.assertTrue(local.has("relayProtocol") && local.has("url"),
						"The selected local candidate is not relayed" + context);
				Assertions.assertEquals("udp", local.get("relayProtocol").getAsString(),
						"Wrong protocol towards the TURN server" + context);
				String url = local.get("url").getAsString();
				Assertions.assertTrue(
						url.startsWith("turn:") && url.contains(":" + NetworkConditioner.SFU_TURN_UDP_PORT + "?"),
						"The relay candidate was not allocated from the SFU's TURN server" + context);
			} else {
				Assertions.assertFalse(local.has("relayProtocol"), "The selected local candidate is relayed" + context);
			}

			// The remote end is always a host candidate of the SFU: the relay path goes
			// from the TURN server to its UDP one
			String connectedAddress = transport.get("connectedAddress").getAsString();
			String remotePort = connectedAddress.substring(connectedAddress.lastIndexOf(':') + 1);
			String sfuPorts = iceCandidateType.protocol.equals("tcp") ? IceCandidateType.SFU_TCP_PORTS
					: NetworkConditioner.SFU_RTC_PORT_RANGE;
			Assertions.assertTrue(List.of(NetworkConditioner.expandPorts(sfuPorts).split(",")).contains(remotePort),
					"Not connected to a " + iceCandidateType.protocol + " port of the SFU (" + sfuPorts + ")"
							+ context);
		}
	}

	@Test
	@DisplayName("Data Tracks publish, subscribe, send and receive")
	void dataTracksTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Data Tracks publish, subscribe, send and receive");

		// Two participants, no audio/video publishing
		for (int i = 0; i < 2; i++) {
			WebElement addUserBtn = user.getDriver().findElement(By.id("add-user-btn"));
			addUserBtn.click();
			user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + i + " .subscriber-checkbox")).click();
			user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + i + " .publisher-checkbox")).click();
		}
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("participantActive", "RoomEvent", 1);

		// Participant 0 publishes a data track
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .add-data-track-btn")).click();

		// Wait for localDataTrackPublished on participant 0 and dataTrackPublished on
		// participant 1
		user.getEventManager().waitUntilEventReaches(0, "localDataTrackPublished", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "dataTrackPublished", "RoomEvent", 1);

		// Verify event descriptions
		user.getDriver().findElements(By.cssSelector(".localDataTrackPublished-TestParticipant0 .event-content"))
				.forEach(el -> Assertions.assertTrue(el.getText().contains("data_track_1"),
						"Expected localDataTrackPublished to contain track name 'data_track_1'"));
		user.getDriver().findElements(By.cssSelector(".dataTrackPublished-TestParticipant1 .event-content"))
				.forEach(el -> Assertions.assertTrue(
						el.getText().contains("TestParticipant0") && el.getText().contains("data_track_1"),
						"Expected dataTrackPublished to contain publisher identity and track name"));

		// Participant 0 does not receive its own dataTrackPublished
		Assertions.assertEquals(0, user.getEventManager().getNumEvents(0, "dataTrackPublished-RoomEvent").get(),
				"Publisher should not receive dataTrackPublished for its own data track");

		// Participant 0 sends data frames
		org.openqa.selenium.JavascriptExecutor js = (org.openqa.selenium.JavascriptExecutor) user.getDriver();
		js.executeScript("document.querySelector('#openvidu-instance-0 .send-data-frame-btn').click()");
		js.executeScript("document.querySelector('#openvidu-instance-0 .send-data-frame-btn').click()");
		js.executeScript("document.querySelector('#openvidu-instance-0 .send-data-frame-btn').click()");

		// Wait for frames to arrive at participant 1
		Thread.sleep(1000);
		Long frameCount = (Long) js.executeScript(
				"var el = document.querySelector('#openvidu-instance-1 .data-track-frame-count');" +
						"return el ? parseInt(el.textContent) : 0;");
		Assertions.assertEquals(frameCount, 3, "Expected 3 data track frames received, got " + frameCount);

		String lastPayload = (String) js.executeScript(
				"var el = document.querySelector('#openvidu-instance-1 .data-track-last-payload');" +
						"return el ? el.textContent : '';");
		Assertions.assertTrue(lastPayload.contains("DataTrackFrame from TestParticipant0"),
				"Expected last payload to contain 'DataTrackFrame from TestParticipant0', got: " + lastPayload);

		// Participant 0 unpublishes the data track
		js.executeScript("document.querySelector('#openvidu-instance-0 .unpublish-data-track-btn').click()");

		// Wait for unpublish events
		user.getEventManager().waitUntilEventReaches(0, "localDataTrackUnpublished", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "dataTrackUnpublished", "RoomEvent", 1);

		// Participant 0 does not receive its own dataTrackUnpublished
		Assertions.assertEquals(0, user.getEventManager().getNumEvents(0, "dataTrackUnpublished-RoomEvent").get(),
				"Publisher should not receive dataTrackUnpublished for its own data track");

		user.getEventManager().clearAllCurrentEvents();

		// Now participant 1 publishes a data track with custom name (bidirectional
		// test)
		String customTrackName = "my_custom_data_track";
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .options-data-track-btn")).click();
		Thread.sleep(500);
		WebElement trackNameInput = user.getDriver().findElement(By.id("dataTrack-name"));
		trackNameInput.clear();
		trackNameInput.sendKeys(customTrackName);
		user.getDriver().findElement(By.id("close-dialog-btn")).click();
		Thread.sleep(500);
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .add-data-track-btn")).click();

		user.getEventManager().waitUntilEventReaches(1, "localDataTrackPublished", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "dataTrackPublished", "RoomEvent", 1);

		// Verify participant 0 sees the custom track name on the remote data track
		Thread.sleep(500);
		String remoteTrackName = (String) js.executeScript(
				"var el = document.querySelector('#openvidu-instance-0 .data-track-name');" +
						"return el ? el.textContent.trim() : '';");
		Assertions.assertEquals(customTrackName, remoteTrackName,
				"Remote data track name should be '" + customTrackName + "', got: " + remoteTrackName);

		// Participant 1 sends a data frame
		js.executeScript("document.querySelector('#openvidu-instance-1 .send-data-frame-btn').click()");

		// Wait for frame to arrive at participant 0
		Thread.sleep(1000);

		Long frameCount0 = (Long) js.executeScript(
				"var el = document.querySelector('#openvidu-instance-0 .data-track-frame-count');" +
						"return el ? parseInt(el.textContent) : 0;");
		Assertions.assertTrue(frameCount0 >= 1,
				"Expected at least 1 data track frame received by participant 0, got " + frameCount0);

		String lastPayload0 = (String) js.executeScript(
				"var el = document.querySelector('#openvidu-instance-0 .data-track-last-payload');" +
						"return el ? el.textContent : '';");
		Assertions.assertTrue(lastPayload0.contains("DataTrackFrame from TestParticipant1"),
				"Expected last payload to contain 'DataTrackFrame from TestParticipant1', got: " + lastPayload0);

		// Participant 1 unpublishes
		js.executeScript("document.querySelector('#openvidu-instance-1 .unpublish-data-track-btn').click()");
		user.getEventManager().waitUntilEventReaches(1, "localDataTrackUnpublished", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "dataTrackUnpublished", "RoomEvent", 1);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("One2One only audio")
	void oneToOneOnlyAudioSession() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("One2One only audio");

		for (int n = 0; n < 2; n++) {
			this.addPublisherSubscriber(user, true, false);
		}

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(0, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(4, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "audio.remote", true, false),
				"HTMLAudioElements were expected to have only one audio track");

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("DTX enabled and disabled")
	void dtxTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("DTX enabled and disabled");

		// Participant 0: Audio only, DTX enabled (default)
		this.addPublisherSubscriber(user, true, false);

		// Participant 1: Audio only, DTX disabled
		this.addPublisherSubscriber(user, true, false);
		int lastIndex = user.getDriver().findElements(By.cssSelector("app-openvidu-instance")).size() - 1;
		this.waitAndClick(user, "#room-options-btn-" + lastIndex);
		Thread.sleep(300);
		user.getDriver().findElement(By.id("trackPublish-dtx")).click();
		user.getDriver().findElement(By.id("close-dialog-btn")).click();
		Thread.sleep(300);

		// Register callbacks to collect trackSubscriptionStatusChanged event
		// descriptions
		List<String> trackSubStatusDescriptions = Collections.synchronizedList(new ArrayList<>());
		CountDownLatch trackSubStatusLatch = new CountDownLatch(4);
		user.getEventManager().on("trackSubscriptionStatusChanged", "RoomEvent", json -> {
			trackSubStatusDescriptions.add(json.getAsJsonObject().get("eventDescription").getAsString());
			trackSubStatusLatch.countDown();
		});

		// Connect both participants
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);

		// Check for 4 trackSubscriptionStatusChanged (2 to "desired" and 2 to
		// "subscribed")
		user.getEventManager().waitUntilEventReaches("trackSubscriptionStatusChanged", "RoomEvent", 4);
		if (!trackSubStatusLatch.await(10, TimeUnit.SECONDS)) {
			Assertions.fail("Timeout waiting for 4 trackSubscriptionStatusChanged events");
		}
		Assertions.assertEquals(4, trackSubStatusDescriptions.size(),
				"Expected 4 trackSubscriptionStatusChanged events");
		Assertions.assertTrue(trackSubStatusDescriptions.contains("TestParticipant1 (microphone to desired)"),
				"Missing event: TestParticipant1 (microphone to desired). Got: " + trackSubStatusDescriptions);
		Assertions.assertTrue(trackSubStatusDescriptions.contains("TestParticipant1 (microphone to subscribed)"),
				"Missing event: TestParticipant1 (microphone to subscribed). Got: " + trackSubStatusDescriptions);
		Assertions.assertTrue(trackSubStatusDescriptions.contains("TestParticipant0 (microphone to desired)"),
				"Missing event: TestParticipant0 (microphone to desired). Got: " + trackSubStatusDescriptions);
		Assertions.assertTrue(trackSubStatusDescriptions.contains("TestParticipant0 (microphone to subscribed)"),
				"Missing event: TestParticipant0 (microphone to subscribed). Got: " + trackSubStatusDescriptions);
		user.getEventManager().off("trackSubscriptionStatusChanged", "RoomEvent");

		Thread.sleep(1500);

		org.openqa.selenium.JavascriptExecutor js = (org.openqa.selenium.JavascriptExecutor) user.getDriver();

		// Participant 0: DTX enabled - SDP answer must contain usedtx=1
		String sdp0 = (String) js.executeScript(
				"var room = window['room_0'];"
						+ "var pc = room.localParticipant.engine.pcManager.publisher._pc;"
						+ "return pc.remoteDescription.sdp;");
		Assertions.assertTrue(sdp0.contains("usedtx=1"),
				"SDP answer should contain usedtx=1 when DTX is enabled. SDP: " + sdp0);

		// Participant 1: DTX disabled - SDP answer must NOT contain usedtx=1
		String sdp1 = (String) js.executeScript(
				"var room = window['room_1'];"
						+ "var pc = room.localParticipant.engine.pcManager.publisher._pc;"
						+ "return pc.remoteDescription.sdp;");
		Assertions.assertFalse(sdp1.contains("usedtx=1"),
				"SDP answer should NOT contain usedtx=1 when DTX is disabled. SDP: " + sdp1);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("DTX packet rate reduction during silence")
	void dtxPacketRateTest() throws Exception {

		log.info("DTX packet rate reduction during silence");

		// Generate a WAV file with 5s tone + 5s silence (10 seconds total).
		// Chrome will loop this file as the fake audio capture source.
		String dtxAudioPath = "/opt/openvidu/dtx_test_audio.wav";
		String ffmpegCmd = Ffmpeg.shellCommand("ffmpeg", "-y"
				+ " -f lavfi -i sine=frequency=440:duration=5"
				+ " -f lavfi -i anullsrc=r=48000:cl=mono"
				+ " -filter_complex \"[1]atrim=duration=5[silence];[0][silence]concat=n=2:v=0:a=1[out]\""
				+ " -map \"[out]\" -ar 48000 -ac 1 " + dtxAudioPath);
		String ffmpegOutput = commandLine.executeCommand(ffmpegCmd, 30);
		log.info("ffmpeg output: {}", ffmpegOutput);
		java.io.File dtxAudioFile = new java.io.File(dtxAudioPath);
		Assertions.assertTrue(dtxAudioFile.exists() && dtxAudioFile.length() > 0,
				"Failed to generate DTX test audio file at " + dtxAudioPath);

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chromeDtxAudio");

		// Participant 0: Audio only, DTX enabled (default)
		this.addPublisherSubscriber(user, true, false);

		// Participant 1: Audio only, DTX disabled
		this.addPublisherSubscriber(user, true, false);
		int lastIndex = user.getDriver().findElements(By.cssSelector("app-openvidu-instance")).size() - 1;
		this.waitAndClick(user, "#room-options-btn-" + lastIndex);
		Thread.sleep(300);
		user.getDriver().findElement(By.id("trackPublish-dtx")).click();
		user.getDriver().findElement(By.id("close-dialog-btn")).click();
		Thread.sleep(300);

		// Connect both participants
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);

		org.openqa.selenium.JavascriptExecutor js = (org.openqa.selenium.JavascriptExecutor) user.getDriver();

		Thread.sleep(1000);

		// Sample packetsSent at 1-second intervals for 12 seconds.
		// The 10-second WAV pattern (tone-silence) starts from Chrome's capture
		// beginning.
		// We sample enough to capture at least one full silence period.
		int sampleCount = 12;
		long[] packetsP0 = new long[sampleCount];
		long[] packetsP1 = new long[sampleCount];
		// Subscriber side: P0 subscribes to P1's audio (DTX disabled), P1 subscribes to
		// P0's audio (DTX enabled)
		long[] recvP0 = new long[sampleCount];
		long[] recvP1 = new long[sampleCount];

		for (int i = 0; i < sampleCount; i++) {
			packetsP0[i] = (Long) js.executeAsyncScript(
					"var callback = arguments[arguments.length - 1];"
							+ "var roomIdx = 0;"
							+ "var room = window['room_' + roomIdx];"
							+ "var pc = room.localParticipant.engine.pcManager.publisher._pc;"
							+ "pc.getStats().then(function(stats) {"
							+ "  var packets = 0;"
							+ "  stats.forEach(function(report) {"
							+ "    if (report.type === 'outbound-rtp' && report.kind === 'audio') {"
							+ "      packets = report.packetsSent;"
							+ "    }"
							+ "  });"
							+ "  callback(packets);"
							+ "});");
			packetsP1[i] = (Long) js.executeAsyncScript(
					"var callback = arguments[arguments.length - 1];"
							+ "var roomIdx = 1;"
							+ "var room = window['room_' + roomIdx];"
							+ "var pc = room.localParticipant.engine.pcManager.publisher._pc;"
							+ "pc.getStats().then(function(stats) {"
							+ "  var packets = 0;"
							+ "  stats.forEach(function(report) {"
							+ "    if (report.type === 'outbound-rtp' && report.kind === 'audio') {"
							+ "      packets = report.packetsSent;"
							+ "    }"
							+ "  });"
							+ "  callback(packets);"
							+ "});");
			// Subscriber stats: inbound-rtp packetsReceived
			recvP0[i] = (Long) js.executeAsyncScript(
					"var callback = arguments[arguments.length - 1];"
							+ "var room = window['room_0'];"
							+ "var mgr = room.localParticipant.engine.pcManager;"
							+ "var pc = (mgr.subscriber || mgr.publisher)._pc;" // subscriber is undefined in single-PC
																				// mode (pion)
							+ "pc.getStats().then(function(stats) {"
							+ "  var packets = 0;"
							+ "  stats.forEach(function(report) {"
							+ "    if (report.type === 'inbound-rtp' && report.kind === 'audio') {"
							+ "      packets = report.packetsReceived;"
							+ "    }"
							+ "  });"
							+ "  callback(packets);"
							+ "});");
			recvP1[i] = (Long) js.executeAsyncScript(
					"var callback = arguments[arguments.length - 1];"
							+ "var room = window['room_1'];"
							+ "var mgr = room.localParticipant.engine.pcManager;"
							+ "var pc = (mgr.subscriber || mgr.publisher)._pc;" // subscriber is undefined in single-PC
																				// mode (pion)
							+ "pc.getStats().then(function(stats) {"
							+ "  var packets = 0;"
							+ "  stats.forEach(function(report) {"
							+ "    if (report.type === 'inbound-rtp' && report.kind === 'audio') {"
							+ "      packets = report.packetsReceived;"
							+ "    }"
							+ "  });"
							+ "  callback(packets);"
							+ "});");
			if (i < sampleCount - 1) {
				Thread.sleep(1000);
			}
		}

		// Compute per-second packet rates
		long[] rateP0 = new long[sampleCount - 1];
		long[] rateP1 = new long[sampleCount - 1];
		// Subscriber rates: P0 receives P1's audio (DTX off), P1 receives P0's audio
		// (DTX on)
		long[] recvRateP0 = new long[sampleCount - 1];
		long[] recvRateP1 = new long[sampleCount - 1];
		for (int i = 0; i < sampleCount - 1; i++) {
			rateP0[i] = packetsP0[i + 1] - packetsP0[i];
			rateP1[i] = packetsP1[i + 1] - packetsP1[i];
			recvRateP0[i] = recvP0[i + 1] - recvP0[i];
			recvRateP1[i] = recvP1[i + 1] - recvP1[i];
		}

		log.info("DTX test - Packet rates per second for P0 (DTX enabled): {}", java.util.Arrays.toString(rateP0));
		log.info("DTX test - Packet rates per second for P1 (DTX disabled): {}", java.util.Arrays.toString(rateP1));
		log.info("DTX test - Subscriber recv rates for P0 (receives P1, DTX disabled): {}",
				java.util.Arrays.toString(recvRateP0));
		log.info("DTX test - Subscriber recv rates for P1 (receives P0, DTX enabled): {}",
				java.util.Arrays.toString(recvRateP1));

		// P1 (DTX disabled) should have a relatively constant packet rate (~50
		// packets/s for Opus at 20ms).
		// P0 (DTX enabled) should show at least one interval with significantly lower
		// packet rate during silence.
		// Find the minimum packet rate for each participant.
		long minRateP0 = Long.MAX_VALUE;
		long minRateP1 = Long.MAX_VALUE;
		long maxRateP0 = 0;
		long maxRateP1 = 0;
		for (int i = 0; i < rateP0.length; i++) {
			if (rateP0[i] < minRateP0)
				minRateP0 = rateP0[i];
			if (rateP0[i] > maxRateP0)
				maxRateP0 = rateP0[i];
			if (rateP1[i] < minRateP1)
				minRateP1 = rateP1[i];
			if (rateP1[i] > maxRateP1)
				maxRateP1 = rateP1[i];
		}

		log.info("DTX test - P0 (DTX enabled): min rate = {}, max rate = {}", minRateP0, maxRateP0);
		log.info("DTX test - P1 (DTX disabled): min rate = {}, max rate = {}", minRateP1, maxRateP1);

		// Assertion 1: P0 (DTX enabled) must have at least one interval where packet
		// rate drops
		// significantly below normal Opus rate. During silence with DTX, Opus sends
		// comfort noise
		// at ~1-5 packets/s vs ~50 packets/s normally. We use a generous threshold of
		// 25 packets/s.
		Assertions.assertTrue(minRateP0 < 25,
				"DTX enabled participant should have at least one interval with packet rate < 25 packets/s "
						+ "during silence, but minimum was " + minRateP0
						+ ". Rates: " + java.util.Arrays.toString(rateP0));

		// Assertion 2: P1 (DTX disabled) should maintain a consistently high packet
		// rate.
		// Even during silence, without DTX, Opus sends ~50 packets/s.
		// We check that the minimum rate never drops below 30 packets/s.
		Assertions.assertTrue(minRateP1 > 30,
				"DTX disabled participant should maintain packet rate > 30 packets/s even during silence, "
						+ "but minimum was " + minRateP1
						+ ". Rates: " + java.util.Arrays.toString(rateP1));

		// Assertion 3: The ratio between DTX-enabled min and DTX-disabled min should be
		// significant.
		// DTX-enabled silence rate should be at most half of DTX-disabled silence rate.
		Assertions.assertTrue(minRateP0 < minRateP1 / 2,
				"DTX enabled minimum rate (" + minRateP0 + ") should be less than half "
						+ "of DTX disabled minimum rate (" + minRateP1 + ")");

		// --- Subscriber side cross-validation ---
		// P0's subscriber receives P1's audio (DTX disabled) → should have constant
		// high rate
		// P1's subscriber receives P0's audio (DTX enabled) → should show reduced rate
		// during silence
		long minRecvRateP0 = Long.MAX_VALUE;
		long minRecvRateP1 = Long.MAX_VALUE;
		for (int i = 0; i < recvRateP0.length; i++) {
			if (recvRateP0[i] < minRecvRateP0)
				minRecvRateP0 = recvRateP0[i];
			if (recvRateP1[i] < minRecvRateP1)
				minRecvRateP1 = recvRateP1[i];
		}

		log.info("DTX test - Subscriber P0 (receives DTX disabled): min recv rate = {}", minRecvRateP0);
		log.info("DTX test - Subscriber P1 (receives DTX enabled): min recv rate = {}", minRecvRateP1);

		// Assertion 4: P1's subscriber receives P0's DTX-enabled audio.
		// During silence, packet rate should drop significantly (< 25 packets/s).
		Assertions.assertTrue(minRecvRateP1 < 25,
				"Subscriber receiving DTX-enabled audio should have at least one interval with recv rate "
						+ "< 25 packets/s during silence, but minimum was " + minRecvRateP1
						+ ". Rates: " + java.util.Arrays.toString(recvRateP1));

		// Assertion 5: P0's subscriber receives P1's DTX-disabled audio.
		// Packet rate should stay consistently high (> 30 packets/s).
		Assertions.assertTrue(minRecvRateP0 > 30,
				"Subscriber receiving DTX-disabled audio should maintain recv rate > 30 packets/s, "
						+ "but minimum was " + minRecvRateP0
						+ ". Rates: " + java.util.Arrays.toString(recvRateP0));

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("One2One only video")
	void oneToOneOnlyVideoSession() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("One2One only video");

		for (int n = 0; n < 2; n++) {
			this.addPublisherSubscriber(user, false, true);
		}

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);

		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");
		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(4, numberOfVideos, "Wrong number of videos");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one audio track");

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("One2Many [Video + Audio]")
	void oneToManyVideoAudioSession() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("One2Many [Video + Audio]");

		final int SUBSCRIBERS = 7;
		final int USERS = SUBSCRIBERS + 1;

		WebElement one2ManyInput = user.getDriver().findElement(By.id("one2many-input"));
		one2ManyInput.clear();
		one2ManyInput.sendKeys(Integer.toString(SUBSCRIBERS));
		user.getDriver().findElement(By.id("auto-join-checkbox")).click();
		user.getDriver().findElement(By.id("one2many-btn")).click();

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", USERS);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", USERS);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", (SUBSCRIBERS) * 2);

		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), USERS));
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("audio"), USERS));
		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(USERS, numberOfVideos, "Wrong number of videos");
		Assertions.assertEquals(USERS, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");
		Assertions.assertTrue(assertAllElementsHaveTracks(user, "audio.remote", true, false),
				"HTMLAudioElements were expected to have only one audio track");

		gracefullyLeaveParticipants(user, USERS);
	}

	@Test
	@DisplayName("Many2Many [Video + Audio]")
	void manyToManyVideoAudioSession() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Many2Many [Video + Audio]");

		final int USERS = 4;

		WebElement addUser = user.getDriver().findElement(By.id("add-user-btn"));
		for (int i = 0; i < USERS; i++) {
			addUser.click();
		}

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", USERS);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", USERS);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", USERS * 2);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", USERS * 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", (USERS * (USERS - 1) * 2));

		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), USERS * USERS));
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("audio"), USERS * USERS));
		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(USERS * USERS, numberOfVideos, "Wrong number of videos");
		Assertions.assertEquals(USERS * USERS, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");
		Assertions.assertTrue(assertAllElementsHaveTracks(user, "audio.remote", true, false),
				"HTMLAudioElements were expected to have only one audio track");

		gracefullyLeaveParticipants(user, USERS);
	}

	@Test
	@DisplayName("Massive session")
	void massiveSessionTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Massive session");

		final int NUMBER_OF_USERS = 8;
		user.getDriver().findElement(By.id("toolbar-scenarios")).sendKeys(Keys.ENTER);
		runMassiveSession(user, NUMBER_OF_USERS);
	}

	@Test
	@DisplayName("Massive session loop")
	void massiveSessionLoopTest() throws Exception {

		final int NUMBER_OF_ITERATIONS = 10;
		final int MIN_NUMBER_OF_USERS = 5;
		final int MAX_NUMBER_OF_USERS = 8;

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Massive session loop");

		// The very same server process must be alive after every iteration
		final List<String> serverNodes = getLiveServerNodes();
		log.info("Server nodes alive before the loop: {}", serverNodes);

		user.getDriver().findElement(By.id("toolbar-scenarios")).sendKeys(Keys.ENTER);

		for (int iteration = 1; iteration <= NUMBER_OF_ITERATIONS; iteration++) {
			final int numberOfUsers = ThreadLocalRandom.current().nextInt(MIN_NUMBER_OF_USERS,
					MAX_NUMBER_OF_USERS + 1);
			log.info("Massive session loop iteration {}/{} with {} users", iteration, NUMBER_OF_ITERATIONS,
					numberOfUsers);
			try {
				runMassiveSession(user, numberOfUsers);
			} catch (Exception | AssertionError e) {
				// A dead server is a better error than the event timeout it causes here
				assertSameServerProcesses(serverNodes, iteration);
				throw e;
			}
			assertSameServerProcesses(serverNodes, iteration);
			user.getEventManager().clearAllCurrentEvents();
		}
	}

	private void runMassiveSession(OpenViduTestappUser user, int numberOfUsers) throws Exception {

		WebElement many2ManyInput = user.getDriver().findElement(By.id("m2m-input"));
		many2ManyInput.clear();
		many2ManyInput.sendKeys(Integer.toString(numberOfUsers));

		user.getDriver().findElement(By.id("m2m-btn")).click();

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", numberOfUsers);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", numberOfUsers);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", numberOfUsers * 2);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", numberOfUsers * 2);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent",
				numberOfUsers * (numberOfUsers - 1) * 2);

		user.getWaiter()
				.until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), numberOfUsers * numberOfUsers));
		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", true, true),
				"HTMLVideoElements were expected to have a video track and an audio track attached");

		user.getDriver().findElement(By.id("finish-btn")).click();

		user.getEventManager().waitUntilEventReaches("disconnected", "RoomEvent", numberOfUsers);

		// Wait until no video is left
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 0));
		user.getWaiter().until(ExpectedConditions.elementToBeClickable(By.id("m2m-btn")));
	}

	// Fails if the openvidu-server process is not the same one that was running
	// when expectedServerNodes was gathered: either it does not answer any more, or
	// it was killed and restarted
	private void assertSameServerProcesses(List<String> expectedServerNodes, int iteration) {
		List<String> serverNodes;
		try {
			serverNodes = getLiveServerNodes();
		} catch (Exception e) {
			throw new AssertionError("openvidu-server did not answer to GET " + LIVEKIT_HTTP_URL
					+ "twirp/debug in iteration " + iteration + ". The server process is dead", e);
		}
		Assertions.assertEquals(expectedServerNodes, serverNodes,
				"openvidu-server was killed and restarted during iteration " + iteration);
	}

	// Server nodes currently alive, as node id plus start time.
	// Nodes with a stale heartbeat are ignored.
	private List<String> getLiveServerNodes() throws Exception {
		final long now = Instant.now().getEpochSecond();
		List<String> liveServerNodes = new ArrayList<>();
		for (JsonElement node : getServerNodes()) {
			JsonObject nodeJson = node.getAsJsonObject();
			JsonObject stats = nodeJson.getAsJsonObject("stats");
			// Unix seconds, absent in the JSON when 0
			long startedAt = stats != null && stats.has("started_at") ? stats.get("started_at").getAsLong() : 0;
			long updatedAt = stats != null && stats.has("updated_at") ? stats.get("updated_at").getAsLong() : 0;
			if (now - updatedAt > SERVER_NODE_STALE_HEARTBEAT_SECONDS) {
				log.info("Ignoring server node {}: its heartbeat is {} seconds old", nodeJson.get("id").getAsString(),
						now - updatedAt);
				continue;
			}
			liveServerNodes.add(nodeJson.get("id").getAsString() + " (started at " + startedAt + ")");
		}
		Assertions.assertFalse(liveServerNodes.isEmpty(),
				"No openvidu-server node is alive according to GET " + LIVEKIT_HTTP_URL + "twirp/debug");
		Collections.sort(liveServerNodes);
		return liveServerNodes;
	}

	// Server nodes registered in the cluster (livekit.Node as JSON)
	private JsonArray getServerNodes() throws Exception {

		AccessToken accessToken = new AccessToken(LIVEKIT_API_KEY, LIVEKIT_API_SECRET);
		accessToken.setIdentity("openvidu-e2e-test");
		accessToken.addGrants(new RoomList(true));

		Request request = new Request.Builder().url(LIVEKIT_HTTP_URL + "twirp/debug")
				.header("Authorization", "Bearer " + accessToken.toJwt()).build();

		try (Response response = LK_HTTP_CLIENT.newCall(request).execute()) {
			if (!response.isSuccessful()) {
				throw new IOException("GET " + request.url() + " returned HTTP " + response.code());
			}
			return JsonParser.parseString(response.body().string()).getAsJsonObject().getAsJsonArray("nodes");
		}
	}

	@Test
	@DisplayName("Cross-Browser test")
	void crossBrowserTest() throws Exception {

		log.info("Cross-Browser test");

		Thread.UncaughtExceptionHandler h = new Thread.UncaughtExceptionHandler() {
			public void uncaughtException(Thread th, Throwable ex) {
				System.out.println("Uncaught exception: " + ex);
				synchronized (lock) {
					OpenViduTestAppE2eTest.ex = new Exception(ex);
				}
			}
		};

		final CountDownLatch latch = new CountDownLatch(3);

		final BiFunction<OpenViduTestappUser, String, Void> browserTest = (user, browserName) -> {

			user.getDriver().findElement(By.id("add-user-btn")).click();
			WebElement participantNameInput = user.getDriver().findElement(By.id("participant-name-input-0"));
			participantNameInput.clear();
			participantNameInput.sendKeys(browserName);
			user.getDriver().findElement(By.className("connect-btn")).click();

			try {
				user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 1, 100, true);
				user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
				user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);
				user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 2);
				user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 4);

				user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 3));
				user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("audio"), 3));
				final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
				final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
				Assertions.assertEquals(3, numberOfVideos, "Wrong number of videos");
				Assertions.assertEquals(3, numberOfAudios, "Wrong number of audios");

				Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
						"HTMLVideoElements were expected to have only one video track");
				Assertions.assertTrue(assertAllElementsHaveTracks(user, "audio.remote", true, false),
						"HTMLAudioElements were expected to have only one audio track");

				latch.countDown();
				if (!latch.await(60, TimeUnit.SECONDS)) {
					Assertions.fail("Other browser didn't play the stream within the timeout");
				}

				user.getDriver().findElement(By.id("remove-user-btn")).click();
				user.getEventManager().waitUntilEventReaches("disconnected", "RoomEvent", 1);

			} catch (Exception e) {
				e.printStackTrace();
				Thread.currentThread().interrupt();
				Assertions.fail("Exception on " + browserName + " participant: " + e.getMessage());
			} finally {
				user.dispose();
			}
			return null;
		};

		Thread threadChrome = new Thread(() -> {
			try {
				browserTest.apply(setupBrowserAndConnectToOpenViduTestapp("chrome"), "Chrome");
			} catch (Exception e) {
				String errMsg = "Error setting up browser: " + e.getMessage();
				System.err.println(errMsg);
				Assertions.fail(errMsg);
				Thread.currentThread().interrupt();
			}
		});
		Thread threadFirefox = new Thread(() -> {
			try {
				browserTest.apply(setupBrowserAndConnectToOpenViduTestapp("firefox"), "Firefox");
			} catch (Exception e) {
				String errMsg = "Error setting up browser: " + e.getMessage();
				System.err.println(errMsg);
				Assertions.fail(errMsg);
				Thread.currentThread().interrupt();
			}
		});
		Thread threadEdge = new Thread(() -> {
			try {
				browserTest.apply(setupBrowserAndConnectToOpenViduTestapp("edge"), "Edge");
			} catch (Exception e) {
				String errMsg = "Error setting up browser: " + e.getMessage();
				System.err.println(errMsg);
				Assertions.fail(errMsg);
				Thread.currentThread().interrupt();
			}
		});

		threadChrome.setUncaughtExceptionHandler(h);
		threadFirefox.setUncaughtExceptionHandler(h);
		threadEdge.setUncaughtExceptionHandler(h);
		threadChrome.start();
		threadFirefox.start();
		threadEdge.start();
		threadChrome.join();
		threadFirefox.join();
		threadEdge.join();

		synchronized (lock) {
			if (OpenViduTestAppE2eTest.ex != null) {
				throw OpenViduTestAppE2eTest.ex;
			}
		}
	}

	@Test
	@DisplayName("Chrome force VP8")
	void chromeForceVP8Test() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		log.info("Chrome force VP8");
		forceCodecTest(user, "vp8");
	}

	@Test
	@DisplayName("Firefox force VP8")
	void firefoxForceVP8Test() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");
		log.info("Firefox force VP8");
		forceCodecTest(user, "vp8");
	}

	@Test
	@DisplayName("Chrome force H264")
	void chromeForceH264Test() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		log.info("Chrome force H264");
		forceCodecTest(user, "h264");
	}

	@Test
	@DisplayName("Firefox force H264")
	@Disabled // Firefox forces VP8 in linux/android when publishing even with Pion
	void firefoxForceH264Test() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");
		log.info("Firefox force H264");
		forceCodecTest(user, "h264");
	}

	@Test
	@DisplayName("Chrome force VP9")
	void chromeForceVP9Test() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		log.info("Chrome force VP9");
		forceCodecTest(user, "vp9");
	}

	@Test
	@DisplayName("Firefox force VP9")
	@Disabled // Firefox forces VP8 in linux/android when publishing even with Pion
	void firefoxForceVP9Test() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");
		log.info("Firefox force VP9");
		forceCodecTest(user, "vp9");
	}

	private void forceCodecTest(OpenViduTestappUser user, String codec) throws Exception {
		this.addOnlyPublisherVideo(user, false, false, false);
		this.forceCodec(user, 0, codec);

		this.addSubscriber(user, false);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "ParticipantEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);

		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 2));
		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");

		String expectedCodec = "video/" + codec.toUpperCase();
		// Check publisher's codec
		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));
		this.waitUntilVideoLayersNotEmpty(user, publisherVideo);
		Assertions.assertEquals(expectedCodec,
				getPublisherVideoLayerAttribute(user, publisherVideo, null, "codec").getAsString());

		// Check subscriber's codec
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		String subscriberCodec = this.getSubscriberVideoCodec(user, subscriberVideo);
		Assertions.assertEquals(expectedCodec, subscriberCodec);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Firefox subscribe to VP8")
	void firefoxSubscribeToVP8Test() throws Exception {
		log.info("Firefox subscribe to VP8");
		firefoxSubscribeToCodecTest("vp8", false);
	}

	@Test
	@DisplayName("Firefox subscribe to VP8 simulcast")
	void firefoxSubscribeToVP8SimulcastTest() throws Exception {
		log.info("Firefox subscribe to VP8 simulcast");
		firefoxSubscribeToCodecTest("vp8", true);
	}

	@Test
	@DisplayName("Firefox subscribe to H264")
	void firefoxSubscribeToH264Test() throws Exception {
		log.info("Firefox subscribe to H264");
		firefoxSubscribeToCodecTest("h264", false);
	}

	@Test
	@DisplayName("Firefox subscribe to H264 simulcast")
	void firefoxSubscribeToH264SimulcastTest() throws Exception {
		log.info("Firefox subscribe to H264 simulcast");
		firefoxSubscribeToCodecTest("h264", true);
	}

	@Test
	@DisplayName("Firefox subscribe to VP9 without SVC")
	void firefoxSubscribeToVP9Test() throws Exception {
		log.info("Firefox subscribe to VP9 without SVC");
		firefoxSubscribeToCodecTest("vp9", false, "L1T1", false, List.of("video/VP9"));
	}

	@Test
	@DisplayName("Firefox subscribe to VP9 with SVC")
	void firefoxSubscribeToVP9SvcTest() throws Exception {
		log.info("Firefox subscribe to VP9 with SVC");
		firefoxSubscribeToCodecTest("vp9", false, "L3T3_KEY", false, List.of("video/VP9"));
	}

	/**
	 * LiveKit disables AV1 for every Firefox (client configuration, livekit#5015,
	 * LiveKit v1.13.11), with both RTC engines: a Firefox subscriber is refused an
	 * AV1 publication that has no backup codec
	 */
	@Test
	@DisplayName("Firefox subscribe to AV1 without SVC")
	void firefoxSubscribeToAV1Test() throws Exception {
		log.info("Firefox subscribe to AV1 without SVC");
		firefoxRefusedCodecTest("av1", "L1T1");
	}

	/**
	 * Same as {@link #firefoxSubscribeToAV1Test()}, with an AV1 SVC publication
	 */
	@Test
	@DisplayName("Firefox subscribe to AV1 with SVC")
	void firefoxSubscribeToAV1SvcTest() throws Exception {
		log.info("Firefox subscribe to AV1 with SVC");
		firefoxRefusedCodecTest("av1", "L3T3_KEY");
	}

	/**
	 * LiveKit disables AV1 for every Firefox (client configuration, livekit#5015,
	 * LiveKit v1.13.11), with both RTC engines: a Firefox subscriber must receive
	 * the publisher's VP8 backup codec
	 */
	@Test
	@DisplayName("Firefox subscribe to AV1 SVC with backup codec")
	void firefoxSubscribeToAV1SvcWithBackupCodecTest() throws Exception {
		log.info("Firefox subscribe to AV1 SVC with backup codec");
		firefoxSubscribeToCodecTest("av1", true, "L3T3_KEY", true, List.of("video/VP8"));
	}

	private void firefoxSubscribeToCodecTest(String codec, boolean simulcast) throws Exception {
		firefoxSubscribeToCodecTest(codec, simulcast, null, false, List.of("video/" + codec.toUpperCase()));
	}

	private void firefoxSubscribeToCodecTest(String codec, boolean simulcast, String scalabilityMode,
			boolean backupCodec, List<String> expectedSubscriberCodecs) throws Exception {
		final String expectedCodec = "video/" + codec.toUpperCase();
		final CountDownLatch latch = new CountDownLatch(2);
		ExecutorService executor = Executors.newFixedThreadPool(2);

		Future<?> task1 = executor.submit(() -> {
			try {
				OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
				this.addPublisher(chromeUser, false, simulcast, false, false, false, true, null, null, scalabilityMode);
				WebElement participantNameInput = chromeUser.getDriver().findElement(By.id("participant-name-input-0"));
				participantNameInput.clear();
				participantNameInput.sendKeys("CHROME_USER");
				this.forceCodec(chromeUser, 0, codec, !backupCodec);
				chromeUser.getDriver().findElement(By.className("connect-btn")).click();
				chromeUser.getEventManager().waitUntilEventReaches("localTrackSubscribed", "ParticipantEvent", 1, 120,
						true);
				// Check publisher's codec
				WebElement publisherVideo = chromeUser.getDriver()
						.findElement(By.cssSelector("#openvidu-instance-0 video.local"));
				Assertions.assertEquals(expectedCodec,
						getPublisherVideoLayerAttribute(chromeUser, publisherVideo, null, "codec").getAsString());
				latch.countDown();
				latch.await(60, TimeUnit.SECONDS);
				gracefullyLeaveParticipants(chromeUser, 1);
			} catch (Exception e) {
				Assertions.fail("Error while setting up Chrome publisher", e);
			}
		});

		Future<?> task2 = executor.submit(() -> {
			try {
				OpenViduTestappUser firefoxUser = setupBrowserAndConnectToOpenViduTestapp("firefox");
				this.addSubscriber(firefoxUser, false);
				WebElement participantNameInput = firefoxUser.getDriver()
						.findElement(By.id("participant-name-input-0"));
				participantNameInput.clear();
				participantNameInput.sendKeys("FIREFOX_USER");
				firefoxUser.getDriver().findElement(By.className("connect-btn")).click();
				firefoxUser.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
				firefoxUser.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 1));
				final int numberOfVideos = firefoxUser.getDriver().findElements(By.tagName("video")).size();
				Assertions.assertEquals(1, numberOfVideos, "Wrong number of videos");
				Assertions.assertTrue(assertAllElementsHaveTracks(firefoxUser, "video", false, true),
						"HTMLVideoElements were expected to have only one video track");

				// Check subscriber's codec
				WebElement subscriberVideo = firefoxUser.getDriver()
						.findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
				String subscriberCodec = this.getSubscriberVideoCodec(firefoxUser, subscriberVideo);
				Assertions.assertTrue(expectedSubscriberCodecs.contains(subscriberCodec),
						"Expected the Firefox subscriber to receive one of " + expectedSubscriberCodecs + ", but got "
								+ subscriberCodec);
				this.waitUntilSubscriberFramesDecodedIncrease(firefoxUser, subscriberVideo);
				latch.countDown();
				latch.await(10, TimeUnit.SECONDS);
				gracefullyLeaveParticipants(firefoxUser, 1);
			} catch (Exception e) {
				Assertions.fail("Error while setting up Firefox subscriber", e);
			}
		});

		awaitBrowserTasks(task1, task2);
	}

	/**
	 * A Chrome publisher forces the codec, with no backup codec, and a Firefox
	 * subscriber, which LiveKit does not let receive that codec, must be refused
	 * the track (SE_CODEC_UNSUPPORTED) and left without a video element
	 */
	private void firefoxRefusedCodecTest(String codec, String scalabilityMode) throws Exception {
		final String expectedCodec = "video/" + codec.toUpperCase();
		final CountDownLatch latch = new CountDownLatch(2);
		ExecutorService executor = Executors.newFixedThreadPool(2);

		Future<?> task1 = executor.submit(() -> {
			try {
				OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
				this.addPublisher(chromeUser, false, false, false, false, false, true, null, null, scalabilityMode);
				WebElement participantNameInput = chromeUser.getDriver().findElement(By.id("participant-name-input-0"));
				participantNameInput.clear();
				participantNameInput.sendKeys("CHROME_USER");
				this.forceCodec(chromeUser, 0, codec, true);
				chromeUser.getDriver().findElement(By.className("connect-btn")).click();
				chromeUser.getEventManager().waitUntilEventReaches("localTrackPublished", "ParticipantEvent", 1);
				// The server's view of the publication: the codec alone, with no backup
				// codec the Firefox subscriber could receive instead
				TrackInfo trackInfo = this.getPublishedVideoTrackInfo("TestRoom", "CHROME_USER");
				Assertions.assertEquals(List.of(expectedCodec.toLowerCase()),
						trackInfo.getCodecsList().stream().map(SimulcastCodecInfo::getMimeType)
								.map(String::toLowerCase).toList(),
						"Codecs of the track published by Chrome");
				latch.countDown();
				latch.await(60, TimeUnit.SECONDS);
				gracefullyLeaveParticipants(chromeUser, 1);
			} catch (Throwable e) {
				Assertions.fail("Error while setting up Chrome publisher", e);
			}
		});

		Future<?> task2 = executor.submit(() -> {
			try {
				OpenViduTestappUser firefoxUser = setupBrowserAndConnectToOpenViduTestapp("firefox");
				this.addSubscriber(firefoxUser, false);
				WebElement participantNameInput = firefoxUser.getDriver()
						.findElement(By.id("participant-name-input-0"));
				participantNameInput.clear();
				participantNameInput.sendKeys("FIREFOX_USER");
				CompletableFuture<String> subscriptionFailure = this.trackSubscriptionFailure(firefoxUser, 0);
				firefoxUser.getDriver().findElement(By.className("connect-btn")).click();
				final String failure;
				try {
					failure = subscriptionFailure.get(120, TimeUnit.SECONDS);
				} catch (TimeoutException e) {
					throw new AssertionError("The Firefox subscriber should be refused the " + expectedCodec
							+ " track, but got no trackSubscriptionFailed event in 120 s");
				}
				Assertions.assertTrue(failure.endsWith("Reason: SE_CODEC_UNSUPPORTED"),
						"The Firefox subscriber should be refused the " + expectedCodec
								+ " track for its codec, but got: " + failure);
				latch.countDown();
				latch.await(10, TimeUnit.SECONDS);
				gracefullyLeaveParticipants(firefoxUser, 1);
			} catch (Throwable e) {
				Assertions.fail("Error while setting up Firefox subscriber", e);
			}
		});

		awaitBrowserTasks(task1, task2);
	}

	/**
	 * Backup codec with LiveKit's default policy (PREFER_REGRESSION, which
	 * regresses on a single node): once a Firefox subscriber, which cannot receive
	 * AV1, makes the publisher send its VP8 backup codec, every subscriber
	 * receives VP8, including a Chrome one that was receiving AV1
	 */
	@Test
	@DisplayName("Backup codec default policy")
	void backupCodecDefaultPolicyTest() throws Exception {
		log.info("Backup codec default policy");
		backupCodecTest(null, null, "video/VP8");
	}

	/**
	 * Same as {@link #backupCodecDefaultPolicyTest()}, with the REGRESSION policy
	 */
	@Test
	@DisplayName("Backup codec REGRESSION policy")
	void backupCodecRegressionPolicyTest() throws Exception {
		log.info("Backup codec REGRESSION policy");
		backupCodecTest("REGRESSION", null, "video/VP8");
	}

	/**
	 * Backup codec with the SIMULCAST policy: the publisher sends both codecs, so
	 * the Chrome subscribers keep receiving AV1 while the Firefox one receives VP8
	 */
	@Test
	@DisplayName("Backup codec SIMULCAST policy")
	void backupCodecSimulcastPolicyTest() throws Exception {
		log.info("Backup codec SIMULCAST policy");
		backupCodecTest("SIMULCAST", null, "video/AV1");
	}

	/**
	 * Backup codec with the default policy and H.264 as the backup codec: the
	 * Firefox subscriber receives H.264, and so do the Chrome ones after the
	 * regression
	 */
	@Test
	@DisplayName("Backup codec H264 default policy")
	void backupCodecH264DefaultPolicyTest() throws Exception {
		log.info("Backup codec H264 default policy");
		backupCodecTest(null, "h264", "video/H264");
	}

	/**
	 * Backup codec with the SIMULCAST policy and H.264 as the backup codec: the
	 * Chrome subscribers keep AV1 while the Firefox one receives H.264
	 */
	@Test
	@DisplayName("Backup codec H264 SIMULCAST policy")
	void backupCodecH264SimulcastPolicyTest() throws Exception {
		log.info("Backup codec H264 SIMULCAST policy");
		backupCodecTest("SIMULCAST", "h264", "video/AV1");
	}

	/**
	 * A Chrome publisher (instance 0) publishes AV1 SVC with its backup codec
	 * (backupCodec, null for VP8) and the given backup codec policy (null for the
	 * default one), and a Chrome subscriber (instance 1) receives AV1. Then a
	 * Firefox subscriber joins: it must receive the backup codec, and the Chrome
	 * subscriber must end up receiving chromeCodecAfter, as must a Chrome
	 * subscriber joining last (instance 2). Every subscriber must decode what it
	 * receives, and the Firefox one must switch between the simulcast layers of
	 * the backup codec.
	 */
	private void backupCodecTest(String policy, String backupCodec, String chromeCodecAfter) throws Exception {
		final String backup = backupCodec != null ? backupCodec : "vp8";
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, policy, backupCodec, null);
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.assertBackupCodecTrackCodecs(backup);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1");

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addSubscriber(firefoxUser, false);
		firefoxUser.getDriver().findElement(By.className("connect-btn")).click();
		firefoxUser.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(firefoxUser, 0, mimeOf(backup));
		this.waitUntilSubscriberDecodes(chromeUser, 1, chromeCodecAfter);
		this.waitUntilSubscriberSwitchesBackupCodecLayers(firefoxUser, 0);

		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElement(By.cssSelector("#openvidu-instance-2 .connect-btn")).click();
		chromeUser.getEventManager().waitUntilEventReaches(2, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(chromeUser, 2, chromeCodecAfter);

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 3);
	}

	/**
	 * Records, every 20 ms, each increase of framesDecoded of the video inbound-rtp
	 * streams of the subscriber PeerConnection of the room window[arguments[0]], as
	 * [time, stream id, codec, framesDecoded, previous framesDecoded or -1 for a
	 * new stream], in window.decodeSampler.samples. It reads every stream, so it
	 * does not depend on the video element, which a renewed subscription replaces.
	 * For each stream, window.decodeSampler.streams also has when it was first seen
	 * and when it first had packets (-1 for the streams present at the start)
	 */
	private static final String DECODE_SAMPLER = "const room = window[arguments[0]];"
			+ "const sampler = { samples: [], last: {}, streams: {}, stop: false, trigger: -1, error: '' };"
			+ "window.decodeSampler = sampler;"
			+ "let first = true;"
			+ "const tick = async () => {"
			+ "  if (sampler.stop) return;"
			+ "  try {"
			+ "    const pcManager = room.localParticipant.engine.pcManager;"
			+ "    const stats = await (pcManager.subscriber || pcManager.publisher)._pc.getStats();" // no subscriber with a single peer connection
			+ "    const now = performance.now();"
			+ "    const codecs = {};"
			+ "    stats.forEach(r => { if (r.type === 'codec') codecs[r.id] = r.mimeType; });"
			+ "    stats.forEach(r => {"
			+ "      if (r.type !== 'inbound-rtp' || r.kind !== 'video') return;"
			+ "      const stream = sampler.streams[r.id] || (sampler.streams[r.id] = { seen: first ? -1 : now, packets: first ? -1 : 0 });"
			+ "      if (stream.packets === 0 && (r.packetsReceived || 0) > 0) stream.packets = now;"
			+ "      const frames = r.framesDecoded || 0;"
			+ "      const previous = sampler.last[r.id];"
			+ "      if (!first && previous !== frames) {"
			+ "        sampler.samples.push([now, r.id, codecs[r.codecId] || '', frames, previous === undefined ? -1 : previous]);"
			+ "      }"
			+ "      sampler.last[r.id] = frames;"
			+ "    });"
			+ "    first = false;"
			+ "  } catch (e) { sampler.error = String(e); }"
			+ "  setTimeout(tick, 20);"
			+ "};"
			+ "tick();";

	/**
	 * How long the first Chrome subscriber goes without decoded frames when a
	 * Firefox subscriber makes the publisher regress to its VP8 backup codec
	 * (default policy). Pion switches a browser subscriber to VP8 in place, while
	 * mediasoup renews its subscription. The gap is the longest time between two
	 * frames decoded by the Chrome subscriber after the Firefox one connects, read
	 * from its own stats (DECODE_SAMPLER)
	 */
	@Test
	@DisplayName("Backup codec regression gap")
	void backupCodecRegressionGapTest() throws Exception {
		log.info("Backup codec regression gap");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, null, null, null);
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1");

		final JavascriptExecutor js = (JavascriptExecutor) chromeUser.getDriver();
		js.executeScript(DECODE_SAMPLER, "room_1");
		// Normal intervals between decoded frames, for comparison
		Thread.sleep(3000);

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addSubscriber(firefoxUser, false);
		js.executeScript("window.decodeSampler.trigger = performance.now();");
		firefoxUser.getDriver().findElement(By.className("connect-btn")).click();
		firefoxUser.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8");
		Thread.sleep(3000);

		@SuppressWarnings("unchecked")
		final Map<String, Object> sampler = (Map<String, Object>) js
				.executeScript("window.decodeSampler.stop = true; return window.decodeSampler;");
		Assertions.assertEquals("", sampler.get("error"), "The decode sampler failed");
		final double trigger = ((Number) sampler.get("trigger")).doubleValue();

		// Every sample in which a stream decoded frames: [time, codec, stream id]
		final List<Object[]> decodes = new ArrayList<>();
		for (Object entry : (List<?>) sampler.get("samples")) {
			final List<?> sample = (List<?>) entry;
			final long frames = ((Number) sample.get(3)).longValue();
			final long previous = ((Number) sample.get(4)).longValue();
			if (frames > Math.max(previous, 0)) {
				decodes.add(new Object[] { ((Number) sample.get(0)).doubleValue(), sample.get(2), sample.get(1) });
			}
		}
		// The gap is the longest interval between decoded frames from the trigger to
		// 1 s after the first VP8 frame: later intervals are not the switch's
		final double firstVp8 = decodes.stream().filter(d -> "video/VP8".equals(d[1])).mapToDouble(d -> (double) d[0])
				.min().orElse(Double.MAX_VALUE);
		Assertions.assertTrue(decodes.stream().anyMatch(d -> "video/AV1".equals(d[1]) && (double) d[0] < firstVp8),
				"The Chrome subscriber decoded no AV1 before VP8");
		Assertions.assertNotEquals(Double.MAX_VALUE, firstVp8, "The Chrome subscriber decoded no VP8");
		double gap = -1, gapStart = 0, gapEnd = 0, before = 0;
		String codecBefore = null, codecAfter = null;
		for (int i = 1; i < decodes.size(); i++) {
			final double start = (double) decodes.get(i - 1)[0], end = (double) decodes.get(i)[0];
			if (end < trigger) {
				before = Math.max(before, end - start);
			} else if (end <= firstVp8 + 1000 && end - start > gap) {
				gap = end - start;
				gapStart = start;
				gapEnd = end;
				codecBefore = (String) decodes.get(i - 1)[1];
				codecAfter = (String) decodes.get(i)[1];
			}
		}
		// Per stream, times relative to the trigger: seen, first packets, first and last decode
		final List<String> streams = new ArrayList<>();
		@SuppressWarnings("unchecked")
		final Map<String, Map<String, Object>> seen = (Map<String, Map<String, Object>>) sampler.get("streams");
		for (Entry<String, Map<String, Object>> stream : seen.entrySet()) {
			final List<Object[]> own = decodes.stream().filter(d -> stream.getKey().equals(d[2])).toList();
			final double seenAt = ((Number) stream.getValue().get("seen")).doubleValue();
			final double packetsAt = ((Number) stream.getValue().get("packets")).doubleValue();
			streams.add((own.isEmpty() ? "?" : own.get(0)[1]) + " seen " + (seenAt < 0 ? "before" : Math.round(seenAt - trigger))
					+ ", packets " + (packetsAt < 0 ? "before" : packetsAt == 0 ? "never" : Math.round(packetsAt - trigger))
					+ ", decoded " + (own.isEmpty() ? "never"
							: Math.round((double) own.get(0)[0] - trigger) + ".." + Math.round((double) own.get(own.size() - 1)[0] - trigger)));
		}
		log.info(
				"Regression gap: {} ms without decoded frames ({} -> {}), from {} ms to {} ms after the Firefox subscriber connected. "
						+ "Longest interval before: {} ms. Streams (ms after the trigger): {}",
				Math.round(gap), codecBefore, codecAfter, Math.round(gapStart - trigger), Math.round(gapEnd - trigger),
				Math.round(before), streams);
		// About 1.1 s with both engines (2026-11-09), most of it waiting for a VP8
		// keyframe: mediasoup's renewed subscription adds about 60 ms to Pion's
		// in-place switch
		Assertions.assertTrue(gap < 3000, "The Chrome subscriber decoded no frame for " + Math.round(gap)
				+ " ms while switching from AV1 to VP8");

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * The events a subscriber gets when the publisher regresses to its backup codec
	 * depend on the RTC engine, and this test pins both flows. With Pion the first
	 * Chrome subscriber switches from AV1 to VP8 in place, without any event. With
	 * mediasoup its subscription is renewed: the track is unsubscribed and
	 * subscribed again, with a new MediaStreamTrack and video element. If mediasoup
	 * ever switches in place too, this test fails, and its expectation must change
	 */
	@Test
	@DisplayName("Backup codec regression events")
	void backupCodecRegressionEventsTest() throws Exception {
		final String engine = System.getProperty("OPENVIDU_RTC_ENGINE");
		Assumptions.assumeTrue("mediasoup".equals(engine) || "pion".equals(engine),
				"The expected events depend on the RTC engine: run with -DOPENVIDU_RTC_ENGINE=mediasoup or pion");
		log.info("Backup codec regression events");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, null, null, null);
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1");

		// Events of the Chrome subscriber (testapp instance 1) counted from here on
		final List<String> events = List.of("trackUnsubscribed-ParticipantEvent", "trackUnsubscribed-RoomEvent",
				"trackSubscribed-ParticipantEvent", "trackSubscribed-RoomEvent",
				"trackSubscriptionStatusChanged-ParticipantEvent", "trackSubscriptionStatusChanged-RoomEvent",
				"elementDetached-TrackEvent", "ended-TrackEvent", "elementAttached-TrackEvent",
				"videoPlaybackStarted-TrackEvent");
		final Map<String, Integer> before = new LinkedHashMap<>();
		events.forEach(e -> before.put(e, chromeUser.getEventManager().getNumEvents(1, e).get()));

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addSubscriber(firefoxUser, false);
		firefoxUser.getDriver().findElement(By.className("connect-btn")).click();
		firefoxUser.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8");
		// The last events of the switch (videoPlaybackStarted) come after the first
		// VP8 frame; with Pion this is how long nothing must happen
		Thread.sleep(3000);

		final Map<String, Integer> during = new LinkedHashMap<>();
		events.forEach(e -> during.put(e, chromeUser.getEventManager().getNumEvents(1, e).get() - before.get(e)));
		final Map<String, Integer> expected = new LinkedHashMap<>();
		if ("mediasoup".equals(engine)) {
			// Unsubscribed (status desired), then subscribed again (status subscribed)
			events.forEach(e -> expected.put(e, e.startsWith("trackSubscriptionStatusChanged") ? 2 : 1));
		} else {
			events.forEach(e -> expected.put(e, 0));
		}
		Assertions.assertEquals(expected, during,
				"Events of the Chrome subscriber while the publisher regresses from AV1 to VP8 with " + engine);

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * The subscribers are in the room before the publisher: the Firefox one is
	 * subscribed when the track is published, before the backup codec exists, so
	 * its first offer carries no Consumer at all
	 */
	@Test
	@DisplayName("Backup codec subscribers before the publisher")
	void backupCodecSubscribersBeforePublisherTest() throws Exception {
		log.info("Backup codec subscribers before the publisher");
		backupCodecSubscribersBeforePublisherTest(null, "video/VP8");
	}

	/**
	 * Same as {@link #backupCodecSubscribersBeforePublisherTest()}, with the
	 * SIMULCAST policy
	 */
	@Test
	@DisplayName("Backup codec subscribers before the publisher SIMULCAST policy")
	void backupCodecSubscribersBeforePublisherSimulcastPolicyTest() throws Exception {
		log.info("Backup codec subscribers before the publisher SIMULCAST policy");
		backupCodecSubscribersBeforePublisherTest("SIMULCAST", "video/AV1");
	}

	private void backupCodecSubscribersBeforePublisherTest(String policy, String chromeCodecAfter) throws Exception {
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addSubscriber(chromeUser, false);
		this.connectInstance(chromeUser, 0);
		chromeUser.getEventManager().waitUntilEventReaches(0, "connected", "RoomEvent", 1);
		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, false);
		this.connectInstance(firefoxUser, 0);
		firefoxUser.getEventManager().waitUntilEventReaches(0, "connected", "RoomEvent", 1);

		final int publisher = this.addBackupCodecPublisher(chromeUser, policy, null, null);
		this.connectInstance(chromeUser, publisher);
		chromeUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 1);
		firefoxUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 1);
		this.assertBackupCodecTrackCodecs("vp8");
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(chromeUser, 0, chromeCodecAfter);

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * With the default policy, PREFER_REGRESSION, LiveKit only regresses rooms with
	 * fewer participants than video.codec_regression_threshold (5 by default):
	 * with 6 participants the publisher sends both codecs, and the Chrome
	 * subscribers keep AV1 while the Firefox one receives VP8
	 */
	@Test
	@DisplayName("Backup codec default policy above the regression threshold")
	void backupCodecDefaultPolicyAboveRegressionThresholdTest() throws Exception {
		log.info("Backup codec default policy above the regression threshold");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, null, null, new int[] { 640, 360 });
		for (int i = 1; i <= 4; i++) {
			this.addSubscriber(chromeUser, false);
		}
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		for (int i = 1; i <= 4; i++) {
			chromeUser.getEventManager().waitUntilEventReaches(i, "trackSubscribed", "ParticipantEvent", 1);
		}
		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, false);
		this.connectInstance(firefoxUser, 0);
		firefoxUser.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");
		// Long enough for a regression to happen, were it going to
		Thread.sleep(5000);
		for (int i = 1; i <= 4; i++) {
			this.waitUntilSubscriberDecodes(chromeUser, i, "video/AV1");
		}

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 5);
	}

	/**
	 * Subscriptions renewed by the subscribers themselves: the Firefox one
	 * unsubscribes from the track and subscribes again three times, receiving the
	 * backup codec each time (with the SIMULCAST policy dynacast stops the backup
	 * codec while nobody receives it), and the Chrome one once
	 */
	@Test
	@DisplayName("Backup codec toggle subscription SIMULCAST policy")
	void backupCodecToggleSubscriptionSimulcastPolicyTest() throws Exception {
		log.info("Backup codec toggle subscription SIMULCAST policy");
		backupCodecToggleSubscriptionTest("SIMULCAST", "video/AV1");
	}

	/**
	 * Same as {@link #backupCodecToggleSubscriptionSimulcastPolicyTest()}, with the
	 * default policy, after the regression
	 */
	@Test
	@DisplayName("Backup codec toggle subscription default policy")
	void backupCodecToggleSubscriptionDefaultPolicyTest() throws Exception {
		log.info("Backup codec toggle subscription default policy");
		backupCodecToggleSubscriptionTest(null, "video/VP8");
	}

	private void backupCodecToggleSubscriptionTest(String policy, String chromeCodecAfter) throws Exception {
		BackupCodecRoom room = this.joinBackupCodecRoom(policy, chromeCodecAfter);
		for (int i = 1; i <= 3; i++) {
			this.toggleVideoSubscription(room.firefoxUser, 0, i);
			this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
		}
		this.toggleVideoSubscription(room.chromeUser, 1, 1);
		this.waitUntilSubscriberDecodes(room.chromeUser, 1, chromeCodecAfter);
		this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
		room.leave();
	}

	/**
	 * The publisher mutes and unmutes its camera twice: every subscriber decodes
	 * its codec again each time
	 */
	@Test
	@DisplayName("Backup codec publisher mute SIMULCAST policy")
	void backupCodecPublisherMuteSimulcastPolicyTest() throws Exception {
		log.info("Backup codec publisher mute SIMULCAST policy");
		backupCodecPublisherMuteTest("SIMULCAST", "video/AV1");
	}

	/**
	 * Same as {@link #backupCodecPublisherMuteSimulcastPolicyTest()}, with the
	 * default policy, after the regression
	 */
	@Test
	@DisplayName("Backup codec publisher mute default policy")
	void backupCodecPublisherMuteDefaultPolicyTest() throws Exception {
		log.info("Backup codec publisher mute default policy");
		backupCodecPublisherMuteTest(null, "video/VP8");
	}

	private void backupCodecPublisherMuteTest(String policy, String chromeCodecAfter) throws Exception {
		BackupCodecRoom room = this.joinBackupCodecRoom(policy, chromeCodecAfter);
		for (int i = 1; i <= 2; i++) {
			room.chromeUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .mute-unmute-video"))
					.sendKeys(Keys.ENTER);
			room.firefoxUser.getEventManager().waitUntilEventReaches(0, "trackMuted", "ParticipantEvent", i);
			room.chromeUser.getEventManager().waitUntilEventReaches(1, "trackMuted", "ParticipantEvent", i);
			Thread.sleep(2000);
			room.chromeUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .mute-unmute-video"))
					.sendKeys(Keys.ENTER);
			room.firefoxUser.getEventManager().waitUntilEventReaches(0, "trackUnmuted", "ParticipantEvent", i);
			room.chromeUser.getEventManager().waitUntilEventReaches(1, "trackUnmuted", "ParticipantEvent", i);
			this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
			this.waitUntilSubscriberDecodes(room.chromeUser, 1, chromeCodecAfter);
		}
		room.leave();
	}

	/**
	 * The publisher unpublishes its camera and publishes a new one, twice: each new
	 * track starts again with AV1 only, so the Firefox subscriber makes the
	 * publisher send the backup codec of each new track, and with the default
	 * policy the Chrome subscriber regresses again
	 */
	@Test
	@DisplayName("Backup codec republish")
	void backupCodecRepublishTest() throws Exception {
		log.info("Backup codec republish");
		BackupCodecRoom room = this.joinBackupCodecRoom(null, "video/VP8");
		for (int i = 1; i <= 2; i++) {
			this.unpublishCamera(room.chromeUser, 0, i);
			room.firefoxUser.getEventManager().waitUntilEventReaches(0, "trackUnsubscribed", "ParticipantEvent", i);
			room.chromeUser.getEventManager().waitUntilEventReaches(1, "trackUnsubscribed", "ParticipantEvent", i);
			this.publishCamera(room.chromeUser, 0, i + 1);
			room.firefoxUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", i + 1);
			room.chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", i + 1);
			this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
			this.waitUntilSubscriberDecodes(room.chromeUser, 1, "video/VP8");
			this.assertBackupCodecTrackCodecs("vp8");
		}
		room.leave();
	}

	/**
	 * Several Firefox subscribers: two join at once and wait together for the
	 * backup codec, and a third one joins once it exists
	 */
	@Test
	@DisplayName("Backup codec several Firefox subscribers")
	void backupCodecSeveralFirefoxSubscribersTest() throws Exception {
		log.info("Backup codec several Firefox subscribers");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, null, null, new int[] { 640, 360 });
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1");

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, false);
		this.addFirefoxSubscriber(firefoxUser, false);
		firefoxUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		for (int i = 0; i <= 1; i++) {
			firefoxUser.getEventManager().waitUntilEventReaches(i, "trackSubscribed", "ParticipantEvent", 1);
		}
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(firefoxUser, 1, "video/VP8");
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8");

		this.addFirefoxSubscriber(firefoxUser, false);
		this.connectInstance(firefoxUser, 2);
		firefoxUser.getEventManager().waitUntilEventReaches(2, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(firefoxUser, 2, "video/VP8");
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");

		gracefullyLeaveParticipants(firefoxUser, 3);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * Subscribers that reconnect: a resumed session (signal-reconnect) keeps the
	 * subscriptions, and a full reconnection renews them, for the Firefox
	 * subscriber of the backup codec and for the Chrome one
	 */
	@Test
	@DisplayName("Backup codec subscribers reconnect")
	void backupCodecSubscribersReconnectTest() throws Exception {
		log.info("Backup codec subscribers reconnect");
		BackupCodecRoom room = this.joinBackupCodecRoom(null, "video/VP8");
		this.simulateScenario(room.firefoxUser, 0, "signal-reconnect", 1);
		this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
		this.simulateScenario(room.firefoxUser, 0, "full-reconnect", 2);
		this.waitUntilClientDecodes(room.firefoxUser, 0, "CHROME_PUBLISHER", "video/VP8");
		this.simulateScenario(room.chromeUser, 1, "signal-reconnect", 1);
		this.waitUntilSubscriberDecodes(room.chromeUser, 1, "video/VP8");
		this.simulateScenario(room.chromeUser, 1, "full-reconnect", 2);
		this.waitUntilClientDecodes(room.chromeUser, 1, "CHROME_PUBLISHER", "video/VP8");
		this.waitUntilClientDecodes(room.firefoxUser, 0, "CHROME_PUBLISHER", "video/VP8");
		room.leave();
	}

	/**
	 * A publisher that reconnects: a resumed session (signal-reconnect) keeps its
	 * tracks, and a full reconnection publishes them again, so the Firefox
	 * subscriber makes it send the backup codec of the new track
	 */
	@Test
	@DisplayName("Backup codec publisher reconnects")
	void backupCodecPublisherReconnectsTest() throws Exception {
		log.info("Backup codec publisher reconnects");
		BackupCodecRoom room = this.joinBackupCodecRoom("SIMULCAST", "video/AV1");
		this.simulateScenario(room.chromeUser, 0, "signal-reconnect", 1);
		this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(room.chromeUser, 1, "video/AV1");
		this.simulateScenario(room.chromeUser, 0, "full-reconnect", 2);
		room.firefoxUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 2);
		room.chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 2);
		this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(room.chromeUser, 1, "video/AV1");
		room.leave();
	}

	/**
	 * A screen share in AV1 with livekit-client's defaults: two simulcast streams
	 * of L1T3 AV1, a LOW and a MEDIUM layer, and its backup codec as a single
	 * layer, which the Firefox subscriber receives, as do the Chrome ones after the
	 * regression. Before openvidu-livekit's fix, the VP8 backup had the two layers
	 * of the track with no spatial layers until it was published, so the HIGH
	 * quality of the Firefox subscriber came out as no quality at all, the
	 * publisher was never asked for the backup and Firefox got no video
	 */
	@Test
	@DisplayName("Backup codec screen share")
	void backupCodecScreenShareTest() throws Exception {
		log.info("Backup codec screen share");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, null, null, null);
		// No camera: the screen is the only video track
		this.waitAndClick(chromeUser, "#room-options-btn-0");
		chromeUser.getDriver().findElement(By.id("video-capture-false")).click();
		this.waitAndClick(chromeUser, "#close-dialog-btn");
		Thread.sleep(300);
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(0, "connected", "RoomEvent", 1);
		this.waitAndClick(chromeUser, "#openvidu-instance-0 .add-screen-btn");
		chromeUser.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 1);
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.assertBackupCodecTrackCodecs("vp8");
		final SimulcastCodecInfo av1 = this.getPublishedVideoTrackInfo("TestRoom", "CHROME_PUBLISHER").getCodecs(0);
		Assertions.assertEquals(VideoLayer.Mode.ONE_SPATIAL_LAYER_PER_STREAM, av1.getVideoLayerMode(),
				"The AV1 screen share goes out as simulcast, one stream per layer");
		Assertions.assertEquals(2, av1.getLayersCount(), "Layers of the AV1 screen share");
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1");

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, false);
		this.connectInstance(firefoxUser, 0);
		firefoxUser.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8");

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * Two cameras published in AV1 with a backup codec each: the Firefox subscriber
	 * receives both backup codecs, and the Chrome one keeps both in AV1
	 */
	@Test
	@DisplayName("Backup codec two tracks")
	void backupCodecTwoTracksTest() throws Exception {
		log.info("Backup codec two tracks");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, "SIMULCAST", null, new int[] { 640, 360 });
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.publishCamera(chromeUser, 0, 2);
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 2);

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, false);
		this.connectInstance(firefoxUser, 0);
		firefoxUser.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 2);
		for (int track = 0; track <= 1; track++) {
			this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8", track);
			this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1", track);
		}

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * A Firefox subscriber with adaptive stream: the size of its video element
	 * selects the layer of the backup codec it receives
	 */
	@Test
	@DisplayName("Backup codec adaptive stream")
	void backupCodecAdaptiveStreamTest() throws Exception {
		log.info("Backup codec adaptive stream");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, "SIMULCAST", null, null);
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, true);
		this.connectInstance(firefoxUser, 0);
		firefoxUser.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");
		final WebElement video = firefoxUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		this.changeElementSize(firefoxUser, video, 80, 45);
		final int lowestWidth = this.waitUntilSubscriberFrameWidthSettles(firefoxUser, video);
		this.changeElementSize(firefoxUser, video, 1600, 900);
		this.waitUntilSubscriberFrameWidthAtLeast(firefoxUser, video, 3 * lowestWidth);
		this.waitUntilSubscriberFramesDecodedIncrease(firefoxUser, video);

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * Firefox subscribers that leave right after joining, before or while the
	 * publisher starts sending the backup codec, three times: a Firefox subscriber
	 * joining afterwards still receives the backup codec, and the Chrome one its
	 * codec
	 */
	@Test
	@DisplayName("Backup codec subscribers leaving early")
	void backupCodecSubscribersLeavingEarlyTest() throws Exception {
		log.info("Backup codec subscribers leaving early");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, null, null, null);
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1");

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, false);
		for (int i = 1; i <= 3; i++) {
			this.connectInstance(firefoxUser, 0);
			firefoxUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", i);
			firefoxUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .disconnect-btn"))
					.sendKeys(Keys.ENTER);
			firefoxUser.getEventManager().waitUntilEventReaches(0, "disconnected", "RoomEvent", i);
		}
		this.connectInstance(firefoxUser, 0);
		firefoxUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 4);
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8");

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * A backup codec on a single peer connection, which is how the testapp joins.
	 * Checks as well that every participant did join that way, through /rtc/v1,
	 * with both engines: a server that answered it with a 404 would leave the
	 * whole class running with two peer connections without anything noticing
	 */
	@Test
	@DisplayName("Backup codec single peer connection")
	void backupCodecSinglePeerConnectionTest() throws Exception {
		log.info("Backup codec single peer connection");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, null, null, null);
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.assertBackupCodecTrackCodecs("vp8");
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1");

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, false);
		this.connectInstance(firefoxUser, 0);
		firefoxUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/VP8");
		this.waitUntilSubscriberSwitchesBackupCodecLayers(firefoxUser, 0);
		this.assertPeerConnections(chromeUser, 0, true);
		this.assertPeerConnections(chromeUser, 1, true);
		this.assertPeerConnections(firefoxUser, 0, true);

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * SIMULCAST policy, so the publisher sends both codecs: dynacast stops each
	 * codec once its last subscriber leaves and starts it again for the next one.
	 * When the Firefox subscriber leaves, the publisher stops sending VP8 while the
	 * Chrome subscriber keeps AV1, and a Firefox subscriber joining afterwards
	 * receives VP8 from the Producer that had stopped. Then the same with the
	 * Chrome subscriber and AV1
	 */
	@Test
	@DisplayName("Backup codec dynacast stops and resumes each codec")
	void backupCodecDynacastResumesEachCodecTest() throws Exception {
		log.info("Backup codec dynacast stops and resumes each codec");
		BackupCodecRoom room = this.joinBackupCodecRoom("SIMULCAST", "video/AV1");
		this.waitUntilPublisherSendsCodec(room.chromeUser, 0, "video/VP8", true);
		this.waitUntilPublisherSendsCodec(room.chromeUser, 0, "video/AV1", true);

		room.firefoxUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .disconnect-btn"))
				.sendKeys(Keys.ENTER);
		room.firefoxUser.getEventManager().waitUntilEventReaches(0, "disconnected", "RoomEvent", 1);
		this.waitUntilPublisherSendsCodec(room.chromeUser, 0, "video/VP8", false);
		this.waitUntilSubscriberDecodes(room.chromeUser, 1, "video/AV1");
		this.connectInstance(room.firefoxUser, 0);
		room.firefoxUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 2);
		this.waitUntilPublisherSendsCodec(room.chromeUser, 0, "video/VP8", true);
		this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberSwitchesBackupCodecLayers(room.firefoxUser, 0);

		room.chromeUser.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .disconnect-btn"))
				.sendKeys(Keys.ENTER);
		room.chromeUser.getEventManager().waitUntilEventReaches(1, "disconnected", "RoomEvent", 1);
		this.waitUntilPublisherSendsCodec(room.chromeUser, 0, "video/AV1", false);
		this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
		this.connectInstance(room.chromeUser, 1);
		room.chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 2);
		this.waitUntilPublisherSendsCodec(room.chromeUser, 0, "video/AV1", true);
		this.waitUntilSubscriberDecodes(room.chromeUser, 1, "video/AV1");
		this.waitUntilSubscriberDecodes(room.firefoxUser, 0, "video/VP8");
		room.leave();
	}

	/**
	 * Six Firefox subscribers join at once, the most the evaluation mode allows
	 * next to the publisher and a Chrome subscriber: their subscriptions wait
	 * together for the backup codec, and the server binds them all when it
	 * arrives. The Chrome subscriber keeps AV1 throughout (SIMULCAST policy)
	 */
	@Test
	@DisplayName("Backup codec six Firefox subscribers at once")
	void backupCodecSixFirefoxSubscribersAtOnceTest() throws Exception {
		log.info("Backup codec six Firefox subscribers at once");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, "SIMULCAST", null, new int[] { 640, 360 });
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1");

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		final int firefoxSubscribers = 6;
		for (int i = 0; i < firefoxSubscribers; i++) {
			this.addFirefoxSubscriber(firefoxUser, false);
		}
		firefoxUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		for (int i = 0; i < firefoxSubscribers; i++) {
			firefoxUser.getEventManager().waitUntilEventReaches(i, "trackSubscribed", "ParticipantEvent", 1);
		}
		for (int i = 0; i < firefoxSubscribers; i++) {
			this.waitUntilSubscriberDecodes(firefoxUser, i, "video/VP8");
		}
		this.waitUntilSubscriberDecodes(chromeUser, 1, "video/AV1");

		gracefullyLeaveParticipants(firefoxUser, firefoxSubscribers);
		gracefullyLeaveParticipants(chromeUser, 2);
	}

	/**
	 * A Chrome subscriber that cannot decode AV1 and that no client configuration
	 * rule describes, like a native client built without an AV1 decoder: the
	 * testapp renames AV1 in every offer its subscriber receives, so Chrome
	 * answers without AV1 as such a client would. Its first subscription is to
	 * the AV1 track: it must receive the VP8 backup, while the other Chrome
	 * subscriber ends up with chromeCodecAfter
	 */
	@Test
	@DisplayName("Backup codec subscriber without AV1 SIMULCAST policy")
	void backupCodecSubscriberWithoutAV1SimulcastPolicyTest() throws Exception {
		log.info("Backup codec subscriber without AV1 SIMULCAST policy");
		backupCodecSubscriberWithoutCodecTest("SIMULCAST", "av1", "video/AV1");
	}

	/**
	 * Same as {@link #backupCodecSubscriberWithoutAV1SimulcastPolicyTest()}, with
	 * the default policy, so the other Chrome subscriber regresses to VP8
	 */
	@Test
	@DisplayName("Backup codec subscriber without AV1 default policy")
	void backupCodecSubscriberWithoutAV1DefaultPolicyTest() throws Exception {
		log.info("Backup codec subscriber without AV1 default policy");
		backupCodecSubscriberWithoutCodecTest(null, "av1", "video/VP8");
	}

	/**
	 * Same as {@link #backupCodecSubscriberWithoutAV1SimulcastPolicyTest()} with a
	 * VP9 SVC track and a subscriber that cannot decode VP9: every browser decodes
	 * VP9, so this is the only way to make a VP9 track need its backup codec
	 */
	@Test
	@DisplayName("Backup codec VP9 subscriber without VP9")
	void backupCodecVP9SubscriberWithoutVP9Test() throws Exception {
		log.info("Backup codec VP9 subscriber without VP9");
		backupCodecSubscriberWithoutCodecTest("SIMULCAST", "vp9", "video/VP9");
	}

	/**
	 * Same as {@link #backupCodecVP9SubscriberWithoutVP9Test()} with the VP9
	 * camera in two spatial layers (L2T3_KEY), which livekit-client describes as a
	 * MEDIUM and a LOW layer. The VP8 backup gets those two layers, and LiveKit
	 * gives them their spatial layers only once the backup is published: before
	 * openvidu-livekit's fix, the HIGH quality of the subscriber without VP9 came
	 * out as no quality at all, the publisher was never asked for the backup and
	 * that subscriber got no video
	 */
	@Test
	@DisplayName("Backup codec VP9 two spatial layers subscriber without VP9")
	void backupCodecVP9TwoSpatialLayersSubscriberWithoutVP9Test() throws Exception {
		log.info("Backup codec VP9 two spatial layers subscriber without VP9");
		backupCodecSubscriberWithoutCodecTest("SIMULCAST", "vp9", "L2T3_KEY", "video/VP9");
	}

	/**
	 * A Chrome publisher sends codec ("av1" or "vp9") in L3T3_KEY with a VP8
	 * backup and the given policy; a Chrome subscriber receives codec. Then a
	 * Chrome subscriber whose testapp renames codec in every offer it receives (or
	 * leaves it out of the offers it makes, with a single peer connection)
	 * subscribes: it must receive VP8, and the first subscriber end up with
	 * chromeCodecAfter
	 */
	private void backupCodecSubscriberWithoutCodecTest(String policy, String codec, String chromeCodecAfter)
			throws Exception {
		this.backupCodecSubscriberWithoutCodecTest(policy, codec, "L3T3_KEY", chromeCodecAfter);
	}

	/**
	 * Same as
	 * {@link #backupCodecSubscriberWithoutCodecTest(String, String, String)} with
	 * codec in the given SVC scalability mode: the track must have one layer per
	 * spatial layer of that mode
	 */
	private void backupCodecSubscriberWithoutCodecTest(String policy, String codec, String scalabilityMode,
			String chromeCodecAfter) throws Exception {
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, policy, null, null, codec, scalabilityMode);
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.assertBackupCodecTrackCodecs(codec, "vp8");
		Assertions.assertEquals(Character.getNumericValue(scalabilityMode.charAt(1)),
				this.getPublishedVideoTrackInfo("TestRoom", "CHROME_PUBLISHER").getCodecs(0).getLayersCount(),
				"Layers of the " + codec + " track published in " + scalabilityMode);
		this.waitUntilSubscriberDecodes(chromeUser, 1, mimeOf(codec));

		this.addSubscriber(chromeUser, false);
		final int without = 2;
		this.waitAndClick(chromeUser, "#room-options-btn-" + without);
		this.waitAndClick(chromeUser, "#room-subscriberRejects" + codec.toUpperCase());
		this.waitAndClick(chromeUser, "#close-dialog-btn");
		Thread.sleep(300);
		this.connectInstance(chromeUser, without);
		chromeUser.getEventManager().waitUntilEventReaches(without, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(chromeUser, without, "video/VP8");
		this.waitUntilSubscriberDecodes(chromeUser, 1, chromeCodecAfter);
		final Number renamedOffers = (Number) ((JavascriptExecutor) chromeUser.getDriver())
				.executeScript("return window['rejectedCodecOffers_" + without + "'];");
		Assertions.assertTrue(renamedOffers != null && renamedOffers.intValue() > 0,
				"The testapp renamed " + codec + " in no offer of instance " + without + ": " + renamedOffers);

		gracefullyLeaveParticipants(chromeUser, 3);
	}

	/**
	 * Waits until the publisher of the testapp instance sends the given codec
	 * (bytesSent of its outbound-rtp streams grows), or stops sending it (bytesSent
	 * does not grow for 3 s)
	 */
	private void waitUntilPublisherSendsCodec(OpenViduTestappUser user, int instance, String codec, boolean sending)
			throws Exception {
		final String script = "const done = arguments[arguments.length - 1]; const mime = arguments[0].toLowerCase();"
				+ "const pc = window['room_" + instance + "'].engine.pcManager.publisher;"
				+ "const stats = pc && pc.getStats(); if (!stats) { done(-1); return; }"
				+ "stats.then(report => { let bytes = 0; report.forEach(s => {"
				+ "  if (s.type === 'outbound-rtp' && s.kind === 'video') { const c = report.get(s.codecId);"
				+ "    if (c && c.mimeType.toLowerCase() === mime) { bytes += s.bytesSent || 0; } } });"
				+ "  done(bytes); }).catch(() => done(-1));";
		final long deadline = System.currentTimeMillis() + 60000;
		long previous = -1;
		int unchanged = 0;
		while (System.currentTimeMillis() < deadline) {
			final long bytes = ((Number) ((JavascriptExecutor) user.getDriver()).executeAsyncScript(script, codec))
					.longValue();
			if (previous >= 0 && bytes >= 0) {
				if (sending && bytes > previous) {
					return;
				}
				unchanged = bytes == previous ? unchanged + 1 : 0;
				if (!sending && unchanged >= 3) {
					return;
				}
			}
			previous = bytes;
			Thread.sleep(1000);
		}
		Assertions.fail("The publisher of testapp instance " + instance + (sending ? " does not send " : " keeps sending ")
				+ codec + " (bytesSent " + previous + ")");
	}

	/**
	 * The publisher, a Chrome subscriber and a Firefox subscriber of a backup codec
	 * room, once every subscriber receives its codec: the Firefox one the VP8
	 * backup, the Chrome one chromeCodec.
	 */
	private class BackupCodecRoom {
		final OpenViduTestappUser chromeUser;
		final OpenViduTestappUser firefoxUser;

		BackupCodecRoom(OpenViduTestappUser chromeUser, OpenViduTestappUser firefoxUser) {
			this.chromeUser = chromeUser;
			this.firefoxUser = firefoxUser;
		}

		void leave() throws Exception {
			gracefullyLeaveParticipants(firefoxUser, 1);
			gracefullyLeaveParticipants(chromeUser, 2);
		}
	}

	private BackupCodecRoom joinBackupCodecRoom(String policy, String chromeCodec) throws Exception {
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addBackupCodecPublisher(chromeUser, policy, null, null);
		this.addSubscriber(chromeUser, false);
		chromeUser.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		chromeUser.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, false);
		this.connectInstance(firefoxUser, 0);
		firefoxUser.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes(firefoxUser, 0, "video/VP8");
		this.waitUntilSubscriberDecodes(chromeUser, 1, chromeCodec);
		return new BackupCodecRoom(chromeUser, firefoxUser);
	}

	/**
	 * Adds a Chrome instance named CHROME_PUBLISHER that publishes its camera in
	 * AV1 SVC (L3T3_KEY) with simulcast, dynacast and a backup codec: backupCodec
	 * ("vp8" or "h264"; null for livekit-client's default, VP8) with the given
	 * policy (null for the default one), at the given capture size (null for the
	 * default one). Returns the index of the instance.
	 */
	private int addBackupCodecPublisher(OpenViduTestappUser user, String policy, String backupCodec, int[] size)
			throws Exception {
		return this.addBackupCodecPublisher(user, policy, backupCodec, size, "av1");
	}

	/**
	 * Same as {@link #addBackupCodecPublisher(OpenViduTestappUser, String, String, int[])},
	 * publishing the camera in the given codec ("av1" or "vp9", both in L3T3_KEY)
	 */
	private int addBackupCodecPublisher(OpenViduTestappUser user, String policy, String backupCodec, int[] size,
			String codec) throws Exception {
		return this.addBackupCodecPublisher(user, policy, backupCodec, size, codec, "L3T3_KEY");
	}

	/**
	 * Same as
	 * {@link #addBackupCodecPublisher(OpenViduTestappUser, String, String, int[], String)},
	 * publishing the camera in the given SVC scalability mode
	 */
	private int addBackupCodecPublisher(OpenViduTestappUser user, String policy, String backupCodec, int[] size,
			String codec, String scalabilityMode) throws Exception {
		final int instance = user.getDriver().findElements(By.cssSelector("app-openvidu-instance")).size();
		this.addPublisher(user, false, true, true, false, false, true, size != null ? size[0] : null,
				size != null ? size[1] : null, scalabilityMode);
		WebElement participantNameInput = user.getDriver().findElement(By.id("participant-name-input-" + instance));
		participantNameInput.clear();
		participantNameInput.sendKeys("CHROME_PUBLISHER");
		this.forceCodec(user, instance, codec, false);
		if (policy != null || backupCodec != null) {
			this.waitAndClick(user, "#room-options-btn-" + instance);
			if (policy != null) {
				this.selectMatOption(user, "#trackPublish-backupCodecPolicy", policy);
			}
			if (backupCodec != null) {
				this.selectMatOption(user, "#trackPublish-backupCodecCodec", "backup-" + backupCodec);
			}
			this.waitAndClick(user, "#close-dialog-btn");
			Thread.sleep(300);
		}
		return instance;
	}

	/**
	 * Adds a subscriber-only instance named FIREFOX_SUBSCRIBER_<index>: the default
	 * names (TestParticipant<index>) repeat across browsers, and LiveKit closes a
	 * participant whose identity another one takes (DUPLICATE_IDENTITY). Returns
	 * the index of the instance.
	 */
	private int addFirefoxSubscriber(OpenViduTestappUser user, boolean adaptiveStream) throws Exception {
		final int instance = user.getDriver().findElements(By.cssSelector("app-openvidu-instance")).size();
		this.addSubscriber(user, adaptiveStream);
		WebElement participantNameInput = user.getDriver().findElement(By.id("participant-name-input-" + instance));
		participantNameInput.clear();
		participantNameInput.sendKeys("FIREFOX_SUBSCRIBER_" + instance);
		return instance;
	}

	/** The published track of CHROME_PUBLISHER has AV1 and then the backup codec. */
	private void assertBackupCodecTrackCodecs(String backupCodec) throws Exception {
		this.assertBackupCodecTrackCodecs("av1", backupCodec);
	}

	/** The published track of CHROME_PUBLISHER has codec and then the backup codec. */
	private void assertBackupCodecTrackCodecs(String codec, String backupCodec) throws Exception {
		Assertions.assertEquals(List.of("video/" + codec, "video/" + backupCodec),
				this.getPublishedVideoTrackInfo("TestRoom", "CHROME_PUBLISHER").getCodecsList().stream()
						.map(SimulcastCodecInfo::getMimeType).map(String::toLowerCase).toList(),
				"Codecs of the track published by Chrome");
	}

	private static String mimeOf(String codec) {
		return "video/" + codec.toUpperCase();
	}

	private Future<OpenViduTestappUser> setupBrowserInBackground(String browser) {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		Future<OpenViduTestappUser> setup = executor.submit(() -> setupBrowserAndConnectToOpenViduTestapp(browser));
		executor.shutdown();
		return setup;
	}

	private void connectInstance(OpenViduTestappUser user, int instance) {
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + instance + " .connect-btn"))
				.sendKeys(Keys.ENTER);
	}

	/**
	 * Unsubscribes the testapp instance from its remote video and subscribes it
	 * again, for the given time
	 */
	private void toggleVideoSubscription(OpenViduTestappUser user, int instance, int time) throws Exception {
		final By toggle = By.cssSelector("#openvidu-instance-" + instance + " .toggle-video-subscribed");
		user.getDriver().findElement(toggle).click();
		user.getEventManager().waitUntilEventReaches(instance, "trackUnsubscribed", "ParticipantEvent", time);
		user.getDriver().findElement(toggle).click();
		user.getEventManager().waitUntilEventReaches(instance, "trackSubscribed", "ParticipantEvent", time + 1);
	}

	/**
	 * Waits until the livekit-client Room of the testapp instance receives the
	 * first video track of the given remote participant with the given codec, and
	 * decodes it, reading the stats of the track from the client itself. After a
	 * full reconnection the testapp does not attach the new remote track to a
	 * video element (with both engines), so the video elements cannot tell.
	 */
	private void waitUntilClientDecodes(OpenViduTestappUser user, int instance, String identity, String codec)
			throws Exception {
		final String script = "const done = arguments[arguments.length - 1];"
				+ "const participant = window['room_" + instance + "'].remoteParticipants.get(arguments[0]);"
				+ "const publication = participant && [...participant.videoTrackPublications.values()][0];"
				+ "if (!publication || !publication.videoTrack) { done(null); return; }"
				+ "publication.videoTrack.getRTCStatsReport().then(report => {"
				+ "  let result = null;"
				+ "  report?.forEach(s => { if (s.type === 'inbound-rtp' && s.kind === 'video') {"
				+ "    const c = report.get(s.codecId); result = (c ? c.mimeType : '') + '|' + (s.framesDecoded || 0); } });"
				+ "  done(result);"
				+ "}).catch(() => done(null));";
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		String last = null;
		long firstFrames = -1;
		while (System.currentTimeMillis() < deadline) {
			last = (String) ((JavascriptExecutor) user.getDriver()).executeAsyncScript(script, identity);
			if (last != null && last.startsWith(codec + "|")) {
				long frames = Long.parseLong(last.substring(last.indexOf('|') + 1));
				if (firstFrames < 0) {
					firstFrames = frames;
				} else if (frames > firstFrames) {
					return;
				}
			}
			Thread.sleep(500);
		}
		Assertions.fail("Testapp instance " + instance + " should decode " + codec + " from " + identity
				+ ", last stats (codec|framesDecoded): " + last);
	}

	private void waitUntilSubscriberFrameWidthAtLeast(OpenViduTestappUser user, WebElement video, int width) {
		final JsonObject[] lastLayer = { new JsonObject() };
		this.waitUntilAux(user, video, () -> {
			lastLayer[0] = this.getSubscriberVideoLayer(user, video);
			long frameWidth = this.getLayerCounter(lastLayer[0], "frameWidth");
			return isStatPresent(frameWidth) && frameWidth >= width;
		}, () -> "Timeout waiting for a frame width of at least " + width + ". "
				+ describeSubscriberVideoLayer(lastLayer[0]));
	}

	/**
	 * The remote video of the given testapp instance, which receives the VP8
	 * backup codec, goes down to its lowest simulcast layer and back up to its top
	 * one. Going back up needs the subscriber's bandwidth estimation to reach the
	 * top layer again, which dynacast may have paused in the meantime. The widths
	 * are compared with each other: the server's TrackInfo gives the backup codec
	 * the layers of the primary one (AV1 SVC, 480/960/1920 for 1080p), while VP8
	 * simulcast sends 320/640/1920. Of three layers, the top one is at least three
	 * times as wide as the lowest one, the middle one twice.
	 */
	private void waitUntilSubscriberSwitchesBackupCodecLayers(OpenViduTestappUser user, int instance)
			throws Exception {
		final String instanceSelector = "#openvidu-instance-" + instance;
		final WebElement video = user.getDriver().findElement(By.cssSelector(instanceSelector + " video.remote"));
		this.selectSubscriberVideoQuality(user, instanceSelector, "LOW");
		final int lowestWidth = this.waitUntilSubscriberFrameWidthSettles(user, video);
		this.selectSubscriberVideoQuality(user, instanceSelector, "HIGH");
		this.waitUntilSubscriberFrameWidthAtLeast(user, video, 3 * lowestWidth);
		this.waitUntilSubscriberFramesDecodedIncrease(user, video);
	}

	/**
	 * Waits until the frame width of the remote video is the same in three samples
	 * in a row, a second apart, and returns it.
	 */
	private int waitUntilSubscriberFrameWidthSettles(OpenViduTestappUser user, WebElement video) throws Exception {
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		int width = -1;
		int samples = 0;
		while (samples < 3 && System.currentTimeMillis() < deadline) {
			Thread.sleep(1000);
			final int sample = this.getSubscriberVideoFrameWidth(user, video);
			samples = sample == width ? samples + 1 : 1;
			width = sample;
		}
		Assertions.assertEquals(3, samples, "Frame width of the remote video never settled, last one: " + width);
		return width;
	}

	/**
	 * OpenVidu/openvidu#1018: once a downlink limit is gone, the subscribers get
	 * the top layer back. Two participants in one bridged Chrome publish 720p
	 * simulcast video, without audio, and subscribe to each other, behind a single
	 * limit on the UDP that the browser receives: 1000 kbit/s for 30 s, then 500
	 * kbit/s for 30 s. With the mediasoup-worker from 3.32.0 to v3.32.2-openvidu5,
	 * the subscribers' videos stopped for good or stayed on a lower layer.
	 */
	@Test
	@DisplayName("Simulcast top layer back after a downlink limit")
	void simulcastTopLayerBackAfterDownlinkLimitTest() throws Exception {
		this.topLayerBackAfterDownlinkLimit(null);
	}

	/**
	 * Same, with VP9 or AV1 SVC (L3T3_KEY) instead of VP8 simulcast, which the
	 * mediasoup-worker forwards through another kind of Consumer. With
	 * v3.32.2-openvidu5, VP9 stayed on its lowest layer.
	 */
	@ParameterizedTest(name = "SVC {0} top layer back after a downlink limit")
	@CsvSource({ "vp9", "av1" })
	@OnlyMediasoup // Pion does not give the top layer back within 40 s
	void svcTopLayerBackAfterDownlinkLimitTest(String codec) throws Exception {
		this.topLayerBackAfterDownlinkLimit(codec);
	}

	// VP8 simulcast when svcCodec is null
	private void topLayerBackAfterDownlinkLimit(String svcCodec) throws Exception {
		OpenViduTestappUser user = setupNetemBrowserUser(prepareNetemBrowsers());
		final String roomName = "DownlinkLimit" + System.currentTimeMillis();
		for (int i = 0; i < 2; i++) {
			this.addPublisher(user, true, svcCodec == null, false, false, false, true, 1280, 720,
					svcCodec == null ? null : "L3T3_KEY");
			if (svcCodec != null) {
				this.forceCodec(user, i, svcCodec);
			}
			WebElement roomNameInput = user.getDriver().findElement(By.id("room-name-input-" + i));
			roomNameInput.clear();
			roomNameInput.sendKeys(roomName);
		}
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscribersDecode1280(user, 60, "before the limit");

		final String browser = getNetemContainerName(user);
		NetworkConditioner.limitInboundUdp(browser, 1000);
		Thread.sleep(30000);
		NetworkConditioner.limitInboundUdp(browser, 500);
		Thread.sleep(30000);
		final String limitStats = NetworkConditioner.limitInboundUdp(browser, 0);
		log.info("Downlink limit statistics: {}", limitStats);
		this.assertLimitCarriedMedia(limitStats, 60);

		this.waitUntilSubscribersDecode1280(user, 40, "after the limit");
	}

	// The SFU may lower the video before the queue of a limit overflows, so a limit
	// need not drop anything. What shows that the media went through it is the
	// packets it got: at least 10 a second, more than RTCP and STUN alone send and
	// less than a video sends on its lowest layer
	private void assertLimitCarriedMedia(String limitStats, int seconds) {
		final long packets = NetworkConditioner.impairedUdpPackets(limitStats);
		Assertions.assertTrue(packets >= 10L * seconds, "The limit got " + packets + " packets in " + seconds
				+ " s, so the media did not go through it: " + limitStats);
	}

	private void waitUntilSubscribersDecode1280(OpenViduTestappUser user, int seconds, String when)
			throws InterruptedException {
		final long start = System.currentTimeMillis();
		for (int i = 0; i < 2; i++) {
			this.waitUntilSubscriberDecodes1280(user, i, "TestParticipant" + i, start, seconds, when);
		}
	}

	// The remote video of the testapp instance decodes 1280x720 before start +
	// seconds
	private void waitUntilSubscriberDecodes1280(OpenViduTestappUser user, int instance, String name, long start,
			int seconds, String when) throws InterruptedException {
		final long deadline = start + seconds * 1000L;
		final WebElement video = user.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-" + instance + " video.remote"));
		JsonObject layer;
		boolean decodes1280;
		do {
			Thread.sleep(1000);
			layer = this.getSubscriberVideoLayer(user, video);
			decodes1280 = getLayerCounter(layer, "frameWidth") == 1280 && getLayerCounter(layer, "framesPerSecond") > 0;
		} while (!decodes1280 && System.currentTimeMillis() < deadline);
		Assertions.assertTrue(decodes1280, name + " did not decode 1280x720 within " + seconds + " s " + when + ". "
				+ describeSubscriberVideoLayer(layer));
		log.info("{} decodes 1280x720 {} s {}", name, (System.currentTimeMillis() - start) / 1000, when);
	}

	/**
	 * Retransmissions repair the video of a subscriber whose downlink loses
	 * packets. One bridged Chrome publishes a 640x480 video without simulcast, and
	 * another one subscribes to it twice, with a single peer connection and with
	 * two, and loses 5% of the UDP it receives for 30 s, retransmissions included.
	 * Each subscriber must ask for the lost packets (NACK), get them retransmitted,
	 * and keep decoding at least 80% of the frames it decoded before the loss,
	 * with 2 key frames at most. Without retransmissions a lost packet breaks its
	 * frame and every frame after it until the next key frame, which the
	 * subscriber has to ask for: with the retransmissions dropped as well, both
	 * subscribers decoded about 1 frame per second during the loss, with 6 or 7
	 * key frames. More loss would not prove more: on Pion, LiveKit takes repeated
	 * NACKs (over 8% of the packets within 2 s) as congestion and lowers its
	 * estimate of the subscriber's bandwidth, which can pause the video.
	 */
	@Test
	@DisplayName("Subscriber video repaired under downlink loss")
	void subscriberVideoRepairedUnderDownlinkLossTest() throws Exception {
		final String livekitUrl = prepareNetemBrowsers();
		final String roomName = "DownlinkLoss" + System.currentTimeMillis();
		final OpenViduTestappUser publisher = setupNetemBrowserUser(livekitUrl);
		this.addOnlyPublisherVideo(publisher, false, false, false);
		this.setParticipantAndRoomName(publisher, 0, "Publisher", roomName);
		final OpenViduTestappUser subscriber = setupNetemBrowserUser(livekitUrl);
		for (int i = 0; i < 2; i++) {
			this.addSubscriber(subscriber, false);
			this.setParticipantAndRoomName(subscriber, i, "Subscriber" + i, roomName);
		}
		this.disableSinglePeerConnection(subscriber, 1);
		publisher.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);
		subscriber.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		final WebElement[] videos = new WebElement[2];
		for (int i = 0; i < 2; i++) {
			subscriber.getEventManager().waitUntilEventReaches(i, "trackSubscribed", "ParticipantEvent", 1);
			this.assertPeerConnections(subscriber, i, i == 0);
			videos[i] = subscriber.getDriver().findElement(By.cssSelector("#openvidu-instance-" + i + " video.remote"));
			this.waitUntilSubscriberFramesPerSecondNotZero(subscriber, videos[i]);
		}

		final JsonObject[] before = this.sampleSubscriberVideos(subscriber, videos);
		Thread.sleep(10000);
		final JsonObject[] lossStart = this.sampleSubscriberVideos(subscriber, videos);
		final String browser = getNetemContainerName(subscriber);
		NetworkConditioner.loseInboundUdp(browser, 5);
		final JsonObject[] lossApplied = this.sampleSubscriberVideos(subscriber, videos);
		Thread.sleep(30000);
		final JsonObject[] lossEnd = this.sampleSubscriberVideos(subscriber, videos);
		final String lossStats = NetworkConditioner.loseInboundUdp(browser, 0);
		log.info("Downlink loss statistics: {}", lossStats);
		Assertions.assertTrue(lossStats.matches(".*dropped [1-9].*"),
				"The loss dropped no packet, so the media did not go through it: " + lossStats);

		final String[] summaries = new String[2];
		for (int i = 0; i < 2; i++) {
			summaries[i] = String.format(Locale.ROOT,
					"Subscriber with %s: %.1f fps decoded before the loss and %.1f during it. During it: %d packets"
							+ " received, %d lost (packetsLost counts the repaired ones too), %d NACKs, %d"
							+ " retransmissions received, %d key frames decoded, %d freezes (%.2f s). %s",
					i == 0 ? "a single peer connection" : "two peer connections",
					this.decodedFramesPerSecond(before[i], lossStart[i]),
					this.decodedFramesPerSecond(lossApplied[i], lossEnd[i]),
					this.layerDelta(lossApplied[i], lossEnd[i], "packetsReceived"),
					this.layerDelta(lossApplied[i], lossEnd[i], "packetsLost"),
					this.layerDelta(lossApplied[i], lossEnd[i], "nackCount"),
					this.layerDelta(lossApplied[i], lossEnd[i], "retransmittedPacketsReceived"),
					this.layerDelta(lossApplied[i], lossEnd[i], "keyFramesDecoded"),
					this.layerDelta(lossApplied[i], lossEnd[i], "freezeCount"),
					this.freezesDuration(lossEnd[i]) - this.freezesDuration(lossApplied[i]),
					describeSubscriberVideoLayer(lossEnd[i]));
			log.info(summaries[i]);
		}
		for (int i = 0; i < 2; i++) {
			Assertions.assertTrue(this.layerDelta(lossApplied[i], lossEnd[i], "packetsLost") > 0,
					"The loss did not reach this subscriber. " + summaries[i]);
			Assertions.assertTrue(this.layerDelta(lossApplied[i], lossEnd[i], "nackCount") > 0,
					"The subscriber asked for no retransmission. " + summaries[i]);
			Assertions.assertTrue(this.layerDelta(lossApplied[i], lossEnd[i], "retransmittedPacketsReceived") > 0,
					"The subscriber got no retransmission. " + summaries[i]);
			Assertions.assertTrue(this.layerDelta(lossApplied[i], lossEnd[i], "keyFramesDecoded") <= 2,
					"The subscriber needed key frames to recover from the loss. " + summaries[i]);
			Assertions.assertTrue(
					this.decodedFramesPerSecond(lossApplied[i], lossEnd[i]) >= 0.8
							* this.decodedFramesPerSecond(before[i], lossStart[i]),
					"The subscriber decoded less than 80% of the frames it decoded before the loss. " + summaries[i]);
		}
	}

	private double freezesDuration(JsonObject layer) {
		final JsonElement element = layer.get("totalFreezesDuration");
		return element == null || element.isJsonNull() ? 0 : element.getAsDouble();
	}

	/**
	 * A subscriber behind a limited downlink does not degrade the video of the
	 * others. One bridged Chrome publishes 720p simulcast video with dynacast and
	 * subscribes to it, and another one subscribes to it behind a limit of 500
	 * kbit/s on the UDP it receives, for 30 s. The limited subscriber must stop
	 * decoding 1280x720, and the other one keep decoding it meanwhile. Pion pauses
	 * the limited subscriber's video instead of giving it a lower layer: LiveKit
	 * takes the repeated NACKs as congestion and commits a channel capacity of 0.
	 */
	@Test
	@DisplayName("Limited subscriber does not degrade the others")
	void limitedSubscriberDoesNotDegradeOthersTest() throws Exception {
		final String livekitUrl = prepareNetemBrowsers();
		final String roomName = "LimitedSubscriber" + System.currentTimeMillis();
		final OpenViduTestappUser user = setupNetemBrowserUser(livekitUrl);
		this.addPublisher(user, false, true, true, false, false, true, 1280, 720, null);
		this.addSubscriber(user, false);
		final OpenViduTestappUser limited = setupNetemBrowserUser(livekitUrl);
		this.addSubscriber(limited, false);
		this.setParticipantAndRoomName(user, 0, "Publisher", roomName);
		this.setParticipantAndRoomName(user, 1, "Subscriber", roomName);
		this.setParticipantAndRoomName(limited, 0, "LimitedSubscriber", roomName);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		limited.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		limited.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 1);
		final long start = System.currentTimeMillis();
		this.waitUntilSubscriberDecodes1280(user, 1, "Subscriber", start, 60, "before the limit");
		this.waitUntilSubscriberDecodes1280(limited, 0, "LimitedSubscriber", start, 60, "before the limit");

		final WebElement video = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		final WebElement limitedVideo = limited.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		final String browser = getNetemContainerName(limited);
		final JsonObject limitStart = this.getSubscriberVideoLayer(user, video);
		NetworkConditioner.limitInboundUdp(browser, 500);
		final long limitEnd = System.currentTimeMillis() + 30000;
		final List<String> degraded = new ArrayList<>();
		int samples = 0;
		JsonObject layer = limitStart;
		while (System.currentTimeMillis() < limitEnd) {
			Thread.sleep(1000);
			layer = this.getSubscriberVideoLayer(user, video);
			samples++;
			if (getLayerCounter(layer, "frameWidth") != 1280 || getLayerCounter(layer, "framesPerSecond") <= 0) {
				degraded.add(describeStat(getLayerCounter(layer, "frameWidth")) + "@"
						+ describeStat(getLayerCounter(layer, "framesPerSecond")) + "fps");
			}
		}
		final JsonObject limitedLayer = this.getSubscriberVideoLayer(limited, limitedVideo);
		final String limitStats = NetworkConditioner.limitInboundUdp(browser, 0);
		log.info("Downlink limit statistics: {}", limitStats);
		this.assertLimitCarriedMedia(limitStats, 30);

		final String summary = "The other subscriber was degraded in " + degraded.size() + " of " + samples
				+ " samples " + degraded + ", decoding " + this.layerDelta(limitStart, layer, "framesDecoded")
				+ " frames (" + this.layerDelta(limitStart, layer, "keyFramesDecoded") + " key frames, "
				+ this.layerDelta(limitStart, layer, "freezeCount") + " freezes) during the limit. Limited subscriber: "
				+ describeSubscriberVideoLayer(limitedLayer);
		log.info(summary);
		Assertions.assertFalse(
				getLayerCounter(limitedLayer, "frameWidth") == 1280
						&& getLayerCounter(limitedLayer, "framesPerSecond") > 0,
				"The limited subscriber still decodes 1280x720, so the limit did not reach it. " + summary);
		Assertions.assertTrue(samples >= 15 && degraded.size() * 10 <= samples,
				"The other subscriber did not decode 1280x720 in more than 10% of the samples. " + summary);
	}

	/**
	 * The subscribers of a publisher whose uplink is limited follow it down, and
	 * get its top layer back once the limit is gone. One bridged Chrome publishes
	 * 720p simulcast video behind a limit of 500 kbit/s on the UDP it sends, for 30
	 * s, and another one subscribes to it. At the end of the limit the subscriber
	 * must be decoding a lower layer, and 1280x720 again within 60 s of its end.
	 */
	@Test
	@DisplayName("Simulcast publisher behind an uplink limit")
	void simulcastPublisherUplinkLimitTest() throws Exception {
		final String livekitUrl = prepareNetemBrowsers();
		final String roomName = "UplinkLimit" + System.currentTimeMillis();
		final OpenViduTestappUser publisher = setupNetemBrowserUser(livekitUrl);
		this.addPublisher(publisher, false, true, false, false, false, true, 1280, 720, null);
		this.setParticipantAndRoomName(publisher, 0, "Publisher", roomName);
		final OpenViduTestappUser subscriber = setupNetemBrowserUser(livekitUrl);
		this.addSubscriber(subscriber, false);
		this.setParticipantAndRoomName(subscriber, 0, "Subscriber", roomName);
		publisher.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);
		subscriber.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);
		subscriber.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberDecodes1280(subscriber, 0, "Subscriber", System.currentTimeMillis(), 60,
				"before the limit");

		final String browser = getNetemContainerName(publisher);
		NetworkConditioner.limitOutboundUdp(browser, 500);
		Thread.sleep(30000);
		final JsonObject layer = this.getSubscriberVideoLayer(subscriber,
				subscriber.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote")));
		final String limitStats = NetworkConditioner.limitOutboundUdp(browser, 0);
		final long limitEnd = System.currentTimeMillis();
		// Chrome's estimate backs off on the delay before the queue drops anything, so
		// the subscriber's lower layer is what shows that the media went through it
		log.info("Uplink limit statistics: {}", limitStats);
		log.info("Subscriber at the end of the limit: {}", describeSubscriberVideoLayer(layer));
		Assertions.assertTrue(
				getLayerCounter(layer, "frameWidth") < 1280 && getLayerCounter(layer, "framesPerSecond") > 0,
				"The subscriber was not decoding a lower layer at the end of the limit. "
						+ describeSubscriberVideoLayer(layer));
		this.waitUntilSubscriberDecodes1280(subscriber, 0, "Subscriber", limitEnd, 60, "after the limit");
	}

	/**
	 * The audio comes first on a downlink too short for it and every frame of the
	 * lowest video layer, whatever the codec of the video. One bridged Chrome
	 * publishes audio and 720p video, VP8 and H.264 in three simulcast layers, VP9
	 * and AV1 in L3T3_KEY SVC, and another one subscribes to them, with a single
	 * peer connection, behind a limit of 150 kbit/s on the media that the SFU sends
	 * it, for 50 s. The SFU may stop the video, or keep sending its lowest layer at
	 * a lower frame rate where it tells the temporal layers of the codec apart, which
	 * fits next to the audio. Either way, less than 5% of the audio played in the
	 * last 20 s of the limit may be concealment of lost or late packets. The first
	 * 30 s give the SFU time to lower the video and the queue of the limit time to
	 * drain, which took 6 to 20 s. The 5% leave room for the second or two of
	 * concealment that a video resumed or moved up behind the limit causes now and
	 * then, while a video that keeps every frame of its lowest layer conceals 28 to
	 * 55% of the audio. Then the limit is removed, and the subscriber must decode
	 * 1280x720 again within 40 s. What the subscriber receives behind the limit is
	 * logged second by second.
	 */
	@ParameterizedTest(name = "Audio first behind a downlink limit with {0}")
	@CsvSource({ "vp8", "h264", "vp9", "av1" })
	@OnlyMediasoup // LiveKit's allocator never pauses a video for lack of bandwidth by default
	void audioFirstBehindDownlinkLimitTest(String codec) throws Exception {
		final int limitSeconds = 50;
		final int settleSeconds = 30;
		final boolean svc = "vp9".equals(codec) || "av1".equals(codec);
		final String livekitUrl = prepareNetemBrowsers();
		final String roomName = "AudioFirst" + System.currentTimeMillis();
		final OpenViduTestappUser publisher = setupNetemBrowserUser(livekitUrl);
		this.addPublisher(publisher, false, !svc, false, false, true, true, 1280, 720, svc ? "L3T3_KEY" : null);
		this.forceCodec(publisher, 0, codec);
		this.setParticipantAndRoomName(publisher, 0, "Publisher", roomName);
		final OpenViduTestappUser subscriber = setupNetemBrowserUser(livekitUrl);
		this.addSubscriber(subscriber, false);
		this.setParticipantAndRoomName(subscriber, 0, "Subscriber", roomName);
		publisher.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);
		subscriber.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);
		subscriber.getEventManager().waitUntilEventReaches(0, "trackSubscribed", "ParticipantEvent", 2);
		this.assertPeerConnections(subscriber, 0, true);
		this.waitUntilSubscriberDecodes1280(subscriber, 0, "Subscriber", System.currentTimeMillis(), 60,
				"before the limit");
		this.waitUntilRemoteAudioIsAudible(subscriber, "Publisher");
		final JsonObject before = this.remoteMediaStats(subscriber, "Publisher");
		Assertions.assertEquals("video/" + codec.toUpperCase(), mediaStat(before, "video", "codec"),
				"The subscriber does not receive the video in the codec of the test");

		final String browser = getNetemContainerName(subscriber);
		NetworkConditioner.limitInboundUdp(browser, 150);
		final long limitStart = System.currentTimeMillis();
		final List<JsonObject> trace = this.traceRemoteMedia(subscriber, "Publisher", limitStart, limitSeconds);
		final String limitStats = NetworkConditioner.limitInboundUdp(browser, 0);
		final long limitRemoved = System.currentTimeMillis();
		log.info("Downlink limit statistics: {}", limitStats);
		this.assertLimitCarriedMedia(limitStats, (int) ((limitRemoved - limitStart) / 1000));

		int settledIndex = 0;
		while (trace.get(settledIndex).get("sinceLimitMs").getAsLong() < settleSeconds * 1000L) {
			settledIndex++;
		}
		double worstSecond = 0;
		for (int i = settledIndex + 1; i < trace.size(); i++) {
			worstSecond = Math.max(worstSecond, this.concealedPercent(trace.get(i - 1).getAsJsonObject("audio"),
					trace.get(i).getAsJsonObject("audio")));
		}
		final JsonObject settled = trace.get(settledIndex);
		final JsonObject limitEnd = trace.get(trace.size() - 1);
		final JsonObject settledAudio = settled.getAsJsonObject("audio");
		final JsonObject limitEndAudio = limitEnd.getAsJsonObject("audio");
		final double concealed = this.concealedPercent(settledAudio, limitEndAudio);
		final String audio = String.format(Locale.ROOT,
				"%.1f%% of the audio concealed (%.1f%% in the worst second), %d packets lost of %d."
						+ " Video: %d bytes, %d frames decoded",
				concealed, worstSecond,
				(long) (audioStat(limitEndAudio, "packetsLost") - audioStat(settledAudio, "packetsLost")),
				(long) (audioStat(limitEndAudio, "packetsReceived") - audioStat(settledAudio, "packetsReceived")),
				(long) (mediaCounter(limitEnd, "bytesReceived") - mediaCounter(settled, "bytesReceived")),
				(long) (mediaCounter(limitEnd, "framesDecoded") - mediaCounter(settled, "framesDecoded")));
		log.info("Behind the limit, from {} s to its end: {}", settleSeconds, audio);
		Assertions.assertTrue(concealed < 5, "5% or more of the audio was concealed in the last "
				+ (limitSeconds - settleSeconds) + " s of the limit: " + audio);
		this.waitUntilSubscriberDecodes1280(subscriber, 0, "Subscriber", limitRemoved, 40, "after the limit");
	}

	// Samples the audio and the video that the testapp instance 0 of the user
	// receives from a remote participant about every second, from since until
	// since + seconds, logging each second, and returns every sample with its time
	// since since as "sinceLimitMs"
	private List<JsonObject> traceRemoteMedia(OpenViduTestappUser user, String identity, long since, int seconds)
			throws InterruptedException {
		final List<JsonObject> trace = new ArrayList<>();
		while (true) {
			final JsonObject sample = this.remoteMediaStats(user, identity);
			final long sinceMs = System.currentTimeMillis() - since;
			sample.addProperty("sinceLimitMs", sinceMs);
			if (!trace.isEmpty()) {
				final JsonObject previous = trace.get(trace.size() - 1);
				final JsonObject audio = sample.getAsJsonObject("audio");
				final JsonObject previousAudio = previous.getAsJsonObject("audio");
				log.info(String.format(Locale.ROOT,
						"Behind the limit at %.1f s: audio %.1f%% concealed, %d packets; video %d bytes, %d frames"
								+ " decoded, %s x %s at %s fps",
						sinceMs / 1000.0, this.concealedPercent(previousAudio, audio),
						(long) (audioStat(audio, "packetsReceived") - audioStat(previousAudio, "packetsReceived")),
						(long) (mediaCounter(sample, "bytesReceived") - mediaCounter(previous, "bytesReceived")),
						(long) (mediaCounter(sample, "framesDecoded") - mediaCounter(previous, "framesDecoded")),
						mediaStat(sample, "video", "frameWidth"), mediaStat(sample, "video", "frameHeight"),
						mediaStat(sample, "video", "framesPerSecond")));
			}
			trace.add(sample);
			if (sinceMs >= seconds * 1000L) {
				return trace;
			}
			Thread.sleep(Math.max(0, since + (sinceMs / 1000 + 1) * 1000 - System.currentTimeMillis()));
		}
	}

	// The inbound-rtp stats of the audio and of the video that testapp instance 0
	// receives from a remote participant, read together, as "audio" and "video".
	// The video's also carry the MIME type of its codec as "codec"
	private static final String REMOTE_MEDIA_STATS_SCRIPT = "const done = arguments[arguments.length - 1];"
			+ "const participant = window['room_' + arguments[1]].remoteParticipants.get(arguments[0]);"
			+ "const receiverOf = publications => {"
			+ "  const publication = Array.from(publications.values())[0];"
			+ "  return publication && publication.track && publication.track.receiver;"
			+ "};"
			+ "const audio = participant && receiverOf(participant.audioTrackPublications);"
			+ "const video = participant && receiverOf(participant.videoTrackPublications);"
			+ "if (!audio || !video) { done('no audio and video tracks of ' + arguments[0]); return; }"
			+ "const inbound = receiver => receiver.getStats().then(stats => {"
			+ "  const codecs = {};"
			+ "  let rtp = null;"
			+ "  stats.forEach(s => { if (s.type === 'codec') codecs[s.id] = s.mimeType; });"
			+ "  stats.forEach(s => { if (s.type === 'inbound-rtp') { rtp = JSON.parse(JSON.stringify(s));"
			+ "    rtp.codec = codecs[s.codecId]; } });"
			+ "  return rtp;"
			+ "});"
			+ "Promise.all([inbound(audio), inbound(video)])"
			+ "  .then(([a, v]) => done(JSON.stringify({ audio: a, video: v })), e => done('getStats failed: ' + e));";

	private JsonObject remoteMediaStats(OpenViduTestappUser user, String identity) {
		final String stats = String.valueOf(
				((JavascriptExecutor) user.getDriver()).executeAsyncScript(REMOTE_MEDIA_STATS_SCRIPT, identity, 0));
		Assertions.assertTrue(stats.startsWith("{"), "No media stats of " + identity + ": " + stats);
		final JsonObject media = JsonParser.parseString(stats).getAsJsonObject();
		Assertions.assertTrue(media.get("audio").isJsonObject(), "No inbound audio of " + identity + ": " + stats);
		return media;
	}

	// A stat of the audio or the video of a sample of remoteMediaStats, as text,
	// or "absent"
	private static String mediaStat(JsonObject sample, String kind, String name) {
		final JsonElement stats = sample.get(kind);
		final JsonElement stat = stats != null && stats.isJsonObject() ? stats.getAsJsonObject().get(name) : null;
		return stat == null || stat.isJsonNull() ? "absent" : stat.getAsString();
	}

	// A counter of the video of a sample of remoteMediaStats, 0 while there is no
	// inbound video, which getStats() reports once its first packet arrives
	private static double mediaCounter(JsonObject sample, String name) {
		final JsonElement video = sample.get("video");
		return video != null && video.isJsonObject() ? audioStat(video.getAsJsonObject(), name) : 0;
	}

	// The share of the audio samples played between two samples of the stats that
	// concealed lost or late packets
	private double concealedPercent(JsonObject from, JsonObject to) {
		final double samples = audioStat(to, "totalSamplesReceived") - audioStat(from, "totalSamplesReceived");
		final double concealed = audioStat(to, "concealedSamples") - audioStat(from, "concealedSamples");
		return samples <= 0 ? 100 : 100 * concealed / samples;
	}

	private void setParticipantAndRoomName(OpenViduTestappUser user, int instance, String participantName,
			String roomName) {
		WebElement participantNameInput = user.getDriver().findElement(By.id("participant-name-input-" + instance));
		participantNameInput.clear();
		participantNameInput.sendKeys(participantName);
		WebElement roomNameInput = user.getDriver().findElement(By.id("room-name-input-" + instance));
		roomNameInput.clear();
		roomNameInput.sendKeys(roomName);
	}

	// The stats of the remote video of each element, read one after the other
	private JsonObject[] sampleSubscriberVideos(OpenViduTestappUser user, WebElement[] videos) {
		final JsonObject[] layers = new JsonObject[videos.length];
		for (int i = 0; i < videos.length; i++) {
			layers[i] = this.getSubscriberVideoLayer(user, videos[i]);
			layers[i].addProperty("sampledAtMs", System.currentTimeMillis());
		}
		return layers;
	}

	// How much a counter of the layer grew between two samples, or -1 if the
	// second one lacks it. A counter that the first one lacks starts at 0: Chrome
	// reports retransmittedPacketsReceived once the first retransmission arrives,
	// which with Pion can be during the loss. Not getLayerCounter, whose -1 means
	// absent: packetsLost goes below 0 when retransmissions bring duplicates
	private long layerDelta(JsonObject from, JsonObject to, String field) {
		final JsonElement a = from.get(field);
		final JsonElement b = to.get(field);
		if (b == null || b.isJsonNull()) {
			return -1;
		}
		return b.getAsLong() - (a == null || a.isJsonNull() ? 0 : a.getAsLong());
	}

	private double decodedFramesPerSecond(JsonObject from, JsonObject to) {
		return this.layerDelta(from, to, "framesDecoded") * 1000.0 / this.layerDelta(from, to, "sampledAtMs");
	}

	@Test
	@DisplayName("Firefox H264 simulcast BWE convergence")
	void firefoxH264SimulcastBweConvergenceTest() throws Exception {
		log.info("Firefox H264 simulcast BWE convergence");
		simulcastBweConvergenceTest("h264", "firefox");
	}

	@Test
	@DisplayName("Firefox VP8 simulcast BWE convergence")
	void firefoxVP8SimulcastBweConvergenceTest() throws Exception {
		log.info("Firefox VP8 simulcast BWE convergence");
		simulcastBweConvergenceTest("vp8", "firefox");
	}

	@Test
	@DisplayName("Chrome H264 simulcast BWE convergence")
	void chromeH264SimulcastBweConvergenceTest() throws Exception {
		log.info("Chrome H264 simulcast BWE convergence");
		simulcastBweConvergenceTest("h264", "chromeTwoInstances");
	}

	@Test
	@DisplayName("Chrome VP8 simulcast BWE convergence")
	void chromeVP8SimulcastBweConvergenceTest() throws Exception {
		log.info("Chrome VP8 simulcast BWE convergence");
		simulcastBweConvergenceTest("vp8", "chromeTwoInstances");
	}

	private void simulcastBweConvergenceTest(String publisherCodec, String subscriberBrowser) throws Exception {
		final int EXPECTED_HIGHEST_WIDTH = 1920;
		// With mediasoup the publisher's high simulcast layer can take ~20s to activate
		// (a separate, still-open BWE issue from the subscriber-side). Allow margin
		// above that so the test reflects "does it converge" rather than "is it fast".
		final int BWE_CONVERGENCE_TIMEOUT_MS = 40000;
		final int POLL_INTERVAL_MS = 2000;
		final String subscriberLabel = subscriberBrowser.toUpperCase() + "_SUBSCRIBER";
		final CountDownLatch latch = new CountDownLatch(2);
		ExecutorService executor = Executors.newFixedThreadPool(2);
		// Wall-clock timestamps of when each side first reports the 1920 layer.
		// Comparing them tells whether a slow convergence is publisher-uplink or
		// subscriber-downlink.
		final java.util.concurrent.atomic.AtomicLong publisher1920AtMs = new java.util.concurrent.atomic.AtomicLong(-1);
		final java.util.concurrent.atomic.AtomicLong subscriber1920AtMs = new java.util.concurrent.atomic.AtomicLong(
				-1);

		final String publisherBrowser = "chromeTwoInstances".equals(subscriberBrowser) ? "chromeTwoInstances"
				: "chrome";

		Future<?> task1 = executor.submit(() -> {
			try {
				OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp(publisherBrowser);
				this.addOnlyPublisherVideo(chromeUser, true, false, false);
				WebElement participantNameInput = chromeUser.getDriver()
						.findElement(By.id("participant-name-input-0"));
				participantNameInput.clear();
				participantNameInput.sendKeys("CHROME_PUBLISHER");
				this.forceCodec(chromeUser, 0, publisherCodec);
				this.setPublisherSimulcastLayersAndResolution(chromeUser, 0, "h360", 1920, 1080);
				chromeUser.getDriver().findElement(By.className("connect-btn")).click();
				chromeUser.getEventManager().waitUntilEventReaches("localTrackSubscribed", "ParticipantEvent", 1, 120,
						true);

				// Measure when the PUBLISHER itself starts actively sending the 1920 (rid
				// "f") layer (active==true && frameWidth==1920). Compared with the
				// subscriber's 1920 time, this disambiguates publisher-uplink vs
				// subscriber-downlink as the convergence bottleneck.
				WebElement publisherVideo = chromeUser.getDriver()
						.findElement(By.cssSelector("#openvidu-instance-0 video.local"));
				waitUntilVideoLayersNotEmpty(chromeUser, publisherVideo);
				long pubStart = System.currentTimeMillis();
				while (System.currentTimeMillis() - pubStart < BWE_CONVERGENCE_TIMEOUT_MS) {
					try {
						String rawLayers = getLayersAsString(chromeUser, publisherVideo);
						log.info("publisher [{}] raw layers: {}", publisherCodec, rawLayers);
						// Highest active layer width across all simulcast layers (rid-agnostic).
						Integer maxActiveWidth = null;
						for (JsonElement el : JsonParser.parseString(rawLayers).getAsJsonArray()) {
							JsonObject lo = el.getAsJsonObject();
							JsonElement wEl = lo.get("frameWidth");
							JsonElement aEl = lo.get("active");
							boolean active = aEl != null && !aEl.isJsonNull() && aEl.getAsBoolean();
							if (active && wEl != null && !wEl.isJsonNull()) {
								int w = wEl.getAsInt();
								if (maxActiveWidth == null || w > maxActiveWidth) {
									maxActiveWidth = w;
								}
							}
						}
						if (maxActiveWidth != null && maxActiveWidth >= EXPECTED_HIGHEST_WIDTH) {
							publisher1920AtMs.set(System.currentTimeMillis());
							break;
						}
					} catch (Exception e) {
						log.warn("Error getting publisher 'f' layer", e);
					}
					Thread.sleep(POLL_INTERVAL_MS);
				}
				latch.countDown();
				latch.await(60, TimeUnit.SECONDS);
				gracefullyLeaveParticipants(chromeUser, 1);
			} catch (Exception e) {
				Assertions.fail("Error while setting up Chrome publisher", e);
			}
		});

		Future<?> task2 = executor.submit(() -> {
			try {
				OpenViduTestappUser subscriberUser = setupBrowserAndConnectToOpenViduTestapp(subscriberBrowser);
				this.addSubscriber(subscriberUser, false);
				WebElement participantNameInput = subscriberUser.getDriver()
						.findElement(By.id("participant-name-input-0"));
				participantNameInput.clear();
				participantNameInput.sendKeys(subscriberLabel);
				subscriberUser.getDriver().findElement(By.className("connect-btn")).click();
				subscriberUser.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
				subscriberUser.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 1));
				Assertions.assertTrue(assertAllElementsHaveTracks(subscriberUser, "video", false, true),
						"HTMLVideoElements were expected to have only one video track");

				WebElement subscriberVideo = subscriberUser.getDriver()
						.findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
				waitUntilVideoLayersNotEmpty(subscriberUser, subscriberVideo);

				// Poll for BWE convergence: subscriber should reach highest layer
				long startTime = System.currentTimeMillis();
				int lastWidth = 0;
				boolean converged = false;
				while (System.currentTimeMillis() - startTime < BWE_CONVERGENCE_TIMEOUT_MS) {
					try {
						lastWidth = getSubscriberVideoFrameWidth(subscriberUser, subscriberVideo);
						log.info("{} subscriber frameWidth: {}", subscriberBrowser, lastWidth);
						if (lastWidth == EXPECTED_HIGHEST_WIDTH) {
							converged = true;
							subscriber1920AtMs.set(System.currentTimeMillis());
							break;
						}
					} catch (Exception e) {
						log.warn("Error getting subscriber frameWidth", e);
					}
					Thread.sleep(POLL_INTERVAL_MS);
				}
				Assertions.assertTrue(converged,
						subscriberBrowser + " subscriber BWE did not converge to highest layer. Last frameWidth: "
								+ lastWidth + ". Expected: " + EXPECTED_HIGHEST_WIDTH);
				this.waitUntilSubscriberFramesDecodedIncrease(subscriberUser, subscriberVideo);

				latch.countDown();
				latch.await(10, TimeUnit.SECONDS);
				gracefullyLeaveParticipants(subscriberUser, 1);
			} catch (Exception e) {
				Assertions.fail("Error while setting up " + subscriberBrowser + " subscriber", e);
			}
		});

		awaitBrowserTasks(task1, task2);

		long pub = publisher1920AtMs.get();
		long sub = subscriber1920AtMs.get();
		String verdict;
		if (pub < 0 && sub < 0) {
			verdict = "neither publisher nor subscriber reached 1920 within timeout";
		} else if (pub < 0) {
			verdict = "subscriber reached 1920 but publisher never reported actively sending it (measurement gap)";
		} else if (sub < 0) {
			verdict = "publisher sent 1920 but subscriber never received it";
		} else {
			long deltaMs = sub - pub;
			verdict = "subscriber got 1920 " + deltaMs + "ms after the publisher started sending it => "
					+ (deltaMs > 6000 ? "SUBSCRIBER-DOWNLINK is the bottleneck"
							: "PUBLISHER-UPLINK-gated (subscriber receives 1920 ~as soon as the publisher sends it)");
		}
		log.info("[BWE-SIDE] codec={} subscriber={} publisher1920AtMs={} subscriber1920AtMs={} => {}", publisherCodec,
				subscriberBrowser, pub, sub, verdict);
	}

	@Test
	@DisplayName("Firefox toggle subscription")
	void firefoxToggleSubscriptionTest() throws Exception {
		log.info("Firefox toggle subscription");
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");
		this.addOnlyPublisherVideo(user, false, false, false);
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches(0, "localTrackSubscribed", "ParticipantEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 2));
		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		this.waitUntilVideoLayersNotEmpty(user, subscriberVideo);
		long bytesReceived = this.getSubscriberVideoBytesReceived(user, subscriberVideo);
		this.waitUntilSubscriberBytesReceivedIncrease(user, subscriberVideo, bytesReceived);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		// Unsubscribe
		WebElement toggleSubscriptionBtn = user.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-subscribed"));
		toggleSubscriptionBtn.click();
		user.getEventManager().waitUntilEventReaches(1, "trackUnsubscribed", "ParticipantEvent", 1);

		this.waitUntilAux(user, subscriberVideo, () -> {
			return this.getLayersAsString(user, subscriberVideo).isBlank();
		}, "Timeout waiting for subscriber video to not have any layers");

		// Re-subscribe
		toggleSubscriptionBtn.click();
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 2);
		waitUntilVideoLayersNotEmpty(user, subscriberVideo);
		bytesReceived = this.getSubscriberVideoBytesReceived(user, subscriberVideo);
		this.waitUntilSubscriberBytesReceivedIncrease(user, subscriberVideo, bytesReceived);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Enable disable track")
	void enableDisableTrackTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Enable disable track");

		// Only video publisher with simulcast and dynacast
		this.addOnlyPublisherVideo(user, true, true, false);
		// Only subscriber without adaptive stream
		this.addSubscriber(user, false);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one audio track");

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));

		// An enabled subscribed track increases its bytesReceived over time

		long bytesReceived = this.getSubscriberVideoBytesReceived(user, subscriberVideo);
		this.waitUntilSubscriberBytesReceivedIncrease(user, subscriberVideo, bytesReceived);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		// A disabled subscribed track does not increase its bytesReceived over time
		WebElement enableToggle = user.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-enabled"));
		enableToggle.click();
		// The server applies a subscriber's disable after a 100 ms debounce and the info
		// dialog samples getStats asynchronously: let both settle before the reference value
		Thread.sleep(1000);
		bytesReceived = this.getSubscriberVideoBytesReceived(user, subscriberVideo);
		Thread.sleep(1250);
		Assertions.assertEquals(bytesReceived, this.getSubscriberVideoBytesReceived(user, subscriberVideo),
				"Subscriber disabled should have NOT increased its bytesReceived");

		user.getDriver().findElement(By.id("close-dialog-btn")).click();
		Thread.sleep(300);

		enableToggle.click();
		this.waitUntilSubscriberBytesReceivedIncrease(user, subscriberVideo, bytesReceived);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		gracefullyLeaveParticipants(user, 2);
	}

	// --- Subscriber bandwidth estimate across video pauses -------------------------
	//
	// A subscriber connection that carries only audio must not be probed for
	// bandwidth (nothing can host the probes), and its estimate must survive the
	// pause so that the video comes back on its top layer. The three tests below
	// drive the ways a connection gets there: the publisher mutes the camera, the
	// subscriber disables the video, and the camera is unpublished. The first two
	// check that no probe reaches the subscriber during the pause. The last two
	// check that the video is back on its top layer within its first frames

	// The top simulcast layer of the fake camera
	private static final int CAMERA_TOP_LAYER_WIDTH = 640;
	// Several periods of the server's periodic bandwidth probing (every 5 s while
	// the connection sends much less than its estimate)
	private static final long VIDEO_PAUSE_MILLIS = 20000;

	/**
	 * Publisher (instance 0) with audio and simulcast video and no dynacast, and a
	 * subscriber (instance 1) without adaptive stream, so that it keeps the video
	 * subscribed while it is hidden. Returns the subscriber's video once its top
	 * layer flows and the server's estimate has had time to settle.
	 */
	private WebElement connectPublisherAndSubscriberForBwe(OpenViduTestappUser user) throws Exception {
		this.addPublisher(user, false, true, false, false, true, true, null, null, null);
		this.addSubscriber(user, false);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, CAMERA_TOP_LAYER_WIDTH);
		Thread.sleep(5000);
		return subscriberVideo;
	}

	/**
	 * With the video just paused: checks that no frame is decoded and that only the
	 * audio reaches the subscriber during VIDEO_PAUSE_MILLIS. Returns the frames
	 * decoded so far, for the resume check.
	 */
	private long assertOnlyAudioWhilePaused(OpenViduTestappUser user, WebElement subscriberVideo) throws Exception {
		// Let the video packets in flight arrive before taking the reference counters
		Thread.sleep(1000);

		JsonObject pauseStart = this.getSubscriberVideoLayer(user, subscriberVideo);
		final long framesDecodedPaused = this.getLayerCounter(pauseStart, "framesDecoded");
		final long bytesAtPauseStart = this.getLayerCounter(pauseStart, "transportBytesReceived");
		Assertions.assertTrue(isStatPresent(framesDecodedPaused), "framesDecoded is not reported");
		Assertions.assertTrue(isStatPresent(bytesAtPauseStart), "transportBytesReceived is not reported");

		Thread.sleep(VIDEO_PAUSE_MILLIS);

		JsonObject pauseEnd = this.getSubscriberVideoLayer(user, subscriberVideo);
		final long bytesWhilePaused = this.getLayerCounter(pauseEnd, "transportBytesReceived") - bytesAtPauseStart;
		Assertions.assertEquals(framesDecodedPaused, this.getLayerCounter(pauseEnd, "framesDecoded"),
				"Frames were decoded while the video was paused");
		// Only the audio and the RTCP may have reached the subscriber, well under
		// 100 kbps. A server that probes a connection with no video to carry the
		// probes shows up here as hundreds of KB of RTX padding per probing period
		final long maxBytesWhilePaused = 100 * 1000 / 8 * VIDEO_PAUSE_MILLIS / 1000;
		Assertions.assertTrue(bytesWhilePaused < maxBytesWhilePaused,
				"The subscriber received " + bytesWhilePaused + " bytes during the " + (VIDEO_PAUSE_MILLIS / 1000)
						+ " s video pause, more than the " + maxBytesWhilePaused
						+ " bytes the audio accounts for: the server is probing the connection while it has no video to send");
		return framesDecodedPaused;
	}

	/**
	 * With the video just resumed: the first frames to arrive must already be the
	 * top layer. The server kept its bandwidth estimate across the pause, so it picks
	 * that layer at once. An estimate lost during the pause brings the video back on
	 * its lowest layer and climbs for a couple of seconds.
	 */
	private void assertVideoResumesOnTopLayer(OpenViduTestappUser user, WebElement subscriberVideo,
			long framesDecodedBefore) throws Exception {
		final JsonObject[] firstFrames = { new JsonObject() };
		this.waitUntilAux(user, subscriberVideo, () -> {
			JsonObject layer = this.getSubscriberVideoLayer(user, subscriberVideo);
			if (this.getLayerCounter(layer, "framesDecoded") > framesDecodedBefore) {
				firstFrames[0] = layer;
				return true;
			}
			return false;
		}, "Timeout waiting for the video to resume");
		Assertions.assertEquals(CAMERA_TOP_LAYER_WIDTH, this.getLayerCounter(firstFrames[0], "frameWidth"),
				"The video came back below its top layer: the server lost its bandwidth estimate while the video was paused. "
						+ describeSubscriberVideoLayer(firstFrames[0]));

		// And it stays there
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		Assertions.assertEquals(CAMERA_TOP_LAYER_WIDTH, this.getSubscriberVideoFrameWidth(user, subscriberVideo),
				"The video left its top layer after resuming");
	}

	// How many frames below the top layer a video may present when its subscriber
	// resumes it. The publisher then sends its simulcast layers again, each from a
	// key frame, and the pion engine forwards the first key frame it reads of any
	// layer up to its target: in 6 resumes of 16 that was the low layer's, a
	// millisecond before the top layer's. The page presented that one frame in 5
	// resumes of 56, and never more than one; with the mediasoup engine, none in 39
	// resumes. A video that the server resumes on a lower layer keeps presenting it
	// (20 frames or more when it stays there for 1.5 seconds, with either engine),
	// so any more frames than these fail the test
	private static final int MAX_FRAMES_BELOW_TOP_LAYER_ON_RESUME = 5;

	/**
	 * Starts recording in the page the width of every frame that the video presents
	 * from now on (requestVideoFrameCallback gives each presented frame once), for
	 * assertVideoResumesOnTopLayerWithinFewFrames. To call while the video is paused.
	 */
	private void recordPresentedFrameWidths(OpenViduTestappUser user, WebElement subscriberVideo) {
		((JavascriptExecutor) user.getDriver()).executeScript("""
				const video = arguments[0];
				video.presentedFrameWidths = [];
				const record = (now, metadata) => {
					video.presentedFrameWidths.push(metadata.width);
					video.requestVideoFrameCallback(record);
				};
				video.requestVideoFrameCallback(record);
				""", subscriberVideo);
	}

	/**
	 * With the video just resumed by its subscriber, and its frames recorded since
	 * the pause (recordPresentedFrameWidths): the video must present its top layer
	 * after MAX_FRAMES_BELOW_TOP_LAYER_ON_RESUME frames of a lower one at most. It
	 * counts frames in the page instead of reading the stats once: the stats of
	 * the first frames show the low layer's key frame now and then with the pion
	 * engine, for the few milliseconds until the top layer's is decoded.
	 */
	private void assertVideoResumesOnTopLayerWithinFewFrames(OpenViduTestappUser user, WebElement subscriberVideo)
			throws Exception {
		final JavascriptExecutor js = (JavascriptExecutor) user.getDriver();
		final String framesBelowTopLayerScript = """
				const widths = arguments[0].presentedFrameWidths;
				const firstTopLayerFrame = widths.indexOf(arguments[1]);
				return firstTopLayerFrame < 0 ? [false, widths.length] : [true, firstTopLayerFrame];
				""";
		final List<?>[] frames = { List.of(false, 0L) };
		this.waitUntilAux(user, subscriberVideo, () -> {
			frames[0] = (List<?>) js.executeScript(framesBelowTopLayerScript, subscriberVideo, CAMERA_TOP_LAYER_WIDTH);
			return (Boolean) frames[0].get(0);
		}, () -> "Timeout waiting for the video to resume on its top layer: it presented " + frames[0].get(1)
				+ " frames, none of them " + CAMERA_TOP_LAYER_WIDTH + " wide. "
				+ describeSubscriberVideoLayer(this.getSubscriberVideoLayer(user, subscriberVideo)));
		final long framesBelowTopLayer = ((Number) frames[0].get(1)).longValue();
		log.info("The video resumed on its top layer after {} frames of a lower one", framesBelowTopLayer);
		Assertions.assertTrue(framesBelowTopLayer <= MAX_FRAMES_BELOW_TOP_LAYER_ON_RESUME,
				"The video came back below its top layer for " + framesBelowTopLayer
						+ " frames: the server lost its bandwidth estimate while the video was paused. "
						+ describeSubscriberVideoLayer(this.getSubscriberVideoLayer(user, subscriberVideo)));

		// And it stays there
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		Assertions.assertEquals(CAMERA_TOP_LAYER_WIDTH, this.getSubscriberVideoFrameWidth(user, subscriberVideo),
				"The video left its top layer after resuming");
	}

	/**
	 * With the video just resumed by its publisher: it must reach its top layer
	 * within maxMillis. The first frames may come from a lower layer even with the
	 * estimate kept: the publisher restarts every simulcast layer at once, and when
	 * the top one arrives last the server only moves the subscriber up at its next
	 * layer decision, about a second later.
	 */
	private void assertVideoResumesAndReachesTopLayer(OpenViduTestappUser user, WebElement subscriberVideo,
			long framesDecodedBefore, long maxMillis) throws Exception {
		this.waitUntilAux(user, subscriberVideo,
				() -> this.getLayerCounter(this.getSubscriberVideoLayer(user, subscriberVideo),
						"framesDecoded") > framesDecodedBefore,
				"Timeout waiting for the video to resume");
		final long resumedAt = System.currentTimeMillis();
		JsonObject layer = new JsonObject();
		while (System.currentTimeMillis() - resumedAt < maxMillis) {
			layer = this.getSubscriberVideoLayer(user, subscriberVideo);
			if (this.getLayerCounter(layer, "frameWidth") == CAMERA_TOP_LAYER_WIDTH) {
				break;
			}
			Thread.sleep(250);
		}
		Assertions.assertEquals(CAMERA_TOP_LAYER_WIDTH, this.getLayerCounter(layer, "frameWidth"),
				"The video did not reach its top layer within " + maxMillis + " ms of resuming. "
						+ describeSubscriberVideoLayer(layer));
	}

	@Test
	@DisplayName("Camera mute keeps the subscriber bandwidth estimate")
	void cameraMuteKeepsSubscriberBweTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Camera mute keeps the subscriber bandwidth estimate");

		WebElement subscriberVideo = connectPublisherAndSubscriberForBwe(user);

		// The publisher mutes the camera. Its audio keeps flowing
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .mute-unmute-video")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches("trackMuted", "RoomEvent", 1);

		long framesDecodedPaused = assertOnlyAudioWhilePaused(user, subscriberVideo);

		// The publisher unmutes. Its simulcast layers restart together, so the first
		// frames may come from a lower one (see assertVideoResumesAndReachesTopLayer).
		// Whether the estimate survived is checked by the subscriber-side pauses below,
		// where every layer keeps flowing
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .mute-unmute-video")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches("trackUnmuted", "RoomEvent", 1);

		assertVideoResumesAndReachesTopLayer(user, subscriberVideo, framesDecodedPaused, 5000);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Subscriber disabled video keeps the subscriber bandwidth estimate")
	void subscriberDisabledVideoKeepsSubscriberBweTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Subscriber disabled video keeps the subscriber bandwidth estimate");

		WebElement subscriberVideo = connectPublisherAndSubscriberForBwe(user);

		// The subscriber disables the video (what adaptive stream does with a hidden
		// video). The server stops forwarding it after a 100 ms debounce
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-enabled"))
				.sendKeys(Keys.ENTER);

		assertOnlyAudioWhilePaused(user, subscriberVideo);

		// The subscriber enables the video again
		recordPresentedFrameWidths(user, subscriberVideo);
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-enabled"))
				.sendKeys(Keys.ENTER);

		assertVideoResumesOnTopLayerWithinFewFrames(user, subscriberVideo);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@OnlyMediasoup
	@DisplayName("Camera unpublish keeps the subscriber bandwidth estimate")
	void cameraUnpublishKeepsSubscriberBweTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Camera unpublish keeps the subscriber bandwidth estimate");

		WebElement subscriberVideo = connectPublisherAndSubscriberForBwe(user);

		// The publisher unpublishes the camera: the subscriber's connection is left
		// with the audio alone and no video track at all, for several periods of the
		// server's periodic bandwidth probing. The probes it would send in this state
		// have no track to be routed to, so the subscriber drops them unaccounted and
		// they cannot be measured from here: what shows is the estimate they ruin
		this.unpublishCamera(user, 0, 1);
		user.getEventManager().waitUntilEventReaches("trackUnpublished", "RoomEvent", 1);
		Thread.sleep(VIDEO_PAUSE_MILLIS);

		// The publisher publishes the camera again: a new track, subscribed anew. With
		// mediasoup its first frames are the top layer, since the connection's
		// estimate was kept. The pion engine starts a new track on its lowest layer
		// by design, hence the engine restriction of this test
		this.publishCamera(user, 0, 3);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 3);
		subscriberVideo = user.getWaiter()
				.until(ExpectedConditions.presenceOfElementLocated(By.cssSelector("#openvidu-instance-1 video.remote")));

		assertVideoResumesOnTopLayer(user, subscriberVideo, 0);

		gracefullyLeaveParticipants(user, 2);
	}

	/**
	 * A new video reaches its subscriber at its full frame rate from its first
	 * frame, whatever its codec: VP8 and H.264 in three simulcast layers, VP9 and
	 * AV1 in L3T3_KEY SVC. The camera captures 4 fps, as LiveKit's slower screen
	 * share presets do (3 and 5 fps). The subscriber receives it until its
	 * bandwidth estimate settles, then the publisher unpublishes it and publishes
	 * a new one, and the subscriber may miss at most one of the frames that the
	 * camera captures in the 2 s after the first one it decodes. A video that
	 * starts on its lowest temporal layer gets one frame in four until the SFU
	 * moves it up, which at 4 fps cannot happen before the upper layers have sent
	 * their first frames: it misses 3 of those 8 frames at least.
	 */
	@ParameterizedTest(name = "New video at its full frame rate with {0}")
	@CsvSource({ "vp8", "h264", "vp9", "av1" })
	void newVideoAtFullFrameRateTest(String codec) throws Exception {
		final boolean svc = "vp9".equals(codec) || "av1".equals(codec);
		final OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addPublisher(user, false, !svc, false, false, false, true, 640, 480, svc ? "L3T3_KEY" : null);
		this.forceCodec(user, 0, codec);
		this.waitAndClick(user, "#room-options-btn-0");
		final WebElement frameRate = user.getDriver().findElement(By.id("resolution-video-capture-options-frameRate"));
		frameRate.clear();
		frameRate.sendKeys("4");
		this.waitAndClick(user, "#close-dialog-btn");
		Thread.sleep(300);
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.waitUntilSubscriberFrameWidthIs(user,
				user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote")),
				CAMERA_TOP_LAYER_WIDTH);
		Thread.sleep(5000);

		this.unpublishCamera(user, 0, 1);
		user.getEventManager().waitUntilEventReaches(1, "trackUnsubscribed", "ParticipantEvent", 1);
		this.publishCamera(user, 0, 2);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 2);
		this.assertNewVideoAtFullFrameRate(user, codec);
		gracefullyLeaveParticipants(user, 2);
	}

	/**
	 * A screen share published with livekit-client's defaults reaches its
	 * subscriber at its full frame rate, whatever its codec. It goes out as two
	 * simulcast streams, in L1T3 for VP9 and AV1. The screen is captured at
	 * 1280x720 and 4 fps, under the 5 fps that livekit-client gives that size, and
	 * the subscriber may miss at most one of the frames captured in the 2 s after
	 * the first one it decodes. A stream forwarded only on its lowest temporal
	 * layer gives it one frame in four with L1T3.
	 */
	@ParameterizedTest(name = "Screen share at its full frame rate with {0}")
	@CsvSource({ "vp8", "h264", "vp9", "av1" })
	void screenShareAtFullFrameRateTest(String codec) throws Exception {
		final OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addPublisher(user, false, true, false, false, false, false, null, null, null);
		this.forceCodec(user, 0, codec);
		this.waitAndClick(user, "#room-options-btn-0");
		final String screenOptions = "//a[contains(@href,'ScreenShareCaptureOptions')]/ancestor::div[1]";
		final String custom = "mat-radio-group/mat-radio-button[contains(., 'Custom')]";
		for (String radio : new String[] { "/", "//label[text()='Resolution']/following-sibling::" }) {
			user.getWaiter().until(ExpectedConditions.elementToBeClickable(By.xpath(screenOptions + radio + custom)))
					.click();
		}
		for (String[] field : new String[][] { { "width", "1280" }, { "height", "720" }, { "frameRate", "4" } }) {
			final WebElement input = user.getDriver().findElement(By.id("resolution-screen-capture-options-" + field[0]));
			input.clear();
			input.sendKeys(field[1]);
		}
		this.waitAndClick(user, "#close-dialog-btn");
		Thread.sleep(300);
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "ParticipantEvent", 1);
		this.assertNewVideoAtFullFrameRate(user, codec);
		gracefullyLeaveParticipants(user, 2);
	}

	// Testapp instance 1 decodes, in the given codec, every frame but one of those
	// that instance 0 captures in the 2 s after the first frame of its video that
	// instance 1 decodes
	private void assertNewVideoAtFullFrameRate(OpenViduTestappUser user, String codec) throws Exception {
		final long subscribed = System.currentTimeMillis();
		JsonObject first = this.newVideoFrames(user);
		while (first.get("decoded").getAsLong() == 0) {
			Assertions.assertTrue(System.currentTimeMillis() - subscribed < 10000,
					"The subscriber decoded no frame of the new video in 10 s: " + first);
			Thread.sleep(50);
			first = this.newVideoFrames(user);
		}
		Thread.sleep(2000);
		final JsonObject last = this.newVideoFrames(user);
		final long captured = last.get("captured").getAsLong() - first.get("captured").getAsLong();
		final long decoded = last.get("decoded").getAsLong() - first.get("decoded").getAsLong();
		final String frames = decoded + " of the " + captured + " frames captured in the 2 s after the first one"
				+ " the subscriber decoded, the last at " + last.get("width") + " px wide";
		log.info("New video: {}", frames);
		Assertions.assertEquals("video/" + codec.toUpperCase(), last.get("codec").getAsString(),
				"The subscriber does not receive the new video in the codec of the test");
		Assertions.assertTrue(decoded >= captured - 1, "The subscriber decoded only " + frames);
	}

	// The frames that the video of testapp instance 0 has captured and the ones of
	// it that instance 1 has decoded, with the width and the codec of what
	// instance 1 decodes. Not the frames encoded, which count each spatial layer of
	// an SVC video
	private static final String NEW_VIDEO_FRAMES_SCRIPT = """
			const done = arguments[arguments.length - 1];
			const videoTrack = participant => Array.from(participant.videoTrackPublications.values())[0]?.track;
			const publisher = window.room_0.localParticipant;
			const remote = window.room_1.remoteParticipants.get(publisher.identity);
			const sender = videoTrack(publisher)?.sender;
			const receiver = remote && videoTrack(remote)?.receiver;
			if (!sender || !receiver) { done('no video of ' + publisher.identity); return; }
			Promise.all([sender.getStats(), receiver.getStats()]).then(([sent, received]) => {
				const frames = { ms: Date.now(), captured: 0, decoded: 0 };
				sent.forEach(s => { if (s.type === 'media-source') frames.captured = s.frames || 0; });
				received.forEach(s => {
					if (s.type !== 'inbound-rtp') return;
					frames.decoded = s.framesDecoded || 0;
					frames.width = s.frameWidth;
					frames.codec = received.get(s.codecId)?.mimeType;
				});
				done(JSON.stringify(frames));
			}, e => done('getStats failed: ' + e));
			""";

	private JsonObject newVideoFrames(OpenViduTestappUser user) {
		final String frames = String
				.valueOf(((JavascriptExecutor) user.getDriver()).executeAsyncScript(NEW_VIDEO_FRAMES_SCRIPT));
		Assertions.assertTrue(frames.startsWith("{"), "No frames of the new video: " + frames);
		return JsonParser.parseString(frames).getAsJsonObject();
	}

	/**
	 * subscriberDisabledVideoKeepsSubscriberBweTest with a Firefox subscriber on a
	 * single peer connection. There the client makes every offer, so the header
	 * extensions of the audio it receives, transport-cc among them, are the ones
	 * Firefox offers and not the ones the server would: whatever they are, the
	 * server's estimate must survive the audio alone
	 */
	@Test
	@DisplayName("Firefox single peer connection audio only keeps the subscriber bandwidth estimate")
	void firefoxSinglePeerConnectionAudioOnlyKeepsSubscriberBweTest() throws Exception {
		log.info("Firefox single peer connection audio only keeps the subscriber bandwidth estimate");
		Future<OpenViduTestappUser> firefoxSetup = setupBrowserInBackground("firefox");
		OpenViduTestappUser chromeUser = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addPublisher(chromeUser, false, true, false, false, true, true, null, null, null);
		this.connectInstance(chromeUser, 0);

		OpenViduTestappUser firefoxUser = firefoxSetup.get();
		this.addFirefoxSubscriber(firefoxUser, false);
		this.connectInstance(firefoxUser, 0);
		firefoxUser.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 2);
		this.assertPeerConnections(firefoxUser, 0, true);

		WebElement subscriberVideo = firefoxUser.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		this.waitUntilSubscriberFramesDecodedIncrease(firefoxUser, subscriberVideo);
		this.waitUntilSubscriberFrameWidthIs(firefoxUser, subscriberVideo, CAMERA_TOP_LAYER_WIDTH);
		Thread.sleep(5000);

		// The subscriber disables the video: only the audio is left on its connection
		firefoxUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .toggle-video-enabled"))
				.sendKeys(Keys.ENTER);
		Thread.sleep(1000);
		final long framesDecodedPaused = this
				.getLayerCounter(this.getSubscriberVideoLayer(firefoxUser, subscriberVideo), "framesDecoded");
		Assertions.assertTrue(isStatPresent(framesDecodedPaused), "framesDecoded is not reported");
		Thread.sleep(VIDEO_PAUSE_MILLIS);
		Assertions.assertEquals(framesDecodedPaused,
				this.getLayerCounter(this.getSubscriberVideoLayer(firefoxUser, subscriberVideo), "framesDecoded"),
				"Frames were decoded while the video was paused");

		// The subscriber enables the video again
		recordPresentedFrameWidths(firefoxUser, subscriberVideo);
		firefoxUser.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .toggle-video-enabled"))
				.sendKeys(Keys.ENTER);

		assertVideoResumesOnTopLayerWithinFewFrames(firefoxUser, subscriberVideo);

		gracefullyLeaveParticipants(firefoxUser, 1);
		gracefullyLeaveParticipants(chromeUser, 1);
	}

	@Test
	@DisplayName("Enable disable track with dynacast")
	void enableDisableTrackWithDynacastTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Enable disable track with dynacast");

		// Only video publisher with simulcast, dynacast and 3 layers
		this.addOnlyPublisherVideo(user, true, true, true);
		// Only subscriber without adaptive stream
		this.addSubscriber(user, false);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one audio track");

		WebElement subscriberVideo1 = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		WebElement firstSubscriberToggle = user.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-enabled"));
		firstSubscriberToggle.click();
		long bytesReceived = this.getSubscriberVideoBytesReceived(user, subscriberVideo1);

		// Dynacast should stop published layers only subscribed by a disabled
		// subscriber
		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));

		this.waitUntilPublisherLayerActive(user, publisherVideo, "f", false);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", false);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", false);

		firstSubscriberToggle.click();
		this.waitUntilSubscriberBytesReceivedIncrease(user, subscriberVideo1, bytesReceived);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo1);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "f", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);

		// Publishing 3 layers (LOW, MEDIUM, HIGH), MEDIUM and HIGH should be
		// deactivated if one subscriber receiving HIGH is disabled, but LOW a should
		// remain active as long as another subscriber keeps LOW layer enabled

		Assertions.assertEquals(3, countNumberOfPublishedLayers(user, publisherVideo),
				"Wrong number of published layers");
		int f = Integer.parseInt(getPublisherVideoLayerAttribute(user, publisherVideo, "f", "frameWidth").toString());
		int q = Integer.parseInt(getPublisherVideoLayerAttribute(user, publisherVideo, "q", "frameWidth").toString());

		this.addSubscriber(user, false);
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-2 .connect-btn")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches(0, "participantConnected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "participantConnected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(2, "trackSubscribed", "RoomEvent", 1);

		// Manually change video quality of first subscriber to q
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-1", "LOW");

		// Manually change video quality of second subscriber to f
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-2", "HIGH");

		subscriberVideo1 = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		WebElement subscriberVideo2 = user.getDriver().findElement(By.cssSelector("#openvidu-instance-2 video.remote"));

		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo1, q);
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo2, f);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo2);

		WebElement secondSubscriberToggle = user.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-2 .toggle-video-enabled"));
		secondSubscriberToggle.click();

		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", false);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "f", false);

		firstSubscriberToggle = user.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-enabled"));
		firstSubscriberToggle.click();
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", false);

		secondSubscriberToggle = user.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-2 .toggle-video-enabled"));
		secondSubscriberToggle.click();

		// Manually change video quality of second subscriber to h
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-2", "MEDIUM");

		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "f", false);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Server API MutePublishedTrack")
	void serverApiMutePublishedTrackTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Server API MutePublishedTrack");

		// Only video publisher with simulcast, dynacast and 3 layers
		this.addOnlyPublisherVideo(user, false, false, false);
		// Only subscriber without adaptive stream
		this.addSubscriber(user, false);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one audio track");

		user.getDriver().findElement(By.cssSelector("#room-api-btn-0")).click();
		Thread.sleep(300);
		user.getDriver().findElement(By.cssSelector("#force-unpublish-api-btn")).click();
		user.getEventManager().waitUntilEventReaches("trackMuted", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackMuted", "ParticipantEvent", 2);
		user.getEventManager().clearAllCurrentEvents();

		user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .mute-unmute-video")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches("trackUnmuted", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("trackUnmuted", "ParticipantEvent", 2);
		user.getEventManager().clearAllCurrentEvents();

		gracefullyLeaveParticipants(user, 2);
	}

	// The tracks a browser keeps sending while muted: livekit-client mutes a
	// microphone or a screen share by disabling its MediaStreamTrack, which sends
	// silence or black frames (a muted camera is stopped, and sends nothing)
	private static final String[] TRACKS_SENDING_WHILE_MUTED = { "microphone", "screen_share" };
	// LiveKit sends a subscriber 1 s of silence when it mutes an audio track
	private static final long MUTE_SETTLE_MILLIS = 2500;
	// How long a muted track is watched for media reaching the subscriber
	private static final long MUTED_WATCH_MILLIS = 4000;

	/**
	 * A microphone and a screen share muted when their publisher reconnects from
	 * scratch: livekit-client publishes them again, under new track ids, already
	 * muted, and the browser keeps sending silence and black frames for them. The
	 * server must forward nothing of them until they are unmuted, as it does for
	 * a track muted after it was published, which is checked first. With
	 * mediasoup, which stops the media of a muted track at its Producer, the
	 * Producer of a track published already muted was never paused.
	 */
	@Test
	@DisplayName("Tracks published again muted forward nothing until unmuted")
	void tracksRepublishedMutedForwardNothingTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Tracks published again muted forward nothing until unmuted");

		// Microphone publisher, which then shares its screen, and a subscriber
		// without adaptive stream, which would disable a video it does not show
		this.addOnlyPublisherAudio(user);
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 1);
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .add-screen-btn")).click();
		user.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "RoomEvent", 2);
		Map<String, RemoteTrackMedia> published = this.waitUntilRemoteMediaFlows(user, 1);

		// Muted once published: nothing reaches the subscriber
		this.setLocalTracksMuted(user, 0, true);
		user.getEventManager().waitUntilEventReaches(1, "trackMuted", "RoomEvent", 2);
		this.assertNoRemoteMedia(user, 1, "muted after being published");

		// A full reconnection publishes both again, already muted: still nothing
		this.simulateScenario(user, 0, "full-reconnect", 1);
		this.waitUntilRemoteTracksReplaced(user, 1, published);
		this.assertNoRemoteMedia(user, 1, "published again muted");

		// Unmuted, both reach the subscriber again
		this.setLocalTracksMuted(user, 0, false);
		user.getEventManager().waitUntilEventReaches(1, "trackUnmuted", "RoomEvent", 2);
		this.waitUntilRemoteMediaFlows(user, 1);

		gracefullyLeaveParticipants(user, 2);
	}

	/**
	 * A remote track of a testapp instance: its source, LiveKit track id and mute
	 * state, and the media it received per SSRC of its inbound-rtp stats (frames
	 * decoded for video, packets for audio). A renewed subscription can reuse the
	 * RTCRtpReceiver of an earlier one, so the media is told by SSRC.
	 */
	private record RemoteTrackMedia(String source, String sid, boolean muted, Map<String, Long> received) {

		/** Whether a stream of this track received media since that earlier reading. */
		boolean receivedSince(RemoteTrackMedia earlier) {
			return received.entrySet().stream().anyMatch(stream -> stream.getValue() > (earlier == null ? 0L
					: earlier.received.getOrDefault(stream.getKey(), 0L)));
		}
	}

	/**
	 * Every remote track of the livekit-client Room window[arguments[0]], as a
	 * JSON array of { source, sid, muted, received: { ssrc: count } }
	 */
	private static final String REMOTE_TRACK_MEDIA = "const [room, done] = [window[arguments[0]], arguments[1]];"
			+ "const publications = [];"
			+ "room.remoteParticipants.forEach(p => p.trackPublications.forEach(pub => publications.push(pub)));"
			+ "Promise.all(publications.map(pub => (pub.track ? pub.track.getRTCStatsReport() : Promise.resolve())"
			+ "  .catch(() => undefined)"
			+ "  .then(report => {"
			+ "    const received = {};"
			+ "    report?.forEach(s => {"
			+ "      if (s.type === 'inbound-rtp') received[s.ssrc] = (s.kind === 'video' ? s.framesDecoded : s.packetsReceived) || 0;"
			+ "    });"
			+ "    return { source: pub.source, sid: pub.trackSid, muted: pub.isMuted, subscribed: !!pub.track, received };"
			+ "  })))"
			+ ".then(list => done(JSON.stringify(list)), e => done(JSON.stringify(String(e))));";

	/**
	 * The subscribed remote tracks of a testapp instance whose source is one of
	 * TRACKS_SENDING_WHILE_MUTED, by source, or null while a source has none or
	 * more than one (a track being replaced by another one).
	 */
	private Map<String, RemoteTrackMedia> getRemoteTrackMedia(OpenViduTestappUser user, int instance) {
		String json = (String) ((JavascriptExecutor) user.getDriver()).executeAsyncScript(REMOTE_TRACK_MEDIA,
				"room_" + instance);
		JsonElement tracks = JsonParser.parseString(json);
		Assertions.assertTrue(tracks.isJsonArray(), "Remote tracks of testapp instance " + instance + ": " + json);
		Map<String, RemoteTrackMedia> bySource = new LinkedHashMap<>();
		for (JsonElement element : tracks.getAsJsonArray()) {
			JsonObject track = element.getAsJsonObject();
			String source = track.get("source").getAsString();
			if (!List.of(TRACKS_SENDING_WHILE_MUTED).contains(source) || !track.get("subscribed").getAsBoolean()) {
				continue;
			}
			Map<String, Long> received = new LinkedHashMap<>();
			track.getAsJsonObject("received").entrySet()
					.forEach(stream -> received.put(stream.getKey(), stream.getValue().getAsLong()));
			if (bySource.put(source, new RemoteTrackMedia(source, track.get("sid").getAsString(),
					track.get("muted").getAsBoolean(), received)) != null) {
				return null;
			}
		}
		return bySource.size() == TRACKS_SENDING_WHILE_MUTED.length ? bySource : null;
	}

	/**
	 * Waits until every remote track of TRACKS_SENDING_WHILE_MUTED of a testapp
	 * instance receives media, and returns them.
	 */
	private Map<String, RemoteTrackMedia> waitUntilRemoteMediaFlows(OpenViduTestappUser user, int instance)
			throws Exception {
		final Map<String, RemoteTrackMedia> start = this.getRemoteTrackMedia(user, instance);
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		Map<String, RemoteTrackMedia> now = start;
		while (System.currentTimeMillis() < deadline) {
			Thread.sleep(500);
			now = this.getRemoteTrackMedia(user, instance);
			if (now != null && now.values().stream()
					.allMatch(track -> track.receivedSince(start == null ? null : start.get(track.source())))) {
				return now;
			}
		}
		Assertions.fail("Testapp instance " + instance + " should receive media of every track of "
				+ List.of(TRACKS_SENDING_WHILE_MUTED) + ": " + start + " -> " + now);
		return null;
	}

	/**
	 * Waits until a testapp instance has replaced every remote track of
	 * TRACKS_SENDING_WHILE_MUTED with a new one, as its publisher publishes them
	 * again after a full reconnection.
	 */
	private void waitUntilRemoteTracksReplaced(OpenViduTestappUser user, int instance,
			Map<String, RemoteTrackMedia> previous) throws Exception {
		final long deadline = System.currentTimeMillis() + WAIT_UNTIL_MAX_MILLIS;
		Map<String, RemoteTrackMedia> now = null;
		while (System.currentTimeMillis() < deadline) {
			now = this.getRemoteTrackMedia(user, instance);
			if (now != null
					&& now.values().stream().noneMatch(track -> track.sid().equals(previous.get(track.source()).sid()))) {
				return;
			}
			Thread.sleep(250);
		}
		Assertions.fail("Testapp instance " + instance + " should get new tracks of " + previous.keySet()
				+ " after their publisher's full reconnection: " + previous + " -> " + now);
	}

	/**
	 * The remote tracks of TRACKS_SENDING_WHILE_MUTED of a testapp instance are
	 * muted and receive no media for MUTED_WATCH_MILLIS, once MUTE_SETTLE_MILLIS
	 * have passed.
	 */
	private void assertNoRemoteMedia(OpenViduTestappUser user, int instance, String when) throws Exception {
		Thread.sleep(MUTE_SETTLE_MILLIS);
		Map<String, RemoteTrackMedia> before = this.getRemoteTrackMedia(user, instance);
		Assertions.assertNotNull(before, "Testapp instance " + instance + " should have one track of each of "
				+ List.of(TRACKS_SENDING_WHILE_MUTED) + " while they are " + when);
		Thread.sleep(MUTED_WATCH_MILLIS);
		Map<String, RemoteTrackMedia> after = this.getRemoteTrackMedia(user, instance);
		Assertions.assertNotNull(after, "Testapp instance " + instance + " should keep one track of each of "
				+ List.of(TRACKS_SENDING_WHILE_MUTED) + " while they are " + when);
		List<String> forwarded = new ArrayList<>();
		for (RemoteTrackMedia track : after.values()) {
			RemoteTrackMedia earlier = before.get(track.source());
			Assertions.assertTrue(track.muted(), "The " + track.source() + " track must be muted while " + when + ": "
					+ track);
			Assertions.assertEquals(earlier.sid(), track.sid(), "The " + track.source() + " track was replaced while "
					+ when + ": " + earlier + " -> " + track);
			if (track.receivedSince(earlier)) {
				forwarded.add(earlier + " -> " + track);
			}
		}
		Assertions.assertTrue(forwarded.isEmpty(), "The server forwarded media of tracks " + when + ": " + forwarded);
	}

	/**
	 * Mutes or unmutes the local tracks of TRACKS_SENDING_WHILE_MUTED of a testapp
	 * instance, as an application does (LocalTrackPublication.mute / unmute).
	 */
	private void setLocalTracksMuted(OpenViduTestappUser user, int instance, boolean muted) {
		Object error = ((JavascriptExecutor) user.getDriver()).executeAsyncScript(
				"const [room, muted, sources, done] = [window[arguments[0]], arguments[1], arguments[2], arguments[3]];"
						+ "const publications = [...room.localParticipant.trackPublications.values()]"
						+ "  .filter(p => sources.includes(p.source));"
						+ "if (publications.length !== sources.length) {"
						+ "  done('local tracks: ' + publications.map(p => p.source)); return;"
						+ "}"
						+ "Promise.all(publications.map(p => muted ? p.mute() : p.unmute()))"
						+ "  .then(() => done(null), e => done(String(e)));",
				"room_" + instance, muted, List.of(TRACKS_SENDING_WHILE_MUTED));
		Assertions.assertNull(error, "Testapp instance " + instance + " could not " + (muted ? "mute" : "unmute")
				+ " its tracks of " + List.of(TRACKS_SENDING_WHILE_MUTED) + ": " + error);
	}

	@Test
	@DisplayName("Speaker detection")
	void speakerDetectionTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chromeFakeAudio");

		log.info("Speaker detection");

		// Only audio publisher
		this.addOnlyPublisherAudio(user);
		// Only subscriber
		this.addSubscriber(user, true);

		for (int n = 0; n < 2; n++) {
			user.getDriver().findElement(By.id("room-events-btn-" + n)).sendKeys(Keys.ENTER);
			Thread.sleep(300);
			user.getDriver().findElement(By.cssSelector("button[name='activeSpeakersChanged']")).sendKeys(Keys.ENTER);
			user.getDriver().findElement(By.cssSelector("button[name='isSpeakingChanged']")).sendKeys(Keys.ENTER);
			user.getDriver().findElement(By.id("close-dialog-btn")).sendKeys(Keys.ENTER);
			Thread.sleep(300);
		}

		List<JsonObject> events = new ArrayList<>();
		user.getEventManager().on("activeSpeakersChanged", "RoomEvent", ev -> {
			events.add(JsonParser.parseString(ev.toString()).getAsJsonObject());
		});

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches(0, "signalConnected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "connected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "connectionStateChanged", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "ParticipantEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "localTrackSubscribed", "ParticipantEvent", 1);

		user.getEventManager().waitUntilEventReaches(0, "signalConnected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "connected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(0, "connectionStateChanged", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscriptionStatusChanged", "RoomEvent", 2);

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(0, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(2, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "audio.remote", true, false),
				"HTMLAudioElements were expected to have only one audio track");

		user.getEventManager().waitUntilEventReaches(0, "activeSpeakersChanged", "RoomEvent", 5);
		user.getEventManager().waitUntilEventReaches(0, "isSpeakingChanged", "ParticipantEvent", 5);
		user.getEventManager().waitUntilEventReaches(1, "activeSpeakersChanged", "RoomEvent", 5);
		user.getEventManager().waitUntilEventReaches(1, "isSpeakingChanged", "ParticipantEvent", 5);

		user.getEventManager().off("activeSpeakersChanged", "RoomEvent");

		Collection<JsonObject> finalList = ImmutableList.copyOf(events);
		finalList.forEach(event -> {
			JsonArray speakers = event.get("eventContent").getAsJsonObject().get("speakers").getAsJsonArray();
			if (speakers.size() > 0) {
				Assertions.assertEquals(1, speakers.size(), "Wrong number of speakers");
				JsonObject participant = speakers.get(0).getAsJsonObject();
				Assertions.assertEquals("TestParticipant0", participant.get("identity").getAsString(),
						"Wrong speaker identity");
			}
		});

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Simulcast enabled")
	void simulcastEnabledTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Simulcast enabled");

		// Only video publisher with simulcast without dynacast
		this.addOnlyPublisherVideo(user, true, false, true);
		// Only subscriber without adaptive stream
		this.addSubscriber(user, false);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one audio track");

		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));
		Assertions.assertEquals(3, countNumberOfPublishedLayers(user, publisherVideo),
				"Wrong number of published layers");
		this.waitUntilPublisherLayerActive(user, publisherVideo, "f", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);
		int f = getPublisherVideoLayerAttribute(user, publisherVideo, "f", "frameWidth").getAsInt();
		int h = getPublisherVideoLayerAttribute(user, publisherVideo, "h", "frameWidth").getAsInt();
		int q = getPublisherVideoLayerAttribute(user, publisherVideo, "q", "frameWidth").getAsInt();

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));

		// Video quality of subscriber should be by default f
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, f);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		// Manually change video quality of subscriber to h
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-1", "MEDIUM");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, h);

		// Manually change video quality of subscriber to q
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-1", "LOW");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, q);

		// Manually change video quality of subscriber to f
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-1", "HIGH");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, f);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Simulcast disabled")
	void simulcastDisabledTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Simulcast disabled");

		// Only video publisher without simulcast
		this.addOnlyPublisherVideo(user, false, false, true);
		// Only subscriber without adaptive stream
		this.addSubscriber(user, false);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one audio track");

		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));
		Assertions.assertEquals(1, countNumberOfPublishedLayers(user, publisherVideo),
				"Wrong number of published layers");

		JsonObject publishedLayer = this.getLayersAsJsonArray(user, publisherVideo).get(0).getAsJsonObject();
		String scalabilityMode = publishedLayer.get("scalabilityMode").getAsString();
		Assertions.assertEquals("L1T1", scalabilityMode, "Wrong number of published layers");

		int frameWidth = publishedLayer.get("frameWidth").getAsInt();
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, frameWidth);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Adaptive stream disabled Dynacast disabled")
	void adaptiveStreamDisabledDynacastDisabledTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Adaptive stream disabled Dynacast disabled");

		// Only video publisher
		this.addOnlyPublisherVideo(user, true, false, false);
		// Only subscriber
		this.addSubscriber(user, false);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscriptionStatusChanged", "RoomEvent", 2);

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));

		// Subscriber should settle in 640p
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 640);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		changeElementSize(user, subscriberVideo, 1000, 700);
		Thread.sleep(2000);
		int newFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);

		Assertions.assertEquals(640, newFrameWidth,
				"With adaptive stream disabled subscriber's track resolution should NOT change");

		int oldFrameWidth = newFrameWidth;
		changeElementSize(user, subscriberVideo, 100, 30);
		Thread.sleep(3000);
		newFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);

		Assertions.assertEquals(oldFrameWidth, newFrameWidth,
				"With adaptive stream disabled subscriber's track resolution should NOT change");

		oldFrameWidth = newFrameWidth;
		oldFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		changeElementSize(user, subscriberVideo, 1000, 700);
		Thread.sleep(3000);
		newFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);

		Assertions.assertEquals(oldFrameWidth, newFrameWidth,
				"With adaptive stream disabled subscriber's track resolution should NOT change");

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Adaptive stream enabled Dynacast disabled")
	void adaptiveStreamEnabledDynacastDisabledTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Adaptive stream enabled Dynacast disabled");

		// Only video publisher
		this.addOnlyPublisherVideo(user, true, false, false);
		// Only subscriber
		this.addSubscriber(user, true);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscriptionStatusChanged", "RoomEvent", 2);

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");

		// Some time to let subscriber's video stabilize its first resolution
		Thread.sleep(2000);

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one audio track");

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		int frameWidth;

		frameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		changeElementSize(user, subscriberVideo, 500, 300);
		this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, frameWidth, true);

		frameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		changeElementSize(user, subscriberVideo, 80, 40);
		this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, frameWidth, false);

		frameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		changeElementSize(user, subscriberVideo, 1000, 700);
		this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, frameWidth, true);

		frameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		changeElementSize(user, subscriberVideo, 120, 80);
		this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, frameWidth, false);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Dynacast enabled adaptive stream disabled")
	void dynacastEnabledAdaptiveStreamDisabledTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Dynacast enabled adaptive stream disabled");

		// Only video publisher
		this.addOnlyPublisherVideo(user, true, true, false);

		user.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));

		// With no subscribers and dynacast enabled, all published layers should finally
		// reach inactive state
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", false);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", false);

		// Only subscriber
		this.addSubscriber(user, false);

		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .connect-btn")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches(0, "localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscriptionStatusChanged", "RoomEvent", 2);
		user.getEventManager().clearAllCurrentEvents();

		// After subscription all layers should be active
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", true);

		// With adaptive stream disabled, it doesn't matter the subscription video is
		// small. All layers will remain active
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		changeElementSize(user, subscriberVideo, 100, 30);
		Thread.sleep(4000);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", true);

		// After unsubscription, all layers will be paused in publisher
		WebElement toggleSubscriptionBtn = user.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-subscribed"));
		toggleSubscriptionBtn.click();
		user.getEventManager().waitUntilEventReaches(1, "trackUnsubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscriptionStatusChanged", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", false);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", false);

		// After re-subscription, all layers will be active in publisher
		toggleSubscriptionBtn.click();
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscriptionStatusChanged", "RoomEvent", 2);
		user.getEventManager().clearAllCurrentEvents();

		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", true);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Dynacast enabled adaptive stream enabled")
	void dynacastEnabledAdaptiveStreamEnabledTest() throws Exception {

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Dynacast enabled adaptive stream enabled");

		// Only video publisher with 1 spatial layer and 3 temporal layers (L1T3)
		this.addOnlyPublisherVideo(user, true, true, true);

		user.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		// Add only subscriber
		this.addSubscriber(user, true);

		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .connect-btn")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches(0, "localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscriptionStatusChanged", "RoomEvent", 2);
		user.getEventManager().clearAllCurrentEvents();

		// Half and full video layers should reach disabled status with a small video in
		// the subscriber side
		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		changeElementSize(user, subscriberVideo, 100, 30);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", false);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "f", false);

		int publisherActiveFrameWidth = this.getPublisherVideoLayerAttribute(user, publisherVideo, "q", "frameWidth")
				.getAsInt();
		int subscriberFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		Assertions.assertEquals(publisherActiveFrameWidth, subscriberFrameWidth,
				"Wrong publisher and subscriber video frameWidth");
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		// All video layers should reach enabled status with a big video in the
		// subscriber side
		changeElementSize(user, subscriberVideo, 1000, 500);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "f", true);

		publisherActiveFrameWidth = this.getPublisherVideoLayerAttribute(user, publisherVideo, "f", "frameWidth")
				.getAsInt();
		waitUntilSubscriberFrameWidthIs(user, subscriberVideo, publisherActiveFrameWidth);
		subscriberFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		Assertions.assertEquals(publisherActiveFrameWidth, subscriberFrameWidth,
				"Wrong publisher and subscriber video frameWidth");

		// Half and quarter video layers should reach enabled status with a medium video
		// in the subscriber side
		changeElementSize(user, subscriberVideo, 500, 300);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "q", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "h", true);
		this.waitUntilPublisherLayerActive(user, publisherVideo, "f", false);

		publisherActiveFrameWidth = this.getPublisherVideoLayerAttribute(user, publisherVideo, "h", "frameWidth")
				.getAsInt();
		subscriberFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		Assertions.assertEquals(publisherActiveFrameWidth, subscriberFrameWidth,
				"Wrong publisher and subscriber video frameWidth");

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("Simulcast disabled dynacast enabled")
	void simulcastDisabledDynacastEnabledTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Simulcast disabled dynacast enabled");

		// Only video publisher with simulcast without dynacast
		this.addOnlyPublisherVideo(user, false, true, false);
		// Only subscriber with adaptive stream
		this.addSubscriber(user, true);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one audio track");

		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));
		Assertions.assertEquals(1, countNumberOfPublishedLayers(user, publisherVideo),
				"Wrong number of published layers");

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));

		long bytesReceived = this.getSubscriberVideoBytesReceived(user, subscriberVideo);
		long bytesSent = this.getPublisherVideoLayerAttribute(user, publisherVideo, null, "bytesSent").getAsLong();
		long framesEncoded = this.getPublisherVideoLayerAttribute(user, publisherVideo, null, "framesEncoded")
				.getAsLong();

		Thread.sleep(3000);

		this.waitUntilSubscriberBytesReceivedIncrease(user, subscriberVideo, bytesReceived);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		this.waitUntilPublisherLayerActive(user, publisherVideo, null, true);
		this.waitUntilPublisherBytesSentIncrease(user, publisherVideo, null, bytesSent);
		this.waitUntilPublisherFramesEncodedIncrease(user, publisherVideo, null, framesEncoded);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@DisplayName("SVC VP9 adaptive stream disabled dynacast disabled")
	void svcVP9AdaptiveStreamDisabledDynacastDisabledTest() throws Exception {
		svcAdaptiveStreamDisabledDynacastDisabledTest("vp9");
	}

	@Test
	@DisplayName("SVC VP9 adaptive stream enabled dynacast disabled")
	void svcVP9AdaptiveStreamEnabledDynacastDisabledTest() throws Exception {
		svcAdaptiveStreamEnabledDynacastDisabledTest("vp9");
	}

	@Test
	@DisplayName("SVC VP9 dynacast enabled")
	void svcVP9DynacastEnabledTest() throws Exception {
		svcDynacastEnabledTest("vp9");
	}

	@Test
	@DisplayName("SVC VP9 dynacast disabled")
	void svcVP9DynacastDisabledTest() throws Exception {
		svcDynacastDisabledTest("vp9");
	}

	@Test
	@DisplayName("SVC AV1 adaptive stream disabled dynacast disabled")
	void svcAV1AdaptiveStreamDisabledDynacastDisabledTest() throws Exception {
		svcAdaptiveStreamDisabledDynacastDisabledTest("av1");
	}

	@Test
	@DisplayName("SVC AV1 adaptive stream enabled dynacast disabled")
	void svcAV1AdaptiveStreamEnabledDynacastDisabledTest() throws Exception {
		svcAdaptiveStreamEnabledDynacastDisabledTest("av1");
	}

	@Test
	@DisplayName("SVC AV1 dynacast enabled")
	void svcAV1DynacastEnabledTest() throws Exception {
		svcDynacastEnabledTest("av1");
	}

	@Test
	@DisplayName("SVC AV1 dynacast disabled")
	void svcAV1DynacastDisabledTest() throws Exception {
		svcDynacastDisabledTest("av1");
	}

	private void svcAdaptiveStreamDisabledDynacastDisabledTest(String codec) throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("SVC {} adaptive stream disabled dynacast disabled", codec.toUpperCase());

		this.addPublisher(user, false, false, false, false, false, true, 1920, 1080, "L2T2");
		this.forceCodec(user, 0, codec);
		this.addSubscriber(user, false);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscriptionStatusChanged", "RoomEvent", 2);

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));

		// Check subscriber video codec
		String subscriberCodec = this.getSubscriberVideoCodec(user, subscriberVideo);
		Assertions.assertEquals("video/" + codec.toUpperCase(), subscriberCodec);

		// Subscriber should settle in 1920x1080p
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		changeElementSize(user, subscriberVideo, 1000, 700);
		Thread.sleep(2000);
		int newFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);

		Assertions.assertEquals(1920, newFrameWidth,
				"With adaptive stream disabled subscriber's track resolution should NOT change");

		int oldFrameWidth = newFrameWidth;
		changeElementSize(user, subscriberVideo, 100, 30);
		Thread.sleep(3000);
		newFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);

		Assertions.assertEquals(oldFrameWidth, newFrameWidth,
				"With adaptive stream disabled subscriber's track resolution should NOT change");

		oldFrameWidth = newFrameWidth;
		oldFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		changeElementSize(user, subscriberVideo, 1000, 700);
		Thread.sleep(3000);
		newFrameWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);

		Assertions.assertEquals(oldFrameWidth, newFrameWidth,
				"With adaptive stream disabled subscriber's track resolution should NOT change");

		gracefullyLeaveParticipants(user, 2);
	}

	private void svcAdaptiveStreamEnabledDynacastDisabledTest(String codec) throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("SVC {} adaptive stream enabled dynacast disabled", codec.toUpperCase());

		this.addPublisher(user, false, false, false, false, false, true, 1920, 1080, "L2T2");
		this.forceCodec(user, 0, codec);
		this.addSubscriber(user, true);

		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 4);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscriptionStatusChanged", "RoomEvent", 2);

		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(2, numberOfVideos, "Wrong number of videos");
		final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
		Assertions.assertEquals(0, numberOfAudios, "Wrong number of audios");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));

		// Check subscriber video codec
		String subscriberCodec = this.getSubscriberVideoCodec(user, subscriberVideo);
		Assertions.assertEquals("video/" + codec.toUpperCase(), subscriberCodec);

		this.waitUntilSubscriberFramesPerSecondNotZero(user, subscriberVideo);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		// With adaptive stream enabled the subscriber's track resolution follows the
		// size of its video element. Each resolution is waited for, and not read once
		// after a fixed time, because how long a change takes varies. On an idle
		// machine, with mediasoup: between 0.9 and 1.4 seconds in 59 changes of 60, and
		// 2.6 seconds in the other one, the first change of its test. With pion:
		// between 0.26 and 0.35 seconds in 60 changes
		changeElementSize(user, subscriberVideo, 1000, 700);
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);

		changeElementSize(user, subscriberVideo, 100, 30);
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 960);

		changeElementSize(user, subscriberVideo, 1000, 700);
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);

		gracefullyLeaveParticipants(user, 2);
	}

	private void svcDynacastEnabledTest(String codec) throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("SVC {} dynacast enabled", codec.toUpperCase());

		// With SVC, dynacast only pauses the entire stream and not individual layers

		this.addPublisher(user, false, false, true, false, false, true, 1920, 1080, "L2T2");
		this.forceCodec(user, 0, codec);

		user.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));

		// With no subscribers and dynacast enabled, the entire SVC stream should
		// finally reach inactive state
		this.waitUntilPublisherLayerActive(user, publisherVideo, null, false);

		// Only subscriber
		this.addSubscriber(user, false);

		user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 .connect-btn")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches(0, "localTrackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscriptionStatusChanged", "RoomEvent", 2);
		user.getEventManager().clearAllCurrentEvents();

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));

		// Check subscriber video codec
		String subscriberCodec = this.getSubscriberVideoCodec(user, subscriberVideo);
		Assertions.assertEquals("video/" + codec.toUpperCase(), subscriberCodec);

		// After subscription all layers should be active
		this.waitUntilPublisherLayerActive(user, publisherVideo, null, true);

		// Even after forcing the low quality layer in the subscriber, with dynacast
		// enabled, the entire SVC stream should remain active in publisher
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-1", "LOW");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 960);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		long framesEncoded = this.getPublisherVideoLayerAttribute(user, publisherVideo, null, "framesEncoded")
				.getAsLong();

		Thread.sleep(4000);
		this.waitUntilPublisherLayerActive(user, publisherVideo, null, true);
		// And active means actually encoding, not just a layer flagged as active
		this.waitUntilPublisherFramesEncodedIncrease(user, publisherVideo, null, framesEncoded);

		// Only after pausing the subscriber track, the entire SVC stream should reach
		// inactive state in publisher
		WebElement toggleVideoBtn = user.getDriver()
				.findElement(By.cssSelector("#openvidu-instance-1 .toggle-video-enabled"));
		toggleVideoBtn.click();
		this.waitUntilPublisherLayerActive(user, publisherVideo, null, false);

		toggleVideoBtn.click();
		this.waitUntilPublisherLayerActive(user, publisherVideo, null, true);

		gracefullyLeaveParticipants(user, 2);
	}

	private void svcDynacastDisabledTest(String codec) throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("SVC {} dynacast disabled", codec.toUpperCase());

		this.addPublisher(user, false, false, false, false, false, true, 1920, 1080, "L2T2");
		this.forceCodec(user, 0, codec);

		user.getDriver().findElement(By.className("connect-btn")).sendKeys(Keys.ENTER);

		user.getEventManager().waitUntilEventReaches("signalConnected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		user.getEventManager().waitUntilEventReaches("connectionStateChanged", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 1);
		user.getEventManager().clearAllCurrentEvents();

		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));

		// With no subscribers and dynacast disabled, the SVC stream should remain
		// active in publisher
		this.waitUntilPublisherLayerActive(user, publisherVideo, null, true);
		long framesEncoded = this.getPublisherVideoLayerAttribute(user, publisherVideo, null, "framesEncoded")
				.getAsLong();
		Thread.sleep(8000);
		this.waitUntilPublisherLayerActive(user, publisherVideo, null, true);
		// And active means actually encoding, not just a layer flagged as active
		this.waitUntilPublisherFramesEncodedIncrease(user, publisherVideo, null, framesEncoded);

		gracefullyLeaveParticipants(user, 1);
	}

	@Test
	@DisplayName("SVC VP9 (L1T1)")
	void svcVP9L1T1Test() throws Exception {
		svcTest("VP9", "L1T1", false);
	}

	@Test
	@DisplayName("SVC VP9 (L2T2)")
	void svcVP9L2T2Test() throws Exception {
		svcTest("VP9", "L2T2", false);
	}

	@Test
	@DisplayName("SVC VP9 (L2T2_KEY)")
	void svcVP9L2T2_KEYTest() throws Exception {
		svcTest("VP9", "L2T2_KEY", false);
	}

	@Test
	@DisplayName("SVC VP9 (L3T3)")
	void svcVP9L3T3Test() throws Exception {
		svcTest("VP9", "L3T3", false);
	}

	@Test
	@DisplayName("SVC VP9 (L3T3_KEY)")
	void svcVP9L3T3_KEYTest() throws Exception {
		svcTest("VP9", "L3T3_KEY", false);
	}

	@Test
	@DisplayName("SVC VP9 (L2T1_KEY)")
	void svcVP9L2T1_KEYTest() throws Exception {
		svcTest("VP9", "L2T1_KEY", false);
	}

	@Test
	@DisplayName("SVC VP9 (L3T1)")
	void svcVP9L3T1Test() throws Exception {
		svcTest("VP9", "L3T1", false);
	}

	@Test
	@DisplayName("SVC VP9 (L3T2_KEY)")
	void svcVP9L3T2_KEYTest() throws Exception {
		svcTest("VP9", "L3T2_KEY", false);
	}

	@Test
	@DisplayName("SVC AV1 (L1T1)")
	void svcAV1L1T1Test() throws Exception {
		svcTest("AV1", "L1T1", false);
	}

	@Test
	@DisplayName("SVC AV1 (L2T2)")
	void svcAV1L2T2Test() throws Exception {
		svcTest("AV1", "L2T2", false);
	}

	@Test
	@DisplayName("SVC AV1 (L2T2_KEY)")
	void svcAV1L2T2_KEYTest() throws Exception {
		svcTest("AV1", "L2T2_KEY", false);
	}

	@Test
	@DisplayName("SVC AV1 (L3T3)")
	void svcAV1L3T3Test() throws Exception {
		svcTest("AV1", "L3T3", false);
	}

	@Test
	@DisplayName("SVC AV1 (L3T3_KEY)")
	void svcAV1L3T3_KEYTest() throws Exception {
		svcTest("AV1", "L3T3_KEY", false);
	}

	@Test
	@DisplayName("SVC AV1 (L2T1_KEY)")
	void svcAV1L2T1_KEYTest() throws Exception {
		svcTest("AV1", "L2T1_KEY", false);
	}

	@Test
	@DisplayName("SVC AV1 (L3T1)")
	void svcAV1L3T1Test() throws Exception {
		svcTest("AV1", "L3T1", false);
	}

	@Test
	@DisplayName("SVC AV1 (L3T2_KEY)")
	void svcAV1L3T2_KEYTest() throws Exception {
		svcTest("AV1", "L3T2_KEY", false);
	}

	@Test
	@DisplayName("SVC VP9 (L1T1) adaptiveStream")
	void svcVP9L1T1AdaptiveStreamTest() throws Exception {
		svcTest("VP9", "L1T1", true);
	}

	@Test
	@DisplayName("SVC VP9 (L2T2) adaptiveStream")
	void svcVP9L2T2AdaptiveStreamTest() throws Exception {
		svcTest("VP9", "L2T2", true);
	}

	@Test
	@DisplayName("SVC VP9 (L2T2_KEY) adaptiveStream")
	void svcVP9L2T2_KEYAdaptiveStreamTest() throws Exception {
		svcTest("VP9", "L2T2_KEY", true);
	}

	@Test
	@DisplayName("SVC VP9 (L3T3) adaptiveStream")
	void svcVP9L3T3AdaptiveStreamTest() throws Exception {
		svcTest("VP9", "L3T3", true);
	}

	@Test
	@DisplayName("SVC VP9 (L3T3_KEY) adaptiveStream")
	void svcVP9L3T3_KEYAdaptiveStreamTest() throws Exception {
		svcTest("VP9", "L3T3_KEY", true);
	}

	@Test
	@DisplayName("SVC AV1 (L1T1) adaptiveStream")
	void svcAV1L1T1AdaptiveStreamTest() throws Exception {
		svcTest("AV1", "L1T1", true);
	}

	@Test
	@DisplayName("SVC AV1 (L2T2) adaptiveStream")
	void svcAV1L2T2AdaptiveStreamTest() throws Exception {
		svcTest("AV1", "L2T2", true);
	}

	@Test
	@DisplayName("SVC AV1 (L2T2_KEY) adaptiveStream")
	void svcAV1L2T2_KEYAdaptiveStreamTest() throws Exception {
		svcTest("AV1", "L2T2_KEY", true);
	}

	@Test
	@DisplayName("SVC AV1 (L3T3) adaptiveStream")
	void svcAV1L3T3AdaptiveStreamTest() throws Exception {
		svcTest("AV1", "L3T3", true);
	}

	@Test
	@DisplayName("SVC AV1 (L3T3_KEY) adaptiveStream")
	void svcAV1L3T3_KEYAdaptiveStreamTest() throws Exception {
		svcTest("AV1", "L3T3_KEY", true);
	}

	@Test
	@OnlyMediasoup // Pion seems to freeze sometimes on its own
	@DisplayName("SVC VP9 (L3T3) subscriber keeps playing when the publisher drops its top layer")
	void svcVP9L3T3PublisherDropsTopLayerNoFreezeTest() throws Exception {
		// TEST FOR ISSUE:
		// https://github.com/OpenVidu/openvidu-pro-mediasoup#keep-the-temporal-layer-on-full-svc-spatial-downgrades
		// COMMIT FIX:
		// https://github.com/OpenVidu/openvidu-pro-mediasoup/commit/0f71434587c6a61d7d0dee9edefc638e58c2b7bc
		//
		// The RTP marker bit tells the subscriber where a picture ends: the publisher
		// puts it on the last packet of the highest spatial layer it encodes. When the
		// encoder stops producing its top layer (here: forced by re-capturing at a
		// resolution too small to host three spatial layers), the marker moves down to
		// a lower layer. An SFU that only marks the end of the layer it is *currently*
		// forwarding, and clears the publisher's marker, leaves the subscriber without
		// any end-of-picture marker until its layer bookkeeping catches up: a freeze of
		// about 3 seconds. The subscriber must instead keep playing and simply follow
		// the publisher down to the new top layer.
		//
		// The time frozen is what tells, not the number of freezes: Chrome counts as one
		// any gap 150 ms longer than the usual one between two frames, which the
		// publisher re-capturing its video on a loaded machine can cause.
		final double maxFrozenSeconds = 1.5;
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addOnlyPublisherVideo(user, false, false, true, "L3T3");
		this.forceCodec(user, 0, "VP9");
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "ParticipantEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 2));

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		Assertions.assertEquals("video/VP9", this.getSubscriberVideoCodec(user, subscriberVideo));
		// Subscriber on the top spatial layer and decoding
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		JsonObject before = this.getSubscriberVideoLayer(user, subscriberVideo);
		long freezesBefore = this.getLayerCounter(before, "freezeCount");
		long framesDecodedBefore = this.getLayerCounter(before, "framesDecoded");
		Assertions.assertTrue(freezesBefore >= 0, "freezeCount stat should be available");
		Assertions.assertTrue(before.has("totalFreezesDuration"), "totalFreezesDuration stat should be available");
		user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
		Thread.sleep(300);

		// Publisher re-captures at 640x360: an L3T3 encoder cannot host three spatial
		// layers
		// at that size, so it stops producing the top one
		final long switchStart = System.currentTimeMillis();
		this.selectMatOption(user, "#openvidu-instance-0 #restart-video-resolution", "640x360");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 640);
		final long switchMillis = System.currentTimeMillis() - switchStart;
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		JsonObject after = this.getSubscriberVideoLayer(user, subscriberVideo);
		long freezesAfter = this.getLayerCounter(after, "freezeCount");
		long framesDecodedAfter = this.getLayerCounter(after, "framesDecoded");
		user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
		Thread.sleep(300);
		final double frozenSeconds = this.freezesDuration(after) - this.freezesDuration(before);
		final String summary = String.format(Locale.ROOT,
				"subscriber reached 640 wide in %d ms, freezeCount %d -> %d (%.2f s frozen), framesDecoded %d -> %d",
				switchMillis, freezesBefore, freezesAfter, frozenSeconds, framesDecodedBefore, framesDecodedAfter);
		log.info("[SVC] publisher dropped its top layer: {}", summary);
		Assertions.assertTrue(frozenSeconds < maxFrozenSeconds,
				"The subscriber's video froze while the publisher dropped its top spatial layer: " + summary);

		// And it must be able to follow the publisher back up (this needs a keyframe)
		this.selectMatOption(user, "#openvidu-instance-0 #restart-video-resolution", "1920x1080");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		gracefullyLeaveParticipants(user, 2);
	}

	@Test
	@OnlyMediasoup // Pion seems to drop frames on its own
	@DisplayName("SVC VP9 (L3T3) spatial downgrades do not drop frames")
	void svcVP9L3T3SpatialDowngradeFramesDroppedTest() throws Exception {
		// TEST FOR ISSUE:
		// https://github.com/OpenVidu/openvidu-pro-mediasoup#keep-the-publishers-rtp-marker-bit-in-svc-consumers
		// COMMIT FIX:
		// https://github.com/OpenVidu/openvidu-pro-mediasoup/commit/3ee450958af481f9a7274a1758813689bd8559f2
		//
		// A spatial downgrade of a full-SVC stream must not trigger frame drops. The
		// SFU keeps forwarding the lower layers, so the subscriber can decode the exact
		// frame on which the switch happens. If the SFU truncates that frame (for
		// example by dropping the last packet of the target layer), the subscriber
		// discards it and the following ones until the next decodable frame, which
		// Chrome reports as inbound-rtp "framesDropped". This is only a downgrade
		// problem (upgrades wait for a keyframe and are always clean). The test repeats
		// the downgrade cycle several times for better detection.
		final int cycles = 10;
		final long maxDroppedFramesOnDowngrades = 18;

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addOnlyPublisherVideo(user, false, false, true, "L3T3");
		this.forceCodec(user, 0, "VP9");
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "ParticipantEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 2));

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		Assertions.assertEquals("video/VP9", this.getSubscriberVideoCodec(user, subscriberVideo));
		// Start from the top spatial layer (see svcTest for the ramp-up rationale)
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		long previousDropped = this.getLayerCounter(this.getSubscriberVideoLayer(user, subscriberVideo),
				"framesDropped");
		long droppedOnDowngrades = 0;
		long droppedOnUpgrades = 0;
		final String[] qualities = { "MEDIUM", "LOW", "HIGH" };
		final int[] widths = { 960, 480, 1920 };
		for (int cycle = 0; cycle < cycles; cycle++) {
			for (int i = 0; i < qualities.length; i++) {
				user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
				Thread.sleep(300);
				this.switchSubscriberSpatialLayer(user, subscriberVideo, false, qualities[i]);
				this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, widths[i]);
				// Give the decoder a moment to drain the pictures around the switch
				Thread.sleep(500);
				long dropped = this.getLayerCounter(this.getSubscriberVideoLayer(user, subscriberVideo),
						"framesDropped");
				long delta = dropped - previousDropped;
				previousDropped = dropped;
				boolean downgrade = !"HIGH".equals(qualities[i]);
				if (downgrade) {
					droppedOnDowngrades += delta;
				} else {
					droppedOnUpgrades += delta;
				}
				log.info("[SVC] cycle {} switch to {}: framesDropped +{} (total on downgrades: {}, on upgrades: {})",
						cycle, qualities[i], delta, droppedOnDowngrades, droppedOnUpgrades);
			}
		}
		user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();

		Assertions.assertTrue(droppedOnDowngrades <= maxDroppedFramesOnDowngrades,
				"Spatial downgrades should not make the subscriber drop frames, but " + droppedOnDowngrades
						+ " frames were dropped over " + (cycles * 2) + " downgrades (max allowed "
						+ maxDroppedFramesOnDowngrades + "). Frames dropped on upgrades: " + droppedOnUpgrades);

		gracefullyLeaveParticipants(user, 2);
	}

	private void svcTest(String codec, String scalabilityMode, boolean adaptiveStream) throws Exception {
		final String codecUpperCase = codec.toUpperCase();
		final long testStart = System.currentTimeMillis();
		log.info("[SVC] START test: codec={}, scalabilityMode={}, adaptiveStream={}", codec, scalabilityMode,
				adaptiveStream);
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addOnlyPublisherVideo(user, false, false, true, scalabilityMode);
		this.forceCodec(user, 0, codec);
		this.addSubscriber(user, adaptiveStream);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("localTrackSubscribed", "ParticipantEvent", 1);
		user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 2));
		// Publisher video
		WebElement publisherVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.local"));
		this.waitUntilVideoLayersNotEmpty(user, publisherVideo);
		Assertions.assertEquals(1, countNumberOfPublishedLayers(user, publisherVideo),
				"VP9 SVC publisher should expose a single encoding entry with scalabilityMode metadata");
		Assertions.assertEquals("video/" + codecUpperCase,
				getPublisherVideoLayerAttribute(user, publisherVideo, null, "codec").getAsString());
		Assertions.assertEquals(scalabilityMode,
				getPublisherVideoLayerAttribute(user, publisherVideo, null, "scalabilityMode").getAsString());

		// Subscriber video
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		String subscriberCodec = this.getSubscriberVideoCodec(user, subscriberVideo);
		Assertions.assertEquals("video/" + codecUpperCase, subscriberCodec);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		// Validate SVC by dynamically switching subscriber quality and checking
		// subscriber frameWidth transitions.
		// With adaptiveStream disabled, quality is switched manually through the
		// "max-video-quality" selector, which lets HIGH/MEDIUM/LOW be requested
		// explicitly. With adaptiveStream enabled, that manual selector has no
		// effect: the spatial layer is instead derived from the rendered size of
		// the subscriber's video element
		int spatialLayers = Integer.parseInt(scalabilityMode.substring(1, 2));
		if (!adaptiveStream && spatialLayers > 1) {
			this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);
		}
		int highWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
		user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
		Thread.sleep(300);

		this.waitUntilSubscriberBytesReceivedIncreasing(user, subscriberVideo);
		this.waitUntilSubscriberFramesPerSecondNotZero(user, subscriberVideo);

		if (spatialLayers == 1) {
			// A single spatial layer. Just ensure subscriber is properly receiving video
			Assertions.assertTrue(highWidth > 0, "Expected a positive frameWidth, but got " + highWidth);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		} else if (adaptiveStream) {
			// adaptiveStream picks the layer from the rendered size of the subscriber's
			// video element, so drive the layer changes by resizing that element. Only
			// two element sizes are used, so only the lowest and the highest spatial
			// layers are observable: with 3 spatial layers the middle one is never
			// visited. The default element size settles below the top layer, so the
			// first switch to HIGH must increase the received width.
			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "HIGH");
			this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, highWidth, true);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
			int bigWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
			user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
			Thread.sleep(300);

			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "LOW");
			this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, bigWidth, false);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
			int smallWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
			Assertions.assertTrue(bigWidth > smallWidth,
					"Expected the zoomed-in width to exceed the zoomed-out width, but got big=" + bigWidth
							+ ", small=" + smallWidth);
			user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
			Thread.sleep(300);

			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "HIGH");
			this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, smallWidth, true);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
			int finalBigWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
			Assertions.assertEquals(bigWidth, finalBigWidth,
					"Expected the zoomed-in width to be restored, but got first=" + bigWidth + ", second="
							+ finalBigWidth);
		} else if (spatialLayers >= 3) {
			// 3 spatial layers (e.g. L3T3_KEY): layers are LOW, MEDIUM, HIGH.
			// HIGH → MEDIUM → LOW, each a distinct lower resolution.
			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "MEDIUM");
			this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, highWidth, false);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
			int mediumWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
			user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
			Thread.sleep(300);

			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "LOW");
			this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, mediumWidth, false);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
			int lowWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
			Assertions.assertTrue(highWidth > mediumWidth && mediumWidth > lowWidth,
					"Expected HIGH > MEDIUM > LOW frame widths, but got HIGH=" + highWidth
							+ ", MEDIUM=" + mediumWidth + ", LOW=" + lowWidth);
			user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
			Thread.sleep(300);

			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "HIGH");
			this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, lowWidth, true);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		} else if (spatialLayers == 2) {
			// 2 spatial layers (e.g. L2T2): layers are LOW and MEDIUM only.
			// HIGH and MEDIUM both map to the highest spatial layer (same width).
			// Only LOW gives a distinct lower resolution.

			// 1. Switch to MEDIUM: should stay at the same width as HIGH
			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "MEDIUM");
			Thread.sleep(4000);
			int mediumWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
			Assertions.assertEquals(highWidth, mediumWidth,
					"With " + spatialLayers + " spatial layers, MEDIUM should equal HIGH width, but got HIGH="
							+ highWidth + ", MEDIUM=" + mediumWidth);
			user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
			Thread.sleep(300);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

			// 2. Switch to LOW: should decrease
			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "LOW");
			this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, mediumWidth, false);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
			int lowWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
			Assertions.assertTrue(highWidth > lowWidth,
					"Expected HIGH > LOW frame widths, but got HIGH=" + highWidth + ", LOW=" + lowWidth);
			user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
			Thread.sleep(300);

			// 3. Switch to MEDIUM: should increase back to highest spatial layer
			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "MEDIUM");
			this.waitUntilSubscriberFrameWidthChanges(user, subscriberVideo, lowWidth, true);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
			int mediumWidth2 = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
			user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();
			Thread.sleep(300);

			// 4. Switch to HIGH: should stay at the same width as MEDIUM
			this.switchSubscriberSpatialLayer(user, subscriberVideo, adaptiveStream, "HIGH");
			Thread.sleep(4000);
			int finalHighWidth = this.getSubscriberVideoFrameWidth(user, subscriberVideo);
			Assertions.assertEquals(mediumWidth2, finalHighWidth,
					"With " + spatialLayers + " spatial layers, HIGH should equal MEDIUM width, but got MEDIUM="
							+ mediumWidth2 + ", HIGH=" + finalHighWidth);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		}

		gracefullyLeaveParticipants(user, 2);

		log.info("[SVC] END test: codec={}, scalabilityMode={}, adaptiveStream={}, totalDuration={} ms", codec,
				scalabilityMode, adaptiveStream, System.currentTimeMillis() - testStart);
	}

	// With adaptiveStream disabled, the subscriber's preferred quality is
	// switched manually through the "max-video-quality" selector. With
	// adaptiveStream enabled, that manual selector is ignored by the client SDK,
	// which instead derives the desired spatial layer from the rendered size of
	// the subscriber's video element, always picking the smallest layer that is
	// sufficient for that size. Only "LOW" (small element) and "HIGH" (large
	// element) are meaningful in that case.
	private void switchSubscriberSpatialLayer(OpenViduTestappUser user, WebElement subscriberVideo,
			boolean adaptiveStream, String quality) throws InterruptedException {
		if (adaptiveStream) {
			if ("LOW".equals(quality)) {
				changeElementSize(user, subscriberVideo, 80, 100);
			} else {
				changeElementSize(user, subscriberVideo, 1000, 700);
			}
		} else {
			this.selectSubscriberVideoQuality(user, "#openvidu-instance-1", quality);
		}
	}

	@Test
	@DisplayName("Egress")
	void egressTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Egress test");

		this.addPublisherSubscriber(user, true, true);

		user.getDriver().findElement(By.cssSelector(".connect-btn")).sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches("localTrackPublished", "RoomEvent", 2);

		user.getDriver().findElement(By.cssSelector("#room-api-btn-0")).click();
		Thread.sleep(300);

		// Room composite
		this.egressTestByType(user, "room-composite");

		// Track composite
		this.egressTestByType(user, "track-composite");

		// Track
		this.egressTestByType(user, "track");
	}

	private void egressTestByType(OpenViduTestappUser user, String egressType) throws Exception {
		user.getEventManager().clearAllCurrentEvents();

		user.getDriver().findElement(By.id("egress-id-field")).clear();
		if ("track".equals(egressType)) {
			user.getDriver().findElement(By.id("audio-track-id-field"))
					.sendKeys(Keys.chord(Keys.CONTROL, "a", Keys.DELETE));
		}

		user.getDriver().findElement(By.cssSelector("#start-" + egressType + "-egress-api-btn")).click();

		user.getEventManager().waitUntilEventReaches("recordingStatusChanged",
				"RoomEvent", 1);

		WebElement egressIdField = user.getDriver().findElement(By.id("egress-id-field"));
		WebDriverWait wait = new WebDriverWait(user.getDriver(), Duration.ofSeconds(10));
		wait.until(ExpectedConditions.textToBePresentInElementValue(egressIdField, "EG_"));
		String egressId = egressIdField.getDomProperty("value");

		this.waitUntilEgressStatus(user, egressId, "EGRESS_ACTIVE", 10000);

		Thread.sleep(1000);

		user.getDriver().findElement(By.cssSelector("#stop-egress-api-btn")).click();

		JsonObject egress = this.waitUntilEgressStatus(user, egressId, "EGRESS_COMPLETE", 10000);

		if (isMinioAvailable()) {
			this.checkRecordingInBucket(egress);
		} else {
			this.checkRecordingInEgressBackupFolder(egress);
		}

		user.getEventManager().waitUntilEventReaches("recordingStatusChanged",
				"RoomEvent", 2);
	}

	private void checkRecordingInBucket(JsonObject egress) {
		MinioClient minioClient = MinioClient.builder().endpoint("localhost", 9000, false)
				.credentials("minioadmin", "minioadmin").build();
		Iterable<Result<Item>> results = minioClient
				.listObjects(ListObjectsArgs.builder().bucket("openvidu-appdata").build());
		final boolean[] metadataFound = { false };
		final boolean[] videoFound = { false };
		results.forEach(result -> {
			Item object = null;
			try {
				object = result.get();
			} catch (MinioException | IllegalArgumentException e) {
				e.printStackTrace();
				Assertions.fail("Error accessing Minio object");
			}
			String expectedFileName = egress.get("egressId").getAsString() + ".json";
			if (expectedFileName.equals(object.objectName())) {
				metadataFound[0] = true;
			}
			expectedFileName = egress.get("file").getAsJsonObject().get("filename").getAsString();
			if (expectedFileName.equals(object.objectName())) {
				videoFound[0] = true;
			}
		});
		if (!metadataFound[0]) {
			Assertions.fail("Recording metadata file not found in Minio");
		}
		if (!videoFound[0]) {
			Assertions.fail("Recording media file not found in Minio");
		}
	}

	private void checkRecordingInEgressBackupFolder(JsonObject egress) {
		final boolean[] metadataFound = { false };
		final boolean[] videoFound = { false };

		try {
			// Execute docker command to list files in the egress container's backup_storage
			// directory
			Process process = Runtime.getRuntime()
					.exec(new String[] { "docker", "exec", "egress", "ls", "/home/egress/backup_storage" });

			// Read the output
			java.io.BufferedReader reader = new java.io.BufferedReader(
					new java.io.InputStreamReader(process.getInputStream()));
			String line;

			String expectedMetadataFileName = egress.get("egressId").getAsString() + ".json";
			String expectedVideoFileName = egress.get("file").getAsJsonObject().get("filename").getAsString();

			while ((line = reader.readLine()) != null) {
				String fileName = line.trim();
				if (expectedMetadataFileName.equals(fileName)) {
					metadataFound[0] = true;
				}
				if (expectedVideoFileName.equals(fileName)) {
					videoFound[0] = true;
				}
			}

			int exitCode = process.waitFor();
			if (exitCode != 0) {
				// Read error stream if command failed
				java.io.BufferedReader errorReader = new java.io.BufferedReader(
						new java.io.InputStreamReader(process.getErrorStream()));
				StringBuilder errorOutput = new StringBuilder();
				String errorLine;
				while ((errorLine = errorReader.readLine()) != null) {
					errorOutput.append(errorLine).append("\n");
				}
				Assertions.fail("Error accessing egress container backup folder. Exit code: " + exitCode + ", Error: "
						+ errorOutput.toString());
			}

		} catch (Exception e) {
			e.printStackTrace();
			Assertions.fail("Error executing docker command to check egress backup folder: " + e.getMessage());
		}

		if (!metadataFound[0]) {
			Assertions.fail("Recording metadata file not found in egress backup folder");
		}
		if (!videoFound[0]) {
			Assertions.fail("Recording media file not found in egress backup folder");
		}
	}

	// AV1 needs openvidu/egress-pro: its cases are in OpenViduTestAppE2eEgressProTest
	@ParameterizedTest(name = "Track egress {0} {1}")
	@CsvSource({ "vp8,single", "vp8,simulcast", "h264,single", "h264,simulcast", "vp9,L1T1", "vp9,L3T3" })
	void trackEgressVideoCodecTest(String codec, String layers) throws Exception {
		this.trackEgressVideoCodec(codec, layers);
	}

	@Test
	@DisplayName("Ingress VP8 Simulcast Chrome")
	void ingressVP8SimulcastChromeTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Ingress VP8 Simulcast Chrome");

		ingressSimulcastTest(user, true, "vp8", null);

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testThreeLayers(user, subscriberVideo);
	}

	@Test
	@DisplayName("Ingress VP8 Simulcast Firefox")
	void ingressVP8SimulcastFirefoxTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");

		log.info("Ingress VP8 Simulcast Firefox");

		ingressSimulcastTest(user, true, "vp8", null);

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testThreeLayers(user, subscriberVideo);
	}

	@Test
	@DisplayName("Ingress H264 Simulcast Chrome")
	void ingressH264SimulcastChromeTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Ingress H264 Simulcast Chrome");

		ingressSimulcastTest(user, true, "h264", null);
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testThreeLayers(user, subscriberVideo);
	}

	@Test
	@DisplayName("Ingress H264 Simulcast Firefox")
	void ingressH264SimulcastFirefoxTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");

		log.info("Ingress H264 Simulcast Firefox");

		ingressSimulcastTest(user, true, "h264", null);
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testThreeLayers(user, subscriberVideo);
	}

	@Test
	@DisplayName("Ingress H264 Simulcast two layers Chrome")
	void ingressH264SimulcastTwoLayersChromeTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Ingress H264 Simulcast Chrome");

		ingressSimulcastTest(user, true, null, "H264_540P_25FPS_2_LAYERS");
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testTwoLayers(user, subscriberVideo);
	}

	@Test
	@DisplayName("Ingress H264 Simulcast two layers Firefox")
	void ingressH264SimulcastTwoLayersFirefoxTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");

		log.info("Ingress H264 Simulcast Firefox");

		ingressSimulcastTest(user, true, null, "H264_540P_25FPS_2_LAYERS");
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testTwoLayers(user, subscriberVideo);
	}

	@Test
	@DisplayName("Ingress H264 Simulcast Firefox subscriber stats never reset")
	void ingressH264SimulcastFirefoxStatsNeverResetTest() throws Exception {
		// TEST FOR ISSUE:
		// https://github.com/OpenVidu/openvidu-pro-mediasoup#send-bandwidth-probes-as-rtx-padding-of-a-video-consumer
		// COMMIT FIX:
		// https://github.com/OpenVidu/openvidu-pro-mediasoup/commit/72da65653c8a42bb3d68de6c24576bf53350d8ed
		//
		// Regression test: the SFU's bandwidth probes must not disturb the subscriber's
		// receive stream. mediasoup used to send them with their own SSRC (1234) routed
		// into the video m-section, and Firefox treated that unknown SSRC as a stream
		// switch: it recreated its receive stream (every inbound-rtp counter restarted
		// at 0) and froze the video until the next keyframe, on every probe burst. This
		// test samples a Firefox subscriber for a while and its inbound-rtp report must
		// keep the same SSRC and never decreasing counters, while the video keeps
		// decoding.
		final String browser = "firefox";
		final long samplingMillis = 45000;
		final long intervalMillis = 500;

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp(browser);

		log.info("Ingress H264 Simulcast {} subscriber stats never reset", browser);

		// Only subscriber without adaptive stream, so that the highest layer is
		// requested
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);

		createIngress(user, "H264_540P_25FPS_2_LAYERS", null, true, "HTTP", null);

		user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 1));

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		waitUntilVideoLayersNotEmpty(user, subscriberVideo);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		final StringBuilder anomalies = new StringBuilder();
		long ssrc = -1;
		long previousFramesDecoded = -1;
		long previousFramesReceived = -1;
		long previousBytesReceived = -1;
		long firstFramesDecoded = -1;
		long lastFramesDecoded = -1;
		int samples = 0;
		final long samplingStart = System.currentTimeMillis();
		while (System.currentTimeMillis() - samplingStart < samplingMillis) {
			JsonObject layer = this.getSubscriberVideoLayer(user, subscriberVideo);
			long framesDecoded = this.getLayerCounter(layer, "framesDecoded");
			long framesReceived = this.getLayerCounter(layer, "framesReceived");
			long bytesReceived = this.getLayerCounter(layer, "bytesReceived");
			long currentSsrc = this.getLayerCounter(layer, "ssrc");
			log.info("[STATS] #{} ssrc={} framesDecoded={} framesReceived={} bytesReceived={}", samples, currentSsrc,
					framesDecoded, framesReceived, bytesReceived);
			if (framesDecoded < 0 || framesReceived < 0 || bytesReceived < 0 || currentSsrc < 0) {
				anomalies.append(" | sample ").append(samples).append(": inbound-rtp report missing fields ")
						.append(layer);
			} else {
				if (ssrc < 0) {
					ssrc = currentSsrc;
					firstFramesDecoded = framesDecoded;
				} else if (currentSsrc != ssrc) {
					anomalies.append(" | sample ").append(samples).append(": ssrc changed from ").append(ssrc)
							.append(" to ").append(currentSsrc);
				}
				if (framesDecoded < previousFramesDecoded) {
					anomalies.append(" | sample ").append(samples).append(": framesDecoded went from ")
							.append(previousFramesDecoded).append(" to ").append(framesDecoded);
				}
				if (framesReceived < previousFramesReceived) {
					anomalies.append(" | sample ").append(samples).append(": framesReceived went from ")
							.append(previousFramesReceived).append(" to ").append(framesReceived);
				}
				if (bytesReceived < previousBytesReceived) {
					anomalies.append(" | sample ").append(samples).append(": bytesReceived went from ")
							.append(previousBytesReceived).append(" to ").append(bytesReceived);
				}
				previousFramesDecoded = framesDecoded;
				previousFramesReceived = framesReceived;
				previousBytesReceived = bytesReceived;
				lastFramesDecoded = framesDecoded;
			}
			samples++;
			Thread.sleep(intervalMillis);
		}
		final long elapsedMillis = System.currentTimeMillis() - samplingStart;
		user.getDriver().findElement(By.cssSelector("#close-dialog-btn")).click();

		Assertions.assertTrue(anomalies.length() == 0,
				"The subscriber's inbound-rtp stats must keep the same SSRC and never decreasing counters (a reset means "
						+ "the browser recreated its receive stream), but over " + samples + " samples: " + anomalies);
		// The video must also have kept playing during the whole sampling window
		final long decodedInWindow = lastFramesDecoded - firstFramesDecoded;
		Assertions.assertTrue(decodedInWindow * 1000 >= MIN_FRAMES_DECODED_FPS * elapsedMillis,
				"The subscriber should keep decoding at least " + MIN_FRAMES_DECODED_FPS + " fps, but only "
						+ decodedInWindow + " frame(s) were decoded in " + elapsedMillis + " ms");

		gracefullyLeaveParticipants(user, 1);
	}

	@Test
	@DisplayName("Ingress VP8 No Simulcast Chrome")
	void ingressVP8NoSimulcastChromeTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Ingress VP8 No Simulcast Chrome");

		ingressSimulcastTest(user, false, "vp8", null);
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testNoSimulcast(user, subscriberVideo);
	}

	@Test
	@DisplayName("Ingress VP8 No Simulcast Firefox")
	void ingressVP8NoSimulcastFirefoxTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");

		log.info("Ingress VP8 No Simulcast Firefox");

		ingressSimulcastTest(user, false, "vp8", null);
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testNoSimulcast(user, subscriberVideo);
	}

	@Test
	@DisplayName("Ingress H264 No Simulcast Chrome")
	void ingressH264NoSimulcastChromeTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Ingress H264 No Simulcast Chrome");

		ingressSimulcastTest(user, false, "h264", null);
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testNoSimulcast(user, subscriberVideo);
	}

	@Test
	@DisplayName("Ingress H264 No Simulcast Firefox")
	void ingressH264NoSimulcastFirefoxTest() throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("firefox");

		log.info("Ingress H264 No Simulcast Firefox");

		ingressSimulcastTest(user, false, "h264", null);
		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		testNoSimulcast(user, subscriberVideo);
	}

	@Test
	@DisplayName("RTSP ingress H264 + OPUS")
	void rtspIngressH264_OPUSTest() throws Exception {
		log.info("RTSP ingress H264 + OPUS");
		String rtspUri = startRtspServer("H264", "OPUS");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress H264 + G711")
	void rtspIngressH264_G711Test() throws Exception {
		log.info("RTSP ingress H264 + G711");
		String rtspUri = startRtspServer("H264", "G711");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress H264 + MP3")
	void rtspIngressH264_MP3Test() throws Exception {
		log.info("RTSP ingress H264 + MP3");
		String rtspUri = startRtspServer("H264", "MP3");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress H264 + AAC")
	void rtspIngressH264_AACTest() throws Exception {
		log.info("RTSP ingress H264 + AAC");
		String rtspUri = startRtspServer("H264", "AAC");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress VP8 + OPUS")
	void rtspIngressVP8_OPUSTest() throws Exception {
		log.info("RTSP ingress VP8 + OPUS");
		String rtspUri = startRtspServer("VP8", "OPUS");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress VP8 + G711")
	void rtspIngressVP8_G711Test() throws Exception {
		log.info("RTSP ingress VP8 + G711");
		String rtspUri = startRtspServer("VP8", "G711");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress VP8 + MP3")
	void rtspIngressVP8_MP3Test() throws Exception {
		log.info("RTSP ingress VP8 + MP3");
		String rtspUri = startRtspServer("VP8", "MP3");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress VP8 + AAC")
	void rtspIngressVP8_AACTest() throws Exception {
		log.info("RTSP ingress VP8 + AAC");
		String rtspUri = startRtspServer("VP8", "AAC");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress MPEG4 + OPUS")
	void rtspIngressMPEG4_OPUSTest() throws Exception {
		log.info("RTSP ingress MPEG4 + OPUS");
		String rtspUri = startRtspServer("MPEG-4", "OPUS");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress MPEG4 + G711")
	void rtspIngressMPEG4_G711Test() throws Exception {
		log.info("RTSP ingress MPEG4 + G711");
		String rtspUri = startRtspServer("MPEG-4", "G711");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress MPEG4 + MP3")
	void rtspIngressMPEG4_MP3Test() throws Exception {
		log.info("RTSP ingress MPEG4 + MP3");
		String rtspUri = startRtspServer("MPEG-4", "MP3");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress MPEG-4 + AAC")
	void rtspIngressMPEG4_AACTest() throws Exception {
		log.info("RTSP ingress MPEG-4 + AAC");
		String rtspUri = startRtspServer("MPEG-4", "AAC");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress VP9 + OPUS")
	void rtspIngressVP9_OPUSTest() throws Exception {
		log.info("RTSP ingress VP9 + OPUS");
		String rtspUri = startRtspServer("VP9", "OPUS");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress VP9 + G711")
	void rtspIngressVP9_G711Test() throws Exception {
		log.info("RTSP ingress VP9 + G711");
		String rtspUri = startRtspServer("VP9", "G711");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress VP9 + MP3")
	void rtspIngressVP9_MP3Test() throws Exception {
		log.info("RTSP ingress VP9 + MP3");
		String rtspUri = startRtspServer("VP9", "MP3");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress VP9 + AAC")
	void rtspIngressVP9_AACTest() throws Exception {
		log.info("RTSP ingress VP9 + AAC");
		String rtspUri = startRtspServer("VP9", "AAC");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress M-JPEG + OPUS")
	void rtspIngressMJPEG_OPUSTest() throws Exception {
		log.info("RTSP ingress M-JPEG + OPUS");
		String rtspUri = startRtspServer("M-JPEG", "OPUS");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress M-JPEG + G711")
	void rtspIngressMJPEG_G711Test() throws Exception {
		log.info("RTSP ingress M-JPEG + G711");
		String rtspUri = startRtspServer("M-JPEG", "G711");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress M-JPEG + MP3")
	void rtspIngressMJPEG_MP3Test() throws Exception {
		log.info("RTSP ingress M-JPEG + MP3");
		String rtspUri = startRtspServer("M-JPEG", "MP3");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress M-JPEG + AAC")
	void rtspIngressMJPEG_AACTest() throws Exception {
		log.info("RTSP ingress M-JPEG + AAC");
		String rtspUri = startRtspServer("M-JPEG", "AAC");
		urPullCommon("RTSP", rtspUri, true, true);
	}

	@Test
	@DisplayName("RTSP ingress H264")
	void rtspIngressH264Test() throws Exception {
		log.info("RTSP ingress H264");
		String rtspUri = startRtspServer("H264", null);
		urPullCommon("RTSP", rtspUri, true, false);
	}

	@Test
	@DisplayName("RTSP ingress VP8")
	void rtspIngressVP8Test() throws Exception {
		log.info("RTSP ingress VP8");
		String rtspUri = startRtspServer("VP8", null);
		urPullCommon("RTSP", rtspUri, true, false);
	}

	@Test
	@DisplayName("RTSP ingress MPEG-4")
	void rtspIngressMPEG4Test() throws Exception {
		log.info("RTSP ingress MPEG-4");
		String rtspUri = startRtspServer("MPEG-4", null);
		urPullCommon("RTSP", rtspUri, true, false);
	}

	@Test
	@DisplayName("RTSP ingress VP9")
	void rtspIngressVP9Test() throws Exception {
		log.info("RTSP ingress VP9");
		String rtspUri = startRtspServer("VP9", null);
		urPullCommon("RTSP", rtspUri, true, false);
	}

	@Test
	@DisplayName("RTSP ingress M-JPEG")
	void rtspIngressMJPEGTest() throws Exception {
		log.info("RTSP ingress M-JPEG");
		String rtspUri = startRtspServer("M-JPEG", null);
		urPullCommon("RTSP", rtspUri, true, false);
	}

	@Test
	@DisplayName("RTSP ingress AAC")
	void rtspIngressAACTest() throws Exception {
		log.info("RTSP ingress AAC");
		String rtspUri = startRtspServer(null, "AAC");
		urPullCommon("RTSP", rtspUri, false, true);
	}

	@Test
	@DisplayName("RTSP ingress MP3")
	void rtspIngressMP3Test() throws Exception {
		log.info("RTSP ingress MP3");
		String rtspUri = startRtspServer(null, "MP3");
		urPullCommon("RTSP", rtspUri, false, true);
	}

	@Test
	@DisplayName("RTSP ingress OPUS")
	void rtspIngressOPUSTest() throws Exception {
		log.info("RTSP ingress OPUS");
		String rtspUri = startRtspServer(null, "OPUS");
		urPullCommon("RTSP", rtspUri, false, true);
	}

	@Test
	@DisplayName("RTSP ingress G711")
	void rtspIngressG711Test() throws Exception {
		log.info("RTSP ingress G711");
		String rtspUri = startRtspServer(null, "G711");
		urPullCommon("RTSP", rtspUri, false, true);
	}

	@Test
	@DisplayName("RTSP ingress AC3")
	@Disabled // ffmpeg cannot payload AC-3 into RTP, see above
	void rtspIngressAC3Test() throws Exception {
		log.info("RTSP ingress AC3");
		String rtspUri = startRtspServer(null, "AC3");
		urPullCommon("RTSP", rtspUri, false, true);
	}

	/**
	 * NOTE: SRT ingest carries MPEG-TS, so only the codecs MPEG-TS can carry are
	 * tested: H264 and MPEG-4 video; AAC, AC3, MP3 and OPUS audio.
	 */

	@Test
	@DisplayName("SRT ingress H264 + AAC")
	void srtIngressH264_AACTest() throws Exception {
		log.info("SRT ingress H264 + AAC");
		String srtUri = startSrtServer("H264", "AAC");
		urPullCommon("SRT", srtUri, true, true);
	}

	@Test
	@DisplayName("SRT ingress H264 + AC3")
	void srtIngressH264_AC3Test() throws Exception {
		log.info("SRT ingress H264 + AC3");
		String srtUri = startSrtServer("H264", "AC3");
		urPullCommon("SRT", srtUri, true, true);
	}

	@Test
	@DisplayName("SRT ingress H264 + OPUS")
	void srtIngressH264_OPUSTest() throws Exception {
		log.info("SRT ingress H264 + OPUS");
		String srtUri = startSrtServer("H264", "OPUS");
		urPullCommon("SRT", srtUri, true, true);
	}

	@Test
	@DisplayName("SRT ingress H264 + MP3")
	void srtIngressH264_MP3Test() throws Exception {
		log.info("SRT ingress H264 + MP3");
		String srtUri = startSrtServer("H264", "MP3");
		urPullCommon("SRT", srtUri, true, true);
	}

	@Test
	@DisplayName("SRT ingress MPEG-4 + AAC")
	void srtIngressMPEG4_AACTest() throws Exception {
		log.info("SRT ingress MPEG-4 + AAC");
		String srtUri = startSrtServer("MPEG-4", "AAC");
		urPullCommon("SRT", srtUri, true, true);
	}

	@Test
	@DisplayName("SRT ingress MPEG-4 + AC3")
	void srtIngressMPEG4_AC3Test() throws Exception {
		log.info("SRT ingress MPEG-4 + AC3");
		String srtUri = startSrtServer("MPEG-4", "AC3");
		urPullCommon("SRT", srtUri, true, true);
	}

	@Test
	@DisplayName("SRT ingress MPEG-4 + OPUS")
	void srtIngressMPEG4_OPUSTest() throws Exception {
		log.info("SRT ingress MPEG-4 + OPUS");
		String srtUri = startSrtServer("MPEG-4", "OPUS");
		urPullCommon("SRT", srtUri, true, true);
	}

	@Test
	@DisplayName("SRT ingress MPEG-4 + MP3")
	void srtIngressMPEG4_MP3Test() throws Exception {
		log.info("SRT ingress MPEG-4 + MP3");
		String srtUri = startSrtServer("MPEG-4", "MP3");
		urPullCommon("SRT", srtUri, true, true);
	}

	@Test
	@DisplayName("SRT ingress H264")
	void srtIngressH264Test() throws Exception {
		log.info("SRT ingress H264");
		String srtUri = startSrtServer("H264", null);
		urPullCommon("SRT", srtUri, true, false);
	}

	@Test
	@DisplayName("SRT ingress MPEG-4")
	void srtIngressMPEG4Test() throws Exception {
		log.info("SRT ingress MPEG-4");
		String srtUri = startSrtServer("MPEG-4", null);
		urPullCommon("SRT", srtUri, true, false);
	}

	@Test
	@DisplayName("SRT ingress AAC")
	void srtIngressAACTest() throws Exception {
		log.info("SRT ingress AAC");
		String srtUri = startSrtServer(null, "AAC");
		urPullCommon("SRT", srtUri, false, true);
	}

	@Test
	@DisplayName("SRT ingress AC3")
	void srtIngressAC3Test() throws Exception {
		log.info("SRT ingress AC3");
		String srtUri = startSrtServer(null, "AC3");
		urPullCommon("SRT", srtUri, false, true);
	}

	@Test
	@DisplayName("SRT ingress MP3")
	void srtIngressMP3Test() throws Exception {
		log.info("SRT ingress MP3");
		String srtUri = startSrtServer(null, "MP3");
		urPullCommon("SRT", srtUri, false, true);
	}

	@Test
	@DisplayName("SRT ingress OPUS")
	void srtIngressOPUSTest() throws Exception {
		log.info("SRT ingress OPUS");
		String srtUri = startSrtServer(null, "OPUS");
		urPullCommon("SRT", srtUri, false, true);
	}

	@Test
	@DisplayName("WHIP ingress without transcoding")
	void whipIngressWithoutTranscodingTest() throws Exception {
		log.info("WHIP ingress without transcoding");
		whipIngressCommon(false);
	}

	@Test
	@DisplayName("WHIP ingress with transcoding")
	void whipIngressWithTranscodingTest() throws Exception {
		log.info("WHIP ingress with transcoding");
		whipIngressCommon(true);
	}

	/**
	 * A WHIP client (ffmpeg) sends H.264 and Opus to a WHIP ingress, and a
	 * subscriber of the Room plays both. Without transcoding, the ingress service
	 * only hands the client's offer to the server, which receives the media itself
	 * and forwards it as it comes: the subscriber gets H.264. With transcoding,
	 * the ingress service receives the media and publishes it encoded again: the
	 * subscriber gets the VP8 asked for. When the client ends its WHIP session,
	 * the participant leaves the Room and the ingress waits for another client.
	 */
	private void whipIngressCommon(boolean transcoding) throws Exception {
		// The identity the testapp gives to the participant of its ingresses
		final String ingressIdentity = "IngressParticipantIdentity";

		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		createWhipIngress(user, transcoding, "VP8");

		IngressInfo ingress = waitUntilIngressStatus(IngressState.Status.ENDPOINT_INACTIVE, 10);
		Assertions.assertEquals(IngressInput.WHIP_INPUT, ingress.getInputType(), "Wrong input type of the ingress");
		Assertions.assertEquals(transcoding, ingress.getEnableTranscoding(), "Wrong transcoding of the ingress");

		GenericContainer<?> whipPublisher = startWhipPublisher(ingress.getUrl() + "/" + ingress.getStreamKey());

		user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 2);

		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("audio"), 1));
		Assertions.assertTrue(assertAllElementsHaveTracks(user, "audio", true, false),
				"HTMLAudioElements were expected to have only one audio track");
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 1));
		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));
		waitUntilVideoLayersNotEmpty(user, subscriberVideo);
		long bytesReceived = this.getSubscriberVideoBytesReceived(user, subscriberVideo);
		this.waitUntilSubscriberBytesReceivedIncrease(user, subscriberVideo, bytesReceived);
		this.waitUntilSubscriberFramesPerSecondNotZero(user, subscriberVideo);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
		Assertions.assertEquals(transcoding ? "video/VP8" : "video/H264",
				this.getSubscriberVideoCodec(user, subscriberVideo), "Wrong video codec of the WHIP ingress");
		this.waitUntilRemoteAudioIsAudible(user, ingressIdentity);

		waitUntilIngressStatus(IngressState.Status.ENDPOINT_PUBLISHING, 10);

		// The client ends its WHIP session and the participant leaves at once. A
		// session that the DELETE did not end would only end once its ICE connection
		// timed out, later than this wait
		stopWhipPublisher(whipPublisher);
		waitUntilIngressStatus(IngressState.Status.ENDPOINT_INACTIVE, 10);
		user.getEventManager().waitUntilEventReaches("participantDisconnected", "RoomEvent", 1);
	}

	/**
	 * Waits until the only ingress of the deployment has the given status.
	 *
	 * @return the ingress
	 */
	private IngressInfo waitUntilIngressStatus(IngressState.Status status, int secondsTimeout) throws Exception {
		final long deadline = System.currentTimeMillis() + secondsTimeout * 1000L;
		List<IngressInfo> ingresses;
		do {
			ingresses = LK_INGRESS.listIngress().execute().body();
			if (ingresses != null && ingresses.size() == 1 && ingresses.get(0).getState().getStatus() == status) {
				return ingresses.get(0);
			}
			Thread.sleep(250);
		} while (System.currentTimeMillis() < deadline);
		return Assertions.fail("No single ingress with status " + status + " after " + secondsTimeout
				+ " seconds. Ingresses: " + (ingresses == null ? null
						: ingresses.stream().map(i -> i.getIngressId() + " " + i.getState().getStatus()
								+ (i.getState().getError().isEmpty() ? "" : " (" + i.getState().getError() + ")"))
								.toList()));
	}

	private void urPullCommon(String urlType, String uri, boolean withVideo, boolean withAudio) throws Exception {
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));
		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);
		createIngress(user, null, "VP8", false, urlType, uri);

		if (withVideo && withAudio) {
			user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 2);
		} else {
			user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);
		}

		if (withAudio) {
			user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("audio"), 1));
			final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
			Assertions.assertEquals(1, numberOfAudios, "Wrong number of videos");
			Assertions.assertTrue(assertAllElementsHaveTracks(user, "audio", true, false),
					"HTMLAudioElements were expected to have only one audio track");
			if (!withVideo) {
				final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
				Assertions.assertEquals(0, numberOfVideos, "Wrong number of videos");
			}
		}
		if (withVideo) {
			user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 1));
			final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
			Assertions.assertEquals(1, numberOfVideos, "Wrong number of videos");
			Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
					"HTMLVideoElements were expected to have only one video track");
			if (!withAudio) {
				final int numberOfAudios = user.getDriver().findElements(By.tagName("audio")).size();
				Assertions.assertEquals(0, numberOfAudios, "Wrong number of videos");
			}

			WebElement subscriberVideo = user.getDriver()
					.findElement(By.cssSelector("#openvidu-instance-0 video.remote"));

			waitUntilVideoLayersNotEmpty(user, subscriberVideo);
			long bytesReceived = this.getSubscriberVideoBytesReceived(user, subscriberVideo);
			this.waitUntilSubscriberBytesReceivedIncrease(user, subscriberVideo, bytesReceived);
			this.waitUntilSubscriberFramesPerSecondNotZero(user, subscriberVideo);
			this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);
			String subscriberCodec = this.getSubscriberVideoCodec(user, subscriberVideo);
			String expectedCodec = "video/VP8";
			Assertions.assertEquals(expectedCodec, subscriberCodec);
		}

		List<IngressInfo> ingresses = LK_INGRESS.listIngress().execute().body();
		Assertions.assertEquals(1, ingresses.size());
		Assertions.assertTrue(ingresses.get(0).getUrl().startsWith(urlType.toLowerCase() + "://"));
		Assertions.assertEquals(IngressState.Status.ENDPOINT_PUBLISHING, ingresses.get(0).getState().getStatus());
	}

	private void ingressSimulcastTest(OpenViduTestappUser user, boolean simulcast, String codec, String preset)
			throws Exception {

		// Only subscriber without adaptive stream
		this.addSubscriber(user, false);
		user.getDriver().findElements(By.className("connect-btn")).forEach(el -> el.sendKeys(Keys.ENTER));

		user.getEventManager().waitUntilEventReaches("connected", "RoomEvent", 1);

		createIngress(user, preset, codec, simulcast, "HTTP", null);

		user.getEventManager().waitUntilEventReaches("trackSubscribed", "ParticipantEvent", 1);

		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(By.tagName("video"), 1));
		final int numberOfVideos = user.getDriver().findElements(By.tagName("video")).size();
		Assertions.assertEquals(1, numberOfVideos, "Wrong number of videos");

		Assertions.assertTrue(assertAllElementsHaveTracks(user, "video", false, true),
				"HTMLVideoElements were expected to have only one video track");

		WebElement subscriberVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 video.remote"));

		waitUntilVideoLayersNotEmpty(user, subscriberVideo);
		long bytesReceived = this.getSubscriberVideoBytesReceived(user, subscriberVideo);
		this.waitUntilSubscriberBytesReceivedIncrease(user, subscriberVideo, bytesReceived);
		this.waitUntilSubscriberFramesPerSecondNotZero(user, subscriberVideo);
		this.waitUntilSubscriberFramesDecodedIncrease(user, subscriberVideo);

		// Check subscriber's codec
		if (codec != null) {
			String subscriberCodec = this.getSubscriberVideoCodec(user, subscriberVideo);
			String expectedCodec = "video/" + codec.toUpperCase();
			Assertions.assertEquals(expectedCodec, subscriberCodec);
		}
		if (preset != null) {
			String subscriberCodec = this.getSubscriberVideoCodec(user, subscriberVideo);
			Assertions.assertEquals("video/H264", subscriberCodec);
		}
	}

	private void testThreeLayers(OpenViduTestappUser user, WebElement subscriberVideo) throws InterruptedException {
		// Check manual simulcast changes
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-0", "LOW");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 640);
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-0", "MEDIUM");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1280);
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-0", "HIGH");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);
	}

	private void testTwoLayers(OpenViduTestappUser user, WebElement subscriberVideo) throws InterruptedException {
		// Check manual simulcast changes
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 960);
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-0", "LOW");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 480);
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-0", "MEDIUM");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 960);
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-0", "LOW");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 480);
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-0", "HIGH");
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 960);
	}

	private void testNoSimulcast(OpenViduTestappUser user, WebElement subscriberVideo) throws InterruptedException {
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);
		this.selectSubscriberVideoQuality(user, "#openvidu-instance-0", "LOW");
		// Without simulcast video should remain in high quality
		Thread.sleep(4000);
		this.waitUntilSubscriberFrameWidthIs(user, subscriberVideo, 1920);
	}

	@Test
	@DisplayName("Remote video element survives participant changes")
	void remoteVideoElementSurvivesParticipantChangesTest() throws Exception {
		// openvidu-testapp test: it must keep the DOM elements of the remote tracks
		// already rendered when the remote participant list changes
		OpenViduTestappUser user = setupBrowserAndConnectToOpenViduTestapp("chrome");

		log.info("Remote video element survives participant changes");

		this.addOnlyPublisherVideo(user, false, false, false);
		this.joinRoomAs(user, 0, "publisher");
		user.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 1);

		this.addSubscriber(user, false);
		this.joinRoomAs(user, 1, "subscriber");
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "RoomEvent", 1);
		final By subscriberVideos = By.cssSelector("#openvidu-instance-1 video");
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(subscriberVideos, 1));
		WebElement remoteVideo = user.getDriver().findElement(By.cssSelector("#openvidu-instance-1 video.remote"));
		this.waitUntilSubscriberFramesPerSecondNotZero(user, remoteVideo);

		// A participant joins: the subscriber's remote participant list grows
		this.addSubscriber(user, false);
		this.joinRoomAs(user, 2, "newcomer");
		user.getEventManager().waitUntilEventReaches(1, "participantConnected", "RoomEvent", 1);
		this.assertRemoteVideoElementKept(user, remoteVideo, subscriberVideos, 1, "a participant joined");

		// The publisher publishes a second video track: its publication list grows
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-0 .add-video-btn")).click();
		user.getEventManager().waitUntilEventReaches(0, "localTrackPublished", "RoomEvent", 2);
		user.getEventManager().waitUntilEventReaches(1, "trackSubscribed", "RoomEvent", 2);
		user.getWaiter().until(ExpectedConditions.numberOfElementsToBe(subscriberVideos, 2));
		this.assertRemoteVideoElementKept(user, remoteVideo, subscriberVideos, 2,
				"the publisher published a second track");

		// The participant leaves: the subscriber's remote participant list shrinks
		this.leaveRoom(user, 2);
		user.getEventManager().waitUntilEventReaches(1, "participantDisconnected", "RoomEvent", 1);
		this.assertRemoteVideoElementKept(user, remoteVideo, subscriberVideos, 2, "a participant left");

		// And the kept element is still a playing video
		this.waitUntilSubscriberFramesPerSecondNotZero(user, remoteVideo);

		this.leaveRoom(user, 1);
		this.leaveRoom(user, 0);
	}

	private void joinRoomAs(OpenViduTestappUser user, int instance, String identity) throws Exception {
		WebElement participantNameInput = user.getDriver().findElement(By.id("participant-name-input-" + instance));
		participantNameInput.clear();
		participantNameInput.sendKeys(identity);
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + instance + " .connect-btn"))
				.sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches(instance, "connected", "RoomEvent", 1);
	}

	private void leaveRoom(OpenViduTestappUser user, int instance) throws Exception {
		user.getDriver().findElement(By.cssSelector("#openvidu-instance-" + instance + " .disconnect-btn"))
				.sendKeys(Keys.ENTER);
		user.getEventManager().waitUntilEventReaches(instance, "disconnected", "RoomEvent", 1);
	}

	private void assertRemoteVideoElementKept(OpenViduTestappUser user, WebElement remoteVideo, By videos,
			int expectedVideos, String change) {
		try {
			Assertions.assertTrue(remoteVideo.isDisplayed(),
					"The remote video element is no longer displayed after " + change);
		} catch (StaleElementReferenceException e) {
			Assertions.fail("The remote video element was re-created after " + change
					+ ": the WebElement located before is stale", e);
		}
		Assertions.assertEquals(expectedVideos, user.getDriver().findElements(videos).size(),
				"Wrong number of videos after " + change);
	}

}
