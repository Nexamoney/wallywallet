package info.bitcoinunlimited.www.wally.ui

import kotlin.concurrent.Volatile
import AudioPlayerViewModel
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.eygraber.uri.Uri
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.theme.*
import kotlinx.coroutines.*
import info.bitcoinunlimited.www.wally.ui.theme.WallyTheme
import info.bitcoinunlimited.www.wally.ui.views.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import org.nexa.assets.AssetPerAccount
import org.nexa.libnexakotlin.*
import org.nexa.threads.Mutex
import org.nexa.threads.Thread
import org.nexa.threads.iThread
import org.nexa.threads.millisleep
import kotlin.collections.get
import repositories.TimeLockContractRepository
import ui.TimeLockScreen
import ui.TimeLockViewModel
import ui.camouflage.MeditationScreen
import ui.SudokuScreen
import androidx.compose.runtime.collectAsState

private val LogIt = GetLog("wally.NavRoot")

// Actually inited from preferences by the CommonApp
val showIdentityPref = MutableStateFlow(false)
val showTricklePayPref = MutableStateFlow(false)
val showAssetsPref = MutableStateFlow(false)
val experimentalUI = MutableStateFlow(false)

val soundEnabled = MutableStateFlow(true)

enum class Camouflage
{
    Disabled,
    Meditation,
    Sudoku
}

private val sharedPref = getSharedPreferences(TEST_PREF + PREFERENCE_FILE_NAME, PREF_MODE_PRIVATE)
val camouflage = MutableStateFlow(
  if (sharedPref.getBoolean(CAMOUFLAGE_MEDITATION, false)) Camouflage.Meditation
  else if (sharedPref.getBoolean(CAMOUFLAGE_SUDOKU, false)) Camouflage.Sudoku
  else Camouflage.Disabled
)
// control variable to navigate the app without disabling the camouflage mode
val camouflageTemp = MutableStateFlow(camouflage.value)

var permanentMenuItems: Set<NavChoice> = if ((platform().target == KotlinTarget.iOS)||(platform().target == KotlinTarget.Android))
    setOf(
      NavChoice(ScreenId.Home, S.title_home, Icons.Default.Home),
      NavChoice(ScreenId.Assets, S.title_activity_assets, Icons.Default.Image),
      NavChoice(ScreenId.MoreMenu, S.more, Icons.Default.MoreVert),
    )
else
    setOf(
      NavChoice(ScreenId.Home, S.title_home, Icons.Default.Home),
      NavChoice(ScreenId.Assets, S.title_activity_assets, Icons.Default.Image),
      NavChoice(ScreenId.Links, S.title_activity_shopping, Icons.AutoMirrored.Filled.ExitToApp),
      NavChoice(ScreenId.MoreMenu, S.more, Icons.Default.MoreVert),
    )


val allMenuItems = if ((platform().target == KotlinTarget.iOS)||(platform().target == KotlinTarget.Android))
    setOf(
        NavChoice(ScreenId.Home, S.title_home, Icons.Default.Home),
        NavChoice(ScreenId.Assets, S.title_activity_assets, Icons.Default.Image),
        NavChoice(ScreenId.Identity, S.title_activity_identity, Icons.Default.Person),
        NavChoice(ScreenId.TricklePayRegistrations, S.Services, Icons.Default.Cloud),
        NavChoice(ScreenId.Settings, S.title_activity_settings, Icons.Default.Settings),
    )
else
    setOf(
        NavChoice(ScreenId.Home, S.title_home, Icons.Default.Home),
        NavChoice(ScreenId.Assets, S.title_activity_assets, Icons.Default.Image),
        NavChoice(ScreenId.Links, S.title_activity_shopping, Icons.AutoMirrored.Filled.ExitToApp),
        NavChoice(ScreenId.Identity, S.title_activity_identity, Icons.Default.Person),
        NavChoice(ScreenId.TricklePayRegistrations, S.Services, Icons.Default.Cloud),
        NavChoice(ScreenId.Settings, S.title_activity_settings, Icons.Default.Settings),
    )

var menuItems: MutableStateFlow<Set<NavChoice>> = MutableStateFlow(
    permanentMenuItems
)
var moreMenuItems: MutableStateFlow<Set<NavChoice>> = MutableStateFlow(setOf())
const val BOTTOM_NAV_ITEMS = 5

val accountGuiSlots = MutableStateFlow(wallyApp!!.orderedAccounts())
val isSoftKeyboardShowing = MutableStateFlow(false)


// Only needed if we need to reassign the account slots outside of the GUI's control
val accountChangedNotification = Channel<String>(100, BufferOverflow.DROP_OLDEST)

/** Call this function to cause the GUI to update any view of any accounts.  Provide no arguments to update all of them */
fun triggerAccountsChanged(vararg accounts: Account)
{
    if (accounts.size == 0)
        accountChangedNotification.trySend("*all changed*")
    for (account in accounts)
        accountChangedNotification.trySend(account.name)
}

/** Call this function to cause the GUI to update any view of any accounts.  Provide no arguments to update all of them */
/*
suspend fun suspendTriggerAccountsChanged(vararg accounts: Account)
{
    delay(100)
    if (accounts.size == 0)
        accountChangedNotification.send("*all changed*")
    else for (account in accounts)
    {
        accountChangedNotification.send(account.name)
    }
}
*/

// Add other information as needed to drive each page
enum class ShowIt
{
    NONE,
    WARN_BACKUP_RECOVERY_KEY,
    ENTER_PIN
}

var curEventNum = 0L
fun NextEvent(): Long
{
    curEventNum++
    return curEventNum
}

data class GuiDriver(val gotoPage: ScreenId? = null,
  val show: Set<ShowIt>? = null,
  val noshow: Set<ShowIt>? = null,
  val sendAddress: String?=null,
  val amount: BigDecimal?=null,
  val note: String? = null,
  val chainSelector: ChainSelector?=null,
  val account: Account? = null,
  val regenAccountGui: Boolean? = null,
  val withClipboard: ((String?) -> Unit)? = null,
  val tpSession: TricklePaySession? = null,
  val afterUnlock: (()->Unit)? = null,
  val uri: Uri? = null,

  // This is used when the event itself is a recomposable trigger.  Generally this is true, so NextEvent automatically increments.
  // But if you choose this number to be the same as a prior object, the screen will not recompose unless some other state changed.
  val eventNum: Long = NextEvent()
)

val externalDriver = Channel<GuiDriver>(10)

enum class ScreenId
{
    None,
    Splash,
    Home,
    Assets,
    Links,
    Send,
    Receive,
    Identity,
    IdentityOp,
    IdentityEdit,
    TricklePayRegistrations,
    Settings,
    SplitBill,
    NewAccount,
    AccountDetails,
    AddressHistory,
    TxHistory,
    MoreMenu,
    CreateAssetOffer,
    AssetOffer,
    SpecialTxPerm,
    AssetInfoPerm,
    SendToPerm,
    TimeLock,
    Alerts;

    val isEntirelyScrollable:Boolean
        get()
        {
            if (this == Settings) return false
            if (this == NewAccount) return true
            return false
        }

    /** Returns true if this screen should have a share button in the topbar */
    val hasShare:Boolean
        get()
        {
            return this == Home
        }

    fun up(): ScreenId
    {
        return when (this)
        {
            None -> Home
            SplitBill -> Home
            AccountDetails -> Home
            NewAccount -> Home
            SpecialTxPerm -> Home
            AssetInfoPerm -> Home
            SendToPerm -> Home
            IdentityEdit -> Identity
            Splash -> Home
            else -> Home
        }
    }

    /** Return true if we want to generate a notification when we go to this screen, because a user decision is needed.
     *  Typically this is only set for the screens that ask the user to authorize something (e.g. TDPP or identity requests)
     *
     *  Whether to generate a notification for a already-foregrounded app is a platform specific decision irrelevant to this return value.
     *  Decide that inside the actual notify/denotify utils.kt implementatons
     */
    val notify:Int?
        get()
    {
        return when (this)
        {
            SpecialTxPerm -> S.SpecialTxNotif
            AssetInfoPerm -> S.AssetNotif
            SendToPerm -> S.PaymentRequest
            IdentityOp -> S.IdentityNotif
            else -> null
        }
    }

    fun title(): String
    {
        fun pva(): String
        {
            val app = wallyApp ?: return ""
            app.focusedAccount.value?.let { if (it.visible) return it.name }
            app.nullablePrimaryAccount?.let { if (it.visible) return it.name }
            return accountGuiSlots.value.firstOrNull()?.name ?: ""
        }
        return when (this)
        {
            None -> ""
            Splash -> ""
            Home -> ""
            IdentityEdit -> i18n(S.title_activity_identity)
            Identity -> i18n(S.title_activity_identity)
            IdentityOp -> i18n(S.title_activity_identity_op)
            TricklePayRegistrations -> i18n(S.Services)
            Assets -> i18n(S.assets)
            Links -> i18n(S.title_activity_shopping)
            Settings -> i18n(S.title_activity_settings)
            SplitBill -> i18n(S.title_split_bill)
            NewAccount -> i18n(S.title_activity_new_account)
            AccountDetails -> i18n(S.title_activity_account_details) % mapOf("account" to pva())
            AddressHistory -> i18n(S.title_activity_address_history) % mapOf("account" to pva())
            TxHistory -> i18n(S.title_activity_tx_history) % mapOf("account" to pva())
            Alerts -> i18n(S.title_activity_alert_history)

            // TODO make a better title for these permissions screens
            SpecialTxPerm -> i18n(S.title_activity_trickle_pay)
            AssetInfoPerm -> i18n(S.title_activity_asset_info)
            SendToPerm -> i18n(S.title_activity_trickle_pay)
            else -> i18n(S.app_name)
        }
    }

}

open class ScreenNav()
{
    enum class Direction {
        LEAVING, DEEPER
    }
    // Screens can put anything into screenSubState to remember their context.
    // This allows them to make the "back" button change subscreen state by pushing the current screenId with a different
    // screenSubState.
    data class ScreenState(val id: ScreenId, val departFn: ((Direction) -> Unit)?, val screenSubState: ByteArray?=null, val data: Any? = null)

    val curData: MutableStateFlow<Any?> = MutableStateFlow(null)
    val currentScreen: MutableStateFlow<ScreenId> = MutableStateFlow(ScreenId.Splash)
    val currentSubState: MutableStateFlow<ByteArray?> = MutableStateFlow(null)
    val lock = Mutex()
    protected var currentScreenDepart: ((dir: Direction) -> Unit)? = null
    val path = ArrayDeque<ScreenState>(10)

    fun onDepart(fn: (Direction) -> Unit)
    {
        currentScreenDepart = fn
    }

    /** Is the current screen a request awaiting the user's decision (one shown with a notification: see [go])? */
    @Volatile private var currentIsRequest = false

    /** Was Wally brought forward over another app for the request now shown (see [setReturnToPriorApp])?  Then leaving it returns there */
    @Volatile private var returnAfterRequest = false

    /**
     * Make going back past the first screen call [fn] (with [Direction.LEAVING]), e.g. to return to the app that was in front before this
     * one was brought forward (by a notification).  Like an intent's launch, it is a [ScreenId.None] at the bottom of the stack: going back
     * to it goes on through it, calling its depart function.  It replaces any there already.
     */
    fun setReturnToPriorApp(fn: (Direction) -> Unit)
    {
        lock.lock {
            if (path.firstOrNull()?.id == ScreenId.None) path.removeFirst()
            path.addFirst(ScreenState(ScreenId.None, fn))
            // Brought forward for the request shown now (its notification): when the user is done with it (accept, reject, or back),
            // go straight back to that app, not to the Wally screen beneath the request
            returnAfterRequest = currentIsRequest
        }
    }

    /** Forget any way back to another app (see [setReturnToPriorApp]): e.g. its request is done, so its cancel must not run later */
    fun forgetPriorApp()
    {
        lock.lock { path.removeAll { it.id == ScreenId.None } }
    }

    /** Does going back past the first screen leave this app (see [setReturnToPriorApp])?  Then the first screen gets a back button. */
    fun returnsToPriorApp(): Boolean = lock.lock { path.firstOrNull()?.id == ScreenId.None }

    /** If everything is recomposed, we may have a new mutable screenid tracker */
    fun reset(newMutable: ScreenId)
    {
        currentScreen.value = newMutable
    }

    /** Add a screen onto the stack */
    fun push(screen: ScreenId) = lock.lock { path.add(ScreenState(screen,null)) }

    /** Swift/ObjC entry point: Kotlin default arguments are not exported, so without this overload Swift callers would
     * have to pass every notify* parameter.  No defaults here, so Kotlin 3-argument calls resolve to this unambiguously. */
    fun go(screen: ScreenId, screenSubState: ByteArray?, data: Any?): ScreenNav =
        go(screen, screenSubState, data, null, "", null, null)

    /** push the current screen onto the stack, and set the passed screen to be the current one.
     * If the screen asks the user for a decision ([ScreenId.notify], or [notifyTitle] for a screen that only sometimes does, e.g. the
     * services screen showing a registration request), a notification is shown until the user leaves it, with [notifyContent] as its details.
     * [notifyApprove]: what the notification's "Approve" button does (approve the request without opening Wally: true if it was); null for none.
     * [notifyTitleText]: the notification's title, if it is not just [notifyTitle] (e.g. it includes the amount). */
    fun go(screen: ScreenId, screenSubState: ByteArray?=null, data: Any? = null, notifyTitle: Int? = null, notifyContent: String = "",
      notifyApprove: (() -> Boolean)? = null, notifyTitleText: String? = null): ScreenNav
    {
        hideMoreMenu()
        clearAlerts()
        currentScreenDepart?.invoke(Direction.DEEPER)
        lock.lock {
            path.add(ScreenState(currentScreen.value, currentScreenDepart, currentSubState.value, curData.value))
            currentScreen.value = screen
            currentSubState.value = screenSubState
            curData.value = data
            currentScreenDepart = null
            NativeTitle(title())
        }
        currentIsRequest = (notifyTitle ?: screen.notify) != null
        returnAfterRequest = false  // (a new request: it was not what brought Wally forward, yet)
        (notifyTitle ?: screen.notify)?.let {
            val notifId = notify(notifyTitleText ?: i18n(it), notifyContent, false, approve = notifyApprove)
            currentScreenDepart = { denotify(notifId) }
        }
        return this
    }

    /** move without pushing the current screen (but depart will be called if it exists) */
    fun switch(screen: ScreenId, screenSubState: ByteArray?=null, data: Any? = null): ScreenNav
    {
        hideMoreMenu()
        currentIsRequest = false
        returnAfterRequest = false
        lock.lock {
            currentScreenDepart?.invoke(Direction.LEAVING)
            currentScreen.value = screen
            currentSubState.value = screenSubState
            curData.value = data
            currentScreenDepart = null
            NativeTitle(title())
        }
        return this
    }

    fun title() = currentScreen.value.title()

    /** return the destination screenId if you can go back from here, otherwise ScreenId.None */
    fun hasBack(): ScreenId
    {
        return lock.lock {
            var priorId: ScreenId = ScreenId.None
            val prior = path.lastOrNull()
            // If I can't go back, go up
            priorId = prior?.id ?: currentScreen.value.up()
            priorId
        }
    }

    /** pop the current screen from the stack and go there */
    fun back(): ScreenId?
    {
        // Leaving a request that brought Wally forward over another app (see setReturnToPriorApp): go back to that app afterwards
        val toPriorApp = currentIsRequest && returnAfterRequest
        currentIsRequest = false
        returnAfterRequest = false
        val ret = backOne()
        if (toPriorApp)
        {
            val priorApp = lock.lock { path.firstOrNull()?.takeIf { it.id == ScreenId.None } }
            if (priorApp != null)
            {
                forgetPriorApp()
                priorApp.departFn?.invoke(Direction.LEAVING)
            }
        }
        return ret
    }

    private fun backOne(): ScreenId?
    {
        hideMoreMenu()
        clearScreenAlerts()
        currentScreenDepart?.invoke(Direction.LEAVING)
        currentScreenDepart = null
        // See if there is anything in the back stack.
        var priorId: ScreenId? = null
        lock.lock {
            val prior = path.removeLastOrNull()
            // If I can't go back, go up
            if (prior == null) priorId = currentScreen.value.up()
            if (prior != null)
            {
                priorId = prior.id
                currentScreenDepart = prior.departFn
                currentSubState.value = prior.screenSubState
                curData.value = prior.data

            }
            else
            {
                currentSubState.value = null
                curData.value = null
            }
        }
        if (priorId != null)
        {
            // curData.value = null
            // currentSubState.value = null
            // curData/currentSubState were restored from the popped entry above (or cleared when there was none) — clearing them here would break
            // multi-level sub-state screens like TimeLock's master→detail→txs.

            // If the screen is none, that means to keep going back but this will execute any currentScreenDepart
            // associated with the None screen which is how we install a "finish activity" in Android
            if (priorId == ScreenId.None)
            {
                return backOne()
            }
            else currentScreen.value = priorId
        }  // actually trigger going back
        NativeTitle(title())
        return priorId
    }
}
/** Global top level navagation */
val nav = ScreenNav()

fun assignAccountsGuiSlots()
{
    // We have a Map of account names to values, but we need a list
    // Sort the accounts based on account name
    accountGuiSlots.value = wallyApp!!.orderedAccounts()
}


const val TRIGGER_BUG_DELAY = 100L

fun triggerAssignAccountsGuiSlots()
{
    // If the focused account got hidden, then it can't be focused
    val fa = wallyApp?.focusedAccount?.value
    if (fa != null)
    {
        if (fa.visible == false) wallyApp?.focusedAccount?.value = null
    }
    // If the slots got shuffled around, maybe the current receive was deleted or hidden
    assignAccountsGuiSlots()
}



fun triggerClipboardAction(doit: (String?) -> Unit)
{
    later { delay(TRIGGER_BUG_DELAY); externalDriver.send(GuiDriver(withClipboard = doit))}
}

// implement a share button (whose behavior may change based on what screen we are on)

// As part of your recompose, update this callback function so that the proper data will be constructed to be shared based on the GUI context
var ToBeShared:(()->String)? = null
fun onShareButton()
{
    ToBeShared?.let { platformShare(it()) }
    LogIt.info("Share Button pressed")
}

fun buildMenuItems()
{
    val items = permanentMenuItems.toMutableSet()
    val identity = NavChoice(ScreenId.Identity, S.title_activity_identity, Icons.Default.Person)
    val tricklePayRegistrations = NavChoice(ScreenId.TricklePayRegistrations, S.Services, Icons.Default.Cloud)
    val assets = NavChoice(ScreenId.Assets, S.title_activity_assets, Icons.Default.Image)

    if(showIdentityPref.value && items.size < BOTTOM_NAV_ITEMS) items.add(identity)
    if(showTricklePayPref.value && items.size < BOTTOM_NAV_ITEMS) items.add(tricklePayRegistrations)
    if(showAssetsPref.value && items.size < BOTTOM_NAV_ITEMS) items.add(assets)
    val moreitems = allMenuItems.minus(items).toMutableSet()
    if (!showIdentityPref.value) moreitems.remove(identity)
    if (!showTricklePayPref.value) moreitems.remove(tricklePayRegistrations)

    menuItems.value = items
    moreMenuItems.value = moreitems.toSet()
}


/** Asynchronously change showing or hiding a menu item */
fun enableNavMenuItem(item: ScreenId, enable:Boolean=true)
{
    laterJob {  // So that we can call this within a UI thread
        var changed = false
        val e = wallyApp!!.preferenceDB.edit()
        if (item == ScreenId.Identity && showIdentityPref.value != enable)
        {
            changed = true
            e.putBoolean(SHOW_IDENTITY_PREF, enable)
            showIdentityPref.value = enable
        }
        if (item == ScreenId.TricklePayRegistrations && showTricklePayPref.value != enable)
        {
            changed = true
            e.putBoolean(SHOW_TRICKLE_PAY_PREF, enable)
            showTricklePayPref.value = enable
        }
        if (item == ScreenId.Assets && showAssetsPref.value != enable)
        {
            changed = true
            e.putBoolean(SHOW_ASSETS_PREF, enable)
            showAssetsPref.value = enable
        }
        if (changed)
        {
            buildMenuItems()
            e.commit()
        }
    }
}

/** There are some error display race conditions that are happening
 * The error Alert is passed in a coroutine Channel and processed asynchronously.
 * However, if you've just entered a screen, the code clears prior alerts -- which wins the "prior" clear or the processing of this error?
 * Until these race conditions are solved, call this function which delays stuff a bit (TBH its nicer for the user to see these small delays)
 * avoiding the race conditions.
 */
fun displayErrorAndGoBack(errNo: Int)
{
    later {
        delay(100)
        displayError(errNo)
        delay(200)
        nav.back()
    }
}

// Periodic checking of the wallet's activity to auto-enable nav menu functionality when the wallet engages in it.
fun updateNavMenuContents()
{
    // Check every 10 seconds to see if there are assets in this wallet & enable the menu item if there are
    if (!showAssetsPref.value && (wallyApp?.hasAssetsState?.value == true))
    {
        enableNavMenuItem(ScreenId.Assets)
    }
}

// UX related periodic analysis
fun uxPeriodicAnalysis(keepRunning: () -> Boolean = { true }): iThread
{
    return org.nexa.threads.Thread("periodicAnalysis") {
        millisleep(2000U)  // We do not need to do this right away at startup.  Save the CPU for other things
        var count=0L
        while (keepRunning())
        {
            updateNavMenuContents()
            if ((count and 3) == 0L) UpdateNexaXchgRates(localCurrency)  // update the exchange rate every minute
            millisleep(15000U)
            count++
        }
    }
}

/*
    Use this method ONLY to change the selected account
 */
fun setSelectedAccount(account: Account)
{
    if (wallyApp!!.focusedAccount.value != account)
    {
        wallyApp!!.focusedAccount.value = account
        onetlater("selectedAccountPref") {
            wallyApp!!.preferenceDB.edit().putString(SELECTED_ACCOUNT_NAME_PREF, wallyApp!!.focusedAccount.value?.name ?: account.name).commit()
        }
    }
}

val handler = CoroutineExceptionHandler {
    _, exception -> LogIt.error("Caught in NavigationRoot CoroutineExceptionHandler: $exception")
}

fun noSelectedAccount()
{
    wallyApp?.let {
        if (it.focusedAccount.value != null)
        {
            it.preferenceDB.edit().putString(SELECTED_ACCOUNT_NAME_PREF, "").commit()

            it.focusedAccount.value = null
        }
    }
}

/*
    This is the root Composable while we still have two implementations of the UI.
    hasNewUIShared toggled when the user select "new user interface" in settings.
 */
@Composable
fun UiRoot(rootModifier: Modifier, systemPadding: WindowInsets, unlock: UnlockViewModel)
{
    val preferenceDB: SharedPreferences = wallyApp!!.preferenceDB
    LaunchedEffect(true) {
        val meditationTimer = preferenceDB.getBoolean(CAMOUFLAGE_MEDITATION, false)
        if (meditationTimer)
        {
            camouflage.value = Camouflage.Meditation
        }
        else
            camouflage.value = Camouflage.Disabled
    }

    val meditationCamouflageUI = camouflageTemp.collectAsState().value == Camouflage.Meditation && camouflage.collectAsState().value == Camouflage.Meditation
    if (meditationCamouflageUI)
    {
        MeditationScreen()
    }
    else
    {
        NavigationRoot(rootModifier, systemPadding, unlock = unlock)
    }
}

data class NavChoice(val location: ScreenId, val textId: Int, val icon: ImageVector)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BottomNavMenu(lastClicked: MutableState<String>)
{
    val items = menuItems.collectAsState().value.sortedBy { navItem -> navItem.location}

    // Horizontal row to layout navigation buttons
    Row(
      modifier = Modifier.fillMaxWidth()
        .wrapContentHeight()
        .background(Color.White)
        .drawBehind {
            drawLine(
              color = Color.Gray,
              start = androidx.compose.ui.geometry.Offset(0f, 0f),
              end = androidx.compose.ui.geometry.Offset(size.width, 0f),
              strokeWidth = 1.dp.toPx()
            )
        }
    ) {
        Row(modifier = Modifier.fillMaxWidth()
          .wrapContentHeight()
          .background(Color.White)
          .padding(top = 6.dp, bottom = 1.dp),
          horizontalArrangement = Arrangement.SpaceEvenly,
          verticalAlignment = Alignment.CenterVertically
        ) {
            for (ch in items)
            {
                Button(
                  onClick = {
                      clearAlerts()  // If the user explicitly moved to a different screen, they must be aware of the alert
                      if (ch.location == ScreenId.MoreMenu)
                      {
                          if (moreMenuShowing.value) hideMoreMenu() else showMoreMenu()
                      }
                      else
                      {
                          lastClicked.value = ch.location.toString()
                          nav.switch(ch.location)
                      }
                  },
                  // Change button appearance based on current screen
                  shape = RoundedCornerShape(30),
                  contentPadding = PaddingValues(0.dp, 0.dp),
                  // This is opposite of normal: The disabled button is our current screen, so should have the highlight
                  colors = ButtonDefaults.buttonColors(
                    disabledContainerColor = Color.White,
                    disabledContentColor = wallyPurple,
                    containerColor = Color.White,
                    contentColor = Color.Gray
                  ),
                  modifier = Modifier.width(IntrinsicSize.Max).wrapContentHeight().padding(0.dp, 0.dp).defaultMinSize(1.dp, 1.dp).testTag(if (ch.location == ScreenId.Home) "HomeButton" else "${ch.location}Button")
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(0.dp), horizontalAlignment = Alignment.CenterHorizontally,
                      modifier = Modifier.width(IntrinsicSize.Max).wrapContentHeight().padding(0.dp, 0.dp, 0.dp, 0.dp)
                    ) {
                        // TODO: Reuse fun IconTextButton()
                        if(lastClicked.value != ch.location.toString()){
                            Icon(ch.icon, "", Modifier.width(30.dp).height(30.dp))
                            Text(text = i18n(ch.textId), fontSize = 9.sp, modifier = Modifier.padding(0.dp, 0.dp, 0.dp, 0.dp).wrapContentWidth(Alignment.CenterHorizontally, true),
                              textAlign = TextAlign.Center, softWrap = false, maxLines = 1)
                        }  else{
                            Icon(ch.icon, "", Modifier.width(30.dp).height(30.dp), tint = wallyPurple)
                            Text(text = i18n(ch.textId), fontSize = 9.sp, modifier = Modifier.padding(0.dp, 0.dp, 0.dp, 0.dp).wrapContentWidth(Alignment.CenterHorizontally, true),
                              textAlign = TextAlign.Center, softWrap = false, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

// This function should build a title bar (with a back button) if the platform doesn't already have one.  Otherwise it should
// set up the platform's title bar
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun TopBar(errorText: String, warningText: String, noticeText: String, lastClicked: MutableState<String>, unlock: UnlockViewModel, onDismissAlert: () -> Unit = {})
{
    val currentScreen = nav.currentScreen.collectAsState().value

    if (!platform().hasNativeTitleBar)
    {
        val bkgCol = if (errorText.isNotEmpty()) colorError else if (warningText.isNotEmpty()) colorWarning else if (noticeText.isNotEmpty()) colorNotice else colorTitleBackground
        val showingAlert = errorText.isNotEmpty() || warningText.isNotEmpty() || noticeText.isNotEmpty()
        // Specifying the row height stops changes header bar content to change its height causing the entire window to jerk up or down.
        // An alert too long to fit even at its smallest font size may grow the bar (up to 5 lines); tapping the alert dismisses it.
        val heightMod = if (showingAlert) Modifier.heightIn(min = 56.dp) else Modifier.height(56.dp)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.background(bkgCol).padding(0.dp).then(heightMod).testTag("TopBar"))
        {
            if (currentScreen == ScreenId.Home)
                ResImageView(
                  resPath = "icons/wally_logo_small.png",
                  modifier = Modifier.size(40.dp).padding(start = 4.dp)
                )
            else if (nav.hasBack() != ScreenId.None)
            {
                IconButton(onClick = {
                    lastClicked.value = nav.hasBack().toString()
                    nav.back()
                }, modifier = Modifier.testTag("backButton")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, tint = colorTitleForeground, contentDescription = null)
                }
            }

            if (errorText.isNotEmpty())
                ErrorText(errorText, Modifier.weight(1f).heightIn(min = 52.dp).clickable { onDismissAlert() }.testTag("AlertBarText").padding(horizontal = 4.dp, vertical = 2.dp))
            else if (warningText.isNotEmpty())
                WarningText(warningText, Modifier.weight(1f).heightIn(min = 52.dp).clickable { onDismissAlert() }.testTag("AlertBarText").padding(horizontal = 4.dp, vertical = 2.dp))
            else if (noticeText.isNotEmpty())
                NoticeText(noticeText, Modifier.weight(1f).heightIn(min = 52.dp).clickable { onDismissAlert() }.testTag("AlertBarText").padding(horizontal = 4.dp, vertical = 2.dp))
            else
            {
                val iconButtonSize = 32.dp
                TitleText(nav.title(), Modifier.weight(1f).fillMaxSize().padding(0.dp, 15.dp, 0.dp, 0.dp))
                IconButton(onClick = { unlock.triggerUnlockDialog(true) }, modifier = Modifier.size(iconButtonSize).testTag("GlobalLockIcon")){
                    Icon(Icons.Default.Key, tint = Color.White, contentDescription = "Unlock all accounts (including hidden accounts) with this pin")
                }
                if (platform().hasShare && nav.currentScreen.collectAsState().value.hasShare)
                    IconButton(onClick = { onShareButton() }, modifier = Modifier.size(iconButtonSize)) {
                        Icon(Icons.Filled.Share, tint = Color.White, contentDescription = "Share")
                    }
                IconButton(onClick = {}, modifier = Modifier.size(iconButtonSize)){
                    Icon(Icons.Filled.Settings, tint = Color.White, contentDescription = "Settings", modifier = Modifier.clickable {
                        // Clicking this settings icon while in settings screen was causing the back button to navigate to settings...
                        if(nav.currentScreen.value != ScreenId.Settings)
                            nav.go(ScreenId.Settings)
                    })
                }
            }
        }
    }
    // with a native title bar the platform pads the content below it (see systemPadding)
}

@Composable fun RecoveryPhraseWarning(clickable: Modifier, account:Account?=null)
{
    val curScreen = nav.currentScreen.collectAsState().value

    // Don˙t show in send screen, or in any of the permission request screens.
    // In the send screen this was messing with the amount selector in send screen under deadline and
    // When you are sending you don't need to back up your key because you are moving coins and assets to a new key.
    if ((curScreen != ScreenId.Send)&&(curScreen!=ScreenId.SpecialTxPerm)&&(curScreen!= ScreenId.AssetInfoPerm)&&(curScreen!=ScreenId.SendToPerm))
        Card(
          modifier = clickable
            .padding(12.dp)
            .fillMaxWidth(),
          colors = CardDefaults.cardColors(
            containerColor = Color.White,
          ),
          shape = RoundedCornerShape(12.dp),
          elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
              modifier = clickable.fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 0.dp)
            ) {
                Text(
                  text = i18n(S.WriteDownRecoveryPhraseWarningUi2),
                  style = MaterialTheme.typography.bodyLarge,
                  color = wallyPurple,
                  fontWeight = FontWeight.Bold,
                  textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(4.dp))
                WallyButtonRow {
                    Button({
                        if (nav.currentScreen.value == ScreenId.AccountDetails)
                            nav.back()
                        nav.go(screen = ScreenId.AccountDetails, data = AccountAction.RecoveryPhrase)
                        isShowingRecoveryWarning.value = false
                    }) {
                        Text(i18n(S.GoThere))
                    }
                    OutlinedButton({
                        isShowingRecoveryWarning.value = false
                    }) {
                        Text(i18n(S.dismiss))
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
        /*
        Column {
            Text(i18n(S.WriteDownRecoveryPhraseWarning), Modifier.fillMaxWidth().wrapContentHeight(), colorPrimaryDark, maxLines = 10, textAlign = TextAlign.Center,
              fontSize = FontScale(1.25))

            Spacer(Modifier.height(4.dp))

            WallyButtonRow {
                Button({
                    externalDriver.trySend(GuiDriver(ScreenId.AccountDetails, noshow = setOf(ShowIt.WARN_BACKUP_RECOVERY_KEY), account = account))
                }) {
                    Text(i18n(S.GoThere))
                }
                Button({
                    externalDriver.trySend(GuiDriver(noshow = setOf(ShowIt.WARN_BACKUP_RECOVERY_KEY)))
                }) {
                    Text(i18n(S.dismiss))
                }
            }

        }
         */
}

val isShowingRecoveryWarning = MutableStateFlow(false)

val moreMenuShowing = MutableStateFlow(false)

fun showMoreMenu() { moreMenuShowing.value = true }
fun hideMoreMenu() { moreMenuShowing.value = false }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NavigationRoot(
  rootModifier: Modifier,
  systemPadding: WindowInsets,
  accountPillViewModel: AccountPillViewModel = viewModel { AccountPill(wallyApp!!.focusedAccount) },
  assetViewModel: AssetViewModel = viewModel { AssetViewModel() },
  accountUiDataViewModel: AccountUiDataViewModel = viewModel { AccountUiDataViewModel() },
  unlock: UnlockViewModel,
  /**
   * Tests use this to inject a fake [SendScreenViewModelFake])
   * so the Send/Confirm UI flow can be exercised
   * without going through the real wallet.
   */
  sendScreenViewModel: SendScreenViewModel? = null,
)
{
    val audio = viewModel { AudioPlayerViewModel() }
    val curScreen = nav.currentScreen.collectAsState().value
    val subScreen = nav.currentSubState.collectAsState().value

    ToBeShared = {
        wallyApp!!.focusedAccount.value?.currentReceive?.address?.toString() ?: "Address missing"
    }

    var showBottomBar by remember { mutableStateOf(true) }

    if (curScreen == ScreenId.Home || (curScreen == ScreenId.Assets && subScreen == null) || curScreen == ScreenId.Links || curScreen == ScreenId.Settings
      || curScreen == ScreenId.SplitBill || curScreen == ScreenId.NewAccount || curScreen == ScreenId.AccountDetails || curScreen == ScreenId.AddressHistory
      || curScreen == ScreenId.TxHistory || curScreen == ScreenId.MoreMenu || curScreen == ScreenId.AssetInfoPerm || curScreen == ScreenId.SendToPerm
      )
        showBottomBar = true
    else if (curScreen == ScreenId.Send || curScreen == ScreenId.Receive || curScreen == ScreenId.SpecialTxPerm)
        showBottomBar = false
    // Asset detail screen
    else if (curScreen == ScreenId.Assets)
        showBottomBar = false

    LaunchedEffect(Unit) {
        buildMenuItems()
    }

    /**
     * Show an extra Compose-level splash screen in addition to the native splash screen.
     * This is because low-spec Android devices load the accounts slowly, and we don't want
     * a scenario where the app opens without the accounts being displayed.
     */
    if (curScreen == ScreenId.Splash)
    {
        Box(Modifier.fillMaxSize().background(Color(0xFF725092))) {
            ResImageView("icons/wallyicon2024_800x800.png", modifier = Modifier.background(Color(0xFF725092)).align(Alignment.Center).fillMaxSize(0.5f), "")
        }

        LaunchedEffect(true) {
            delay(2000)
            nav.switch(ScreenId.Home)
        }
        return
    }

    val softKeyboardShowing = isSoftKeyboardShowing.collectAsState().value
    val scrollState = rememberScrollState()
    val driver = remember { mutableStateOf<GuiDriver?>(null) }
    var errorText by remember { mutableStateOf("") }
    var warningText by remember { mutableStateOf("") }
    var noticeText by remember { mutableStateOf("") }
    var alertPersistAcrossScreens by remember { mutableStateOf(0) }

    val selectedAccountState = wallyApp!!.focusedAccount.collectAsState()
    val selectedAccount = selectedAccountState.value

    var unlockDialog by remember { mutableStateOf<(() -> Unit)?>(null) }

    val clipmgr: ClipboardManager = LocalClipboardManager.current

    // buildMenuItemsUi2()

    /*
        Select an account when opening the app.
        Either user an account name from local preferences or use the first account found.
     */
    // Collect inside the effect so republishing the slots does not invalidate this whole composable
    LaunchedEffect(selectedAccount)
    {
        accountGuiSlots.collect {
            if (wallyApp?.focusedAccount?.value?.visible != true) onetlater("selectAccount")
            {
                try
                {
                    setSelectedAccount(wallyApp!!.preferredVisibleAccount())
                }
                catch (e: Exception)  // PrimaryWalletInvalidException: nothing visible to select yet
                {
                    LogIt.info(sourceLoc() + ": no visible account to select: $e")
                }
            }
        }
    }

    @Composable
    fun withAccount(then: @Composable (acc: Account) -> Unit)
    {
        val pa = selectedAccount ?: wallyApp!!.focusedAccount.collectAsState().value ?: wallyApp?.nullablePrimaryAccount?.takeIf { it.visible }
        if (pa == null)
        {
            displayErrorAndGoBack(S.NoAccounts)
        }
        else then(pa)

    }

    /** Show the passed composable with the selected account if its unlocked, otherwise ask for an unlock first. */
    @Composable
    fun withUnlockedAccount(then: @Composable (acc: Account) -> Unit)
    {
        val pa = selectedAccount
        if (pa == null)
        {
            displayErrorAndGoBack(S.NoAccounts)
        }
        else
        {
            if (!pa.locked)
            {
                then(pa)
            }
            else
            {
                unlock.triggerUnlockDialog {
                    // If the unlock failed, then we need to go back because the user did not gain permission to see this screen
                    if (pa.locked) nav.back()
                    // Regardless, dismiss the unlock dialog
                    unlock.triggerUnlockDialog(false)
                }
            }
        }
    }


    @Composable
    fun withTp(then: @Composable (acc: Account, ctp: TricklePaySession) -> Unit)
    {
        val ctp = nav.curData.collectAsState().value as? TricklePaySession
        if (ctp == null)
        {
            displayErrorAndGoBack(S.TpNoSession)  // TODO make this no TP session
        }
        else
        {
            val pa = try
            {
                ctp.getRelevantAccount()
            }
            catch (e: WalletInvalidException)
            {
                displayErrorAndGoBack(S.NoAccounts)
                null
            }
            pa?.let { then(it, ctp) }
        }
    }

    @Composable
    fun withSendNavParams(then: @Composable (sendScreenNavParams: SendScreenNavParams) -> Unit)
    {
        val ctp = nav.curData.collectAsState().value as? SendScreenNavParams
        then(ctp ?: SendScreenNavParams())
    }

    // Allow an external (non-compose) source to "drive" the GUI to a particular state.
    // This implements functionality like scanning/pasting/receiving via a connection a payment request.
    LaunchedEffect(true)
    {
        for (c in externalDriver)
        {
            LogIt.info(sourceLoc() + ": external screen driver received")
            driver.value = c
            //if (c.uri != null) currentUri = c.uri
            // If the driver specifies an account, we want to switch to it
            c.account?.let {
                wallyApp?.focusedAccount?.value = it
            }
            c.gotoPage?.let {it ->
                clearAlerts()  // If the user explicitly moved to a different screen, they must be aware of the alert
                nav.go(it, data = c.tpSession)
            }
            if (c.regenAccountGui == true)
            {
                assignAccountsGuiSlots()
            }
            if (c.withClipboard != null)
            {
                val s = clipmgr.getText()
                c.withClipboard.invoke(s?.text)
            }
        }
    }

    LaunchedEffect(true)
    {
        for (alert in alertChannel)
        {
            if (alert.level.level >= AlertLevel.ERROR.level)
            {
                if (alert.msg == "" && (alert.persistAcrossScreens >= alertPersistAcrossScreens) ) // clear all alerts this level or below
                {
                    alertPersistAcrossScreens = 0
                    errorText = ""
                    noticeText = ""
                    warningText = ""
                }
                else
                {
                    errorText = alert.msg
                    later {
                        delay(alert.longevity ?: ERROR_DISPLAY_TIME)
                        if (errorText == alert.msg) errorText = ""  // do not erase if the error has changed
                    }
                }
            }
            else if (alert.level.level >= AlertLevel.WARN.level && (alert.persistAcrossScreens >= alertPersistAcrossScreens) )
            {
                if (alert.msg == "") // clear all alerts this level or below
                {
                    alertPersistAcrossScreens = 0
                    warningText = ""
                    noticeText = ""
                }
                else
                {
                    warningText = alert.msg
                    later {
                        delay(alert.longevity ?: NORMAL_NOTICE_DISPLAY_TIME)
                        if (warningText == alert.msg) warningText = ""  // do not erase if the error has changed
                    }
                }
            }
            else if (alert.level.level >= AlertLevel.SUCCESS.level && (alert.persistAcrossScreens >= alertPersistAcrossScreens) )  // successes show as notices
            {
                if (alert.msg == "") // clear all alerts this level or below
                {
                    alertPersistAcrossScreens = 0
                    warningText = ""
                }
                else
                {
                    noticeText = alert.msg
                    later {
                        delay(alert.longevity ?: NOTICE_DISPLAY_TIME)
                        if (noticeText == alert.msg) noticeText = ""  // do not erase if the error has changed
                    }
                }
            }
        }
    }

    val scaffoldSheetState = rememberBottomSheetScaffoldState(bottomSheetState = rememberStandardBottomSheetState(skipHiddenState = false))
    val lastClicked = remember { mutableStateOf(ScreenId.Home.toString()) }
    val moreMenuItemsState = moreMenuItems.collectAsState()
    val moreMenuItems = moreMenuItemsState.value

    val moreMenuVisible = moreMenuShowing.collectAsState().value

    LaunchedEffect(Unit) {
        snapshotFlow { scaffoldSheetState.bottomSheetState.targetValue == SheetValue.Expanded }.collect { moreMenuShowing.value = it }
    }
    LaunchedEffect(moreMenuVisible) {
        // not show(): it targets PartiallyExpanded, which sheetPeekHeight 0 puts off screen
        if (moreMenuVisible) scaffoldSheetState.bottomSheetState.expand()
        else scaffoldSheetState.bottomSheetState.hide()
    }

    // TODO insets are not working on Compose for android
    //val navBars = WindowInsets.navigationBars
    //val sysBars = WindowInsets.systemBars
    //LogIt.info("navBars ${navBars} sysBars ${sysBars}")

    // The main screen
    Scaffold(
          modifier =
          // Make both the title and the bottom system menu the same color, to bracket the main part of the app
          rootModifier.background(colorTitleBackground)
            .padding(systemPadding.asPaddingValues())
            .pointerInput(Unit) {
              detectTapGestures(onTap = {
                  hideMoreMenu()
                  lastClicked.value = curScreen.toString()
              })
          }.testTag("RootScaffold"),
          contentColor = Color.Black,
          topBar = {
              TopBar(errorText, warningText, noticeText, lastClicked, unlock, onDismissAlert = {
                  errorText = ""
                  warningText = ""
                  noticeText = ""
                  alertPersistAcrossScreens = 0
              })
          },
          bottomBar = {
              if (showBottomBar)
                  BottomNavMenu(lastClicked)
          },
        ) { innerPadding ->
        BottomSheetScaffold(
          sheetTonalElevation = 10.dp,
          sheetShadowElevation = 10.dp,
          containerColor = MaterialTheme.colorScheme.primaryContainer,
          contentColor = MaterialTheme.colorScheme.primary,
          sheetShape = RoundedCornerShape(0.dp),
          sheetDragHandle = {},
          scaffoldState = scaffoldSheetState,
          sheetPeekHeight = 0.dp,
          sheetContent = {
              Column(
                Modifier
                  .padding(bottom = innerPadding.calculateBottomPadding())
                  .fillMaxWidth()
                  .testTag("MoreMenuSheet"),
                horizontalAlignment = Alignment.CenterHorizontally
              ) {
                  // Bottom Sheet content: a list with icons
                  moreMenuItems.forEach { ch ->
                      Button(
                        onClick = {
                            clearAlerts()  // If the user explicitly moved to a different screen, they must be aware of the alert
                            lastClicked.value = ch.location.toString()
                            nav.switch(ch.location)
                        },
                        // Change button appearance based on current screen
                        shape = RoundedCornerShape(30),
                        contentPadding = PaddingValues(0.dp, 0.dp),
                        // This is opposite of normal: The disabled button is our current screen, so should have the highlight
                        colors = ButtonDefaults.buttonColors(
                          disabledContainerColor = Color.White,
                          disabledContentColor = wallyPurple,
                          containerColor = Color.White,
                          contentColor = Color.Gray
                        ),
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(0.dp, 0.dp).defaultMinSize(1.dp, 1.dp)  //width(100.dp)
                      ) {
                          Row(horizontalArrangement = Arrangement.spacedBy(0.dp), verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(0.dp, 4.dp, 0.dp, 0.dp)
                          ) {
                              // TODO: Reuse fun IconTextButton()
                              val fontSize = 12.sp
                              if (lastClicked.value != ch.location.toString())
                              {
                                  Icon(ch.icon, "", Modifier.width(30.dp).height(30.dp))
                                  Spacer(Modifier.width(8.dp))
                                  Text(text = i18n(ch.textId), fontSize = fontSize, modifier = Modifier.wrapContentWidth(Alignment.CenterHorizontally, true),
                                    textAlign = TextAlign.Center, softWrap = false, maxLines = 1)
                              }
                              else
                              {
                                  Icon(ch.icon, "", Modifier.width(30.dp).height(30.dp), tint = wallyPurple)
                                  Spacer(Modifier.width(8.dp))
                                  Text(text = i18n(ch.textId), fontSize = fontSize, modifier = Modifier.wrapContentWidth(Alignment.CenterHorizontally, true),
                                    textAlign = TextAlign.Center, softWrap = false, maxLines = 1)
                              }

                          }
                      }
                  }
              }
          },
        ) {
            WallyTheme {
                Box(
                  modifier = Modifier.fillMaxSize().background(Color.White).padding(innerPadding),
                  contentAlignment = Alignment.Center
                ) {
                    SendSuccessAnimation()
                    SpecialTxSuccessAnimation()
                    ReceivedNexaAnimation()
                    VaultSuccessAnimation()

                    Column(modifier = Modifier.fillMaxSize()) {
                        if (isShowingRecoveryWarning.collectAsState().value)
                            RecoveryPhraseWarning(Modifier.clickable { isShowingRecoveryWarning.value = false })
                        UnlockTile(unlock)

                        // This will take up the most space but leave enough for the navigation menu
                        val mod = if (curScreen.isEntirelyScrollable)
                        {
                            Modifier.weight(1f).verticalScroll(scrollState).fillMaxWidth()
                        }
                        else
                        {
                            Modifier.weight(1f).fillMaxWidth().fillMaxHeight()
                        }
                        Box(
                          modifier = mod
                        ) {
                            LaunchedEffect(curScreen) {
                                // The vault screen is reached from Home and keeps the home chrome, so Home stays lit.
                                if (curScreen == ScreenId.TimeLock)
                                    lastClicked.value = ScreenId.Home.toString()
                                else if (curScreen != ScreenId.MoreMenu)
                                    lastClicked.value = curScreen.toString()
                            }
                            when (curScreen)
                            {
                                ScreenId.None -> HomeScreen(isShowingRecoveryWarning.collectAsState().value, accountPillViewModel, assetViewModel, accountUiDataViewModel, audio, unlock)
                                ScreenId.Splash -> run {} // splash screen is done at the top for max speed and to be outside of the theme
                                ScreenId.MoreMenu -> run {}
                                ScreenId.Home ->
                                {
                                    HomeScreen(isShowingRecoveryWarning.collectAsState().value, accountPillViewModel, assetViewModel, accountUiDataViewModel, audio, unlock)
                                }

                                ScreenId.Send -> withAccount { act -> withSendNavParams {
                                    val ssvm = sendScreenViewModel ?: viewModel { SendScreenViewModelImpl(act, unlock) }
                                    SendScreen(accountPillViewModel, it, ssvm, unlock)
                                } }
                                ScreenId.Receive ->
                                {
                                    ReceiveScreen(accountPillViewModel)
                                }

                                ScreenId.SplitBill -> SplitBillScreen()
                                ScreenId.NewAccount ->
                                {
                                    NewAccountScreen(accountGuiSlots.collectAsState(), devMode)
                                }

                                ScreenId.Settings -> SettingsScreen()
                                ScreenId.AccountDetails -> withUnlockedAccount {
                                    val asvm = viewModel { AccountStatisticsViewModel(accountPillViewModel.account) }
                                    AccountDetailScreen(asvm, accountPillViewModel)
                                }
                                ScreenId.Assets -> withAccount { AssetScreen(it) { hideMoreMenu() } }
                                ScreenId.Links -> LinksScreen()
                                ScreenId.TricklePayRegistrations -> {
                                    val subScreen = nav.currentSubState.collectAsState().value != null

                                    if (subScreen)
                                    {

                                        // TODO: Move the following butiness login code to ViewModel or Repository
                                        // the following code does not belong in a @Composable...
                                        val fromSession = nav.curData.collectAsState().value as? TricklePaySession
                                        if (fromSession == null)
                                        {
                                            displayErrorAndGoBack(S.TpNoSession)  // TODO make this no TP session
                                        }
                                        else
                                        {
                                            val toDomain = fromSession.proposedDomainChanges ?: if (fromSession.editDomain == true) fromSession.domain else null
                                            if (toDomain == null)
                                            {
                                                displayErrorAndGoBack(S.TpNoSession) // TODO: No Tp domain
                                            }
                                            else
                                            {
                                                val account: Account? = remember(fromSession, toDomain.accountName, toDomain.uoa, fromSession.domain?.accountName) {
                                                    wallyApp!!.accounts[toDomain.accountName] ?: wallyApp!!.accounts[fromSession.domain?.accountName]
                                                      ?: if (toDomain.uoa == "") wallyApp!!.primaryAccount
                                                         else wallyApp!!.accountsFor(toDomain.uoa).firstOrNull()
                                                }
                                                if (account == null) displayErrorAndGoBack(S.NoAccounts)
                                                else ConfigureTricklePayScreen(fromSession, toDomain, account)
                                            }
                                        }
                                    }
                                    else
                                    {
                                        TricklePayRegistrationsScreen()
                                    }
                                }
                                ScreenId.Identity -> withAccount { act ->
                                    val idsess = nav.curData.collectAsState().value as? IdentitySession ?: IdentitySession(null)
                                    IdentityScreen(idsess, nav)
                                }

                                ScreenId.IdentityEdit -> withAccount { act ->
                                    val target = when (val d = nav.curData.collectAsState().value)
                                    {
                                        is IdentityEditTarget -> d
                                        is IdentitySession -> identityEditTarget(d)
                                        else -> IdentityEditTarget(null)
                                    }
                                    IdentityEditScreen(act, nav, target.request, target.domain)
                                }

                                ScreenId.AddressHistory -> withAccount { AddressHistoryScreen(it, nav) }
                                ScreenId.TxHistory -> withAccount { TxHistoryScreen(it, nav) }
                                ScreenId.SpecialTxPerm -> withTp { act, ctp -> SpecialTxPermScreen(ctp, unlock) }
                                ScreenId.AssetInfoPerm -> withTp { act, ctp -> AssetInfoPermScreen(act, ctp, nav) }
                                ScreenId.SendToPerm -> withTp { act, ctp -> SendToPermScreen( ctp, nav) }
                                ScreenId.IdentityOp ->
                                {
                                    val idsess = nav.curData.collectAsState().value as? IdentitySession
                                    if (idsess != null)
                                    {
                                        if (idsess.newDomain) IdentityScreen(idsess, nav)
                                        else IdentityPermScreen(idsess, nav)
                                    }
                                    else nav.back()
                                }
                                ScreenId.CreateAssetOffer -> {
                                    val assetPerAccount = nav.curData.collectAsState().value as? AssetPerAccount
                                    if (assetPerAccount == null)
                                    {
                                        nav.back()
                                    }
                                    else
                                    {
                                        CreateAssetOfferScreen(assetPerAccount)
                                    }
                                }
                                ScreenId.AssetOffer -> {
                                    val offer = nav.curData.collectAsState().value as? AssetOffer
                                    if (offer == null)
                                    {
                                        nav.back()
                                    }
                                    else
                                    {
                                        AssetOfferScreen(nav, offer)
                                    }
                                }

                                ScreenId.TimeLock -> withAccount { act ->
                                    // ID by account name so switching between a mainnet, a testnet and a regtest account rebuilds the
                                    // VM (and its repo) against the new wallet's blockchain — the screen's unit label tracks it.
                                    val vm = viewModel(key = act.name) {
                                        TimeLockViewModel(act.timeLockVaults)
                                    }
                                    TimeLockScreen(accountPillViewModel, vm)
                                }

                                ScreenId.Alerts -> HomeScreen(isShowingRecoveryWarning.collectAsState().value, accountPillViewModel, assetViewModel, accountUiDataViewModel, audio, unlock)
                            }
                        }
                    }
                }
            }
        }
    }
    // The material theme for the whole app is set here.
}
