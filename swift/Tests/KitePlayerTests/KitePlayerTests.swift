import Darwin
import Foundation
import XCTest
@testable import KitePlayer
#if os(macOS)
import AppKit
#endif

/// The Swift layer against the real player (#393). The clips come from scripts/testmedia.sh.
final class KitePlayerTests: XCTestCase {

    private var testmedia: URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("testmedia")
    }

    private func clip(_ name: String) throws -> URL {
        let url = testmedia.appendingPathComponent(name)
        try XCTSkipUnless(FileManager.default.fileExists(atPath: url.path), "run scripts/testmedia.sh for \(name)")
        return url
    }

    @MainActor
    func testOpenSeekAndPlayReachTheKotlinPlayer() async throws {
        let player = KitePlayer()
        try await player.open(try clip("baseline.mkv"))
        let snapshot = player.kotlin.state.value as? PlayerSnapshot
        XCTAssertEqual(snapshot?.status, PlaybackStatus.paused, "an open ends paused on the first frame")
        try await player.seek(to: 1.0)
        let position = TimeInterval(kotlinDuration: player.kotlin.position())
        XCTAssertEqual(position, 1.0, accuracy: 0.1, "the seek landed where it was asked")
        try player.play()
        try await player.close()
    }

    @MainActor
    func testAMissingFileThrowsATypedError() async throws {
        let player = KitePlayer()
        do {
            try await player.open(URL(fileURLWithPath: "/nonexistent/kiteplayer-missing.mkv"))
            XCTFail("a missing file opened")
        } catch let KitePlayerFailure.playback(error, message) {
            if case .unknown = error { XCTFail("an untyped error: \(message)") }
        }
        try await player.close()
    }

    /// A server that takes the connection and never answers, so an open waits until it is cancelled.
    private func silentServer() throws -> (Int32, UInt16) {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        var address = sockaddr_in()
        address.sin_family = sa_family_t(AF_INET)
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        address.sin_port = 0
        let bound = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
        XCTAssertEqual(bound, 0)
        XCTAssertEqual(Darwin.listen(fd, 4), 0)
        var length = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.getsockname(fd, $0, &length) }
        }
        return (fd, UInt16(bigEndian: address.sin_port))
    }

    @MainActor
    func testCancellingAnOpenCancelsTheKotlinCallAndLeavesThePlayerIdle() async throws {
        let (server, port) = try silentServer()
        defer { Darwin.close(server) }
        let player = KitePlayer()
        let open = Task { @MainActor in try await player.open(URL(string: "http://127.0.0.1:\(port)/stalls.mkv")!) }
        try await Task.sleep(nanoseconds: 500_000_000)
        open.cancel()
        do {
            try await open.value
            XCTFail("the open finished although it was cancelled")
        } catch is CancellationError {
            // The Kotlin call was cancelled, not finished.
        }
        var status = player.status
        for _ in 0..<50 where status != .idle {
            try await Task.sleep(nanoseconds: 100_000_000)
            status = player.status
        }
        XCTAssertEqual(status, .idle, "a cancelled open leaves the player idle")
        try await player.close()
    }

    /// A track id that crossed as a plain number selected nothing, and the call threw (#1085).
    @MainActor
    func testEveryTrackOfTheSnapshotCanBeSelected() async throws {
        let player = KitePlayer()
        try await player.open(try clip("multitrack.mkv"))
        let tracks = try XCTUnwrap(player.kotlin.state.value as? PlayerSnapshot).tracks
        XCTAssertGreaterThan(tracks.audio.count, 1)
        for track in tracks.audio + tracks.subtitles {
            try await player.selectTrack(track)
            let now = KitePlayerState(try XCTUnwrap(player.kotlin.state.value as? PlayerSnapshot))
            let chosen = track.kind == .audio ? now.selectedAudio : now.selectedSubtitle
            XCTAssertEqual(chosen?.id, track.id)
        }
        try await player.deselectTrack(.subtitle)
        XCTAssertNil(KitePlayerState(try XCTUnwrap(player.kotlin.state.value as? PlayerSnapshot)).selectedSubtitle)
        try await player.close()
    }

    @MainActor
    func testTheLoopReadsBackInSeconds() async throws {
        let player = KitePlayer()
        try await player.open(try clip("baseline.mkv"))
        try player.setLoop(from: 0.5, to: 1.25)
        for await state in player.states where state.loopStart != nil {
            XCTAssertEqual(state.loopStart, 0.5)
            XCTAssertEqual(state.loopEnd, 1.25)
            break
        }
        try await player.close()
    }

    /// The times of the sequences were raw numbers, twice as large as nanoseconds (#1106).
    @MainActor
    func testEverySequenceGivesSeconds() async throws {
        let player = KitePlayer()
        try await player.open(try clip("baseline.mkv"))
        try await player.seek(to: 1)
        for await value in player.progress {
            XCTAssertEqual(value.position, 1, accuracy: 0.1)
            XCTAssertLessThan(value.bufferedAhead, 60)
            break
        }
        for await state in player.states {
            XCTAssertEqual(state.status, .paused)
            XCTAssertEqual(try XCTUnwrap(state.duration), TimeInterval(state.snapshot.durationMillis!.int64Value) / 1000, accuracy: 0.002)
            break
        }
        try await player.close()
    }

    /// A slow loop read older and older positions (#1120).
    @MainActor
    func testASlowLoopReadsTheNewestPosition() async throws {
        let player = KitePlayer()
        try await player.open(try clip("baseline.mkv"))
        try player.setSpeed(0.25)
        try player.play()
        var count = 0
        for await value in player.progress {
            count += 1
            let now = TimeInterval(kotlinDuration: player.kotlin.position())
            XCTAssertEqual(value.position, now, accuracy: 0.3, "value \(count)")
            if count == 4 { break }
            try await Task.sleep(nanoseconds: 1_000_000_000)
        }
        try await player.close()
    }

    /// The Kotlin player went on playing after the screen that owned it was gone (#1095).
    @MainActor
    func testAFreedPlayerStops() async throws {
        var player: KitePlayer? = KitePlayer()
        try await player!.open(try clip("baseline.mkv"))
        try player!.play()
        let kotlin = player!.kotlin
        player = nil
        for _ in 0..<50 where (kotlin.state.value as? PlayerSnapshot)?.status != .idle {
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        XCTAssertEqual((kotlin.state.value as? PlayerSnapshot)?.status, .idle)
    }

    @MainActor
    func testAClosedPlayerSaysSo() async throws {
        let player = KitePlayer()
        try await player.open(try clip("baseline.mkv"))
        try player.play()
        try await player.close()
        XCTAssertEqual(player.status, .idle)
    }

    /// These four threw an `NSError`, so no handler for the package's own error ran (#1204).
    @MainActor
    func testEveryCallFailsWithTheErrorOfThePackage() async throws {
        let player = KitePlayer()
        XCTAssertThrowsError(try player.setSpeed(9)) { error in
            guard case let KitePlayerFailure.refused(message) = error else { return XCTFail("\(error)") }
            XCTAssertEqual(error.localizedDescription, message)
        }
        XCTAssertThrowsError(try player.setVolume(-1)) { XCTAssertTrue($0 is KitePlayerFailure) }
        try await player.close()
        XCTAssertThrowsError(try player.play()) { XCTAssertTrue($0 is KitePlayerFailure) }
        XCTAssertThrowsError(try player.pause()) { XCTAssertTrue($0 is KitePlayerFailure) }
    }

    @MainActor
    func testTheThreeSeekModesLandWhereTheySay() async throws {
        let player = KitePlayer()
        try await player.open(try clip("baseline.mkv"))
        for mode in [KitePlayerSeekMode.precise, .keyframeThenRefine] {
            try await player.seek(to: 1.3, mode: mode)
            XCTAssertEqual(TimeInterval(kotlinDuration: player.kotlin.position()), 1.3, accuracy: 0.1)
        }
        try await player.seek(to: 1.3, mode: .keyframe)
        XCTAssertLessThanOrEqual(TimeInterval(kotlinDuration: player.kotlin.position()), 1.4)
        try await player.close()
    }

    @MainActor
    func testAControlsModelFollowsThePlayer() async throws {
        let player = KitePlayer()
        try await player.open(try clip("baseline.mkv"))
        let model = player.makeControlsModel()
        XCTAssertNotNil(model.state.value)
        try await player.close()
    }

    #if os(macOS)
    /// A screen closes its player and then goes away. That ended the app (#1393).
    @MainActor
    func testAViewMayGoAfterItsPlayerClosed() async throws {
        let player = KitePlayer()
        let view = KitePlayerVideoNSView(frame: .zero)
        view.player = player.kotlin
        try await player.close()
        view.player = nil
        KitePlayerVideoNSView(frame: .zero).player = player.kotlin
    }

    /// Each view that went away left a thread behind (#1394).
    @MainActor
    func testViewsThatGoAwayLeaveNoThread() async throws {
        let player = KitePlayer()
        try await player.open(try clip("baseline.mkv"))
        func show() {
            let view = KitePlayerVideoNSView(frame: NSRect(x: 0, y: 0, width: 320, height: 180))
            view.player = player.kotlin
            view.player = nil
        }
        show()
        try await Task.sleep(nanoseconds: 500_000_000)
        let before = threadCount()
        for _ in 0..<30 { show() }
        for _ in 0..<50 where threadCount() > before + 5 { try await Task.sleep(nanoseconds: 100_000_000) }
        XCTAssertLessThanOrEqual(threadCount(), before + 5, "30 views were made and removed")
        try await player.close()
    }

    private func threadCount() -> Int {
        var threads: thread_act_array_t?
        var count: mach_msg_type_number_t = 0
        guard task_threads(mach_task_self_, &threads, &count) == KERN_SUCCESS, let threads else { return 0 }
        for index in 0..<Int(count) { mach_port_deallocate(mach_task_self_, threads[index]) }
        vm_deallocate(mach_task_self_, vm_address_t(UInt(bitPattern: threads)), vm_size_t(Int(count) * MemoryLayout<thread_t>.stride))
        return Int(count)
    }

    /// A storyboard that named the view ended the app (#1204).
    @MainActor
    func testTheViewComesOutOfAnArchive() throws {
        let data = try NSKeyedArchiver.archivedData(withRootObject: NSView(), requiringSecureCoding: false)
        let unarchiver = try NSKeyedUnarchiver(forReadingFrom: data)
        unarchiver.requiresSecureCoding = false
        XCTAssertNotNil(KitePlayerVideoNSView(coder: unarchiver))
    }
    #endif

    func testEveryEnumCaseNamesAKotlinType() {
        // A Kotlin object that is no player type lands in the unknown case instead of a wrong one.
        if case .unknown = KitePlayerEvent(NSObject()) {} else { XCTFail("an NSObject was typed as an event") }
        if case .unknown = PlayerError(NSObject()) {} else { XCTFail("an NSObject was typed as an error") }
    }
}
