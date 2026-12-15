package info.bitcoinunlimited.www.wally.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.sp
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurple
import info.bitcoinunlimited.www.wally.ui.theme.wallyPurpleExtraLight
import androidx.compose.material.icons.automirrored.filled.ArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.theme.colorWarning
import info.bitcoinunlimited.www.wally.ui.views.*
import org.nexa.libnexakotlin.*
import org.nexa.assets.AssetInfo

fun groupedCurrencyDecimal(a: String): BigDecimal
{
    val s = a.replace(NumberGroupingSeparator, "")
    return CurrencyDecimal(s)
}

/** How a domain policy choice is shown: "accept", "ask" or "deny" */
fun tdppPolicyText(a: TdppAction): String = when (a)
{
    TdppAction.ACCEPT -> i18n(S.accept)
    TdppAction.ASK -> i18n(S.ask)
    TdppAction.DENY -> i18n(S.deny)
}

/** "[label]: [value]", the value in bold */
@Composable
fun LabeledLine(label: String, value: String, modifier: Modifier = Modifier)
{
    Text(buildAnnotatedString {
        append("$label: ")
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(value) }
    }, modifier = modifier.padding(vertical = 2.dp))
}

/** "[label]: [value]" at the size of a section heading (like "Service Configuration"), the value in bold.  The text shrinks so that it fits
 * in [maxLines], and only past the smallest size is it cut short */
@Composable
fun LabeledHeading(label: String, value: String, maxLines: Int, modifier: Modifier = Modifier)
{
    val st = WallySectionTextStyle().copy(fontWeight = FontWeight.Normal, textAlign = TextAlign.Start)
    BasicText(buildAnnotatedString {
        append("$label: ")
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(value) }
    }, modifier = modifier.fillMaxWidth().padding(vertical = 2.dp), style = st, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
      autoSize = TextAutoSize.StepBased(st.fontSize/3, st.fontSize))
}

/** [d]'s true activity in the last day, week and month (see [tdppActivity]; resets of its limits do not matter here), tallied in the
 * background: null until it is */
@Composable
fun rememberTdppActivity(d: TdppDomain): TdppPeriods?
{
    val periods by produceState<TdppPeriods?>(null, d) {
        value = withContext(Dispatchers.Default) { try { tdppActivity(d, honorResets = false) } catch (e: Exception) { null } }
    }
    return periods
}

/** The "Activity" tile: what [d] did with this wallet in the last day, week and month */
@Composable
fun TdppActivityCard(d: TdppDomain, cs: ChainSelector)
{
    val periods = rememberTdppActivity(d)
    EdgeTitledCard(i18n(S.TpActivity), Modifier.testTag("TpActivity")) {
        if (periods == null) Text("…")
        else for ((label, a) in listOf(S.TpActivityDay to periods.day, S.TpActivityWeek to periods.week, S.TpActivityMonth to periods.month))
            LabeledLine(i18n(label), if (a.count == 0) i18n(S.TpNoActivity) else a.summaryLine(cs), Modifier.testTag("TpActivity$label"))
    }
}

/**
 * A service's settings.  [existing]: one this wallet already has ("Configure Service"): its activity is shown first, then its settings
 * under "Service Configuration".  A new one (being accepted) shows only its settings, under the screen's own title.
 */
@Composable
fun TricklePayDomainView(toSession: TdppDomain, modifier: Modifier = Modifier, act: Account, existing: Boolean = false,
  /** Store each change as it is made (the user is editing a service).  False for a registration's proposal: only its Accept stores it */
  persist: Boolean = true,
  /** The limits a registration (again) raises, each with its value before (TricklePaySession.registrationRaised): each says what it was */
  raised: Map<String, Long> = mapOf())
{
    fun save() { if (persist) wallyApp!!.tpDomains.insert(toSession) }
    /** "(was 100 NEX)" for the limit [param] (e.g. "maxper"), if the registration raised it from a value that was set (not blank or 0) */
    fun was(param: String): String? = raised[param]?.takeIf { it > 0 }?.let {
        i18n(S.TpWas) % mapOf("amt" to act.cryptoFormat.format(act.fromFinestUnit(it)) + " " + act.currencyCode)
    }

    val badFieldBkg = colorWarning

    fun fmtMax(i:Long): String
    {
        // The cursor gets put in the wrong spot if a character (a comma) is injected, so for now don't allow any number grouping characters
        return if (i == -1L) "" else act.cryptoInputFormat.format(act.fromFinestUnit(i))
    }

    fun changeHandler(change: String, curAmt: Long):Triple<String,Long,Color?>
    {
        try
        {
            if (change == "")
            {
                return Triple("", -1, null)
            }
            else
            {
                // By parsing it and then reformatting it, grouping characters (i.e. the commas in numbers) are automatically placed in the right spots
                // But stuff like decimal points that haven't been used yet are removed so this needs work
                // maxper = fmtMax(to.maxper)
                val tmp = act.toFinestUnit(groupedCurrencyDecimal(change))
                if (tmp < 0)
                    return Triple(change, -1, badFieldBkg)
                return Triple(change, tmp, null)
            }
        }
        catch(e: NumberFormatException)
        {
            // If its not good, show it anyway, user might be working on it
            return Triple(change, -1, badFieldBkg)
        }
        catch(e:Exception)  // java.lang.StringIndexOutOfBoundsException
        {
            return Triple(change, -1, badFieldBkg)
        }
    }

    var assetInfo by remember { mutableStateOf(toSession.assetInfo)}
    var ownAssetInfo by remember { mutableStateOf(toSession.ownAssetInfo)}
    val maxper = remember { mutableStateOf(fmtMax(toSession.maxper)) }
    val maxday = remember { mutableStateOf(fmtMax(toSession.maxday)) }
    val maxweek = remember { mutableStateOf(fmtMax(toSession.maxweek)) }
    val maxmonth = remember { mutableStateOf(fmtMax(toSession.maxmonth)) }
    var automaticEnabled by remember { mutableStateOf(toSession.automaticEnabled) }
    var notifyAutoAccept by remember { mutableStateOf(toSession.notifyAutoAccept) }

    Column(modifier = modifier.verticalScroll(rememberScrollState()).testTag("TricklePayDomainViewTag")) {
        LabeledHeading(i18n(S.Domain), toSession.domain, 1, Modifier.testTag("TricklePayDomainViewDomainName"))
        if (toSession.topic.isNotEmpty()) LabeledHeading(i18n(S.Purpose), toSession.topic, 2)
        if (existing)
        {
            TdppActivityCard(toSession, act.wallet.chainSelector)
            Text(i18n(S.ServiceConfiguration), Modifier.fillMaxWidth(), style = WallySectionTextStyle().copy(fontWeight = FontWeight.Normal,
              color = wallyPurple, textAlign = TextAlign.Center))
        }
        // Tell the user whenever a request is accepted without asking them
        Card(
          modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("TpNotifyAutoAccept"),
          shape = MaterialTheme.shapes.medium,
          colors = CardDefaults.cardColors(containerColor = Color.White),
          elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
        ) {
            Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                WallySwitchRow(notifyAutoAccept, S.TpNotifyAutoAccept) {
                    toSession.notifyAutoAccept = it
                    notifyAutoAccept = it
                    save()
                }
            }
        }
        AutopayCard(
          autoPayEnabled = automaticEnabled,
          wasPerRequest = was("maxper"), wasPerDay = was("maxday"), wasPerWeek = was("maxweek"), wasPerMonth = was("maxmonth"),
          showLimits = automaticEnabled || raised.isNotEmpty(),
          maxPerRequest = maxper.value,
          maxPerDay = maxday.value,
          maxPerWeek = maxweek.value,
          maxPerMonth = maxmonth.value,
          onAutoPayToggled = {
              toSession.automaticEnabled = !toSession.automaticEnabled
              automaticEnabled = toSession.automaticEnabled
              save()
          },
          onMaxPerRequestChanged = {
              val tmp = changeHandler(it, toSession.maxper)
              maxper.value = tmp.first; toSession.maxper = tmp.second
              save()
          },
          onMaxPerDayChanged = {
              val tmp = changeHandler(it, toSession.maxday)
              maxday.value = tmp.first; toSession.maxday = tmp.second
              save()
          },
          onMaxPerWeekChanged = {
              val tmp = changeHandler(it, toSession.maxweek)
              maxweek.value = tmp.first; toSession.maxweek = tmp.second
              save()
          },
          onMaxPerMonthChanged = {
              val tmp = changeHandler(it, toSession.maxmonth)
              maxmonth.value = tmp.first; toSession.maxmonth = tmp.second
              save()
          }
        )

        // Assets: what this domain may learn of the wallet's assets (its own, those it has proven it controls, and the rest), and the
        // assets it has published as its own
        EdgeTitledCard(i18n(S.assets), Modifier.testTag("TpAssetsSection"),
          contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 14.dp, bottom = 12.dp)) {
            WallyOptions(
              headline = i18n(S.TpOwnAssetInfo),
              options = listOf(TdppAction.ACCEPT, TdppAction.ASK, TdppAction.DENY),
              selectedOption = ownAssetInfo,
              onOptionChanged = {
                  toSession.ownAssetInfo = it
                  ownAssetInfo = it
                  save()
              },
              optionToText = { tdppPolicyText(it) },
              horizontal = true,
            )
            Spacer(Modifier.height(8.dp))
            WallyOptions(
              headline = i18n(S.TpOtherAssetInfo),
              options = listOf(TdppAction.ACCEPT, TdppAction.ASK, TdppAction.DENY),
              selectedOption = assetInfo,
              onOptionChanged = {
                  toSession.assetInfo = it
                  assetInfo = it
                  save()
              },
              optionToText = { tdppPolicyText(it) },
              horizontal = true,
            )
            Spacer(Modifier.height(8.dp))
            DomainPublishedAssets(toSession, Modifier.padding(horizontal = 12.dp))
        }
    }
}

/**
 * The assets that [domain] has proven it controls (spec dpp.md, Asset Control Proof): its own assets, whose information Wally may share with
 * it (see [TdppDomain.ownAssetInfo]).  A proof usually names a group and all its subgroups (e.g. an NFT collection): each NFT is a subgroup,
 * with its own picture, so for such a group the assets in this wallet's accounts that it covers are listed.  A proven group that covers
 * none of them is listed itself.
 */
@Composable
fun DomainPublishedAssets(domain: TdppDomain, modifier: Modifier = Modifier)
{
    val groups = domain.controlledGroups
    val accounts = remember { wallyApp?.accountLock?.lock { wallyApp?.accounts?.values?.toList() } ?: listOf() }
    // Every asset this wallet holds (in any account), updated as the accounts' assets load
    val held: Map<GroupId, AssetInfo> = accounts.map { it.assetsObservable.collectAsState().value }
      .fold(mutableMapOf()) { m, assets -> assets.forEach { (gid, apa) -> m.getOrPut(gid) { apa.assetInfo } }; m }
    val assets = remember(groups, held) {
        val shown = mutableListOf<Pair<GroupId, AssetInfo?>>()
        for (cg in groups)
        {
            val covered = held.filter { (gid, _) -> cg.covers(gid) }
            if (covered.isEmpty()) shown.add(Pair(cg.group, wallyApp?.assetManager?.track(cg.group)))
            else covered.forEach { (gid, ai) -> shown.add(Pair(gid, ai)) }
        }
        shown.distinctBy { it.first }
    }
    Column(modifier.fillMaxWidth().testTag("DomainPublishedAssets")) {
        Text(i18n(S.TpDomainPublishedAssets), style = MaterialTheme.typography.titleSmall)
        if (assets.isEmpty()) Text(i18n(S.TpNoPublishedAssets), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("NoPublishedAssets"))
        for ((gid, asset) in assets)
        {
            Box(Modifier.testTag("PublishedAsset($gid)")) {
                if (asset != null) AssetTinyRow(asset) { }
                else Text(gid.toString())
            }
        }
    }
}

/** One registered service, styled like an account in the account list.  A link icon on the left shows that there is an active
 * connection to it: clicking that icon ends the connection ([onDisconnect]).  Clicking anywhere else opens it ([onClick]), unless the touch
 * was a drag (scrolling the list: [scrolling] says whether the list is).  [iconSpace]: leave room for the link icon (whether or not this
 * service is connected, so that the names line up); false when no service is connected. */
@Composable
fun ServiceItemView(tdppDomain: TdppDomain, connected: Boolean, onDisconnect: () -> Unit, iconSpace: Boolean = true, scrolling: () -> Boolean = { false },
  onClick: () -> Unit)
{
    Row(
      modifier = Modifier.padding(horizontal = 5.dp, vertical = 5.dp).fillMaxWidth().testTag("ServiceItemView").dragSafeClickable(scrolling, onClick),
      verticalAlignment = Alignment.CenterVertically
    ) {
        ListItem(
          modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)),
          colors = ListItemDefaults.colors(containerColor = wallyPurpleExtraLight),
          leadingContent = if (!iconSpace) null else ({
              Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                  if (connected)
                  {
                      IconButton(onClick = onDisconnect, modifier = Modifier.size(28.dp).testTag("ServiceConnected(${tdppDomain.domain})")) {
                          Icon(Icons.Filled.Link, contentDescription = i18n(S.WalletConnectionNotifTitle))
                      }
                  }
              }
          }),
          headlineContent = {
              // One line: a long domain shrinks (to as little as 60% of the normal size) rather than wrapping
              BasicText(text = tdppDomain.domain,
                style = LocalTextStyle.current.copy(color = LocalContentColor.current, fontWeight = FontWeight.Bold),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                autoSize = TextAutoSize.StepBased(minFontSize = 16.sp * 0.6f, maxFontSize = 16.sp, stepSize = 0.5.sp))
          },
          supportingContent = {
              Column {
                  if (tdppDomain.topic.isNotEmpty()) Text(tdppDomain.topic)
                  // Today's flow of coin and assets with it
                  val today = rememberTdppActivity(tdppDomain)?.day
                  if ((today != null) && (today.count > 0))
                  {
                      val cs = wallyApp?.accounts?.get(tdppDomain.accountName)?.wallet?.chainSelector ?: wallyApp?.nullablePrimaryAccount?.wallet?.chainSelector
                      if (cs != null) Text(i18n(S.TpToday) % mapOf("flow" to today.summaryLine(cs)), modifier = Modifier.testTag("ServiceToday(${tdppDomain.domain})"))
                  }
              }
          },
          trailingContent = {
              Icon(imageVector = Icons.AutoMirrored.Filled.ArrowRight, contentDescription = "Arrow")
          }
        )
    }
}

@Composable
fun TricklePayRegistrationsScreen()
{
    var isScanningQr by remember { mutableStateOf(false) }
    val domains = wallyApp!!.tpDomains.domains.collectAsState().value
    val connectedHosts = wallyApp!!.accessHandler.connectedHosts.collectAsState().value
    val listState = rememberLazyListState()

    Box(
      modifier = Modifier.fillMaxSize(),
    ) {
        Column(Modifier.fillMaxSize()) {
            if (domains.size == 0)
            {
                WallyCardContent(i18n(S.NoServicesRegistered))
            }
            // Room for the link icon only if some service has it
            val anyConnected = domains.values.any { hostOf(it.domain) in connectedHosts }
            LazyColumn(state = listState, horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(0.1f)) {
                domains.entries.forEachIndexed { index, entry ->
                    item(key = entry.key) {
                        val tdppDomain = entry.value
                        ServiceItemView(tdppDomain, connected = hostOf(tdppDomain.domain) in connectedHosts,
                          onDisconnect = {
                              if (wallyApp?.accessHandler?.disconnect(tdppDomain.domain) == true) displaySuccess(S.connectionClosed)
                          },
                          iconSpace = anyConnected,
                          scrolling = { listState.isScrollInProgress },
                          onClick = {
                              val editDomain = TricklePaySession(wallyApp!!.tpDomains)
                              editDomain.domain = tdppDomain
                              editDomain.editDomain = true
                              nav.go(ScreenId.TricklePayRegistrations, screenSubState = "true".toByteArray(), data = editDomain)
                          })
                    }
                }
            }
            if (devMode)
            {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Bottom) {
                    WallyBoringLargeTextButton(S.removeAll, onClick = {
                        wallyApp!!.tpDomains.clear()
                    })
                }
            }
        }

        Column(modifier = Modifier.align(Alignment.BottomCenter)
          .wrapContentHeight()
          .fillMaxWidth()
        ) {
            ThumbButtonFAB(
              onScanQr = { isScanningQr = true },
              onResult = { tlater("handlePastedUri") { wallyApp?.handlePaste(it) } })
            Spacer(Modifier.height(24.dp))
        }
    }

    if (isScanningQr && platform().hasQrScanner)
    {
        QrScannerDialog(
          onDismiss = {
              clearAlerts()
              isScanningQr = false
          },
          onScan = {
              if (it.isNotEmpty() && isScanningQr)
              {
                  isScanningQr = false
                  tlater("handleScannedQr") { wallyApp?.handlePaste(it) }
              }
          }
        )
    }
}


@Composable
fun ConfigureTricklePayScreen(fromSession: TricklePaySession, toDomain: TdppDomain, account: Account)
{
    var fromSess by remember { mutableStateOf(fromSession) }

    nav.onDepart {
        if (fromSess.editDomain)  // save any changes to this domain whenever you leave, if user is just editing it
        {
            wallyApp!!.tpDomains.save()
        }
    }

    Column(Modifier.fillMaxSize()) {
        // A domain this wallet already has is configured (even when a registration proposes changes to it): its view starts with what it is
        // and its activity.  A new one is accepted or rejected, which is said first.
        if (fromSess.newDomain) CenteredSectionText(S.AcceptOrRejectService)
        // A registration's proposal is only stored if the user accepts it; a service the user is editing is stored as they change it
        TricklePayDomainView(toDomain, modifier = Modifier.weight(1f).padding(8.dp, 0.dp), account, existing = !fromSess.newDomain,
          persist = fromSess.proposedDomainChanges == null, raised = fromSess.registrationRaised)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.Bottom) {
            if (fromSess.isReRegistration)
            {
                // A service registering again, proposing changes: accept them, or leave it as it was (as the back arrow does).  Neither
                // removes the service.
                Button(
                  onClick = {
                      fromSess.acceptRegistration(toDomain)  // stores the changes, and replies to it (with its challenge)
                      displaySuccess(S.TpRegAccepted)
                      nav.back()
                  },
                  modifier = Modifier.testTag("TpAcceptChanges")
                ) {
                    Text(i18n(S.TpAcceptChanges))
                }
                Button(
                  onClick = { nav.back() },
                  modifier = Modifier.testTag("TpDenyChanges"),
                  colors = ButtonDefaults.buttonColors(containerColor = Color.Red)
                ) {
                    Text(i18n(S.deny))
                }
            }
            else if (!fromSess.newDomain)
            {
                Button(
                  onClick = {
                      // The user is editing a service (a registration of one this wallet has is handled above)
                      wallyApp!!.tpDomains.insert(toDomain)
                      wallyApp!!.tpDomains.save()
                      fromSess.whenDone?.invoke(fromSess.proposalUrl.toString(), "ok", true)
                      nav.back()
                  }
                ) {
                    Text(i18n(S.done))
                }
                Button(
                  onClick = {
                      fromSess.domain?.let { wallyApp!!.tpDomains.remove(it) }
                      fromSess.whenDone?.invoke(fromSess.proposalUrl.toString(), "", false)
                      nav.back()
                  },
                  colors = ButtonDefaults.buttonColors(
                    containerColor = Color.Red
                  )
                ) {
                    Text(i18n(S.remove))
                }
            }
            else
            {
                Button(
                  onClick = {
                      fromSess.acceptRegistration(toDomain)  // stores it, and replies with the domain's new challenge
                      displaySuccess(S.TpRegAccepted)
                      nav.back()
                  },
                  modifier = Modifier.testTag("TpAcceptRegistration")
                ) {
                    Text(i18n(S.accept))
                }
                Button(
                  onClick = {
                      displayNotice(S.TpRegDenied)
                      fromSess.rejectRegistration()
                      nav.back()
                  },
                  modifier = Modifier.testTag("TpRejectRegistration"),
                  colors = ButtonDefaults.buttonColors(
                    containerColor = Color.Red
                  )
                ) {
                    Text(i18n(S.reject))
                }
            }
        }
    }
}

@Composable
fun AutopayCard(
  autoPayEnabled: Boolean,
  maxPerRequest: String,
  maxPerDay: String,
  maxPerWeek: String,
  maxPerMonth: String,
  onAutoPayToggled: (Boolean) -> Unit,
  onMaxPerRequestChanged: (String) -> Unit,
  onMaxPerDayChanged: (String) -> Unit,
  onMaxPerWeekChanged: (String) -> Unit,
  onMaxPerMonthChanged: (String) -> Unit,
  /** What a registration changed each limit from, e.g. "(was 100 NEX)", shown after its name; null if it did not change it */
  wasPerRequest: String? = null,
  wasPerDay: String? = null,
  wasPerWeek: String? = null,
  wasPerMonth: String? = null,
  /** Show the limits: they matter only while limited automatic approval is on, but a registration that changes them shows them anyway */
  showLimits: Boolean = autoPayEnabled,
) {
    /** A limit's name, and what it was if a registration changed it */
    fun label(res: Int, was: String?) = if (was == null) i18n(res) else i18n(res) + " " + was
    EdgeTitledCard(i18n(S.AutoPay)) {
        Text(text = i18n(S.AutoPayInstructions), style = MaterialTheme.typography.bodyMedium)

        WallySwitchRow(autoPayEnabled, S.LimitedAutoApproval) { onAutoPayToggled(it) }

        // The limits matter only while limited automatic approval is on (see showLimits)
        if (showLimits)
        {
            WallyNumericInputFieldBalance(
              mod = Modifier.testTag("amountToSendInput"),
              amount = maxPerRequest,
              label = "NEX",
              placeholder = i18n(S.enterNEXAmount),
              isEnabled = true,
              hasIosDoneButton = true,
              hasButtonRow = false,
            ) { onMaxPerRequestChanged(it) }
            Text(text = label(S.AutoPayMaxPerRequest, wasPerRequest), style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(8.dp))
            WallyNumericInputFieldBalance(
              mod = Modifier.testTag("amountToSendInput"),
              amount = maxPerDay,
              label = "NEX",
              placeholder = i18n(S.enterNEXAmount),
              isEnabled = true,
              hasIosDoneButton = true,
              hasButtonRow = false,
            ) { onMaxPerDayChanged(it) }
            Text(text = label(S.AutoPayMaxPerDay, wasPerDay), style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(8.dp))
            WallyNumericInputFieldBalance(
              mod = Modifier.testTag("amountToSendInput"),
              amount = maxPerWeek,
              label = "NEX",
              placeholder = i18n(S.enterNEXAmount),
              isEnabled = true,
              hasIosDoneButton = true,
              hasButtonRow = false,
            ) { onMaxPerWeekChanged(it) }
            Text(text = label(S.AutoPayMaxPerWeek, wasPerWeek), style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(8.dp))
            WallyNumericInputFieldBalance(
              mod = Modifier.testTag("amountToSendInput"),
              amount = maxPerMonth,
              label = "NEX",
              placeholder = i18n(S.enterNEXAmount),
              isEnabled = true,
              hasIosDoneButton = true,
              hasButtonRow = false,
            ) { onMaxPerMonthChanged(it) }
            Text(text = label(S.AutoPayMaxPerMonth, wasPerMonth), style = MaterialTheme.typography.labelMedium)
        }
    }
}
