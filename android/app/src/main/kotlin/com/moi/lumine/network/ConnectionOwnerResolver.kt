package com.moi.lumine.network

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import mobile.ConnOwnerResolver

/**
 * Tells the Go connection audit which app opened a tunnelled flow.
 *
 * `getConnectionOwnerUid` only answers for the active VPN app, so the lookup
 * is valid for exactly as long as the tunnel is up, and from any thread of
 * this process: it is keyed by the caller's uid, not by the service. The Go
 * side calls it from its own two audit workers, never from the dial path, and
 * treats "" as "unknown". This is independent of the per-app routing resolver
 * that `LumineVpnService` installs.
 */
class ConnectionOwnerResolver(context: Context) : ConnOwnerResolver {
    private val appContext = context.applicationContext
    private val packageByUid = ConcurrentHashMap<Int, String>()

    override fun owner(
        protocol: Int,
        localAddress: String,
        localPort: Int,
        remoteAddress: String,
        remotePort: Int
    ): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ""
        return try {
            val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return ""
            val uid = manager.getConnectionOwnerUid(
                protocol,
                InetSocketAddress(InetAddress.getByName(localAddress), localPort),
                InetSocketAddress(InetAddress.getByName(remoteAddress), remotePort)
            )
            if (uid < 0) "" else ownerOfUid(uid)
        } catch (e: Exception) {
            // Not the active VPN (SecurityException), bad address, IPC failure.
            ""
        }
    }

    private fun ownerOfUid(uid: Int): String {
        packageByUid[uid]?.let { return it }
        val packages = appContext.packageManager.getPackagesForUid(uid)
        val name = ownerLabelForUid(uid, packages?.toList().orEmpty())
        // A package list that is momentarily empty (an install in flight) must
        // not stick: only real answers are cached.
        if (packages != null && packages.isNotEmpty()) packageByUid[uid] = name
        return name
    }
}

/**
 * The single name the audit shows for a uid. A uid shared by several packages
 * reports the first by name, so the answer does not flip between lookups;
 * a uid with no package (a system daemon) reports `uid:N`.
 */
internal fun ownerLabelForUid(uid: Int, packages: List<String>): String =
    packages.minOrNull() ?: "uid:$uid"
