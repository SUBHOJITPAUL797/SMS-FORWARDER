package com.example.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log

object NetworkUtils {
    private const val TAG = "NetworkUtils"
    private const val CIRCUIT_OPEN_DURATION_MS = 15_000L

    enum class CloudCircuitState {
        CLOSED,
        OPEN
    }

    @Volatile
    private var lastCloudFailureAtMs: Long = 0L

    /**
     * Records a cloud upload timeout/failure so subsequent SMS/Call events fail over
     * to cellular SMS in 0ms without waiting for another cloud timeout.
     */
    fun markCloudFailure() {
        lastCloudFailureAtMs = System.currentTimeMillis()
        runCatching { Log.w(TAG, "Cloud fast-fail circuit OPENED for ${CIRCUIT_OPEN_DURATION_MS}ms") }
    }

    /**
     * Resets the cloud fast-fail circuit breaker once connectivity is validated or a write succeeds.
     */
    fun markCloudSuccess() {
        if (lastCloudFailureAtMs != 0L) {
            lastCloudFailureAtMs = 0L
            runCatching { Log.i(TAG, "Cloud fast-fail circuit CLOSED (internet healthy)") }
        }
    }

    fun getCircuitState(nowMs: Long = System.currentTimeMillis()): CloudCircuitState {
        val lastFail = lastCloudFailureAtMs
        return if (lastFail != 0L && (nowMs - lastFail) < CIRCUIT_OPEN_DURATION_MS) {
            CloudCircuitState.OPEN
        } else {
            CloudCircuitState.CLOSED
        }
    }

    fun isCloudCircuitOpen(): Boolean = getCircuitState() == CloudCircuitState.OPEN

    /**
     * Strictly checks if the device has an active, Android-validated internet connection
     * (rejects offline, airplane mode, captive portals, dead Wi-Fi routers, and exhausted data SIMs).
     */
    fun isOnline(context: Context): Boolean {
        return try {
            val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNetwork = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork) ?: return false

            val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val isCaptivePortal = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            val hasTransport = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

            val result = hasTransport && hasInternet && isValidated && !isCaptivePortal
            Log.d(
                TAG,
                "isOnline check: transport=$hasTransport, hasInternet=$hasInternet, " +
                    "isValidated=$isValidated, captive=$isCaptivePortal => online=$result"
            )
            result
        } catch (e: Exception) {
            Log.e(TAG, "Failed to check network connectivity", e)
            false
        }
    }

    /**
     * Returns true only when Android confirms validated internet AND the fast-fail circuit
     * breaker has not recently observed a cloud stall/timeout.
     */
    fun shouldAttemptCloudImmediate(context: Context): Boolean {
        if (!isOnline(context)) return false
        if (isCloudCircuitOpen()) {
            Log.i(TAG, "Cloud circuit breaker OPEN — bypassing cloud wait for instant cellular SMS failover")
            return false
        }
        return true
    }
}
