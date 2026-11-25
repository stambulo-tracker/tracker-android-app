package com.stambulo.tracker.service

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

internal fun interface NetworkRecoverySource {
    fun subscribe(onRecovery: () -> Unit): AutoCloseable
}

internal class AndroidNetworkRecoverySource(
    private val connectivityManager: ConnectivityManager,
) : NetworkRecoverySource {
    override fun subscribe(onRecovery: () -> Unit): AutoCloseable {
        val initialNetwork = connectivityManager.activeNetwork
        val initialUsable = initialNetwork?.let { connectivityManager.getNetworkCapabilities(it).isUsable() } == true
        val state = NetworkRecoveryState(initialNetwork, initialUsable, onRecovery)
        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = state.available(network)

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    state.capabilitiesChanged(network, networkCapabilities.isUsable())
                }

                override fun onBlockedStatusChanged(
                    network: Network,
                    blocked: Boolean,
                ) {
                    state.blockedChanged(network, blocked)
                }

                override fun onLost(network: Network) = state.lost(network)
            }
        connectivityManager.registerDefaultNetworkCallback(callback)
        return AutoCloseable { connectivityManager.unregisterNetworkCallback(callback) }
    }

    private fun NetworkCapabilities?.isUsable(): Boolean =
        this != null &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
}

// Callback events are serialized by ConnectivityManager. Keep the transition logic Android-free for tests.
internal class NetworkRecoveryState<T>(
    private var network: T?,
    initiallyUsable: Boolean,
    private val onRecovery: () -> Unit,
) {
    private var capable = initiallyUsable
    private var blocked = !initiallyUsable
    private var usable = initiallyUsable

    fun available(availableNetwork: T) {
        if (network == availableNetwork) return
        network = availableNetwork
        capable = false
        blocked = true
        usable = false
    }

    fun capabilitiesChanged(
        changedNetwork: T,
        isCapable: Boolean,
    ) {
        if (network != changedNetwork) return
        capable = isCapable
        update()
    }

    fun blockedChanged(
        changedNetwork: T,
        isBlocked: Boolean,
    ) {
        if (network != changedNetwork) return
        blocked = isBlocked
        update()
    }

    fun lost(lostNetwork: T) {
        if (network != lostNetwork) return
        network = null
        capable = false
        blocked = true
        usable = false
    }

    private fun update() {
        val available = capable && !blocked
        if (available && !usable) onRecovery()
        usable = available
    }
}
