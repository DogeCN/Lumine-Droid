package com.moi.lumine.network

/** Tracks network identity, not capabilities. A late loss for an old network is ignored. */
internal class DefaultNetworkTracker<T> {
    private var current: T? = null

    @Synchronized
    fun available(network: T): Boolean {
        if (current == network) return false
        current = network
        return true
    }

    @Synchronized
    fun lost(network: T): Boolean {
        if (current != network) return false
        current = null
        return true
    }

    @Synchronized
    fun isCurrent(network: T): Boolean = current == network

    @Synchronized
    fun clear() {
        current = null
    }
}
