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
import androidx.compose.material.icons.outlined.Check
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
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import com.ionspin.kotlin.bignum.decimal.BigDecimal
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
import androidx.compose.runtime.collectAsState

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

/** Make this domain's requirements those of the identity request [uri] only: what it does not ask for is not asked for ('x'), whatever an
 *  earlier request asked */
fun IdentityDomain.setRequestReqs(uri: Uri)
{
    attestR = 'x'; avaR = 'x'; billingR = 'x'; dobR = 'x'; emailR = 'x'; hdlR = 'x'; phoneR = 'x'; postalR = 'x'; realnameR = 'x'; smR = 'x'
    setReqs(uri.queryMap())
}

class IdentitySession(val uri: Uri?, val whenDone: ((String, String, Boolean?)->Boolean)?= null)
{
    var newDomain = false
    /** An information request from a service this account has had nothing to do with: what the user shares is remembered for it */
    var firstContact = false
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
            // A registration or information request: what the user would share with it, for the "Requested Information" switches.  For a
            // service this account knows, what the user allowed it before (a required piece is always on).  A registration stores the
            // switches; an information request uses them for itself only, unless it is the first contact with the service: then it stores them.
            if ((op == "reg") || (op == "info"))
            {
                if (tmp == null)  // A new service: required and recommended on
                {
                    tmp = IdentityDomain(uri, IdentityDomain.COMMON_IDENTITY)
                    if (op == "reg") newDomain = true else firstContact = true
                }
                else
                {
                    tmp = tmp.clone()  // (the stored one is changed only if this is accepted)
                    tmp.setRequestReqs(uri)
                    tmp.setPerms(uri.queryMap().filterValues { it == "m" }.mapValues { true })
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
fun IconLabelValueRow(icon: ImageVector, labelRes: Int, value: String, valueStyle: TextStyle = MaterialTheme.typography.bodyLarge){
    IconLabelValueRow(icon, i18n(labelRes), value, valueStyle)
}

@Composable
/** [label] (static text: small and purple) and [value] (data: black, in [valueStyle], larger the more it matters) */
fun IconLabelValueRow(icon: ImageVector, label: String, value: String, valueStyle: TextStyle = MaterialTheme.typography.bodyLarge)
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
          style = valueStyle,
          color = Color.Black
        )
    }
}

/** A heading or other static text on a request screen: small, purple, not bold (the request's own data is black, and larger) */
@Composable
fun PermHeading(text: String, modifier: Modifier = Modifier)
{
    Text(text, modifier.fillMaxWidth(), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Normal, color = wallyPurple,
      textAlign = TextAlign.Center)
}

@Composable
fun PermHeading(textRes: Int, modifier: Modifier = Modifier) = PermHeading(i18n(textRes), modifier)

/**
 * The "Will Not Automatically Sign Because" card: why [sess]'s request was not signed automatically, one reason a line, then [extra] (e.g.
 * "Reset and Accept").  A reason that a change of the service's settings removes (TricklePaySession.askFixes) has a button for it on its
 * right: "enable" (automatic payments) or "increase" (a limit, to what this request needs).  Clicking it makes the change, and the reason
 * goes.  When every reason has gone, so does the card (with [extra]).  Nothing is shown if there are no reasons.
 */
@Composable
fun TdppWhyNotAutoCard(sess: TricklePaySession, modifier: Modifier = Modifier, extra: @Composable ColumnScope.() -> Unit = {})
{
    var fixed by remember(sess) { mutableStateOf(setOf<String>()) }
    val reasons = sess.askReasons.withIndex().filter { it.value !in fixed }
    if (reasons.isEmpty()) return
    // Its title on its top edge, as the service settings' cards
    EdgeTitledCard(i18n(S.TpWhyNotAuto), modifier.testTag("TpWhyNotAuto")) {
        Column(Modifier.fillMaxWidth().testTag("TpWhyNotAutoReasons")) {
            for ((i, reason) in reasons)
            {
                val fix = sess.askFixes[reason]
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).testTag("TpAskReason$i"), verticalAlignment = Alignment.CenterVertically) {
                    Text(reason, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = Color.Black)
                    if (fix != null)
                    {
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                          onClick = {
                              sess.applyAskFix(fix)
                              fixed = fixed + reason
                          },
                          modifier = Modifier.height(30.dp).testTag("TpAskFix$i"),
                          contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        ) {
                            Text(i18n(if (fix is TdppAskFix.EnableAutomatic) S.TpEnableAutomatic else S.TpIncreaseLimit),
                              style = MaterialTheme.typography.labelMedium, color = wallyPurple)
                        }
                    }
                }
            }
        }
        extra()
    }
}

@Composable
fun SpecialTxPermScreen(sess: TricklePaySession, unlock: UnlockViewModel)
{
    // Change the title if the request is for a partial transaction
    val titleRes = if (sess.tflags and (TDPP_FLAG_FIRSTN or TDPP_FLAG_RANGE) != 0) S.IncompleteTpTransactionFrom else S.SpecialTpTransactionFrom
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
                // Styled as the asset information request: headings and other static text small and purple, the request's own data
                // black and larger, the more so the more it matters
                VSpacer(0.02f, 22.dp)
                PermHeading(i18n(titleRes), Modifier.padding(horizontal = 16.dp))
                if (fromEntity != null)
                {
                    VSpacer(0.01f, 6.dp)
                    CenteredFittedWithinSpaceText(text = fromEntity, startingFontScale = 1.5, FontWeight.Bold, fontColor = Color.Black)
                }
                if (topic != "")
                {
                    VSpacer(0.01f, 4.dp)
                    CenteredFittedWithinSpaceText(text = topic, startingFontScale = 1.25, FontWeight.Medium, fontColor = Color.Black)
                }

                val reason = sess.reason
                if (reason != null)
                {
                    VSpacer(0.01f, 6.dp)
                    Text(
                      text = reason,
                      modifier = Modifier.padding(horizontal = 16.dp),
                      style = MaterialTheme.typography.bodyLarge,
                      color = Color.Black,
                      textAlign = TextAlign.Center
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
                        PermHeading(S.sending)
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
                                      value = acc.cryptoFormat.format(acc.fromFinestUnit(netSats)),
                                      valueStyle = MaterialTheme.typography.titleLarge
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
                        PermHeading(S.receiving)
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
                                      value = acc.cryptoFormat.format(acc.fromFinestUnit(netSats)),
                                      valueStyle = MaterialTheme.typography.titleLarge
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

            // Why it was not signed automatically, with what would change that
            if (error.isEmpty()) TdppWhyNotAutoCard(sess, Modifier.padding(horizontal = 16.dp))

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

    // An Asset Authority Proof Request asks which assets this wallet administers (holds authorities of), not which it holds
    val authProofRequest = sess.isAuthorityProofRequest
    val alist = sess.assetInfoList?.assets
    val assetVm = remember { AssetViewModel(false) }
    // The authority flags this wallet would prove for each group (adminMode only)
    val authorityFlags = remember(acc, authProofRequest) {
        val flags = mutableMapOf<GroupId, ULong>()
        if (authProofRequest) for (sp in authoritiesToProve(provableUtxos(acc.wallet), sess.authorityProofAssets, sess.authorityProofFlags))
        {
            val gi = sp.priorOutScript.groupInfo(sp.amount) ?: continue
            flags[gi.groupId] = (flags[gi.groupId] ?: 0UL) or gi.authorityFlags
        }
        flags
    }
    // combine utxos of assets of the same type for display purposes, off the recomposition path
    val numAssetsToShare = remember(alist, acc, authProofRequest) {
        val amounts = mutableMapOf<GroupId, Long>()
        val infos = mutableMapOf<GroupId, AssetInfo>()
        if (authProofRequest)
        {
            for (gid in authorityFlags.keys)
                infos[gid] = acc.assets[gid]?.assetInfo ?: wallyApp!!.assetManager.assets[gid] ?: AssetInfo(gid)
            assetVm.assets.value = infos.values.toList()
            return@remember infos.size
        }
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
                  text = i18n(if (authProofRequest) S.TpAssetAdminAsk else S.TpAssetInfoAsk),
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
                          labelRes = if (authProofRequest) S.TpAssetsYouAdminister else S.TpAssetsYouOwn,
                          value = numAssetsToShare.toString()
                        )
                        if (authProofRequest)
                        {
                            // Each group's authorities (e.g. MINT,MELT) where the amount would be
                            val assets = assetVm.assets.collectAsState().value
                            Column {
                                for (asset in assets) AssetTinyRow(asset) {
                                    Text(GroupAuthorityFlags.toString(authorityFlags[asset.groupId] ?: 0UL), style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                        else AssetTinyTable(assetVm)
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
                  if (authProofRequest)
                  {
                      val n = sess.acceptAssetAuthorityProofRequest()
                      displaySuccess(if (n > 0) i18n(S.TpProvedAuthorities) % mapOf("num" to n.toString()) else i18n(S.TpNoAuthoritiesToProve))
                  }
                  else
                  {
                      val details = sess.acceptAssetRequest()
                      displaySuccess(S.TpAssetRequestAccepted, details)
                  }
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
              if (authProofRequest) sess.rejectAssetAuthorityProofRequest() else sess.rejectAssetRequest()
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
            // A registration stores what the user shares; an information request only if it was the first contact with the service
            val store = when (sess.op)
            {
                "reg" -> true
                "info" -> sess.firstContact
                else -> it.changed || sess.newDomain
            }
            if (store)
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
                        if (it.activeTo(host, sess.cookie) == null)  // only start long polling if this session is not already connected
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

        // What a registration or information request would share: the user may change it
        if ((op == "info") || (op == "reg")) sess.idData.collectAsState().value?.let { RequestedInfoCard(it, Modifier.padding(horizontal = 12.dp)) }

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
                CenteredFittedText(i18n(S.ServiceAssociatedWith), modifier = Modifier.fillMaxWidth())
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
                            if (it.activeTo(hostAndPort, sess.cookie) == null)  // only start long polling if this session is not already connected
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

                    // (the information this service is given: a unique identity's own, else the common identity's)
                    val identityInfo = identityInfoFor(act, idData)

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
                                        nav.go(ScreenId.IdentityEdit, data = identityEditTarget(sess))  // (it shows what this request asks for)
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


/** The quantities of one output of an editable "/sendto" request ([index] is its position in the request), entered as on the send screen */
@Composable
/** [showAddress]: show where this line pays (when the request pays several places), in full, in a font small enough to fit */
fun SendToLineEditor(acc: Account, line: SendToLine, index: Int, showAddress: Boolean)
{
    // No hint of a quantity the request does not suggest (0)
    var nativeText by remember(line) { mutableStateOf(line.native.value.let { if (it > 0) acc.fromFinestUnit(it).toPlainString() else "" }) }
    Spacer(Modifier.height(8.dp))
    if (showAddress)
    {
        // The destination without the asset it carries (the asset is shown below)
        val addr = line.destination.address?.toString() ?: line.address.toString()
        BasicText(addr, Modifier.fillMaxWidth().testTag("SendToAddress$index"), maxLines = 1, softWrap = false,
          autoSize = TextAutoSize.StepBased(4.sp, 14.sp, 0.5.sp))
    }
    // The dust that carries an asset is negligible: not shown, not editable
    if (!line.nativeIsDust) WallyNumericInputFieldBalance(
      mod = Modifier.testTag("SendToNative$index"),
      amount = nativeText,
      label = i18n(S.amountPlain) + " (" + acc.currencyCode + ")",
      placeholder = i18n(S.enterNEXAmount),
    ) {
        val txt = if (it == "all") (acc.balance?.toPlainString() ?: "0") else it.replace(",", "")
        nativeText = txt
        line.native.value = try { if (txt.isEmpty()) 0L else acc.toFinestUnit(BigDecimal.parseString(txt, 10)) } catch (e: Exception) { 0L }
    }
    val gid = line.groupId ?: return
    val ai = wallyApp?.assetManager?.track(gid) ?: return
    // As the special transaction screen shows an asset, with its quantity in a small edit box.  No hint of a quantity not suggested (0).
    var qtyText by remember(line) { mutableStateOf(line.tokens.value.let { if (it > 0) ai.tokenDecimalFromFinestUnit(it).toPlainString() else "" }) }
    Box(Modifier.padding(top = 4.dp).testTag("SendToAsset$index")) {
        AssetTinyRow(ai) {
            InsetNumberField(qtyText, ai.tokenInfo?.genesisInfo?.decimal_places ?: 0, Modifier.testTag("SendToAssetQty$index")) {
                qtyText = it
                line.tokens.value = try { if (it.isEmpty() || it == ".") 0L else ai.tokenDecimalToFinestUnit(ai.tokenDecimalFromString(it)) } catch (e: Exception) { 0L }
            }
        }
    }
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

    val limitsExceeded = sess.exceededPeriods.isNotEmpty()

    /** Pay it (Accept, or Reset and Accept) */
    fun accept()
    {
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
    }

    val domainAndTopic = u.authority + tpc

    val editable = sess.sendToEditable
    val lines = sess.sendToLines
    // Recompose (and recheck what can be sent) as the user edits the quantities
    for (l in lines) { l.native.collectAsState().value; l.tokens.collectAsState().value }
    val shortfalls = sess.sendToShortfalls(acc)
    // Why accept is disabled, shown just above it
    val blocked: String? = when
    {
        editable && !sess.sendToSendsAnything() -> i18n(S.TpEnterAmountsToSend)
        shortfalls.isNotEmpty() -> i18n(S.TpNotEnoughAssets) % mapOf("amounts" to shortfalls.joinToString(", ") { (gid, held) ->
            val ai = wallyApp?.assetManager?.track(gid)
            val name = ai?.nft?.title?.takeIf { it.isNotEmpty() } ?: ai?.name ?: ai?.ticker ?: gid.toString()
            i18n(S.TpAssetAmountOf) % mapOf("amt" to (ai?.tokenDecimalFromFinestUnit(held)?.toPlainString() ?: held.toString()), "assetName" to name)
        })
        else -> null
    }

    // Styled as the asset information request: headings and other static text small and purple, the request's own data black and
    // larger, the more so the more it matters (who asks, then what it spends)
    Column(Modifier.fillMaxSize().testTag("ActionPermissionScreensColumn")) {
        Spacer(Modifier.height(16.dp))
        sess.pill.draw(false)

        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Column(Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                PermHeading(S.TpSendToTitle)
                Spacer(Modifier.height(6.dp))
                CenteredFittedWithinSpaceText(domainAndTopic, 1.5, FontWeight.Bold, Color.Black)
                sess.reason?.takeIf { it.isNotBlank() }?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyLarge, color = Color.Black, textAlign = TextAlign.Center)
                }
            }

            PermHeading(S.TpSpends)
            Spacer(Modifier.height(4.dp))
            if (!editable)
            {
                // Not counting the dust that carries assets, which is negligible
                val native = sess.sendToNative()
                if (native > 0) Text(acc.cryptoFormat.format(acc.fromFinestUnit(native)) + " " + acc.currencyCode,
                  Modifier.fillMaxWidth().testTag("SendToNativeTotal"), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Medium,
                  color = Color.Black, textAlign = TextAlign.Center)
                // An address can carry tokens: show every asset the request sends, and how many
                if (sess.sendToAssets.amounts.collectAsState().value.isNotEmpty())
                {
                    Box(Modifier.fillMaxWidth().testTag("SendToAssets")) { AssetTinyTable(sess.sendToAssets) }
                }
            }
            else
            {
                // The user chooses every quantity, with the send screen's entry fields.  0 (or empty) sends none of it.
                val showAddresses = sess.sendToHasSeveralDestinations()
                for ((i, line) in lines.withIndex()) SendToLineEditor(acc, line, i, showAddresses)
            }

            Spacer(Modifier.height(16.dp))
            PermHeading(S.TpInAccount)
            Spacer(Modifier.height(4.dp))
            Text(acc.nameAndChain, Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium, color = Color.Black, textAlign = TextAlign.Center)

            Spacer(Modifier.height(10.dp))
            TdppWhyNotAutoCard(sess) {
                // Reset and Accept: restart the tallies of the periods whose limits this payment exceeds (not the others), just after now, so
                // this payment (dated when it is sent) is the last of the old periods and is not counted in the new ones; then pay it
                if (limitsExceeded)
                {
                    Spacer(Modifier.height(8.dp))
                    Button(
                      onClick = {
                          sess.resetExceededPeriods(TDPP_RESET_DELAY_SECONDS)
                          accept()
                      },
                      enabled = blocked == null,
                      modifier = Modifier.align(Alignment.CenterHorizontally).testTag("TpResetAndAccept"),
                      colors = ButtonDefaults.buttonColors(containerColor = wallyPurple, contentColor = Color.White)
                    ) {
                        Icon(imageVector = Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(i18n(S.TpResetAndAccept))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }

        WallyDivider()
        Spacer(Modifier.height(5.dp))
        if (blocked != null) Text(blocked, Modifier.fillMaxWidth().testTag("SendToBlocked"), color = Color.Red, textAlign = TextAlign.Center)
        ButtonRowAcceptDeny(accept = { accept() }, deny = {
            sess.rejectSendToRequest()
            nav.back()
            displayNotice(S.TpSendRequestDenied)
        },
          acceptText = S.accept, denyText = S.deny, acceptEnabled = blocked == null, showDisabledAccept = true,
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

/**
 * Where the identity information [act] gives the service [domain] is kept: with a unique identity, the service's own (kept under the
 * identity for the service's domain, whatever the path of its requests); else (or if [domain] is null) the common identity's.
 */
fun identityInfoAddress(act: Account, domain: IdentityDomain?): PayAddress? =
  if (domain?.useIdentity == IdentityDomain.IDENTITY_BY_HASH) identityInfoAddress(act, domain.domain) else identityInfoAddress(act, null as String?)

/** Where the identity information for the service [domainName] is kept (its unique identity's), or the common identity's if it is null */
fun identityInfoAddress(act: Account, domainName: String?): PayAddress? =
  act.wallet.destinationFor(domainName ?: Bip44Wallet.COMMON_IDENTITY_SEED).address

/** The identity information [act] gives the service [domain] (see [identityInfoAddress]); null if there is none */
fun identityInfoFor(act: Account, domain: IdentityDomain?): IdentityInfo? = identityInfoAddress(act, domain)?.let { act.wallet.lookupIdentityInfo(it) }

/** What the identity editor ([ScreenId.IdentityEdit]) edits: the identity information for the service [domain] (its unique identity's), or
 *  the common identity's if null; [request]: the identity request that it is for, if any (to show what that asks for) */
data class IdentityEditTarget(val domain: String?, val request: Uri? = null)

/** What the identity editor edits for the identity request [sess]: the information its service is given */
fun identityEditTarget(sess: IdentitySession): IdentityEditTarget =
  IdentityEditTarget(sess.idData.value?.takeIf { it.useIdentity == IdentityDomain.IDENTITY_BY_HASH }?.domain, sess.uri)

/** The name of the identity information [k] (one of [nexidParams]), as the user knows it */
fun identityFieldName(k: String): String = when (k)
{
    "hdl" -> i18n(S.UsernameOrAliasText)
    "email" -> i18n(S.EmailText)
    "realname" -> i18n(S.NameText)
    "postal" -> i18n(S.PostalAddressText)
    "billing" -> i18n(S.BillingAddressText)
    "sm" -> i18n(S.SocialMediaText)
    "ph" -> i18n(S.IdPhone)
    "dob" -> i18n(S.IdBirthday)
    "ava" -> i18n(S.IdAvatar)
    "attest" -> i18n(S.IdAttestations)
    else -> k
}

/** One piece of identity information an identity request asks for: [key] (of [nexidParams]), whether it would be [given] (the user allowed
 *  it), and the user's [value] of it (null if they have none) */
data class IdentityFieldAsk(val key: String, val required: Boolean, val given: Boolean, val value: String?)

/**
 * The information the identity request [uri] asks for (of [nexidParams]), whether each would be given: [domain]'s permissions (what the
 * user allowed this service; nothing if [domain] is null, i.e. the service is not registered), and [act]'s identity's value of each.
 * This is what onProvideIdentity sends.
 */
fun identityFieldsAsked(uri: Uri, act: Account, domain: IdentityDomain?): List<IdentityFieldAsk>
{
    val asked = uri.queryMap()
    val perms = mutableMapOf<String, Boolean>()
    domain?.getPerms(perms)
    val info = identityInfoFor(act, domain)
    val noDob = kotlinx.datetime.LocalDate(0, 1, 1).toString()  // (the birthday of one who has not given one)
    return nexidParams.mapNotNull { k ->
        val req = asked[k] ?: return@mapNotNull null
        if ((req != "m") && (req != "r") && (req != "o")) return@mapNotNull null
        val v = info?.getString(k, null)?.takeIf { it.isNotEmpty() && !((k == "dob") && (it == noDob)) }
        IdentityFieldAsk(k, req == "m", (domain != null) && (perms[k] == true), v)
    }
}

/**
 * The information the identity request [uri] asks for that would be given (see [identityFieldsAsked]) but that [act]'s identity does
 * not have: the request cannot be completed until the user fills it in.
 */
fun identityInfoMissing(uri: Uri, act: Account, domain: IdentityDomain?): List<String> =
  identityFieldsAsked(uri, act, domain).filter { it.given && (it.value == null) }.map { it.key }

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
            // An unknown service: say so, in a notification too (if Wally is in the background, nothing else would tell the user)
            displayError(S.UnknownDomainRegisterFirst)
            try { notify(i18n(S.UnknownDomainRegisterFirst), h, true, replace = false, informational = true) }
            catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot notify the user of a login to an unknown service: $e") }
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
                    d.setRequestReqs(uri)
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
    // Its notification's Approve checkmark does what the screen's Yes does: logs in, registers, or signs.  Not if the account must be
    // unlocked first: then the user opens Wally.
    val idOp = uri.getQueryParameter("op")?.lowercase() ?: ""
    val idAccount = sess.pill.account.value ?: sess.candidateAccounts?.firstOrNull()
    // What a signing request asks to sign, exactly as its screen reads it (text, else hex), and that as bytes (null if it is not valid)
    val signQueries = if (idOp == "sign") uri.queryMap() else mapOf()
    val signText = signQueries["sign"]?.urlDecode()
    val signHex = signQueries["signhex"]
    val signMsg = signText?.toByteArray() ?: signHex?.let { runCatching { it.fromHex() }.getOrNull() }
    // Can it be done without asking?  Not if the request needs information about the user that this account's identity does not have:
    // then the user opens Wally (to fill it in)
    // (only registering and information requests send information)
    val asks = if ((idAccount != null) && ((idOp == "reg") || (idOp == "info"))) identityFieldsAsked(uri, idAccount, sess.idData.value) else listOf()
    val infoMissing = asks.any { it.given && (it.value == null) }
    // An information request is approved from its notification only if it gives everything it asks for, all of which the user has
    // already allowed this service (and has): otherwise the user must see what it would, and would not, share
    val infoNotAllowed = (idOp == "info") && (sess.firstContact || asks.any { !it.given })
    val approve: (() -> Boolean)? = if ((idAccount == null) || idAccount.locked || infoMissing || infoNotAllowed || ((idOp == "sign") && (signMsg == null))) null else ({
        if (sess.pill.account.value == null) sess.pill.account.value = idAccount
        if (idOp == "sign")
        {
            // With the address the request names, if this account has it (else the identity's own, as the screen does).  The handler
            // refuses an unsupported signature algorithm and a message that could be another site's login challenge.
            val dest = signQueries["addr"]?.let { a -> runCatching { idAccount.wallet.walletDestination(PayAddress(a)) }.getOrNull() }
            AcceptIdentityPermHandler(idOp, sess, signMsg, dest, nav)  // (it leaves the screen)
        }
        else AcceptIdentityPermHandler(idOp, sess, null, null, nav)
        true
    })
    // Its notification's second line: who asks, and with which account, e.g. "For example.com in account Main"; for signing, then what
    // is to be signed, so that it can be read before it is approved
    // is to be signed, so that it can be read before it is approved; for an information request, what it would share
    // (just the list, e.g. "Full Name, Postal Address"; nothing if it shares nothing)
    val shareDetail = if (idOp != "info") "" else
        asks.filter { it.given }.map { identityFieldName(it.key) }.takeIf { it.isNotEmpty() }?.let { "\n" + it.joinToString(", ") } ?: ""
    val idDetail = (if (idAccount != null) i18n(S.IdentityNotifDetail) % mapOf("domain" to (uri.host ?: ""), "account" to idAccount.name)
                   else i18n(S.IdentityNotifDomain) % mapOf("domain" to (uri.host ?: ""))) +
      ((signText ?: signHex)?.let { "\n" + it } ?: "") + shareDetail
    val opTitle = when (idOp)
    {
        "sign" -> S.MessageSignatureRequest
        "login" -> S.LoginRequest
        "info" -> S.InformationRequest
        else -> null  // (registration: "Identity/Login Request")
    }
    if (useOp) nav.go(ScreenId.IdentityOp, data = sess, notifyApprove = approve, notifyContent = idDetail, notifyTitle = opTitle)
    else
    {
        // A registration that must ask (a new one, or one asking for more than was given): it has a notification too (when Wally is in the
        // background), whose Approve checkmark registers as the screen's Yes does when nothing is changed on it: with what the request
        // asks for, then leaving the screen.  Not if the account must be unlocked first: then the user opens Wally.
        val regApprove: (() -> Boolean)? = if ((idAccount == null) || idAccount.locked || infoMissing) null else ({
            if (sess.pill.account.value == null) sess.pill.account.value = idAccount
            enableNavMenuItem(ScreenId.Identity)
            sess.idData.value?.let { sess.idData.value = it.clone() }
            laterJob {
                val success = onProvideIdentity(sess)
                if (success == true) handleSuccessfulIdentity(sess)
                if (success != null) nav.back()
            }
            true
        })
        nav.go(ScreenId.Identity, data = sess, notifyTitle = S.IdentityNotif, notifyContent = idDetail, notifyApprove = regApprove)
    }
    /*
    if (useOp) wallyApp?.later {
        LogIt.info(sourceLoc() +": send screen change")
        externalDriver.send(GuiDriver(ScreenId.IdentityOp, uri = uri))
    }
    else wallyApp?.later { externalDriver.send(GuiDriver(ScreenId.Identity, uri = uri)) }
     */
    return true
}
