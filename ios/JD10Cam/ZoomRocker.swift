import SwiftUI

/// Spring-loaded zoom rocker, like the T/W rocker on a broadcast lens.
/// Touch anywhere on it and slide up (tele) or down (wide); the further from the touch-down point,
/// the faster the zoom. Releasing springs it back to the centre, which stops the zoom.
struct ZoomRocker: View {
    /// Where the current zoom sits in its range, 0 (widest) ... 1 (tightest).
    var position: Float
    var onDeflection: (Float) -> Void

    @State private var deflection: Float = 0
    @State private var touching = false

    var body: some View {
        GeometryReader { geo in
            let w = geo.size.width
            let h = geo.size.height
            let travel = h * 0.32
            let markerTop = w * 0.8, markerBottom = h - w * 0.8
            ZStack {
                Capsule().fill(Color.black.opacity(0.55))
                Capsule().strokeBorder(Color.white.opacity(0.45), lineWidth: 1.5)
                VStack {
                    Text("T").font(.title3.bold())
                    Spacer()
                    Text("W").font(.title3.bold())
                }
                .foregroundStyle(.white)
                .padding(.vertical, w * 0.35)
                Rectangle().fill(Color.white.opacity(0.5)).frame(width: w * 0.5, height: 2)
                Capsule().fill(Color.yellow)
                    .frame(width: w * 0.2, height: 4)
                    .position(x: w * 0.16, y: markerBottom - (markerBottom - markerTop) * CGFloat(position))
                Circle().fill(Color.white)
                    .frame(width: w * 0.62, height: w * 0.62)
                    .offset(y: -CGFloat(deflection) * travel)
            }
            .contentShape(Capsule())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        if !touching {
                            touching = true
                            UIImpactFeedbackGenerator(style: .light).impactOccurred()
                        }
                        var d = Float(-value.translation.height / travel)
                        d = min(max(d, -1), 1)
                        if abs(d) < 0.06 { d = 0 } // dead zone: a resting thumb doesn't creep
                        deflection = d
                        onDeflection(d)
                    }
                    .onEnded { _ in
                        touching = false
                        withAnimation(.easeOut(duration: 0.14)) { deflection = 0 }
                        onDeflection(0)
                    }
            )
        }
    }
}
