package io.openvidu.test.reactnative

import android.app.Application
import android.os.Build
import com.facebook.react.PackageList
import com.facebook.react.ReactApplication
import com.facebook.react.ReactHost
import com.facebook.react.ReactNativeApplicationEntryPoint.loadReactNative
import com.facebook.react.defaults.DefaultReactHost.getDefaultReactHost
import com.livekit.reactnative.LiveKitReactNative
import io.livekit.reactnative.webrtc.WebRTCModuleOptions
import livekit.org.webrtc.SoftwareVideoDecoderFactory
import livekit.org.webrtc.VideoCodecInfo
import livekit.org.webrtc.VideoDecoder
import livekit.org.webrtc.VideoDecoderFactory

class MainApplication : Application(), ReactApplication {

    override val reactHost: ReactHost by lazy {
        getDefaultReactHost(context = applicationContext, packageList = PackageList(this).packages)
    }

    override fun onCreate() {
        super.onCreate()
        // Before React Native starts, as the LiveKit SDK requires
        LiveKitReactNative.setup(this)
        // On an emulator, decode video in software, as the native app does: the emulator's
        // "hardware" decoders (c2.goldfish.*) hand every frame to the host and fall behind
        if (Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish") {
            WebRTCModuleOptions.getInstance().videoDecoderFactory = LazySoftwareVideoDecoderFactory()
        }
        loadReactNative(this)
    }

    // WebRTC's software decoders, created on first use: SoftwareVideoDecoderFactory needs the
    // WebRTC library, which the WebRTC module loads when it starts, after onCreate
    private class LazySoftwareVideoDecoderFactory : VideoDecoderFactory {
        private val factory by lazy { SoftwareVideoDecoderFactory() }

        override fun createDecoder(info: VideoCodecInfo): VideoDecoder? = factory.createDecoder(info)

        override fun getSupportedCodecs(): Array<VideoCodecInfo> = factory.supportedCodecs
    }
}
