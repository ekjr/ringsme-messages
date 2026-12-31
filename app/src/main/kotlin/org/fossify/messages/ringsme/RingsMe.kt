package org.fossify.messages.ringsme

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.Telephony
import android.telephony.TelephonyManager
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.extensions.getThreadId
import org.fossify.messages.helpers.refreshMessages
import org.fossify.messages.messaging.MessagingUtils
import org.fossify.messages.receivers.SmsReceiver
import java.security.MessageDigest

/**
 * The RingsMe hook: Phone 1 (another phone, relayed by the RingsMe app on this one) shows as a
 * second line, like a second SIM. Texts to Phone 1's number come in on that line; texts typed on
 * it go out through RingsMe, which has Phone 1 send them from its number.
 *
 * RingsMe and this app share no code and are signed with different keys. They talk through each
 * other's content provider (call()), which tells each side who is calling; each checks the other
 * app's signing-key fingerprint, built in here, before handing anything over or accepting it.
 */
object RingsMe {
    private val PACKAGES = listOf("com.ringsme.pro", "com.ringsme.app")
    /** RingsMe's signing key (SHA-256 of its certificate). Public, not a secret. */
    private val SIGNERS = setOf("a726141d91a4769cea5720d1c4d64b1988f35cb2d97ad6a0bde6a3d0b8d49a62")

    // Calls into this app (RingsMeProvider, "<package>.ringsme").
    const val TEXT_RECEIVED = "text_received"   // from, body, at -> ok
    const val TEXT_SENT = "text_sent"           // ref, ok, message
    const val LINE = "line"                     // number
    // Calls into RingsMe ("<package>.texts").
    const val SEND_TEXT = "send_text"           // ref, to, body -> ok (accepted); the outcome comes back as TEXT_SENT
    const val GET_LINE = "get_line"             // -> number

    const val EXTRA_FROM = "from"
    const val EXTRA_TO = "to"
    const val EXTRA_BODY = "body"
    const val EXTRA_AT = "at"
    const val EXTRA_REF = "ref"
    const val EXTRA_OK = "ok"
    const val EXTRA_NUMBER = "number"

    /**
     * Phone 1's line: shown next to this phone's own SIMs. Texts relayed by RingsMe are stored with
     * this subscription id, so replies go back out the same way. Far above the ids of real SIMs.
     */
    const val SUB_ID = Int.MAX_VALUE - 7
    const val LINE_NAME = "Phone 1"

    /** SHA-256 fingerprints of the certificates [pkg] is signed with (lowercase hex). */
    private fun signers(ctx: Context, pkg: String): Set<String> = try {
        val info = ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
        val certs = when {
            info == null -> emptyArray()
            info.hasMultipleSigners() -> info.apkContentsSigners
            else -> info.signingCertificateHistory
        }
        certs.map { c ->
            MessageDigest.getInstance("SHA-256").digest(c.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    } catch (_: Exception) {
        emptySet()
    }

    /** [pkg] is the real RingsMe (signed with its key). */
    fun genuine(ctx: Context, pkg: String?): Boolean =
        pkg != null && pkg in PACKAGES && signers(ctx, pkg).any { it in SIGNERS }

    /** The installed, genuine RingsMe, if any. */
    fun installed(ctx: Context): String? = PACKAGES.firstOrNull { genuine(ctx, it) }

    /** RingsMe is here to offer Phone 1's line. */
    fun hasLine(ctx: Context) = installed(ctx) != null

    /** Call into RingsMe (background thread). null: not there, not genuine, or it failed. */
    private fun call(ctx: Context, method: String, extras: Bundle): Bundle? {
        val pkg = installed(ctx) ?: return null
        val authority = "$pkg.texts"
        // The provider must belong to the genuine RingsMe, not another app claiming its name.
        if (ctx.packageManager.resolveContentProvider(authority, 0)?.packageName != pkg) return null
        return try {
            ctx.contentResolver.call(Uri.parse("content://$authority"), method, null, extras)
        } catch (_: Exception) {
            null
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ringsme", Context.MODE_PRIVATE)

    /** Phone 1's number, as RingsMe last told us ("" until it has). */
    fun number(ctx: Context): String = prefs(ctx).getString("phone1Number", "").orEmpty()

    internal fun setNumber(ctx: Context, number: String) {
        if (number.isNotEmpty()) prefs(ctx).edit().putString("phone1Number", number).apply()
    }

    /** How Phone 1's line is shown, like a SIM: its name and number. Asks RingsMe for the number if we don't have it yet. */
    fun lineLabel(ctx: Context): String {
        val n = number(ctx)
        if (n.isEmpty()) askNumber(ctx)
        return if (n.isEmpty()) LINE_NAME else "$LINE_NAME ($n)"
    }

    fun askNumber(ctx: Context) {
        val app = ctx.applicationContext
        ensureBackgroundThread {
            call(app, GET_LINE, Bundle())?.getString(EXTRA_NUMBER)?.let { setNumber(app, it) }
        }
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

    /** Hand RingsMe a text to send; the outcome comes back as [TEXT_SENT]. */
    fun send(ctx: Context, to: String, body: String, messageUri: Uri) {
        val app = ctx.applicationContext
        ensureBackgroundThread {
            val accepted = call(app, SEND_TEXT, Bundle().apply {
                putString(EXTRA_REF, messageUri.toString())
                putString(EXTRA_TO, to)
                putString(EXTRA_BODY, body)
            })?.getBoolean(EXTRA_OK) == true
            if (!accepted) markSent(app, messageUri, false)
        }
    }

    internal fun markSent(ctx: Context, messageUri: Uri, ok: Boolean) {
        MessagingUtils(ctx).updateSmsMessageSendingStatus(
            messageUri,
            if (ok) Telephony.Sms.Outbox.MESSAGE_TYPE_SENT else Telephony.Sms.Outbox.MESSAGE_TYPE_FAILED
        )
        refreshMessages()
    }
}

/** RingsMe calls in here: a text from Phone 1, how a text we handed it went, Phone 1's number. */
class RingsMeProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context?.applicationContext ?: return null
        if (!RingsMe.genuine(ctx, callingPackage)) return null
        return when (method) {
            RingsMe.TEXT_RECEIVED -> Bundle().apply { putBoolean(RingsMe.EXTRA_OK, received(ctx, extras)) }
            RingsMe.TEXT_SENT -> {
                extras?.getString(RingsMe.EXTRA_REF)?.let { ref ->
                    RingsMe.markSent(ctx, Uri.parse(ref), extras.getBoolean(RingsMe.EXTRA_OK))
                }
                Bundle()
            }
            RingsMe.LINE -> {
                RingsMe.setNumber(ctx, extras?.getString(RingsMe.EXTRA_NUMBER).orEmpty())
                Bundle()
            }
            else -> null
        }
    }

    /** Store a text from Phone 1 on its line, with the usual notification. Only as the default texting app. */
    private fun received(ctx: Context, extras: Bundle?): Boolean {
        val from = extras?.getString(RingsMe.EXTRA_FROM).orEmpty()
        if (from.isBlank()) return false
        if (Telephony.Sms.getDefaultSmsPackage(ctx) != ctx.packageName) return false // RingsMe keeps it for later
        return try {
            SmsReceiver.receive(
                ctx, address = from, subject = "", body = extras?.getString(RingsMe.EXTRA_BODY).orEmpty(),
                date = extras?.getLong(RingsMe.EXTRA_AT) ?: System.currentTimeMillis(),
                threadId = ctx.getThreadId(from), subscriptionId = RingsMe.SUB_ID, status = Telephony.Sms.STATUS_NONE
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onCreate() = true
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
}

/** RingsMe Messages' About: what it is, where it comes from, where its source is. */
fun showRingsMeAbout(activity: android.app.Activity, version: String) {
    val text = android.text.SpannableString(
        "RingsMe Messages $version\n\n" +
            "Shows RingsMe's Phone 1 as a second line, with its number, next to this phone's own SIMs.\n\n" +
            "Based on Fossify Messages (github.com/FossifyOrg/Messages), licensed under the GNU General " +
            "Public License v3. RingsMe Messages is not made or endorsed by Fossify.\n\n" +
            "Source code: github.com/ekjr/ringsme-messages"
    )
    android.text.util.Linkify.addLinks(text, android.text.util.Linkify.WEB_URLS)
    val dialog = android.app.AlertDialog.Builder(activity)
        .setTitle("About")
        .setMessage(text)
        .setPositiveButton(android.R.string.ok, null)
        .show()
    dialog.findViewById<android.widget.TextView>(android.R.id.message)?.movementMethod =
        android.text.method.LinkMovementMethod.getInstance()
}

/**
 * Fossify's colour screen (in its shared library) has an "All Fossify apps" section: a switch to apply
 * the theme to every Fossify app and a prompt to buy Fossify Thank You. Neither belongs in RingsMe
 * Messages, so keep that section hidden whenever the screen lays itself out.
 */
fun hideFossifyExtras(app: android.app.Application) {
    val ids = intArrayOf(
        org.fossify.commons.R.id.apply_to_all_divider,
        org.fossify.commons.R.id.settings_all_fossify_apps_label,
        org.fossify.commons.R.id.apply_to_all_holder,
    )
    app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: android.app.Activity, b: android.os.Bundle?) {
            if (activity !is org.fossify.commons.activities.CustomizationActivity) return
            val root = activity.window.decorView
            root.viewTreeObserver.addOnGlobalLayoutListener {
                for (id in ids) root.findViewById<android.view.View>(id)?.visibility = android.view.View.GONE
            }
        }
        override fun onActivityStarted(a: android.app.Activity) {}
        override fun onActivityResumed(a: android.app.Activity) {}
        override fun onActivityPaused(a: android.app.Activity) {}
        override fun onActivityStopped(a: android.app.Activity) {}
        override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
        override fun onActivityDestroyed(a: android.app.Activity) {}
    })
}
