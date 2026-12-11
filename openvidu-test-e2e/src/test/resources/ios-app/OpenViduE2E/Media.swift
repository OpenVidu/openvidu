import AVFoundation
import CoreVideo
import LiveKit
import UIKit

/// The frames of the camera track in the iOS Simulator, which has no camera: a
/// 320x180 picture at 15 frames per second, drawn for each frame so that the
/// encoder always has something new to send (a background whose hue turns, a
/// checkerboard that scrolls and a white bar that crosses it), fed to the SDK's
/// ``BufferCapturer``. The SDK needs a frame before it publishes the track.
/// That small: the app draws, converts and encodes every frame in software, once
/// for each simulcast layer, and at 720p with simulcast it took more than half a
/// processor of the CI runner, which the Simulator, both Safaris and the server
/// share. The e2e tests publish it with no simulcast, as a single layer
final class TestPattern: @unchecked Sendable {
    static let width = 320
    static let height = 180
    static let fps = 15

    private let capturer: BufferCapturer
    private let queue = DispatchQueue(label: "io.openvidu.test.ios.test-pattern")
    private var timer: DispatchSourceTimer?
    private var pool: CVPixelBufferPool?
    private var frame = 0

    init(capturer: BufferCapturer) {
        self.capturer = capturer
    }

    func start() {
        queue.sync {
            guard timer == nil else { return }
            let attributes: [String: Any] = [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey as String: Self.width,
                kCVPixelBufferHeightKey as String: Self.height,
                kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any](),
            ]
            CVPixelBufferPoolCreate(nil, nil, attributes as CFDictionary, &pool)
            let timer = DispatchSource.makeTimerSource(queue: queue)
            timer.schedule(deadline: .now(), repeating: .milliseconds(1000 / Self.fps), leeway: .milliseconds(5))
            timer.setEventHandler { [weak self] in self?.draw() }
            timer.resume()
            self.timer = timer
        }
    }

    func stop() {
        queue.sync {
            timer?.cancel()
            timer = nil
        }
    }

    private func draw() {
        guard let pool else { return }
        var pixelBuffer: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(nil, pool, &pixelBuffer) == kCVReturnSuccess,
              let pixelBuffer
        else { return }
        CVPixelBufferLockBaseAddress(pixelBuffer, [])
        let context = CGContext(data: CVPixelBufferGetBaseAddress(pixelBuffer),
                                width: Self.width,
                                height: Self.height,
                                bitsPerComponent: 8,
                                bytesPerRow: CVPixelBufferGetBytesPerRow(pixelBuffer),
                                space: CGColorSpaceCreateDeviceRGB(),
                                bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue
                                    | CGBitmapInfo.byteOrder32Little.rawValue)
        if let context {
            let width = CGFloat(Self.width)
            let height = CGFloat(Self.height)
            // A full turn of the hue every 20 seconds
            let hue = CGFloat(frame % (20 * Self.fps)) / CGFloat(20 * Self.fps)
            context.setFillColor(UIColor(hue: hue, saturation: 0.6, brightness: 0.7, alpha: 1).cgColor)
            context.fill(CGRect(x: 0, y: 0, width: width, height: height))
            // Squares of 20 pixels, every other one lighter, scrolling 2 pixels a frame
            let square: CGFloat = 20
            let offset = CGFloat((frame * 2) % Int(2 * square))
            context.setFillColor(UIColor(white: 1, alpha: 0.3).cgColor)
            var row = 0
            for y in stride(from: CGFloat(0), to: height, by: square) {
                var x = -2 * square + offset + (row % 2 == 0 ? 0 : square)
                while x < width {
                    context.fill(CGRect(x: x, y: y, width: square, height: square))
                    x += 2 * square
                }
                row += 1
            }
            // A white bar crossing the picture in 4 seconds
            let bar = CGFloat(frame % (4 * Self.fps)) / CGFloat(4 * Self.fps) * width
            context.setFillColor(UIColor.white.cgColor)
            context.fill(CGRect(x: bar, y: 0, width: 12, height: height))
        }
        CVPixelBufferUnlockBaseAddress(pixelBuffer, [])
        capturer.capture(pixelBuffer)
        frame += 1
    }
}

/// Mixes a 440 Hz tone into the audio the microphone track sends, through the
/// SDK's capture post-processing, as the fake microphone of a browser produces
/// one: the audio engine records no device in the Simulator (see AppDelegate). In
/// beeps (400 ms of tone, 200 ms of silence), like Chrome's fake microphone:
/// WebRTC's noise suppression learns a steady tone as background noise.
///
/// It also counts what the track sends, tone or not: the samples, and their
/// level, the RMS of the 16-bit samples of the last complete window of about 2 s.
/// WebRTC hands the processing its samples as floats in the 16-bit range.
final class TestTone: NSObject, AudioCustomProcessingDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var enabled = false
    private var sampleRate = 48000
    private var phase = 0.0
    private var cycleFrames = 0
    private var samples: Int64 = 0
    private var level = 0
    private var windowSquares = 0.0
    private var windowValues = 0
    private var windowFrames = 0

    var isEnabled: Bool {
        get { lock.withLock { enabled } }
        set { lock.withLock { enabled = newValue } }
    }

    /// The samples sent, and their last level
    var counters: (samples: Int64, level: Int) {
        lock.withLock { (samples, level) }
    }

    var audioProcessingName: String { "openvidu-e2e-test-tone" }

    func audioProcessingInitialize(sampleRate sampleRateHz: Int, channels _: Int) {
        lock.withLock {
            sampleRate = sampleRateHz > 0 ? sampleRateHz : 48000
        }
    }

    func audioProcessingProcess(audioBuffer: LKAudioBuffer) {
        let frames = audioBuffer.frames
        let channels = audioBuffer.channels
        guard frames > 0, channels > 0 else { return }
        lock.lock()
        defer { lock.unlock() }
        var tone = [Float](repeating: 0, count: frames)
        if enabled {
            let step = 2 * Double.pi * 440 / Double(sampleRate)
            let beepFrames = sampleRate * 4 / 10
            let cycle = sampleRate * 6 / 10
            for i in 0 ..< frames {
                // A quarter of full scale
                tone[i] = cycleFrames < beepFrames ? Float(sin(phase) * 8192) : 0
                phase = (phase + step).truncatingRemainder(dividingBy: 2 * Double.pi)
                cycleFrames = (cycleFrames + 1) % cycle
            }
        }
        for channel in 0 ..< channels {
            let buffer = audioBuffer.rawBuffer(forChannel: channel)
            for i in 0 ..< frames {
                if enabled {
                    buffer[i] = max(-32768, min(32767, buffer[i] + tone[i]))
                }
                let value = Double(buffer[i])
                windowSquares += value * value
                windowValues += 1
            }
        }
        samples += Int64(frames)
        windowFrames += frames
        if windowFrames >= 2 * sampleRate, windowValues > 0 {
            level = Int(sqrt(windowSquares / Double(windowValues)))
            windowSquares = 0
            windowValues = 0
            windowFrames = 0
        }
    }

    func audioProcessingRelease() {}
}

/// Counts the frames of a video track and keeps the size of the last one. It
/// takes no part in adaptive stream: only the video views do.
final class VideoReceiver: NSObject, VideoRenderer, @unchecked Sendable {
    private let lock = NSLock()
    private var frames: Int64 = 0
    private var width = 0
    private var height = 0

    var isAdaptiveStreamEnabled: Bool { false }

    var adaptiveStreamSize: CGSize { .zero }

    func render(frame: VideoFrame) {
        lock.withLock {
            frames += 1
            width = Int(frame.dimensions.width)
            height = Int(frame.dimensions.height)
        }
    }

    var counters: (frames: Int64, width: Int, height: Int) {
        lock.withLock { (frames, width, height) }
    }
}

/// Counts the samples of a remote audio track, and keeps their level: the RMS of
/// the 16-bit samples of the last complete window of about 2 s, as the Android app
/// does. A tone or a periodic beep gives a clear level, silence does not.
final class AudioReceiver: NSObject, AudioRenderer, @unchecked Sendable {
    private let lock = NSLock()
    private var samples: Int64 = 0
    private var level = 0
    private var windowSquares = 0.0
    private var windowValues = 0
    private var windowFrames = 0

    func render(pcmBuffer: AVAudioPCMBuffer) {
        let frames = Int(pcmBuffer.frameLength)
        let channels = Int(pcmBuffer.format.channelCount)
        let sampleRate = Int(pcmBuffer.format.sampleRate)
        guard frames > 0, channels > 0 else { return }
        // An interleaved buffer has a single pointer, to every sample of every channel
        let interleaved = pcmBuffer.format.isInterleaved
        let pointers = interleaved ? 1 : channels
        let perPointer = interleaved ? frames * channels : frames
        var squares = 0.0
        var values = 0
        if let data = pcmBuffer.int16ChannelData {
            for p in 0 ..< pointers {
                for i in 0 ..< perPointer {
                    let value = Double(data[p][i])
                    squares += value * value
                }
            }
            values = pointers * perPointer
        } else if let data = pcmBuffer.floatChannelData {
            for p in 0 ..< pointers {
                for i in 0 ..< perPointer {
                    let value = Double(data[p][i]) * 32768
                    squares += value * value
                }
            }
            values = pointers * perPointer
        }
        lock.withLock {
            samples += Int64(frames)
            windowSquares += squares
            windowValues += values
            windowFrames += frames
            if windowFrames >= 2 * max(sampleRate, 1), windowValues > 0 {
                level = Int(sqrt(windowSquares / Double(windowValues)))
                windowSquares = 0
                windowValues = 0
                windowFrames = 0
            }
        }
    }

    var counters: (samples: Int64, level: Int) {
        lock.withLock { (samples, level) }
    }
}
