// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Log
import androidx.annotation.MainThread
import org.openavm.R
import org.openavm.ui.MainActivity
import org.openavm.userspace.AppOsSession

/** Lives with the native session. AVF runs independently in :vm_supervisor. */
internal class NativeSessionService : Service() {
    private var serving: AppOsSession? = null

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = current
        if (session == null) {
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // An old action cannot stop a newer run or remove its notification.
        when (intent?.action) {
            STOP -> session.stopFrom(intent.identifier.orEmpty())
            START -> if (intent.identifier == session.token) {
                serving = session
                try {
                    ensureVmChannel()
                    startForeground(NOTIFICATION_ID, notification(session.token))
                } catch (failure: RuntimeException) {
                    Log.e("OpenAVM", "Native session foreground service unavailable", failure)
                    session.reclaim()
                    stopSelfResult(startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun notification(token: String): Notification {
        // Intent identifiers, unlike extras, participate in PendingIntent identity.
        val stop = PendingIntent.getService(
            this, 0, Intent(this, NativeSessionService::class.java).setAction(STOP).setIdentifier(token),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val resume = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return vmNotification(getString(R.string.notification_native_running))
            .setContentIntent(resume)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, getString(R.string.notification_stop), stop).build())
            .build()
    }

    override fun onDestroy() {
        serving?.takeIf { it === current }?.reclaim()
        super.onDestroy()
    }

    companion object {
        private const val START = "org.openavm.action.KEEP_NATIVE_ALIVE"
        private const val STOP = "org.openavm.action.STOP_NATIVE_SESSION"
        private const val NOTIFICATION_ID = 1002
        private var current: AppOsSession? = null
        val active: Boolean get() = current != null

        @MainThread
        fun start(context: Context, session: AppOsSession) {
            check(current == null) { context.getString(R.string.notification_service_failed) }
            current = session
            try {
                checkNotNull(context.startForegroundService(
                    Intent(context, NativeSessionService::class.java).setAction(START).setIdentifier(session.token),
                ))
            } catch (failure: RuntimeException) {
                current = null
                throw IllegalStateException(context.getString(R.string.notification_service_failed), failure)
            }
        }

        @MainThread
        fun finish(context: Context, session: AppOsSession) {
            if (current !== session) return
            current = null
            context.stopService(Intent(context, NativeSessionService::class.java))
        }
    }
}
