package com.ray.flowmeter.floating

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.ray.flowmeter.R
import com.ray.flowmeter.data.UserPreferencesRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Custom speed formatter strictly for the floating window.
 * Displays exact bytes (e.g. 252 B/s) without altering global notification/widget formatting.
 * Adapts to user's speed unit preference (BYTES vs BITS).
 */
fun formatFloatingSpeed(bytesPerSecond: Long, speedUnit: String = "BYTES"): String {
    val locale = Locale.getDefault()
    val bytes = bytesPerSecond.coerceAtLeast(0L)
    val isBits = speedUnit == "BITS"
    val value = if (isBits) bytes * 8.0 else bytes.toDouble()
    return when {
        value >= 1_000_000_000.0 -> {
            val unit = if (isBits) "Gbps" else "GB/s"
            String.format(locale, "%.1f %s", value / 1_000_000_000.0, unit)
        }
        value >= 1_000_000.0 -> {
            val unit = if (isBits) "Mbps" else "MB/s"
            String.format(locale, "%.1f %s", value / 1_000_000.0, unit)
        }
        value >= 1_000.0 -> {
            val unit = if (isBits) "kbps" else "KB/s"
            String.format(locale, "%.0f %s", value / 1_000.0, unit)
        }
        else -> {
            val unit = if (isBits) "bps" else "B/s"
            String.format(locale, "%d %s", value.toLong(), unit)
        }
    }
}

/**
 * Formats a byte *total* (e.g. data used since the popup opened).
 * Uses decimal units and a compact width so rows stay tidy.
 */
fun formatFloatingTotal(bytes: Long, speedUnit: String = "BYTES"): String {
    val locale = Locale.getDefault()
    val value = if (speedUnit == "BITS") bytes.coerceAtLeast(0L) * 8.0 else bytes.coerceAtLeast(0L).toDouble()
    val suffix = if (speedUnit == "BITS") "b" else "B"
    return when {
        value >= 1_000_000_000.0 -> String.format(locale, "%.2f G%s", value / 1_000_000_000.0, suffix)
        value >= 1_000_000.0 -> String.format(locale, "%.2f M%s", value / 1_000_000.0, suffix)
        value >= 1_000.0 -> String.format(locale, "%.1f k%s", value / 1_000.0, suffix)
        else -> String.format(locale, "%d %s", value.toLong(), suffix)
    }
}

class LiveAppTrafficSampler(private val context: Context) {

    private val _state = MutableStateFlow(FloatingTrafficState())
    val state: StateFlow<FloatingTrafficState> = _state.asStateFlow()

    private var sampleJob: Job? = null
    private var samplerScope: CoroutineScope? = null
    private val isSampling = AtomicBoolean(false)
    private var idleTicks = 0
    private val packageManager: PackageManager = context.packageManager
    private val networkStatsManager: NetworkStatsManager? = context.getSystemService(NetworkStatsManager::class.java)
    private val connectivityManager: ConnectivityManager? = context.getSystemService(ConnectivityManager::class.java)
    private val repository = UserPreferencesRepository(context)
    private var speedUnit: String = "BYTES"
    private val mainHandler = Handler(Looper.getMainLooper())

    // Low-threshold usage callbacks to force continuous kernel eBPF flushes while floating window is open
    private var usageCallbackWifi: NetworkStatsManager.UsageCallback? = null
    private var usageCallbackMobile: NetworkStatsManager.UsageCallback? = null

    // Cached app metadata to avoid repeated PackageManager queries
    private data class CachedAppInfo(
        val appName: String,
        val packageName: String,
        val icon: ImageBitmap?
    )
    private val appInfoCache = mutableMapOf<Int, CachedAppInfo>()

    // Snapshots for device total traffic calculation (TrafficStats)
    private var lastTotalRxBytes: Long = 0L
    private var lastTotalTxBytes: Long = 0L
    private var lastSampleTime: Long = 0L

    // Snapshots for per-UID delta calculation (NetworkStatsManager)
    private var lastSyncedUidStats = mutableMapOf<Int, Pair<Long, Long>>() // uid -> (rx, tx)

    // Active app tracking — running totals since the popup opened.
    private data class TrackedApp(
        val uid: Int,
        var rxSpeed: Long = 0L,
        var txSpeed: Long = 0L,
        var totalSpeed: Long = 0L,
        var rxShare: Double = 0.0,
        var txShare: Double = 0.0,
        // Cumulative bytes accumulated while the popup has been open. Never decreases.
        var totalRx: Long = 0L,
        var totalTx: Long = 0L
    )
    private val activeAppHistory = mutableMapOf<Int, TrackedApp>()

    fun start(scope: CoroutineScope) {
        if (sampleJob?.isActive == true) return
        samplerScope = scope

        // Collect speed unit preference from repository
        scope.launch(Dispatchers.IO) {
            repository.speedUnit.collect { unit ->
                speedUnit = unit
            }
        }

        sampleJob = scope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            lastTotalRxBytes = TrafficStats.getTotalRxBytes()
            lastTotalTxBytes = TrafficStats.getTotalTxBytes()
            lastSampleTime = now
            lastSyncedUidStats.clear()
            activeAppHistory.clear()
            idleTicks = 0

            // Keep kernel eBPF counters synced while window is open
            registerPollAssist()

            // Baseline capture
            captureUidStats(lastSyncedUidStats)

            // Fast initial sample at 250ms for snappy responsiveness
            delay(250L)
            try {
                updateSample()
            } catch (e: Exception) {
                android.util.Log.e("LiveAppTrafficSampler", "Error updating initial sample", e)
            }

            while (isActive) {
                // If device traffic is flowing but no app is resolved yet, poll quickly in 300ms
                val nextDelay = if (_state.value.totalSpeed >= 100L && activeAppHistory.isEmpty()) 300L else 1000L
                delay(nextDelay)
                try {
                    updateSample()
                } catch (e: Exception) {
                    android.util.Log.e("LiveAppTrafficSampler", "Error updating sample", e)
                }
            }
        }
    }

    fun stop() {
        sampleJob?.cancel()
        sampleJob = null
        samplerScope = null
        unregisterPollAssist()
        activeAppHistory.clear()
        lastSyncedUidStats.clear()
    }

    /**
     * Zeroes the running totals and immediately publishes an empty card, then resumes logging
     * from the current moment. Local and cheap: it does not tear down the sampling loop, so
     * there is no gap in measurement while the refresh is applied.
     */
    fun restart(scope: CoroutineScope) {
        // Clear from the same dispatcher the sampling loop uses, and only while no sample is
        // in flight, so updateSample() can never re-introduce a pre-refresh delta.
        scope.launch(Dispatchers.IO) {
            while (!isSampling.compareAndSet(false, true)) {
                yield()
            }
            try {
                activeAppHistory.clear()
                idleTicks = 0
                // Re-baseline counters so the next sample starts measuring from this point.
                lastSyncedUidStats.clear()
                captureUidStats(lastSyncedUidStats)
                lastTotalRxBytes = TrafficStats.getTotalRxBytes()
                lastTotalTxBytes = TrafficStats.getTotalTxBytes()
                lastSampleTime = System.currentTimeMillis()

                _state.value = _state.value.copy(
                    rxSpeed = 0L,
                    txSpeed = 0L,
                    totalSpeed = 0L,
                    speedUnit = speedUnit,
                    activeApps = emptyList()
                )
            } finally {
                isSampling.set(false)
            }
        }
        if (sampleJob?.isActive != true) {
            start(scope)
        }
    }

    @Suppress("DEPRECATION")
    private fun registerPollAssist() {
        val nsm = networkStatsManager ?: return
        val threshold = 16 * 1024L // 16 KB low threshold keeps eBPF alarms continuously primed

        try {
            if (usageCallbackWifi == null) {
                usageCallbackWifi = object : NetworkStatsManager.UsageCallback() {
                    override fun onThresholdReached(networkType: Int, subscriberId: String?) {
                        mainHandler.post {
                            if (sampleJob?.isActive == true) {
                                try { nsm.unregisterUsageCallback(this) } catch (_: Exception) {}
                                try {
                                    nsm.registerUsageCallback(ConnectivityManager.TYPE_WIFI, null, threshold, this, mainHandler)
                                } catch (_: Exception) {}
                            }
                        }
                    }
                }
                nsm.registerUsageCallback(ConnectivityManager.TYPE_WIFI, null, threshold, usageCallbackWifi!!, mainHandler)
            }
        } catch (e: Exception) {
            android.util.Log.w("LiveAppTrafficSampler", "Unable to register WiFi usage callback", e)
        }

        try {
            if (usageCallbackMobile == null) {
                usageCallbackMobile = object : NetworkStatsManager.UsageCallback() {
                    override fun onThresholdReached(networkType: Int, subscriberId: String?) {
                        mainHandler.post {
                            if (sampleJob?.isActive == true) {
                                try { nsm.unregisterUsageCallback(this) } catch (_: Exception) {}
                                try {
                                    nsm.registerUsageCallback(ConnectivityManager.TYPE_MOBILE, null, threshold, this, mainHandler)
                                } catch (_: Exception) {}
                            }
                        }
                    }
                }
                nsm.registerUsageCallback(ConnectivityManager.TYPE_MOBILE, null, threshold, usageCallbackMobile!!, mainHandler)
            }
        } catch (e: Exception) {
            android.util.Log.w("LiveAppTrafficSampler", "Unable to register Mobile usage callback", e)
        }
    }

    private fun unregisterPollAssist() {
        val nsm = networkStatsManager ?: return
        usageCallbackWifi?.let {
            try { nsm.unregisterUsageCallback(it) } catch (_: Exception) {}
            usageCallbackWifi = null
        }
        usageCallbackMobile?.let {
            try { nsm.unregisterUsageCallback(it) } catch (_: Exception) {}
            usageCallbackMobile = null
        }
    }

    private fun isVpnActive(): Boolean {
        return try {
            val activeNet = connectivityManager?.activeNetwork ?: return false
            val caps = connectivityManager.getNetworkCapabilities(activeNet) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Exception) {
            false
        }
    }

    private fun updateSample() {
        if (!isSampling.compareAndSet(false, true)) return
        try {
            val now = System.currentTimeMillis()
            val dtSec = max((now - lastSampleTime) / 1000.0, 0.1)

            // 1. Total device speeds via TrafficStats (instantaneous & accurate)
            val currentTotalRx = TrafficStats.getTotalRxBytes()
            val currentTotalTx = TrafficStats.getTotalTxBytes()

            val rawRxDiff = (currentTotalRx - lastTotalRxBytes).coerceAtLeast(0L)
            val rawTxDiff = (currentTotalTx - lastTotalTxBytes).coerceAtLeast(0L)

            // VPN normalization
            val isVpn = isVpnActive()
            val vpnFactor = if (isVpn) 2.0 else 1.0

            val rxSpeed = ((rawRxDiff / dtSec) / vpnFactor).toLong()
            val txSpeed = ((rawTxDiff / dtSec) / vpnFactor).toLong()
            val totalSpeed = rxSpeed + txSpeed

            lastTotalRxBytes = currentTotalRx
            lastTotalTxBytes = currentTotalTx
            lastSampleTime = now

            // If total device speed is idle (< 100 B/s), keep the accumulated totals visible.
            // The card is a running tally of usage since it was opened, so an idle moment
            // should not erase what has already been counted.
            if (totalSpeed < 100L) {
                val idleTracked = activeAppHistory.values
                    .filter { it.totalRx + it.totalTx > 0L }
                    .sortedByDescending { it.totalRx + it.totalTx }
                    .take(3)

                // Same bar scaling as the active path, so the color fill does not vanish
                // when the connection goes quiet.
                val idleReference = maxOf(idleTracked.firstOrNull()?.let { it.totalRx + it.totalTx } ?: 1L, 1L)
                val idleList = idleTracked.map { tracked -> formatTracked(tracked, idleReference) }

                _state.value = _state.value.copy(
                    rxSpeed = 0L,
                    txSpeed = 0L,
                    totalSpeed = 0L,
                    speedUnit = speedUnit,
                    activeApps = idleList
                )
                return
            }

            idleTicks = 0

        // 2. Per-UID Attribution via NetworkStatsManager
        val currentUidStats = mutableMapOf<Int, Pair<Long, Long>>()
        captureUidStats(currentUidStats)

        var totalNewRx = 0L
        var totalNewTx = 0L
        val uidRxDeltas = mutableMapOf<Int, Long>()
        val uidTxDeltas = mutableMapOf<Int, Long>()

        for ((uid, currentBytes) in currentUidStats) {
            val previousBytes = lastSyncedUidStats[uid] ?: currentBytes
            val rxDiff = (currentBytes.first - previousBytes.first).coerceAtLeast(0L)
            val txDiff = (currentBytes.second - previousBytes.second).coerceAtLeast(0L)

            if (rxDiff > 0L) {
                uidRxDeltas[uid] = rxDiff
                totalNewRx += rxDiff
            }
            if (txDiff > 0L) {
                uidTxDeltas[uid] = txDiff
                totalNewTx += txDiff
            }
        }

        val hasNewSync = totalNewRx > 0L || totalNewTx > 0L

        if (hasNewSync) {
            lastSyncedUidStats = currentUidStats

            // Ensure tiny background pings (e.g. 1 KB) do NOT hijack high device speeds (e.g. 5 MB/s)
            // A sync is representative if it captured at least 25% of device traffic, or at least 40 KB,
            // or if device throughput itself is small (< 40 KB/s).
            val isRxRepresentative = totalNewRx >= (rawRxDiff * 0.25).toLong() || totalNewRx >= 40_000L || rawRxDiff < 40_000L
            val isTxRepresentative = totalNewTx >= (rawTxDiff * 0.25).toLong() || totalNewTx >= 40_000L || rawTxDiff < 40_000L

            val allActiveUids = uidRxDeltas.keys + uidTxDeltas.keys

            for (uid in allActiveUids) {
                val rxDelta = uidRxDeltas[uid] ?: 0L
                val txDelta = uidTxDeltas[uid] ?: 0L

                val canScaleRx = isRxRepresentative && (rxDelta >= 4_000L || rawRxDiff < 40_000L)
                val canScaleTx = isTxRepresentative && (txDelta >= 4_000L || rawTxDiff < 40_000L)

                val rxShare = if (canScaleRx && totalNewRx > 0L) (rxDelta.toDouble() / totalNewRx).coerceIn(0.0, 1.0) else 0.0
                val txShare = if (canScaleTx && totalNewTx > 0L) (txDelta.toDouble() / totalNewTx).coerceIn(0.0, 1.0) else 0.0

                // Instantaneous speed for this tick (kept for the header/refresh logic).
                val appRxSpeed = if (canScaleRx) {
                    (rxSpeed * rxShare).toLong()
                } else if (rxDelta > 0L) {
                    minOf((rxDelta / dtSec).toLong(), rxSpeed)
                } else 0L

                val appTxSpeed = if (canScaleTx) {
                    (txSpeed * txShare).toLong()
                } else if (txDelta > 0L) {
                    minOf((txDelta / dtSec).toLong(), txSpeed)
                } else 0L

                val existing = activeAppHistory[uid]

                // Advance the running tally by the REAL per-app byte delta whenever we have it.
                // Only when the flush lacked a usable per-app delta do we fall back to the
                // device-speed estimate, and even then we cap it so the total never inflates.
                val tickRx = when {
                    rxDelta > 0L -> rxDelta
                    else -> (appRxSpeed * dtSec).toLong()
                }
                val tickTx = when {
                    txDelta > 0L -> txDelta
                    else -> (appTxSpeed * dtSec).toLong()
                }

                val runningRx = (existing?.totalRx ?: 0L) + tickRx
                val runningTx = (existing?.totalTx ?: 0L) + tickTx

                if (runningRx + runningTx > 0L) {
                    activeAppHistory[uid] = TrackedApp(
                        uid = uid,
                        rxSpeed = appRxSpeed,
                        txSpeed = appTxSpeed,
                        totalSpeed = appRxSpeed + appTxSpeed,
                        rxShare = rxShare,
                        txShare = txShare,
                        totalRx = runningRx,
                        totalTx = runningTx
                    )
                }
            }
        } else {
            // Between sync flushes: update instantaneous speeds only. Running totals
            // are only advanced by real byte deltas, so they never overcount.
            for (tracked in activeAppHistory.values) {
                val appRxSpeed = (rxSpeed * tracked.rxShare).toLong()
                val appTxSpeed = (txSpeed * tracked.txShare).toLong()
                tracked.rxSpeed = appRxSpeed
                tracked.txSpeed = appTxSpeed
                tracked.totalSpeed = appRxSpeed + appTxSpeed
            }
        }

        // Rank apps by cumulative usage since the popup opened (highest first).
        val sortedTracked = activeAppHistory.values
            .filter { it.totalRx + it.totalTx > 0L }
            .sortedByDescending { it.totalRx + it.totalTx }
            .take(3)

        // Bar length is relative to the biggest consumer's running total.
        val referenceBytes = maxOf(sortedTracked.firstOrNull()?.let { it.totalRx + it.totalTx } ?: 1L, 1L)

        val formattedList = sortedTracked.map { tracked ->
            val info = resolveAppInfo(tracked.uid)
            val totalRx = tracked.totalRx
            val totalTx = tracked.totalTx
            val totalBytes = totalRx + totalTx
            val rxRatio = (totalRx.toFloat() / referenceBytes).coerceIn(0f, 1f)
            val txRatio = (totalTx.toFloat() / referenceBytes).coerceIn(0f, 1f)

            ActiveAppTraffic(
                uid = tracked.uid,
                packageName = info.packageName,
                appName = info.appName,
                icon = info.icon,
                rxSpeed = tracked.rxSpeed,
                txSpeed = tracked.txSpeed,
                totalSpeed = tracked.totalSpeed,
                rxRatio = rxRatio,
                txRatio = txRatio,
                totalRx = totalRx,
                totalTx = totalTx,
                totalBytes = totalBytes
            )
        }

        _state.value = _state.value.copy(
            rxSpeed = rxSpeed,
            txSpeed = txSpeed,
            totalSpeed = totalSpeed,
            speedUnit = speedUnit,
            activeApps = formattedList
        )
    } finally {
        isSampling.set(false)
    }
}

    private fun formatTracked(tracked: TrackedApp, referenceBytes: Long): ActiveAppTraffic {
        val info = resolveAppInfo(tracked.uid)
        val totalRx = tracked.totalRx
        val totalTx = tracked.totalTx
        val totalBytes = totalRx + totalTx
        return ActiveAppTraffic(
            uid = tracked.uid,
            packageName = info.packageName,
            appName = info.appName,
            icon = info.icon,
            rxSpeed = 0L,
            txSpeed = 0L,
            totalSpeed = 0L,
            rxRatio = (totalRx.toFloat() / maxOf(referenceBytes, 1L)).coerceIn(0f, 1f),
            txRatio = (totalTx.toFloat() / maxOf(referenceBytes, 1L)).coerceIn(0f, 1f),
            totalRx = totalRx,
            totalTx = totalTx,
            totalBytes = totalBytes
        )
    }

    private fun captureUidStats(outStats: MutableMap<Int, Pair<Long, Long>>) {
        val nsm = networkStatsManager ?: return
        val endTime = System.currentTimeMillis()
        // 24-hour window ensures startTime is prior to current bucket start, preventing fractional interpolation
        val startTime = endTime - (24L * 60 * 60 * 1000)

        val transports = listOf(
            NetworkCapabilities.TRANSPORT_CELLULAR,
            NetworkCapabilities.TRANSPORT_WIFI,
            NetworkCapabilities.TRANSPORT_ETHERNET
        )

        for (transport in transports) {
            try {
                val stats = nsm.querySummary(transport, null, startTime, endTime) ?: continue
                val bucket = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(bucket)
                    val uid = bucket.uid
                    val prev = outStats.getOrDefault(uid, 0L to 0L)
                    outStats[uid] = Pair(
                        prev.first + bucket.rxBytes,
                        prev.second + bucket.txBytes
                    )
                }
                stats.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveAppInfo(uid: Int): CachedAppInfo {
        appInfoCache[uid]?.let { return it }

        val systemIcon = loadSystemIcon()
        val resolved = when (uid) {
            -3, -5 -> CachedAppInfo(context.getString(R.string.label_tethering), "tethering", null)
            -2, -4 -> CachedAppInfo(context.getString(R.string.label_removed_apps), "removed", null)
            0 -> CachedAppInfo(context.getString(R.string.label_root), "root", systemIcon)
            3 -> CachedAppInfo("Sys Daemons", "sys", systemIcon)
            Process.SYSTEM_UID -> CachedAppInfo(context.getString(R.string.label_android_system), "android", systemIcon)
            Process.SHELL_UID -> CachedAppInfo("Shell", "com.android.shell", null)
            1051, 1052 -> CachedAppInfo(context.getString(R.string.label_dns_resolver), "android.dns", systemIcon)
            1020 -> CachedAppInfo(context.getString(R.string.label_mdns_responder), "android.mdns", systemIcon)
            1013 -> CachedAppInfo(context.getString(R.string.label_media_service), "android.media", systemIcon)
            1061, 2904 -> CachedAppInfo(context.getString(R.string.label_system_update), "android.ota", systemIcon)
            1073 -> CachedAppInfo("Network Stack", "android.networkstack", systemIcon)
            else -> {
                val packages = try {
                    packageManager.getPackagesForUid(uid)
                } catch (_: Exception) {
                    null
                }

                if (!packages.isNullOrEmpty()) {
                    val pkg = if (packages.size > 1) {
                        packages.firstOrNull { packageManager.getLaunchIntentForPackage(it) != null } ?: packages[0]
                    } else {
                        packages[0]
                    }
                    try {
                        val appInfo = packageManager.getApplicationInfo(pkg, 0)
                        val name = packageManager.getApplicationLabel(appInfo).toString()
                        val icon = try {
                            packageManager.getApplicationIcon(appInfo).toBitmap(width = 48, height = 48).asImageBitmap()
                        } catch (_: Exception) {
                            null
                        }
                        CachedAppInfo(name, pkg, icon)
                    } catch (_: Exception) {
                        CachedAppInfo(pkg, pkg, null)
                    }
                } else {
                    val name = try {
                        packageManager.getNameForUid(uid)
                    } catch (_: Exception) {
                        null
                    } ?: if (uid in 0..9999) {
                        context.getString(R.string.label_system_processes) + " ($uid)"
                    } else {
                        "UID $uid"
                    }
                    val icon = if (uid in 0..9999) systemIcon else null
                    CachedAppInfo(name, "uid_$uid", icon)
                }
            }
        }

        appInfoCache[uid] = resolved
        return resolved
    }

    private var cachedSystemIcon: ImageBitmap? = null
    private fun loadSystemIcon(): ImageBitmap? {
        if (cachedSystemIcon != null) return cachedSystemIcon
        cachedSystemIcon = try {
            val appInfo = packageManager.getApplicationInfo("android", 0)
            packageManager.getApplicationIcon(appInfo).toBitmap(width = 48, height = 48).asImageBitmap()
        } catch (_: Exception) {
            null
        }
        return cachedSystemIcon
    }
}
