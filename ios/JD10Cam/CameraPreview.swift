import AVFoundation
import SwiftUI

/// Camera preview with tap-to-focus, double-tap to glide back to 1×, and pinch to zoom.
struct CameraPreview: UIViewRepresentable {
    let controller: CameraController

    func makeUIView(context: Context) -> PreviewUIView {
        let view = PreviewUIView()
        view.previewLayer.session = controller.session
        view.previewLayer.videoGravity = .resizeAspect
        controller.previewLayer = view.previewLayer

        let doubleTap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.doubleTap))
        doubleTap.numberOfTapsRequired = 2
        let tap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.tap(_:)))
        tap.require(toFail: doubleTap)
        let pinch = UIPinchGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.pinch(_:)))
        [doubleTap, tap, pinch].forEach(view.addGestureRecognizer)
        return view
    }

    func updateUIView(_ uiView: PreviewUIView, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(controller: controller) }

    final class Coordinator: NSObject {
        let controller: CameraController
        private var pinchStart: CGFloat = 1
        init(controller: CameraController) { self.controller = controller }

        @objc func tap(_ g: UITapGestureRecognizer) {
            guard let view = g.view as? PreviewUIView else { return }
            let point = view.previewLayer.captureDevicePointConverted(fromLayerPoint: g.location(in: view))
            controller.focus(atDevicePoint: point)
        }

        @objc func doubleTap() { controller.glide(to: 1) }

        @objc func pinch(_ g: UIPinchGestureRecognizer) {
            if g.state == .began { pinchStart = controller.currentZoomFactor }
            controller.pinch(by: g.scale, from: pinchStart)
        }
    }
}

final class PreviewUIView: UIView {
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
    var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
}
