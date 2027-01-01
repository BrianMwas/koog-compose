package io.github.koogcompose.device.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.security.PendingConfirmation
import io.github.koogcompose.session.KoogSessionHandle
import io.github.koogcompose.session.MessageRole
import io.github.koogcompose.tool.PermissionLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Lets the user follow a session from the notification shade while the app is in the background:
 * approve or deny a tool that asks for permission, read the reply, and answer it.
 *
 * Critical tools can't be approved from a notification. Tapping it opens the app.
 *
 * Only works while the app's process lives. The app has to declare:
 * ```xml
 * <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
 *
 * <receiver
 *     android:name="io.github.koogcompose.device.notification.SessionActionReceiver"
 *     android:exported="false" />
 * ```
 *
 * @param isAppVisible While true, nothing is posted: the user sees it in the app.
 */
public class SessionNotifications(
    context: Context,
    private val title: String,
    private val isAppVisible: () -> Boolean,
) {
    private val appContext = context.applicationContext
    private val notifications = NotificationManagerCompat.from(appContext)

    /** Tells the actions of this instance apart from those of notifications that are left over. */
    private val token = UUID.randomUUID().toString()
    private var session: KoogSessionHandle? = null
    private var pending: PendingConfirmation? = null

    /** Posts notifications for [handle] until the returned job is cancelled. */
    public fun watch(handle: KoogSessionHandle, scope: CoroutineScope): Job {
        session = handle
        instances[token] = this
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            handle.permissionManager?.let { permissions ->
                launch {
                    permissions.pendingConfirmation.collect { request ->
                        pending = request
                        if (request == null) notifications.cancel(APPROVAL_ID) else askFor(request)
                    }
                }
            }
            handle.events.collect { event ->
                if (event is KoogEvent.TurnCompleted) showReply(handle)
            }
        }
        job.invokeOnCompletion {
            instances.remove(token)
            notifications.cancel(APPROVAL_ID)
        }
        return job
    }

    private fun askFor(request: PendingConfirmation) {
        if (isAppVisible()) return
        val builder = builder()
            .setContentTitle("$title needs your approval")
            .setContentText(request.confirmationMessage)
            .setStyle(NotificationCompat.BigTextStyle().bigText(request.confirmationMessage))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (request.tool.permissionLevel != PermissionLevel.CRITICAL) {
            builder.addAction(
                NotificationCompat.Action.Builder(0, "Approve", action(ACTION_APPROVE, request))
                    // Not from a locked screen.
                    .setAuthenticationRequired(true)
                    .build()
            )
        }
        builder.addAction(NotificationCompat.Action.Builder(0, "Deny", action(ACTION_DENY, request)).build())
        post(APPROVAL_ID, builder)
    }

    private fun showReply(handle: KoogSessionHandle) {
        if (isAppVisible()) return
        val text = handle.messages.value.lastOrNull { it.role == MessageRole.ASSISTANT }?.textContent
        if (text.isNullOrBlank()) return
        val input = RemoteInput.Builder(KEY_REPLY).setLabel("Reply").build()
        // Mutable, because the system adds what the user typed.
        val reply = PendingIntent.getBroadcast(
            appContext,
            0,
            intent(ACTION_REPLY, ""),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(
            REPLY_ID,
            builder()
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .addAction(NotificationCompat.Action.Builder(0, "Reply", reply).addRemoteInput(input).build()),
        )
    }

    private fun builder(): NotificationCompat.Builder {
        appContext.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Assistant", NotificationManager.IMPORTANCE_HIGH)
        )
        val open = appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)?.let {
            PendingIntent.getActivity(appContext, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open)
            .setAutoCancel(true)
    }

    @Suppress("MissingPermission")
    private fun post(id: Int, builder: NotificationCompat.Builder) {
        if (notifications.areNotificationsEnabled()) notifications.notify(id, builder.build())
    }

    // The data makes every intent differ, so that an action can't answer a later request.
    private fun intent(action: String, request: String): Intent =
        Intent(appContext, SessionActionReceiver::class.java)
            .setAction(action)
            .setData(Uri.Builder().scheme("koog-session").authority(token).appendPath(request).build())

    private fun action(action: String, request: PendingConfirmation): PendingIntent = PendingIntent.getBroadcast(
        appContext,
        0,
        intent(action, System.identityHashCode(request).toString()),
        PendingIntent.FLAG_IMMUTABLE,
    )

    internal suspend fun handle(intent: Intent) {
        val handle = session ?: return
        when (intent.action) {
            ACTION_REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_REPLY)?.toString()
                notifications.cancel(REPLY_ID)
                if (!text.isNullOrBlank()) handle.send(text)
            }
            ACTION_APPROVE, ACTION_DENY -> {
                val request = pending ?: return
                if (intent.data?.lastPathSegment != System.identityHashCode(request).toString()) return
                val permissions = handle.permissionManager ?: return
                if (intent.action == ACTION_APPROVE && request.tool.permissionLevel != PermissionLevel.CRITICAL) {
                    permissions.onUserConfirmed(request)
                } else {
                    permissions.onUserDenied(request)
                }
            }
        }
    }

    internal companion object {
        val instances = ConcurrentHashMap<String, SessionNotifications>()

        private const val ACTION_APPROVE = "io.github.koogcompose.APPROVE"
        private const val ACTION_DENY = "io.github.koogcompose.DENY"
        private const val ACTION_REPLY = "io.github.koogcompose.REPLY"
        private const val KEY_REPLY = "reply"
        private const val CHANNEL_ID = "koog_session"
        private const val APPROVAL_ID = 0x4b01
        private const val REPLY_ID = 0x4b02
    }
}

/** Receives what the user taps in the notifications of [SessionNotifications]. */
public class SessionActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val notifications = intent.data?.authority?.let(SessionNotifications.instances::get) ?: return
        val result = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                notifications.handle(intent)
            } finally {
                result.finish()
            }
        }
    }
}
