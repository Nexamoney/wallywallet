package info.bitcoinunlimited.www.wally

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import org.nexa.libnexakotlin.GetLog
import org.nexa.libnexakotlin.laterJob

private val LogIt = GetLog("BU.wally.notifAction")

/** The "Approve" button of a notification of a request that needs the user (see WallyApp.notify) */
const val NOTIFICATION_APPROVE_ACTION = "info.bitcoinunlimited.www.wally.NOTIFICATION_APPROVE"
const val NOTIFICATION_ID_EXTRA = "wallyNotificationId"
/** The title and text of the notification whose Approve button was pressed, to say it was accepted (see WallyApp.showApproved) */
const val NOTIFICATION_TITLE_EXTRA = "wallyNotificationTitle"
const val NOTIFICATION_TEXT_EXTRA = "wallyNotificationText"

/**
 * Approves a request from its notification's "Approve" button, without opening Wally (see NotificationApprovals).  Not while the phone is
 * locked: anyone holding it could approve a payment.  The notification then stays, and the user is told to unlock it.
 * The notification says "Accepted" right away (see WallyApp.showApproved).  Approved, it stays a moment more; not approved, it goes (the user
 * is told why).
 */
class NotificationActionReceiver : BroadcastReceiver()
{
    override fun onReceive(context: Context, intent: Intent)
    {
        if (intent.action != NOTIFICATION_APPROVE_ACTION) return
        val nid = intent.getIntExtra(NOTIFICATION_ID_EXTRA, -1)
        if (nid == -1) return
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguard?.isKeyguardLocked == true)
        {
            Toast.makeText(context, i18n(S.NotifUnlockToApprove), Toast.LENGTH_LONG).show()
            return
        }
        val approve = NotificationApprovals.take(nid)
        if (approve == null)
        {
            LogIt.info("notification $nid approved, but its request is gone")
            NotificationManagerCompat.from(context).cancel(nid)
            return
        }
        val title = intent.getStringExtra(NOTIFICATION_TITLE_EXTRA) ?: ""
        val text = intent.getStringExtra(NOTIFICATION_TEXT_EXTRA) ?: ""
        // First, the notification says so
        val app = wallyAndroidApp
        val shown = app?.showApproved(nid, title, text) ?: false
        // Approving may use the network (e.g. sending a payment): not on the receiver's (main) thread
        val pending = goAsync()
        laterJob {
            try
            {
                val approved = try { approve() } catch (e: Exception) { LogIt.info("approving notification $nid's request: $e"); false }
                if (approved && shown) app!!.dismissApproved(nid, APPROVED_NOTIFICATION_SHOWN_MS)
                else if (app != null) app.dismissApproved(nid, 0)
                else
                {
                    NotificationManagerCompat.from(context).cancel(nid)
                    NotificationApprovals.done(nid)
                }
            }
            finally { pending.finish() }
        }
    }
}
