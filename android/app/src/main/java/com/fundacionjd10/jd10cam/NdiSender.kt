package com.fundacionjd10.jd10cam

import android.os.Build
import androidx.camera.core.ImageProxy

/** Thin wrapper over the native NDI sender (see ndi_bridge.cpp). */
object NdiSender {
    /** NDI machine name, e.g. "PIXEL-10". The full source name is "PIXEL-10 (Pixel 10)". */
    val machineName: String = Build.MODEL.uppercase().replace(Regex("[^A-Z0-9]+"), "-").trim('-')

    init {
        // The shim must be loaded (and configured) before libndi.so so NDI picks up the name.
        System.loadLibrary("hostshim")
        nativeSetHostName(machineName)
        System.loadLibrary("ndi")
        System.loadLibrary("jd10cam")
    }

    fun start(name: String): Boolean = nativeStart(name)
    /** Stops the sender; with [sendBlack] receivers are left on a black frame first. */
    fun stop(sendBlack: Boolean = false) = nativeStop(sendBlack)
    fun connections(): Int = nativeConnections()

    /** Sends one YUV_420_888 frame. The caller still owns (and must close) the image. */
    fun send(image: ImageProxy, fps: Int): Boolean {
        val planes = image.planes
        return nativeSendFrame(
            planes[0].buffer, planes[0].rowStride,
            planes[1].buffer, planes[2].buffer, planes[1].rowStride, planes[1].pixelStride,
            image.width, image.height, image.imageInfo.rotationDegrees, fps * 1000, 1000,
        )
    }

    /** Sends interleaved float PCM ([frames] per channel). */
    fun sendAudio(interleaved: FloatArray, frames: Int, channels: Int, sampleRate: Int): Boolean =
        nativeSendAudio(interleaved, frames, channels, sampleRate)

    @JvmStatic private external fun nativeSendAudio(data: FloatArray, frames: Int, channels: Int, sampleRate: Int): Boolean
    @JvmStatic private external fun nativeSetHostName(name: String)
    @JvmStatic private external fun nativeStart(name: String): Boolean
    @JvmStatic private external fun nativeStop(sendBlack: Boolean)
    @JvmStatic private external fun nativeConnections(): Int
    @JvmStatic private external fun nativeSendFrame(
        y: java.nio.ByteBuffer, yRowStride: Int,
        u: java.nio.ByteBuffer, v: java.nio.ByteBuffer, uvRowStride: Int, uvPixelStride: Int,
        width: Int, height: Int, rotation: Int, fpsN: Int, fpsD: Int,
    ): Boolean
}
