package info.bitcoinunlimited.www.wally.ui.views

import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurpleLight
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.ScreenId
import info.bitcoinunlimited.www.wally.ui.SyncViewModel
import info.bitcoinunlimited.www.wally.ui.SyncViewModelAccount
import info.bitcoinunlimited.www.wally.ui.SyncViewModelImpl
import info.bitcoinunlimited.www.wally.ui.accountGuiSlots
import info.bitcoinunlimited.www.wally.ui.nav
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurple
import info.bitcoinunlimited.www.wally.ui.theme.wallyTileHeader
import info.bitcoinunlimited.www.wally.ui.views.AccountPillViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.nexa.libnexakotlin.FiatFormat
import org.nexa.libnexakotlin.GetLog
import org.nexa.threads.millinow
import kotlin.math.absoluteValue
import kotlin.math.roundToInt
import kotlin.math.sign

private val LogIt = GetLog("wally.actpill")
/*
    Root class for BalanceViewModel used for testing
 */
abstract class BalanceViewModel(val dispatcher: CoroutineDispatcher = Dispatchers.Main): ViewModel()
{
    abstract @Composable fun cBalanceString(): String
    abstract fun balanceString(): String

    abstract @Composable fun cFiatBalance():String
    abstract fun fiatBalance():String

    // Set which account's balance we are tracking
    abstract fun setAccount(act: Account)

    // abstract fun setFiatBalance()
    abstract fun observeBalance()
    abstract fun observeSelectedAccount()
}

class BalanceViewModelFake: BalanceViewModel()
{
    override @Composable fun cBalanceString(): String = "fake balance"
    override fun balanceString(): String = "fake balance"
    override @Composable fun cFiatBalance():String = "fake fiat bal"
    override fun fiatBalance():String = "fake fiat bal"

    override fun setAccount(act: Account) {}
    override fun observeBalance() {}
    override fun observeSelectedAccount() {}
}


class BalanceViewModelImpl(val account : MutableStateFlow<Account?>): BalanceViewModel()
{
    constructor(act: Account?) : this(MutableStateFlow(act))
    var balanceJob: Job? = null
    var accountJob: Job? = null

    override @Composable fun cBalanceString(): String
    {
        val act = account.collectAsState().value
        if (act == null) return i18n(S.loading)
        val bal = act.balanceState.collectAsState()
        val bg = bal.value ?: return i18n(S.loading)
        return act.cryptoFormat.format(bg)
    }


    override fun balanceString(): String
    {
        val act = account.value
        if (act == null) return i18n(S.loading)
        val bal = act.balanceState
        val bg = bal.value ?: return i18n(S.loading)
        return act.cryptoFormat.format(bg)
    }

    init {
        account.value?.let { act ->
            observeBalance()
        }
    }

    override fun setAccount(act: Account)
    {
        onCleared()
        account.value = act
        observeBalance()
    }

    override @Composable fun cFiatBalance():String
    {
        val act = account.collectAsState().value
        if (act == null) return ""

        if (!act.wallet.chainSelector.isMainNet) return ""

        val bal = act.balanceState.collectAsState()
        val qty = bal.value ?: return i18n(S.loading)

        val fpc = act.fiatPerCoinObservable.collectAsState().value
        val fiatDisplay = qty * fpc
        val ret = if (fpc <= 0) // Usd value is not fetched
            ""
        else
            FiatFormat.format(fiatDisplay)
        return ret
    }
    override fun fiatBalance():String
    {
        val act = account.value
        if (act == null) return ""
        if (!act.wallet.chainSelector.isMainNet) return ""  // see cFiatBalance

        val bal = act.balanceState
        val qty = bal.value ?: return i18n(S.loading)

        val fpc = act.fiatPerCoinObservable.value
        val fiatDisplay = qty * fpc
        val ret = if (fpc <= 0) // Usd value is not fetched
            ""
        else
            FiatFormat.format(fiatDisplay)
        return ret
    }

    override fun observeSelectedAccount()
    {
        accountJob?.cancel()
        accountJob = viewModelScope.launch(dispatcher) {
            wallyApp!!.focusedAccount.onEach {
                it?.let { account ->
                    setAccount(it)
                }
            }.launchIn(this)
        }
    }

    override fun observeBalance()
    {
        balanceJob?.cancel()
        balanceJob = viewModelScope.launch(dispatcher) {
            account.value?.balanceState?.onEach {
                // setFiatBalance()
            }?.launchIn(this)
        }
    }

    override fun onCleared()
    {
        super.onCleared()
        balanceJob?.cancel()
        accountJob?.cancel()
    }
}


abstract class AccountPillViewModel(val account: MutableStateFlow<Account?>, val dispatcher: CoroutineDispatcher = Dispatchers.Main): ViewModel()
{
    abstract val balance: BalanceViewModel
    abstract val otherBalance: BalanceViewModel  // balance of the other (being dragged) account pill
    abstract val sync: SyncViewModel
    // Set which account's balance we are tracking
    abstract fun setAccount(act: Account?)

    // The account choices to show in the pill.  If null, allow swiping through all visible accounts
    /** The accounts the pill can be dragged to (null: all of them); observed ([choicesState]), so the pill redraws when they change */
    val choicesState = MutableStateFlow<List<Account>?>(null)
    var choices:List<Account>?
        get() = choicesState.value
        set(v)
        {
            choicesState.value = v
            if ((v!=null)&&(account.value == null)&&(v.isNotEmpty())) this.setAccount(v.first())
        }

    @Composable
    fun AccountPillHeader(act: Account?)
    {
        val bal = if (act == account.collectAsState().value) balance else otherBalance
        val currencyCode = act?.currencyCode ?: " "
        // If no account is available, do not show the pill
        //if (act == null) return
        RecomposeCounter("Ptile ")
        Row(
          modifier = Modifier.wrapContentHeight()
        ) {
            FittedText(2, 4.sp, wallyTileHeader()) { mod, ts, onTlr ->
                Text(
                  text = currencyCode,
                  style = ts,
                  textAlign = TextAlign.Center,
                  modifier = mod.testTag("AccountPillCurrencyCode"),
                  onTextLayout = onTlr
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                  text = bal?.cBalanceString() ?: " ",
                  style = ts,
                  textAlign = TextAlign.Center,
                  modifier = mod.testTag("AccountPillBalance"),
                  onTextLayout = onTlr
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
          modifier = Modifier.wrapContentHeight()
        ) {
            val fiatBalance = bal?.cFiatBalance() ?: " "
            if (fiatBalance.isNotEmpty())
            {
                Text(
                  text = fiatCurrencyCode,
                  style = MaterialTheme.typography.labelLarge.copy(
                    color = Color.White,
                    fontWeight = FontWeight.Bold
                  ),
                  textAlign = TextAlign.Center,
                  modifier = Modifier.testTag("AccountPillFiatCurrencyCode") // Added test tag
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                  text = fiatBalance,
                  style = MaterialTheme.typography.labelLarge.copy(
                    color = Color.White
                  ),
                  textAlign = TextAlign.Center,
                  modifier = Modifier.testTag("AccountPillFiatBalance") // Added test tag
                )
                Spacer(Modifier.width(12.dp))
                VerticalDivider(
                  color = Color.White,
                  modifier = Modifier
                    .width(1.dp)
                    .height(12.dp)
                    .align(Alignment.CenterVertically)
                )
                Spacer(Modifier.width(12.dp))
            }
            Text(
              text = act?.name ?: " ",
              style = MaterialTheme.typography.labelLarge.copy(
                color = Color.White,
                fontWeight = FontWeight.Bold
              ),
              textAlign = TextAlign.Center,
              modifier = Modifier.testTag("AccountPillAccountName")
            )
            Spacer(Modifier.width(12.dp))
            VerticalDivider(
              color = Color.White,
              modifier = Modifier
                .width(1.dp)
                .height(12.dp)
                .align(Alignment.CenterVertically)
            )
            Spacer(Modifier.width(12.dp))
            Syncing(Color.White, sync)
        }
    }

    @Composable
    protected fun renderPill(
        act: Account?,
        animatedOffset: Float,
        buttonsEnabled: Boolean = true,
        contractLine: (@Composable () -> Unit)? = null,
        draggable: Boolean = false,
    )
    {
        // Fast Sync now runs automatically (see CommonApp.autoFastForwardFocusedAccount), so no manual button is shown.
        // The exception is an account where the user chose the careful (slow) sync at recovery (autoFastForwardSuppressed):
        // there we surface the manual Fast Sync button so they can opt back in.
        val curSync = act?.wallet?.chainstate?.syncedDate ?: 0
        val offerFastForward = (millinow() / 1000 - curSync) > OFFER_FAST_FORWARD_GAP
        // act.fastforward is a plain var (not Compose-observable), so observe fastForwardStatusState instead -- it is
        // non-null for the duration of a fast-forward -- otherwise the buttons won't recompose/hide while one runs.
        val ffStatusFlow = remember(act) { act?.fastForwardStatusState ?: MutableStateFlow<String?>(null) }
        val isFastForwarding = ffStatusFlow.collectAsState().value != null

        val roundedCorner = 16.dp
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(
              modifier = Modifier.offset { IntOffset(animatedOffset.roundToInt(), 0) }
                .shadow(
                  elevation = 4.dp,
                  shape = RoundedCornerShape(roundedCorner),
                  clip = false,
                )
                .clip(RoundedCornerShape(roundedCorner))
                .background(wallyPurple)
                .wrapContentHeight()
                .fillMaxWidth(0.95f)
                .background(
                  // Inside a contract the pill fades from the account's purple into that contract's
                  // color, so the contract line at its foot reads as part of the contract, not the account.
                  if (contractLine != null)
                      Brush.verticalGradient(listOf(wallyPurple, ui.timeLockVaultDeep))
                  else
                      Brush.linearGradient(
                        colors = listOf(
                          wallyPurple,
                          Color.White.copy(alpha = 0.2f)
                        ),
                        start = Offset(0f, 0f),
                        end = Offset(Float.POSITIVE_INFINITY, 0f)
                      )
                )
                // When it can be dragged to another account: a small light purple triangle at the middle of each side, pointing out
                .drawWithContent {
                    drawContent()
                    if (draggable)
                    {
                        val w = 10.dp.toPx()  // how far each points out
                        val h = 24.dp.toPx() // and its height
                        val edge = 4.dp.toPx()  // from the pill's edge
                        val cy = size.height / 2
                        val left = Path().apply { moveTo(edge, cy); lineTo(edge + w, cy - h / 2); lineTo(edge + w, cy + h / 2); close() }
                        val right = Path().apply {
                            moveTo(size.width - edge, cy); lineTo(size.width - edge - w, cy - h / 2); lineTo(size.width - edge - w, cy + h / 2); close()
                        }
                        drawPath(left, wallyPurpleLight, alpha = 0.45f)  // faint: a hint, not a control
                        drawPath(right, wallyPurpleLight, alpha = 0.45f)
                    }
                }
                .padding(
                  horizontal = 4.dp,
                  vertical = 8.dp
                ),
              horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(Modifier.height(8.dp))
                AccountPillHeader(act)
                if (buttonsEnabled)
                {
                    Spacer(Modifier.height(4.dp))
                    Row(
                      modifier = Modifier.fillMaxWidth().wrapContentHeight(),
                      horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        val verticalDividerModifier = Modifier
                          .width(1.dp)
                          .height(40.dp)
                          .padding(vertical = 2.dp)
                          .align(Alignment.CenterVertically)

                        IconTextButton(
                          icon = Icons.Outlined.ArrowUpward,
                          modifier = Modifier.weight(1f).testTag("SendButton"),
                          description = i18n(S.Send),
                        ) {
                            nav.go(ScreenId.Send)
                        }
                        VerticalDivider(
                          color = Color.White,
                          modifier = verticalDividerModifier
                        )
                        IconTextButton(
                          icon = Icons.Outlined.ArrowDownward,
                          modifier = Modifier.weight(1f).testTag("ReceiveButton"),
                          description = i18n(S.Receive)
                        ) {
                            nav.go(ScreenId.Receive)
                        }
                        // Desktop only (no paste thumb button there): paste, as the screen's paste button (or Ctrl+V) would
                        if (platform().usesMouse)
                        {
                            val clipboard = LocalClipboardManager.current
                            VerticalDivider(
                              color = Color.White,
                              modifier = verticalDividerModifier
                            )
                            IconTextButton(
                              icon = Icons.Outlined.ContentPaste,
                              modifier = Modifier.weight(1f).testTag("PasteButton"),
                              description = i18n(S.paste)
                            ) {
                                info.bitcoinunlimited.www.wally.ui.pasteFromKeyboard(clipboard.getText()?.text)
                            }
                        }
                        VerticalDivider(
                          color = Color.White,
                          modifier = verticalDividerModifier
                        )
                        IconTextButton(
                          icon = Icons.AutoMirrored.Outlined.CallSplit,
                          modifier = Modifier.weight(1f).testTag("SplitBillButton"),
                          description = i18n(S.title_split_bill),
                          rotateIcon = true
                        ) {
                            nav.go(ScreenId.SplitBill)
                        }
                        // Refresh checks for transactions the (leaky) slow sync may have missed, and sits to the left of
                        // Account (second from the right).  The exception is a suppressed account (user chose careful slow
                        // sync at recovery) that is behind: there we show Fast Forward instead as the explicit opt-out.
                        // While a fast-forward is in flight we show neither, so the user can't re-press and interrupt it.
                        val showFastForward = act?.autoFastForwardSuppressed == true && offerFastForward && !isFastForwarding
                        val showRefresh = !isFastForwarding && !showFastForward
                        if (showFastForward)
                        {
                            VerticalDivider(
                              color = Color.White,
                              modifier = verticalDividerModifier
                            )
                            IconTextButton(
                              icon = Icons.Outlined.FastForward,
                              modifier = Modifier.weight(1f).testTag("FastSyncButton"),
                              description = i18n(S.fastSync)
                            ) {
                                act?.let {
                                    displayNotice(S.fastSync)   // confirm the manual press (auto fast-forward stays silent)
                                    it.autoFastForwardSuppressed = false
                                    fastForwardAccount(it)
                                }
                            }
                        }
                        else if (showRefresh)
                        {
                            VerticalDivider(
                              color = Color.White,
                              modifier = verticalDividerModifier
                            )
                            IconTextButton(
                              icon = Icons.Outlined.Refresh,
                              modifier = Modifier.weight(1f),
                              description = i18n(S.refresh)
                            ) {
                                act?.let {
                                    displayNotice(S.searchNotice)     // confirm the manual press
                                    // Go straight to the fast-forward: the Electrum search finds missing txs directly, and it sets
                                    // the fast-forward status synchronously so the icon hides immediately.  We deliberately skip the
                                    // rediscover rewind that the menu "Search for Missing Transactions" does -- it is slow (seconds on
                                    // older devices) and gets preempted by the fast-forward anyway.
                                    fastForwardAccount(it)
                                }
                            }
                        }
                        VerticalDivider(
                          color = Color.White,
                          modifier = verticalDividerModifier
                        )
                        IconTextButton(
                          icon = Icons.Outlined.ManageAccounts,
                          modifier = Modifier.weight(1f).testTag("AccountButton"),
                          description = i18n(S.account)
                        ) {
                            nav.go(ScreenId.AccountDetails)
                        }
                    }
                }
                else
                    Spacer(Modifier.height(8.dp))
                contractLine?.let {
                    Box(
                      modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .height(1.dp)
                        .background(Color.White.copy(alpha = 0.22f)),
                    )
                    Spacer(Modifier.height(10.dp))
                    it()
                    Spacer(Modifier.height(2.dp))
                }
            }
        }
    }

    fun nextAct(dir: Float, cur: Account?, actLst: List<Account>?): Account?
    {
        actLst?.let {
            if (actLst.isNotEmpty())
            {
                val myIdx = actLst.indexOf(cur)
                if (myIdx != -1)
                {
                    val newIdx = (myIdx + (if (dir > 0) 1 else if (dir<0) -1 else 0)).mod(actLst.size)
                    // LogIt.info("nextAct() index: $newIdx act: ${actLst[newIdx].name}")
                    return actLst[newIdx]
                }
                else
                {
                    // LogIt.info("nextAct() current account does not exist in the list")
                    return actLst[0]
                }
            }
            // LogIt.info("nextAct() list is empty")
        }
        // LogIt.info("nextAct() list is null")
        return account.value
    }

    @Composable
    fun draw(buttonsEnabled: Boolean = true, contractLine: (@Composable () -> Unit)? = null)
    {
        val ANI_DUR = 300
        val act = account.collectAsState().value
        var boxSize by remember { mutableStateOf(IntSize.Zero) }
        val scope = rememberCoroutineScope()

        val tw = tween<Float>(ANI_DUR.toInt(), easing = LinearOutSlowInEasing)
        val animatedOffset = remember { Animatable(0f) }

        var dupSide by remember { mutableStateOf(0f)}
        var midSnap by remember { mutableStateOf(false) }

        val allAccounts = accountGuiSlots.collectAsState().value
        val curChoices = choicesState.collectAsState().value
        var actLst: List<Account> = curChoices ?: allAccounts

        Box(modifier = Modifier.fillMaxWidth().onSizeChanged { boxSize = it }.pointerInput(Unit) {
            var dragAmount = 0f
            val velocityTracker = VelocityTracker()
            detectHorizontalDragGestures(
              onDragStart = { dragAmount = 0f; scope.launch { animatedOffset.stop()} },
              onDragEnd = {
                  var changed = false
                  LogIt.info("velocity ${velocityTracker.calculateVelocity()}")
                  if ((dragAmount.absoluteValue >= boxSize.width / 5)||(velocityTracker.calculateVelocity().x.absoluteValue>1000))  // dragged far enough or quickly enough
                  {
                      wallyApp?.let {
                          if (account.value == null)  // how would this happen if the pill is showing, but anyway set to first or last depending on swipe dir.
                          {
                              if (actLst.isNotEmpty())
                              {
                                  changed = true
                              }
                          }
                          else
                          {
                              changed = true
                          }
                      }
                  }
                  if (!changed) // let it relax back
                  {
                      scope.launch {
                            animatedOffset.animateTo(0f)
                      }
                  }
                  else  // switching
                  {
                      val velocity = velocityTracker.calculateVelocity().x
                      scope.launch {
                          // Animate the box entirely off the screen, pulling the other one into the center
                          animatedOffset.animateTo(boxSize.width.toFloat() * dragAmount.sign, tw, velocity)
                          // reload the current list of accounts whenever I finish a drag
                          actLst = choices ?: accountGuiSlots.value
                          // go to the next account
                          val nextAccount = nextAct(dupSide, account.value, actLst)
                          midSnap = true  // Tell the render to use the same account for both pills since we are transitioning them
                          setAccount(nextAccount)
                          delay(100)
                          // Now snap the original box right on top of the other one, resetting the position
                          animatedOffset.snapTo(0f)
                          dupSide = 0f
                          midSnap = false
                      }
                  }
              },
              onHorizontalDrag = { change, delta ->
                  change.consume() // mark gesture as handled
                  dragAmount += delta
                  if (dragAmount < 0) dupSide = 1f else dupSide = -1f
                  velocityTracker.addPosition(change.uptimeMillis, change.position)
                  scope.launch {
                      animatedOffset.snapTo(dragAmount) // drag directly
                  }
              }
            )
        }) {
            // Renders the main pill
            // It can be dragged to another account if there is another
            val draggable = actLst.distinct().size > 1
            renderPill(act, animatedOffset.value, buttonsEnabled, contractLine, draggable)
            // Renders the pill next to the main one during a drag
            if (dupSide != 0f)
            {
                val curAct = account.collectAsState().value
                val a = if (midSnap) curAct else nextAct(dupSide, curAct, actLst)
                if (a!=null) otherBalance.setAccount(a)
                renderPill(a, animatedOffset.value + (dupSide * boxSize.width), buttonsEnabled, contractLine, draggable)
            }
        }
    }
}

class AccountPillViewModelFake(account: MutableStateFlow<Account?>, override val balance: BalanceViewModel = BalanceViewModelImpl(account), override val sync: SyncViewModel = SyncViewModelImpl()): AccountPillViewModel(account)
{
    override val otherBalance: BalanceViewModel = balance
    override fun setAccount(act: Account?) {}
}

class AccountPill(account: MutableStateFlow<Account?>): AccountPillViewModel(account)
{
    constructor(act: Account?) : this(MutableStateFlow(act))

    constructor(actChoices: List<Account>):this(MutableStateFlow(actChoices.firstOrNull()))
    {
        choices = actChoices
    }

    override val balance = BalanceViewModelImpl(account.value)
    override val otherBalance = BalanceViewModelImpl(account.value)
    override val sync = SyncViewModelAccount(account)

    override fun setAccount(act: Account?)
    {
        if (choices?.contains(act) == false)
        {
            LogIt.info("setting pill to an out-of-bounds account")
        }
        if (act!=null) balance.setAccount(act)
        account.value = act
    }

    var job: Job? = viewModelScope.launch(dispatcher) {
        account.onEach {
            if (it != null) balance.setAccount(it)
        }.launchIn(this)
    }

    override fun onCleared()
    {
        super.onCleared()
        job?.cancel()
    }
}
