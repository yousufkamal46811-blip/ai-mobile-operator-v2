package com.iqoo.aioperator.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.iqoo.aioperator.core.OperatorContainer

class CustomerNotificationService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        val container = OperatorContainer.getOrNull(applicationContext) ?: return
        val prefs = container.preferences
        val settings = prefs.settings.value

        if (prefs.isInQuietHours()) return
        if (pkg !in settings.monitoredPackages) return
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) return

        val extras = notification.extras ?: return
        val sender = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        if (body.isBlank() || sender.equals("You", ignoreCase = true)) return

        val replyAction = notification.actions?.firstOrNull { !it.remoteInputs.isNullOrEmpty() }
        val remoteInput = replyAction?.remoteInputs?.firstOrNull()

        container.customerReplyManager.onIncomingChatNotification(
            packageName = pkg,
            senderName = sender,
            messageText = body,
            replyAction = replyAction,
            remoteInput = remoteInput,
            notificationKey = "${sbn.key}@${sbn.postTime}"
        )
    }
}
