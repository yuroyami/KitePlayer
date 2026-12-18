import SwiftUI
import AVFoundation
import KitePlayerKit

#if os(iOS)
import UIKit

/// The UIKit view of a player's picture: the library's own `KitePlayerUIView`, which picks the
/// Metal or the sample buffer renderer and keeps the picture through rotation and backgrounding.
public typealias KitePlayerVideoUIView = KitePlayerUIView

/// The SwiftUI view of a player's picture.
public struct KitePlayerVideoView: UIViewRepresentable {
    private let player: KitePlayer

    public init(player: KitePlayer) { self.player = player }

    public func makeUIView(context: Context) -> KitePlayerUIView {
        let view = KitePlayerUIView()
        view.player = player.kotlin
        return view
    }

    public func updateUIView(_ view: KitePlayerUIView, context: Context) {
        if view.player !== player.kotlin { view.player = player.kotlin }
    }

    public static func dismantleUIView(_ view: KitePlayerUIView, coordinator: ()) {
        view.player = nil
    }
}

#elseif os(macOS)
import AppKit

/// The AppKit view of a player's picture, drawn into a sample buffer layer.
public final class KitePlayerNSView: NSView {
    private let displayLayer = AVSampleBufferDisplayLayer()
    private var attached: KiteLayerVideo?

    /// The player whose picture this view shows, or nil for none.
    public var player: KitePlayerKit.KitePlayer? {
        didSet {
            guard player !== oldValue else { return }
            attached?.close()
            attached = player.map { KiteSwift.shared.attachLayer(player: $0, layer: displayLayer) }
        }
    }

    public override init(frame: NSRect) {
        super.init(frame: frame)
        wantsLayer = true
        displayLayer.videoGravity = .resizeAspect
        displayLayer.backgroundColor = NSColor.black.cgColor
        layer = displayLayer
    }

    public required init?(coder: NSCoder) {
        fatalError("KitePlayerNSView is made in code")
    }
}

/// The SwiftUI view of a player's picture.
public struct KitePlayerVideoView: NSViewRepresentable {
    private let player: KitePlayer

    public init(player: KitePlayer) { self.player = player }

    public func makeNSView(context: Context) -> KitePlayerNSView {
        let view = KitePlayerNSView(frame: .zero)
        view.player = player.kotlin
        return view
    }

    public func updateNSView(_ view: KitePlayerNSView, context: Context) {
        if view.player !== player.kotlin { view.player = player.kotlin }
    }

    public static func dismantleNSView(_ view: KitePlayerNSView, coordinator: ()) {
        view.player = nil
    }
}
#endif
