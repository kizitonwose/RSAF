/*
 * SPDX-FileCopyrightText: 2022-2025 Andrew Gunnerson
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.rsaf

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.chiller3.rsaf.rclone.KeepAliveService
import com.chiller3.rsaf.rclone.WebdavService
import com.chiller3.rsaf.settings.SettingsActivity

class Notifications(private val context: Context) {
    companion object {
        private const val CHANNEL_ID_KEEP_ALIVE = "keep_alive"
        private const val CHANNEL_ID_FAILURE = "failure"

        private val LEGACY_CHANNEL_IDS = arrayOf(
            "open_files",
            "background_uploads",
        )

        const val ID_KEEP_ALIVE = -1
        const val ID_AUTHORIZE = -2
        const val ID_WEBDAV = -3
    }

    private val prefs = Preferences(context)
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    /** Create a low priority notification channel for the keep alive notification. */
    private fun createKeepAliveChannel() = NotificationChannel(
        CHANNEL_ID_KEEP_ALIVE,
        context.getString(R.string.notification_channel_keep_alive_name),
        NotificationManager.IMPORTANCE_LOW,
    ).apply {
        description = context.getString(R.string.notification_channel_keep_alive_desc)
    }

    /** Create a high priority notification channel for failure alerts. */
    private fun createFailureAlertsChannel() = NotificationChannel(
        CHANNEL_ID_FAILURE,
        context.getString(R.string.notification_channel_failure_name),
        NotificationManager.IMPORTANCE_HIGH,
    ).apply {
        description = context.getString(R.string.notification_channel_failure_desc)
    }

    /**
     * Ensure notification channels are up-to-date.
     *
     * Legacy notification channels are deleted without migrating settings.
     */
    fun updateChannels() {
        notificationManager.createNotificationChannels(listOf(
            createKeepAliveChannel(),
            createFailureAlertsChannel(),
        ))
        LEGACY_CHANNEL_IDS.forEach { notificationManager.deleteNotificationChannel(it) }
    }

    fun createKeepAliveNotification(state: KeepAliveService.State): Notification {
        val message = if (state.total == 0) {
            context.getString(R.string.notification_keep_alive_cleanup_wait_desc)
        } else {
            buildString {
                for ([resId, count] in arrayOf(
                    R.plurals.notification_keep_alive_files_open_desc to state.open,
                    R.plurals.notification_keep_alive_files_uploading_desc to
                            state.syncUploading + state.asyncUploading,
                    R.plurals.notification_keep_alive_files_pending_desc to state.asyncPending,
                )) {
                    if (count == 0) {
                        continue
                    } else if (isNotEmpty()) {
                        append('\n')
                    }

                    append(context.resources.getQuantityString(resId, count, count))
                }
            }
        }

        return Notification.Builder(context, CHANNEL_ID_KEEP_ALIVE).run {
            setContentTitle(context.getString(R.string.notification_keep_alive_title))
            setSmallIcon(R.drawable.ic_notifications)
            setOngoing(true)
            setOnlyAlertOnce(true)

            setContentText(message)
            style = Notification.BigTextStyle()

            // Inhibit 10-second delay when showing persistent notification
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }

            build()
        }
    }

    fun createAuthorizeNotification() =
        Notification.Builder(context, CHANNEL_ID_KEEP_ALIVE).run {
            setContentTitle(context.getString(R.string.dialog_authorize_title))
            setSmallIcon(R.drawable.ic_notifications)
            setOngoing(true)
            setOnlyAlertOnce(true)

            // Inhibit 10-second delay when showing persistent notification
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }

            build()
        }

    /** Shown while the last server has stopped and files are still being written or uploaded. */
    fun createWebdavStoppingNotification(): Notification =
        Notification.Builder(context, CHANNEL_ID_KEEP_ALIVE).run {
            setContentTitle(context.getString(R.string.notification_webdav_stopping_title))
            setContentText(context.getString(R.string.notification_webdav_stopping_desc))
            setSmallIcon(R.drawable.ic_notifications)
            setOngoing(true)
            setOnlyAlertOnce(true)

            // Inhibit 10-second delay when showing persistent notification
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }

            build()
        }

    fun createWebdavNotification(status: Map<String, WebdavService.Status>): Notification {
        val message = status.entries
            .sortedBy { it.key }
            .joinToString("\n") { [remote, s] ->
                when (s) {
                    is WebdavService.Status.Running ->
                        context.getString(R.string.notification_webdav_running, remote, s.url)
                    is WebdavService.Status.Failed ->
                        context.getString(R.string.notification_webdav_failed, remote)
                }
            }

        return Notification.Builder(context, CHANNEL_ID_KEEP_ALIVE).run {
            setContentTitle(context.getString(R.string.notification_webdav_title))
            setSmallIcon(R.drawable.ic_notifications)
            setOngoing(true)
            setOnlyAlertOnce(true)

            if (message.isNotEmpty()) {
                setContentText(message)
                style = Notification.BigTextStyle()
            }

            setContentIntent(PendingIntent.getActivity(
                context,
                0,
                Intent(context, SettingsActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            ))

            addAction(Notification.Action.Builder(
                null,
                context.getString(R.string.notification_action_webdav_stop_all),
                PendingIntent.getService(
                    context,
                    0,
                    WebdavService.createStopAllIntent(context),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            ).build())

            // Inhibit 10-second delay when showing persistent notification
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }

            build()
        }
    }

    fun notifyBackgroundUploadFailed(documentId: String, errorMsg: String) {
        val notificationId = prefs.nextNotificationId

        val notification = Notification.Builder(context, CHANNEL_ID_FAILURE).run {
            val text = buildString {
                val errorMsgTrimmed = errorMsg.trim()
                if (errorMsgTrimmed.isNotBlank()) {
                    append(errorMsgTrimmed)
                }
                append("\n\n")
                append(documentId)
            }

            setContentTitle(context.getString(R.string.notification_background_upload_failed_title))
            if (text.isNotBlank()) {
                setContentText(text)
                style = Notification.BigTextStyle().bigText(text)
            }
            setSmallIcon(R.drawable.ic_notifications)

            build()
        }

        notificationManager.notify(notificationId, notification)
    }
}
