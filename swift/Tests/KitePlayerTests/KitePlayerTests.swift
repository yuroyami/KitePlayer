import Darwin
import Foundation
import KitePlayerKit
import XCTest
@testable import KitePlayer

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
        let snapshot = player.kotlin.state.value as? KitePlayerKit.PlayerSnapshot
        XCTAssertEqual(snapshot?.status, KitePlayerKit.PlaybackStatus.paused, "an open ends paused on the first frame")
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

    func testEveryEnumCaseNamesAKotlinType() {
        // A Kotlin object that is no player type lands in the unknown case instead of a wrong one.
        if case .unknown = PlayerEvent(NSObject()) {} else { XCTFail("an NSObject was typed as an event") }
        if case .unknown = PlayerError(NSObject()) {} else { XCTFail("an NSObject was typed as an error") }
    }
}
