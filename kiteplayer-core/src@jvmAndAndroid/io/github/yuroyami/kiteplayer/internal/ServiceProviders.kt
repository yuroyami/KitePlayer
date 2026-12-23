package io.github.yuroyami.kiteplayer.internal

import java.util.ServiceConfigurationError

/**
 * What [providers] finds, with a provider that cannot load told to [say] and left out. Collected
 * with one toList, its ServiceConfigurationError ended the whole collection, so one broken module
 * turned the working ones off too (#869, #1326).
 *
 * It takes the iterator and not the class, because R8 looks for a call of ServiceLoader.load with
 * the class written out, which each caller therefore keeps.
 */
internal fun <T : Any> loadableProviders(providers: Iterator<T>, say: (Throwable) -> Unit): List<T> {
    val found = ArrayList<T>()
    // A broken services file can fail every step from then on, so a run of failures ends the walk
    // with what was found.
    var failuresInARow = 0
    while (failuresInARow < MAX_PROVIDER_FAILURES_IN_A_ROW) {
        try {
            if (!providers.hasNext()) break
            found += providers.next()
            failuresInARow = 0
        } catch (failure: ServiceConfigurationError) {
            failuresInARow++
            say(failure)
        } catch (failure: LinkageError) {
            // A module of another version can miss a class it was compiled against.
            failuresInARow++
            say(failure)
        }
    }
    return found
}

private const val MAX_PROVIDER_FAILURES_IN_A_ROW = 16
