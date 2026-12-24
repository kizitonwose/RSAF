/*
 * SPDX-FileCopyrightText: 2026 Kizito Nwose
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.rsaf.rclone

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import com.chiller3.rsaf.Notifications
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * Runs a WebDAV server for every remote that has WebDAV turned on. This is a foreground service
 * because Android would otherwise freeze or kill the process while nothing else is using it.
 *
 * After the last server stops, the service keeps running until the served remotes have no files
 * open for writing or waiting to be uploaded, and then for long enough for the VFS cache cleanup to
 * run. [KeepAliveService] can't do this because it only knows about files opened through
 * [RcloneProvider], and WebDAV uploads happen synchronously when a file is closed, so they never
 * show up in the upload queue that it polls.
 *
 * WebDAV is intentionally independent of the remote's external access and locked access settings.
 * Each remote's own WebDAV switch is the only thing that controls it.
 */
class WebdavService : Service() {
    companion object {
        private val TAG = WebdavService::class.java.simpleName

        private val ACTION_STOP_ALL = "${WebdavService::class.java.canonicalName}.stop_all"

        // Only the application context is stored.
        @SuppressLint("StaticFieldLeak")
        private lateinit var appContext: Context

        @Volatile
        private var isRunning = false

        private val _status = MutableStateFlow<Map<String, Status>>(emptyMap())

        /** The state of each remote's WebDAV server, keyed by remote name (without the colon). */
        val status: StateFlow<Map<String, Status>> = _status.asStateFlow()

        private val _configChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

        /** Emits after the service itself changes the config, so that the UI can refresh. */
        val configChanged: SharedFlow<Unit> = _configChanged.asSharedFlow()

        fun init(context: Context) {
            appContext = context.applicationContext
        }

        /** Turn off WebDAV for every remote, which stops all servers. */
        fun createStopAllIntent(context: Context) =
            Intent(context, WebdavService::class.java).apply {
                action = ACTION_STOP_ALL
            }

        /**
         * Start, restart, or stop servers so that they match each remote's WebDAV settings. Call
         * this after anything that changes the config or clears a remote's VFS, which also stops
         * that remote's server.
         */
        fun reconcile() {
            if (!isRunning) {
                // Don't start a foreground service just to stop it again.
                val anyEnabled = try {
                    RcloneRpc.remoteConfigs.values.any { it.webdavOrDefault }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to read remote configs", e)
                    false
                }
                if (!anyEnabled) {
                    _status.value = emptyMap()
                    return
                }
            }

            try {
                appContext.startForegroundService(Intent(appContext, WebdavService::class.java))
            } catch (e: IllegalStateException) {
                // Android 12+ refuses to start foreground services while the app is in the
                // background, except in a few situations like boot. The next reconcile from the UI
                // will start it.
                Log.w(TAG, "Failed to start service", e)
            }
        }
    }

    sealed interface Status {
        data class Running(val host: String, val port: Int) : Status {
            val url: String
                get() = "http://$host:$port"
        }

        data class Failed(val error: String) : Status
    }

    private data class Settings(
        val host: String,
        val port: Int,
        val user: String,
        val passObscured: String,
    )

    private lateinit var notifications: Notifications
    private val handler = Handler(Looper.getMainLooper())
    // rclone calls can block on the network, so they all happen on this thread, one at a time.
    private val executor = Executors.newSingleThreadExecutor()
    // Only accessed from the executor thread.
    private val applied = mutableMapOf<String, Settings>()
    // Remotes that had a server since the service started. Only accessed from the executor thread.
    private val served = mutableSetOf<String>()
    // Whether the service had to wait for transfers after the last server stopped. Only accessed
    // from the executor thread.
    private var waitedForTransfers = false
    // When to stop waiting for the VFS cache cleanup, in [SystemClock.elapsedRealtime] time. Only
    // accessed from the executor thread.
    private var cleanupDeadline: Long? = null
    // Only accessed from the main thread.
    private var latestStartId = 0
    private val recheckRunnable = Runnable {
        val startId = latestStartId
        executor.execute { reconcileNow(startId) }
    }
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()

        isRunning = true
        notifications = Notifications(this)
    }

    override fun onDestroy() {
        super.onDestroy()

        isRunning = false
        handler.removeCallbacks(recheckRunnable)
        releaseWifiLock()

        executor.execute {
            for (remote in applied.keys) {
                Rcbridge.rbWebdavStop("$remote:")
            }
            applied.clear()
            _status.value = emptyMap()
        }
        executor.shutdown()

        Log.d(TAG, "Exiting")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "Received intent: $intent")

        latestStartId = startId

        // Must happen soon after every startForegroundService() call.
        startForeground(notifications.createWebdavNotification(_status.value))

        executor.execute {
            if (intent?.action == ACTION_STOP_ALL) {
                disableAll()
            }

            reconcileNow(startId)
        }

        // If the system kills the process, come back and restart the servers.
        return START_STICKY
    }

    /**
     * Turn off the WebDAV switch of every remote. This changes the config instead of only stopping
     * the servers so that the next reconcile doesn't start them again and the UI matches.
     */
    private fun disableAll() {
        try {
            for ([remote, config] in RcloneRpc.remoteConfigs) {
                if (config.webdavOrDefault) {
                    Log.i(TAG, "Turning off WebDAV for $remote")
                    RcloneRpc.setRemoteConfig(remote, RcloneRpc.RemoteConfig(webdav = false))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to turn off WebDAV", e)
        }

        _configChanged.tryEmit(Unit)
    }

    private fun reconcileNow(startId: Int) {
        val desired = try {
            RcloneRpc.remoteConfigs.filterValues { it.webdavOrDefault }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read remote configs", e)
            return
        }

        for (remote in applied.keys - desired.keys) {
            Log.i(TAG, "Stopping WebDAV server for $remote")
            Rcbridge.rbWebdavStop("$remote:")
            applied.remove(remote)
        }

        val newStatus = mutableMapOf<String, Status>()

        for ([remote, config] in desired) {
            val settings = Settings(
                host = config.webdavHostOrDefault,
                port = config.webdavPortOrDefault,
                user = config.webdavUserOrDefault,
                passObscured = config.webdavPassObscured ?: "",
            )

            // The server is also stopped when the remote's VFS is cleared, so check that it's
            // really still running.
            if (applied[remote] == settings && Rcbridge.rbWebdavIsRunning("$remote:")) {
                newStatus[remote] = Status.Running(settings.host, settings.port)
                continue
            }

            newStatus[remote] = try {
                val pass = if (settings.passObscured.isEmpty()) {
                    ""
                } else {
                    RcloneConfig.revealPassword(settings.passObscured).value
                }

                Log.i(TAG, "Starting WebDAV server for $remote on ${settings.host}:${settings.port}")
                val error = RbError()
                if (Rcbridge.rbWebdavStart(
                        "$remote:",
                        settings.host,
                        settings.port.toLong(),
                        settings.user,
                        pass,
                        error,
                    )) {
                    applied[remote] = settings
                    served.add(remote)
                    Status.Running(settings.host, settings.port)
                } else {
                    applied.remove(remote)
                    Log.w(TAG, "Failed to start WebDAV server for $remote: ${error.msg}")
                    Status.Failed(error.msg)
                }
            } catch (e: Exception) {
                applied.remove(remote)
                Log.w(TAG, "Failed to start WebDAV server for $remote", e)
                Status.Failed(e.message ?: e.toString())
            }
        }

        _status.value = newStatus

        val anyRunning = newStatus.values.any { it is Status.Running }
        val anyNetwork = newStatus.values.any {
            it is Status.Running && it.host != RcloneRpc.WEBDAV_HOST_LOCAL
        }
        val finishing = if (anyRunning) {
            waitedForTransfers = false
            cleanupDeadline = null
            false
        } else {
            isFinishing()
        }

        handler.post {
            handler.removeCallbacks(recheckRunnable)

            if (anyNetwork) {
                acquireWifiLock()
            } else if (!finishing) {
                // Clients on the network may still be sending a file while finishing.
                releaseWifiLock()
            }

            if (anyRunning) {
                startForeground(notifications.createWebdavNotification(newStatus))
            } else if (finishing) {
                startForeground(notifications.createWebdavStoppingNotification())
                handler.postDelayed(recheckRunnable, 1000)
            } else if (stopSelfResult(startId)) {
                // Only stops if no newer reconcile request has arrived since this one. Failures
                // stay in [status] for the UI to show.
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
    }

    /**
     * Whether to keep running after the last server stopped because files are still being written
     * or uploaded, or because the VFS cache cleanup hasn't had a chance to run yet.
     */
    private fun isFinishing(): Boolean {
        val busy = served.filter { Rcbridge.rbVfsBusy("$it:") }
        if (busy.isNotEmpty()) {
            Log.d(TAG, "Waiting for transfers to finish: $busy")
            waitedForTransfers = true
            cleanupDeadline = null
            return true
        }

        if (waitedForTransfers) {
            val now = SystemClock.elapsedRealtime()
            val deadline = cleanupDeadline ?: run {
                // Same buffer as KeepAliveService.
                val waitFor = Rcbridge.rbCacheCleanupMaxWaitSeconds() + 5
                Log.d(TAG, "Waiting $waitFor seconds for VFS cache cleanup")
                (now + waitFor * 1000).also { cleanupDeadline = it }
            }
            if (now < deadline) {
                return true
            }
        }

        served.clear()
        waitedForTransfers = false
        cleanupDeadline = null
        return false
    }

    private fun startForeground(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }

        ServiceCompat.startForeground(this, Notifications.ID_WEBDAV, notification, type)
    }

    /** Keep Wi-Fi from going into power save while other devices may be connecting. */
    private fun acquireWifiLock() {
        if (wifiLock != null) {
            return
        }

        val wifiManager = getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWifiLock() {
        wifiLock?.release()
        wifiLock = null
    }
}
