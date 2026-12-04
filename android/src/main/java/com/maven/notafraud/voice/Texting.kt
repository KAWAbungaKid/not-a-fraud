package com.maven.notafraud.voice

import android.Manifest
import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.ContactsContract
import android.telephony.SmsManager
import com.maven.notafraud.core.voice.VoiceCommand
import com.maven.notafraud.sense.Senders

/**
 * Texts from the voice assistant. Two ways out:
 *  - a reply straight into someone's message notification (works for Snapchat, WhatsApp, Messages…: whatever app
 *    they wrote from), used for "reply …" and for people who aren't phone contacts;
 *  - an SMS to a phone contact.
 */
object Texting {
    data class Target(val name: String, val via: String, val number: String? = null, val action: Notification.Action? = null)

    data class Contact(val name: String, val number: String, val mobile: Boolean)

    fun canContacts(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    fun canSms(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

    private var cache: Pair<Long, List<Contact>>? = null

    fun contacts(ctx: Context): List<Contact> {
        if (!canContacts(ctx)) return emptyList()
        cache?.let { (at, list) -> if (System.currentTimeMillis() - at < 5 * 60_000) return list }
        val out = mutableListOf<Contact>()
        runCatching {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY,
                ),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val num = c.getString(1) ?: continue
                    val mobile = c.getInt(2) == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE || c.getInt(3) != 0
                    out += Contact(name.trim(), num, mobile)
                }
            }
        }
        // One number per person: mobile / primary first.
        val list = out.sortedByDescending { it.mobile }.distinctBy { it.name.lowercase() }
        cache = System.currentTimeMillis() to list
        return list
    }

    /** Names the parser can match: people with messages waiting, then contacts. */
    fun names(ctx: Context): List<String> = (Senders.current(ctx).map { it.name } + contacts(ctx).map { it.name }).distinct()

    private fun score(name: String, said: String): Int {
        val n = VoiceCommand.norm(name)
        val s = VoiceCommand.norm(said)
        return when {
            n == s -> 4
            n.substringBefore(' ') == s -> 3
            n.startsWith("$s ") || n.startsWith(s) -> 2
            n.contains(s) -> 1
            else -> 0
        }
    }

    private fun replyAction(n: Notification): Notification.Action? {
        val acts = n.actions ?: return null
        return acts.firstOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY && !it.remoteInputs.isNullOrEmpty() }
            ?: acts.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
    }

    /**
     * Who [said] is and how to reach them. "reply" (or nobody named): the person's message notification.
     * Otherwise a phone contact by SMS, falling back to their notification (Snapchat friends aren't contacts).
     */
    fun resolve(ctx: Context, said: String?, reply: Boolean): Target? {
        val senders = Senders.current(ctx)
        fun notif(): Target? {
            val s = if (said == null) senders.firstOrNull { replyAction(it.sbn.notification) != null }
            else senders.filter { score(it.name, said) > 0 && replyAction(it.sbn.notification) != null }.maxByOrNull { score(it.name, said) }
            s ?: return null
            return Target(s.name, Senders.short(s.pkg, ctx), action = replyAction(s.sbn.notification))
        }
        if (reply || said == null) return notif()
        val c = contacts(ctx).filter { score(it.name, said) > 0 }.maxByOrNull { score(it.name, said) }
        val n = notif()
        return when {
            c != null && (n == null || score(c.name, said) >= score(n.name, said)) -> Target(c.name, "SMS", number = c.number)
            else -> n
        }
    }

    /** Sends it. Returns null on success, or what went wrong. */
    fun send(ctx: Context, t: Target, body: String): String? = try {
        val action = t.action
        when {
            action != null -> {
                val intent = Intent()
                val b = Bundle()
                for (ri in action.remoteInputs) b.putCharSequence(ri.resultKey, body)
                RemoteInput.addResultsToIntent(action.remoteInputs, intent, b)
                action.actionIntent.send(ctx, 0, intent)
                null
            }
            t.number != null -> {
                if (!canSms(ctx)) "SMS permission is off (More → Voice assistant)"
                else {
                    val sms = ctx.getSystemService(SmsManager::class.java)
                    sms.sendMultipartTextMessage(t.number, null, sms.divideMessage(body), null, null)
                    null
                }
            }
            else -> "No way to reach ${t.name}"
        }
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }

    /** "Text to Mom: …" / "Snap reply to Bob: …" for the read-back. */
    fun readBack(t: Target, body: String): String =
        (if (t.action != null) "${t.via} reply to ${t.name}" else "Text to ${t.name}") + ": " + body.trimEnd('.') + "."
}
