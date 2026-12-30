// Synthetic camera and microphone for OpenViduTestAppE2eEgressProTest (Participant Passthrough Egress).
//
// Replaces navigator.mediaDevices.getUserMedia and getDisplayMedia so that every
// track the testapp captures (at connect, when unmuting, when adding a track,
// when sharing the screen) comes from:
//   - a 640x480 canvas (the camera) or an 800x600 canvas (the screen) that is
//     dark with a moving bar, and white during the first 100 ms of every second
//     of the page clock. The bar crosses the canvas once every BAR_PERIOD_MS of
//     that clock, whatever its width, so the left edge of the bar in any frame
//     tells the page time it was drawn at, within 2 s and to a few ms (whole
//     seconds at 0 and half the width);
//   - a WebAudio 1 kHz tone that sounds during the first 100 ms of every second
//     of the same clock, and is silent otherwise.
// The page clock keeps the phase of the wall clock (within BAR_PERIOD_MS), so
// every page on the host flashes and beeps on the same whole seconds.
// A recording keeps audio and video in sync when each white flash starts with
// a beep, whenever each track was published.
//
// Every frame is handed to the browser as it is drawn, stamped with the time it
// was drawn at (see capture). In Chrome that is not canvas.captureStream(): when a
// video starts being sent, Chrome asks its source for a frame, and a canvas answers
// with the last one it captured, with the time of that one. WebRTC takes the age of
// that frame for the delay of the source, and from then on gives every frame of the
// track an RTP timestamp that much too early (webrtc::TimestampAligner). With the
// page busy joining a Room that was up to 80 ms, different for each track, and the
// recordings, which place the video by those timestamps, showed an A/V offset that
// no SFU or egress introduced.
(function () {
  if (window.__ovSyncMedia) {
    return;
  }

  var WIDTH = 640;
  var HEIGHT = 480;
  var SCREEN_WIDTH = 800;
  var SCREEN_HEIGHT = 600;
  var FRAME_RATE = 30;
  var MARKER_MS = 100;
  var BAR_PERIOD_MS = 2000; // a multiple of 1000: the bar also tells whole seconds
  // The page clock starts within BAR_PERIOD_MS of the page's load, in phase with
  // the wall clock: every page on the same host (the browsers of a test share its
  // clock) flashes and beeps at the same instants, so that the recordings of
  // participants in different browsers can be checked against each other
  var origin = performance.now() - ((performance.timeOrigin + performance.now()) % BAR_PERIOD_MS);
  function clock() {
    return performance.now() - origin;
  }

  function createCanvas(width, height) {
    var canvas = document.createElement('canvas');
    canvas.width = width;
    canvas.height = height;
    return canvas;
  }
  var camera = createCanvas(WIDTH, HEIGHT);
  var screen = createCanvas(SCREEN_WIDTH, SCREEN_HEIGHT);
  function drawOn(canvas, t) {
    var ctx = canvas.getContext('2d');
    var w = canvas.width;
    var h = canvas.height;
    if (t % 1000 < MARKER_MS) {
      ctx.fillStyle = '#ffffff';
      ctx.fillRect(0, 0, w, h);
      return;
    }
    ctx.fillStyle = '#202020';
    ctx.fillRect(0, 0, w, h);
    // something always moves, so that encoders keep producing frames
    ctx.fillStyle = '#3070c0';
    ctx.fillRect(((t % BAR_PERIOD_MS) / BAR_PERIOD_MS) * w, h / 3, 80, h / 3);
    ctx.fillStyle = '#c0c0c0';
    ctx.font = '40px sans-serif';
    ctx.fillText((t / 1000).toFixed(1), 20, 60);
  }
  // A track with what is drawn on a canvas, and the function to call after each drawing
  function capture(canvas) {
    if (!window.MediaStreamTrackGenerator) {
      // Firefox has none: its canvas track takes a frame every time the canvas is drawn
      return { track: canvas.captureStream().getVideoTracks()[0], drawn: function () {} };
    }
    var track = new MediaStreamTrackGenerator({ kind: 'video' });
    var writer = track.writable.getWriter();
    return {
      track: track,
      drawn: function () {
        // a browser that has not taken the previous frame yet misses this one
        if (writer.desiredSize > 0) {
          writer.write(new VideoFrame(canvas, { timestamp: Math.round(performance.now() * 1000), alpha: 'discard' }));
        }
      }
    };
  }
  var cameraCapture = capture(camera);
  var screenCapture = capture(screen);
  function draw() {
    var t = clock();
    drawOn(camera, t);
    cameraCapture.drawn();
    drawOn(screen, t);
    screenCapture.drawn();
  }
  // timers keep running (throttled) in background tabs, where requestAnimationFrame stops
  setInterval(draw, 1000 / FRAME_RATE);
  draw();
  var video = cameraCapture.track;
  var screenVideo = screenCapture.track;

  var audioContext = new AudioContext({ sampleRate: 48000 });
  var destination = audioContext.createMediaStreamDestination();
  var oscillator = audioContext.createOscillator();
  oscillator.frequency.value = 1000;
  var gain = audioContext.createGain();
  gain.gain.value = 0;
  oscillator.connect(gain).connect(destination);
  oscillator.start();
  var audio = destination.stream.getAudioTracks()[0];

  // Beeps are scheduled on the audio clock, a few hundred ms ahead, mapping each
  // whole second of the page clock to audio time at the moment of scheduling.
  var nextBeep = Math.ceil(clock() / 1000) * 1000;
  setInterval(function () {
    var now = clock();
    var audioNow = audioContext.currentTime;
    while (nextBeep < now + 300) {
      if (nextBeep >= now) {
        var at = audioNow + (nextBeep - now) / 1000;
        gain.gain.setValueAtTime(0.5, at);
        gain.gain.setValueAtTime(0, at + MARKER_MS / 1000);
      }
      nextBeep += 1000;
    }
  }, 50);

  // Autoplay policies keep the context suspended until a user gesture: the
  // WebDriver clicks on the testapp buttons count as one.
  function resume() {
    if (audioContext.state !== 'running') {
      audioContext.resume();
    }
  }
  document.addEventListener('click', resume, true);
  document.addEventListener('keydown', resume, true);

  // As with a real device, the tracks are handed over once their size is known: the
  // clone of a MediaStreamTrackGenerator has it from its first frame
  function streamOf(tracks) {
    return new Promise(function (resolve) {
      (function check() {
        var sized = tracks.every(function (track) {
          return track.kind === 'audio' || !window.MediaStreamTrackGenerator || track.getSettings().width;
        });
        if (sized) {
          resolve(new MediaStream(tracks));
        } else {
          setTimeout(check, 5);
        }
      })();
    });
  }

  var originalGetUserMedia = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
  navigator.mediaDevices.getUserMedia = function (constraints) {
    resume();
    var tracks = [];
    if (constraints && constraints.audio) {
      tracks.push(audio.clone());
    }
    if (constraints && constraints.video) {
      tracks.push(video.clone());
    }
    if (tracks.length === 0) {
      return originalGetUserMedia(constraints);
    }
    return streamOf(tracks);
  };
  // the screen flashes with the camera: it must be in sync with the microphone too
  // with audio when asked for it, as Chrome does when the user shares a tab's
  // audio: the same beeps as the microphone
  navigator.mediaDevices.getDisplayMedia = function (constraints) {
    resume();
    var tracks = [screenVideo.clone()];
    if (constraints && constraints.audio) {
      tracks.push(audio.clone());
    }
    return streamOf(tracks);
  };

  window.__ovSyncMedia = true;
})();
