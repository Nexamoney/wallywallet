package info.bitcoinunlimited.www.wally

import android.Manifest
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.nexa.libnexakotlin.GetLog
import org.nexa.libnexakotlin.rem
import org.nexa.libnexakotlin.sourceLoc

private val LogIt = GetLog("BU.wally.connectionService")

/**
 * Global setting: swiping Wally away (out of the recent apps) closes it completely, while it is connected to sites: the connection service
 * stops and the app's process ends, so opening Wally again starts it afresh.  Its connections are kept (not forgotten): they reconnect when
 * Wally starts again (AccessHandler.restoreLongPolling).  Only Settings' Stop App forgets them.  When false, the service (and so the
 * connections) keep running after Wally is swiped away.
 */
@Volatile var CLOSE_WALLY_WHEN_SWIPED_AWAY = false

/** The notification channel of the ongoing "connected" notification (low importance: no sound, no pop up) */
const val CONNECTION_NOTIFICATION_CHANNEL_ID = "c"

/** The request code for asking for notification permission (see WalletConnectionService.askForNotifications) */
const val NOTIFICATION_PERMISSION_RESULT = 27725

/**
 * Runs in the foreground while the wallet is connected to any site (long polls: see AccessHandler), showing which in an ongoing
 * notification.  Without it, Android may stop or delay the connections while another app (e.g. the site's browser) is in front, and
 * the site's requests would not reach the wallet.  When a request needs the user, the wallet posts a separate notification (see
 * ScreenNav.go and notify) that brings it to the front.
 */
class WalletConnectionService : Service()
{
    companion object
    {
        private const val NOTIFICATION_ID = 0x5717E  // the ongoing notification's id (not in the range of WallyApp.notify's ids)
        private const val EXTRA_HOSTS = "hosts"
        @Volatile private var running = false
        @Volatile private var askedForNotifications = false

        /** The wallet is now connected to [hosts]: run the service (and show them), or stop it if there are none */
        fun update(context: Context, hosts: List<String>)
        {
            val intent = Intent(context, WalletConnectionService::class.java)
            if (hosts.isEmpty())
            {
                if (running) context.stopService(intent)
                return
            }
            askForNotifications()
            intent.putStringArrayListExtra(EXTRA_HOSTS, ArrayList(hosts))
            try { ContextCompat.startForegroundService(context, intent) }
            catch (e: Exception)  // e.g. ForegroundServiceStartNotAllowedException: Android does not allow it while the app is in the background
            {
                LogIt.info(sourceLoc() + ": cannot run the wallet connection service: $e")
            }
        }

        /**
         * Android 13 and later show no notifications unless the user allows them: without them, the wallet cannot ask for the user's
         * attention when a connected site's request needs it.  So ask (once per run, and only if an activity is in front to ask from).
         */
        private fun askForNotifications()
        {
            if (askedForNotifications || (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)) return
            val act = currentActivity ?: return
            if (ContextCompat.checkSelfPermission(act, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
            askedForNotifications = true
            act.runOnUiThread {
                try { ActivityCompat.requestPermissions(act, arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION_RESULT) }
                catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot ask for notification permission: $e") }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int
    {
        val hosts = intent?.getStringArrayListExtra(EXTRA_HOSTS) ?: arrayListOf()
        val open = PendingIntent.getActivity(this, NOTIFICATION_ID,
          Intent(this, ComposeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_RETURN_TO_PRIOR_APP, true),
          PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, CONNECTION_NOTIFICATION_CHANNEL_ID)
          .setSmallIcon(R.mipmap.icon2024)
          .setContentTitle(i18n(S.WalletConnectionNotifTitle))
          .setContentText(i18n(S.WalletConnectionNotif) % mapOf("sites" to hosts.joinToString(", ")))
          .setOngoing(true)
          .setOnlyAlertOnce(true)
          .setContentIntent(open)
          .build()
        try
        {
            // A started foreground service must call startForeground, even if it is about to stop
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
            running = true
        }
        catch (e: Exception)
        {
            LogIt.info(sourceLoc() + ": cannot run in the foreground: $e")
            stopSelf()
            return START_NOT_STICKY
        }
        if (hosts.isEmpty()) stopSelf()
        // Not restarted by the system if it is killed: the connections are restored when the app starts again (restoreLongPolling)
        return START_NOT_STICKY
    }

    /** Wally was swiped away (out of the recent apps).  See [CLOSE_WALLY_WHEN_SWIPED_AWAY]. */
    override fun onTaskRemoved(rootIntent: Intent?)
    {
        super.onTaskRemoved(rootIntent)
        if (!CLOSE_WALLY_WHEN_SWIPED_AWAY) return
        LogIt.info(sourceLoc() + ": Wally was swiped away: ending it (its connections are kept)")
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Otherwise Android may keep the process (and so all of Wally's state) for a while, and opening Wally again would continue it
        closeAppKeepingConnections()
    }

    override fun onDestroy()
    {
        running = false
        super.onDestroy()
    }
}
