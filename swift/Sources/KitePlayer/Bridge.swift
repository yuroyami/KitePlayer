import Foundation
import KitePlayerKit

/// Why a call to the player failed.
public enum KitePlayerFailure: Error, CustomStringConvertible {
    /// Playback stopped for a reason the player names.
    case playback(PlayerError, message: String)
    /// The call was not legal now, or an argument was out of range.
    case refused(String)

    public var description: String {
        switch self {
        case let .playback(_, message): return message
        case let .refused(message): return message
        }
    }
}

/// The Swift error for a Kotlin throwable. A Kotlin cancellation becomes Swift's `CancellationError`.
func swiftError(_ throwable: KotlinThrowable) -> Error {
    if throwable is KotlinCancellationException { return CancellationError() }
    if let playback = throwable as? PlaybackException {
        return KitePlayerFailure.playback(PlayerError(playback.error), message: playback.message ?? "\(playback.error)")
    }
    return KitePlayerFailure.refused(throwable.message ?? "\(throwable)")
}

/// Holds the Kotlin task of a call, so a Swift cancellation that comes first or later reaches it.
private final class TaskBox: @unchecked Sendable {
    private let lock = NSLock()
    private var task: KiteTask?
    private var cancelled = false

    func set(_ task: KiteTask) {
        lock.lock()
        self.task = task
        let cancelNow = cancelled
        lock.unlock()
        if cancelNow { task.cancel() }
    }

    func cancel() {
        lock.lock()
        cancelled = true
        let current = task
        lock.unlock()
        current?.cancel()
    }
}

/// Runs a Kotlin call that takes a completion, as a Swift `async throws` call. Cancelling the Swift
/// task cancels the Kotlin coroutine, and the call then throws `CancellationError`.
func kotlinCall(_ start: @escaping (@escaping (KotlinThrowable?) -> Void) -> KiteTask) async throws {
    let box = TaskBox()
    try await withTaskCancellationHandler {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            box.set(start { failure in
                if let failure { continuation.resume(throwing: swiftError(failure)) } else { continuation.resume() }
            })
        }
    } onCancel: {
        box.cancel()
    }
}

/// [kotlinCall] for a call with a result.
func kotlinCall<T>(_ start: @escaping (@escaping (T?, KotlinThrowable?) -> Void) -> KiteTask) async throws -> T {
    let box = TaskBox()
    return try await withTaskCancellationHandler {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<T, Error>) in
            box.set(start { value, failure in
                if let failure {
                    continuation.resume(throwing: swiftError(failure))
                } else if let value {
                    continuation.resume(returning: value)
                } else {
                    continuation.resume(throwing: KitePlayerFailure.refused("the call returned nothing"))
                }
            })
        }
    } onCancel: {
        box.cancel()
    }
}

/// Each value of a Kotlin flow as a Swift `AsyncStream`, through `transform`, which drops a value by
/// returning nil. Ending the loop stops the watch.
func kotlinStream<T>(_ flow: Kotlinx_coroutines_coreFlow, _ transform: @escaping (Any?) -> T?) -> AsyncStream<T> {
    AsyncStream { continuation in
        let task = KiteSwift.shared.watch(flow: flow) { value in
            if let mapped = transform(value) { continuation.yield(mapped) }
        }
        continuation.onTermination = { _ in task.cancel() }
    }
}

extension TimeInterval {
    /// A Kotlin `Duration`, which Swift sees as its raw `Int64` value.
    init(kotlinDuration: Int64) {
        self = KiteSwift.shared.seconds(duration: kotlinDuration)
    }
}
