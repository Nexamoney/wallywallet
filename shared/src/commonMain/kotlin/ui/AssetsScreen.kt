package info.bitcoinunlimited.www.wally.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.eygraber.uri.Uri
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.theme.*
import info.bitcoinunlimited.www.wally.ui.views.*
import io.ktor.http.*
import org.nexa.assets.AssetInfo
import org.nexa.assets.AssetPerAccount
import org.nexa.assets.tokenAmountString
import org.nexa.assets.tokenDecimalMode
import org.nexa.libnexakotlin.*

private val LogIt = GetLog("wally.assets")

@Composable
fun AssetListItemView(assetPerAccount: AssetPerAccount, verbosity: Int = 1, allowAmountEdit: Boolean = false, showAuthor: Boolean = false)
{
    val apc by remember { mutableStateOf(assetPerAccount) }
    val asset = apc.assetInfo
    val nft = asset.nftObservable.collectAsState().value
    val assetName = asset.nameObservable.collectAsState().value
    // This automatically re-renders the compose view on changes to loadStateObservable
    // TODO: Find another way to do this.
    @Suppress("unused")
    val loadState = asset.loadStateObservable.collectAsState()

    val hasImage = if (asset.iconImage != null) "yes" else "null"
    val iconBytes = asset.iconBytes.collectAsState().value
    // LogIt.info("Asset ${asset.name} icon Image ${hasImage} icon bytes: ${iconBytes?.size} icon url: ${asset.iconUri}")
    val amt = tokenAmountString(apc.groupInfo.tokenAmount, asset.tokenInfo?.genesisInfo?.decimal_places)
    val name = (if ((nft != null) && (nft.title.isNotEmpty())) nft.title else assetName)

    Spacer(Modifier.height(8.dp))
    Column {
        if ((devMode)&&(verbosity>0)) SelectionContainer(Modifier.fillMaxWidth()) { CenteredFittedText(asset.groupId.toStringNoPrefix()) }
        ListItem(
          modifier = Modifier.testTag("AssetListItemView"),
          colors = ListItemDefaults.colors(
            containerColor = wallyPurpleExtraLight
          ),
          leadingContent = {
                  val iconStr = if (asset.iconUri != null) asset.iconUri.toString() else ""
                  MpMediaView(asset.iconImageState.collectAsState().value, iconBytes, iconStr, hideMusicView = true) { mi, draw ->
                      val m = (if (verbosity > 0) Modifier.background(Color.Transparent).size(64.dp, 64.dp)
                      else Modifier.background(Color.Transparent).size(26.dp, 26.dp))// .align(Alignment.CenterVertically)
                      draw(m)
                  }
          },
          headlineContent = {
              Column {
                  nft?.series?.let {
                      Text(it, style = MaterialTheme.typography.bodyLarge.copy(color = wallyPurple), fontWeight = FontWeight.Bold)
                  }
                  if (name != null) Text(name, style = MaterialTheme.typography.titleLarge)
                  else Text(text = i18n(S.loading), modifier = Modifier.padding(0.dp).fillMaxWidth(), textAlign = TextAlign.Center, style = TextStyle(fontWeight = FontWeight.Light, fontStyle = FontStyle.Italic))
                  asset.docUrl?.let { docUrl ->
                      val url = com.eygraber.uri.Url.parseOrNull(docUrl)
                      val host = try
                      {
                          url?.host  // although host is supposedly not null, I can get "java.lang.IllegalArgumentException: Url requires a non-null host"
                      }
                      catch (e: IllegalArgumentException)
                      {
                          null
                      }
                      host?.let {
                          Text(it, fontStyle = FontStyle.Italic)
                      }
                  }
              }
          },
          trailingContent = {
              // If its an NFT, don't show the quantity if they have just 1
              if ((nft == null)||(apc.groupInfo.tokenAmount != 1L))
                  Text(amt, style = MaterialTheme.typography.bodyLarge)
          }
        )
    }
}


@Composable
fun AssetView(asset: AssetInfo, quantity: Long, parentMod: Modifier = Modifier)
{
    var showing by remember { mutableStateOf(S.NftPublicMedia) }  // Reuse the i18n int to indicate what subscreen is being shown
    val nftState = asset.nftObservable.collectAsState()
    val nft = nftState.value
    val assetName = asset.nameObservable.collectAsState().value
    val name = if (assetName==null) i18n(S.loading) else if (assetName.isNotBlank()) assetName else i18n(S.Untitled )
    val options = remember { mutableStateOf(setOf<Int>()) }
    val sigIsBad = (asset.tokenInfo?.let { (it.tddSig != null) && (it.pubkey == null) } ?: false)
    val sigIsUnverified = (asset.tokenInfo?.let { (it.tddSig == null) } ?: true)
    val provider = asset.docUrl?.let { docUrl ->
        if (sigIsBad or sigIsUnverified) ""  // Do not offer the provider until we verify their signature
        else
        {
            val url = com.eygraber.uri.Url.parseOrNull(docUrl)
            try
            {
                url?.host ?: "" // although host is supposedly not null, I can get "java.lang.IllegalArgumentException: Url requires a non-null host"
            }
            catch (e: IllegalArgumentException)
            {
                ""
            }
        }
    } ?: ""

    val loadedState = asset.loadStateObservable.collectAsState().value
    LaunchedEffect(asset.groupId, nftState, loadedState) {
        val opt = mutableSetOf<Int>()
        if (asset.iconUri != null) opt.add(S.NftCardFront)
        if (asset.publicMediaUri != null) opt.add(S.Content)
        if ((nft?.info ?: "") != "") opt.add(S.NftInfo)
        if (asset.ownerMediaUri != null) opt.add(S.Private)
        if ((nft?.license ?: "") != "") opt.add(S.NftLegal)
        if (asset.iconBackUri != null) opt.add(S.NftCardBack)
        if (options.value != opt) options.value = opt  // Only trigger the change (and therefore the redraw) if the sets are actually different

        if (asset.iconUri != null)
            showing = S.NftCardFront
        else if (asset.publicMediaUri != null)
            showing = S.Content
        else if ((nft?.info ?: "") != "")
            showing = S.NftInfo
        else if (asset.ownerMediaUri != null)
            showing = S.Private
        else if ((nft?.license ?: "") != "")
            showing = S.NftLegal
        else if (asset.iconBackUri != null)
            showing = S.NftCardBack
   }

    key(nftState)
    {
        Column(modifier = parentMod.fillMaxSize().padding(8.dp, 0.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val a = asset
            VSpacer(0.10f, 16.dp, 1.dp)
            Text(
              text = name,
              style = MaterialTheme.typography.headlineMedium,
              fontWeight = FontWeight.Bold,
              modifier = Modifier.fillMaxWidth(),
              textAlign = TextAlign.Center
            )
            VSpacer(0.10f, 8.dp, 0.dp)
            if (nft != null)
                Row {
                    nft.series?.let { series ->
                        Text(
                          text = series,
                          style = MaterialTheme.typography.titleSmall,
                          fontWeight = FontWeight.Bold
                        )
                    }
                    HSpacer(0.01f, 2.dp, 0.dp)
                    Text(
                      text = " " + i18n(S.ByAuthor) + " ",
                      style = MaterialTheme.typography.titleSmall,
                      fontWeight = FontWeight.Bold
                    )
                    HSpacer(0.01f, 2.dp, 0.dp)
                    nft.author.let { author ->
                        Text(
                          text = author,
                          style = MaterialTheme.typography.titleSmall
                        )
                    }
                }
            VSpacer(0.10f, 8.dp, 0.dp)
            if (provider.isNotEmpty())
                Text(
                  text = i18n(S.Provider) % mapOf("provider" to provider),
                  style = MaterialTheme.typography.labelLarge,
                  fontStyle = FontStyle.Italic
                )
            VSpacer(0.50f, 24.dp, 0.dp)
            if (quantity > 1)
            {
                val amt = tokenAmountString(quantity, a.tokenInfo?.genesisInfo?.decimal_places)
                Text(
                  modifier = Modifier.fillMaxWidth(),
                  text = i18n(S.QuantityWithValue) % mapOf("qty" to amt),
                  style = MaterialTheme.typography.titleSmall,
                  fontWeight = FontWeight.Bold,
                  textAlign = TextAlign.Center
                )
            }
            VSpacer(0.10f, 8.dp, 0.dp)
            if (options.value.isNotEmpty())
                HorizontalRadioButtonGroup(options.value.toList()) { option ->
                    showing = option
                }

            // If the sig is not null, but the pubkey is null, that means that the sig did not match
            // Its a BAD signature.
            if (sigIsBad && (showing == S.NftCardFront))
            {
                // Do not show this for now.  There are issues like what if our data source feeds us a bad address (or no address) for the token genesis
                //CenteredText(i18n(S.TokenBadSig))
            }
            if (sigIsUnverified)
            {
                // TODO should we show some little caution sign or something? (we are not showing the provider so that helps)
            }
            val surfShape = RoundedCornerShape(20.dp)
            when (showing)
            {
                S.NftCardFront ->
                {
                    val url = a.iconUri
                    val iconStr = url.toString()
                    val mediaBytes = a.iconBytes.collectAsState().value
                    if (mediaBytes == null && (url?.protocol == URLProtocol.HTTP || url?.protocol == URLProtocol.HTTPS)) throw UnimplementedException("load from URL")

                    MpMediaView(null, mediaBytes, iconStr, autoplay = true) { mi, draw ->
                        // Fill the media available space's x or y with the media, but draw a nice box around that space.
                        // Its is amazing that this is so hard.
                        // My approach is to determine the aspect ratio (x/y)of the image, and the aspect ratio of the available space.
                        // If the image AR is > the space AR, then the image is relatively wider than the space so we should fill max width, and
                        // set the height as appropriate.  Otherwise do the equivalent but fill max height

                        val ar = mi.width.toFloat() / mi.height.toFloat()
                        BoxWithConstraints(Modifier.fillMaxWidth().wrapContentHeight()) {
                            // maxWidth and maxHeight provide the screen size
                            // min W and H appears to provide not 0dp which makes sense but is trivial, but the minimum size of the Box with the modifiers
                            // applied, in this case fillMaxSize(), so the size of the view
                            val spaceAr = this.minWidth / this.minHeight

                            val mod = if (ar >= spaceAr)  // media is wider than the space I have to show it in
                                Modifier.fillMaxWidth().aspectRatio(ar)
                            else
                                Modifier.fillMaxHeight().aspectRatio(ar)  // media is taller than the space I have to show it in

                            Surface(shape = surfShape, modifier = mod.align(Alignment.Center).border(WallyModalOutline, surfShape))
                            {
                                draw(null)
                            }
                        }
                    }
                }

                S.Content ->
                {
                    val mediaBytes = a.publicMediaBytes
                    LogIt.info("public media bytes: ${a.publicMediaBytes?.size} cache: ${a.publicMediaCache} uri: ${a.publicMediaUri} ")
                    val publicUrl = a.publicMediaCache ?: if (a.publicMediaUri != null) a.publicMediaUri.toString() else ""

                    //if (mediaBytes == null && (url?.protocol == URLProtocol.HTTP || url?.protocol == URLProtocol.HTTPS)) throw UnimplementedException("load from URL")

                    MpMediaView(null, mediaBytes, publicUrl, autoplay = true) { mi, draw ->
                        // Fill the media available space's x or y with the media, but draw a nice box around that space.
                        // Its is amazing that this is so hard.
                        // My approach is to determine the aspect ratio (x/y)of the image, and the aspect ratio of the available space.
                        // If the image AR is > the space AR, then the image is relatively wider than the space so we should fill max width, and
                        // set the height as appropriate.  Otherwise do the equivalent but fill max height

                        val ar = mi.width.toFloat() / mi.height.toFloat()
                        BoxWithConstraints(Modifier.fillMaxWidth().wrapContentHeight()) {
                            // maxWidth and maxHeight provide the screen size
                            // min W and H appears to provide not 0dp which makes sense but is trivial, but the minimum size of the Box with the modifiers
                            // applied, in this case fillMaxSize(), so the size of the view
                            val spaceAr = this.minWidth / this.minHeight

                            val mod = if (ar >= spaceAr)  // media is wider than the space I have to show it in
                                Modifier.fillMaxWidth().aspectRatio(ar)
                            else
                                Modifier.fillMaxHeight().aspectRatio(ar)  // media is taller than the space I have to show it in

                            Surface(shape = surfShape, modifier = mod.align(Alignment.Center).border(WallyModalOutline, surfShape))
                            {
                                draw(null)
                            }
                        }
                    }
                }

                S.Private ->
                {
                    val mediaBytes = a.ownerMediaBytes
                    val ownerUrl = a.ownerMediaCache ?: if (a.ownerMediaUri != null) a.ownerMediaUri.toString() else ""
                    Text(i18n(S.NftPrivateDescription))

                    //if (mediaBytes == null && (url?.protocol == URLProtocol.HTTP || url?.protocol == URLProtocol.HTTPS)) throw UnimplementedException("load from URL")

                    MpMediaView(null, mediaBytes, ownerUrl, autoplay = true) { mi, draw ->
                        val ar = mi.width.toFloat() / mi.height.toFloat()
                        BoxWithConstraints(Modifier.fillMaxWidth().wrapContentHeight()) {
                            val spaceAr = this.minWidth / this.minHeight
                            val mod = if (ar >= spaceAr)  // media is wider than the space I have to show it in
                                Modifier.fillMaxWidth().aspectRatio(ar)
                            else
                                Modifier.fillMaxHeight().aspectRatio(ar)  // media is taller than the space I have to show it in

                            Surface(shape = surfShape, modifier = mod.align(Alignment.Center).border(WallyModalOutline, surfShape))
                            {
                                draw(null)
                            }
                        }
                    }
                }

                S.NftCardBack ->
                {
                    val url = asset.iconBackUri
                    val mediaBytes = asset.iconBackBytes
                    if (mediaBytes == null && (url?.protocol == URLProtocol.HTTP || url?.protocol == URLProtocol.HTTPS)) throw UnimplementedException("load from URL")

                    MpMediaView(null, mediaBytes, url.toString(), autoplay = true) { mi, draw ->
                        val ar = mi.width.toFloat() / mi.height.toFloat()
                        BoxWithConstraints(Modifier.fillMaxWidth().wrapContentHeight()) {
                            val spaceAr = this.minWidth / this.minHeight
                            val mod = if (ar >= spaceAr)  // media is wider than the space I have to show it in
                                Modifier.fillMaxWidth().aspectRatio(ar)
                            else
                                Modifier.fillMaxHeight().aspectRatio(ar)  // media is taller than the space I have to show it in

                            Surface(shape = surfShape, modifier = mod.align(Alignment.Center).border(WallyModalOutline, surfShape))
                            {
                                draw(null)
                            }
                        }
                    }
                }

                S.NftInfo ->
                {
                    VSpacer(0.30f, 32.dp, 2.dp)
                    Column(modifier = Modifier.fillMaxWidth(0.95f).wrapContentHeight().verticalScroll(rememberScrollState())) {
                        val tmp = nft?.info
                        // LogIt.info("NFT INFO: $tmp")
                        if (tmp != null)
                        {
                            impreciseDisplayHtml(tmp, textAlign = TextAlign.Justify)
                        }
                        else
                        {
                            Text(i18n(S.NftNoInfoProvided), Modifier.fillMaxWidth(0.95f), textAlign = TextAlign.Center)
                        }
                    }
                }

                S.NftLegal ->
                {
                    VSpacer(0.30f, 32.dp, 2.dp)
                    Column(modifier = Modifier.fillMaxWidth(0.95f).wrapContentHeight().verticalScroll(rememberScrollState())) {
                        val tmp = nft?.license
                        // LogIt.info("NFT LICENSE: $tmp")
                        if (tmp != null)
                        {
                            impreciseDisplayHtml(tmp, textAlign = TextAlign.Justify)
                        }
                        else
                        {
                            Text(i18n(S.NftNoInfoProvided), Modifier.fillMaxWidth(0.95f), textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
}

private val assetListScrollPositions: MutableMap<String, Pair<Int, Int>> = mutableMapOf()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssetScreen(account: Account, onAssetDetail: () -> Unit)
{
    val subScreen = nav.currentSubState.collectAsState()
    val sub = subScreen.value

    // If the subscreen tells us to show a particular asset, then show it.
    var assetFocus by remember { mutableStateOf<AssetPerAccount?>(
      if (sub != null)
      {
          account.assets[GroupId(account.chain.chainSelector, sub)]
      }
      else null
    ) }
    // var assetFocusIndex by remember { mutableStateOf<Int>(0) }
    val assetsState = account.assetsObservable.collectAsState()
    val assets = assetsState.value
    // Sort only when the map reference actually changes, not on every recomposition.
    val assetList = remember(assets) {
        assets.values.toList().sortedBy { it.assetInfo.nft?.title ?: it.assetInfo.name ?: it.assetInfo.ticker ?: it.groupInfo.groupId.toString() }
    }

    if (subScreen.value == null)
    {
        if (assetFocus!=null) clearAlerts()
        assetFocus = null
    }  // If I go back from a focused asset, the nav subscreenstate will be null
    val a = assetFocus
    if (a == null)  // Nothing is in focus, show the whole list
    {
        Column(Modifier.fillMaxSize()) {
            if (assets.size == 0)
            {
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
                        Text(
                            text = i18n(S.NoAssetsAccount),
                            style = MaterialTheme.typography.bodyLarge.copy(
                                color = wallyPurple
                            ),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(vertical = 2.dp)
                        )
                    }
                }
            }
            else
            {
                val (savedIndex, savedOffset) = assetListScrollPositions[account.name] ?: (0 to 0)
                val tmp = rememberLazyListState(savedIndex, savedOffset)
                DisposableEffect(account.name) {
                    onDispose {
                        assetListScrollPositions[account.name] =
                          tmp.firstVisibleItemIndex to tmp.firstVisibleItemScrollOffset
                    }
                }
                //LogIt.info("recomposing asset column")
                LazyColumn(state=tmp, horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(0.2f)) {
                    var index = 0
                    assetList.forEach {
                        val key: GroupId = it.groupInfo.groupId
                        val indexFreezer = index  // To use this in the item composable, we need to freeze it to a val, because the composable is called out-of-scope
                        item(key = key.toByteArray()) {
                            //LogIt.info("asset item")
                            val bkg = WallyAssetRowColors[indexFreezer % WallyAssetRowColors.size]
                            Box(Modifier.padding(4.dp, 4.dp).fillMaxWidth().background(bkg).clickable {
                                assetFocus = assets[key]
                                nav.go(ScreenId.Assets, assetFocus?.groupInfo?.groupId?.toByteArray())
                            }) {
                                AssetListItemView(it, 1, false)
                            }
                        }
                        index++
                    }
                    item {
                        Spacer(Modifier.height(50.dp))
                    }
                }
            }
        }
    }
    else  // Show a specific asset
    {
        onAssetDetail()
        Column (
          modifier = Modifier.fillMaxSize()
        ) {
            AssetView(a.assetInfo, a.groupInfo.tokenAmount, Modifier.weight(1f))
            Row(
              modifier = Modifier.fillMaxWidth()
                .background(Color.White)
                .padding(2.dp),
              horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                IconTextButton(
                  icon = Icons.Outlined.ContentCopy,
                  modifier = Modifier.weight(1f),
                  description = i18n(S.copyId),
                  color = wallyPurple,
                ) {
                    onCopyToClipboardButton(a.assetInfo)
                }

                if ((a.assetInfo.tokenInfo?.marketUri ?: "") != "")
                    IconTextButton(
                      icon = Icons.Outlined.Balance,
                      modifier = Modifier.weight(1f),
                      description = i18n(S.AssetMarketplace),
                      color = wallyPurple,
                    ) {
                        onTradeButton(a.assetInfo)
                    }

                // if the asset has invoke functionality
                if (a.assetInfo.appUri != null)
                    IconTextButton(
                      icon = Icons.Outlined.Bolt,
                      modifier = Modifier.weight(1f),
                      description = i18n(S.AssetApplication),
                      color = wallyPurple,
                    ) {
                        onInvokeButton(a.assetInfo, account)
                    }
            }

            WallyHalfDivider()

            Row(
              modifier = Modifier.fillMaxWidth()
                .background(Color.White)
                .padding(2.dp),
              horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                IconTextButton(
                  icon = Icons.AutoMirrored.Outlined.Send,
                  modifier = Modifier.weight(1f),
                  description = i18n(S.Send),
                  color = wallyPurple,
                ) {
                    val defaultAmt = BigDecimal.fromInt(1, tokenDecimalMode(a.assetInfo.tokenInfo?.genesisInfo?.decimal_places ?: 0)) // The default send is to transfer a single "one" (you can change in the send screen) -- whatever that means WRT the # of decimal places
                    account.addAssetToTransferList(a.groupInfo.groupId, defaultAmt)
                    displaySuccess(S.AssetAddedToTransferList)
                }

                IconTextButton(
                  icon = Icons.AutoMirrored.Outlined.OpenInNew,
                  modifier = Modifier.weight(1f),
                  description = i18n(S.openInBrowser),
                  color = wallyPurple,
                ) {
                    account.wallet.chainSelector.explorer("/token/${a.groupInfo.groupId}").let {
                        openUrl(it)
                    }
                }

                IconTextButton(
                  icon = Icons.Outlined.Sell,
                  modifier = Modifier.weight(1f),
                  description = i18n(S.Sell),
                  color = wallyPurple
                ) {
                    nav.go(ScreenId.CreateAssetOffer, data = assetFocus)
                }
            }
        }
    }
}

@Composable
fun HorizontalRadioButtonGroup(options: List<Int>, onClick: (Int) -> Unit) {
    var selectedOption by remember { mutableStateOf(options.first()) }
    val horizontalPadding = if (options.size > 5)
        0.dp
    else
        8.dp


    Row(
      modifier = Modifier.fillMaxWidth().wrapContentHeight()
        .border(1.dp, Color.Gray, RoundedCornerShape(16.dp))
        .clip(RoundedCornerShape(16.dp)),
      horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        options.forEach { option ->
            val isSelected = option == selectedOption

            Box(
              modifier = Modifier
                .weight(1f)
                .clickable {
                    selectedOption = option
                    onClick(option)
                }
                .background(if (isSelected) wallyPurple else Color.White)
                .padding(vertical = 8.dp),
              contentAlignment = Alignment.Center
            ) {
                Text(
                  text = i18n(option),
                  style = MaterialTheme.typography.labelMedium,
                  color = if (isSelected) Color.White else wallyPurple,
                  modifier = Modifier.padding(horizontal = horizontalPadding)
                )
            }
        }
    }
}

fun onCopyToClipboardButton(a: AssetInfo?)
{
    if (a!=null)
    {
        setTextClipboard(a.groupId.toString())
        // TODO: if (android.os.Build.VERSION.SDK_INT <= 32)  // system toasts above this version
        displayNotice(S.copiedToClipboard)
    }
}

fun onTradeButton(a: AssetInfo?)
{
    if (a!=null)
    {
        try
        {
            var market = a.tokenInfo?.marketUri
            if (market != null)
            {
                /*
                    Workaround to fix bug where somehow the url in iOS points to localhost/ instead of niftyart.cash.
                    This is probably an issue with how data class TokenDesc.marketUri is set in libnexakotlin for iOS.
                    See libnexakotlin issue: https://gitlab.com/nexa/libnexakotlin/-/issues/22
                 */
                if (market.contains("http://localhost"))
                    market = market.replace("http://localhost", "https://niftyart.cash")

                // TODO create Challenge Transaction proof-of-ownership
                val uri = Uri.parse(market)
                val app = wallyApp
                var cnxn:LongPollInfo? = null
                if (app != null)
                {
                    val cnxns = app.accessHandler
                    val h = uri.host
                    if (h != null)
                        cnxn = cnxns.activeTo(h)
                }

                if (cnxn != null && cnxn.active)
                {
                    displayNotice(S.IssuedToConnection)
                    val c = cnxn
                    laterJob {  // Can't do network in UI thread
                        // If we are connected, open the URL in the connected device (computer)
                        val connectedUrl = Url(c.proto + "://" + c.hostPort + "/").resolve( uri.path + "?cookie=${c.cookie}")

                        try
                        {
                            val result = connectedUrl.readText(HTTP_REQ_TIMEOUT_MS)
                            LogIt.info(sourceLoc() + "read: ${connectedUrl} ->\n${result.toString()}")
                        }
                        catch (e: Exception)  // otherwise open it here
                        {
                            if (market.lowercase().startsWith("http"))
                            {
                                // If there are already params, add another with an &.  Otherwise add the first param with a ?
                                val mkt = (if (market.contains("?")) market + "&"
                                else market + "?" + "tokenid=") + a.groupId.toStringNoPrefix()
                                openUrl(mkt)
                            }
                        }
                    }
                }
                else
                {
                    // If there are already params, add another with an &.  Otherwise add the first param with a ?
                    val mkt = (if (market.contains("?")) market + "&"
                    else market + "?" + "tokenid=") + a.groupId.toStringNoPrefix()
                    openUrl(mkt)
                }
            }
        }
        catch(e: Exception)
        {
            LogIt.info("asset marketplace activity not found: ${a.tokenInfo?.marketUri}")
            displayUnexpectedException(e)
        }
    }
}

/**
 * Invoke the token [a] (spec tokens/nft.md, Invocation Rules): open its appconnect connection, if it has one, then launch its appuri (each
 * from its NFT info.json, else its token description document: see [AssetInfo.appUri]),
 * passing it the token's id, (if [account] holds the token) a proof that we own it, and the connection's cookie.
 */
fun onInvokeButton(a: AssetInfo?, account: Account? = null)
{
    if (a == null) return
    var appuri = a.appUri ?: return
    if (!appuri.contains(":")) appuri = "http://" + appuri
    val connect = a.appConnect
    tlater("invokeToken") {
        // The app's connection first, so that it is there when the app starts.  Its cookie is ours, new for each invocation, and the app
        // learns it from the cookie parameter (spec tokens/nft.md, App Connection)
        var appCookie: String? = null
        if (connect != null)
        {
            if (isTokenAppConnection(connect))
            {
                val cookie = newTokenAppCookie()
                val cnx = tokenAppConnectUri(connect, cookie)
                LogIt.info(sourceLoc() + ": connecting to the token's app: $cnx")
                try
                {
                    wallyApp?.handlePaste(cnx)
                    appCookie = cookie
                }
                catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot connect to $cnx: $e") }
            }
            else LogIt.info(sourceLoc() + ": ignoring the token's appconnect: it is not a wallet connection: $connect")
        }

        var uri = appuri
        if (uri.lowercase().startsWith("http"))
        {
            val params = mutableListOf("tokenid=" + a.groupId.toStringNoPrefix())
            val host = try { Uri.parse(uri).host } catch (_: Exception) { null }
            val proof = if ((account != null) && (host != null))
                try { tokenInvocationProof(account.wallet, a.groupId, host) } catch (e: Exception) { LogIt.info(sourceLoc() + ": no invocation proof: $e"); null }
            else null
            if (proof != null) params.add("proof=" + proof.toHex())
            if (appCookie != null) params.add("cookie=$appCookie")
            uri += (if (uri.contains("?")) "&" else "?") + params.joinToString("&")
        }
        LogIt.info(sourceLoc() + ": launching " + uri)
        MainScope().launch { openUrl(uri) }
    }
}

