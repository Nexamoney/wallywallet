package info.bitcoinunlimited.www.wally

import androidx.core.app.NotificationCompat
import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Context.CLIPBOARD_SERVICE
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.play.core.review.ReviewException
import com.google.android.play.core.review.ReviewManagerFactory
import info.bitcoinunlimited.www.wally.old.convertOldAccounts
import info.bitcoinunlimited.www.wally.ui.theme.colorError
import info.bitcoinunlimited.www.wally.ui.theme.colorNotice
import info.bitcoinunlimited.www.wally.ui.theme.colorWarning
import io.ktor.client.*
import io.ktor.client.engine.android.*
import io.ktor.client.plugins.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.*
import org.nexa.libnexakotlin.*
import org.nexa.threads.millinow
import java.io.File
import java.io.InputStream
import java.util.zip.Inflater
import kotlin.coroutines.resume

var notificationId = -1
private val LogIt = GetLog("BU.wally.utils_android")

actual fun setInfoNotificationsQuiet(quiet: Boolean)
{
    wallyAndroidApp?.setInfoNotificationsQuiet(quiet)
}

actual fun notify(title: String?, content: String, onlyIfBackground: Boolean, replace: Boolean, informational: Boolean, approve: (() -> Boolean)?): Int
{
    val t = title ?: i18n(S.app_long_name)
    val app = wallyAndroidApp
    if ((app != null) && !app.visible())
    {
        val intent = Intent(wallyAndroidApp, ComposeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_RETURN_TO_PRIOR_APP, true)
        }
        // The app, not an activity: there may be none (backgrounded, or device tests).
        // High priority: it pops up over the app in front (e.g. the browser of a connected site whose request needs the user)
        // Only telling the user something: quiet and grouped (its own notification, whatever [replace] says)
        if (informational) return app.notifyInformational(intent, t, content, app)
        val nid = app.notify(intent, t, content, app, overwrite = if (replace) notificationId else -1, priority = NotificationCompat.PRIORITY_HIGH,
          approve = approve)
        if (!replace) return nid  // its own notification: the replaceable one is left as it is
        notificationId = nid
    }
    return if (replace) notificationId else -1
}

/** Settings' Stop App: end Wally, and forget its connections, so that they are not reconnected when it starts again */
actual fun stopApp()
{
    LogIt.info(sourceLoc() + ": stopping Wally (developer's Stop App)")
    try { wallyApp?.accessHandler?.endAllConnections() } catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot end its connections: $e") }
    endProcess()
}

/**
 * Wally was swiped away (see CLOSE_WALLY_WHEN_SWIPED_AWAY): end it, but keep its connections, so that they reconnect when it starts again
 * (AccessHandler.restoreLongPolling).  Only Stop App forgets them.
 */
fun closeAppKeepingConnections()
{
    LogIt.info(sourceLoc() + ": closing Wally; its connections are kept, to reconnect when it starts again")
    try { wallyApp?.accessHandler?.saveLongPollInfo(true) } catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot save its connections: $e") }
    endProcess()
}

/** Stop the connection service, take Wally out of the recent apps (so it looks closed), and end the process (so it starts afresh) */
private fun endProcess()
{
    wallyAndroidApp?.let { WalletConnectionService.update(it, listOf()) }
    currentActivity?.let { a -> try { a.finishAndRemoveTask() } catch (e: Exception) {} }
    android.os.Process.killProcess(android.os.Process.myPid())
}

actual fun walletConnectionsChanged(hosts: List<String>)
{
    val app = wallyAndroidApp ?: return
    WalletConnectionService.update(app, hosts)
}

actual fun denotify(id: Int): Boolean
{
    if (id == -1) return false
    // Approved from the notification itself (which leaves the request's screen): it stays, to say so, and removes itself after
    if (NotificationApprovals.isApproving(id))
    {
        if (notificationId == id) notificationId = -1
        return true
    }
    NotificationApprovals.forget(id)  // the user dealt with the request some other way
    wallyAndroidApp?.denotify(id)
    if (notificationId == id) notificationId = -1
    return true
}

actual fun makeImageBitmap(imageBytes: ByteArray, width: Int, height: Int, scaleMode: ScaleMode): ImageBitmap?
{
    val imIn = BitmapFactory.decodeByteArray(imageBytes,0, imageBytes.size)
    if (imIn == null) return null
    var newWidth = width
    var newHeight = height
    if ((scaleMode != ScaleMode.DISTORT)&&(imIn.height != 0))
    {
        var ratio = imIn.width.toFloat()/imIn.height.toFloat()

        if (scaleMode == ScaleMode.INSIDE)
        {
            if (ratio < 1.0) newWidth = (height*ratio).toInt()
            else newHeight = (width/ratio).toInt()
        }
        if (scaleMode == ScaleMode.COVER)
        {
            if (ratio < 1.0) newHeight = (width/ratio).toInt()
            else newWidth = (width*ratio).toInt()
        }
    }
    val sbmp = Bitmap.createScaledBitmap(imIn, newWidth, newHeight, true)
    return sbmp.asImageBitmap()
}

/** Each app has its own data directory on this platform already */
actual fun useTestDataDirectory() {}

actual fun convertOldAccounts(): Boolean
{
    return convertOldAccounts(wallyAndroidApp!!)
}

actual fun platformRam():Long?
{
    val appContext:Context? = wallyAndroidApp as? Context //  currentActivity?.applicationContext
    if (appContext!=null)
      {
          val svc = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
          val memInfo = ActivityManager.MemoryInfo()
          svc.getMemoryInfo(memInfo)
          return memInfo.totalMem
      }
    return null
}

actual fun applicationState(): ApplicationState
{
    return ApplicationState(ApplicationState.RunState.ACTIVE)
}

actual fun stackTraceWithout(skipFirst: MutableSet<String>, ignoreFiles: MutableSet<String>?): String
{
    skipFirst.add("stackTraceWithout")
    skipFirst.add("stackTraceWithout\$default")
    val igf = ignoreFiles ?: defaultIgnoreFiles
    val st = Exception().stackTrace.toMutableList()
    while (st.isNotEmpty() && skipFirst.contains(st.first().methodName)) st.removeAt(0)
    st.removeAll { igf.contains(it.fileName) }
    val sb = StringBuilder()
    st.forEach { sb.append(it.toString()).append("\n") }
    return st.toString()
}

/** Gets the ktor http client for this platform */
actual fun GetHttpClient(timeoutInMs: Number): HttpClient = HttpClient(Android) {
    install(HttpTimeout) { requestTimeoutMillis = timeoutInMs.toLong() } // Long timeout because we don't expect a response right away; its a long poll
}

actual fun PlatformHttpClient(block: HttpClientConfig<*>.() -> Unit): HttpClient = HttpClient(Android, block)


/** Get the clipboard.  Platforms that have a clipboard history should return that history, with the primary clip in index 0 */
actual fun getTextClipboard(): List<String>
{
    val c = (appContext() as? android.content.Context) ?: return listOf()
    var myClipboard = c.getSystemService(AppCompatActivity.CLIPBOARD_SERVICE) as ClipboardManager
    var clip = myClipboard.getPrimaryClip()
    val ret = mutableListOf<String>()
    if (clip != null)
    {
        for (i in 0 until clip.itemCount)
        {
            val item = clip?.getItemAt(i)
            item?.text?.toString()?.let { ret.add(it)}
        }
    }
    return ret
}

/** Sets the clipboard, potentially asynchronously. */
actual fun setTextClipboard(msg: String)
{
    val c = (appContext() as? android.content.Context) ?: return
    var clipboard = c.getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
    var clip = ClipData.newPlainText("text", msg)
    clipboard.setPrimaryClip(clip)
}

/** Returns true if this function is called within the UI thread
 * Many platforms have specific restrictions on what can be run within the UI (often the "main") thread.
 */
actual fun isUiThread(): Boolean
{
    val tname = Thread.currentThread().name
    return (tname == "main")
}

actual fun displayAlert(alert: Alert)
{
    val act = currentActivity
    if (act != null)
    {
        act.displayAlert(alert)
    }

}

fun AlertLevel.color(): Color
{
    return when
    {
        level >= AlertLevel.EXCEPTION.level -> colorError
        level >= AlertLevel.ERROR.level -> colorError
        level >= AlertLevel.WARN.level -> colorWarning
        level >= AlertLevel.NOTICE.level -> colorNotice
        level >= AlertLevel.SUCCESS.level -> colorNotice  // (not white: the title is white)
        else -> Color.White
    }
}


val androidPlatformCharacteristics = PlatformCharacteristics(
  target = KotlinTarget.Android,
  hasQrScanner = true,
  hasGallery = true,
  usesMouse = false,
  hasAlert = true,
  hasBack = true,
  hasNativeTitleBar = true,
  spaceConstrained = true,
  landscape = false,
  hasShare = true,
  supportsBackgroundSync = true,
  bottomSystemBarOverlap = if (android.os.Build.VERSION.SDK_INT < 33) 0.dp else 10.dp, // This is overwritten when the view is created and we can check the insets
  hasLinkToNiftyArt = true,
  hasDoneButton = false,
  efficientRepaint = true
)

actual fun platform(): PlatformCharacteristics = androidPlatformCharacteristics

actual fun platformShare(textToShare: String)
{
    val act = currentActivity as? ComposeActivity
    if (act != null)
    {
        act.share(textToShare)
    }
}


/** Access a file from the resource area */
fun readResourceFile(filename: String): InputStream
{
    val nothing = Objectify<Int>(0)

    val loadTries = listOf<()->InputStream> (
      { nothing::class.java.getClassLoader().getResourceAsStream(filename) },
      { File(filename).inputStream() },
    )
    for (i in loadTries)
    {
        try
        {
            val ins = i()
            return ins
        }
        catch (e:Exception)
        {}
    }
    throw FileNotFoundException()
}

actual fun getResourceFile(name: String): BufferedSource
{
    val androidContext = (appContext() as android.content.Context)!!
    var id = androidContext.resources.getIdentifier(name, "raw", androidContext.packageName)
    if (id != 0)
    {
        val f = androidContext.resources.openRawResource(id)
        return f.source().buffer()
    }
    else
    {
        return readResourceFile(name).source().buffer()  // throws FileNotFoundException(name
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable actual fun isImeVisible(): Boolean
{
    val act = currentActivity as? ComposeActivity
    if (act != null) return act.isKeyboardShown()
    return WindowInsets.isImeVisible  // Does not seem to work, but is the "compose" API
}

// Note that changing AndroidManifest.xml android:windowSoftInputMode="stateHidden|adjustPan" to something else will break this
@Composable actual fun getImeHeight(): Dp
{
    val view = LocalView.current
    val insets = ViewCompat.getRootWindowInsets(view)
    var imeHeight = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
    val systemnavbar = insets?.getInsets(WindowInsetsCompat.Type.navigationBars())?.bottom ?: 0
    if (android.os.Build.VERSION.SDK_INT < 35) imeHeight -= systemnavbar
    val density = LocalDensity.current.density
    val height = imeHeight / density
    return if (height < 0)
        0.dp
    else
        (imeHeight / density).dp
}

@Composable actual fun SecureWhileVisible(content: @Composable () -> Unit)
{
    val view = LocalView.current

    DisposableEffect(Unit) {
        val activity = generateSequence(view.context) { context ->
            (context as? ContextWrapper)?.baseContext
        }.filterIsInstance<Activity>()
          .firstOrNull()

        val window = activity?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    content()
}

actual fun openUrl(url: String)
{
    val appContext:Context? = wallyAndroidApp as? Context //  currentActivity?.applicationContext
    if (appContext!=null)
    {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        appContext.startActivity(intent)
    }
}

class GooglePlayInAppReviewManager(private val context: Context) : InAppReviewDelegate
{
    private val manager = ReviewManagerFactory.create(context)

    // Google Play decides whether the review dialog is actually shown and gives no signal either way
    override fun requestInAppReview(): Flow<ReviewCode> = flow {
        val act = currentActivity
        if (act == null)
        {
            emit(ReviewCode.INTERNAL_ERROR)
            return@flow
        }
        val result = suspendCancellableCoroutine<ReviewCode> { cont ->
            manager.requestReviewFlow().addOnCompleteListener { task ->
                if (task.isSuccessful)
                {
                    manager.launchReviewFlow(act, task.result).addOnCompleteListener {
                        if (cont.isActive) cont.resume(ReviewCode.NO_ERROR)
                    }
                }
                else
                {
                    val err = task.exception
                    LogIt.info("In-app review request failed: $err")
                    val code = if (err is ReviewException) ReviewCode.fromCode(err.errorCode) else ReviewCode.INTERNAL_ERROR
                    if (cont.isActive) cont.resume(code)
                }
            }
        }
        emit(result)
    }

    override fun requestInMarketReview() = flow {
        try
        {
            openUrl("market://details?id=${context.packageName}")
        }
        catch (e: Exception)
        {
            LogIt.info("Play Store app not available for review, falling back to web: $e")
            openUrl("https://play.google.com/store/apps/details?id=${context.packageName}")
        }
        emit(ReviewCode.NO_ERROR)
    }
}

actual fun getReviewManager(): InAppReviewDelegate?
{
    val ctxt = (appContext() as? Context) ?: return null
    return GooglePlayInAppReviewManager(ctxt)
}

// Requests in-app review and waits one month to ask again if no review is given.
actual fun requestInAppReview()
{
    val now = millinow()/1000
    val lastReviewRequest = wallyApp?.preferenceDB?.getString(LAST_REVIEW_TIMESTAMP, "0")?.toLong() ?: now
    val oneMonthInSeconds = 30 * 24 * 60 * 60

    if ((now - lastReviewRequest) >= oneMonthInSeconds)
    {
        val mgr = getReviewManager() ?: return
        launch {
            mgr.requestInAppReview().collect {
                if (it != ReviewCode.NO_ERROR) LogIt.info("In-app review result: $it")
            }
        }
        wallyApp?.run { preferenceDB.edit().putString(LAST_REVIEW_TIMESTAMP, now.toString()).commit() }
    }
}

// Fully-qualified alias class names as declared in AndroidManifest.xml.  These must not be derived from
// packageName, which differs from the class namespace in builds with an applicationIdSuffix (e.g. debug).
private const val DEFAULT_ALIAS = "info.bitcoinunlimited.www.wally.ComposeActivityDefault"
private const val MEDITATION_ALIAS = "info.bitcoinunlimited.www.wally.ComposeActivityMeditationCamouflage"

actual fun toggleMeditationCamouflage(enable: Boolean) {
    val context = appContext() as android.content.Context
    val pm = context.packageManager
    val packageName = context.packageName

    val defaultComp = ComponentName(packageName, DEFAULT_ALIAS)
    val meditationComp = ComponentName(packageName, MEDITATION_ALIAS)

    try {
        val targetComp = if (enable) meditationComp else defaultComp
        val otherComp = if (enable) defaultComp else meditationComp

        pm.setComponentEnabledSetting(targetComp, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)

        pm.setComponentEnabledSetting(otherComp, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        NftDocumentsProvider.notifyRootsChanged(context)  // the NFT folder is hidden while camouflaged

        // App restart is required when changing icon
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
        launchIntent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        context.startActivity(launchIntent)

        // If in Activity context, finish current
        (context as? Activity)?.finish()
    } catch (e: Exception) {
        LogIt.error("IconSwitch: Switch failed")
        LogIt.error(e.toString())
        // Optional UI feedback
    }
}