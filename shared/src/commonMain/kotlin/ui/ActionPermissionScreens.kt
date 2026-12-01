package info.bitcoinunlimited.www.wally.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.RequestQuote
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.eygraber.uri.Uri
import org.nexa.libnexakotlin.*
import org.nexa.assets.*
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.S.withholdingMandatoryInfo
import info.bitcoinunlimited.www.wally.ui.theme.WallyDivider
import info.bitcoinunlimited.www.wally.ui.theme.colorPrimaryDark
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurple
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurple2
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurpleLight
import info.bitcoinunlimited.www.wally.ui.views.*
import io.ktor.http.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.io.IOException
import okio.FileNotFoundException
import kotlin.plus

private val LogIt = GetLog("wally.actperm")

fun identityRegistrationNecessary(op: String?): Boolean
{
    if (op == null) return false
    // registration is not needed for registration itself or signing things
    return !((op == "reg")|| (op=="sign"))
}

/**
 * Construct the nexid error Response for a request that will:
 *  1) not be fulfilled ("user_rejected", "unsupported_sigalg"), or
 *  2) null when no response should be sent (no host, the clipboard-only "_" host, or the requester suppressed replies with reply=false)
 *
 * Servers receive error responses on the route they already handle:
 *  - reg/info get it POSTed in the json body (second of the returned pair)
 *  - login/sign (and any other op) get it as an error query parameter on the reply GET (second of the pair is null)
 */
fun identityErrorReply(u: Uri, op: String?, cookie: String?, reason: String): Pair<String, String?>?
{
    val h = u.host ?: return null
    if (h == "_") return null  // clipboard-only request: there is no server to tell
    val queries = u.queryMap()
    // Same allowlist the success replies use (spec nexid.md: a reply is attempted only when "reply" is absent or the string "true")
    val reply = queries["reply"]
    if (reply != null && reply != "true") return null

    var protocol = queries["proto"] ?: u.scheme
    if (protocol == "nexid") protocol = "http"  // (same as the success replies)
    val portStr = if ((u.port > 0) && (u.port != 80) && (u.port != 443)) ":" + u.port.toString() else ""
    val base = protocol + "://" + h + portStr + u.encodedPath
    val opStr = op ?: ""

    return if ((op == "reg") || (op == "info"))
    {
        val body = """{"op":"${opStr.jsonString()}","error":"${reason.jsonString()}"""" +
          (if (cookie == null) "" else ""","cookie":"${cookie.jsonString()}"""") + "}"
        Pair(base + (if (cookie == null) "" else "?cookie=" + cookie.urlEncode()), body)
    } else
    {
        Pair(base + "?op=" + opStr.urlEncode() + "&error=" + reason.urlEncode() +
          (if (cookie == null) "" else "&cookie=" + cookie.urlEncode()), null)
    }
}

class IdentitySession(val uri: Uri?, val whenDone: ((String, String, Boolean?)->Boolean)?= null)
{
    var newDomain = false
    var autoHandle = true  // Automatically do the network response
    val cookie:String?
    val op:String?
    var idData: MutableStateFlow<IdentityDomain?> = MutableStateFlow(null)
    var origIdData: MutableStateFlow<IdentityDomain?> = MutableStateFlow(null)

    init {
        cookie = uri?.getQueryParameter("cookie")
        op = uri?.getQueryParameter("op")?.lowercase()
    }

    val pill = AccountPill(wallyApp!!.focusedAccount)
    val unlock = UnlockViewModel(wallyApp!!.focusedAccount)

    init {
        val h = uri?.host
        // Populate the account pill's current account with one that has this registration, preferring the current one.
        // And if registration is required, then limit the account pill's choices
        if (h!=null)
        {
            val app = wallyApp!!
            val possibleAccount = mutableListOf<Account>()
            val acts = app.visibleAccountNames()
            for (a in acts)
            {
                val act = app.accounts[a]
                if (act != null)
                {
                    var tmp = act.wallet.lookupIdentityDomain(h)
                    if (tmp != null) possibleAccount.add(act)
                }
            }
            // If the current account is not in the list, we need to not use it
            if (possibleAccount.size > 0 && !possibleAccount.contains(pill.account.value))
            {
                pill.account.value = possibleAccount.first()
            }
            // If registration is not necessary, we do not want to constrain the account choices.
            // But we still wanted to change the account pill to the registered account (if it exists) which is why we still want the above code
            if (identityRegistrationNecessary(op)) pill.choices = possibleAccount
        }

        // Now that we've picked an account that is already registered (if we have one), load up that (or the selected) account's identity info for this domain
        idData.value = h?.let {
            var tmp = pill.account.value?.wallet?.lookupIdentityDomain(h)
            origIdData.value = tmp?.clone()
            if (op == "reg")
            {
                if (tmp == null)  // If the operation is register, I can make one
                {
                    tmp = IdentityDomain(uri, IdentityDomain.COMMON_IDENTITY)
                    newDomain = true
                }
                else // Modifications are only allowed in a re-register
                {
                    val permsMap = uri.queryMap().mapValues { if (it.value == "m" || it.value == "r") true else false }
                    tmp.setPerms(permsMap)
                    tmp.setReqs(uri.queryMap())
                }
            }
            tmp
        }
    }

    /** All the possible accounts that can be used for this identity session */
    var candidateAccounts: ListifyMap<String, Account>? = null
        set(v)
        {
            field = v
            pill.choices = v?.toList()
        }

    /** These accounts are somehow already connected with this session (already registered, for example) */
    var associatedAccounts: ListifyMap<String, Account>? = null
        set(v)
        {
            field = v
        }

    protected var errorReplySent = false

    /**
     * Error response to the requesting server, e.g. "user_rejected" or "unsupported_sigalg".
     * Servers can't rely on receiving this (send failures are silently dropped, and reply=false suppresses it entirely),
     * but it lets a service react to the user's decision if it chooses
     */
    fun sendErrorReply(reason: String)
    {
        if (errorReplySent) return  // permission screen recomposes; tell the server at most once
        val u = uri ?: return
        if (!autoHandle && (whenDone != null)) return  // an embedding flow manages its own responses
        val (errReq, postBody) = identityErrorReply(u, op, cookie, reason) ?: return
        errorReplySent = true

        later {
            LogIt.info("identity error reply ($reason): $errReq")
            try
            {
                if (postBody != null)
                {
                    Url(errReq).readPostBytes(postBody, timeoutInMs = HTTP_REQ_TIMEOUT_MS)
                } else
                {
                    Url(errReq).readBytes(HTTP_REQ_TIMEOUT_MS)
                }
            } catch (_: Exception)  // if it doesn't arrive, the server times out
            {
            }
        }
    }

    protected var cproto: String? = null
    /** Get the wallet connect protocol (http or https) */
    val walletConnectProtocol:String
        get()
        {
            cproto?.let {return it }
            val calcedProto: String = uri?.let {
                val p = it.getQueryParameter("proto")  // If caller told us, use it
                if (p != null) p
                else  // otherwise use their own scheme (if its not uri)
                {
                    val scheme = it.scheme
                    if ((scheme != null) && (scheme != IDENTITY_URI_SCHEME)) scheme
                    else TDPP_DEFAULT_PROTOCOL
                }
            } ?: TDPP_DEFAULT_PROTOCOL
            cproto = calcedProto
            return calcedProto
        }
}

// Proportional vertical spacer that allows you to specify a max and min spacing
@Composable fun ColumnScope.VSpacer(spaceWeight: Float, max: Dp = Dp.Unspecified, min: Dp = Dp.Unspecified )
{
    Spacer(modifier = Modifier.weight(spaceWeight, false).heightIn(min,max))
}
// Proportional horizontal spacer that allows you to specify a max and min spacing
@Composable fun RowScope.VSpacer(spaceWeight: Float, max: Dp = Dp.Unspecified, min: Dp = Dp.Unspecified )
{
    Spacer(modifier = Modifier.weight(spaceWeight, false).heightIn(min, max))
}

// Proportional vertical spacer that allows you to specify a max and min spacing
@Composable fun ColumnScope.HSpacer(spaceWeight: Float, max: Dp = Dp.Unspecified, min: Dp = Dp.Unspecified )
{
    Spacer(modifier = Modifier.weight(spaceWeight, false).widthIn(min,max))
}
// Proportional horizontal spacer that allows you to specify a max and min spacing
@Composable fun RowScope.HSpacer(spaceWeight: Float, max: Dp = Dp.Unspecified, min: Dp = Dp.Unspecified )
{
    Spacer(modifier = Modifier.weight(spaceWeight, false).widthIn(min, max))
}

@Composable
fun IconLabelValueRow(icon: ImageVector, labelRes: Int, value: String){
    IconLabelValueRow(icon, i18n(labelRes), value)
}

@Composable
fun IconLabelValueRow(icon: ImageVector, label: String, value: String)
{
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
          verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, label, tint = wallyPurple2)
            Spacer(modifier = Modifier.width(8.dp))
            Text(
              text = label,
              style = MaterialTheme.typography.labelLarge,
              color = wallyPurple2
            )
        }
        Spacer(Modifier.width(24.dp))
        Text(
          text = value,
          style = MaterialTheme.typography.bodyMedium
        )
    }
}

@Composable
fun SpecialTxPermScreen(sess: TricklePaySession, unlock: UnlockViewModel)
{
    // Change the title if the request is for a partial transaction
    val titleRes = if (sess.tflags and TDPP_FLAG_PARTIAL != 0) S.IncompleteTpTransactionFrom else S.SpecialTpTransactionFrom
    val hideAssetDetails = sess.tflags and TDPP_FLAG_HIDE_ASSET_DETAILS != 0

    val topic = sess.topic.let {
        if (it == null) ""
        else it
    }
    val acc = sess.pill.account.collectAsState().value ?: sess.candidateAccounts?.first()
    if (acc==null)
    {
        displayError(i18n(S.UnknownDomainRegisterFirst))
        nav.back()
        return
    }

    // Every time the account change, we need to recalculate what it will take to solve this TX
    LaunchedEffect(sess) {
        sess.pill.account.collectLatest {
            // If the account changes to something different, redo the analysis (on a worker thread: it completes a transaction)
            if (sess.originalTx != null && sess.getRelevantAccount() != sess.proposalAnalysis.value?.account) sess.requestReanalysis(force = true)
        }
    }

    // While this screen is showing, a proposal that could not be completed is re-checked as the wallet changes.  Leaving the screen
    // without deciding gives back whatever the proposal was holding; coming back re-analyses so the user never sees stale state.
    DisposableEffect(sess) {
        sess.startWatching()
        onDispose { sess.screenHidden() }
    }
    val analyzing = sess.analyzing.collectAsState().value
    val usingReserved = sess.usingReservedCoins.collectAsState().value

    val fromAccount = acc.nameAndChain
    val currencyCode = acc.currencyCode
    val fromEntity = sess.host
    var breakIt = false // TODO allow a debug mode that produces bad tx

    var isSendingSomething by remember { mutableStateOf(false) }
    var isReceiving by remember { mutableStateOf(false) }
    var isDemonstratingOwnership by remember { mutableStateOf(false) }
    // Derived from the current analysis on every composition (not remembered: a re-analysis that succeeds must clear it)
    var error = ""

    val pTx = sess.proposedTx
    val panalysis = sess.proposalAnalysis.collectAsState().value
    if ((pTx == null) || (panalysis == null))  // context lost probable bug
    {
        displayUnexpectedException(TdppException(S.unavailable, "protocol context lost accepting special transaction"))
        nav.back()
        return
    }

    LogIt.info("Proposal URI: ${sess.proposalUrl}")
    LogIt.info("Proposed Special Tx: ${pTx.toHex()}")
    LogIt.info("Proposed analysis: ${panalysis}")
    // pTx.debugDump()

    var GuiCustomTxFee = ""
    var GuiCustomTxTokenSummary = ""
    var GuiCustomTxError = ""
    var netSats = 0L

    var receivingTokenTypes = 0L
    var spendingTokenTypes = 0L   // Being pulled into this transaction
    var sendingTokenTypes = 0L    // in this transaction's outputs
    var provingTokenTypes = 0L


    panalysis.myNetTokenInfo.let {
        for ((_, v) in it)
        {
            if (v > 0) receivingTokenTypes++
            else if (v < 0) spendingTokenTypes++
            else provingTokenTypes++
        }
    }

    panalysis.let {
        // what's being paid to me - what I'm contributing.  So if I pay out then its a negative number
        netSats = panalysis.receivingSats - panalysis.myInputSatoshis

        if (panalysis.otherInputSatoshis != null)
        {
            val fee = (panalysis.myInputSatoshis + panalysis.otherInputSatoshis) - (panalysis.receivingSats + panalysis.sendingSats)
            if (fee > 0)
            {
                GuiCustomTxFee = (i18n(S.ForAFeeOf) % mapOf("fee" to acc.cryptoFormat.format(acc.fromFinestUnit(fee)), "units" to acc.currencyCode))
            }
            else  // Almost certainly the requester is going to fill out more of this tx so the fee is kind of irrelevant.  TODO: only show the fee if this wallet is paying it (tx is complete)
            {
                GuiCustomTxFee = ""
            }
        }
        else
        {
            GuiCustomTxFee = ""
        }
        sendingTokenTypes = panalysis.sendingTokenTypes
    }

    // if I'm paying out something (negative net sats) or spending some token types I'm sending something
    isSendingSomething = netSats < 0L || spendingTokenTypes > 0 || sendingTokenTypes > 0
    // if I'm receiving some sats (positive net sats) or receiving some token types I'm receiving something
    isReceiving = netSats > 0L || receivingTokenTypes > 0

    var fee = 0L
    var tokenSummary = ""
    if (panalysis != null)
    {

        if (panalysis.otherInputSatoshis != null)
        {
            fee = (panalysis.myInputSatoshis + panalysis.otherInputSatoshis) - (panalysis.receivingSats + panalysis.sendingSats)
            // TODO: only show the fee if this wallet is paying it (tx is complete)
        }

        if (provingTokenTypes > 0) tokenSummary = tokenSummary + "\n" + (i18n(S.TpShowingTokens) % mapOf("tokReveal" to provingTokenTypes.toString()))

        GuiCustomTxTokenSummary = tokenSummary

        if ((receivingTokenTypes == 0L) && (spendingTokenTypes == 0L) && (provingTokenTypes == 0L) && (netSats == 0L))
        {
            error = i18n(S.TpHasNoPurpose)
        }

        panalysis.completionException?.let {
            // A raw exception (with tx hex appended after a newline) is not fit for the screen; log has the details
            // A funding failure comes first: a partial request legitimately carries the counterparty's unsigned inputs, and those are
            // only a problem once the wallet has actually funded its side
            error = when
            {
                it is WalletNotEnoughTokenBalanceException -> i18n(S.insufficentTokenBalance)
                it is WalletNotEnoughBalanceException -> i18n(S.insufficentBalance)
                panalysis.foreignUnsignedInputs.isNotEmpty() -> i18n(S.TpProposalMissingSignature)
                else -> (it.message ?: "").substringBefore('\n')
            }
        }

        if (error.isNotEmpty())  // If there's an exception, the only possibility is to abort
        {
            //ui.GuiCustomTxErrorHeading.visibility = View.VISIBLE
            // ui.GuiTpSpecialTxAccept.visibility = View.GONE
            GuiCustomTxError = error
        }
        else
        {
            //ui.GuiCustomTxErrorHeading.visibility = View.GONE
            //ui.GuiTpSpecialTxAccept.visibility = View.VISIBLE
            GuiCustomTxError = ""
        }
    }

    // helper function to accept a proposal
    fun acceptProposal()
    {
        // Turn the menu on since user has accepted an operation of this type
        enableNavMenuItem(ScreenId.TricklePayRegistrations)
        try
        {
            LogIt.info(sourceLoc() +": accept trickle pay special transaction")

            // Step 1, unlock if needed, otherwise accept & done
            if ((pTx != null) && (panalysis != null))
            {
                if (panalysis.account.locked)
                {
                    // The continuation also runs after a wrong PIN, so check that the unlock actually happened
                    unlock.triggerUnlockDialog(true) { if (!panalysis.account.locked) acceptProposal() }
                }
                else
                {
                    // Not accepted if a re-analysis is running right now or the proposal cannot be completed; the screen catches up
                    if (!sess.tryAccept(breakIt))
                    {
                        displayNotice(S.TpRecheckingFunds)
                        return
                    }
                    nav.back()
                }
            }
            else
            {
                displayUnexpectedException(TdppException(S.unavailable, "protocol context lost accepting special transaction"))
                nav.back()
            }

        }
        catch (e: LibNexaExceptionI)
        {
            displayUnexpectedException(e)
            nav.back()
        }
        catch (e: LibNexaException)
        {
            handleThreadException(e)
            displayError(S.unknownError, e.toString())
            nav.back()
        }
        catch(e: Exception)
        {
            handleThreadException(e)
            displayError(S.unknownError, e.toString())
            nav.back()
        }
    }

    // helper function to reject
    fun rejectProposal()
    {
        //info.bitcoinunlimited.www.wally.LogIt.info("deny trickle pay special transaction")
        // give back any inputs we grabbed to fulfill this tx
        sess.rejectSpecialTx()
        //sess.proposedTx?.let { acc.wallet.abortTransaction(it) }
        //sess.proposedTx = null
        nav.back()
        displayNotice(S.cancelled)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Spacer(Modifier.height(16.dp))
        sess.pill.draw(false)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
            Column(
              modifier = Modifier.fillMaxWidth(),
              horizontalAlignment = Alignment.CenterHorizontally
            ){
                VSpacer(0.02f, 16.dp)
                Text(
                  modifier = Modifier.padding(start = 48.dp, end = 48.dp),
                  text = i18n(titleRes),
                  style = MaterialTheme.typography.headlineLarge,
                  fontWeight = FontWeight.Bold,
                  textAlign = TextAlign.Center
                )
                if (fromEntity != null)
                {
                    VSpacer(0.01f, 8.dp)
                    CenteredFittedWithinSpaceText(text = fromEntity, startingFontScale = 2.0, FontWeight.Bold, fontColor = Color.Black)
                }
                if (topic != "")
                {
                    VSpacer(0.01f, 8.dp)
                    CenteredFittedWithinSpaceText(text = topic, startingFontScale = 1.5, FontWeight.Medium, fontColor = Color.Black)
                }

                val reason = sess.reason
                if (reason != null)
                {
                    VSpacer(0.01f, 4.dp)
                    Text(
                      text = reason,
                      style = MaterialTheme.typography.headlineSmall,
                      fontWeight = FontWeight.Normal,
                      color = Color.Black
                    )
                }
                if (analyzing)
                {
                    VSpacer(0.01f, 8.dp)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("SpecialTxAnalyzing")) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(i18n(S.TpRecheckingFunds), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                VSpacer(0.04f, 16.dp)
            }

            if (error.isEmpty())
            {
                /*
                    What you are sending
                 */
                if (isSendingSomething)
                    Column (
                      modifier = Modifier.fillMaxWidth().wrapContentHeight().padding(16.dp,16.dp,16.dp,16.dp)
                    ) {
                        Text(
                          text = i18n(S.sending),
                          modifier = Modifier.fillMaxWidth(),
                          style = MaterialTheme.typography.headlineSmall,
                          textAlign = TextAlign.Center
                        )
                        if (usingReserved)
                        {
                            VSpacer(0.01f, 8.dp)
                            WallyBrightEmphasisBox(Modifier.fillMaxWidth()) { Text(i18n(S.TpUsingReservedCoins), modifier = Modifier.fillMaxWidth().testTag("SpecialTxUsingReserved"), color = colorPrimaryDark, textAlign = TextAlign.Center) }
                        }
                        VSpacer(0.01f, 16.dp)
                        Box(
                          modifier = Modifier.fillMaxWidth()
                            .wrapContentHeight()
                            .border(
                              width = 1.dp,
                              color = Color.LightGray,
                              shape = RoundedCornerShape(16.dp)
                            )
                        ) {
                            Column(
                              modifier = Modifier.fillMaxWidth()
                                .wrapContentHeight()
                                .padding(16.dp),
                              horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                IconLabelValueRow(
                                  icon = Icons.Default.AccountBalance,
                                  labelRes = S.account,
                                  value = fromAccount
                                )
                                VSpacer(0.01f, 16.dp)
                                // netSats: what's being paid to me - what I'm contributing.  So if I pay out then its a negative number
                                if (netSats < 0L)
                                    IconLabelValueRow(
                                      icon = Icons.Default.AttachMoney,
                                      label = currencyCode,
                                      value = acc.cryptoFormat.format(acc.fromFinestUnit(netSats))
                                    )
                                VSpacer(0.01f, 16.dp)
                                if (spendingTokenTypes > 0L)
                                {
                                    IconLabelValueRow(
                                      icon = Icons.Outlined.Image,
                                      labelRes = S.spendingTokens,
                                      value = spendingTokenTypes.toString()
                                    )
                                    // Indent the asset list under the Assets header
                                    Box(modifier = Modifier.fillMaxWidth().padding(2.dp,0.dp,0.dp,0.dp)) {
                                        AssetTinyTable(panalysis.assetViewModel) { ai, vm -> (vm.amounts.value[ai.groupId] ?: 1) < 0 }
                                    }
                                }
                                if (fee > 0L)
                                {
                                    VSpacer(0.01f, 16.dp)
                                    IconLabelValueRow(
                                      icon = Icons.Outlined.RequestQuote,
                                      label = i18n(S.fee),
                                      value = (i18n(S.ForAFeeOf) % mapOf("fee" to acc.cryptoFormat.format(acc.fromFinestUnit(fee)), "units" to acc.currencyCode))
                                    )
                                }
                            }
                        }
                    }

                /*
                    What you are receiving
                 */
                if (isReceiving)
                    Column(
                      modifier = Modifier.fillMaxWidth()
                        .wrapContentHeight()
                        .padding(16.dp,4.dp,16.dp,4.dp)
                    ) {
                        Text(
                          text = i18n(S.receiving),
                          modifier = Modifier.fillMaxWidth(),
                          style = MaterialTheme.typography.headlineSmall,
                          textAlign = TextAlign.Center,
                        )
                        VSpacer(0.01f, 8.dp)
                        Box(
                          modifier = Modifier.fillMaxWidth()
                            .wrapContentHeight()
                            .border(
                              width = 1.dp,
                              color = Color.LightGray,
                              shape = RoundedCornerShape(16.dp)
                            )
                        ) {
                            Column(
                              modifier = Modifier.fillMaxWidth()
                                .wrapContentHeight()
                                .padding(16.dp),
                              horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                // If the account isn't shown as part of what is being sent, we need to show it here
                                if (!isSendingSomething)
                                {
                                    IconLabelValueRow(
                                      icon = Icons.Default.AccountBalance,
                                      labelRes = S.account,
                                      value = fromAccount
                                    )
                                    VSpacer(0.01f, 16.dp)
                                }
                                // netSats: what's being paid to me - what I'm contributing.  So if I pay out then its a negative number
                                if (netSats > 0L)
                                {
                                    IconLabelValueRow(
                                      icon = Icons.Default.AttachMoney,
                                      label = currencyCode,
                                      value = acc.cryptoFormat.format(acc.fromFinestUnit(netSats))
                                    )
                                }
                                VSpacer(0.01f, 16.dp)
                                if (receivingTokenTypes > 0L)
                                {
                                    IconLabelValueRow(
                                      icon = Icons.Outlined.Image,
                                      labelRes = S.assets,
                                      value = "$receivingTokenTypes"
                                    )

                                    if (!hideAssetDetails)
                                    {
                                        // Indent the asset list under the Assets header
                                        Box(modifier = Modifier.fillMaxWidth().padding(2.dp,0.dp,0.dp,0.dp)) {
                                            AssetTinyTable(panalysis.assetViewModel) { ai, vm -> (vm.amounts.value[ai.groupId] ?: 1) > 0 }
                                        }
                                    }
                                }

                            }
                        }
                    }
            }
            else // error.isNotEmpty()
            {
                Column(modifier = Modifier.weight(1f).fillMaxWidth().wrapContentHeight().padding(16.dp)) {
                    if (panalysis.isInsufficientFunds && panalysis.reservedCoinsWouldHelp && !analyzing)
                    {
                        CenteredSectionText(S.AssetsReserved)
                    }
                    else
                    {
                        CenteredSectionText(S.CannotCompleteTransaction)
                        Text(error, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center, maxLines = 10)
                    }
                    VSpacer(0.05f, 8.dp)
                    if (panalysis.isInsufficientFunds)
                    {
                        VSpacer(0.05f, 16.dp)
                        if (panalysis.reservedCoinsWouldHelp && !analyzing)
                        {
                            VSpacer(0.05f, 16.dp)
                            Text(i18n(S.TpReservedCoinsExplain) % mapOf("host" to (sess.host ?: "")), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                            VSpacer(0.05f, 16.dp)
                            Button(
                              onClick = { sess.requestRetryIgnoringReserved() },
                              modifier = Modifier.align(Alignment.CenterHorizontally).testTag("SpecialTxUseReserved"),
                              shape = CircleShape,
                              colors = ButtonDefaults.buttonColors(containerColor = wallyPurple, contentColor = Color.White),
                            ) { Text(i18n(if (panalysis.reservedCoinsIncludeTokens) S.TpUseReservedTokens else S.TpUseReservedCoins), style = MaterialTheme.typography.labelLarge) }
                        }
                        else
                        {
                            Text(i18n(S.TpInsufficientWillRetry), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }

            val tm = Modifier.padding(0.dp).fillMaxWidth().align(Alignment.CenterHorizontally)
            val ts = TextStyle(fontStyle = FontStyle.Italic, fontSize = FontScale(1.5))
            // This is redundant. It appears in the new UI send card
            //Text(GuiCustomTxFee, modifier = tm, style = ts, textAlign = TextAlign.Center)
            Text(GuiCustomTxTokenSummary, modifier = tm, style = ts, textAlign = TextAlign.Center)

            Spacer(Modifier.defaultMinSize(1.dp,10.dp).weight(0.05f))
        }

        // Bottom button row; a failed proposal can only be acknowledged, not accepted or denied, and one being re-checked cannot be accepted yet.
        // While the wallet is still re-checking an underfunded proposal the button is honest about what it does: it denies the request.
        val isError = GuiCustomTxError != ""
        val acknowledgeOnly = isError && !panalysis.isInsufficientFunds
        ButtonRowAcceptDeny({acceptProposal()}, { rejectProposal() },
          Modifier.align(Alignment.CenterHorizontally).fillMaxWidth().wrapContentHeight().background(Color.White), acceptEnabled = !isError && !analyzing,
          denyText = if (acknowledgeOnly) S.Okay else S.deny,
          denyIcon = if (acknowledgeOnly) Icons.Outlined.CheckCircle else Icons.Outlined.Cancel)
    }
}

@Composable
fun AssetInfoPermScreen(acc: Account, sess: TricklePaySession , nav: ScreenNav)
{
    val tpc = sess.topic.let {
        if (it == null) ""
        else ":" + it
    }
    val fromEntity = sess.host + tpc

    // The list was gathered from one account when the request arrived, so the pill must not swipe off it
    LaunchedEffect(acc) { sess.pill.choices = listOf(acc) }

    val alist = sess.assetInfoList?.assets
    val assetVm = remember { AssetViewModel(false) }
    // combine utxos of assets of the same type for display purposes, off the recomposition path
    val numAssetsToShare = remember(alist, acc) {
        val amounts = mutableMapOf<GroupId, Long>()
        val infos = mutableMapOf<GroupId, AssetInfo>()
        for (a in alist ?: listOf())
        {
            val prevout = txOutputFor(acc.wallet.chainSelector, BCHserialized(a.prevout.fromHex(), SerializationType.NETWORK))
            val gi = prevout.script.parseTemplate(prevout.amount)?.groupInfo
            if (gi == null)
            {
                LogIt.warning(sourceLoc() +": All non-asset prevouts should already be filtered out")
                continue
            }
            amounts[gi.groupId] = (amounts[gi.groupId] ?: 0L) + gi.tokenAmount
            (acc.assets[gi.groupId]?.assetInfo ?: wallyApp!!.assetManager.assets[gi.groupId])?.let { infos[gi.groupId] = it }
        }
        assetVm.amounts.value = amounts
        assetVm.assets.value = infos.values.toList()
        amounts.size
    }

    Column(Modifier.fillMaxSize()) {
        Spacer(Modifier.height(16.dp))
        sess.pill.draw(false)

        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
            Column(
              modifier = Modifier.fillMaxWidth().padding(16.dp, 22.dp, 16.dp, 18.dp),
              horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                  text = i18n(S.TpAssetRequestFrom).uppercase(),
                  style = MaterialTheme.typography.labelSmall,
                  color = wallyPurple,
                  fontWeight = FontWeight.SemiBold,
                  letterSpacing = 0.12.em,
                  textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(6.dp))
                CenteredFittedWithinSpaceText(fromEntity, 1.5, FontWeight.Bold, Color.Black)
                Spacer(Modifier.height(6.dp))
                Text(
                  text = i18n(S.TpAssetInfoAsk),
                  style = MaterialTheme.typography.bodyMedium,
                  color = Color.Gray,
                  textAlign = TextAlign.Center
                )
            }

            /*
                What you are sharing
             */
            Column(modifier = Modifier.fillMaxWidth().wrapContentHeight().padding(16.dp, 0.dp, 16.dp, 16.dp)) {
                Text(
                  text = i18n(S.sharing),
                  modifier = Modifier.fillMaxWidth(),
                  style = MaterialTheme.typography.headlineSmall,
                  textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(8.dp))
                Box(
                  modifier = Modifier.fillMaxWidth()
                    .wrapContentHeight()
                    .border(
                      width = 1.dp,
                      color = Color.LightGray,
                      shape = RoundedCornerShape(16.dp)
                    )
                ) {
                    Column(
                      modifier = Modifier.fillMaxWidth()
                        .wrapContentHeight()
                        .padding(16.dp)
                    ) {
                        IconLabelValueRow(
                          icon = Icons.Outlined.Image,
                          labelRes = S.TpAssetsYouOwn,
                          value = numAssetsToShare.toString()
                        )
                        AssetTinyTable(assetVm)
                    }
                }
            }

            // The read-only guarantee is the calmest sentence here, so it is a quiet note rather than a heading
            Row(
              modifier = Modifier.fillMaxWidth()
                .padding(16.dp, 0.dp, 16.dp, 16.dp)
                .background(wallyPurpleLight, RoundedCornerShape(12.dp))
                .padding(14.dp)
            ) {
                Icon(Icons.Outlined.Lock, i18n(S.TpAssetInfoNotXfer), tint = wallyPurple, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Text(i18n(S.TpAssetInfoNotXfer), style = MaterialTheme.typography.bodyMedium)
            }
        }

        WallyDivider()
        Spacer(Modifier.height(5.dp))

        ButtonRowAcceptDeny(
          accept = {
              // Turn the menu on since user has accepted an operation of this type
              enableNavMenuItem(ScreenId.TricklePayRegistrations)

              try
              {
                  val details = sess.acceptAssetRequest()
                  displaySuccess(S.TpAssetRequestAccepted, details)
              }
              catch (e: LibNexaExceptionI)
              {
                  displayUnexpectedException(e)
              }
              catch(e: Exception)
              {
                  handleThreadException(e)
                  displayError(S.unknownError, e.toString())
              }
              nav.back()
          },
          deny = {
              sess.rejectAssetRequest()
              nav.back()
              displayNotice(S.TpAssetRequestDenied)
          }
        )
    }
}


// nexid sigalg=ecdsv digest (spec: docs/nexid.md "Data signature computation")
// BIP340-style tagged hash SHA256(SHA256(tag) || SHA256(tag) || msg), tag "nid1":
// the fixed 64-byte prefix domain-separates this from a transaction sighash, so the signature can't be reused to spend
internal const val ECDSV_SIG_TAG = "nid1"

internal fun ecdsvTaggedDigest(msg: ByteArray): ByteArray
{
    val tagHash = libnexa.sha256(ECDSV_SIG_TAG.encodeToByteArray())
    return libnexa.sha256(tagHash + tagHash + msg)
}

// The login, reg and info challenges are signed as "<host><port>_nexid_<op>_<chal>" with the same identity key and signMessage format that
// op=sign uses.  A sign request for a message carrying that marker could be a challenge of another site, turning a signature approval into
// a login (or registration) at that site as this user, so op=sign refuses such messages.
internal val NEXID_RESERVED_SIGN_MARKER = "_nexid_".encodeToByteArray()

internal fun isReservedNexidSignMessage(msg: ByteArray): Boolean
{
    val m = NEXID_RESERVED_SIGN_MARKER
    if (msg.size < m.size) return false
    for (i in 0..(msg.size - m.size))
    {
        var j = 0
        while ((j < m.size) && (msg[i + j] == m[j])) j++
        if (j == m.size) return true
    }
    return false
}

@OptIn(ExperimentalUnsignedTypes::class)
fun AcceptIdentityPermHandler(op:String, sess: IdentitySession, msg: ByteArray?, destToSignWith: PayDestination?, nav: ScreenNav)
{
    // Shortcut definitions
    val uri = sess.uri!!  // Only called if already checked
    val queries = uri.queryMap()
    val h = uri.host
    val act = sess.pill.account.value ?: run {
        displayNotice(S.NoAccounts)
        nav.back()
        return
    }

    // If the user accepts this identity operation
    // Turn the identity menu since user has done an identity operation
    enableNavMenuItem(ScreenId.Identity)

    if (op == "sign")
    {
        val path = uri.encodedPath

        val (secret, address) = destToSignWith?.let { Pair(it.secret, it.address) } ?: getSecretAndAddress(act.wallet, h ?: "", path)

        if (secret == null)
        {
            displayError(S.unknownAddress)
            nav.back()
        }
        else if (msg == null)
        {
            displayError(S.nothingToSign)
            nav.back()
        }
        else if (isReservedNexidSignMessage(msg))
        {
            sess.sendErrorReply("reserved_message")
            displayError(S.signReservedMessage)
            nav.back()
        }
        else
        {
            // sigalg=ecdsv: bare OP_CHECKDATASIGVERIFY-compatible data signature (signHashSchnorr requires a hash of the data).
            // absent/ecmsg: the wrapped signMessage form
            // any other value is unsupported - do NOT fall back to ecmsg, since that would return a signature of the wrong algorithm.
            // (IdentityPermScreen pre-checks this before prompting; this is the enforcement point for any other caller.)
            val sigalg = queries["sigalg"]
            if ((sigalg != null) && (sigalg != "ecmsg") && (sigalg != "ecdsv"))
            {
                sess.sendErrorReply("unsupported_sigalg")
                displayError(S.unsupportedSigAlg, sigalg)
                nav.back()
                return
            }
            val msgSig = when (sigalg) {
                "ecdsv" -> libnexa.signHashSchnorr(ecdsvTaggedDigest(msg), secret.getSecret())
                else -> libnexa.signMessage(msg, secret.getSecret())
            }
            if (msgSig == null || msgSig.size == 0)
            {
                displayError(S.badSignature)
                nav.back()
            }
            else
            {
                val sigStr = Codec.encode64(msgSig)
                val msgStr = msg.decodeUtf8()
                val clipboard = """{ "message":"${msgStr.jsonString()}", "address":"${address.toString().jsonString()}", "signature": "${sigStr.jsonString()}" }"""
                later {
                    LogIt.info(clipboard)
                    setTextClipboard(clipboard)
                }
                displayNotice(S.sigInClipboard)

                // If a continuation was provided, give the response to that
                val then = sess.whenDone
                if ((sess.autoHandle)||(then == null))  // Otherwise send it via the default response (http)
                {

                    val reply = queries["reply"]
                    if ((reply == null || reply == "true") && (h != "_"))
                    {
                        val responseProtocol = queries["proto"]
                        var protocol = responseProtocol ?: uri.scheme  // Prefer the protocol requested by the other side, otherwise use the same protocol we got the request from
                        val portStr = if ((uri.port > 0) && (uri.port != 80) && (uri.port != 443)) ":" + uri.port.toString() else ""
                        val cookie = queries["cookie"]

                        // Server BUG workaround: nexid defines a scheme, not a protocol, so "proto" must have been defined to tell me how to
                        // actually contact the server.
                        if (protocol == "nexid") protocol = "http"

                        var sigReq = protocol + "://" + h + portStr + path
                        sigReq += "?op=sign&addr=" + address.toString().urlEncode() + "&sig=" + sigStr.urlEncode() + if (cookie == null) "" else "&cookie=" + cookie.urlEncode()

                        LogIt.info("signature reply: " + sigReq)
                        try
                        {
                            LogIt.info(sigReq)
                            val (resp, status) = Uri.parse(sigReq).loadTextAndStatus(HTTP_REQ_TIMEOUT_MS)
                            LogIt.info("signature response code:" + status.toString() + " response: " + resp)
                            if ((status >= 200) and (status < 250))
                            {
                                displayNotice(resp)
                                nav.back()
                            }
                            else
                            {
                                displayNotice(resp)
                                nav.back()
                            }

                        }
                        catch (e: FileNotFoundException)
                        {
                            displayError(S.badLink)
                            nav.back()
                        }
                        catch (e: IOException)
                        {
                            logThreadException(e)
                            displayError(S.connectionAborted)
                            nav.back()
                        }
                        catch (e: Exception)
                        {
                            displayError(S.connectionException)
                            nav.back()
                        }
                    }
                    else
                    {
                        nav.back()
                    }
                }
                if (then != null)
                {
                    val responseProtocol = queries["proto"]
                    var protocol = responseProtocol ?: uri.scheme
                    val cookie = queries["cookie"]

                    val sigReq = protocol + "://" + h + path +
                      "?op=sign&addr=" + address.toString().urlEncode() + "&sig=" + sigStr.urlEncode() + if (cookie == null) "" else "&cookie=" + cookie.urlEncode()
                    then(sigReq, clipboard, true)
                }
            }
        }
    }
    else
    {
        val success = onProvideIdentity(sess)
        if (success == true)
        {
            handleSuccessfulIdentity(sess)
            if (sess.newDomain) displaySuccess(S.TpRegAccepted)
            // else displaySuccess(S.TpRegAccepted)
        }
        if (success != null) nav.back()
    }
}

fun handleSuccessfulIdentity(sess: IdentitySession)
{
    val wallet = sess.pill.account.value?.wallet
    if (wallet != null)
    {
        val saveDomain = sess.idData
        saveDomain.value?.let {
            if (it.changed || sess.newDomain)
            {
                wallet.upsertIdentityDomain(it)
                wallet.save(true)
                it.changed = false
            }
        }
    }
    // Only allow autoconnect wallet on login or reg operations (not sign or info)
    if ((sess.op == "login") or (sess.op == "reg"))
    {
        val u = sess.uri
        if (u != null)
        {
            if (u.getQueryParameter("connect") != null)
            {
                val host = u.host
                if (host != null)
                {
                    wallyApp?.accessHandler?.let {
                        if (it.activeTo(host) == null)  // only start long polling if its not already started
                            it.startLongPolling(sess.walletConnectProtocol, host, sess.cookie)
                    }
                }
            }
        }
    }
}

@Composable
fun IdentityPermScreen(sess: IdentitySession, nav: ScreenNav)
{
    val candActs = sess.candidateAccounts
    if (candActs?.isEmpty() == true)  // If the list exists but is empty, then there are no possible accounts.  If its null, all accounts apply
    {
        displayError(S.NoAccounts)
        nav.back()
        return
    }

    val uri = sess.uri
    if (uri == null)
    {
        displayError(S.badQR)
        nav.back()
        return
    }

    val queries = uri.queryMap()
    val op = queries["op"]?.lowercase() ?: ""

    var msgToSign by remember { mutableStateOf<ByteArray?>(null) }
    var destToSignWith by remember { mutableStateOf<PayDestination?>(null) }

    var error = ""  // If there's some error but you want to insist on the user actively dismissing the screen, set this to the error to display

    var act = sess.pill.account.collectAsState().value
    if (act==null)
    {
        act = sess.candidateAccounts?.first()
    }
    if (act==null)
    {
        displayError(i18n(S.UnknownDomainRegisterFirst))
        nav.back()
        return
    }

    val h = uri.host

    if (op != "sign")  // sign does not need a host
    {
        if (h == null)
        {
            displayError(S.badLink, "Identity request did not provide a host")
            return
        }
    }

    // If we need registration, but this is a new domain, then we are in the wrong page
    if (identityRegistrationNecessary(op) && sess.newDomain)
    {
        nav.back()
        nav.go(ScreenId.Identity)  // This should never be called because the account won't be one of the choices if the domain does not exist
        return
    }


    val topText = when (op)
    {
        "info" -> S.provideInfoQuestion
        "reg" -> S.provideLoginQuestion
        "login" -> S.provideLoginQuestion
        "sign" -> S.signDataQuestion
        else ->
        {
            displayError(S.badQR, "invalid identity operation")
            nav.back()
            return
        }
    }

    // a sign request whose sigalg this wallet does not implement cannot be served no matter what the user chooses, so don't ask
    if (op == "sign")
    {
        val sigalg = queries["sigalg"]
        if ((sigalg != null) && (sigalg != "ecmsg") && (sigalg != "ecdsv"))
        {
            sess.sendErrorReply("unsupported_sigalg")
            displayError(S.unsupportedSigAlg, sigalg)
            nav.back()
            return
        }
        // nor one asking for a message that could be another site's login challenge (see isReservedNexidSignMessage)
        val reqMsg = queries["sign"]?.urlDecode()?.toByteArray() ?: queries["signhex"]?.let { runCatching { it.fromHex() }.getOrNull() }
        if ((reqMsg != null) && isReservedNexidSignMessage(reqMsg))
        {
            sess.sendErrorReply("reserved_message")
            displayError(S.signReservedMessage)
            nav.back()
            return
        }
    }

    Column(Modifier.fillMaxSize()) {
        UnlockTile(sess.unlock)
        Spacer(Modifier.height(16.dp))
        sess.pill.draw(false)
        Spacer(Modifier.heightIn(5.dp, 100.dp).weight(0.2f))
        CenteredFittedTitleText(topText)
        Spacer(Modifier.heightIn(1.dp, 10.dp).weight(0.05f))
        if (h != null)
        {
            val tm = Modifier.padding(0.dp).fillMaxWidth().align(Alignment.CenterHorizontally)
            val ts = TextStyle(fontStyle = FontStyle.Italic, fontSize = FontScale(1.5))
            Text(h, modifier = tm, style = ts, textAlign = TextAlign.Center)
        }
        Spacer(Modifier.heightIn(1.dp, 100.dp).weight(0.10f))
        act.name.let {
            CenteredSectionText(i18n(S.TpInAccount))
            Spacer(Modifier.heightIn(1.dp, 10.dp).weight(0.05f))
            CenteredText(it)
        }

        if (op == "sign")
        {

            val signAddr = queries["addr"]?.let { PayAddress(it) }
            val signText = queries["sign"]?.urlDecode()
            val signHex = queries["signhex"]
            if (signAddr != null)
            {
                val dest = act.wallet.walletDestination(signAddr)
                destToSignWith = dest
            }
            destToSignWith?.let {
                CenteredSectionText(i18n(S.SigningWithAccount) % mapOf("act" to act.nameAndChain))
                CenteredFittedText(it.address.toString())
            }
            // sigalg=ecdsv request produces a raw (unwrapped) data signature, so approval screen used for user protection:
            // show a caution instead of the plain sign label
            val rawSig = queries["sigalg"] == "ecdsv"
            if (signText != null)
            {
                Spacer(Modifier.height(10.dp))
                CenteredSectionText(if (rawSig) S.taggedSigToSign else S.textToSign)
                if (rawSig) CenteredText(i18n(S.taggedSigCaution))
                WallyBrightEmphasisBox(Modifier.weight(1f).fillMaxWidth()) {
                    Text(signText, modifier = Modifier.wrapContentHeight(align = Alignment.CenterVertically), colorPrimaryDark)
                }
                msgToSign = signText.toByteArray()
            }
            else if (signHex != null)
            {
                CenteredSectionText(if (rawSig) S.taggedSigToSign else S.binaryToSign)
                if (rawSig) CenteredText(i18n(S.taggedSigCaution))
                WallyBrightEmphasisBox(Modifier.weight(1f).fillMaxWidth()) {
                    Text(signHex, modifier = Modifier.wrapContentHeight(align = Alignment.CenterVertically), colorPrimaryDark)
                }
                // signhex is requester-supplied; odd length or non-hex characters make fromHex throw - guard it to avoid composition crashes
                msgToSign = runCatching { signHex.fromHex() }.getOrElse {
                    error = i18n(S.badLink)
                    null
                }
            }
            else
            {
                displayError(S.nothingToSign)
            }
        }

        if (error != "")
        {
            SectionText(S.CannotCompleteTransaction)
            Text(error)
        }

        Spacer(Modifier.weight(1f))  // Push the accept/deny buttons to the bottom

        // show the current registrations by this account
        Column(modifier = Modifier.padding(12.dp,8.dp)) {
            val aa = sess.associatedAccounts
            if (aa != null && aa.isNotEmpty())
            {
                CenteredFittedText(i18n(S.ServiceAssociatedWith))
                CenteredText(aa.joinToString(", ") { it.name })
            }
        }

        Spacer(Modifier.weight(1f))  // Push the accept/deny buttons to the bottom

        ButtonRowAcceptDeny({
            if (sess.pill.account.value?.locked == true)
            {
                sess.unlock.triggerUnlockDialog(true) { }
            }
            else AcceptIdentityPermHandler(op, sess, msgToSign, destToSignWith, nav)
        }, {
            sess.sendErrorReply("user_rejected")
            nav.back()
            displayNotice(S.cancelled)
        },
          acceptText = S.yes,
          denyText = if (error == "") S.no else S.cancel,
          modifier = Modifier.align(Alignment.CenterHorizontally).fillMaxWidth().background(Color.White)
        )
        Spacer(Modifier.height(10.dp))
    }
}


@OptIn(ExperimentalUnsignedTypes::class)
fun onProvideIdentity(sess: IdentitySession): Boolean?
{
    val app = wallyApp!!
    if (true)
    {
        val iuri = sess.uri
        try
        {
            if (iuri != null)
            {
                val tmpHost = iuri.host
                if (tmpHost == null)
                {
                    displayError(S.badLink)
                    return false
                }
                val port = iuri.port
                val path = iuri.encodedPath
                val attribs = iuri.queryMap()
                val challenge:String = attribs["chal"] ?: run {
                    displayError(S.badLink)
                    return false
                }
                val cookie = attribs["cookie"]
                val op:String? = attribs["op"]
                val responseProtocol = attribs["proto"]
                var protocol = responseProtocol ?: iuri.scheme  // Prefer the protocol requested by the other side, otherwise use the same protocol we got the request from

                if (protocol == "nexid") protocol = "http"  // workaround a bug in some servers where they don't provide a protocol in their uri.

                val portStr = if ((port > 0) && (port != 80) && (port != 443)) ":" + port.toString() else ""

                val act = sess.pill.account.value ?: try
                {
                    app.primaryAccount
                }
                catch (e: PrimaryWalletInvalidException)
                {
                    displayError(S.primaryAccountRequired)
                    return false
                }
                if (act.locked)
                {
                    displayError(S.NoAccounts)
                    return false
                }

                val wallet = act.wallet
                val idData = sess.idData.value
                val seed = if (idData != null)
                {
                    if (idData.useIdentity == IdentityDomain.COMMON_IDENTITY)
                        Bip44Wallet.COMMON_IDENTITY_SEED
                    else if (idData.useIdentity == IdentityDomain.IDENTITY_BY_HASH)
                        tmpHost + path
                    else
                    {
                        LogIt.severe("Invalid identity selector; corrupt?")
                        Bip44Wallet.COMMON_IDENTITY_SEED
                    }
                }
                else
                    Bip44Wallet.COMMON_IDENTITY_SEED

                val identityDest: PayDestination = wallet.destinationFor(seed)

                // This is a coding bug in the wallet
                val secret = identityDest.secret ?: throw IdentityException("Wallet failed to provide an identity with a secret", "bad wallet", ErrorSeverity.Severe)
                val address = identityDest.address ?: throw IdentityException("Wallet failed to provide an identity with an address", "bad wallet", ErrorSeverity.Severe)

                // Only allow autoconnect wallet on login or reg operations (not sign or info)
                // This is before the specific op handling because those statement  return when finished
                if ((op == "login") or (op == "reg"))
                {
                    if (iuri.getQueryParameter("connect") != null)
                    {
                        val hostAndPort = tmpHost + portStr
                        wallyApp?.accessHandler?.let {
                            if (it.activeTo(hostAndPort) == null)  // only start long polling if its not already started
                                it.startLongPolling(sess.walletConnectProtocol, hostAndPort, sess.cookie)
                        }
                    }
                }

                if (op == "login")
                {
                    val chalToSign = tmpHost + portStr + "_nexid_" + op + "_" + challenge
                    LogIt.info("challenge: " + chalToSign + " cookie: " + cookie)

                    val sig = libnexa.signMessage(chalToSign.toByteArray(), secret.getSecret())
                    if (sig == null || sig.size == 0) throw IdentityException("Wallet failed to provide a signable identity", "bad wallet", ErrorSeverity.Severe)
                    val sigStr = Codec.encode64(sig)
                    LogIt.info("signature is: " + sigStr)

                    var loginReq = protocol + "://" + tmpHost + portStr + path
                    loginReq += "?op=login&addr=" + address.toString().urlEncode() + "&sig=" + sigStr.urlEncode() + (if (cookie != null) "&cookie=" + cookie.urlEncode() else "")

                    if ((sess.autoHandle)||(sess.whenDone == null)) app.handleLogin(loginReq)
                    sess.whenDone?.invoke(loginReq, "", true)
                    return true
                }
                else if ((op == "reg") || (op == "info"))
                {
                    val chalToSign = tmpHost + portStr + "_nexid_" + op + "_" + challenge
                    LogIt.info("Identity operation: reg or info: address: " + identityDest.address + "  challenge: " + chalToSign + "  cookie: " + cookie)

                    val sig = libnexa.signMessage(chalToSign.toByteArray(), secret.getSecret())
                    if (sig == null || sig.size == 0) throw IdentityException("Wallet failed to provide a signable identity", "bad wallet", ErrorSeverity.Severe)
                    val sigStr = Codec.encode64(sig)
                    LogIt.info("Signature is: " + sigStr + "  hex: " + sig.toHex())

                    // "reg" = create-and/or-login (upsert): bind this (host, topic) to the
                    // consenting account so future non-identity TDPP requests route here. 
                    // "info" can be sent without any trust relationship, so it must NEVER create a registration.
                    if (op == "reg")
                    {
                        val tdppDomain = app.tpDomains.loadCreateDomain(tmpHost, attribs["topic"] ?: "")
                        if (tdppDomain.accountName.isEmpty())
                        {
                            tdppDomain.accountName = act.name
                            app.tpDomains.save()
                        }
                    }

                    val params = mutableMapOf<String, String>()
                    params["op"] = op
                    params["addr"] = address.toString().jsonString()
                    params["sig"] = sigStr.jsonString()
                    params["cookie"] = cookie.toString().jsonString()

                    val identityInfo = wallet.lookupIdentityInfo(address)

                    // Supply additional requested data
                    if (idData != null)
                    {
                        val perms = mutableMapOf<String, Boolean>()
                        idData.getPerms(perms)
                        for (i in nexidParams)
                        {
                            if (attribs.containsKey(i))
                            {
                                val req = attribs[i]

                                if (perms[i] == true)
                                {
                                    val info = identityInfo?.getString(i, null)
                                    if (info == null || info == "")  // missing some info that is needed
                                    {
                                        nav.go(ScreenId.IdentityEdit)
                                        return null
                                    }
                                    else
                                    {
                                        params[i] = info
                                    }
                                }
                                else
                                {
                                    if (req == "m")  // mandatory, so this login won't work
                                    {
                                        displayError(i18n(withholdingMandatoryInfo))
                                    }
                                }
                            }
                        }
                    }

                    val loginReq = protocol + "://" + tmpHost + portStr + path + "?cookie=" + cookie.toString().urlEncode()

                    val jsonBody = StringBuilder("{")
                    var firstTime = true
                    for ((k, value) in params)
                    {
                        if (!firstTime) jsonBody.append(',')
                        else firstTime = false
                        jsonBody.append('"')
                        jsonBody.append(k)
                        jsonBody.append("""":"""")
                        jsonBody.append(value)
                        jsonBody.append('"')
                    }
                    jsonBody.append('}')

                    var ret = false
                    if ((sess.autoHandle)||(sess.whenDone == null))
                    {
                        ret = app.handlePostLogin(loginReq, jsonBody.toString())
                    }
                    sess.whenDone?.let { ret = it.invoke(loginReq, jsonBody.toString(), true) }
                    return ret
                }
                else if (op == "sign")
                {

                    val msg = attribs["sign"]?.encodeToByteArray() // msgToSign
                    if (msg == null)
                    {
                        displayError(S.nothingToSign)
                        return  false
                    }
                    else if (isReservedNexidSignMessage(msg))
                    {
                        sess.sendErrorReply("reserved_message")
                        displayError(S.signReservedMessage)
                        return false
                    }
                    else
                    {
                        // same sigalg selection as the primary op=sign handler above (see AcceptIdentityPermHandler)
                        val sigalg = attribs["sigalg"]
                        if ((sigalg != null) && (sigalg != "ecmsg") && (sigalg != "ecdsv"))
                        {
                            sess.sendErrorReply("unsupported_sigalg")
                            displayError(S.unsupportedSigAlg, sigalg)
                            return false
                        }
                        val msgSig = when (sigalg) {
                            "ecdsv" -> libnexa.signHashSchnorr(ecdsvTaggedDigest(msg), secret.getSecret())
                            else -> libnexa.signMessage(msg, secret.getSecret())
                        }
                        if (msgSig == null || msgSig.size == 0)
                        {
                            displayError(S.badSignature)
                            return false
                        }
                        else
                        {
                            val sigStr = Codec.encode64(msgSig)

                            val msgStr = msg.decodeUtf8()
                            val s = """{ "message":"${msgStr.jsonString()}", "address":"${address.toString().jsonString()}", "signature": "${sigStr.jsonString()}" }"""
                            LogIt.info(s)
                            setTextClipboard(s)
                            displayNotice(S.sigInClipboard)

                            val sigReq = protocol + "://" + tmpHost + portStr + path + "?op=sign&addr=" + address.toString() + "&sig=" + sigStr.urlEncode() + if (cookie == null) "" else "&cookie=" + cookie.urlEncode()
                            val cb = sess.whenDone
                            if ((sess.autoHandle)||(cb == null))
                            {
                                val reply = attribs["reply"]
                                if (reply == null || reply == "true")
                                {
                                    try
                                    {
                                        val result = Url(sigReq).readBytes(HTTP_REQ_TIMEOUT_MS, 1000)
                                        if (result.size < 100) displayNotice(result.decodeUtf8())
                                    }
                                    catch (e: CannotLoadException)
                                    {
                                        displayError(S.connectionException)
                                    }
                                    catch (e: Exception)
                                    {
                                        displayUnexpectedException(e)
                                    }
                                }
                            }
                            if (cb != null) cb(sigReq, "", true)
                        }
                    }
                }
            }
            else  // uri was null
            {
                return false
            }
        }
        catch (e: IdentityException)
        {
            logThreadException(e)
            return false
        }
    }
    return true
}


@Composable
fun SendToPermScreen(sess: TricklePaySession , nav: ScreenNav)
{
    var breakIt = false // TODO allow a debug mode that produces bad tx

    val u: Uri = sess.proposalUrl ?: return

    val sa: List<Pair<PayAddress, Long>> = sess.proposedDestinations ?: return

    val acc = sess.pill.account.collectAsState().value ?: sess.candidateAccounts?.first()
    if (acc==null)
    {
        displayError(i18n(S.UnknownDomainRegisterFirst))
        nav.back()
        return
    }

    val tpc = sess.topic.let {
        if (it == null) ""
        else ":" + it
    }

    var total = 0L
    for (it in sa)
        total += it.second

    val ars = sess.askReasons
    val askReasons = if (ars.isNotEmpty()) ars.joinToString("\n") else ""

    val domainAndTopic = u.authority + tpc

    Column(Modifier.padding(8.dp, 2.dp).testTag("ActionPermissionScreensColumn")) {
        Spacer(Modifier.height(16.dp))
        sess.pill.draw(false)
        Spacer(Modifier.height(8.dp))
        CenteredSectionText(S.TpSendToTitle)
        Text(domainAndTopic)
        CenteredSectionText(S.TpInAccount)
        Text(acc.nameAndChain)
        CenteredSectionText(S.TpSpends)
        Text(acc.cryptoFormat.format(acc.fromFinestUnit(total)) + " " + acc.currencyCode)
        Text(sess.reason ?: "")
        CenteredSectionText(S.TpWhyNotAuto)
        Text(askReasons)

        Spacer(Modifier.height(10.dp))
        WallyDivider()
        Spacer(Modifier.height(5.dp))

        Spacer(Modifier.width(1.dp).weight(1f))  // push buttons to the bottom

        ButtonRowAcceptDeny({
            try
            {
                sess.acceptSendToRequest()
                displaySuccess(S.TpSendRequestAccepted)
            }
            catch(e:WalletNotEnoughBalanceException)
            {
                displayError(S.insufficentBalance)
            }
            catch(e:WalletNotEnoughTokenBalanceException)
            {
                displayError(S.insufficentTokenBalance)
            }
            catch(e:WalletException)
            {
                displayUnexpectedException(e)
            }
            nav.back()
        }, {
            sess.rejectSendToRequest()
            nav.back()
            displayNotice(S.TpSendRequestDenied)
        },
          acceptText = S.accept, denyText = S.deny,
          modifier = Modifier.align(Alignment.CenterHorizontally).fillMaxWidth().background(Color.White)
        )
    }
}

fun getSecretAndAddress(wallet: Wallet, host: String?, path: String?): Pair<Secret, PayAddress>
{
    val seed = if (host == null) Bip44Wallet.COMMON_IDENTITY_SEED
    else
    {
        val idData = wallet.lookupIdentityDomain(host)
        if (idData != null)
        {
            if (idData.useIdentity == IdentityDomain.COMMON_IDENTITY)
                Bip44Wallet.COMMON_IDENTITY_SEED
            else if (idData.useIdentity == IdentityDomain.IDENTITY_BY_HASH)
                host + ( path ?: "")
            else
            {
                LogIt.severe("Invalid identity selector; corrupt?")
                Bip44Wallet.COMMON_IDENTITY_SEED
            }
        }
        else
            Bip44Wallet.COMMON_IDENTITY_SEED
    }

    val identityDest: PayDestination = wallet.destinationFor(seed)

    // This is a coding bug in the wallet
    val secret = identityDest.secret ?: throw IdentityException("Wallet failed to provide an identity with a secret", "bad wallet", ErrorSeverity.Severe)
    val address = identityDest.address ?: throw IdentityException("Wallet failed to provide an identity with an address", "bad wallet", ErrorSeverity.Severe)
    return Pair(secret, address)
}

fun HandleIdentity(uri: Uri, autoHandle: Boolean, then: ((String, String,Boolean?)->Boolean)?= null): Boolean
{
    val sess = IdentitySession(uri,  then)
    sess.autoHandle = autoHandle
    LogIt.info(sourceLoc() +": Handle identity operation")
    val h = uri.host
    if (h == null)
    {
        displayError(S.unknownOperation)
        return false
    }

    val operation = uri.getQueryParameter("op")
    if (operation == null)
    {
        displayError(S.unknownOperation)
        return false
    }
    var useOp = true
    if (operation.lowercase() == "login")
    {
        val wa = wallyApp!!
        // Get all accounts that we could use to log in, preferring the focused one
        val tryActs = wa.orderedAccounts(true)
        tryActs.reprocess(object : Comparator<String>
        {
            override fun compare(a: String, b: String): Int
            {
                // prefer the focused account
                if (wa.focusedAccount.value?.name == a) return Int.MIN_VALUE
                if (wa.focusedAccount.value?.name == b) return Int.MAX_VALUE
                return a.compareTo(b)
            }
        }) { e ->  // filter in accounts that have logged in
            val idd = e.value.wallet.lookupIdentityDomain(h)
            (idd != null)
        }

        if (tryActs.isEmpty())
        {
            displayError(S.UnknownDomainRegisterFirst)
            return false
        }
        // candidates and associated are the same for login
        sess.candidateAccounts = tryActs
        sess.associatedAccounts = tryActs
        // otherwise  head to the identityOp screen... (below)
    }
    else if (operation.lowercase() == "reg")
    {
        val wa = wallyApp!!
        // Get all accounts that we could use to log in, preferring the focused one
        val tryActs = wa.orderedAccounts(true)
        tryActs.reprocess(object : Comparator<String>
        {
            override fun compare(p0: String, p1: String): Int
            {
                val domainP0 = wa.accounts[p0]?.wallet?.lookupIdentityDomain(h)
                val domainP1 = wa.accounts[p1]?.wallet?.lookupIdentityDomain(h)
                // first, prefer the accounts that have an existing registration with this service
                if ((domainP0 != null)&&(domainP1 == null)) return Int.MIN_VALUE
                if ((domainP1 != null)&&(domainP0 == null)) return Int.MAX_VALUE
                // next prefer the focused account
                if (wa.focusedAccount.value?.name == p0) return Int.MIN_VALUE
                if (wa.focusedAccount.value?.name == p1) return Int.MAX_VALUE
                // otherwise, order by name
                return p0.compareTo(p1)
            }
        }) { e ->  true }  // Any account could be used for registration

        if (tryActs.isEmpty())
        {
            displayError(S.NoAccounts)
            return false
        }
        sess.candidateAccounts = tryActs

        val ascActs = wa.orderedAccounts(true)
        ascActs.reprocess(object : Comparator<String>
        {
            override fun compare(a: String, b: String): Int
            {
                // order by name
                return a.compareTo(b)
            }
        }) { e ->
            val idd = e.value.wallet.lookupIdentityDomain(h)
            (idd != null)
        }
        sess.associatedAccounts = ascActs
        if (ascActs.isEmpty()) useOp = false  // Asking to register
        else
        {
            // Look for a domain that does not require any additional info
            // TODO: this should be done within the login/perm request screen on a per account basis.  Right now I'm just making an assumption based on one match
            for (a in ascActs)
            {
                val domain = a.wallet.lookupIdentityDomain(h)
                if (domain != null)
                {
                    // make a copy of the current info, apply the new reqs to the copy
                    val d = domain.clone()
                    d.setReqs(uri.queryMap())
                    // If the new requests are NOT the same or a narrowing of the perms given, then I need to ask for perms.
                    if (!d.permsWithinReqs())
                    {
                        useOp = false
                    }
                }
            }
        }
    }
    else if (operation.lowercase() == "sign")
    {
        val wa = wallyApp!!
        // Get all accounts that we could use to log in, preferring the focused one
        val tryActs = wa.orderedAccounts(true)
        tryActs.reprocess(object : Comparator<String>
        {
            override fun compare(a: String, b: String): Int
            {
                val domainP0 = wa.accounts[a]?.wallet?.lookupIdentityDomain(h)
                val domainP1 = wa.accounts[b]?.wallet?.lookupIdentityDomain(h)
                // first, prefer the accounts that have an existing registration with this service
                if ((domainP0 != null)&&(domainP1 == null)) return Int.MIN_VALUE
                if ((domainP1 != null)&&(domainP0 == null)) return Int.MAX_VALUE
                // next prefer the focused account
                if (wa.focusedAccount.value?.name == a) return Int.MIN_VALUE
                if (wa.focusedAccount.value?.name == b) return Int.MAX_VALUE
                // otherwise, order by name
                return a.compareTo(b)
            }
        }) { e ->  true }  // Any account could be used for registration

        if (tryActs.isEmpty())
        {
            displayError(S.NoAccounts)
            return false
        }
        sess.candidateAccounts = tryActs
        sess.associatedAccounts = null
    }
    LogIt.info(sourceLoc() +": Launch identity operation")
    if (useOp) nav.go(ScreenId.IdentityOp, data = sess)
    else nav.go(ScreenId.Identity, data = sess)
    /*
    if (useOp) wallyApp?.later {
        LogIt.info(sourceLoc() +": send screen change")
        externalDriver.send(GuiDriver(ScreenId.IdentityOp, uri = uri))
    }
    else wallyApp?.later { externalDriver.send(GuiDriver(ScreenId.Identity, uri = uri)) }
     */
    return true
}
