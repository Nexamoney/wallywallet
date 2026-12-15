package info.bitcoinunlimited.www.wally.ui

import androidx.compose.animation.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.eygraber.uri.Uri
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.theme.BaseBkg
import info.bitcoinunlimited.www.wally.ui.theme.SelectedBkg
import info.bitcoinunlimited.www.wally.ui.theme.WallyDivider
import info.bitcoinunlimited.www.wally.ui.theme.WallyHalfDivider
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurpleExtraLight
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurpleLight
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.material3.MaterialTheme
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurple
import info.bitcoinunlimited.www.wally.ui.views.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.nexa.libnexakotlin.*


private val LogIt = GetLog("wally.identity")

fun IdentityDomain(uri: Uri, useIdentity:Long = IdentityDomain.COMMON_IDENTITY): IdentityDomain
{
    val domain = IdentityDomain(uri.host ?: "", useIdentity)
    val permsMap = uri.queryMap().mapValues { if (it.value == "m" || it.value == "r") true else false }
    domain.setPerms(permsMap)
    domain.setReqs(uri.queryMap())
    return domain
}

@Composable
private fun Switch(mode: Char, curval: Boolean, desc: Int, textColor: Color = Color.Unspecified, onAction: (Boolean) -> Unit)
{
    var cv = curval
    val text = if (mode == 'm')
    {
        // Any mandatory item is forced on; user can only reject the registration
        if (cv == false)
        {
            onAction(true)
            cv = true // compose is not working; onAction call changes the mutableState which should cause recompose but it doesn't so force this to be true for now.
        }
        "(" + i18n(S.required) + ") " + i18n(desc)
    }
    else i18n(desc)
    // Don't show info that the domain doesn't care about.  Disable mandatory switches because they can't be changed
    if (mode != 'x') WallySwitch(cv, text, enabled = (mode != 'm'), Modifier, textColor, onAction)
}

/**
 * The "Requested Information" card: a switch for each piece of information the request (whose requirements [to] has) asks for, on if the
 * user allows [to]'s service it (a required one is always on); nothing if it asks for none.  Each change is made to [to], then [onChange].
 */
@Composable
fun RequestedInfoCard(to: IdentityDomain, modifier: Modifier = Modifier, onChange: () -> Unit = {})
{
    var hdlP by remember(to) { mutableStateOf(to.hdlP) }
    var emailP by remember(to) { mutableStateOf(to.emailP) }
    var smP by remember(to) { mutableStateOf(to.smP) }
    var avaP by remember(to) { mutableStateOf(to.avaP) }
    var realnameP by remember(to) { mutableStateOf(to.realnameP) }
    var dobP by remember(to) { mutableStateOf(to.dobP) }
    var phoneP by remember(to) { mutableStateOf(to.phoneP) }
    var postalP by remember(to) { mutableStateOf(to.postalP) }
    var billingP by remember(to) { mutableStateOf(to.billingP) }
    var attestP by remember(to) { mutableStateOf(to.attestP) }
    val asks = listOf(to.hdlR, to.emailR, to.smR, to.avaR, to.realnameR, to.dobR, to.phoneR, to.postalR, to.billingR, to.attestR).any { it != 'x' }
    // (half the usual room around it and at its sides; a little more under its title)
    if (asks) EdgeTitledCard(i18n(S.RequestedInformation), modifier.testTag("IdRequestedInfo"),
      PaddingValues(start = 8.dp, end = 8.dp, top = 18.dp, bottom = 12.dp), outerPadding = 3.dp) {
        Switch(to.hdlR, hdlP, S.provideAlias, wallyPurple) { hdlP = it; to.hdlP = it; onChange() }
        Switch(to.emailR, emailP, S.provideEmail, wallyPurple) { emailP = it; to.emailP = it; onChange() }
        Switch(to.smR, smP, S.provideSocialMedia, wallyPurple) { smP = it; to.smP = it; onChange() }
        Switch(to.avaR, avaP, S.provideAvatar, wallyPurple) { avaP = it; to.avaP = it; onChange() }
        Switch(to.realnameR, realnameP, S.provideRealName, wallyPurple) { realnameP = it; to.realnameP = it; onChange() }
        Switch(to.dobR, dobP, S.provideBirthday, wallyPurple) { dobP = it; to.dobP = it; onChange() }
        Switch(to.phoneR, phoneP, S.providePhone, wallyPurple) { phoneP = it; to.phoneP = it; onChange() }
        Switch(to.postalR, postalP, S.providePostalAddress, wallyPurple) { postalP = it; to.postalP = it; onChange() }
        Switch(to.billingR, billingP, S.provideBillingAddress, wallyPurple) { billingP = it; to.billingP = it; onChange() }
        Switch(to.attestR, attestP, S.provideAttestations, wallyPurple) { attestP = it; to.attestP = it; onChange() }
    }
}

/** The "Use a unique cryptographic identity" switch; when it is on, with the button to edit that identity's information ([onEdit]) at its
 *  right, as the common identity has */
@Composable
private fun UniqueIdentitySwitch(on: Boolean, onEdit: (() -> Unit)?, onChange: (Boolean) -> Unit)
{
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { WallySwitch(on, S.useUniqueIdentity, onCheckedChange = onChange) }
        if (on && (onEdit != null))
            IconButton(onClick = onEdit, modifier = Modifier.testTag("EditUniqueIdentity")) {
                Icon(Icons.Filled.EditNote, contentDescription = "Edit pen", modifier = Modifier.size(32.dp))
            }
    }
}

@Composable
fun IdentityDomainView(from: IdentityDomain?, to: IdentityDomain, newDomain: Boolean, modifier: Modifier = Modifier,
  onChange: () -> Unit = {}, onEditUnique: (() -> Unit)? = null, request: (@Composable ColumnScope.() -> Unit)? = null)
{
    var uniqP by remember { mutableStateOf(to.useIdentity == IdentityDomain.IDENTITY_BY_HASH) }

    var hdlP by remember { mutableStateOf(to.hdlP) }
    var emailP by remember { mutableStateOf(to.emailP) }
    var smP by remember { mutableStateOf(to.smP) }
    var avaP by remember { mutableStateOf(to.avaP) }
    var realnameP by remember { mutableStateOf(to.realnameP) }
    var dobP by remember { mutableStateOf(to.dobP) }
    var phoneP by remember { mutableStateOf(to.phoneP) }
    var postalP by remember { mutableStateOf(to.postalP) }
    var billingP by remember { mutableStateOf(to.billingP) }
    var attestP by remember { mutableStateOf(to.attestP) }

    // A registration request: [request] is what it says about the accounts, shown above the information it asks for, which is in its own card
    if (request != null)
    {
        Column(modifier = modifier) {
            PermHeading(if (newDomain) S.newDomainRequestingIdentity else S.domainRequestingAdditionalIdentityInfo)
            Spacer(Modifier.height(4.dp))
            CenteredFittedWithinSpaceText(to.domain, 1.5, FontWeight.Bold, Color.Black)
            Spacer(Modifier.height(8.dp))
            request()
            Spacer(Modifier.height(6.dp))
            UniqueIdentitySwitch(uniqP, onEditUnique) { uniqP = it; to.useIdentity = if (it) IdentityDomain.IDENTITY_BY_HASH else IdentityDomain.COMMON_IDENTITY; onChange() }
            RequestedInfoCard(to, Modifier.padding(top = 3.dp), onChange)
        }
        return
    }

    Column(modifier = modifier) {
        if (newDomain) CenteredSectionText(S.newDomainRequestingIdentity)
        else if (from == null) CenteredSectionText(S.IdentityAssociatedWith)
        else CenteredSectionText(S.domainRequestingAdditionalIdentityInfo)
        CenteredText(to.domain)
        Spacer(Modifier.height(10.dp))

        UniqueIdentitySwitch(uniqP, onEditUnique) { uniqP = it; to.useIdentity = if (it) IdentityDomain.IDENTITY_BY_HASH else IdentityDomain.COMMON_IDENTITY; onChange() }
        WallyHalfDivider()


        Switch(to.hdlR, hdlP, S.provideAlias) { hdlP = it ; to.hdlP = it }
        Switch(to.emailR, emailP, S.provideEmail) { emailP = it; to.emailP = it }
        Switch(to.smR, smP, S.provideSocialMedia) { smP = it; to.smP = it }
        Switch(to.avaR, avaP, S.provideAvatar) { avaP = it; to.avaP = it }
        WallyHalfDivider()
        Switch(to.realnameR, realnameP, S.provideRealName) { realnameP = it; to.realnameP = it }
        Switch(to.dobR, dobP, S.provideBirthday) { dobP = it; to.dobP = it }
        Switch(to.phoneR, phoneP, S.providePhone) { phoneP = it; to.phoneP = it }
        Switch(to.postalR, postalP, S.providePostalAddress) { postalP = it; to.postalP = it }
        Switch(to.billingR, billingP, S.provideBillingAddress) { billingP = it; to.billingP = it }
        WallyHalfDivider()
        Switch(to.attestR, attestP, S.provideAttestations) { attestP = it; to.attestP = it }
    }
}


// The identity screen can either be navigated to (in which case sess is null) or be part of an identity request.
@Composable
fun IdentityScreen(sess: IdentitySession, nav: ScreenNav)
{
    var origDomain by remember { mutableStateOf<IdentityDomain?>(null) }
    val account = sess.pill.account.collectAsState().value
    val identities = remember { mutableStateListOf(*(account?.wallet?.allIdentityDomains()?.toTypedArray() ?: arrayOf())) }

    val u = sess.uri
    val host = u?.host

    LaunchedEffect(account) {  // Tie identities to the account
        identities.removeAll({true})
        if (account != null)
        {
            identities.addAll(account.wallet.allIdentityDomains())

            if (host != null)
            {
                origDomain = account.wallet.lookupIdentityDomain(host)
                origDomain?.let { sess?.idData?.value = it }

                val commonIdDest = account.wallet.destinationFor(Bip44Wallet.COMMON_IDENTITY_SEED)
                val commonIdAddress = commonIdDest.address ?: throw PrimaryWalletInvalidException()
                val identityInfo: IdentityInfo = account.wallet.lookupIdentityInfo(commonIdAddress) ?: run {
                    val ii = IdentityInfo()
                    ii.identity = commonIdAddress
                    account.wallet.upsertIdentityInfo(ii)
                    ii
                }
            }
        }
    }


    val wallet = account?.wallet
    LogIt.info("identity domain count:" + identities.size.toString() + " " + wallet?.allIdentityDomains()?.map { it.domain }.toString())

    val d = sess.idData.collectAsState().value
    // A request whose information (what it asks for, and the user would give) is not all in this account's identity yet: then the user
    // must provide it before accepting.  Recounted whenever a sharing switch changes ([permChanges]).
    var permChanges by remember { mutableStateOf(0) }
    val infoMissing = if ((u != null) && (account != null) && (d != null) && (sess.op != "login")) { permChanges; identityInfoMissing(u, account, d).isNotEmpty() } else false

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            UnlockTile(sess.unlock)
            Spacer(Modifier.height(16.dp))
            sess.pill.draw(false)
            Spacer(Modifier.height(16.dp))
            if ((sess.uri==null)&&(wallet != null))  // show my info
            {
                val dest = wallet.destinationFor(Bip44Wallet.COMMON_IDENTITY_SEED)
                val destStr = dest.address.toString()
                val mydata = dest.address?.let { wallet.lookupIdentityInfo(it) }
                Column(Modifier.clickable {
                    setTextClipboard(destStr)
                    displayNotice(i18n(S.copiedToClipboard))
                }) {
                    Row {
                        Text(text = i18n(S.commonIdentityForAccount) % mapOf("act" to account.name),
                          modifier = Modifier.padding(0.dp).weight(1f),
                          style = WallySectionTextStyle(),
                          textAlign = TextAlign.Center
                        )
                    }
                    // Show a share identity link on the front screen
                    SelectionContainer(Modifier.fillMaxWidth(0.98f)) {
                        CenteredFittedText(destStr)
                    }
                    Spacer(Modifier.height(8.dp))
                }
                Row {
                     IconButton(
                       onClick = { nav.go(ScreenId.IdentityEdit) }
                     ) {
                         Icon(Icons.Filled.EditNote, contentDescription = "Edit pen", modifier = Modifier.size(32.dp))
                     }
                     if (mydata != null)
                     {
                         // QR code
                         /*
                    var uri = "nexid://p2p?op=share&addr=" + destStr
                    if (hdl != null && hdl != "") uri = uri + "&hdl=" + URLEncoder.encode(hdl, "utf-8")
                    if (email != null && email != "") uri = uri + "&em=" + email.encodeToByteArray().toHex()
                    if (socialmedia != null && socialmedia != "") uri = uri + "&sm=" + URLEncoder.encode(socialmedia, "utf-8")
                    LogIt.info("encoded URI: " + uri)

                    val sz = min(ui.QrCode.getWidth().toLong(), ui.QrCode.getHeight().toLong())
                    val qr = textToQREncode(uri, sz.toInt())
                     */

                         Column(Modifier.padding(8.dp)) {
                             Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                 Text(mydata.hdl)
                                 Text(mydata.realname)
                             }
                             if (mydata.email.isNotBlank()) Text(mydata.email)
                             if (mydata.sm.isNotBlank()) Text(mydata.sm)
                         }

                     }
                 }
            }

            if (sess.uri == null)  // If this is not an action permission request, then show the current registrations by this account
            {
                CenteredSectionText(S.IdentityRegistrations)
                if (identities.size == 0)
                {
                    Text(i18n(S.NoIdentitiesRegistered), Modifier.background(wallyPurpleLight).fillMaxWidth())
                }
                else
                {
                    // Identity registration list
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        identities.forEach { entry ->
                            key(entry.domain) {
                                Box(Modifier.padding(5.dp, 3.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                  .background(if (d == entry) wallyPurpleLight else wallyPurpleExtraLight)
                                  .padding(8.dp, 8.dp).clickable {
                                      // User wants to examine and modify a particular domain
                                      sess.idData.value = sess.pill.account.value?.wallet?.lookupIdentityDomain(entry.domain)

                                      /*
                                    val d1 = sess.idData.value?.clone()
                                    if (d1 != null)
                                    {
                                        account?.wallet?.upsertIdentityDomain(d1)
                                        account?.wallet?.save(true)
                                    }
                                    if (domain != entry) domain = entry
                                    else domain = null
                                       */
                                }) {
                                    Text(entry.domain)
                                }
                            }
                        }
                    }
                }
            }

            if (sess.uri == null) WallyDivider()
            if (d != null)
            {
                if ((sess.uri != null)&&(account!=null))  // A registration request: what it says about the accounts goes above what it asks for
                {
                    IdentityDomainView(origDomain, d, sess.newDomain, modifier = Modifier.padding(12.dp, 8.dp), onChange = { permChanges++ },
                      onEditUnique = {
                          sess.idData.value = d.clone()  // (keeping what the user chose, for when they return)
                          nav.go(ScreenId.IdentityEdit, data = IdentityEditTarget(d.domain, sess.uri))
                      }) {
                        val aa = sess.associatedAccounts
                        if (aa != null && aa.isNotEmpty())
                        {
                            CenteredFittedText(i18n(S.ServiceAssociatedWith), modifier = Modifier.fillMaxWidth())
                            Text(aa.joinToString(", ") { it.name }, Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium,
                              fontWeight = FontWeight.SemiBold, color = Color.Black, textAlign = TextAlign.Center)
                            Spacer(Modifier.height(6.dp))
                        }
                        Text(i18n(if (origDomain != null) S.existingRegistration else S.nonexistentRegistration) % mapOf("act" to account.name),
                          Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium, color = Color.Black, textAlign = TextAlign.Center)
                    }
                }
                else IdentityDomainView(origDomain, d, sess.newDomain, modifier = Modifier.padding(8.dp, 8.dp), onEditUnique = {
                    // (save the switch, so the identity being edited is the one used)
                    wallet?.upsertIdentityDomain(d.clone())
                    wallet?.save(true)
                    nav.go(ScreenId.IdentityEdit, data = IdentityEditTarget(d.domain))
                })
            }
        }
        if (d != null)
        {
            if (infoMissing)
                Text(i18n(S.IdInfoNeeded), Modifier.fillMaxWidth().padding(12.dp, 4.dp).testTag("IdInfoNeeded"), style = MaterialTheme.typography.bodyMedium,
                  color = wallyPurple, textAlign = TextAlign.Center)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Bottom) {
                if (u == null)  // This is not a request to login; its just the user doing edits
                {
                    Button(
                      onClick = {
                          // Turn the menu on since user has accepted an operation of this type
                          enableNavMenuItem(ScreenId.Identity)

                          val saveDomain = d.clone()
                          wallet?.upsertIdentityDomain(saveDomain)
                          wallet?.save(true)
                          sess.idData.value = null
                      }
                    ) {
                        Text(i18n(S.Back))
                    }
                    OutlinedButton(
                      onClick = {
                          if (wallet != null)
                          {
                              LogIt.info("Wallet ${wallet.name} removing domain ${d.domain}")
                              LogIt.info(wallet.allIdentityDomains().joinToString(", ") { it.domain })
                              wallet.removeIdentityDomain(d.domain)
                              laterJob { wallet.save(true) }
                              identities.removeAll { it.domain == d.domain }
                              LogIt.info(wallet.allIdentityDomains().joinToString(", ") { it.domain })
                              displayNotice(S.removed)
                              sess.idData.value = null
                          }
                      },
                      modifier = Modifier.testTag("RemoveIdentityButton")
                    ) {
                        Text(i18n(S.remove))
                    }
                }
                else  // this is a login or registration request
                {
                    // Bottom button row; if information is missing, accepting goes to providing it first (then back here)
                    ButtonRowAcceptDeny({
                        // Turn the menu on since user has accepted an operation of this type
                        enableNavMenuItem(ScreenId.Identity)
                        if (infoMissing)
                        {
                            sess.idData.value = d.clone()  // (keeping what the user chose to share, for when they return)
                            nav.go(ScreenId.IdentityEdit, data = identityEditTarget(sess))
                            return@ButtonRowAcceptDeny
                        }
                        val act = sess?.pill?.account?.value ?: run {
                            displayNotice(S.NoAccounts)
                            nav.back()
                            return@ButtonRowAcceptDeny
                        }
                        if (act.locked)
                        {
                            sess.unlock.triggerUnlockDialog(true) {}
                            return@ButtonRowAcceptDeny
                        }
                        val saveDomain = d.clone()
                        sess.idData.value = saveDomain
                        displaySuccess(S.Processing)
                        laterJob {
                            val success = if (sess.uri != null) onProvideIdentity(sess) else true
                            if (success == true)
                            {
                                handleSuccessfulIdentity(sess)
                            }
                            if (success != null) nav.back()
                        }
                    }, {
                        sess.sendErrorReply("user_rejected")  // tell the server the user declined, as op=sign already does
                        displayNotice(S.TpRegDenied)
                        nav.back()
                    },
                      Modifier.fillMaxWidth().background(Color.White), acceptText = if (infoMissing) S.IdProvideInfo else S.accept)
                }
            }
        }
        else  // Otherwise just show the registrations buttons
        {
            if (devMode)
            {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Bottom) {
                    Button(
                      onClick = {
                          if (wallet!=null)
                          {
                              wallet.allIdentityDomains().forEach {
                                  wallet.removeIdentityDomain(it.domain)
                              }
                              identities.removeAll({ true })
                              identities.addAll(account.wallet.allIdentityDomains())
                              laterJob { wallet.save(true) }
                          }
                      }
                    ) {
                        Text(i18n(S.removeAll))
                    }
                }
            }
        }
    }
}

/** Standard Wally data entry field. */
@Composable
fun ThinDataEntry(value: String, modifier: Modifier = Modifier, textStyle: TextStyle? = null, keyboardOptions: KeyboardOptions?=null, bkgCol: Color? = null, onValueChange: ((String) -> Unit)? = null)
{
    val ts = textStyle ?: MaterialTheme.typography.bodyMedium.copy(fontSize = 18.sp)
    val scope = rememberCoroutineScope()
    val bkgColor = remember { Animatable(BaseBkg) }
    val ia = remember { MutableInteractionSource() }
    // Track whenever we are inside a data entry field, because the soft keyboard will appear & we want to modify the screen based on soft
    // keyboard state
    LaunchedEffect(ia) {
        var entries=0
        try
        {
            ia.interactions.collect {
                //LogIt.info("WallyDataEntry interaction: $it")
                when (it)
                {
                    // Hover for mouse platforms, Focus for touch platforms
                    is HoverInteraction.Enter, is FocusInteraction.Focus ->
                    {
                        scope.launch(exceptionHandler) {
                            bkgColor.animateTo(bkgCol ?: SelectedBkg, animationSpec = tween(500))
                        }
                        if (entries==0) UxInTextEntry(true)
                        entries++
                    }

                    is HoverInteraction.Exit, is FocusInteraction.Unfocus ->
                    {
                        scope.launch(exceptionHandler) {
                            bkgColor.animateTo(bkgCol ?: BaseBkg, animationSpec = tween(500))
                        }
                        entries--
                        if (entries==0) UxInTextEntry(false)
                    }
                }
            }
        }
        catch(e: CancellationException)
        {
            // LogIt.info("WallyDataEntry cancelled $entries")
            if (entries>0) UxInTextEntry(false)
        }
    }

    BasicTextField(
      value,
      onValueChange ?: { },
      textStyle = ts,
      interactionSource = ia,
      modifier = modifier,
      keyboardOptions = keyboardOptions ?: KeyboardOptions(imeAction = ImeAction.Done),
      decorationBox = { tf ->
          Box(Modifier.hoverable(ia, true)
            .background(bkgCol ?: bkgColor.value)
            /*
            .drawBehind {
                val strokeWidthPx = 1.dp.toPx()
                val verticalOffset = size.height - 2.sp.toPx()
                drawLine(
                  color = Color.Black,
                  strokeWidth = strokeWidthPx,
                  start = Offset(0f, verticalOffset),
                  end = Offset(size.width, verticalOffset))
            } */
            )
          {
              tf()
          }
      }
    )
}

/** A box with [title] on its top edge at the left, and [note] (if any) at the right; [highlight]ed: in purple */
@Composable
fun TitledBox(
  title: Int,
  modifier: Modifier = Modifier,
  note: String? = null,
  highlight: Boolean = false,
  content: @Composable BoxScope.() -> Unit
) {
    val edge = if (highlight) wallyPurple else Color.Gray
    val fill = if (highlight) wallyPurpleExtraLight else Color.White
    // (room above the box for its lifted labels)
    Box(modifier = modifier.padding(top = 12.dp)) {
        Box(modifier = Modifier.fillMaxWidth().border(if (highlight) 2.dp else 1.5.dp, edge).background(fill).padding(16.dp, 12.dp, 0.dp, 10.dp)) {
            content()
        }
        @Composable fun EdgeLabel(text: String, align: Alignment, x: Int) = Box(
          modifier = Modifier
            .align(align)
            .offset(x = x.dp, y = (-14).dp) // float above the border
            .background(Color.White) // mask the border behind the text
            .padding(horizontal = 2.dp)
            .zIndex(1f)
        ) {
            Text(text = text, fontSize = 13.sp, color = edge, fontWeight = if (highlight) FontWeight.Bold else null)
        }
        EdgeLabel(i18n(title), Alignment.TopStart, 12)
        note?.let { EdgeLabel(it, Alignment.TopEnd, -12) }
    }
}

@Composable
/** Edit the identity information given to services: the common identity's, or (if [domain]) the service [domain]'s unique identity's.
 *  [request]: the identity request this is for, if any: what it asks for is highlighted */
fun IdentityEditScreen(account: Account, nav: ScreenNav, request: Uri? = null, domain: String? = null)
{
    // What the identity request (if this was opened for one) asks for: m(andatory), r(ecommended), o(ptional)
    val asked = remember(request) { request?.queryMap() ?: mapOf() }
    /** Whether the request asks for [k], and how much it wants it: "Required", "Optional", or nothing */
    fun askedFor(k: String) = asked[k]?.takeIf { it == "m" || it == "r" || it == "o" }
    fun note(k: String) = when (askedFor(k)) { "m" -> i18n(S.IdRequired); null -> null; else -> i18n(S.IdOptional) }

    val identityInfo: IdentityInfo = remember(account, domain) {
        val idAddress = identityInfoAddress(account, domain) ?: throw PrimaryWalletInvalidException()
        account.wallet.lookupIdentityInfo(idAddress) ?: run {
            val ii = IdentityInfo(domain ?: IdentityInfo.COMMON_IDENTITY_SEED)
            ii.identity = idAddress
            // A service's unique identity starts with the common identity's information, for the user to change (it is kept when they leave)
            if (domain != null) identityInfoAddress(account, null as String?)?.let { account.wallet.lookupIdentityInfo(it) }?.let { c ->
                ii.hdl = c.hdl; ii.email = c.email; ii.realname = c.realname; ii.postal = c.postal; ii.billing = c.billing; ii.sm = c.sm
                ii.phone = c.phone; ii.dob = c.dob; ii.ava = c.ava; ii.attest = c.attest
            }
            else account.wallet.upsertIdentityInfo(ii)
            ii
        }
    }

    var hdl by remember { mutableStateOf(identityInfo.hdl) }
    var email by remember { mutableStateOf(identityInfo.email) }
    var fullname by remember { mutableStateOf(identityInfo.realname) }
    var postal by remember { mutableStateOf(identityInfo.postal) }
    var billing by remember { mutableStateOf(identityInfo.billing) }
    var sm by remember { mutableStateOf(identityInfo.sm) }

    nav.onDepart {
        account.wallet.upsertIdentityInfo(identityInfo)
    }

    val boxMod = Modifier.padding(0.dp, 3.dp)
    val entryMod = Modifier.fillMaxWidth()
    // The field the cursor is in (its key, e.g. "email"), for Clear; it stays the last one the cursor was in, since pressing Clear
    // can take the cursor out of it
    var focused by remember { mutableStateOf<String?>(null) }
    fun entryMod(k: String) = entryMod.onFocusChanged { if (it.isFocused) focused = k }
    Column(modifier = Modifier.padding(10.dp, 4.dp)) {
        // Whose information: "Common Identity Info", or "example.com Identity Info"
        CenteredSectionText(if (domain == null) i18n(S.CommonIdentityInfo) else i18n(S.DomainIdentityInfo) % mapOf("domain" to domain))
        Spacer(Modifier.height(8.dp))

        TitledBox(S.UsernameOrAliasText, boxMod, note("hdl"), askedFor("hdl") != null) {
            ThinDataEntry(hdl, entryMod("hdl").testTag("IdEntry_hdl"), bkgCol = if (askedFor("hdl") != null) wallyPurpleExtraLight else Color.White) { identityInfo.hdl = it; hdl = it }
        }
        TitledBox(S.EmailText, boxMod, note("email"), askedFor("email") != null) {
            ThinDataEntry(email, entryMod("email").testTag("IdEntry_email"), bkgCol = if (askedFor("email") != null) wallyPurpleExtraLight else Color.White) { identityInfo.email = it; email = it }
        }

        TitledBox(S.NameText, boxMod, note("realname"), askedFor("realname") != null) {
            ThinDataEntry(fullname, entryMod("realname").testTag("IdEntry_realname"), bkgCol = if (askedFor("realname") != null) wallyPurpleExtraLight else Color.White) { identityInfo.realname = it; fullname = it }
        }

        TitledBox(S.PostalAddressText, boxMod, note("postal"), askedFor("postal") != null) {
            ThinDataEntry(postal, entryMod("postal").testTag("IdEntry_postal"), bkgCol = if (askedFor("postal") != null) wallyPurpleExtraLight else Color.White) { identityInfo.postal = it; postal = it }
        }

        TitledBox(S.BillingAddressText, boxMod, note("billing"), askedFor("billing") != null) {
            ThinDataEntry(billing, entryMod("billing").testTag("IdEntry_billing"), bkgCol = if (askedFor("billing") != null) wallyPurpleExtraLight else Color.White) { identityInfo.billing = it; billing = it }
        }

        TitledBox(S.SocialMediaText, boxMod, note("sm"), askedFor("sm") != null) {
            ThinDataEntry(sm, entryMod("sm").testTag("IdEntry_sm"), bkgCol = if (askedFor("sm") != null) wallyPurpleExtraLight else Color.White) { identityInfo.sm = it; sm = it }
        }

        Spacer(Modifier.height(1.dp).weight(1.0f))
        CenteredText(i18n(S.IdentityInfoNote), Modifier.padding(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Button(
              onClick = {
                  LogIt.info("Identity edit finished")
                  nav.back() }
            ) {
                Text(i18n(S.done))
            }
            // Clears the field the cursor is in
            OutlinedButton(onClick = {
                when (focused)
                {
                    "hdl" -> { identityInfo.hdl = ""; hdl = "" }
                    "email" -> { identityInfo.email = ""; email = "" }
                    "realname" -> { identityInfo.realname = ""; fullname = "" }
                    "postal" -> { identityInfo.postal = ""; postal = "" }
                    "billing" -> { identityInfo.billing = ""; billing = "" }
                    "sm" -> { identityInfo.sm = ""; sm = "" }
                }
            }, enabled = focused != null, modifier = Modifier.testTag("IdClearField")) {
                Text(i18n(S.clear))
            }
        }
    }
}