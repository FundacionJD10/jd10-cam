import AVFoundation
import Combine
import Network
import UIKit

// MARK: - Settings types

struct Resolution: Hashable, Identifiable {
    let width: Int32
    let height: Int32
    var id: String { "\(width)x\(height)" }
    var label: String {
        switch height {
        case 2160: return "4K"
        case 1080: return "1080p"
        case 720: return "720p"
        default: return "\(width)×\(height)"
        }
    }
    static let standard = [Resolution(width: 3840, height: 2160), Resolution(width: 1920, height: 1080),
                           Resolution(width: 1280, height: 720)]
    static let hd720 = Resolution(width: 1280, height: 720)
}

/// "Main" uses the main (wide) camera only: zoom is a crop of that sensor, so colour and framing
/// never jump. "All" uses the virtual multi-camera, which switches lenses (ultrawide ... tele).
enum LensMode: String, CaseIterable, Identifiable {
    case main = "Main", all = "All"
    var id: String { rawValue }
}

enum WhiteBalance: String, CaseIterable, Identifiable {
    case auto = "WB Auto", lock = "WB Lock", daylight = "Daylight", cloudy = "Cloudy",
         tungsten = "Tungsten", fluorescent = "Fluorescent"
    var id: String { rawValue }
    var kelvin: Float? {
        switch self {
        case .daylight: return 5500
        case .cloudy: return 6500
        case .tungsten: return 3200
        case .fluorescent: return 4000
        default: return nil
        }
    }
}

/// Rocker speed at full push, in doublings of the zoom factor per second.
enum ZoomSpeed: String, CaseIterable, Identifiable {
    case slow = "Slow", normal = "Normal", fast = "Fast"
    var id: String { rawValue }
    var rate: Float {
        switch self {
        case .slow: return 0.5
        case .normal: return 1.2
        case .fast: return 2.5
        }
    }
}

// MARK: - Controller

final class CameraController: NSObject, ObservableObject {
    // UI state
    @Published private(set) var status = "Starting…"
    @Published private(set) var isLive = true
    @Published private(set) var zoomDisplay: Float = 1
    @Published private(set) var zoomFraction: Float = 0
    @Published private(set) var zoomRange: ClosedRange<Float> = 1...1   // display units (1× = main lens)
    @Published private(set) var resolutions: [Resolution] = [.hd720]
    @Published private(set) var fpsOptions: [Int] = [30]
    @Published private(set) var lensModes: [LensMode] = [.main]
    @Published private(set) var resolution: Resolution
    @Published private(set) var fps: Int
    @Published private(set) var lensMode: LensMode
    @Published private(set) var whiteBalance: WhiteBalance
    @Published private(set) var position: AVCaptureDevice.Position
    @Published private(set) var audioEnabled: Bool
    @Published private(set) var sourceName: String
    @Published var zoomSpeed: ZoomSpeed { didSet { defaults.set(zoomSpeed.rawValue, forKey: "zoomSpeed") } }

    let session = AVCaptureSession()
    weak var previewLayer: AVCaptureVideoPreviewLayer?

    private let defaults = UserDefaults.standard
    private let ndi = NDISender()
    private let sessionQueue = DispatchQueue(label: "camera.session")
    private let videoQueue = DispatchQueue(label: "camera.video", qos: .userInteractive)
    private let audioQueue = DispatchQueue(label: "camera.audio", qos: .userInteractive)
    private let videoOutput = AVCaptureVideoDataOutput()
    private let audioOutput = AVCaptureAudioDataOutput()
    private var videoInput: AVCaptureDeviceInput?
    private var audioInput: AVCaptureDeviceInput?
    private var device: AVCaptureDevice?
    private var rotationCoordinator: AVCaptureDevice.RotationCoordinator?
    private var observers: [NSKeyValueObservation] = []
    private var rotationObserver: NSKeyValueObservation?

    /// Device zoom factor that shows as 1× (the main lens; > 1 when the virtual device starts at ultrawide).
    private var displayScale: CGFloat = 1
    private var minFactor: CGFloat = 1
    private var maxFactor: CGFloat = 1
    private var lastRockerSent: Float = 0

    // Stats
    private let statsLock = NSLock()
    private var framesInWindow = 0
    private var lastFrameSize = ""
    private var windowStart = Date()
    private var micPeakDb: Float = -100
    private var activeLens = ""
    private var statsTimer: Timer?

    // NDI state
    private var userStopped = false
    private var appActive = false
    let machineName: String

    // Network
    private let pathMonitor = NWPathMonitor()
    private var senderAddresses: Set<String> = []
    private var lanLost = false
    private var networkWork: DispatchWorkItem?

    override init() {
        let defaults = UserDefaults.standard
        let model = DeviceModel.name
        machineName = DeviceModel.machineName(from: model)
        sourceName = defaults.string(forKey: "sourceName") ?? model
        resolution = Resolution.standard.first { $0.id == defaults.string(forKey: "resolution") } ?? .hd720
        fps = defaults.object(forKey: "fps") as? Int ?? 30
        lensMode = LensMode(rawValue: defaults.string(forKey: "lens") ?? "") ?? .main
        whiteBalance = WhiteBalance(rawValue: defaults.string(forKey: "wb") ?? "") ?? .auto
        position = defaults.string(forKey: "position") == "front" ? .front : .back
        audioEnabled = defaults.bool(forKey: "audio") // off by default
        zoomSpeed = ZoomSpeed(rawValue: defaults.string(forKey: "zoomSpeed") ?? "") ?? .normal
        super.init()
        videoOutput.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange]
        videoOutput.alwaysDiscardsLateVideoFrames = true
        videoOutput.setSampleBufferDelegate(self, queue: videoQueue)
        audioOutput.setSampleBufferDelegate(self, queue: audioQueue)
        startNetworkMonitor()
    }

    // MARK: Lifecycle

    func appBecameActive() {
        appActive = true
        UIApplication.shared.isIdleTimerDisabled = true
        AVCaptureDevice.requestAccess(for: .video) { granted in
            guard granted else {
                DispatchQueue.main.async { self.status = "Camera permission is required (Settings → JD10 Cam)" }
                return
            }
            self.sessionQueue.async {
                if !self.userStopped { self.startNDI() }
                self.configureSession()
                if !self.session.isRunning { self.session.startRunning() }
            }
        }
        if statsTimer == nil {
            statsTimer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in self?.updateStatus() }
        }
    }

    /// NDI recommends releasing the sender in the background (iOS suspends networking).
    func appEnteredBackground() {
        appActive = false
        sessionQueue.async {
            self.ndi.stop(sendBlack: true)
            self.session.stopRunning()
        }
    }

    private func startNDI() {
        _ = ndi.start(name: sourceName, machineName: machineName)
        senderAddresses = Self.lanAddresses()
        lanLost = false
    }

    /// Hold-to-toggle: stopping sends black frames first, so receivers don't freeze on the last frame.
    func toggleLive() {
        let stop = !userStopped
        userStopped = stop
        isLive = !stop
        sessionQueue.async {
            if stop { self.ndi.stop(sendBlack: true) } else { self.startNDI() }
        }
    }

    func rename(_ name: String) {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, trimmed != sourceName else { return }
        sourceName = trimmed
        defaults.set(trimmed, forKey: "sourceName")
        sessionQueue.async {
            guard !self.userStopped, self.ndi.isRunning else { return }
            self.ndi.stop()
            self.startNDI()
        }
    }

    // MARK: Settings

    func setResolution(_ r: Resolution) { set(r, \.resolution, key: "resolution", value: r.id) }
    func setFPS(_ f: Int) { set(f, \.fps, key: "fps", value: f) }
    func setLensMode(_ m: LensMode) { set(m, \.lensMode, key: "lens", value: m.rawValue) }
    func setPosition(_ p: AVCaptureDevice.Position) { set(p, \.position, key: "position", value: p == .front ? "front" : "back") }

    func setWhiteBalance(_ wb: WhiteBalance) {
        whiteBalance = wb
        defaults.set(wb.rawValue, forKey: "wb")
        sessionQueue.async { self.applyWhiteBalance() }
    }

    func setAudioEnabled(_ on: Bool) {
        guard on else { updateAudio(false); return }
        AVCaptureDevice.requestAccess(for: .audio) { granted in
            DispatchQueue.main.async {
                if granted { self.updateAudio(true) } else { self.status = "Microphone permission is needed for audio" }
            }
        }
    }

    private func updateAudio(_ on: Bool) {
        audioEnabled = on
        defaults.set(on, forKey: "audio")
        sessionQueue.async { self.configureSession() }
    }

    private func set<T>(_ value: T, _ keyPath: ReferenceWritableKeyPath<CameraController, T>, key: String, value stored: Any) {
        self[keyPath: keyPath] = value
        defaults.set(stored, forKey: key)
        sessionQueue.async { self.configureSession() }
    }

    // MARK: Session

    private func pickDevice() -> AVCaptureDevice? {
        if position == .back && lensMode == .all, let virtual = Self.virtualBackCamera() { return virtual }
        return AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: position)
    }

    private static func virtualBackCamera() -> AVCaptureDevice? {
        AVCaptureDevice.DiscoverySession(
            deviceTypes: [.builtInTripleCamera, .builtInDualWideCamera, .builtInDualCamera],
            mediaType: .video, position: .back
        ).devices.first
    }

    /// Runs on sessionQueue.
    private func configureSession() {
        guard let newDevice = pickDevice() else {
            DispatchQueue.main.async { self.status = "No camera available" }
            return
        }
        session.beginConfiguration()
        if newDevice != device {
            if let videoInput { session.removeInput(videoInput) }
            guard let input = try? AVCaptureDeviceInput(device: newDevice), session.canAddInput(input) else {
                session.commitConfiguration()
                return
            }
            session.addInput(input)
            videoInput = input
            device = newDevice
        }
        if !session.outputs.contains(videoOutput), session.canAddOutput(videoOutput) {
            session.addOutput(videoOutput)
        }
        configureAudio()

        let available = Resolution.standard.filter { r in newDevice.formats.contains { Self.matches($0, r) } }
        let res = available.contains(resolution) ? resolution : (available.last ?? .hd720)
        let fpsList = [30, 60].filter { f in newDevice.formats.contains { Self.matches($0, res) && Self.supports($0, fps: f) } }
        let chosenFps = fpsList.contains(fps) ? fps : (fpsList.first ?? 30)
        if let format = newDevice.formats.first(where: { Self.matches($0, res) && Self.supports($0, fps: chosenFps) }),
           (try? newDevice.lockForConfiguration()) != nil {
            newDevice.activeFormat = format
            let duration = CMTime(value: 1, timescale: CMTimeScale(chosenFps))
            newDevice.activeVideoMinFrameDuration = duration
            newDevice.activeVideoMaxFrameDuration = duration
            newDevice.unlockForConfiguration()
        }
        session.commitConfiguration()

        // Zoom range in device factors; 1× (display) = main lens.
        displayScale = 1
        if newDevice.isVirtualDevice, newDevice.constituentDevices.contains(where: { $0.deviceType == .builtInUltraWideCamera }),
           let first = newDevice.virtualDeviceSwitchOverVideoZoomFactors.first {
            displayScale = CGFloat(truncating: first)
        }
        minFactor = newDevice.minAvailableVideoZoomFactor
        let cap: CGFloat = newDevice.isVirtualDevice ? 15 : 5
        maxFactor = min(newDevice.maxAvailableVideoZoomFactor, displayScale * cap)
        if (try? newDevice.lockForConfiguration()) != nil {
            newDevice.videoZoomFactor = min(max(displayScale, minFactor), maxFactor)
            newDevice.unlockForConfiguration()
        }
        applyWhiteBalance()
        observe(newDevice)

        let hasVirtual = position == .back && Self.virtualBackCamera() != nil
        let range = Float(minFactor / displayScale)...Float(maxFactor / displayScale)
        DispatchQueue.main.async {
            self.resolutions = available.isEmpty ? [.hd720] : available
            self.resolution = res
            self.fpsOptions = fpsList.isEmpty ? [30] : fpsList
            self.fps = chosenFps
            self.lensModes = hasVirtual ? [.main, .all] : [.main]
            self.zoomRange = range
            self.setUpRotation(for: newDevice)
        }
    }

    private func configureAudio() {
        let wanted = audioEnabled && AVCaptureDevice.authorizationStatus(for: .audio) == .authorized
        if wanted {
            if audioInput == nil, let mic = AVCaptureDevice.default(for: .audio),
               let input = try? AVCaptureDeviceInput(device: mic), session.canAddInput(input) {
                session.addInput(input)
                audioInput = input
            }
            if !session.outputs.contains(audioOutput), session.canAddOutput(audioOutput) {
                session.addOutput(audioOutput)
            }
        } else {
            if let audioInput { session.removeInput(audioInput) }
            audioInput = nil
            if session.outputs.contains(audioOutput) { session.removeOutput(audioOutput) }
            statsLock.withLock { micPeakDb = -100 }
        }
    }

    private static func matches(_ format: AVCaptureDevice.Format, _ r: Resolution) -> Bool {
        let d = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
        return d.width == r.width && d.height == r.height &&
            CMFormatDescriptionGetMediaSubType(format.formatDescription) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
    }

    private static func supports(_ format: AVCaptureDevice.Format, fps: Int) -> Bool {
        format.videoSupportedFrameRateRanges.contains { $0.minFrameRate <= Double(fps) && Double(fps) <= $0.maxFrameRate }
    }

    /// Keeps preview and output upright in both landscape orientations.
    private func setUpRotation(for device: AVCaptureDevice) {
        let coordinator = AVCaptureDevice.RotationCoordinator(device: device, previewLayer: previewLayer)
        rotationCoordinator = coordinator
        let apply = { [weak self] in
            guard let self else { return }
            self.previewLayer?.connection?.videoRotationAngle = coordinator.videoRotationAngleForHorizonLevelPreview
            let angle = coordinator.videoRotationAngleForHorizonLevelCapture
            self.sessionQueue.async {
                if let c = self.videoOutput.connection(with: .video), c.isVideoRotationAngleSupported(angle) {
                    c.videoRotationAngle = angle
                }
            }
        }
        apply()
        rotationObserver = coordinator.observe(\.videoRotationAngleForHorizonLevelCapture) { _, _ in
            DispatchQueue.main.async(execute: apply)
        }
    }

    private func observe(_ device: AVCaptureDevice) {
        observers = [
            device.observe(\.videoZoomFactor, options: [.initial, .new]) { [weak self] dev, _ in
                guard let self else { return }
                let display = Float(dev.videoZoomFactor / self.displayScale)
                let lo = self.minFactor, hi = self.maxFactor
                let fraction = hi > lo ? Float(log(dev.videoZoomFactor / lo) / log(hi / lo)) : 0
                DispatchQueue.main.async {
                    self.zoomDisplay = display
                    self.zoomFraction = min(max(fraction, 0), 1)
                }
            },
            device.observe(\.activePrimaryConstituent, options: [.initial, .new]) { [weak self] dev, _ in
                let name: String
                switch (dev.activePrimaryConstituent ?? dev).deviceType {
                case .builtInUltraWideCamera: name = "ultrawide"
                case .builtInTelephotoCamera: name = "tele"
                default: name = "main"
                }
                self?.statsLock.withLock { self?.activeLens = name }
            },
        ]
    }

    // MARK: Zoom, focus, white balance

    /// Rocker deflection -1 (wide) ... 1 (tele): ramps the zoom with speed ∝ deflection².
    func setRocker(_ d: Float) {
        if d != 0 && lastRockerSent != 0 && abs(d - lastRockerSent) < 0.03 { return }
        lastRockerSent = d
        sessionQueue.async {
            guard let dev = self.device, (try? dev.lockForConfiguration()) != nil else { return }
            defer { dev.unlockForConfiguration() }
            if d == 0 {
                dev.cancelVideoZoomRamp()
            } else {
                dev.ramp(toVideoZoomFactor: d > 0 ? self.maxFactor : self.minFactor,
                         withRate: max(0.05, self.zoomSpeed.rate * d * d))
            }
        }
    }

    /// Smoothly glides to a zoom (display units), like a preset recall on a servo lens.
    func glide(to display: Float) {
        sessionQueue.async {
            guard let dev = self.device, (try? dev.lockForConfiguration()) != nil else { return }
            defer { dev.unlockForConfiguration() }
            let target = min(max(CGFloat(display) * self.displayScale, self.minFactor), self.maxFactor)
            dev.ramp(toVideoZoomFactor: target, withRate: 3)
        }
    }

    func pinch(by scale: CGFloat, from start: CGFloat) {
        sessionQueue.async {
            guard let dev = self.device, (try? dev.lockForConfiguration()) != nil else { return }
            defer { dev.unlockForConfiguration() }
            dev.cancelVideoZoomRamp()
            dev.videoZoomFactor = min(max(start * scale, self.minFactor), self.maxFactor)
        }
    }

    var currentZoomFactor: CGFloat { device?.videoZoomFactor ?? 1 }

    func focus(atDevicePoint point: CGPoint) {
        sessionQueue.async {
            guard let dev = self.device, (try? dev.lockForConfiguration()) != nil else { return }
            defer { dev.unlockForConfiguration() }
            if dev.isFocusPointOfInterestSupported, dev.isFocusModeSupported(.autoFocus) {
                dev.focusPointOfInterest = point
                dev.focusMode = .autoFocus
            }
            if dev.isExposurePointOfInterestSupported, dev.isExposureModeSupported(.autoExpose) {
                dev.exposurePointOfInterest = point
                dev.exposureMode = .autoExpose
            }
        }
    }

    /// Runs on sessionQueue.
    private func applyWhiteBalance() {
        guard let dev = device, (try? dev.lockForConfiguration()) != nil else { return }
        defer { dev.unlockForConfiguration() }
        switch whiteBalance {
        case .auto:
            if dev.isWhiteBalanceModeSupported(.continuousAutoWhiteBalance) { dev.whiteBalanceMode = .continuousAutoWhiteBalance }
        case .lock:
            if dev.isWhiteBalanceModeSupported(.locked) { dev.whiteBalanceMode = .locked }
        default:
            guard let kelvin = whiteBalance.kelvin, dev.isLockingWhiteBalanceWithCustomDeviceGainsSupported else { return }
            var gains = dev.deviceWhiteBalanceGains(for: .init(temperature: kelvin, tint: 0))
            let maxGain = dev.maxWhiteBalanceGain
            gains.redGain = min(max(gains.redGain, 1), maxGain)
            gains.greenGain = min(max(gains.greenGain, 1), maxGain)
            gains.blueGain = min(max(gains.blueGain, 1), maxGain)
            dev.setWhiteBalanceModeLocked(with: gains)
        }
    }

    // MARK: Network

    /// Same policy as the Android app: when Wi-Fi/Ethernet comes back after a drop, or the LAN
    /// address changes, recreate the sender once so it re-announces and opens fresh sockets.
    private func startNetworkMonitor() {
        pathMonitor.pathUpdateHandler = { [weak self] _ in
            DispatchQueue.main.async {
                guard let self else { return }
                self.networkWork?.cancel()
                let work = DispatchWorkItem { [weak self] in self?.evaluateNetwork() }
                self.networkWork = work
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.5, execute: work)
            }
        }
        pathMonitor.start(queue: DispatchQueue(label: "network.monitor"))
    }

    private func evaluateNetwork() {
        let now = Self.lanAddresses()
        if now.isEmpty {
            lanLost = true
            return
        }
        guard now != senderAddresses || lanLost else { return }
        senderAddresses = now
        lanLost = false
        guard appActive, !userStopped else { return }
        sessionQueue.async {
            self.ndi.stop()
            self.startNDI()
        }
    }

    /// IPv4 addresses of Wi-Fi/Ethernet interfaces (en*).
    static func lanAddresses() -> Set<String> {
        var result = Set<String>()
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0, let first = list else { return result }
        defer { freeifaddrs(list) }
        for ptr in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let ifa = ptr.pointee
            guard let addr = ifa.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET),
                  (ifa.ifa_flags & UInt32(IFF_UP)) != 0,
                  String(cString: ifa.ifa_name).hasPrefix("en") else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                result.insert(String(cString: host))
            }
        }
        return result
    }

    // MARK: Status

    private func updateStatus() {
        let (frames, size, peak, lens): (Int, String, Float, String) = statsLock.withLock {
            defer { framesInWindow = 0 }
            return (framesInWindow, lastFrameSize, micPeakDb, activeLens)
        }
        let elapsed = Date().timeIntervalSince(windowStart)
        windowStart = Date()
        let rate = elapsed > 0 ? Double(frames) / elapsed : 0
        let receivers = ndi.connections
        var lines = [ndi.isRunning ? "NDI®: \(machineName) (\(sourceName))" : (userStopped ? "NDI®: stopped" : "NDI®: not running")]
        lines.append("\(size.isEmpty ? "—" : size)  \(String(format: "%.1f", rate)) fps  •  \(lens)")
        var third = receivers == 1 ? "1 receiver" : "\(receivers) receivers"
        if audioEnabled { third += String(format: "  •  mic %.0f dB", peak) }
        if let ip = Self.lanAddresses().sorted().first { third += "  •  \(ip)" }
        lines.append(third)
        status = lines.joined(separator: "\n")
    }
}

// MARK: - Capture delegates

extension CameraController: AVCaptureVideoDataOutputSampleBufferDelegate, AVCaptureAudioDataOutputSampleBufferDelegate {
    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        if output === videoOutput {
            guard let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer), ndi.isRunning else { return }
            ndi.send(pixelBuffer: pixelBuffer, fps: fps)
            let size = "\(CVPixelBufferGetWidth(pixelBuffer))×\(CVPixelBufferGetHeight(pixelBuffer))"
            statsLock.withLock {
                framesInWindow += 1
                lastFrameSize = size
            }
        } else if output === audioOutput {
            handleAudio(sampleBuffer)
        }
    }

    /// Converts captured PCM (Int16 or Float, interleaved) to interleaved Float and sends it.
    private func handleAudio(_ sampleBuffer: CMSampleBuffer) {
        guard audioEnabled,
              let format = CMSampleBufferGetFormatDescription(sampleBuffer),
              let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(format)?.pointee else { return }
        let frames = CMSampleBufferGetNumSamples(sampleBuffer)
        let channels = Int(asbd.mChannelsPerFrame)
        guard frames > 0, channels > 0 else { return }

        var abl = AudioBufferList()
        var block: CMBlockBuffer?
        let status = CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sampleBuffer, bufferListSizeNeededOut: nil, bufferListOut: &abl,
            bufferListSize: MemoryLayout<AudioBufferList>.size, blockBufferAllocator: nil,
            blockBufferMemoryAllocator: nil, flags: kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment,
            blockBufferOut: &block)
        guard status == noErr, let data = abl.mBuffers.mData else { return }

        let count = frames * channels
        var samples = [Float](repeating: 0, count: count)
        if asbd.mFormatFlags & kAudioFormatFlagIsFloat != 0 {
            let src = data.assumingMemoryBound(to: Float.self)
            for i in 0..<count { samples[i] = src[i] }
        } else if asbd.mBitsPerChannel == 16 {
            let src = data.assumingMemoryBound(to: Int16.self)
            for i in 0..<count { samples[i] = Float(src[i]) / 32768 }
        } else {
            return
        }
        let peak = samples.reduce(0) { max($0, abs($1)) }
        statsLock.withLock { micPeakDb = peak > 0 ? 20 * log10(peak) : -100 }
        guard ndi.isRunning else { return }
        samples.withUnsafeBufferPointer {
            ndi.sendAudio(interleaved: $0.baseAddress!, frames: frames, channels: channels, sampleRate: Int(asbd.mSampleRate))
        }
    }
}
