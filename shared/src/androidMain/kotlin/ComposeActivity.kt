package info.bitcoinunlimited.www.wally

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import kotlinx.coroutines.delay
import android.content.pm.PackageManager
import android.os.Build
import android.view.Menu
import android.view.MenuInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.core.content.FileProvider
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.work.*
import info.bitcoinunlimited.www.wally.ui.*
import info.bitcoinunlimited.www.wally.ui.theme.BaseBkg
import info.bitcoinunlimited.www.wally.ui.views.UnlockViewModel
import org.nexa.libnexakotlin.GetLog
import org.nexa.libnexakotlin.logThreadException
import org.nexa.libnexakotlin.rem
import org.nexa.libnexakotlin.runningTheTests
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toJavaDuration
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

private val LogIt = GetLog("BU.wally.ComposeActivity")

actual fun ImageQrCode(imageParsed: (String?)->Unit): Boolean
{
    val ca = currentActivity
    (ca as ComposeActivity?)?.ImageQrCode(imageParsed)
    return true
}

var lastHandledIntent = ""

class ComposeActivity: CommonActivity()
{
    // var dynOrStaticOrientation: Int = -1  // Used to remember the screen orientation when temporarily disabling int
    // var scanDoneFn: ((String)->Unit)? = null
    var imageParsedFn: ((String?)->Unit)? = null
    /** Do this once we get file read permissions */
    var doOnMediaReadPerms: (() -> Unit)? = null
    /** Do this once we get file read permissions */
    var doOnFileReadPerms: (() -> Unit)? = null

    var unlockViewModel: UnlockViewModel? = null

    private lateinit var pickMediaLauncher: ActivityResultLauncher<PickVisualMediaRequest>

    /** padding in px needed by the compose content. */
    private val contentPadding = MutableStateFlow(Insets.NONE)

    @Composable
    private fun PaddedUiRoot()
    {
        val pad = contentPadding.collectAsState().value
        val systemPadding = WindowInsets(pxToDp(pad.left), pxToDp(pad.top), pxToDp(pad.right), pxToDp(pad.bottom))

        // systemPadding already handles the bars, so consume the insets to prevent double padding.
        // only the wallet ui consumes them, the camouflage still needs the original insets.
        UiRoot(Modifier.consumeWindowInsets(WindowInsets.safeDrawing), systemPadding, unlockViewModel!!)
    }

    /**
     * measures the space needed to keep the content clear of the system bars and action bar.
     * uses the actual view positions instead of hardcoded offsets for different android versions.
     */
    private fun measureContentPadding(content: View, actionBar: View?): Insets
    {
        val insets = ViewCompat.getRootWindowInsets(content) ?: return contentPadding.value
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
        val loc = IntArray(2)

        // getLocationInWindow includes the adjustPan offset, unlike the insets and rootView.height.
        // remove the offset here so it doesn't affect the padding when the keyboard is open.
        content.rootView.getLocationInWindow(loc)
        val pan = loc[1]

        content.getLocationInWindow(loc)
        val contentTop = loc[1] - pan
        val contentBottom = contentTop + content.height

        // use the action bar when visible, otherwise use the status bar
        var coveredTop = bars.top
        if (actionBar != null && actionBar.isShown)
        {
            actionBar.getLocationInWindow(loc)
            coveredTop = maxOf(coveredTop, loc[1] - pan + actionBar.height)
        }
        val coveredBottom = content.rootView.height - bars.bottom

        return Insets.of(bars.left, maxOf(0, coveredTop - contentTop), bars.right, maxOf(0, contentBottom - coveredBottom))
    }

    fun ImageQrCode(imageParsed: (String?) -> Unit)
    {
        imageParsedFn = imageParsed

        pickMediaLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        /*
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pickMediaLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } else {
            // Handle fallback for older Android versions
            onReadMediaPermissionGrantedLegacy {
                val intent = Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                startActivityForResult(intent, IMAGE_RESULT)
            }
        }
         */
    }

    /** this handles the result of variety of launched subactivities including:
     * a QR code scan.  We want to accept QR codes of any different format and "do what I mean" based on the QR code's contents
     * an image selection (presumably its a QR code)
     * an identity or trickle pay activity completion
     * This is a legacy callback for Android 12 and below.
     * */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?)
    {
        super.onActivityResult(requestCode, resultCode, data)
        // Gallery Image selection (presumably a QR code)
        if (requestCode == IMAGE_RESULT)
        {
            if (resultCode == Activity.RESULT_OK)
            {
                var im = data?.data
                // LogIt.info(sourceLoc() + ": Parse QR from image: " + im)
                if (im != null)
                {
                    val resolver = applicationContext.contentResolver
                    //resolver.openFileDescriptor(im, "r").use { pfd ->
                    resolver.openInputStream(im).use { s ->
                        if (s == null)  displayError(S.badImageQR)
                        else
                        {
                            try
                            {
                                val qrdata = readQRcode(s)
                                displayNotice(R.string.goodQR, qrdata)
                                imageParsedFn?.let { it(qrdata) }
                            }
                            catch (e: com.google.zxing.NotFoundException)
                            {
                                LogIt.info("QR code not found in image: ${e.message}")
                                displayError(R.string.badImageQR, R.string.badImageQRhelp)
                            }
                            catch(e: Exception)
                            {
                                displayException(R.string.badImageQR, e)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray)
    {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode)
        {
            READ_FILES_PERMISSION_RESULT ->
            {
                // If request is cancelled, the result arrays are empty.
                if ((grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED))
                {
                    doOnFileReadPerms?.invoke()
                }
                else
                {
                    laterUI {
                        delay(1000)
                        displayError(R.string.NoPermission, i18n(R.string.NoPermissionDetails) % mapOf("perm" to "Read external storage"))
                    }
                }
                return
            }
            /*
            READ_MEDIA_IMAGES_RESULT ->
            {
                // If request is cancelled, the result arrays are empty.
                if ((grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED))
                {
                    doOnMediaReadPerms?.invoke()
                }
                else
                {
                    laterUI {
                        delay(1000)
                        displayError(R.string.NoPermission, i18n(R.string.NoPermissionDetails) % mapOf("perm" to "Read media images"))
                    }
                }
                return
            }

             */
            // Add other 'when' lines to check for other permissions this app might request.
            else ->
            {
                // Ignore all other requests.
            }
        }

    }

    /** Inflate the options menu */
    override fun onCreateOptionsMenu(menu: Menu): Boolean
    {
        val inflater: MenuInflater = menuInflater
        inflater.inflate(R.menu.options_menu, menu)

        val settingsItem = menu.findItem(R.id.settings)
        settingsItem.setOnMenuItemClickListener {
            // Clicking this settings icon while in settings screen was causing the back button to navigate to settings...
            if(nav.currentScreen.value != ScreenId.Settings)
                nav.go(ScreenId.Settings)
            true
        }
        val shareItem = menu.findItem(R.id.menu_item_share)
        shareItem.setOnMenuItemClickListener {
            onShareButton()
            true
        }
        val unlockItem = menu.findItem(R.id.unlock)
        unlockItem.setOnMenuItemClickListener {
            unlockViewModel?.toggleUnlockDialog()
            true
        }

        return super.onCreateOptionsMenu(menu)
    }

    override fun onResume()
    {
        super.onResume()
        // Sets the top/bottom icons to dark for meditation camouflage with white system bars
        val meditationCamouflage = camouflage.value == Camouflage.Meditation && camouflageTemp.value == Camouflage.Meditation
        if (meditationCamouflage)
        {
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = true
                isAppearanceLightNavigationBars = true
            }
        }
    }

    /** A link or request sent to Wally while it is running (it is singleTask): handled as one that launches it is (see handleIntent) */
    override fun onNewIntent(intent: Intent)
    {
        // Not CommonActivity's: it only pastes the intent's data, so going back would not return to the app that sent it
        setIntent(intent)
        handleIntent(intent, coldStart = false)
    }

    /**
     * Handle the intent that launched Wally ([coldStart]) or was sent to it while running.  A request from another app (a tdpp, identity
     * or payment URI, or a link to Wally) opens its screen with a [ScreenId.None] beneath it: going back past it (cancelling) returns to that
     * app, through the None's depart function (see ScreenNav.back).  So does finishing the request.  An intent from one of Wally's
     * notifications makes going back from the main screen return to the app that was in front (see returnToPriorAppIfNotified).
     */
    fun handleIntent(intent: Intent, coldStart: Boolean)
    {
        returnToPriorAppIfNotified(intent)
        val intentDataStr = intent.data.toString()  // Save the intent data string in case the app clears it later
        // Grab the intent if we haven't already marked it as handled (a recreated activity is given the intent that launched it again).
        // One sent while running is always new, even if it is the same as the last (e.g. a request tried again after cancelling it).
        val tmp = com.eygraber.uri.Uri.parseOrNull(intent.toUri(0))
        val intentUri = if (!coldStart || (intentDataStr != lastHandledIntent)) tmp else null

        LogIt.info("Launched by referrer:  $referrer")
        val caller = callingActivity
        LogIt.info("Launched by activity:  $caller")
        val callerPkg = callingPackage
        val intentReturnsData = if (caller == null) false
        else // if the caller launched with the intention of getting data back, caller should be non-null
        {
            LogIt.info("Launched by a specific caller:  $caller $callerPkg\nfor data so data will be returned in the intent rather than posted.")
            true
        }
        var returnToLaunchingApp = true  // by default if an app launched us, we'll assume we want to go back to it
        if (referrer != null)
        {
            // The user probably just popped up the camera to do a scan; they don't want to go back there.
            if (referrer.toString().contains("camera")) returnToLaunchingApp = false
        }

        LogIt.info("Launched by intent URI: ${intent.toUri(0)}  intent: $intent  (${if (coldStart) "launch" else "while running"})")
        LogIt.info("Last handled: ${lastHandledIntent}")
        val scheme = intentUri?.scheme?.lowercase()
        if (intentUri == null) return

        /** The request's screen is about to open: put the None that returns to the launching app (running [cancel]) beneath it */
        fun startRequest(cancel: () -> Unit)
        {
            // Launched: nothing to keep, so the None is the first screen.  Running: keep the screen the user was on beneath it.
            if (coldStart || (nav.currentScreen.value == ScreenId.Splash)) nav.reset(ScreenId.None) else nav.go(ScreenId.None)
            nav.onDepart { if (it == ScreenNav.Direction.LEAVING) cancel() }
        }

        /** The request is done: reply to the launching app with [uriBack] and [data] and go back to it */
        fun finishRequest(uriBack: String, data: String, worked: Boolean?)
        {
            lastHandledIntent = intentDataStr
            setIntent(null)  // done handling this
            val result = Intent()
            result.putExtra("body", data)  // This data would be in the http POST body which is why its called body
            result.data = android.net.Uri.parse(uriBack)
            nav.forgetPriorApp()  // its None (and its cancel) is not wanted any more
            nav.reset(ScreenId.Home)
            // An unsupported request (e.g. an NFT Data File Request, spec dpp.md) says so with its own result code
            val unsupported = com.eygraber.uri.Uri.parseOrNull(uriBack)?.getQueryParameter("resultcode") == NFT_DATA_UNSUPPORTED.toString()
            if (unsupported) setResult(NFT_DATA_UNSUPPORTED, result)
            else if (worked == false) setResult(Activity.RESULT_CANCELED, result) else setResult(Activity.RESULT_OK, result)
            if (returnToLaunchingApp) finish()
        }

        // If there's an incoming intent, go handle it don't pop the app up normally
        if ((scheme == TDPP_URI_SCHEME) || (scheme == IDENTITY_URI_SCHEME))
        {
            // There is no reason for a local app to ask for the clipboard other then to hide its own clipboard use
            if (intentUri.getQueryParameter("info")?.lowercase() == "clipboard")
            {
                lastHandledIntent = intentDataStr
                setIntent(null)  // done handling this
                setResult(Activity.RESULT_CANCELED, intent)
                if (returnToLaunchingApp) finish()
            }
            // NFT data files do not fit in an intent's reply (Binder limits it to about 1MB), so this request is not supported over
            // intents (spec dpp.md, NFT Data File Request): local apps read the files from NftDocumentsProvider instead
            else if (intentUri.getQueryParameter("info")?.lowercase() == NFT_DATA_INFO)
            {
                lastHandledIntent = intentDataStr
                setIntent(null)  // done handling this
                val result = Intent()
                result.data = android.net.Uri.parse(nftDataUnsupportedReply(intentUri))
                result.putExtra("body", "")
                setResult(NFT_DATA_UNSUPPORTED, result)
                if (returnToLaunchingApp) finish()
            }
            else
            {
                startRequest {
                    lastHandledIntent = intentDataStr
                    setResult(Activity.RESULT_CANCELED, intent)
                    setIntent(null)  // done handling this
                    if (returnToLaunchingApp) finish()
                }
                // Now handle the request (which should set the screen to something)
                wallyApp!!.handlePaste(intent.toUri(0), !intentReturnsData) { uriBack, data, worked -> finishRequest(uriBack, data, worked) }
            }
        }
        // If a monetary transfer was requested
        else if ((scheme == "nexa") || (scheme == "nexatest") || (scheme == "nexareg"))
        {
            startRequest {
                lastHandledIntent = intentDataStr
                setIntent(null)  // done handling this
                setResult(Activity.RESULT_CANCELED, Intent())
                if (returnToLaunchingApp) finish()
            }
            wallyApp!!.handlePaste(intent.toUri(0), !intentReturnsData) { uriBack, data, worked -> finishRequest(uriBack, data, worked) }
        }
        else if ((scheme == "http") || (scheme == "https"))  // Deep link
        {
            startRequest {
                lastHandledIntent = intentDataStr
                setIntent(null)  // done handling this
                nav.reset(ScreenId.Home)
                setResult(Activity.RESULT_CANCELED, intent)
                if (returnToLaunchingApp) finish()
            }
            // We need to open the accounts, etc before we can process a paste intent so add this to the whenReady queue.
            wallyApp!!.runWhenReady {
                // Now handle the request (which should set the screen to something)
                wallyApp!!.handlePaste(intent.toUri(0), !intentReturnsData) { uriBack, data, worked -> finishRequest(uriBack, data, worked) }
            }
        }
        // Anything else is pasted, as before (e.g. an address)
        else if (!coldStart) intent.dataString?.let { wallyApp?.handlePaste(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?)
    {
        super.onCreate(savedInstanceState)
        // use edge-to-edge on all android versions. please refer to this https://gitlab.com/wallywallet/wallet/-/work_items/669.
        // android 15+ ignores window.statusBarColor, so we need to keep the bars transparent and draw behind them.
        // this must run after super.onCreate because the splash screen changes the theme there.
        enableEdgeToEdge(
          statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
          navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        // meditation camouflage has white bars so it needs dark icons, everything else is purple with light icons
        camouflageTemp.onEach {
            val lightBars = it == Camouflage.Meditation && camouflage.value == Camouflage.Meditation
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = lightBars
                isAppearanceLightNavigationBars = lightBars
            }
        }.launchIn(lifecycleScope)

        val decorView: View = getWindow().getDecorView()
        decorView.setBackgroundColor(BaseBkg.value.toInt())
        backgroundOnly = false
        unlockViewModel = UnlockViewModel(wallyApp!!.focusedAccount)

        onBackPressedDispatcher.addCallback(object: OnBackPressedCallback(true) {
            override fun handleOnBackPressed()
            {
                try
                {
                    if (nav.currentScreen.value == ScreenId.SpecialTxPerm)
                    {
                        (nav.curData.value as? TricklePaySession)?.rejectSpecialTx()
                    }
                    if (nav.back() == null) finish()
                    else setTitle(nav.title())
                }
                catch (e: NullPointerException)
                {
                    logThreadException(e, "NPE when handling back button")
                }
            }
        })

        ViewCompat.setOnApplyWindowInsetsListener(decorView.findViewById(android.R.id.content)) { v, insets ->
            if (android.os.Build.VERSION.SDK_INT >= 30)
            {
                val system = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                LogIt.info("Insets: systembars top=${system.top}, bottom=${system.bottom}")
                val status = insets.getInsets(WindowInsetsCompat.Type.statusBars())
                LogIt.info("Insets: statusbars top=${status.top}, bottom=${status.bottom}")
                val capt = insets.getInsets(WindowInsetsCompat.Type.captionBar())
                LogIt.info("Insets: captionbars top=${capt.top}, bottom=${capt.bottom}")
                // We sanity check the system insets to 30 dp just in case something crazy is going on
                androidPlatformCharacteristics.bottomSystemBarOverlap = min(60.dp, pxToDp(system.bottom))
            }
            // appcompat adds the action bar height to the insets it gives the content, even when the bar is hidden.
            // dispatch the real insets manually, on android 11+ children get the original insets whatever this returns.
            val real = ViewCompat.getRootWindowInsets(v) ?: insets
            val group = v as ViewGroup
            for (i in 0 until group.childCount) ViewCompat.dispatchApplyWindowInsets(group.getChildAt(i), real)
            WindowInsetsCompat.CONSUMED
        }

        // calculate the padding needed to keep compose content clear of the system bars and action bar.
        // recalculate on layout because the content position depends on the android version and action bar state.
        val actionBar = findViewById<View>(actionBarId)
        val content = findViewById<View>(android.R.id.content)
        content.viewTreeObserver.addOnGlobalLayoutListener {
            contentPadding.value = measureContentPadding(content, actionBar)
        }

        // If the UI is opened, register background sync work.  But we don't want to reregister the background work whenever the background work
        // itself is launched, so this code can't be in the app class.
        // This starts up every 15 min
        if (!runningTheTests)
        {
            val bkgSync = PeriodicWorkRequestBuilder<BackgroundSync>(BACKGROUND_PERIOD_MSEC.milliseconds.toJavaDuration()).build()
            bkgSync.let { WorkManager.getInstance(this).enqueueUniquePeriodicWork("WallySync", ExistingPeriodicWorkPolicy.UPDATE, it) }
            // This will start up a few seconds after the app is closed, but only once (once it reports its finished)
            val bkgSyncOnce = OneTimeWorkRequestBuilder<BackgroundSync>().build()
            WorkManager.getInstance(this).enqueueUniqueWork("WallySyncOnce", ExistingWorkPolicy.REPLACE, bkgSyncOnce)
        }

        initializeGraphicsResources()
        setContent {
            setTitle(nav.title())
            PaddedUiRoot()

            LaunchedEffect(Unit) {
                invalidateOptionsMenu()
            }
        }
        handleIntent(intent, coldStart = true)

        // Initialize the launcher
        pickMediaLauncher = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            // LogIt.info(sourceLoc() + ": Parse QR from image: " + im)
            if (uri != null)
            {
                val resolver = applicationContext.contentResolver
                //resolver.openFileDescriptor(im, "r").use { pfd ->
                resolver.openInputStream(uri).use { s ->
                    if (s == null)  displayError(S.badImageQR)
                    else
                    {
                        try
                        {
                            val qrdata = readQRcode(s)
                            displayNotice(R.string.goodQR, qrdata)
                            imageParsedFn?.let { it(qrdata) }
                        }
                        catch (e: com.google.zxing.NotFoundException)
                        {
                            displayError(R.string.badImageQR, R.string.badImageQRhelp)
                        }
                        catch(e: Exception)
                        {
                            displayException(R.string.badImageQR, e)
                        }
                    }
                }
            }
            else
            {
                LogIt.info("No image selected")
            }
        }
    }

    override fun onDestroy()
    {
        backgroundOnly = true
        super.onDestroy()
    }

    fun share(text:String)
    {
        LogIt.info("Sharing a string of ${text.length} ")
        val sendIntent = if (text.length > 4*1024)
        {
            val file = File(cacheDir, "shared.txt")
            file.writeText(text)
            val uri = FileProvider.getUriForFile(this, "${packageName}.provider", file)
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        else
        {
            Intent(Intent.ACTION_SEND).apply {
                putExtra(Intent.EXTRA_TEXT, text)
                type = "text/plain"
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        val shareIntent = Intent.createChooser(sendIntent, null)
        startActivity(shareIntent)
    }
}

