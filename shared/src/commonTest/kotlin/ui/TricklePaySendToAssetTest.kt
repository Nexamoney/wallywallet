package ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import com.eygraber.uri.Uri
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.*
import org.nexa.libnexakotlin.*
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/**
 * A Nexa address is an encoded output script, so it can carry a token group and quantity.  A TDPP
 * "Pay To Address Request" (`tdpp://<entity>/sendto?...&addrN=...&amtN=...`, see spec/docs/dpp.md)
 * naming such an address is really asking the wallet to transfer an asset, whatever `amtN` says about
 * the native coin that goes with it.
 *
 * Paying an asset must go through the normal transaction analysis, which currently always asks the
 * user.  This holds even for a registered entity the user has set to pay automatically with a high
 * limit, which would pay a plain-coin request of the same native amount without asking.
 */
@OptIn(ExperimentalTestApi::class)
class TricklePaySendToAssetTest : WallyUiTestBase()
{
    private val cs = ChainSelector.NEXA
    private val host = "assetshop.example.com"
    private val topic = "tokens"

    /** The entity's registration signing key: requests from it are signed with this */
    private val entitySecret = ByteArray(32) { (it + 11).toByte() }
    private val entityAddr = PayAddress(cs, PayAddressType.P2PKH, libnexa.hash160(libnexa.getPubKey(entitySecret)))

    private var registered: TdppDomain? = null

    @AfterTest
    fun cleanup()
    {
        registered?.let { wallyApp!!.tpDomains.remove(it) }
        registered = null
        nav.curData.value = null
        nav.reset(ScreenId.Home)
    }

    /** Register [host]/[topic] as an entity that may be paid automatically, up to far more than the request asks */
    private fun registerPermissiveEntity(): TdppDomain
    {
        val d = TdppDomain(host, topic, entityAddr.toString(), "NEX",
          1_000_000_000L, -1, -1, -1,
          "per", "day", "week", "month",
          true, "", "", "")
        wallyApp!!.tpDomains.load()
        wallyApp!!.tpDomains.insert(d)
        registered = d
        return d
    }

    /** An address paying [tokenAmt] tokens of [groupId] to someone else (a P2PKT template carrying the group annotation) */
    private fun groupedAddress(groupId: GroupId, tokenAmt: Long): PayAddress
    {
        val payee = Pay2PubKeyTemplateDestination(cs, UnsecuredSecret(ByteArray(32) { (it + 77).toByte() }), 0)
        val script = payee.lockingScript().grouped(groupId, tokenAmt)
        return PayAddress(cs, PayAddressType.TEMPLATE, script.asSerializedByteArray())
    }

    /** Build `tdpp://host/sendto?...` signed exactly as VerifyTdppSignature checks it: params sorted by key, form-encoded, no sig */
    private fun signedSendTo(params: Map<String, String>): Uri
    {
        val query = params.keys.sorted().joinToString("&") { it + "=" + params[it]!!.urlEncode() }
        val unsigned = "$TDPP_URI_SCHEME://$host/sendto?$query"
        val sig = assertNotNull(libnexa.signMessage(unsigned.encodeToByteArray(), entitySecret), "could not sign the request")
        return Uri.parse(unsigned + "&sig=" + Codec.encode64(sig).urlEncode())
    }

    @Test
    fun payToAssetAddressOpensAuthorizationScreen()
    {
        val account = mockAccount(chainSelector = cs)
        wallyApp!!.accounts[account.name] = account
        setSelectedAccount(account)
        registerPermissiveEntity()

        // A plain token group: clear the group flag bits (byte 31), else e.g. HOLDS_NEX would forbid a token quantity
        val groupId = GroupId(cs, Random.nextBytes(32).also { it[31] = (it[31].toInt() and 0xFC).toByte() })
        val tokenAmt = 1234L
        val nativeAmt = 546L
        val assetAddr = groupedAddress(groupId, tokenAmt)

        // Precondition: the address, as the site sends it in the request, really encodes the group and quantity
        val roundTripped = PayAddress(assetAddr.toString())
        val gi = assertNotNull(roundTripped.lockingScript().groupInfo(nativeAmt), "the address does not carry a group")
        assertEquals(groupId, gi.groupId)
        assertEquals(tokenAmt, gi.tokenAmount)

        val uri = signedSendTo(mapOf(
          "chain" to chainToURI[cs]!!,
          "topic" to topic,
          "cookie" to "c1",
          "addr0" to assetAddr.toString(),
          "amt0" to nativeAmt.toString(),
        ))
        // Precondition: the request is authentic, so a plain-coin request would be autopaid (see the control test)
        assertEquals(true, VerifyTdppSignature(uri, entityAddr.toString()))

        var replied: String? = null
        val handled = HandleTdpp(uri) { url, _, _ -> replied = url }

        // Not handled automatically: the user is asked instead
        assertFalse(handled, "an asset payment was handled without asking the user")
        assertEquals(ScreenId.SendToPerm, nav.currentScreen.value)
        val tp = assertNotNull(nav.curData.value as? TricklePaySession, "the authorization screen has no session")
        assertEquals(null, replied, "the wallet replied to the site before the user decided")

        // The request went through the normal transaction analysis, which saw the asset leaving the wallet
        val dest = assertNotNull(tp.proposedDestinations).single()
        assertEquals(assetAddr, dest.first)
        assertEquals(nativeAmt, dest.second)
        val analysis = assertNotNull(tp.proposalAnalysis.value, "an asset payment must be analyzed like any transaction")
        assertEquals(tokenAmt, analysis.sendingTokenInfo[groupId])
        // and the screen is given every asset the request sends, with its quantity
        assertEquals(mapOf(groupId to tokenAmt), tp.sendToAssets.amounts.value)
        assertEquals(listOf(groupId), tp.sendToAssets.assets.value.map { it.groupId })
        // and says why it is not paid automatically, although the entity may be paid automatically
        assertTrue(i18n(S.TpSendingAssets) in tp.askReasons, "reasons: ${tp.askReasons}")  // (and the mock account cannot fund it)
        // Its notification says the asset by quantity and ticker, not the native coin that only carries it
        assertEquals("$tokenAmt TOK", tdppSendToWhat(tp) { gid -> org.nexa.assets.AssetInfo(gid).apply { ticker = "TOK" } })

        // The authorization screen asks for permission
        runComposeUiTest {
            setContent { SendToPermScreen(tp, nav) }
            settle()
            onNodeWithText(i18n(S.TpSendToTitle)).assertIsDisplayed()
            onNodeWithText("$host:$topic").assertIsDisplayed()
            onNodeWithText(account.nameAndChain).assertIsDisplayed()
            // The asset being sent is shown, with its quantity, not just the native coin that goes with it
            onNodeWithTag("SendToAssets").assertIsDisplayed()
            onNode(hasAnyAncestor(hasTestTag("SendToAssets")) and hasText(tokenAmt.toString())).assertIsDisplayed()
            onNodeWithText(i18n(S.accept)).assertIsDisplayed()
            onNodeWithText(i18n(S.deny)).assertIsDisplayed()

            // Denying tells the site the user refused
            onNodeWithText(i18n(S.deny)).performClick()
            settle()
        }
        val url = assertNotNull(replied, "denial was not reported to the site")
        assertTrue(url.contains("/sendto?") && url.contains("resultcode=300"), url)
    }

    /** Control: the same entity, request and native amount to a plain address is paid automatically, so the test above
     * shows the asset is what makes the wallet ask */
    @Test
    fun payToPlainAddressIsAutopaid()
    {
        val account = mockAccount(chainSelector = cs)
        wallyApp!!.accounts[account.name] = account
        setSelectedAccount(account)
        registerPermissiveEntity()

        val plain = Pay2PubKeyTemplateDestination(cs, UnsecuredSecret(ByteArray(32) { (it + 77).toByte() }), 0).address!!
        val uri = signedSendTo(mapOf(
          "chain" to chainToURI[cs]!!,
          "topic" to topic,
          "cookie" to "c1",
          "addr0" to plain.toString(),
          "amt0" to "546",
        ))
        val tp = TricklePaySession(wallyApp!!.tpDomains)
        tp.parseCommonFields(uri, false)
        assertEquals(TdppAction.ACCEPT, tp.handleSendToAutopay(uri))
        assertEquals(null, tp.proposalAnalysis.value)
        assertTrue(tp.sendToAssets.amounts.value.isEmpty())
    }

    /** The shortfall message for one asset (unknown offline, so named by its group id) */
    private fun notEnough(groupId: GroupId, held: Long) = i18n(S.TpNotEnoughAssets) % mapOf("amounts" to
      (i18n(S.TpAssetAmountOf) % mapOf("amt" to held.toString(), "assetName" to groupId.toString())))

    /** The "editable" field: a bare flag or "true" (spec dpp.md, Pay To Address Request) */
    @Test
    fun editableFlagParsing()
    {
        fun ed(q: String) = isEditableFlag(Uri.parse("tdpp://$host/sendto?chain=nexa$q"))
        assertTrue(ed("&editable"))
        assertTrue(ed("&editable="))
        assertTrue(ed("&editable=true"))
        assertTrue(ed("&editable=TRUE"))
        assertFalse(ed("&editable=false"))
        assertFalse(ed(""))
    }

    /** Lines send what they hold now, and nothing at all for 0 quantities */
    @Test
    fun editedLinesDropZeroQuantities()
    {
        val groupId = GroupId(cs, Random.nextBytes(32).also { it[31] = (it[31].toInt() and 0xFC).toByte() })
        val addr = groupedAddress(groupId, 0)
        val line = SendToLine(addr, 0, groupId, 0)
        assertEquals(null, line.output(cs), "a line with no quantities must be left out")

        line.native.value = 5000
        val (nexOnly, nexAmt) = assertNotNull(line.output(cs))
        assertEquals(null, nexOnly.groupInfo(nexAmt), "no tokens: the native coin goes to the same destination, without the asset")
        assertEquals(5000L, nexAmt)

        line.native.value = 0
        line.tokens.value = 7
        val (withTokens, amt) = assertNotNull(line.output(cs))
        assertEquals(7L, withTokens.groupInfo(amt)!!.tokenAmount)
        assertEquals(groupId, withTokens.groupInfo(amt)!!.groupId)
        assertEquals(dust(cs), amt, "a token output carries at least dust")
        assertEquals(addr.lockingScript().ungrouped(), withTokens.ungrouped(), "the tokens go to the requested destination")
    }

    /** 0 quantities are only allowed when editable */
    @Test
    fun zeroAmountsNeedEditable()
    {
        val account = mockAccount(chainSelector = cs)
        wallyApp!!.accounts[account.name] = account
        setSelectedAccount(account)
        registerPermissiveEntity()
        val plain = Pay2PubKeyTemplateDestination(cs, UnsecuredSecret(ByteArray(32) { (it + 77).toByte() }), 0).address!!
        fun req(extra: Map<String, String>) = signedSendTo(mapOf("chain" to chainToURI[cs]!!, "topic" to topic, "cookie" to "c1",
          "addr0" to plain.toString(), "amt0" to "0") + extra)

        val tp = TricklePaySession(wallyApp!!.tpDomains)
        assertFailsWith<BadAmountException> { tp.handleSendToAutopay(req(mapOf())) }

        // Editable: the user is asked for the amounts, even of a site that may be paid automatically
        val etp = TricklePaySession(wallyApp!!.tpDomains)
        assertEquals(TdppAction.ASK, etp.handleSendToAutopay(req(mapOf("editable" to "true"))))
        assertTrue(etp.sendToEditable)
        assertFalse(etp.sendToSendsAnything())
    }

    /**
     * An editable request with 0 quantities: the user enters them with the send screen's fields.  Accept is disabled while nothing is
     * sent, or while the account holds less of an asset than is entered, and the reason is shown above it.
     */
    @Test
    fun editableAmountsAreEnteredAndChecked()
    {
        val account = mockAccount(chainSelector = cs)
        wallyApp!!.accounts[account.name] = account
        setSelectedAccount(account)
        registerPermissiveEntity()
        val groupId = GroupId(cs, Random.nextBytes(32).also { it[31] = (it[31].toInt() and 0xFC).toByte() })
        val uri = signedSendTo(mapOf("chain" to chainToURI[cs]!!, "topic" to topic, "cookie" to "c1",
          "addr0" to groupedAddress(groupId, 0).toString(), "amt0" to "0", "editable" to ""))

        assertFalse(HandleTdpp(uri) { _, _, _ -> })
        assertEquals(ScreenId.SendToPerm, nav.currentScreen.value)
        val tp = assertNotNull(nav.curData.value as? TricklePaySession)
        assertTrue(tp.sendToEditable)
        assertEquals(null, tp.proposalAnalysis.value, "nothing to analyze until the user enters amounts")
        assertTrue(i18n(S.TpSendingAssets) in tp.askReasons, "reasons: ${tp.askReasons}")

        runComposeUiTest {
            setContent { SendToPermScreen(tp, nav) }
            settle()
            // No suggested quantities, so nothing is sent yet
            onNodeWithTag("SendToNative0").assertTextContains("", substring = true)
            onNodeWithTag("SendToBlocked").assertTextEquals(i18n(S.TpEnterAmountsToSend))
            onNodeWithTag("AcceptButton").assertIsNotEnabled()

            // Ask for tokens this account does not hold
            onNodeWithTag("SendToAssetQty0").performTextInput("3")
            settle()
            assertEquals(3L, tp.sendToLines[0].tokens.value)
            onNodeWithTag("SendToBlocked").assertTextEquals(notEnough(groupId, 0))
            onNodeWithTag("AcceptButton").assertIsNotEnabled()

            // Tokens back to none, and some coin instead: that can be sent
            onNodeWithTag("SendToAssetQty0").performTextClearance()
            onNodeWithTag("SendToNative0").performTextInput("10")
            settle()
            assertEquals(0L, tp.sendToLines[0].tokens.value)
            assertTrue(tp.sendToLines[0].native.value > 0)
            onNodeWithTag("SendToBlocked").assertDoesNotExist()
            onNodeWithTag("AcceptButton").assertIsEnabled()
            onNodeWithText(i18n(S.deny)).performClick()
            settle()
        }
    }

    /** Not editable: the account lacks the asset, so accept is disabled and the screen says what it holds */
    @Test
    fun notEnoughOfTheAssetDisablesAccept()
    {
        val account = mockAccount(chainSelector = cs)
        wallyApp!!.accounts[account.name] = account
        setSelectedAccount(account)
        registerPermissiveEntity()
        val groupId = GroupId(cs, Random.nextBytes(32).also { it[31] = (it[31].toInt() and 0xFC).toByte() })
        val uri = signedSendTo(mapOf("chain" to chainToURI[cs]!!, "topic" to topic, "cookie" to "c1",
          "addr0" to groupedAddress(groupId, 25).toString(), "amt0" to "546"))
        assertFalse(HandleTdpp(uri) { _, _, _ -> })
        val tp = assertNotNull(nav.curData.value as? TricklePaySession)
        assertEquals(listOf(Pair(groupId, 0L)), tp.sendToShortfalls(account))
        runComposeUiTest {
            setContent { SendToPermScreen(tp, nav) }
            settle()
            onNodeWithTag("SendToBlocked").assertTextEquals(notEnough(groupId, 0))
            onNodeWithTag("AcceptButton").assertIsNotEnabled()
            onNodeWithText(i18n(S.deny)).performClick()
            settle()
        }
    }

    /** Show the editable request [params] (signed, editable) on the screen, and run [checks] on it */
    private fun editableScreen(params: Map<String, String>, checks: ComposeUiTest.(TricklePaySession) -> Unit)
    {
        val account = mockAccount(chainSelector = cs)
        wallyApp!!.accounts[account.name] = account
        setSelectedAccount(account)
        registerPermissiveEntity()
        val uri = signedSendTo(mapOf("chain" to chainToURI[cs]!!, "topic" to topic, "cookie" to "c1", "editable" to "true") + params)
        assertFalse(HandleTdpp(uri) { _, _, _ -> })
        val tp = assertNotNull(nav.curData.value as? TricklePaySession)
        runComposeUiTest {
            setContent { SendToPermScreen(tp, nav) }
            settle()
            checks(tp)
            onNodeWithText(i18n(S.deny)).performClick()
            settle()
        }
    }

    private fun newGroup() = GroupId(cs, Random.nextBytes(32).also { it[31] = (it[31].toInt() and 0xFC).toByte() })

    /** The dust carrying an asset is negligible: no coin field, and it is never sent on its own */
    @Test
    fun dustCarryingAnAssetIsNotEditable()
    {
        val groupId = newGroup()
        editableScreen(mapOf("addr0" to groupedAddress(groupId, 10).toString(), "amt0" to dust(cs).toString())) { tp ->
            assertTrue(tp.sendToLines[0].nativeIsDust)
            onNodeWithTag("SendToNative0").assertDoesNotExist()
            onNodeWithTag("SendToAsset0").assertExists()
            // One destination: no address shown
            onNodeWithTag("SendToAddress0").assertDoesNotExist()

            // No tokens: the dust alone is not sent, so nothing is
            onNodeWithTag("SendToAssetQty0").performTextClearance()
            settle()
            assertEquals(null, tp.sendToLines[0].output(cs))
            onNodeWithTag("SendToBlocked").assertTextEquals(i18n(S.TpEnterAmountsToSend))
        }
    }

    /** Addresses that differ only in the asset they carry are one destination, so no address is shown */
    @Test
    fun sameDestinationWithAndWithoutAssetShowsNoAddress()
    {
        val groupId = newGroup()
        val asset = groupedAddress(groupId, 10)
        val plain = PayAddress(cs, PayAddressType.TEMPLATE, asset.lockingScript().ungrouped().asSerializedByteArray())
        editableScreen(mapOf("addr0" to asset.toString(), "amt0" to dust(cs).toString(), "addr1" to plain.toString(), "amt1" to "0")) { tp ->
            assertFalse(tp.sendToHasSeveralDestinations())
            onNodeWithTag("SendToAddress0").assertDoesNotExist()
            onNodeWithTag("SendToAddress1").assertDoesNotExist()
            onNodeWithTag("SendToNative1").assertExists()  // the plain line's coin is editable
        }
    }

    /** Several destinations: each is shown, in full (never cut short), without its asset */
    @Test
    fun severalDestinationsShowFullAddresses()
    {
        val groupId = newGroup()
        val asset = groupedAddress(groupId, 10)
        val other = Pay2PubKeyTemplateDestination(cs, UnsecuredSecret(ByteArray(32) { (it + 99).toByte() }), 0).address!!
        editableScreen(mapOf("addr0" to asset.toString(), "amt0" to dust(cs).toString(), "addr1" to other.toString(), "amt1" to "0")) { tp ->
            assertTrue(tp.sendToHasSeveralDestinations())
            val assetDest = asset.lockingScript().ungrouped().address.toString()
            onNodeWithTag("SendToAddress0").assertTextEquals(assetDest)
            onNodeWithTag("SendToAddress1").assertTextEquals(other.toString())
        }
    }

    /** Not editable: the dust carrying an asset is not mentioned */
    @Test
    fun assetDustIsNotMentioned()
    {
        val account = mockAccount(chainSelector = cs)
        wallyApp!!.accounts[account.name] = account
        setSelectedAccount(account)
        registerPermissiveEntity()
        val uri = signedSendTo(mapOf("chain" to chainToURI[cs]!!, "topic" to topic, "cookie" to "c1",
          "addr0" to groupedAddress(newGroup(), 5).toString(), "amt0" to dust(cs).toString()))
        assertFalse(HandleTdpp(uri) { _, _, _ -> })
        val tp = assertNotNull(nav.curData.value as? TricklePaySession)
        assertEquals(0L, tp.sendToNative())
        runComposeUiTest {
            setContent { SendToPermScreen(tp, nav) }
            settle()
            onNodeWithTag("SendToNativeTotal").assertDoesNotExist()
            onNodeWithTag("SendToAssets").assertExists()
            onNodeWithText(i18n(S.deny)).performClick()
            settle()
        }
    }
}
