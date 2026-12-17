import AVFoundation
import SwiftUI

struct ContentView: View {
    @StateObject private var cam = CameraController()
    @Environment(\.scenePhase) private var scenePhase
    @State private var holding = false
    @State private var showAbout = false
    @State private var showRename = false
    @State private var nameDraft = ""

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            CameraPreview(controller: cam).ignoresSafeArea()

            HStack(alignment: .top, spacing: 12) {
                VStack(alignment: .leading, spacing: 8) {
                    Text(cam.status)
                        .font(.system(size: 13, design: .monospaced))
                        .foregroundStyle(.white)
                        .padding(8)
                        .background(Color.black.opacity(0.6))
                    liveButton
                    Button("ⓘ About · NDI®") { showAbout = true }
                        .buttonStyle(ChipStyle())
                    Spacer()
                    settingsBar
                }
                Spacer(minLength: 0)
                zoomControls
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
        }
        .statusBarHidden()
        .persistentSystemOverlays(.hidden)
        .onChange(of: scenePhase, initial: true) { _, phase in
            switch phase {
            case .active: cam.appBecameActive()
            case .background: cam.appEnteredBackground()
            default: break
            }
        }
        .sheet(isPresented: $showAbout) { AboutView() }
        .alert("NDI® source name", isPresented: $showRename) {
            TextField("Name", text: $nameDraft)
            Button("Save") { cam.rename(nameDraft) }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Receivers see it as \"\(cam.machineName) (name)\".")
        }
    }

    // MARK: Live / stop (hold 1 s)

    private var liveButton: some View {
        let label: String = cam.isLive
            ? (holding ? "Keep holding to stop…" : "● LIVE — hold to stop")
            : (holding ? "Keep holding to start…" : "■ STOPPED — hold to start")
        return Text(label)
            .font(.headline)
            .foregroundStyle(.white)
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
            .background(cam.isLive ? Color(red: 0.78, green: 0.16, blue: 0.16) : Color(red: 0.27, green: 0.35, blue: 0.39))
            .clipShape(RoundedRectangle(cornerRadius: 8))
            .scaleEffect(holding ? 0.96 : 1)
            .animation(.easeOut(duration: 0.15), value: holding)
            .onLongPressGesture(minimumDuration: 1, perform: {
                UINotificationFeedbackGenerator().notificationOccurred(.success)
                cam.toggleLive()
            }, onPressingChanged: { holding = $0 })
    }

    // MARK: Settings menus

    private var settingsBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                menu("\(cam.resolution.label) ▾", selection: Binding(get: { cam.resolution }, set: cam.setResolution),
                     options: cam.resolutions) { "\($0.label) · \($0.width)×\($0.height)" }
                menu("\(cam.fps) fps ▾", selection: Binding(get: { cam.fps }, set: cam.setFPS),
                     options: cam.fpsOptions) { "\($0) fps" }
                if cam.position == .back {
                    menu("\(cam.lensMode.rawValue) ▾", selection: Binding(get: { cam.lensMode }, set: cam.setLensMode),
                         options: cam.lensModes) {
                        $0 == .main ? "Main lens only (no lens switching)" : "All lenses (ultrawide … tele)"
                    }
                }
                menu("\(cam.whiteBalance.rawValue) ▾", selection: Binding(get: { cam.whiteBalance }, set: cam.setWhiteBalance),
                     options: WhiteBalance.allCases) { $0.rawValue }
                menu("\(cam.position == .back ? "Back" : "Front") ▾",
                     selection: Binding(get: { cam.position }, set: cam.setPosition),
                     options: [AVCaptureDevice.Position.back, .front]) { $0 == .back ? "Back camera" : "Front camera" }
                menu("Zoom: \(cam.zoomSpeed.rawValue) ▾", selection: $cam.zoomSpeed,
                     options: ZoomSpeed.allCases) { "Zoom speed: \($0.rawValue)" }
                menu("Audio: \(cam.audioEnabled ? "On" : "Off") ▾",
                     selection: Binding(get: { cam.audioEnabled }, set: cam.setAudioEnabled),
                     options: [false, true]) { $0 ? "Audio on (microphone)" : "Audio off" }
                Button("Name ✎") {
                    nameDraft = cam.sourceName
                    showRename = true
                }
                .buttonStyle(ChipStyle())
            }
        }
        .padding(4)
        .background(Color.black.opacity(0.4))
        .clipShape(RoundedRectangle(cornerRadius: 8))
    }

    private func menu<T: Hashable>(_ title: String, selection: Binding<T>, options: [T],
                                   label: @escaping (T) -> String) -> some View {
        Menu {
            Picker(title, selection: selection) {
                ForEach(options, id: \.self) { Text(label($0)).tag($0) }
            }
        } label: {
            Text(title).modifier(ChipLabel())
        }
        .disabled(options.count < 2)
    }

    // MARK: Zoom

    private var zoomControls: some View {
        HStack(alignment: .center, spacing: 8) {
            VStack(spacing: 6) {
                ForEach([5, 2, 1] as [Float], id: \.self) { preset in
                    if cam.zoomRange.contains(preset) {
                        Button("\(Int(preset))×") { cam.glide(to: preset) }
                            .buttonStyle(ChipStyle())
                    }
                }
            }
            VStack(spacing: 6) {
                Text(String(format: "%.1f×", cam.zoomDisplay))
                    .font(.title3.monospacedDigit())
                    .foregroundStyle(.white)
                    .padding(.horizontal, 8)
                    .background(Color.black.opacity(0.6))
                ZoomRocker(position: cam.zoomFraction, onDeflection: cam.setRocker)
                    .frame(width: 72)
            }
        }
    }
}

// MARK: - About (NDI® attribution required by the NDI SDK license)

struct AboutView: View {
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("JD10 Cam — Fundación JD10").font(.title2.bold())
            Text("Streams this device's camera as an NDI® source on the local network.")
            Text("This app uses the NDI® SDK. NDI® is a registered trademark of Vizrt NDI AB.")
            Link("Learn more about NDI®: https://ndi.video/", destination: URL(string: "https://ndi.video/")!)
            Spacer()
            Button("OK") { dismiss() }.frame(maxWidth: .infinity)
        }
        .padding(24)
    }
}

// MARK: - Styles

private struct ChipLabel: ViewModifier {
    func body(content: Content) -> some View {
        content
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(.white)
            .padding(.horizontal, 12)
            .padding(.vertical, 9)
            .background(Color(white: 0.3).opacity(0.9))
            .clipShape(RoundedRectangle(cornerRadius: 6))
    }
}

private struct ChipStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .modifier(ChipLabel())
            .opacity(configuration.isPressed ? 0.6 : 1)
    }
}
