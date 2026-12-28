import SwiftUI
import AVFoundation
import KitePlayerKit

#if os(iOS)
import UIKit

/// The UIKit view of a player's picture, drawn into a sample buffer layer. Swift cannot import
/// a Kotlin subclass of `UIView`, so this view is written in Swift, as `KitePlayerVideoNSView` is.
public final class KitePlayerVideoUIView: UIView {
    public override class var layerClass: AnyClass { AVSampleBufferDisplayLayer.self }

    /// The layer the picture is in, for a `KitePlayerPictureInPicture` that the app makes itself.
    public var displayLayer: AVSampleBufferDisplayLayer { layer as! AVSampleBufferDisplayLayer }

    // The end of the view reads it too, which Swift runs outside the main actor.
    private nonisolated(unsafe) var attached: KiteLayerVideo?

    /// The player whose picture this view shows, or nil for none. A closed player shows nothing.
    public var player: KitePlayerCore? {
        didSet {
            guard player !== oldValue else { return }
            attached?.close()
            attached = player.map { KiteSwift.shared.attachLayer(player: $0, layer: displayLayer) }
        }
    }

    public override init(frame: CGRect) {
        super.init(frame: frame)
        setUp()
    }

    public required init?(coder: NSCoder) {
        super.init(coder: coder)
        setUp()
    }

    deinit { attached?.close() }

    private func setUp() {
        displayLayer.videoGravity = .resizeAspect
        backgroundColor = .black
    }
}

/// The SwiftUI view of a player's picture.
public struct KitePlayerVideoView: UIViewRepresentable {
    private let player: KitePlayer
    private let small: Binding<Bool>?

    public typealias Coordinator = SmallWindow

    /// - Parameter pictureInPicture: true while the picture is in the small floating window. Setting it
    ///   opens or closes that window, and it follows a window that the system or the viewer opened or
    ///   closed. Nil, the default, has no such window. An iOS app also declares the background audio mode.
    public init(player: KitePlayer, pictureInPicture: Binding<Bool>? = nil) {
        self.player = player
        small = pictureInPicture
    }

    public func makeCoordinator() -> SmallWindow { SmallWindow() }

    public func makeUIView(context: Context) -> KitePlayerVideoUIView {
        let view = KitePlayerVideoUIView(frame: .zero)
        updateUIView(view, context: context)
        return view
    }

    public func updateUIView(_ view: KitePlayerVideoUIView, context: Context) {
        if view.player !== player.kotlin { view.player = player.kotlin }
        context.coordinator.follow(small, player: player.kotlin, layer: view.displayLayer)
    }

    public static func dismantleUIView(_ view: KitePlayerVideoUIView, coordinator: SmallWindow) {
        coordinator.close()
        view.player = nil
    }
}

#elseif os(macOS)
import AppKit

/// The AppKit view of a player's picture, drawn into a sample buffer layer.
public final class KitePlayerVideoNSView: NSView {
    /// The layer the picture is in, for a `KitePlayerPictureInPicture` that the app makes itself.
    public let displayLayer = AVSampleBufferDisplayLayer()

    // The end of the view reads it too, which Swift runs outside the main actor.
    private nonisolated(unsafe) var attached: KiteLayerVideo?

    /// The player whose picture this view shows, or nil for none. A closed player shows nothing.
    public var player: KitePlayerCore? {
        didSet {
            guard player !== oldValue else { return }
            attached?.close()
            attached = player.map { KiteSwift.shared.attachLayer(player: $0, layer: displayLayer) }
        }
    }

    public override init(frame: NSRect) {
        super.init(frame: frame)
        setUp()
    }

    public required init?(coder: NSCoder) {
        super.init(coder: coder)
        setUp()
    }

    deinit { attached?.close() }

    private func setUp() {
        wantsLayer = true
        displayLayer.videoGravity = .resizeAspect
        displayLayer.backgroundColor = NSColor.black.cgColor
        layer = displayLayer
    }
}

/// The SwiftUI view of a player's picture.
public struct KitePlayerVideoView: NSViewRepresentable {
    private let player: KitePlayer
    private let small: Binding<Bool>?

    public typealias Coordinator = SmallWindow

    /// - Parameter pictureInPicture: true while the picture is in the small floating window. Setting it
    ///   opens or closes that window, and it follows a window that the system or the viewer opened or
    ///   closed. Nil, the default, has no such window. An iOS app also declares the background audio mode.
    public init(player: KitePlayer, pictureInPicture: Binding<Bool>? = nil) {
        self.player = player
        small = pictureInPicture
    }

    public func makeCoordinator() -> SmallWindow { SmallWindow() }

    public func makeNSView(context: Context) -> KitePlayerVideoNSView {
        let view = KitePlayerVideoNSView(frame: .zero)
        updateNSView(view, context: context)
        return view
    }

    public func updateNSView(_ view: KitePlayerVideoNSView, context: Context) {
        if view.player !== player.kotlin { view.player = player.kotlin }
        context.coordinator.follow(small, player: player.kotlin, layer: view.displayLayer)
    }

    public static func dismantleNSView(_ view: KitePlayerVideoNSView, coordinator: SmallWindow) {
        coordinator.close()
        view.player = nil
    }
}
#endif

#if os(iOS) || os(macOS)
/// The small floating window of a ``KitePlayerVideoView``, and its link to the view's binding.
@MainActor
public final class SmallWindow {
    private var window: KitePlayerPictureInPicture?
    private weak var player: KitePlayerCore?
    private var binding: Binding<Bool>?
    private var watch: Task<Void, Never>?
    /// What the window last said, so only a change of the binding starts or stops it.
    private var shown = false

    nonisolated init() {}

    func follow(_ binding: Binding<Bool>?, player: KitePlayerCore, layer: AVSampleBufferDisplayLayer) {
        if binding == nil || self.player !== player { close() }
        guard let binding else { return }
        self.binding = binding
        self.player = player
        if window == nil {
            window = KiteSwift.shared.pictureInPicture(player: player, layer: layer)
            guard let window else { return }
            let active = kotlinStream(window.active, .bufferingNewest(1)) { ($0 as? KotlinBoolean)?.boolValue }
            watch = Task { [weak self] in
                for await value in active { self?.say(value) }
            }
        }
        guard let window, binding.wrappedValue != shown else { return }
        if binding.wrappedValue { window.start() } else { window.stop() }
    }

    private func say(_ active: Bool) {
        guard active != shown else { return }
        shown = active
        if binding?.wrappedValue != active { binding?.wrappedValue = active }
    }

    func close() {
        watch?.cancel()
        watch = nil
        window?.close()
        window = nil
        player = nil
        binding = nil
        shown = false
    }
}
#endif
