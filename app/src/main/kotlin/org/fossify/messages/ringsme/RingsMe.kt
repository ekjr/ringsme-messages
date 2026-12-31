package org.fossify.messages.ringsme

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Telephony
import android.telephony.TelephonyManager
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.extensions.getThreadId
import org.fossify.messages.helpers.refreshMessages
import org.fossify.messages.messaging.MessagingUtils
import org.fossify.messages.receivers.SmsReceiver

/**
 * The RingsMe hook: texts to Phone 1's number, relayed by the RingsMe app on this phone, come in
 * here as if the network had delivered them; texts typed here go out through RingsMe, which has
 * Phone 1 send them from its number.
 *
 * RingsMe and this app talk only through these broadcasts, guarded by a signature permission:
 * only apps signed with the same key can send or receive them.
 */
object RingsMe {
    const val PERMISSION = "com.ringsme.permission.TEXTS"
    private val PACKAGES = listOf("com.ringsme.pro", "com.ringsme.app")

    const val ACTION_TEXT_RECEIVED = "com.ringsme.messages.TEXT_RECEIVED"
    const val ACTION_SEND_TEXT = "com.ringsme.relay.SEND_TEXT"
    const val ACTION_TEXT_SENT = "com.ringsme.messages.TEXT_SENT"

    const val EXTRA_ID = "id"
    const val EXTRA_FROM = "from"
    const val EXTRA_TO = "to"
    const val EXTRA_BODY = "body"
    const val EXTRA_AT = "at"
    const val EXTRA_REF = "ref"
    const val EXTRA_OK = "ok"
    const val ACTION_GET_LINE = "com.ringsme.relay.GET_LINE"
    const val ACTION_LINE = "com.ringsme.messages.LINE"
    const val EXTRA_NUMBER = "number"

    /** The installed RingsMe that may talk to us (same signing key), if any. */
    fun installed(ctx: Context): String? = PACKAGES.firstOrNull {
        ctx.packageManager.checkPermission(PERMISSION, it) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Phone 1's line: shown next to this phone's own SIMs, like a second SIM. Texts relayed by
     * RingsMe are stored with this subscription id, so replies go back out the same way.
     * Far above the ids Android gives real SIMs.
     */
    const val SUB_ID = Int.MAX_VALUE - 7
    const val LINE_NAME = "Phone 1"

    /** RingsMe is here to offer Phone 1's line. */
    fun hasLine(ctx: Context) = installed(ctx) != null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ringsme", Context.MODE_PRIVATE)

    /** Phone 1's number, as RingsMe last told us ("" until it has). */
    fun number(ctx: Context): String = prefs(ctx).getString("phone1Number", "").orEmpty()

    /** How Phone 1's line is shown, like a SIM: its name and number. Asks RingsMe for the number if we don't have it yet. */
    fun lineLabel(ctx: Context): String {
        val n = number(ctx)
        if (n.isEmpty()) askNumber(ctx)
        return if (n.isEmpty()) LINE_NAME else "$LINE_NAME ($n)"
    }

    fun askNumber(ctx: Context) {
        val pkg = installed(ctx) ?: return
        ctx.sendBroadcast(Intent(ACTION_GET_LINE).setPackage(pkg), PERMISSION)
    }

    internal fun setNumber(ctx: Context, number: String) {
        if (number.isNotEmpty()) prefs(ctx).edit().putString("phone1Number", number).apply()
    }

    /**
     * Send through RingsMe (from Phone 1's number): Phone 1's line was picked, or this phone has
     * no SIM ready to send with at all.
     */
    fun sendsVia(ctx: Context, subId: Int?): Boolean {
        if (!hasLine(ctx)) return false
        if (subId == SUB_ID) return true
        val tm = ctx.getSystemService(TelephonyManager::class.java)
        return tm?.simState != TelephonyManager.SIM_STATE_READY
    }

    /** Hand RingsMe a text to send; the answer comes back to [RingsMeSentReceiver]. */
    fun send(ctx: Context, to: String, body: String, messageUri: Uri) {
        val pkg = installed(ctx) ?: return
        ctx.sendBroadcast(Intent(ACTION_SEND_TEXT).setPackage(pkg)
            .putExtra(EXTRA_REF, messageUri.toString()).putExtra(EXTRA_TO, to).putExtra(EXTRA_BODY, body), PERMISSION)
    }
}

/** A text from Phone 1, relayed by RingsMe. Answers RESULT_OK once it's in the conversations. */
class RingsMeTextReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val from = intent.getStringExtra(RingsMe.EXTRA_FROM).orEmpty()
        val body = intent.getStringExtra(RingsMe.EXTRA_BODY).orEmpty()
        val at = intent.getLongExtra(RingsMe.EXTRA_AT, System.currentTimeMillis())
        if (from.isBlank()) return
        val app = context.applicationContext
        if (Telephony.Sms.getDefaultSmsPackage(app) != app.packageName) {
            resultCode = Activity.RESULT_CANCELED  // not the texting app: RingsMe keeps the text for later
            return
        }
        val pending = goAsync()
        ensureBackgroundThread {
            var ok = false
            try {
                SmsReceiver.receive(app, address = from, subject = "", body = body, date = at,
                    threadId = app.getThreadId(from), subscriptionId = RingsMe.SUB_ID, status = Telephony.Sms.STATUS_NONE)
                ok = true
            } catch (_: Exception) {
            } finally {
                pending.resultCode = if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED
                pending.finish()
            }
        }
    }
}

/** RingsMe's answer for a text we handed it: mark it sent or failed. */
class RingsMeSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val uri = intent.getStringExtra(RingsMe.EXTRA_REF)?.let(Uri::parse) ?: return
        val ok = intent.getBooleanExtra(RingsMe.EXTRA_OK, false)
        val app = context.applicationContext
        val pending = goAsync()
        ensureBackgroundThread {
            try {
                MessagingUtils(app).updateSmsMessageSendingStatus(uri,
                    if (ok) Telephony.Sms.Outbox.MESSAGE_TYPE_SENT else Telephony.Sms.Outbox.MESSAGE_TYPE_FAILED)
                refreshMessages()
            } finally {
                pending.finish()
            }
        }
    }
}

/** RingsMe telling us Phone 1's number, shown with its line. */
class RingsMeLineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        RingsMe.setNumber(context.applicationContext, intent.getStringExtra(RingsMe.EXTRA_NUMBER).orEmpty())
    }
}
