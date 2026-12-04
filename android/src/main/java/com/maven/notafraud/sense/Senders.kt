package com.maven.notafraud.sense

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.maven.notafraud.Graph
import com.maven.notafraud.notify.LockWallpaper

/**
 * People with a message waiting: read from the notification bar (texts, Snapchat, WhatsApp…), one entry per person,
 * newest first. It mirrors the bar: clear or open a notification and that person drops off. Shown top-right on the
 * lock screen wallpaper, and used as names the voice assistant can reply to.
 */
object Senders {
    data class Sender(val name: String, val pkg: String, val postTime: Long, val sbn: StatusBarNotification)

    /** Messaging apps whose notifications count even when they don't label them as messages. */
    val MESSAGING = setOf(
        "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms", "com.textra",
        "com.snapchat.android", "com.whatsapp", "com.facebook.orca", "com.instagram.android", "com.discord",
        "org.telegram.messenger", "org.thoughtcrime.securesms", "com.google.android.apps.dynamite", "com.Slack",
        "com.microsoft.teams", "com.groupme.android",
    )

    fun short(pkg: String, ctx: Context): String = when (pkg) {
        "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms", "com.textra" -> "Text"
        "com.snapchat.android" -> "Snap"
        "com.whatsapp" -> "WhatsApp"
        "com.facebook.orca" -> "Messenger"
        "com.instagram.android" -> "Insta"
        else -> AppLabels.label(ctx, pkg)
    }

    private fun isMessage(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification ?: return false
        if (sbn.isOngoing || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return false
        if (sbn.packageName == "com.maven.notafraud" || sbn.packageName == "com.maven.notafraud.dev") return false
        val style = runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) }.getOrNull()
        return n.category == Notification.CATEGORY_MESSAGE || style != null ||
            (sbn.packageName in MESSAGING && (n.category == null || n.category == Notification.CATEGORY_SOCIAL))
    }

    /** Who it's from: the conversation's sender (or group name), else the title, tidied ("Bob (3 messages)" → "Bob"). */
    private fun nameOf(ctx: Context, sbn: StatusBarNotification): String? {
        val n = sbn.notification
        val style = runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) }.getOrNull()
        val raw = when {
            style != null && style.isGroupConversation && style.conversationTitle != null -> style.conversationTitle
            style != null -> style.messages.lastOrNull { it.person?.name != null }?.person?.name ?: style.conversationTitle
            else -> null
        } ?: n.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: n.extras.getCharSequence(Notification.EXTRA_TITLE)
        val name = raw?.toString()?.trim()
            ?.replace(Regex("""\s*[(:].*\b(messages?|new|snaps?|chats?)\b.*$""", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("""\s*:\s*$"""), "")
            ?.trim() ?: return null
        if (name.isBlank() || name.equals(AppLabels.label(ctx, sbn.packageName), ignoreCase = true)) return null
        return name
    }

    /** Live from the notification bar (needs the notification listener running). */
    fun current(ctx: Context): List<Sender> {
        val svc = MirrorService.instance ?: return emptyList()
        val active = runCatching { svc.activeNotifications?.toList() }.getOrNull().orEmpty()
        return active.filter(::isMessage)
            .mapNotNull { sbn -> nameOf(ctx, sbn)?.let { Sender(it, sbn.packageName, sbn.postTime, sbn) } }
            .sortedByDescending { it.postTime }
            .distinctBy { it.name.lowercase() }
    }

    /** "Bob · Snap" lines as last seen (works while the listener is reconnecting). */
    fun lines(ctx: Context): List<String> =
        prefs(ctx).getString("lines", "").orEmpty().split('\n').filter { it.isNotBlank() }

    fun names(ctx: Context): List<String> = lines(ctx).map { it.substringBefore(" · ") }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("senders", Context.MODE_PRIVATE)

    /** Called on every notification posted / removed: keeps the list and redraws the lock screen if it changed. */
    fun changed(ctx: Context) {
        val now = current(ctx).map { "${it.name} · ${short(it.pkg, ctx)}" }.joinToString("\n")
        val p = prefs(ctx)
        if (p.getString("lines", "") == now) return
        p.edit().putString("lines", now).apply()
        Graph.init(ctx)
        val l = Graph.data.settings.ladder
        if (l.lockWallpaper && l.lockSenders) LockWallpaper.redraw(ctx)
    }
}
