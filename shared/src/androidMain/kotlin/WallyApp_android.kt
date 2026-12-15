// Copyright (c) 2019 Andrew Stone Consulting (qq9wwnuw4eukyh5g34ckg5vk4aaxnvr04vkspyv850)
// Distributed under the MIT software license, see the accompanying file COPYING or http://www.opensource.org/licenses/mit-license.php.

@file:OptIn(ExperimentalUnsignedTypes::class)

package info.bitcoinunlimited.www.wally

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurpleLight
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.*
import androidx.annotation.RawRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.*
import androidx.work.PeriodicWorkRequest.Companion.MIN_PERIODIC_INTERVAL_MILLIS
import org.nexa.libnexakotlin.*
import org.nexa.threads.millinow
import org.nexa.threads.Mutex
import info.bitcoinunlimited.www.wally.ui.views.loadingAnimation
import kotlinx.atomicfu.update
import java.lang.Exception

const val DEBUG_VM = true

const val NORMAL_NOTIFICATION_CHANNEL_ID = "n"
const val PRIORITY_NOTIFICATION_CHANNEL_ID = "p"
/** An older channel of informational notifications: deleted (see INFO_NOTIFICATION_CHANNEL_ID) */
const val OLD_ACTIVITY_NOTIFICATION_CHANNEL_ID = "a"
const val ACTIVITY_NOTIFICATION_GROUP = "wallyActivity"
/**
 * Informational notifications (e.g. a payment made automatically, or a request that could not be done): grouped, and they go away by
 * themselves.  Their channel, "Wally activity", pops them up, or (the "quiet info notifications" setting) keeps them quiet.  Android does not
 * let an app change a channel's importance, so these are two channels, only one of which exists at a time (see setInfoNotificationsQuiet).
 */
const val INFO_NOTIFICATION_CHANNEL_ID = "i"
const val QUIET_INFO_NOTIFICATION_CHANNEL_ID = "q"
/** The summary of the group of informational notifications */
const val ACTIVITY_SUMMARY_NOTIFICATION_ID = 0x7a11e7
/** How long an informational notification stays */
const val ACTIVITY_NOTIFICATION_TIMEOUT_MS = INFO_NOTIFICATION_TIMEOUT_MS
const val BACKGROUND_PERIOD_MSEC = MIN_PERIODIC_INTERVAL_MILLIS

private val LogIt = GetLog("BU.wally.app")

val SupportedBlockchains =
    mapOf(
      "NEXA" to ChainSelector.NEXA,
      "BCH (Bitcoin Cash)" to ChainSelector.BCH,
      "TNEX (Testnet Nexa)" to ChainSelector.NEXATESTNET,
      "RNEX (Regtest Nexa)" to ChainSelector.NEXAREGTEST,
      "TBCH (Bitcoin Cash)" to ChainSelector.BCHTESTNET,
      "RBCH (Bitcoin Cash)" to ChainSelector.BCHREGTEST
    )

val ChainSelectorToSupportedBlockchains = SupportedBlockchains.entries.associate { (k, v) -> v to k }

// What is the default wallet and blockchain to use for most functions (like identity)
val PRIMARY_CRYPTO = if (REG_TEST_ONLY) ChainSelector.NEXAREGTEST else ChainSelector.NEXA

var wallyAndroidApp: WallyApp? = null


actual fun platformNotification(message:String, title: String?, onclickUrl:String?, severity: AlertLevel)
{
    when (severity)
    {
        AlertLevel.CLEAR ->
        {
            // TODO remove the notification
        }
        AlertLevel.SUCCESS ->
        {
            if (title != null) displaySuccess(title, message)
            else displaySuccess(message)
        }
        AlertLevel.NOTICE ->
        {
            if (title != null) displayNotice(title, message)
            else displayNotice(message)
        }
        AlertLevel.WARN ->
        {
            if (title != null) displayWarning(title, message)
            else displayWarning(message)
        }
        AlertLevel.ERROR, AlertLevel.EXCEPTION ->
        {
            if (title != null) displayError(title, message)
            else displayError(message)
        }
    }

    // TODO actually use platform level notifications
}

fun loadTextResource(@RawRes resId: Int):String?
{
    val androidContext = (appContext() as android.content.Context)
    val strs = androidContext.resources.openRawResource(resId).readBytes()
    if (strs.size == 0) return null
    else return strs.decodeUtf8()
}

/** Load all graphics resources (images, animations, etc) */
fun initializeGraphicsResources()
{
    launch {
        // loadingAnimation = loadTextResource("loading_animation.json")
        loadingAnimation = loadTextResource(R.raw.loading_animation)
    }
}

val backgroundLock = Mutex("background")
var backgroundCount = 0

class BackgroundSync(appContext: Context, workerParams: WorkerParameters): Worker(appContext, workerParams)
{
    var cancelled = false
    override fun doWork(): Result
    {
        if (backgroundOnly == false) return Result.success()
        val skip = backgroundLock.lock {
            if (backgroundCount > 0) true
            else
            {
                initializeLibNexa()
                backgroundCount++
                false
            }
        }
        if (skip) return Result.retry()
        LogIt.info("Starting background work")
        backgroundSync {}
        backgroundLock.lock { backgroundCount-- }
        if (cancelled) return Result.retry()
        return Result.success()
    }

    override fun onStopped()
    {
        LogIt.info("Cancelled background work")
        cancelled = true
        // program will be unloaded, we don't actually want to stop syncing until then, so not going to call
        // cancelBackgroundSync()
        super.onStopped()
    }
}

class ScreenStateReceiver : BroadcastReceiver()
{
    var lastScreenOffTime = millinow()
    override fun onReceive(context: Context, intent: Intent)
    {
        when (intent.action)
        {
            Intent.ACTION_SCREEN_OFF -> {
                lastScreenOffTime = millinow()
            }
            Intent.ACTION_SCREEN_ON -> {
                if (millinow() - lastScreenOffTime > LOCK_IF_SCREEN_OFF_FOR_MILLIS)
                {
                    lastScreenOffTime = millinow()
                    wallyApp?.lockAccounts()
                }
            }
        }
    }
}

class WallyApp : Application.ActivityLifecycleCallbacks, Application()
{
    init
    {
        RinsufficentBalance = S.insufficentBalance
        RbadWalletImplementation = S.badWalletImplementation
        RdataMissing = S.PaymentDataMissing
        RwalletAndAddressIncompatible = S.chainIncompatibleWithAddress
        RnotSupported = S.notSupported
        Rexpired = S.expired
        RsendMoreThanBalance = S.sendMoreThanBalance
        RbadAddress = S.badAddress
        RblankAddress = S.blankAddress
        RblockNotForthcoming = S.blockNotForthcoming
        RheadersNotForthcoming = S.headersNotForthcoming
        RbadTransaction = S.badTransaction
        RfeeExceedsFlatMax = S.feeExceedsFlatMax
        RexcessiveFee = S.excessiveFee
        Rbip70NoAmount = S.badAmount
        RdeductedFeeLargerThanSendAmount = S.deductedFeeLargerThanSendAmount
        RwalletDisconnectedFromBlockchain = S.walletDisconnectedFromBlockchain
        RsendDust = S.sendDustError
        RnoNodes = S.NoNodes
        RbadCryptoCode = S.badCryptoCode
        RneedNonexistentAuthority = S.needNonexistentAuthority
        RwalletAddressMissing = S.badAddress
        RunknownCryptoCurrency = S.unknownCryptoCurrency
        RsendMoreTokensThanBalance = S.sendMoreTokensThanBalance
    }

    companion object
    {
        init
        {
            //System.loadLibrary("native-lib")
            System.loadLibrary("nexalight")
            initializeLibNexa()
            org.nexa.libnexakotlin.contracts.initializeTimeLockVaultLibrary()
        }
    }

    fun runningTest(): Boolean
    {
        return try
        {
            Class.forName("androidx.test.platform.app.InstrumentationRegistry")
            true
        }
        catch (e: ClassNotFoundException)
        {
            false
        }
        catch (e: Exception)
        {
            false
        }
    }


    var commonApp = CommonApp(runningTest())
    init
    {
        if (runningTest())
        {
            LogIt.warning(sourceLoc()+": NOTE, App launched in test mode!")
        }
        wallyApp = commonApp
    }

    // Current notification ID
    var notifId = 0

    // Track notifications
    val notifs: MutableList<Triple<Int, PendingIntent, Intent>> = mutableListOf()

    /** Activity stacks don't quite work.  If task A uses an implicit intent launches a child wally activity, then finish() returns to A
     * if wally wasn't previously running.  But if wally was currently running, it returns to wally's Main activity.
     * Since the implicit activity wasn't launched for result, we can't return an indicator that wally main should finish().
     * Whenever wally resumes, if finishParent > 0, it will immediately finish. */
    var finishParent = 0
    /** used to determine whether this app is backgrounded or not */
    var activityCount = 0
    /** when was this app left */
    var appDefocusedAtTime = millinow()
    val screenState = ScreenStateReceiver()

    private fun notificationManager0(c: Context): NotificationManager = c.getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    /** The "quiet info notifications" setting (read directly: this is needed before the app's preferences are loaded) */
    private fun infoNotificationsQuiet(): Boolean =
      getSharedPreferences(TEST_PREF + PREFERENCE_FILE_NAME, MODE_PRIVATE).getBoolean(QUIET_INFO_NOTIFICATIONS_PREF, false)

    /** The channel of informational notifications: the quiet one, or the one that pops them up (see INFO_NOTIFICATION_CHANNEL_ID) */
    private fun infoChannelId(): String = if (infoNotificationsQuiet()) QUIET_INFO_NOTIFICATION_CHANNEL_ID else INFO_NOTIFICATION_CHANNEL_ID

    /** Informational notifications are [quiet], or pop up: make that channel ("Wally activity"), and delete the other */
    fun setInfoNotificationsQuiet(quiet: Boolean)
    {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = notificationManager0(this)
        nm.deleteNotificationChannel(if (quiet) INFO_NOTIFICATION_CHANNEL_ID else QUIET_INFO_NOTIFICATION_CHANNEL_ID)
        nm.createNotificationChannel(NotificationChannel(if (quiet) QUIET_INFO_NOTIFICATION_CHANNEL_ID else INFO_NOTIFICATION_CHANNEL_ID, "Wally activity",
          if (quiet) NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Requests Wally approved automatically (such as payments), and ones it could not do"
        })
    }

    private fun createNotificationChannel()
    {
        // Create the NotificationChannel, but only on API 26+ because
        // the NotificationChannel class is new and not in the support library
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        {
            val name = "Wally Wallet" //getString(R.string.channel_name)
            val descriptionText = "Wally Wallet Notifications" // getString(R.string.channel_description)
            val importance = NotificationManager.IMPORTANCE_DEFAULT
            val channel = NotificationChannel(NORMAL_NOTIFICATION_CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            // Requests that need the user: they pop up over the screen.  (Named before the translations load, as the others are.)
            val channelp = NotificationChannel(PRIORITY_NOTIFICATION_CHANNEL_ID, "Requests needing your approval", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "A site asks for a payment, a signature, or information, and Wally needs you to approve it"
            }
            // What Wally did, for your information: requests it approved automatically (such as payments), and ones it could not do
            notificationManager0(this).deleteNotificationChannel(OLD_ACTIVITY_NOTIFICATION_CHANNEL_ID)
            setInfoNotificationsQuiet(infoNotificationsQuiet())
            // Register the channel with the system
            val notificationManager: NotificationManager =
              applicationContext.getSystemService(NOTIFICATION_SERVICE) as NotificationManager

            notificationManager.createNotificationChannel(channel)
            notificationManager.createNotificationChannel(channelp)
            // The ongoing notification while connected to sites (see WalletConnectionService): quiet
            notificationManager.createNotificationChannel(NotificationChannel(CONNECTION_NOTIFICATION_CHANNEL_ID, "Wally Wallet connections",  // (like the others, named before the translations load)
              NotificationManager.IMPORTANCE_LOW))
        }
    }

    // Called when the application is starting, before any other application objects have been created.
    // Overriding this method is totally optional!
    override fun onCreate()
    {
        LogIt.info(sourceLoc() + ": ------------  WALLY APP CREATED  ---------------")
        val files: Array<String> = fileList()
        LogIt.info(sourceLoc() +" App Files ${files.joinToString(", ")}")

        val dbs: Array<String> = databaseList()
        LogIt.info(sourceLoc() +" Databases ${dbs.joinToString(", ")}")

        if (DEBUG_VM)
        {
            StrictMode.setVmPolicy(StrictMode.VmPolicy.Builder().detectLeakedClosableObjects().detectActivityLeaks()
              .penaltyLog().build()  // .penaltyDeath()
            )
        }

        super.onCreate()
        registerActivityLifecycleCallbacks(this)

        // Add the Wally Wallet server to our list of Electrum/Rostrum connection points
        nexaElectrum.update { listOf(IpPort("rostrum.wallywallet.org", DEFAULT_NEXA_TCP_ELECTRUM_PORT)) + it }

        createNotificationChannel()
        registerReceiver(screenState, IntentFilter(Intent.ACTION_SCREEN_ON))
        registerReceiver(screenState, IntentFilter(Intent.ACTION_SCREEN_OFF))

        appResources = getResources()
        displayMetrics = getResources().getDisplayMetrics()
        val locales = resources.configuration.locales
        var localeSet = false
        for (idx in 0 until locales.size())
        {
            val loc = locales[idx]
            LogIt.info("Locale: ${loc.language} ${loc.country}")
            if (setLocale(loc.language, loc.country))
            {
                localeSet = true
                break
            }
        }
        // If I do not have any translations for their locales then default to english
        if (!localeSet) setLocale("en","US")
        wallyAndroidApp = this
        commonApp.onCreate()
    }

    // Called by the system when the device configuration changes while your component is running.
    // Overriding this method is totally optional!
    override fun onConfigurationChanged(newConfig: Configuration)
    {
        super.onConfigurationChanged(newConfig)
    }

    // This is called when the overall system is running low on memory,
    // and would like actively running processes to tighten their belts.
    // Overriding this method is totally optional!
    override fun onLowMemory()
    {
        super.onLowMemory()
    }

    /** Returns true is this app is visible on the screen
     * (not background, not locked screen)
     * */
    fun visible(): Boolean
    {
        return (activityCount > 0)
    }

    /* Remove a notification */
    fun denotify(id: Int)
    {
        notifs.removeIf { it.first == id }  // clear out our local record of this intent
        requestNotifs.remove(id)
        with(NotificationManagerCompat.from(this))
        {
            cancel(id)
        }
    }

    /**
     * A notification that only tells the user something ([title], [content]): it pops up (unless the "quiet info notifications" setting is
     * on), is in the "Wally activity" group, and goes away by itself.  It has no buttons or color (those mark a request that needs the user).
     * Tapping it opens Wally ([intent]).
     */
    fun notifyInformational(intent: Intent, title: String, content: String, context: Context): Int
    {
        val nid = notifId++
        intent.putExtra(NOTIFICATION_ID_EXTRA, nid)
        val pendingIntent = PendingIntent.getActivity(context, nid, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val quiet = infoNotificationsQuiet()
        val n = NotificationCompat.Builder(context, infoChannelId())
          .setSmallIcon(R.mipmap.icon2024)
          .setContentTitle(title)
          .setContentText(content)
          .setStyle(NotificationCompat.BigTextStyle().bigText(content))
          .setPriority(if (quiet) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
          .setCategory(NotificationCompat.CATEGORY_STATUS)
          .setSilent(quiet)
          .setGroup(ACTIVITY_NOTIFICATION_GROUP)
          .setTimeoutAfter(ACTIVITY_NOTIFICATION_TIMEOUT_MS)
          .setContentIntent(pendingIntent)
          .setAutoCancel(true)
          .build()
        // The group's summary, which Android shows when it bundles them
        val summary = NotificationCompat.Builder(context, infoChannelId())
          .setSmallIcon(R.mipmap.icon2024)
          .setContentTitle(i18n(S.NotifActivityGroup))
          .setPriority(NotificationCompat.PRIORITY_LOW)
          .setSilent(true)
          .setGroup(ACTIVITY_NOTIFICATION_GROUP)
          .setGroupSummary(true)
          .setTimeoutAfter(ACTIVITY_NOTIFICATION_TIMEOUT_MS)
          .setAutoCancel(true)
          .build()
        try
        {
            with(NotificationManagerCompat.from(this))
            {
                notify(nid, n)
                notify(ACTIVITY_SUMMARY_NOTIFICATION_ID, summary)
            }
        }
        catch (e: SecurityException) { }  // We don't have permission to send notifications
        return nid
    }

    /**
     * The views of a notification of a request that needs the user: [title] and [content] on the left, and on the right its Approve button
     * (a checkmark: [approve], if not null).  Tapping the rest opens Wally, to review the request.  [lines]: how many lines of [content] it shows.
     */
    private fun requestViews(title: String, content: String, approve: PendingIntent?, lines: Int): RemoteViews
    {
        val v = RemoteViews(packageName, R.layout.notification_request)
        v.setTextViewText(R.id.notifTitle, title)
        v.setTextViewText(R.id.notifText, content)
        v.setInt(R.id.notifText, "setMaxLines", lines)
        v.setContentDescription(R.id.notifApprove, i18n(S.NotifApprove))
        if (approve != null) v.setOnClickPendingIntent(R.id.notifApprove, approve)
        else v.setViewVisibility(R.id.notifApprove, View.GONE)
        return v
    }

    /** Each shown request notification's priority and tap action, by id: to update it (see showApproved) with nothing else changed */
    private val requestNotifs = mutableMapOf<Int, Pair<Int, PendingIntent>>()

    /**
     * The user approved the request of notification [nid] ([title], [content]) from it: say so in the same notification right away ("Request"
     * in its title becomes "Accepted", and its checkmark goes; everything else stays the same, so that it is updated, not replaced).
     * Returns false if it is not one of this Wally's request notifications.  See [dismissApproved].
     */
    fun showApproved(nid: Int, title: String, content: String): Boolean
    {
        val accepted = acceptedNotificationTitle(title)
        val (priority, tap) = requestNotifs[nid] ?: return false
        try { NotificationManagerCompat.from(this).notify(nid, requestNotification(this, priority, accepted, content, tap, null).build()) }
        catch (e: SecurityException) { }
        return true
    }

    /** Remove notification [nid], whose request was approved from it (see [showApproved]), [afterMs] from now */
    fun dismissApproved(nid: Int, afterMs: Long)
    {
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            NotificationManagerCompat.from(this).cancel(nid)
            requestNotifs.remove(nid)
            NotificationApprovals.done(nid)
        }, afterMs)
    }

    /**
     * A notification of a request that needs the user ([title], [content]): tapping it opens Wally ([tap]), and on the right is its
     * Approve checkmark ([approve], if not null).
     */
    private fun requestNotification(context: Context, priority: Int, title: String, content: String, tap: PendingIntent, approve: PendingIntent?): NotificationCompat.Builder =
      NotificationCompat.Builder(context, if (priority == NotificationCompat.PRIORITY_DEFAULT) NORMAL_NOTIFICATION_CHANNEL_ID else PRIORITY_NOTIFICATION_CHANNEL_ID)
        .setSmallIcon(R.mipmap.icon2024)
        .setContentTitle(title)
        .setContentText(content)
        .setPriority(priority)
        .setContentIntent(tap)
        .setAutoCancel(true)
        .setStyle(NotificationCompat.DecoratedCustomViewStyle())
        .setCustomContentView(requestViews(title, content, approve, 2))
        .setCustomHeadsUpContentView(requestViews(title, content, approve, 2))
        .setCustomBigContentView(requestViews(title, content, approve, 8))
        .setCategory(NotificationCompat.CATEGORY_REMINDER)
        // Updating it (e.g. to say it was accepted) does not sound or pop up again
        .setOnlyAlertOnce(true)
        // Light Wally purple marks a request that needs the user (informational ones have no color)
        .setColor(wallyPurpleLight.toArgb())

    /** Create a notification of a pending intent */
    fun notify(intent: Intent, title: String, content: String, context: Context, actionRequired: Boolean = true, overwrite: Int = -1,
      priority: Int = NotificationCompat.PRIORITY_DEFAULT, approve: (() -> Boolean)? = null): Int
    {
        // Save the notification id into the Intent so we can remove it when needed
        val nid = if (overwrite == -1) notifId++ else overwrite  // reminder: this is a post-increment!
        intent.putExtra("wallyNotificationId", nid)

        // UPDATE_CURRENT: a notification id is reused, and without it Android would give back the earlier PendingIntent, with its old extras
        val pendingIntent = PendingIntent.getActivity(context, nid, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        var builder = NotificationCompat.Builder(context, if (priority == NotificationCompat.PRIORITY_DEFAULT) NORMAL_NOTIFICATION_CHANNEL_ID else PRIORITY_NOTIFICATION_CHANNEL_ID)
          //.setSmallIcon(R.drawable.ic_notifications_black_24dp)
          .setSmallIcon(R.mipmap.icon2024)
          .setContentTitle(title)
          .setContentText(content)
          // Expanded, the whole text is shown (e.g. a full address), not cut off with an ellipsis
          .setStyle(NotificationCompat.BigTextStyle().bigText(content))
          .setPriority(priority)
          .setContentIntent(pendingIntent)
          .setAutoCancel(true)
        if (actionRequired)
        {
            // It needs the user: an Approve checkmark on the right (if it can be approved without opening Wally); tapping it otherwise opens Wally
            val approveIntent = if (approve == null) null else
            {
                NotificationApprovals.register(nid, approve)
                val i = Intent(context, NotificationActionReceiver::class.java).setAction(NOTIFICATION_APPROVE_ACTION).putExtra(NOTIFICATION_ID_EXTRA, nid)
                  .putExtra(NOTIFICATION_TITLE_EXTRA, title).putExtra(NOTIFICATION_TEXT_EXTRA, content)
                PendingIntent.getBroadcast(context, nid, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            if (approve == null) NotificationApprovals.forget(nid)  // (a reused id's earlier approval)
            builder = requestNotification(context, priority, title, content, pendingIntent, approveIntent)
            requestNotifs[nid] = Pair(priority, pendingIntent)
        }

        notifs.add(Triple(nid,pendingIntent, intent))
        with(NotificationManagerCompat.from(this))
        {
            try
            {
                notify(nid, builder.build())
            }
            catch(e:SecurityException)
            {
                // We don't have permission to send notifications
            }
            return nid
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?)
    {
        LogIt.info("${sourceLoc()}: CBActivity ${activity.title} created at ${millinow()}")
    }

    override fun onActivityStarted(activity: Activity)
    {
        LogIt.info("${sourceLoc()}: CBActivity ${activity.title} started at ${millinow()}")
        activityCount++
    }

    override fun onActivityResumed(activity: Activity)
    {
        LogIt.info("${sourceLoc()}: CBActivity ${activity.title} resumed at ${millinow()}")
        for (b in blockchains.values)
        {
            b.net.setPenaltyMoratorium()
        }
    }
    override fun onActivityPostResumed(activity: Activity)
    {
    }

    override fun onActivityPaused(activity: Activity)
    {
        LogIt.info("${sourceLoc()}: CBActivity ${activity.title} paused at ${millinow()}")
    }

    override fun onActivityStopped(activity: Activity)
    {
        LogIt.info("${sourceLoc()}: CBActivity ${activity.title} stopped at ${millinow()}")
        activityCount--
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle)
    {
    }

    override fun onActivityDestroyed(activity: Activity)
    {
    }

}