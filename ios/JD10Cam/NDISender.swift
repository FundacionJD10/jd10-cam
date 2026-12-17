import CoreMedia
import CoreVideo
import Foundation

/// Thin wrapper over the NDI® send API.
///
/// Video arrives as NV12 CVPixelBuffers (camera 420v) and is copied into one of two contiguous
/// buffers (NDI NV12 wants the UV plane right after the Y plane) and sent with the async API, so
/// encoding of frame N overlaps copying frame N+1.
final class NDISender {
    private let lock = NSLock()
    private var instance: NDIlib_send_instance_t?
    private var buffers: [UnsafeMutableRawPointer?] = [nil, nil]
    private var bufferSize = 0
    private var bufferIndex = 0
    private var lastSize = (w: 1280, h: 720)
    private var planarAudio: [Float] = []
    private static var initialized = false

    /// NDIlib_send_timecode_synthesize (INT64_MAX).
    private static let synthesizeTimecode = Int64.max

    var isRunning: Bool { lock.withLock { instance != nil } }

    @discardableResult
    func start(name: String, machineName: String) -> Bool {
        lock.withLock {
            if !Self.initialized {
                jd10cam_set_host_name(machineName)
                guard NDIlib_initialize() else { return false }
                Self.initialized = true
            }
            if instance != nil { return true }
            instance = name.withCString { cName in
                var desc = NDIlib_send_create_t(p_ndi_name: cName, p_groups: nil, clock_video: false, clock_audio: false)
                return NDIlib_send_create(&desc)
            }
            return instance != nil
        }
    }

    /// Stops the sender; with `sendBlack` receivers are left on black instead of the last frame.
    func stop(sendBlack: Bool = false) {
        lock.withLock {
            guard let instance else { return }
            NDIlib_send_send_video_async_v2(instance, nil)
            if sendBlack {
                let (w, h) = lastSize
                let size = w * h * 3 / 2
                let black = UnsafeMutableRawPointer.allocate(byteCount: size, alignment: 64)
                memset(black, 16, w * h)                    // Y: video black
                memset(black + w * h, 128, size - w * h)    // UV: neutral
                var frame = makeFrame(width: w, height: h, data: black, fps: 30)
                for _ in 0..<5 {
                    NDIlib_send_send_video_v2(instance, &frame)
                    usleep(33_000)
                }
                usleep(300_000) // let the network deliver them
                black.deallocate()
            }
            NDIlib_send_destroy(instance)
            self.instance = nil
            freeBuffers()
        }
    }

    var connections: Int {
        lock.withLock { instance.map { Int(NDIlib_send_get_no_connections($0, 0)) } ?? 0 }
    }

    func send(pixelBuffer: CVPixelBuffer, fps: Int) {
        lock.withLock {
            guard let instance else { return }
            let w = CVPixelBufferGetWidth(pixelBuffer) & ~1
            let h = CVPixelBufferGetHeight(pixelBuffer) & ~1
            let needed = w * h * 3 / 2
            if needed != bufferSize {
                NDIlib_send_send_video_async_v2(instance, nil) // NDI may still read the old buffer
                freeBuffers()
                buffers = [UnsafeMutableRawPointer.allocate(byteCount: needed, alignment: 64),
                           UnsafeMutableRawPointer.allocate(byteCount: needed, alignment: 64)]
                bufferSize = needed
            }
            guard let dst = buffers[bufferIndex] else { return }
            bufferIndex ^= 1

            CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly)
            defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }
            guard let y = CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, 0),
                  let uv = CVPixelBufferGetBaseAddressOfPlane(pixelBuffer, 1) else { return }
            copyPlane(from: y, stride: CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, 0),
                      to: dst, width: w, rows: h)
            copyPlane(from: uv, stride: CVPixelBufferGetBytesPerRowOfPlane(pixelBuffer, 1),
                      to: dst + w * h, width: w, rows: h / 2)

            lastSize = (w, h)
            var frame = makeFrame(width: w, height: h, data: dst, fps: fps)
            NDIlib_send_send_video_async_v2(instance, &frame)
        }
    }

    /// Sends interleaved float PCM.
    func sendAudio(interleaved: UnsafePointer<Float>, frames: Int, channels: Int, sampleRate: Int) {
        lock.withLock {
            guard let instance, frames > 0, channels > 0 else { return }
            if planarAudio.count < frames * channels { planarAudio = [Float](repeating: 0, count: frames * channels) }
            planarAudio.withUnsafeMutableBufferPointer { planar in
                for c in 0..<channels {
                    for i in 0..<frames { planar[c * frames + i] = interleaved[i * channels + c] }
                }
                var frame = NDIlib_audio_frame_v3_t()
                frame.sample_rate = Int32(sampleRate)
                frame.no_channels = Int32(channels)
                frame.no_samples = Int32(frames)
                frame.timecode = Self.synthesizeTimecode
                frame.FourCC = NDIlib_FourCC_audio_type_FLTP
                frame.p_data = UnsafeMutableRawPointer(planar.baseAddress!).assumingMemoryBound(to: UInt8.self)
                frame.channel_stride_in_bytes = Int32(frames * MemoryLayout<Float>.size)
                frame.p_metadata = nil
                frame.timestamp = 0
                NDIlib_send_send_audio_v3(instance, &frame)
            }
        }
    }

    // MARK: - Helpers

    private func makeFrame(width: Int, height: Int, data: UnsafeMutableRawPointer, fps: Int) -> NDIlib_video_frame_v2_t {
        var frame = NDIlib_video_frame_v2_t()
        frame.xres = Int32(width)
        frame.yres = Int32(height)
        frame.FourCC = NDIlib_FourCC_video_type_NV12
        frame.frame_rate_N = Int32(fps * 1000)
        frame.frame_rate_D = 1000
        frame.picture_aspect_ratio = 0 // square pixels
        frame.frame_format_type = NDIlib_frame_format_type_progressive
        frame.timecode = Self.synthesizeTimecode
        frame.p_data = data.assumingMemoryBound(to: UInt8.self)
        frame.line_stride_in_bytes = Int32(width)
        frame.p_metadata = nil
        frame.timestamp = 0
        return frame
    }

    private func copyPlane(from src: UnsafeMutableRawPointer, stride: Int, to dst: UnsafeMutableRawPointer, width: Int, rows: Int) {
        if stride == width {
            memcpy(dst, src, width * rows)
        } else {
            for r in 0..<rows { memcpy(dst + r * width, src + r * stride, width) }
        }
    }

    private func freeBuffers() {
        buffers.forEach { $0?.deallocate() }
        buffers = [nil, nil]
        bufferSize = 0
    }
}
