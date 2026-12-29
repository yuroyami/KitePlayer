import Foundation
import KitePlayerKit

/// Why a call to the player failed.
public enum KitePlayerFailure: LocalizedError, CustomStringConvertible {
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

    /// The same text, which is what `localizedDescription` gives.
    public var errorDescription: String? { description }
}

/// The Swift error for a Kotlin throwable. A Kotlin cancellation becomes Swift's `CancellationError`.
func swiftError(_ throwable: KotlinThrowable) -> Error {
    if throwable is KotlinCancellationException { return CancellationError() }
    if let playback = throwable as? PlaybackException {
        return KitePlayerFailure.playback(PlayerError(playback.error), message: playback.message ?? "\(playback.error)")
    }
    return KitePlayerFailure.refused(throwable.message ?? "\(throwable)")
}

/// Runs a Kotlin call that returns at once, and gives its exception as the error that every other call
/// throws. Kotlin's own form is an `NSError` with the exception inside.
@discardableResult
func kotlinThrows<T>(_ call: () throws -> T) throws -> T {
    do {
        return try call()
    } catch let error as NSError {
        guard let throwable = error.userInfo["KotlinException"] as? KotlinThrowable else { throw error }
        throw swiftError(throwable)
    }
}

/// Holds the Kotlin task of a call or a watch, so a Swift cancellation that comes first or later reaches
/// it. A Kotlin task can be cancelled from any thread.
final class TaskBox: @unchecked Sendable {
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
///
/// It stays on the main actor, as every caller does, so `start` and the Kotlin objects in it cross to no
/// other actor. Kotlin completes the call on a thread of its own, so the completion is `@Sendable`: without
/// the word Swift 6 can take it for one of the main actor and stop the app there.
@MainActor
func kotlinCall(_ start: @escaping (@escaping (KotlinThrowable?) -> Void) -> KiteTask) async throws {
    let box = TaskBox()
    try await withTaskCancellationHandler {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            box.set(start { @Sendable failure in
                if let failure { continuation.resume(throwing: swiftError(failure)) } else { continuation.resume() }
            })
        }
    } onCancel: {
        box.cancel()
    }
}

/// [kotlinCall] for a call with a result.
@MainActor
func kotlinCall<T>(_ start: @escaping (@escaping (T?, KotlinThrowable?) -> Void) -> KiteTask) async throws -> T {
    guard let value = try await kotlinCallOrNil(start) else {
        throw KitePlayerFailure.refused("the call returned nothing")
    }
    return value
}

/// [kotlinCall] for a call whose result can be nothing.
@MainActor
func kotlinCallOrNil<T>(_ start: @escaping (@escaping (T?, KotlinThrowable?) -> Void) -> KiteTask) async throws -> T? {
    let box = TaskBox()
    let result: Handed<T?> = try await withTaskCancellationHandler {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Handed<T?>, Error>) in
            box.set(start { @Sendable value, failure in
                if let failure { continuation.resume(throwing: swiftError(failure)) } else { continuation.resume(returning: Handed(value)) }
            })
        }
    } onCancel: {
        box.cancel()
    }
    return result.value
}

/// Carries a Kotlin value to the task that waits for it. The Kotlin side changes nothing of it afterwards.
struct Handed<T>: @unchecked Sendable {
    let value: T
    init(_ value: T) { self.value = value }
}

/// Each value of a Kotlin flow as a Swift `AsyncStream`, through `transform`, which drops a value by
/// returning nil. `buffering` says what a slow loop gets. Ending the loop stops the watch.
func kotlinStream<T>(
    _ flow: Kotlinx_coroutines_coreFlow,
    _ buffering: AsyncStream<T>.Continuation.BufferingPolicy,
    _ transform: @escaping @Sendable (Any?) -> T?
) -> AsyncStream<T> {
    AsyncStream(bufferingPolicy: buffering) { continuation in
        let box = TaskBox()
        box.set(KiteSwift.shared.watch(flow: flow) { value in
            if let mapped = transform(value) { continuation.yield(Handed(mapped).value) }
        })
        continuation.onTermination = { _ in box.cancel() }
    }
}
