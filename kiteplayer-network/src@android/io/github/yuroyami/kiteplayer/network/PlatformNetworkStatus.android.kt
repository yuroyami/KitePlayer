package io.github.yuroyami.kiteplayer.network

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.BatteryManager
import io.github.yuroyami.kiteplayer.NetworkStatus
import io.github.yuroyami.kiteplayer.internal.AndroidApplicationContext
import kotlinx.atomicfu.atomic

internal actual fun platformNetworkStatus(): NetworkStatus? {
    val context = AndroidApplicationContext.current
    if (context == null) {
        if (missingContextLogged.compareAndSet(expect = false, update = true)) android.util.Log.w("KitePlayer", NO_CONTEXT)
        return null
    }
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    return ConnectivityNetworkStatus(manager)
}

/** One log line for each process, because the player asks at every wait. */
private val missingContextLogged = atomic(false)

private const val NO_CONTEXT: String =
    "a wait for the network goes by its timer alone, because nothing gave KitePlayer the application context. Add the " +
        "provider io.github.yuroyami.kiteplayer.network.KiteNetworkContextProvider to the manifest, or call " +
        "KitePlayer.install(context)"

/**
 * Android's network status (#461): the default network, from a `ConnectivityManager` callback.
 * It needs `ACCESS_NETWORK_STATE`, which the app declares in its manifest; without it the watch throws
 * and the player's timer alone tries.
 */
internal class ConnectivityNetworkStatus(private val manager: ConnectivityManager) : NetworkStatus {
    /** The system's Data Saver counts on a metered network only, so this answer covers it (#1541). */
    override fun isMetered(): Boolean? = if (manager.activeNetwork == null) null else manager.isActiveNetworkMetered

    override fun watch(onChange: (online: Boolean) -> Unit): AutoCloseable {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onChange(true)

            override fun onLost(network: Network) = onChange(false)
        }
        onChange(manager.activeNetwork != null)
        manager.registerDefaultNetworkCallback(callback)
        return AutoCloseable { val _ = runCatching { manager.unregisterNetworkCallback(callback) } }
    }
}

/**
 * Keeps the application context from the moment the app starts (#461), as `kiteplayer-io` does
 * (#457), so the network status needs no context passed by hand. It serves no data. The app declares it
 * in its own manifest, because this library's archive carries no manifest entries. One of the two
 * providers is enough for both, and an app that wants neither calls `KitePlayer.install(context)` (#1224).
 * With none of the three, the player's timer alone tries.
 */
internal class KiteNetworkContextProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        AndroidApplicationContext.keep(context)
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/** What Android tells of the network and the charger (#1526). Without the application context it tells nothing. */
internal actual fun platformDownloadConditions(): DownloadConditions {
    val context = AndroidApplicationContext.current ?: return DownloadConditions()
    val network = context.getSystemService(ConnectivityManager::class.java)
    val battery = context.getSystemService(BatteryManager::class.java)
    return DownloadConditions(
        // Without ACCESS_NETWORK_STATE in the manifest both answer with an exception.
        online = runCatching { network?.let { it.activeNetwork != null } }.getOrNull(),
        unmetered = runCatching { network?.let { !it.isActiveNetworkMetered } }.getOrNull(),
        charging = runCatching { battery?.isCharging }.getOrNull(),
    )
}
