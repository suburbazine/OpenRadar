package com.openradar.core.data.sabre

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.openradar.core.engine.model.GeoPoint
import com.openradar.core.engine.threat.CrowdsourcedAlertRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

data class SabrePluginInfo(
    val packageName: String,
    val displayName: String,
    val version: String = "",
    val id: String = packageName,
    val supportedSources: List<SabreSourceDto> = emptyList(),
    val requestAction: String = "$packageName.REQUEST",
    val reportAction: String? = "$packageName.REPORT",
    val confirmAction: String? = "$packageName.CONFIRM",
    val discardAction: String? = "$packageName.DISCARD",
    val shutdownAction: String? = "$packageName.SHUTDOWN",
    val alternativeStartupActivity: String? = "$packageName.AltStartupActivity",
    val handshakeComplete: Boolean = false,
)

data class SabreOutboundLogEntry(
    val epochMs: Long,
    val actionLabel: String,
    val detail: String,
    val dryRun: Boolean,
)

data class SabrePluginState(
    val installedPackages: List<String> = emptyList(),
    val activePlugin: SabrePluginInfo? = null,
    val liveAlertCount: Int = 0,
    val lastFetchEpochMs: Long = 0L,
    val lastError: String? = null,
    val totalReportsSent: Int = 0,
    val totalVotesSent: Int = 0,
    val recentOutboundLog: List<SabreOutboundLogEntry> = emptyList(),
) {
    val isInstalled: Boolean get() = installedPackages.isNotEmpty()
    val isConnected: Boolean get() = activePlugin?.handshakeComplete == true
}

/**
 * Full two-way Android IPC client for the SABRE v1.2 protocol (`app.sabre.wzsabre` / wzSabre
 * and compatible `app.sabre.*` plugins).
 *
 * - Discovers installed `app.sabre.*` plugins cleanly on Android 11–16 via `<queries>`.
 * - Performs explicit broadcast handshake to `<package>.MainBroadcastReceiver` (`HANDSHAKE`).
 * - Requests & reassembles multi-batch live Waze/crowdsourced alert feeds (`REQUEST`).
 * - Submits outbound reports (`REPORT`), thumbs-up confirmations (`CONFIRM`), and "not there"
 *   discards (`DISCARD`), plus clean `SHUTDOWN` and optional v1.1 `AltStartupActivity` wakeup.
 */
class SabrePluginClient(
    context: Context,
    private val onAlertsUpdated: (List<CrowdsourcedAlertRecord>) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val batchAssembler = SabreBatchAssembler()

    private val _state = MutableStateFlow(SabrePluginState())
    val state: StateFlow<SabrePluginState> = _state.asStateFlow()

    @Volatile
    private var latestAlerts: List<CrowdsourcedAlertRecord> = emptyList()

    @Volatile
    private var receiverRegistered = false

    @Volatile
    private var lastHandshakeAttemptMs = 0L

    private val responseReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val payload = intent.getStringExtra(SabreProtocol.EXTRA_DATA) ?: return
            when (action) {
                SabreProtocol.ACTION_HOST_DISCOVERY_RESPONSE -> handleDiscoveryResponse(payload)
                SabreProtocol.ACTION_HOST_FETCH_RESPONSE -> handleFetchResponse(payload)
            }
        }
    }

    @Synchronized
    fun start(preferredPackage: String = "") {
        registerReceiverIfNeeded()
        discoverAndHandshake(preferredPackage)
    }

    @Synchronized
    fun stop(sendShutdownBroadcast: Boolean = true) {
        if (sendShutdownBroadcast) {
            sendShutdown()
        }
        unregisterReceiverIfNeeded()
        batchAssembler.clear()
    }

    fun currentAlerts(): List<CrowdsourcedAlertRecord> = latestAlerts

    fun discoverInstalledPlugins(): List<String> {
        val pm = appContext.packageManager
        val found = LinkedHashSet<String>()

        // 1. Direct probe for official wzSabre & known plugins (works via <queries><package>)
        for (known in KNOWN_SABRE_PACKAGES) {
            val installed = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(known, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(known, 0)
                }
            }.isSuccess
            if (installed) found.add(known)
        }

        // 2. Discover any other installed `app.sabre.*` plugin via launcher activities (<queries><intent>)
        runCatching {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(mainIntent, 0)
            }
            for (ri in activities) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg.startsWith(SabreProtocol.PACKAGE_PREFIX)) {
                    found.add(pkg)
                }
            }
        }

        val sorted = found.sortedWith(
            compareByDescending<String> { it == SabreProtocol.WZSABRE_PACKAGE }.thenBy { it },
        )
        _state.update { it.copy(installedPackages = sorted) }
        return sorted
    }

    fun discoverAndHandshake(preferredPackage: String = ""): Boolean {
        registerReceiverIfNeeded()
        val installed = discoverInstalledPlugins()
        if (installed.isEmpty()) {
            _state.update {
                it.copy(
                    activePlugin = null,
                    lastError = "No SABRE plugin installed (install WzSabre from wzsabre.rocks)",
                )
            }
            return false
        }

        val targetPkg = preferredPackage.trim()
            .takeIf { it.isNotEmpty() && it in installed }
            ?: installed.first()

        // Seed provisional plugin info using official wzSabre conventions so even before the
        // async handshake reply arrives, UI & actions know which package is targeted.
        val existing = _state.value.activePlugin
        if (existing == null || existing.packageName != targetPkg) {
            val label = if (targetPkg == SabreProtocol.WZSABRE_PACKAGE) "WzSabre" else targetPkg.removePrefix(SabreProtocol.PACKAGE_PREFIX)
            _state.update {
                it.copy(
                    activePlugin = SabrePluginInfo(
                        packageName = targetPkg,
                        displayName = label,
                        handshakeComplete = false,
                    ),
                    lastError = null,
                )
            }
        }

        lastHandshakeAttemptMs = System.currentTimeMillis()
        val payload = SabreProtocol.encodeDiscoveryRequest(SabreProtocol.ACTION_HOST_DISCOVERY_RESPONSE)
        return sendExplicitBroadcast(
            packageName = targetPkg,
            action = SabreProtocol.handshakeActionFor(targetPkg),
            jsonPayload = payload,
        )
    }

    /**
     * Sends a SABRE v1.2 `REQUEST` broadcast to the active plugin to fetch alerts around [pos].
     * Automatically re-attempts discovery/handshake if the plugin hasn't completed handshake yet.
     */
    fun requestAlerts(
        pos: GeoPoint,
        radiusMeters: Double,
        preferredPackage: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!pos.isValid()) return false
        registerReceiverIfNeeded()

        val st = _state.value
        var plugin = st.activePlugin
        if (plugin == null) {
            if (!discoverAndHandshake(preferredPackage)) return false
            plugin = _state.value.activePlugin ?: return false
        } else if (
            (!plugin.handshakeComplete && (nowMs - lastHandshakeAttemptMs) >= 30_000L) ||
            (st.lastFetchEpochMs > 0L && (nowMs - st.lastFetchEpochMs) >= 90_000L && (nowMs - lastHandshakeAttemptMs) >= 45_000L)
        ) {
            Log.i(TAG, "Re-sending SABRE handshake (complete=${plugin.handshakeComplete}, staleSec=${(nowMs - st.lastFetchEpochMs) / 1000L})")
            discoverAndHandshake(preferredPackage)
        }

        val reqAction = plugin.requestAction.ifBlank { "${plugin.packageName}.REQUEST" }
        val requestId = UUID.randomUUID().toString().take(12)
        val payload = SabreProtocol.encodeFetchRequest(
            requestId = requestId,
            pos = pos,
            radiusMeters = radiusMeters,
            responseAction = SabreProtocol.ACTION_HOST_FETCH_RESPONSE,
        )
        return sendExplicitBroadcast(plugin.packageName, reqAction, payload)
    }

    /**
     * Submits a new crowdsourced alert (e.g. `POLICE_VISIBLE`, `POLICE_HIDING`, accident, hazard)
     * through the connected SABRE plugin.
     *
     * Note: When [test] is true (Dry-Run Test Mode), we log locally without firing `REPORT`
     * because official wzSabre v2.3's `processReport` submits live regardless of `test`.
     */
    fun submitReport(
        pos: GeoPoint,
        headingDeg: Double,
        altitudeMeters: Double,
        type: SabreReportType,
        isOpposite: Boolean = false,
        timeDeltaSeconds: Int = 0,
        test: Boolean = false,
        reason: String = "Manual",
    ): Boolean {
        if (!pos.isValid()) return false
        val plugin = ensurePluginForOutbound() ?: return false
        val reportAction = plugin.reportAction?.takeIf { it.isNotBlank() } ?: "${plugin.packageName}.REPORT"

        val sent = if (test) {
            true
        } else {
            val payload = SabreProtocol.encodeReportRequest(
                pos = pos,
                headingDeg = headingDeg,
                altitudeMeters = altitudeMeters,
                reportType = type,
                isOpposite = isOpposite,
                timeDeltaSeconds = timeDeltaSeconds,
                test = false,
            )
            sendExplicitBroadcast(plugin.packageName, reportAction, payload)
        }

        if (sent) {
            val oppSuffix = if (isOpposite) " (Opp)" else ""
            appendOutboundLog(
                actionLabel = "REPORT",
                detail = "${type.shortLabel}$oppSuffix · $reason",
                dryRun = test,
                incrementReport = true,
            )
        }
        return sent
    }

    /**
     * Sends a SABRE `CONFIRM` ("Still There" / Thumbs Up) vote for an alert received from wzSabre.
     */
    fun confirmAlert(
        pos: GeoPoint,
        sabreAlertId: String,
        test: Boolean = false,
        reason: String = "Manual",
    ): Boolean {
        if (!pos.isValid() || sabreAlertId.isBlank()) return false
        val plugin = ensurePluginForOutbound() ?: return false
        val confirmAction = plugin.confirmAction?.takeIf { it.isNotBlank() } ?: "${plugin.packageName}.CONFIRM"

        val payload = SabreProtocol.encodeConfirmRequest(pos = pos, alertId = sabreAlertId, test = test)
        val sent = sendExplicitBroadcast(plugin.packageName, confirmAction, payload)
        if (sent) {
            appendOutboundLog(
                actionLabel = "CONFIRM",
                detail = "Still there · $reason",
                dryRun = test,
                incrementVote = true,
            )
        }
        return sent
    }

    /**
     * Sends a SABRE `DISCARD` ("Not There" / Thumbs Down) vote for an alert received from wzSabre.
     */
    fun discardAlert(
        pos: GeoPoint,
        sabreAlertId: String,
        test: Boolean = false,
    ): Boolean {
        if (!pos.isValid() || sabreAlertId.isBlank()) return false
        val plugin = ensurePluginForOutbound() ?: return false
        val discardAction = plugin.discardAction?.takeIf { it.isNotBlank() } ?: "${plugin.packageName}.DISCARD"

        val payload = SabreProtocol.encodeDiscardRequest(pos = pos, alertId = sabreAlertId, test = test)
        val sent = sendExplicitBroadcast(plugin.packageName, discardAction, payload)
        if (sent) {
            // Immediately remove discarded alert from local cache so the HUD clears instantly
            latestAlerts = latestAlerts.filterNot { it.sabreAlertId == sabreAlertId }
            onAlertsUpdated(latestAlerts)
            _state.update { it.copy(liveAlertCount = latestAlerts.size) }
            appendOutboundLog(
                actionLabel = "DISCARD",
                detail = "Not there · Manual",
                dryRun = test,
                incrementVote = true,
            )
        }
        return sent
    }

    /**
     * Notifies the SABRE plugin that OpenRadar is stopping so wzSabre can cleanly stop its
     * foreground worker service and clear its ongoing notification.
     */
    fun sendShutdown() {
        val plugin = _state.value.activePlugin ?: return
        val shutdownAction = plugin.shutdownAction?.takeIf { it.isNotBlank() } ?: return
        sendExplicitBroadcast(plugin.packageName, shutdownAction, jsonPayload = null)
    }

    /**
     * SABRE v1.1 Alternative Startup escape hatch for devices whose firmware blocks background
     * foreground-service launches from BroadcastReceivers.
     */
    fun launchAlternativeStartup(callbackComponent: ComponentName? = null): Boolean {
        val plugin = ensurePluginForOutbound() ?: return false
        val activityName = plugin.alternativeStartupActivity?.takeIf { it.isNotBlank() }
            ?: "${plugin.packageName}.AltStartupActivity"
        val resolvedClass = if (activityName.startsWith(".")) {
            "${plugin.packageName}$activityName"
        } else if (!activityName.contains(".")) {
            "${plugin.packageName}.$activityName"
        } else {
            activityName
        }

        return runCatching {
            val intent = Intent().apply {
                component = ComponentName(plugin.packageName, resolvedClass)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (callbackComponent != null) {
                    putExtra(SabreProtocol.EXTRA_CALLBACK_APP, callbackComponent.packageName)
                    putExtra(SabreProtocol.EXTRA_CALLBACK_COMPONENT, callbackComponent.className)
                }
            }
            appContext.startActivity(intent)
            true
        }.getOrElse { err ->
            _state.update { it.copy(lastError = "Alt startup failed: ${err.message ?: err.javaClass.simpleName}") }
            false
        }
    }

    private fun ensurePluginForOutbound(): SabrePluginInfo? {
        val current = _state.value.activePlugin
        if (current != null) return current
        discoverAndHandshake()
        return _state.value.activePlugin
    }

    private fun handleDiscoveryResponse(rawJson: String) {
        val res = SabreProtocol.parseDiscoveryResponseResult(rawJson)
        val dto = res.getOrNull()
        if (dto == null) {
            val errMsg = res.exceptionOrNull()?.message ?: "malformed JSON"
            Log.w(TAG, "SABRE discovery parse failed ($errMsg): ${rawJson.take(220)}")
            _state.update { it.copy(lastError = "SABRE handshake parse error: $errMsg") }
            return
        }
        val currentPkg = _state.value.activePlugin?.packageName
        val pkg = dto.packageName?.takeIf { it.startsWith(SabreProtocol.PACKAGE_PREFIX) }
            ?: currentPkg
            ?: _state.value.installedPackages.firstOrNull()
            ?: SabreProtocol.WZSABRE_PACKAGE

        val info = SabrePluginInfo(
            packageName = pkg,
            displayName = dto.name.ifBlank { "WzSabre" },
            version = dto.version,
            id = dto.id.ifBlank { pkg },
            supportedSources = dto.supportedSources,
            requestAction = dto.requestAction.ifBlank { "$pkg.REQUEST" },
            reportAction = dto.reportAction?.takeIf { it.isNotBlank() } ?: "$pkg.REPORT",
            confirmAction = dto.confirmAction?.takeIf { it.isNotBlank() } ?: "$pkg.CONFIRM",
            discardAction = dto.discardAction?.takeIf { it.isNotBlank() } ?: "$pkg.DISCARD",
            shutdownAction = dto.shutdownAction?.takeIf { it.isNotBlank() } ?: "$pkg.SHUTDOWN",
            alternativeStartupActivity = dto.alternativeStartupActivity?.takeIf { it.isNotBlank() },
            handshakeComplete = true,
        )
        Log.i(
            TAG,
            "SABRE handshake OK: ${info.displayName} v${info.version} pkg=${info.packageName} " +
                "sources=${info.supportedSources.joinToString { it.id }} req=${info.requestAction} rep=${info.reportAction}",
        )
        _state.update {
            it.copy(
                activePlugin = info,
                lastError = null,
            )
        }
    }

    private fun handleFetchResponse(rawJson: String) {
        val res = SabreProtocol.parseFetchResponseResult(rawJson)
        val dto = res.getOrNull()
        if (dto == null) {
            val errMsg = res.exceptionOrNull()?.message ?: "malformed JSON"
            Log.w(TAG, "SABRE fetch parse failed ($errMsg): ${rawJson.take(280)}")
            _state.update { it.copy(lastError = "SABRE response parse error: $errMsg") }
            return
        }
        val err = dto.errorMessage?.takeIf { it.isNotBlank() }
        if (err != null) {
            Log.w(TAG, "SABRE fetch error from plugin (req=${dto.requestId}): $err")
            _state.update { it.copy(lastError = err) }
            return
        }
        val nowMs = System.currentTimeMillis()
        val assembled = if (dto.response == null) {
            emptyList()
        } else {
            batchAssembler.onResponse(dto, nowMs) ?: return
        }
        latestAlerts = assembled
        val kinds = assembled.groupingBy { it.kind.name }.eachCount()
        val ageRange = if (assembled.isNotEmpty()) {
            val minAgeMin = assembled.minOf { ((nowMs - it.timestampMs) / 60_000L) }
            val maxAgeMin = assembled.maxOf { ((nowMs - it.timestampMs) / 60_000L) }
            "ageMin=${minAgeMin}..${maxAgeMin}"
        } else {
            "ageMin=none"
        }
        Log.i(
            TAG,
            "SABRE fetch OK: req=${dto.requestId} batches=${dto.response?.totalBatches ?: 0} " +
                "raw=${dto.response?.alerts?.size ?: 0} alerts=${assembled.size} $ageRange kinds=$kinds",
        )
        _state.update { st ->
            st.copy(
                activePlugin = st.activePlugin?.copy(handshakeComplete = true),
                liveAlertCount = assembled.size,
                lastFetchEpochMs = nowMs,
                lastError = null,
            )
        }
        onAlertsUpdated(assembled)
    }

    private fun sendExplicitBroadcast(
        packageName: String,
        action: String,
        jsonPayload: String?,
    ): Boolean = runCatching {
        val intent = Intent(action).apply {
            component = ComponentName(packageName, "$packageName${SabreProtocol.RECEIVER_CLASS_SUFFIX}")
            if (jsonPayload != null) {
                putExtra(SabreProtocol.EXTRA_DATA, jsonPayload)
            }
        }
        appContext.sendBroadcast(intent)
        true
    }.getOrElse { err ->
        _state.update { it.copy(lastError = "SABRE broadcast failed: ${err.message ?: err.javaClass.simpleName}") }
        false
    }

    private fun appendOutboundLog(
        actionLabel: String,
        detail: String,
        dryRun: Boolean,
        incrementReport: Boolean = false,
        incrementVote: Boolean = false,
    ) {
        val entry = SabreOutboundLogEntry(
            epochMs = System.currentTimeMillis(),
            actionLabel = actionLabel,
            detail = detail,
            dryRun = dryRun,
        )
        _state.update { st ->
            st.copy(
                totalReportsSent = st.totalReportsSent + if (incrementReport) 1 else 0,
                totalVotesSent = st.totalVotesSent + if (incrementVote) 1 else 0,
                recentOutboundLog = (listOf(entry) + st.recentOutboundLog).take(12),
                lastError = null,
            )
        }
    }

    @Synchronized
    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(SabreProtocol.ACTION_HOST_DISCOVERY_RESPONSE)
            addAction(SabreProtocol.ACTION_HOST_FETCH_RESPONSE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(responseReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appContext.registerReceiver(responseReceiver, filter)
        }
        receiverRegistered = true
    }

    @Synchronized
    private fun unregisterReceiverIfNeeded() {
        if (!receiverRegistered) return
        runCatching { appContext.unregisterReceiver(responseReceiver) }
        receiverRegistered = false
    }

    companion object {
        private const val TAG = "SabrePlugin"
        private val KNOWN_SABRE_PACKAGES = listOf(
            SabreProtocol.WZSABRE_PACKAGE,
            "app.sabre.sabreplus",
        )
    }
}
