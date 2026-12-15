@file:OptIn(ExperimentalUnsignedTypes::class)

package info.bitcoinunlimited.www.wally.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastJoinToString
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import info.bitcoinunlimited.www.wally.*
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import info.bitcoinunlimited.www.wally.ui.theme.WallyDivider
import info.bitcoinunlimited.www.wally.ui.views.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.nexa.libnexakotlin.*
import wpw.src.generated.resources.Res
import kotlin.random.Random

val VisualOverflowKey = SemanticsPropertyKey<Boolean>("VisualOverflow")
var SemanticsPropertyReceiver.visualOverflow by VisualOverflowKey

enum class AccountAction
{
    Delete, Search, Rediscover, RediscoverBlockchain, Reassess, RecoveryPhrase, PrimaryAccount, PinChange
}

private val LogIt = GetLog("wally.ui.AccountDetailScreen")

data class AccountStatistics(
  val chainState: GlueWalletBlockchain?,
  val stat: Wallet.WalletStatistics,
  val synced: Int = if (chainState?.isSynchronized() == true) S.synced else S.unsynced,
  val chainName: String = chainState?.chain?.name ?: "",
  val syncStatus: String = i18n(S.AccountBlockchainSync) % mapOf(
    "sync" to i18n(synced),
    "chain" to chainName,
  ),
  val latestBlockTimeHeight: String = if (chainState != null)
  {
      i18n(S.AccountBlockchainDetails) % mapOf(
        "actBlock" to chainState.syncedHeight.toString(),
        "actBlockDate" to epochToDate(chainState.syncedDate),
        "chainBlockCount" to chainState.chain.curHeight.toString()
      )
  }
  else
      "",
  val preHistory: String = if (chainState != null)
  {
      i18n(S.AccountEarliestActivity) % mapOf(
        "actPrehistoryBlock" to chainState.prehistoryHeight.toString(),
        "actPrehistoryDate" to epochToDate(chainState.prehistoryDate)
      )
  }
  else
      "",
  val prehistory: String = if (chainState != null)
      i18n(S.AccountEarliestActivity) % mapOf(
        "actPrehistoryBlock" to chainState.prehistoryHeight.toString(),
        "actPrehistoryDate" to epochToDate(chainState.prehistoryDate)
      )
  else
      "",
  val peerCountNames: String = if (chainState != null)
  {
      val cnxnLst = chainState.chain.net.mapConnections { it.name }
      val trying:List<String> = if (chainState.chain.net is MultiNodeCnxnMgr) (chainState.chain.net as MultiNodeCnxnMgr).initializingCnxns().map { it.name } else listOf()
      val peers = cnxnLst.joinToString(", ") + if (trying.isNotEmpty()) (" " + i18n(S.trying) + " " + trying.joinToString(", ")) else ""
      i18n(S.AccountBlockchainConnectionDetails) % mapOf(
        "num" to cnxnLst.size.toString(),
        "names" to peers
      )
  }
  else
      "",
  val firstLastSend: String = if (stat.lastSendHeight > 0L) i18n(S.FirstLastSend) % mapOf(
    "first" to (if (stat.firstSendHeight == Long.MAX_VALUE) "never" else stat.firstSendHeight.toString()),
    "last" to (if (stat.lastSendHeight==0L) "never" else stat.lastSendHeight.toString()))
  else
      i18n(S.FirstWithdraw) + " " + i18n(S.never),
  val firstLastReceive: String = if (stat.lastReceiveHeight > 0L) i18n(S.FirstLastReceive) % mapOf(
    "first" to (if (stat.firstReceiveHeight == Long.MAX_VALUE) "never" else stat.firstReceiveHeight.toString()),
    "last" to (if (stat.lastReceiveHeight == 0L) "never" else stat.lastReceiveHeight.toString()))
  else
      i18n(S.FirstDeposit) + " " + i18n(S.never)
)

fun rediscoverPeekActivity(secretWords: String, chainSelector: ChainSelector, aborter: Objectify<Boolean>): Pair<Long, Int>?
{
    val net = connectBlockchain(chainSelector).net
    var ec = retry(10) {
        val ec = net.getElectrum()
        //if (ec == null) millisleep(1000U)
        ec
    }

    try
    {
        if (aborter.obj) return null
        val passphrase = "" // TODO: support a passphrase
        val secret = generateBip39Seed(secretWords, passphrase)
        val addressDerivationCoin = Bip44AddressDerivationByChain(chainSelector)

        val earliestActivityP =
          searchFirstActivity({
              if (ec.open) return@searchFirstActivity ec
              ec = net.getElectrum()
              return@searchFirstActivity (ec)
          }, chainSelector, WALLET_RECOVERY_DERIVATION_PATH_FIRST_USE_DEPTH, {
              libnexa.deriveHd44ChildKey(secret, AddressDerivationKey.BIP44, addressDerivationCoin, 0, false, it).first
          }, { time, height ->
              true
          })
        return earliestActivityP
    }
    finally
    {
        net.returnElectrum(ec)
    }
}

open class AccountStatisticsViewModel(val account:MutableStateFlow<Account?>) : ViewModel()
{
    constructor(act: Account) : this(MutableStateFlow(act))

    val accountStats = MutableStateFlow<AccountStatistics?>(null)
    val curAddressText = MutableStateFlow<String>("")
    private var accountJob: Job? = null

    val rediscoverPrehistoryHeight = MutableStateFlow(0L)
    val rediscoverPrehistoryTime = MutableStateFlow(0L)
    var aborter = Objectify<Boolean>(false)


    init {
        observeAccount()
    }

    protected open fun observeAccount()
    {
        accountJob?.cancel()
        accountJob = viewModelScope.launch(
          Dispatchers.Default + CoroutineExceptionHandler { context, throwable ->
              LogIt.error(context.toString())
              LogIt.error(throwable.toString())
          }
        ) {
            account.onEach { selectedAccount ->
                selectedAccount?.let {
                    updateStats(selectedAccount)
                    fetchCurAddressText(selectedAccount)
                }
            }.launchIn(this)
        }
    }

    protected fun updateStats(account: Account)
    {
        val chainState = account.wallet.chainstate
        val stats = account.wallet.statistics()
        accountStats.value = AccountStatistics(chainState, stats)
    }

    protected fun fetchCurAddressText(account: Account)  // : Account)
    {
        curAddressText.value = ""  // Account changed so clear this pending a reload
        tlater {
            val curDest = account.wallet.getCurrentDestination()
            curAddressText.value = i18n(S.CurrentAddress) % mapOf(
                  "num" to curDest.index.toString(),
                  "addr" to curDest.address.toString()
                )
        }
    }

    override fun onCleared()
    {
        super.onCleared()
        accountJob?.cancel()
    }

    fun rediscoverWalletTx()
    {
        val acc = account.value
        if (acc == null) return
        // Launch a thread to find when the wallet was first used whenever this button is clicked
        val wal = acc.wallet
        val state = wal.chainstate
        if (state != null)
        {
            rediscoverPrehistoryTime.value = state.prehistoryDate
            rediscoverPrehistoryHeight.value = state.prehistoryHeight
            laterJob {
                aborter.obj = true  // abort any old searches
                aborter = Objectify<Boolean>(false)
                val ret = rediscoverPeekActivity(acc.getRecoveryPhrase(), wal.chainSelector, aborter)
                if (ret != null)
                {
                    val (time, height) = ret

                    state.prehistoryDate = time - (30 * 60)
                    rediscoverPrehistoryTime.value = state.prehistoryDate
                    state.prehistoryHeight = height.toLong() - 1
                    rediscoverPrehistoryHeight.value = state.prehistoryHeight
                }
            }
        }
    }
}

class AccountStatisticsViewModelFake(act: Account) : AccountStatisticsViewModel(act)
{
    // The real observer collects on Dispatchers.Default, which the UI test cannot settle on
    override fun observeAccount()
    {
        account.value?.let {
            updateStats(it)
            fetchCurAddressText(it)
        }
    }
}

/*
@Composable fun AccountDetailScreen(account: Account)
{
    AccountDetailScreen(AccountStatisticsViewModel(account))
}
 */

@Composable fun AccountDetailScreen(accountStatsViewModel: AccountStatisticsViewModel, ap: AccountPillViewModel)
{
    val account = accountStatsViewModel.account
    val act = account.collectAsState().value
    val action = nav.curData.collectAsState().value as AccountAction?

    if (act == null) nav.back()  // no account to show the details of
    else  // we have an account
    {
        val scrollState = rememberScrollState()
        ap.setAccount(act) // Whenever the account changes, push that to the pill

        Column(modifier = Modifier.verticalScroll(scrollState)) {
            Spacer(Modifier.height(16.dp))
            ap.draw(buttonsEnabled = true)
            Spacer(Modifier.height(2.dp))
            Spacer(modifier = Modifier.height(4.dp))
            AccountActionButtons(
              viewModel = accountStatsViewModel,
              acc = act,
              txHistoryButtonClicked = { nav.go(ScreenId.TxHistory) },
              accountDeleted = {
                  nav.back()
                  triggerAssignAccountsGuiSlots()
              },
              accAction = action
            )
            Spacer(modifier = Modifier.height(4.dp))
            WallyDivider()
            TxStatistics(accountStatsViewModel, { nav.go(ScreenId.AddressHistory) }, { nav.go(ScreenId.TxHistory) })
            Spacer(modifier = Modifier.height(4.dp))
            AccountStatisticsCard(accountStatsViewModel)
        }
    }
}

@Composable
fun AccountStatisticsCard(viewModel: AccountStatisticsViewModel)
{
    val accountStats = viewModel.accountStats.collectAsState().value

    if (accountStats != null)
        Card(
          modifier = Modifier
            .padding(16.dp)
            .fillMaxWidth(),
          colors = CardDefaults.cardColors(
            containerColor = Color.White,
          ),
          shape = RoundedCornerShape(12.dp),
          elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(
              modifier = Modifier.padding(16.dp)
            ) {
                Text(i18n(S.AccountStatistics), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                      imageVector = Icons.Default.Public,
                      contentDescription = "Blockchain status",
                      modifier = Modifier.size(24.dp),
                      tint = Color.Gray
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                      text = accountStats.syncStatus,
                      style = MaterialTheme.typography.bodyMedium
                    )
                }
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  modifier = Modifier.padding(top = 8.dp)
                ) {
                    Icon(
                      imageVector = Icons.Default.DateRange,
                      contentDescription = "Date",
                      modifier = Modifier.size(24.dp),
                      tint = Color.Gray
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                          text = accountStats.latestBlockTimeHeight,
                          style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                          text = accountStats.prehistory,
                          style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                      imageVector = Icons.Default.NetworkCheck,
                      contentDescription = "Nodes",
                      modifier = Modifier.size(24.dp),
                      tint = Color.Gray
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                      text = accountStats.peerCountNames,
                      style = MaterialTheme.typography.bodyMedium
                    )
                }
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  modifier = Modifier.padding(top = 8.dp)
                ) {
                    Icon(
                      imageVector = Icons.Default.AlternateEmail,
                      contentDescription = "Address",
                      modifier = Modifier.size(24.dp),
                      tint = Color.Gray
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                      text = viewModel.curAddressText.collectAsState().value,
                      style = MaterialTheme.typography.bodyMedium
                    )
                }
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  modifier = Modifier.padding(top = 8.dp)
                ) {
                    Icon(
                      imageVector = Icons.Default.ArrowUpward,
                      contentDescription = "Withdraw",
                      modifier = Modifier.size(24.dp),
                      tint = Color.Gray
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                      text = accountStats.firstLastSend,
                      style = MaterialTheme.typography.bodyMedium
                    )
                }
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  modifier = Modifier.padding(top = 8.dp)
                ) {
                    Icon(
                      imageVector = Icons.Default.ArrowDownward,
                      contentDescription = "Deposit",
                      modifier = Modifier.size(24.dp),
                      tint = Color.Gray
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                      text = accountStats.firstLastReceive,
                      style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
}

@Composable
fun AccountFirstLastSendIterati(stat: Wallet.WalletStatistics)
{
    val firstLastSend = i18n(S.FirstLastSend) % mapOf(
      "first" to (if (stat.firstSendHeight == Long.MAX_VALUE) "never" else stat.firstSendHeight.toString()),
      "last" to (if (stat.lastSendHeight == 0L) "never" else stat.lastSendHeight.toString()))
    val firstLastReceive = i18n(S.FirstLastReceive) % mapOf(
      "first" to (if (stat.firstReceiveHeight == Long.MAX_VALUE) "never" else stat.firstReceiveHeight.toString()),
      "last" to (if (stat.lastReceiveHeight == 0L) "never" else stat.lastReceiveHeight.toString()))
    val fontSize = if (platform().spaceConstrained && !platform().landscape) FontScale(0.80) else FontScale(1.0)
    Text(firstLastSend, fontSize = fontSize)
    Text(firstLastReceive, fontSize = fontSize)
}


@Composable
fun TxStatistics(viewModel: AccountStatisticsViewModel, onAddressesButtonClicked: () -> Unit, onTxHistoryButtonClicked: () -> Unit)
{
    val stat = viewModel.accountStats.collectAsState().value?.stat

    if (stat != null)
        Column {
            Text("  " + (i18n(S.AccountNumUtxos) % mapOf("num" to stat.numUnspentTxos.toString())) + "  ", modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            Row(
              modifier = Modifier.padding(0.dp).fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceEvenly,
              verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                  content = { Text("  " + (i18n(S.AccountNumAddresses) % mapOf("num" to stat.numUsedAddrs.toString())) + "  ", color = Color.White) },
                  onClick = { onAddressesButtonClicked() }
                )

                Button(
                  content = { Text("  " + (i18n(S.AccountNumTx) % mapOf("num" to stat.numTransactions.toString())) + "  ", color = Color.White) },
                  onClick = { onTxHistoryButtonClicked() }
                )
            }
        }
}


@Composable
fun AccountActionButtons(viewModel: AccountStatisticsViewModel, acc: Account, txHistoryButtonClicked: () -> Unit, accountDeleted: () -> Unit, accAction: AccountAction?)
{
    val accountAction: MutableState<AccountAction?> = remember { mutableStateOf(accAction) }
    LaunchedEffect(accAction)
    {
        accountAction.value = accAction
    }
    var checked by remember { mutableStateOf(acc.flags and ACCOUNT_FLAG_REUSE_ADDRESSES == 0UL) }

    fun displayNoticePrimaryAccount(name: String)
    {
        displayNotice(i18n(S.primaryAccountSuccess) % mapOf("name" to name))
    }

    Column(
      modifier = Modifier.fillMaxWidth(),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (accountAction.value == null)
        {
            WallySwitchRow(checked, S.AutomaticNewAddress, "addressPrivacy")
            {
                checked = it

                if (!checked)
                    acc.flags = acc.flags or ACCOUNT_FLAG_REUSE_ADDRESSES
                else
                    acc.flags = acc.flags and ACCOUNT_FLAG_REUSE_ADDRESSES.inv()
                tlater {  // Can't be in UI thread
                    acc.saveAccountFlags()
                }
            }


            val mod = Modifier.fillMaxWidth(0.90f)
            OutlinedButton(content = { Text(i18n(S.txHistoryButton), textAlign = TextAlign.Center) }, onClick = txHistoryButtonClicked, modifier = mod)
            OutlinedButton(content = { Text(i18n(S.SetChangePin), textAlign = TextAlign.Center) }, onClick = {
                accountAction.value = AccountAction.PinChange
            }, modifier = mod.testTag("SetChangePinButton"))
            if (wallyApp?.nullablePrimaryAccount != acc)    // it not primary
                OutlinedButton(content = { Text(i18n(S.setAsPrimaryAccountButton), textAlign = TextAlign.Center) }, onClick = {
                    accountAction.value = AccountAction.PrimaryAccount
                }, modifier = mod)
            OutlinedButton(content = { Text(i18n(S.assessUnconfirmed), textAlign = TextAlign.Center) }, onClick = {
                accountAction.value = AccountAction.Reassess
            }, modifier = mod)
            OutlinedButton(content = { Text(i18n(S.searchWalletTx), textAlign = TextAlign.Center) }, onClick = {
                accountAction.value = AccountAction.Search
                viewModel.rediscoverWalletTx()
                                                                                 }, modifier = mod)
            OutlinedButton(content = { Text(i18n(S.ViewRecoveryPhrase), textAlign = TextAlign.Center) }, onClick = {
                accountAction.value = AccountAction.RecoveryPhrase
            }, modifier = mod)
            OutlinedButton(content = { Text(i18n(S.deleteWalletAccount), textAlign = TextAlign.Center) }, onClick = {
                accountAction.value = AccountAction.Delete
            }, modifier = mod)

            if (devMode)
            {
                OutlinedButton(content = { Text(i18n(S.rediscoverWalletTx), textAlign = TextAlign.Center) }, onClick = {
                    accountAction.value = AccountAction.Rediscover
                    viewModel.rediscoverWalletTx()
                    }, modifier = mod)
                OutlinedButton(content = { Text(i18n(S.rediscoverBlockchain), textAlign = TextAlign.Center) }, onClick = {
                    accountAction.value = AccountAction.RediscoverBlockchain
                }, modifier = mod)
                /*  Messes up the account prehistory to see if rediscover properly corrects it
            WallyBoringTextButton("DEV: randomize prehistory") {
                acc.wallet.chainstate?.prehistoryHeight = Random.nextLong(-10L, 100000L)
                acc.wallet.chainstate?.prehistoryDate = 0
            }
             */
            }
        }
        else
        {
            when (accountAction.value)
            {
                AccountAction.PinChange ->
                {
                    Card(
                      modifier = Modifier
                        .padding(12.dp)
                        .fillMaxWidth(),
                      colors = CardDefaults.cardColors(
                        containerColor = Color.White,
                      ),
                      shape = RoundedCornerShape(12.dp),
                      elevation = CardDefaults.cardElevation(2.dp)
                    ) {
                        Column(
                          modifier = Modifier.fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 0.dp)
                        ) {
                            AccountDetailChangePinView(acc,
                              {
                                  displayError(it)
                              },
                              {
                                  displayNotice(it)
                              },
                              {
                                  accountAction.value = null
                              }
                            )
                        }
                    }
                }

                AccountAction.RecoveryPhrase ->
                {
                    RecoveryPhraseView(acc) {
                        accountAction.value = null
                    }
                }

                AccountAction.Reassess -> GeneralConfirmationCard(
                  i18n(S.assessUnconfirmed),
                  {
                    Text(
                      text = i18n(S.reassessConfirmation),
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                      style = MaterialTheme.typography.bodySmall
                    )
                  }
                ) { accepted ->
                    accountAction.value = null
                    if (accepted)
                        tlater("cleanUnconfirmed") {
                            try
                            {
                                // Ask the network about each: one that was mined (without this wallet's sync noticing) is recorded as confirmed,
                                // one still in a mempool is kept, and the rest are forgotten
                                val w = acc.wallet
                                if (w is CommonWallet) w.reassessUnconfirmed() else w.cleanUnconfirmed()
                                acc.wallet.cleanReserved()
                                displayNotice(S.unconfAssessmentNotice)
                            }
                            catch (e: Exception)
                            {
                                displayError(e.message ?: e.toString())
                            }
                        }
                }

                AccountAction.RediscoverBlockchain ->
                {
                    GeneralConfirmationCard(
                      i18n(S.rediscoverWalletTx),
                      {
                        Text(
                          text = i18n(S.rediscoverConfirmation),
                          color = MaterialTheme.colorScheme.onSurfaceVariant,
                          style = MaterialTheme.typography.bodySmall
                        )
                      }
                    ) {
                        if (it)
                        {
                            tlater("rediscoverBlockchain") {
                                val bc = acc.wallet.blockchain
                                // If you reset the wallet first, it'll start rediscovering the existing blockchain before it gets reset.
                                bc.rediscover()
                                for (c in wallyApp!!.accounts)  // Rediscover tx for EVERY account using this blockchain
                                {
                                    val act = c.value
                                    if (act.wallet.blockchain == bc)
                                        act.wallet.rediscover(false, true)
                                }
                            }
                            displayNotice(S.rediscoverNotice)
                        }
                        accountAction.value = null
                    }
                }

                AccountAction.Delete -> GeneralConfirmationCard(
                  i18n(S.deleteWalletAccount),
                  {
                    Text(
                      text = i18n(S.deleteConfirmation) % mapOf("accountName" to acc.name, "blockchain" to acc.currencyCode),
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                      style = MaterialTheme.typography.bodySmall
                    )
                  }
                ) {
                    if (it)
                    {
                        // deleteAccount returns once the account is gone from the UI; slow teardown is async.
                        wallyApp!!.deleteAccount(acc)
                        displayNotice(S.accountDeleteNotice)
                        accountDeleted()
                        noSelectedAccount()  // If we are in the account details, this account is selected.  We need to unselect it.
                    }
                    accountAction.value = null
                }

                AccountAction.Rediscover ->
                {
                    val wal = acc.wallet
                    val state = wal.chainstate

                    GeneralConfirmationCard(
                      i18n(S.searchWalletTx),
                      {
                        if (state != null)
                        {
                            val dateString = epochToDate(viewModel.rediscoverPrehistoryTime.collectAsState().value)
                            Spacer(Modifier.height(8.dp))
                            Text(i18n(S.FirstUse) % mapOf("date" to dateString))
                            Text(i18n(S.Block) % mapOf("block" to viewModel.rediscoverPrehistoryHeight.collectAsState().value.toString()))
                            Spacer(Modifier.height(8.dp))
                        }
                        Text(
                          text = i18n(S.rediscoverConfirmation),
                          color = MaterialTheme.colorScheme.onSurfaceVariant,
                          style = MaterialTheme.typography.bodySmall
                        )
                      }
                    ) {
                        if (it)
                        {
                            tlater("rediscover") {
                                displayNotice(S.rediscoverNotice)
                                // Abort any in-flight (auto-)fast-forward so it can't race this rediscover or write a stale
                                // sync point over the freshly-zeroed wallet, and re-arm so the rediscover auto-triggers one fresh fast-forward.
                                acc.fastforward?.obj = true
                                acc.autoFastForwardAttempted = false
                                // Choosing to not forget the addresses is kind of cheating, but there is an issue that is hard to resolve with very busy wallets
                                // where a chunk of addresses is consumed in a single block, preventing the bloom filter to be updated to the new addresses
                                // for that block.  This can cause transactions to be missed.  By keeping addresses around, repeated rediscovers find all the transactions.
                                acc.wallet.rediscover(false, false, true)
                            }
                        }
                        accountAction.value = null
                    }
                }

                AccountAction.Search ->
                {
                    val wal = acc.wallet
                    val state = wal.chainstate
                    GeneralConfirmationCard(
                      i18n(S.searchWalletTx),
                      {
                        if (state != null)
                        {
                            val dateString = epochToDate(viewModel.rediscoverPrehistoryTime.collectAsState().value)
                            Spacer(Modifier.height(8.dp))
                            Text(i18n(S.FirstUse) % mapOf("date" to dateString))
                            Text(i18n(S.Block) % mapOf("block" to viewModel.rediscoverPrehistoryHeight.collectAsState().value.toString()))
                            Spacer(Modifier.height(8.dp))
                        }
                        Text(
                          text = i18n(S.searchConfirmation),
                          color = MaterialTheme.colorScheme.onSurfaceVariant,
                          style = MaterialTheme.typography.bodySmall
                        )
                      }
                    ) {
                        if (it)
                        {
                            tlater("search") {
                                // Abort any in-flight (auto-)fast-forward so it can't race this search or write a stale
                                // sync point over the freshly-zeroed wallet, and re-arm so it auto-triggers one fresh fast-forward.
                                acc.fastforward?.obj = true
                                acc.autoFastForwardAttempted = false
                                displayNotice(S.searchNotice)
                                // Choosing to not forget the addresses is kind of cheating, but there is an issue that is hard to resolve with very busy wallets
                                // where a chunk of addresses is consumed in a single block, preventing the bloom filter to be updated to the new addresses
                                // for that block.  This can cause transactions to be missed.  By keeping addresses around, repeated rediscovers find all the transactions.
                                acc.wallet.rediscover(false, false, false)
                            }
                        }
                        accountAction.value = null
                    }
                }

                AccountAction.PrimaryAccount -> GeneralConfirmationCard(
                    i18n(S.setAsPrimaryAccountButton),
                  {
                    Text(
                      text = i18n(S.primaryAccountConfirmation),
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                      style = MaterialTheme.typography.bodySmall
                    )
                  }
                ) {
                    if (it)
                    {
                        wallyApp?.primaryAccount = acc
                        displayNoticePrimaryAccount(acc.name)
                    }
                    accountAction.value = null
                }

                else ->
                {
                }
            }
        }
    }

}

@Composable
fun AccountDetailChangePinView(acc: Account, displayError: (String) -> Unit, displayNotice: (Int) -> Unit, pinChangedOrCancelled: () -> Unit)
{
    var currentPinOk by remember { mutableStateOf(false) }
    var currentPin by remember { mutableStateOf("") }
    var newPinOk by remember { mutableStateOf(true) }
    var newPin by remember { mutableStateOf("") }
    var pinHidesAccount by remember { mutableStateOf((acc.flags and ACCOUNT_FLAG_HIDE_UNTIL_PIN) > 0u) }

    WallySwitch(pinHidesAccount, S.PinHidesAccount, modifier = Modifier.testTag("PinHidesAccountToggle"))
    {
        pinHidesAccount = it
        if (it) acc.flags = acc.flags or ACCOUNT_FLAG_HIDE_UNTIL_PIN
        else acc.flags = (acc.flags and ACCOUNT_FLAG_HIDE_UNTIL_PIN.inv())

        acc.saveAccountFlags()
    }

    if (acc.lockable)
    {

        AccountDetailPinInput(i18n(S.CurrentPin), i18n(S.EnterPIN), currentPin, currentPinOk,Modifier.testTag("CurrentPinCheckIcon")) {
            if (it.onlyDigits())
            {
                currentPin = it

                if (it.length < 4)
                {
                    currentPinOk = false
                }
                currentPinOk = acc.submitAccountPin(it) != 0 // submitAccountPin returns 0 on wrong pin
            }
        }
        AccountDetailPinInput(
          i18n(S.NewPin),
          i18n(S.EnterPINorBlankToRemove),
          newPin,
          newPinOk
        ) {
            if (it.onlyDigits())
            {
                newPin = it
                newPinOk = it.length >= 4 || it.isEmpty()
            }
        }
    }
    else  // No current PIN
    {
        AccountDetailPinInput(
          i18n(S.NewPin),
          i18n(S.EnterPINorBlankToRemove),
          newPin,
          newPinOk,
        ) {
            if (it.onlyDigits())
            {
                newPin = it
                newPinOk = it.length >= 4 || it.isEmpty()
            }
        }
    }

    fun processNewPin()
    {
        val name = acc.name
        if (newPin.length > 0 && newPin.length < 4)
        {
            displayError(i18n(S.PinTooShort))
        }
        else if (!newPin.onlyDigits())
        {
            displayError(i18n(S.PinInvalid))
        }
        else if (newPin.isNotEmpty())
        {
            val epin = EncodePIN(name, newPin)
            acc.encodedPin = epin
            acc.pinEntered = true
            displayNotice(S.PinChanged)
            tlater("savePin") { acc.saveAccountPin(epin) }
            pinChangedOrCancelled()
        }
        else
        {
            acc.encodedPin = null
            tlater("savePin") { acc.saveAccountPin(byteArrayOf()) }
            displayNotice(S.PinRemoved)
            pinChangedOrCancelled()
        }
        triggerAccountsChanged(acc)
    }
    Spacer(Modifier.height(16.dp))

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceEvenly,
      verticalAlignment = Alignment.CenterVertically
    ) {
        Button(
          onClick = {
              clearAlerts()
              if (acc.lockable) // Replace pin
              {
                  if (acc.submitAccountPin(currentPin) == 0) // submitAccountPin returns 0 on wrong pin
                      displayError(i18n(S.PinInvalid))
                  else
                      processNewPin()
              }
              else if (!acc.lockable) // New pin
              {
                  processNewPin()
              }
          }, modifier = Modifier.testTag("AcceptPinButton"),
          content = {
              Text(i18n(S.accept))
          })
        Button(
          onClick = { pinChangedOrCancelled() },
          content = { Text(i18n(S.cancel)) }
        )
    }
}

@Composable
fun AccountDetailPinInput(description: String, placeholder: String, currentPin: String, currentPinOk: Boolean, checkModifier: Modifier = Modifier, onPinChanged: (String) -> Unit)
{
    val focusManager = LocalFocusManager.current
    Column {
        Row(
          modifier = Modifier.fillMaxWidth()
            .wrapContentHeight(),
          horizontalArrangement = Arrangement.Start,
          verticalAlignment = Alignment.CenterVertically
        ) {
            if (currentPinOk)
                ResImageView(
                  "icons/check.xml",
                  modifier = checkModifier
                    .size(24.dp),
                  i18n(S.confirm)
                )
            else
                ResImageView(
                  "icons/delete.png",
                  modifier = Modifier
                    .size(24.dp),
                  i18n(S.confirm)
                )
            Text(
              text = description,
              fontSize = 18.sp,
              fontWeight = FontWeight.Bold,
              modifier = Modifier
                .width(100.dp)
                .wrapContentHeight()
            )
            TextField(
              value = currentPin,
              onValueChange = onPinChanged,
              singleLine = true,
              placeholder = { Text(placeholder) },
              keyboardOptions = KeyboardOptions.Default.copy(
                keyboardType = KeyboardType.Number,
                imeAction = ImeAction.Done
              ),
              colors = TextFieldDefaults.colors(
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                disabledContainerColor = Color.Transparent,
              ),
              // visualTransformation = PasswordVisualTransformation(),
              modifier = Modifier.padding(start = 8.dp, end = 8.dp).wrapContentWidth().wrapContentHeight().onKeyEvent {
                  val k = it.key
                  if ((k == androidx.compose.ui.input.key.Key.Enter) || (k == androidx.compose.ui.input.key.Key.NumPadEnter))
                  {
                      focusManager.moveFocus(FocusDirection.Next)
                      true
                  }
                  else false// do not accept this key
              }.testTag("PinInputField"),
            )
        }
    }
}

@OptIn(ExperimentalTextApi::class)
fun renderTextToBitmap(text: String, fontSize: TextUnit, width: Int, height: Int, fonts:  FontFamily.Resolver, brush: Brush): ImageBitmap
{
      val imageBitmap = ImageBitmap(width, height)
      val canvas = Canvas(imageBitmap)

      val density = Density(1f)
      val textMeasurer = TextMeasurer(
        defaultFontFamilyResolver = fonts,
        defaultDensity = density,
        defaultLayoutDirection = LayoutDirection.Ltr)

      CanvasDrawScope().draw(
          density = density,
          layoutDirection = LayoutDirection.Ltr,
          canvas = canvas,
          size = Size(width.toFloat(), height.toFloat()),
      ) {
          drawText(
              textMeasurer = textMeasurer,
              text = text,
              style = TextStyle(brush = brush, fontSize = fontSize),
              topLeft = Offset(0f, 0f),
          )
      }
      return imageBitmap
  }

@Composable fun ShowRecoveryPhrase(phraseBitmap: ImageBitmap, actualPhrase: String)
{
    val secretStyle = remember { TextStyle.Default.copy(fontFamily = FontFamily.Monospace, fontSize = 18.sp) }
    var onOff by remember { mutableStateOf(true) }
    val flickerSecretPhrase = false // experimentalUI.collectAsState().value

    if (flickerSecretPhrase)  // Turn off the flickering phrase security feature by default
    {
        LaunchedEffect(Unit) {
            var i = 0
            while (true)
            {
                for (j in 0 until 8)
                {
                    i = 0
                    while (i < 6)
                    {
                        withFrameNanos {
                            if (i == 0) onOff = true
                            else onOff = false
                            i++
                        }
                    }
                }
                // Every so often, turn off for a random amount, to make it hard to anticipate when to take a photo
                delay(Random.nextLong(500, 2500))
            }
        }

        //BasicText(if (onOff) actualPhrase else "", style = secretStyle, minLines = 3, color = phraseColor)
        Canvas(Modifier) {
            if (onOff)
            {
                drawImage(phraseBitmap)
            }
        }
    }
    else
    {
        var overflow by remember { mutableStateOf(false) }
        // We've got to show the words no matter what so make the font a lot smaller if needed, and overflow the containing box if they still are too big (extremely unlikely to happen though)
        var minSize = TextStyle.Default.fontSize
        if (minSize == TextUnit.Unspecified) minSize = 6.sp else minSize /= 3
        var maxSize = TextStyle.Default.fontSize
        if (maxSize == TextUnit.Unspecified) maxSize = 18.sp
        BasicText(if (onOff) actualPhrase else "", style = secretStyle, minLines = 3, autoSize = TextAutoSize.StepBased(minSize, maxSize), softWrap = false,
          overflow = TextOverflow.Visible,
          onTextLayout = { overflow = it.hasVisualOverflow },
          modifier = Modifier.testTag("recoveryPhraseWords").semantics { visualOverflow = overflow })
    }
}


@Composable
fun RecoveryPhraseView(account: Account, done: () -> Unit)
{
    // the flickering secret phrase is an interesting direction so its left here, but its irritating and not sufficiently protective right now
    val flickerSecretPhrase = false // experimentalUI.collectAsState().value
    val phraseCardColors = if (flickerSecretPhrase) CardDefaults.cardColors().copy(containerColor = Color.Black, Color.White)  // maximize visual persistence with strong contrast
       else CardDefaults.cardColors()

    // Format the phrase as 3 lines of 4 words because its easier to copy it in chunks like this
    var actualPhrase by remember(account) {
        val ss = account.getRecoveryPhrase()
        val ssformatted = ss.split(" ").chunked(4).fastJoinToString("\n") { it.fastJoinToString(" ") }
        mutableStateOf(ssformatted)
    }
    val ffResolver = LocalFontFamilyResolver.current
    val phraseBitmap = remember(actualPhrase) {
        val brush = Brush.linearGradient(listOf(Color.White, Color.White))
        renderTextToBitmap(actualPhrase, 52.sp, 800, 300, ffResolver, brush)
    }

    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        var copied by remember(account) { mutableStateOf(false) }
        // If the user tries to copy/paste, highlight the do not copy/paste warning.
        var warningColor by remember(account) { mutableStateOf(Color.Black) }
        GeneralWarningCard(Icons.Default.Warning) {
            if (copied)
            {
                Text(i18n(S.PastingRecoveryPhraseIsBadIdea), color = Color.Red, modifier = Modifier.padding(8.dp))
            }
            else
            {
                Text(i18n(S.recoveryWarning),
                  style = MaterialTheme.typography.bodyMedium,
                  textAlign = TextAlign.Center,
                  color = warningColor,
                  minLines = 3,
                  maxLines = 5)
                Text(i18n(S.recoveryPhrase), style = MaterialTheme.typography.bodySmall)
            }
        }

        val clickable = Modifier.clickable(
          // Disable on click ripple effect when copying (dev mode) is disabled.
          remember { MutableInteractionSource() },
          indication = if (devMode) LocalIndication.current else null,
        ) {
            if (devMode || (!account.chain.chainSelector.isMainNet)) // Only allow copy to clipboard in developer mode or non-mainnet
            {
                setTextClipboard(account.getRecoveryPhrase())
                copied = true
            }
            warningColor = Color.Red  // If the user tries to copy/paste
        }

        SecureWhileVisible {
            Card(modifier = clickable.fillMaxWidth().padding(12.dp, 4.dp, 12.dp, 4.dp),
              colors = phraseCardColors,
              elevation = CardDefaults.cardElevation(4.dp)) {
                Box(modifier = Modifier.fillMaxWidth().height(100.dp).padding(12.dp, 8.dp, 0.dp, 8.dp)) {
                    ShowRecoveryPhrase(phraseBitmap, actualPhrase)
                }
            }
        }
        if (flickerSecretPhrase) Text(i18n(S.flickerReason), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceEvenly,
          verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
              content = { Text(i18n(S.WroteRecoveryPhraseDown)) },
              onClick = {
                  account.flags = account.flags or ACCOUNT_FLAG_HAS_VIEWED_RECOVERY_KEY
                  tlater("saveAccountFlags") { account.saveAccountFlags() }
                  done()
              }
            )
            Button(
              content = { Text(i18n(S.RecoveryPhraseKeepRemindingMe)) },
              onClick = {
                  // User wants to be reminded to back up the key again
                  account.flags = account.flags and ACCOUNT_FLAG_HAS_VIEWED_RECOVERY_KEY.inv()
                  tlater("saveAccountFlags") { account.saveAccountFlags() }
                  done()
              }
            )
        }
    }
}

@Composable
fun AccountDetailAcceptDeclineTextView(text: String, accept: (Boolean) -> Unit)
{
    Column(
      modifier = Modifier.fillMaxWidth(),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text)

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceEvenly,
          verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
              onClick = { accept(true) },
              content = { Text(i18n(S.accept)) }
            )
            Button(
              onClick = { accept(false) },
              content = { Text(i18n(S.cancel)) }
            )
        }
    }
}
