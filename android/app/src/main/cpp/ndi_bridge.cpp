// JNI bridge between the Android camera pipeline and the NDI SDK.
//
// Frames arrive as YUV_420_888 planes (Y, U, V with arbitrary row/pixel strides).
// They are packed into an NV12 buffer (Y plane followed by interleaved UV) and handed
// to NDI with the asynchronous send API, so encoding of frame N overlaps copying of N+1.

#include <jni.h>
#include <android/log.h>
#include <Processing.NDI.Lib.h>

#include <cstdint>
#include <cstring>
#include <chrono>
#include <mutex>
#include <thread>
#include <string>
#include <vector>

#define LOG_TAG "JD10Cam"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_mutex;
bool g_initialized = false;
NDIlib_send_instance_t g_sender = nullptr;
// Async send requires the buffer to stay valid until the next send call: double buffer.
std::vector<uint8_t> g_buffers[2];
int g_bufferIndex = 0;
// Size of the last frame sent, used for the black frame on stop.
int g_lastW = 1280;
int g_lastH = 720;

void flushAsync() {
    if (g_sender) NDIlib_send_send_video_async_v2(g_sender, nullptr);
}

// Copy the Y plane, optionally rotated 180 degrees.
void copyLuma(uint8_t* dst, const uint8_t* src, int rowStride, int w, int h, bool rotate180) {
    if (!rotate180) {
        if (rowStride == w) {
            std::memcpy(dst, src, static_cast<size_t>(w) * h);
        } else {
            for (int y = 0; y < h; ++y) std::memcpy(dst + y * w, src + y * rowStride, w);
        }
        return;
    }
    for (int y = 0; y < h; ++y) {
        const uint8_t* s = src + static_cast<size_t>(h - 1 - y) * rowStride;
        uint8_t* d = dst + static_cast<size_t>(y) * w;
        for (int x = 0; x < w; ++x) d[x] = s[w - 1 - x];
    }
}

// Build the interleaved NV12 UV plane (U first) from the U and V planes.
void copyChroma(uint8_t* dst, const uint8_t* u, const uint8_t* v, long uCap, int rowStride,
                int pixelStride, int w, int h, bool rotate180) {
    const int cw = w / 2;
    const int ch = h / 2;
    // Fast path: the buffer is already semi-planar with U first (U plane address + 1 == V).
    // Rows can then be copied straight from the U plane.
    const bool nv12Layout = pixelStride == 2 && v == u + 1;
    for (int y = 0; y < ch; ++y) {
        const int srcRow = rotate180 ? (ch - 1 - y) : y;
        const long rowOff = static_cast<long>(srcRow) * rowStride;
        uint8_t* d = dst + static_cast<size_t>(y) * w;
        if (!rotate180 && nv12Layout && rowOff + 2L * cw <= uCap) {
            std::memcpy(d, u + rowOff, 2 * cw);
            continue;
        }
        for (int x = 0; x < cw; ++x) {
            const int sx = rotate180 ? (cw - 1 - x) : x;
            const long off = rowOff + static_cast<long>(sx) * pixelStride;
            d[2 * x] = u[off];
            d[2 * x + 1] = v[off];
        }
    }
}

std::string jstringToString(JNIEnv* env, jstring s) {
    const char* chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_fundacionjd10_jd10cam_NdiSender_nativeStart(JNIEnv* env, jclass, jstring name) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_initialized) {
        if (!NDIlib_initialize()) {
            LOGE("NDIlib_initialize failed (CPU not supported?)");
            return JNI_FALSE;
        }
        g_initialized = true;
        LOGI("NDI %s initialized", NDIlib_version());
    }
    if (g_sender) return JNI_TRUE;

    const std::string ndiName = jstringToString(env, name);
    NDIlib_send_create_t desc;
    desc.p_ndi_name = ndiName.c_str();
    desc.p_groups = nullptr;
    desc.clock_video = false;  // the camera paces frames
    desc.clock_audio = false;
    g_sender = NDIlib_send_create(&desc);
    if (!g_sender) {
        LOGE("NDIlib_send_create failed");
        return JNI_FALSE;
    }
    LOGI("NDI sender '%s' created", ndiName.c_str());
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_fundacionjd10_jd10cam_NdiSender_nativeStop(JNIEnv*, jclass, jboolean sendBlack) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_sender) return;
    flushAsync();
    if (sendBlack) {
        // A few black frames so receivers end on black instead of a frozen last frame.
        const int w = g_lastW, h = g_lastH;
        std::vector<uint8_t> black(static_cast<size_t>(w) * h * 3 / 2);
        std::memset(black.data(), 16, static_cast<size_t>(w) * h);                   // Y: video black
        std::memset(black.data() + static_cast<size_t>(w) * h, 128, black.size() - static_cast<size_t>(w) * h);  // UV: neutral
        NDIlib_video_frame_v2_t frame;
        frame.xres = w;
        frame.yres = h;
        frame.FourCC = NDIlib_FourCC_video_type_NV12;
        frame.frame_rate_N = 30000;
        frame.frame_rate_D = 1000;
        frame.picture_aspect_ratio = 0.0f;
        frame.frame_format_type = NDIlib_frame_format_type_progressive;
        frame.timecode = NDIlib_send_timecode_synthesize;
        frame.p_data = black.data();
        frame.line_stride_in_bytes = w;
        frame.p_metadata = nullptr;
        frame.timestamp = 0;
        for (int i = 0; i < 5; ++i) {
            NDIlib_send_send_video_v2(g_sender, &frame);
            std::this_thread::sleep_for(std::chrono::milliseconds(33));
        }
        // Give the network a moment to deliver them before the sender goes away.
        std::this_thread::sleep_for(std::chrono::milliseconds(300));
    }
    NDIlib_send_destroy(g_sender);
    g_sender = nullptr;
    g_buffers[0].clear();
    g_buffers[0].shrink_to_fit();
    g_buffers[1].clear();
    g_buffers[1].shrink_to_fit();
    LOGI("NDI sender destroyed");
}

JNIEXPORT jint JNICALL
Java_com_fundacionjd10_jd10cam_NdiSender_nativeConnections(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_sender) return 0;
    return NDIlib_send_get_no_connections(g_sender, 0);
}

JNIEXPORT jboolean JNICALL
Java_com_fundacionjd10_jd10cam_NdiSender_nativeSendFrame(
        JNIEnv* env, jclass,
        jobject yBuf, jint yRowStride,
        jobject uBuf, jobject vBuf, jint uvRowStride, jint uvPixelStride,
        jint width, jint height, jint rotation, jint fpsN, jint fpsD) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_sender) return JNI_FALSE;

    auto* y = static_cast<const uint8_t*>(env->GetDirectBufferAddress(yBuf));
    auto* u = static_cast<const uint8_t*>(env->GetDirectBufferAddress(uBuf));
    auto* v = static_cast<const uint8_t*>(env->GetDirectBufferAddress(vBuf));
    if (!y || !u || !v) return JNI_FALSE;
    const long uCap = env->GetDirectBufferCapacity(uBuf);

    const int w = width & ~1;
    const int h = height & ~1;
    const bool rotate180 = rotation == 180;
    g_lastW = w;
    g_lastH = h;

    std::vector<uint8_t>& buf = g_buffers[g_bufferIndex];
    g_bufferIndex ^= 1;
    const size_t needed = static_cast<size_t>(w) * h * 3 / 2;
    if (buf.size() != needed) {
        // Changing the size of a buffer that NDI may still be reading: flush first.
        flushAsync();
        buf.resize(needed);
    }

    copyLuma(buf.data(), y, yRowStride, w, h, rotate180);
    copyChroma(buf.data() + static_cast<size_t>(w) * h, u, v, uCap, uvRowStride, uvPixelStride,
               w, h, rotate180);

    NDIlib_video_frame_v2_t frame;
    frame.xres = w;
    frame.yres = h;
    frame.FourCC = NDIlib_FourCC_video_type_NV12;
    frame.frame_rate_N = fpsN;
    frame.frame_rate_D = fpsD;
    frame.picture_aspect_ratio = 0.0f;  // square pixels
    frame.frame_format_type = NDIlib_frame_format_type_progressive;
    frame.timecode = NDIlib_send_timecode_synthesize;
    frame.p_data = buf.data();
    frame.line_stride_in_bytes = w;
    frame.p_metadata = nullptr;
    frame.timestamp = 0;

    NDIlib_send_send_video_async_v2(g_sender, &frame);
    return JNI_TRUE;
}

// Audio (optional, off by default): interleaved float PCM in, planar float (FLTP) out.
JNIEXPORT jboolean JNICALL
Java_com_fundacionjd10_jd10cam_NdiSender_nativeSendAudio(
        JNIEnv* env, jclass, jfloatArray data, jint frames, jint channels, jint sampleRate) {
    if (frames <= 0 || channels <= 0) return JNI_FALSE;
    static std::vector<float> planar;
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_sender) return JNI_FALSE;
    planar.resize(static_cast<size_t>(frames) * channels);
    jfloat* in = env->GetFloatArrayElements(data, nullptr);
    if (!in) return JNI_FALSE;
    for (int c = 0; c < channels; ++c) {
        float* dst = planar.data() + static_cast<size_t>(c) * frames;
        for (int i = 0; i < frames; ++i) dst[i] = in[i * channels + c];
    }
    env->ReleaseFloatArrayElements(data, in, JNI_ABORT);

    NDIlib_audio_frame_v3_t frame;
    frame.sample_rate = sampleRate;
    frame.no_channels = channels;
    frame.no_samples = frames;
    frame.timecode = NDIlib_send_timecode_synthesize;
    frame.FourCC = NDIlib_FourCC_audio_type_FLTP;
    frame.p_data = reinterpret_cast<uint8_t*>(planar.data());
    frame.channel_stride_in_bytes = frames * static_cast<int>(sizeof(float));
    frame.p_metadata = nullptr;
    frame.timestamp = 0;
    NDIlib_send_send_audio_v3(g_sender, &frame);
    return JNI_TRUE;
}

}  // extern "C"
