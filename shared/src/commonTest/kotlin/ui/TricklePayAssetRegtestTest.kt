package ui

import androidx.compose.ui.test.ExperimentalTestApi
import com.eygraber.uri.Uri
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.*
import org.nexa.libnexakotlin.*
import org.nexa.nexarpc.NexaRpc
import org.nexa.threads.millinow
import org.nexa.threads.millisleep
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val LogIt = GetLog("BU.wally.tpAssetRegtest")

/**
 * Issue #623: the TDPP `/assets` query must offer quantity-bearing token UTXOs only -- a group
 * authority (mint/melt/rescript) is not transferable value and must never be handed to a
 * requesting site (the fix in MR !700).
 *
 * The group filter (`af`) only constrains the *script prefix*, and an authority output carries the
 * same group id prefix as a quantity output, so nothing but [GroupInfo.isAuthority] separates them.
 * That makes this only testable against real grouped UTXOs, which is what a **Nexa regtest full
 * node** provides here: the node issues a group, sends tokens to the wallet, and mints an authority
 * into the very same wallet (same harness [SystemTests] uses: [getNexaRpc] / [REGTEST_IP]).
 *
 * Requires a Nexa regtest node reachable at [REGTEST_IP]:`NexaRegtestRpcPort`
 * (rpc user/password `regtest`/`regtest`). When none is running the tests log and **skip**
 * (return) rather than fail, so the default offline suite stays green.
 */
@OptIn(ExperimentalTestApi::class)
class TricklePayAssetRegtestTest : WallyUiTestBase(openAllAccounts = false)
{
    private val cs = ChainSelector.NEXAREGTEST
    private val createdAccounts = mutableListOf<String>()

    /** Connect to the regtest node, or null (-> skip) when unreachable. */
    private fun rpcOrNull(): NexaRpc? =
        try { getNexaRpc() }
        catch (e: Throwable)
        {
            LogIt.warning("regtest node unavailable -- skipping trickle pay asset regtest: ${e.message}")
            null
        }

    private fun waitUntil(timeoutMs: Long, desc: String, cond: () -> Boolean)
    {
        val start = millinow()
        while (millinow() - start < timeoutMs)
        {
            if (cond()) return
            millisleep(300U)
        }
        error("timed out after ${timeoutMs}ms waiting for: $desc")
    }

    private fun newFundedAccount(rpc: NexaRpc, name: String, fundNexa: Int): Account
    {
        cleanupAccounts(name, 3)
        val account = wallyApp!!.newAccount(name, 0U, "", cs) ?: error("could not create regtest account $name")
        createdAccounts += name
        account.chain.net.exclusiveNodes(setOf(REGTEST_IP))
        // Fund only once the SPV wallet is connected and caught up, otherwise the funding block
        // can arrive before the wallet's bloom filter is on the node and the tx is never seen
        waitUntil(60_000, "wallet $name connected") { account.chain.net.p2pCnxns.size > 0 }
        waitUntil(60_000, "wallet $name synced") { account.wallet.syncedHeight >= rpc.getblockcount() }
        rpc.sendtoaddress(account.wallet.getNewAddress().toString(), BigDecimal.fromInt(fundNexa))
        rpc.generate(1)
        waitUntil(60_000, "account $name funded") { account.wallet.balanceConfirmed > 0L }
        return account
    }

    @AfterTest
    fun cleanupCreatedAccounts()
    {
        wallyApp!!.focusedAccount.value = null
        for (name in createdAccounts)
        {
            wallyApp!!.accounts[name]?.let { runCatching { wallyApp!!.deleteAccount(it) } }
        }
        createdAccounts.clear()
    }

    /** The account's unspent outputs in [groupId], split into (quantity outputs, authority outputs) */
    private fun groupUtxos(account: Account, groupId: GroupId): Pair<List<Spendable>, List<Spendable>>
    {
        val quantity = mutableListOf<Spendable>()
        val authority = mutableListOf<Spendable>()
        account.wallet.forEachUtxo { sp ->
            val gi = sp.groupInfo()
            if ((gi != null) && (gi.groupId == groupId))
            {
                if (gi.isAuthority()) authority.add(sp) else quantity.add(sp)
            }
            false
        }
        return Pair(quantity, authority)
    }

    /** An asset filter selecting every output of [groupId], as a site would send it in `af` */
    private fun assetFilterHex(groupId: GroupId): String =
        SatoshiScript(cs, SatoshiScript.Type.TEMPLATE, OP.push(groupId.toByteArray()), OP.TMPL_DATA).toHex()

    /** The group carried by a returned entry's serialized prevout */
    private fun replyGroupInfo(entry: TricklePayAssetInfo): GroupInfo
    {
        val out = NexaTxOutput(cs, BCHserialized(entry.prevout.fromHex(), SerializationType.NETWORK))
        return out.script.groupInfo(out.amount) ?: error("returned asset ${entry.outpointHash} is not a token")
    }

    /** Run the production `/assets` request against [account], returning what the wallet offers */
    private fun requestAssets(account: Account, host: String, filterHex: String): List<TricklePayAssetInfo>
    {
        setSelectedAccount(account)
        val tp = TricklePaySession(wallyApp!!.tpDomains)
        val uri = Uri.parse("tdpp://$host/assets?chain=${chainToURI[cs]}&af=$filterHex")
        val action = tp.handleAssetInfoRequest(uri)
        assertNotEquals(TdppAction.DENY, action, "the wallet denied the asset query")
        assertEquals(account, tp.pill.account.value, "the query must be served by ${account.name}")
        return assertNotNull(tp.assetInfoList, "the asset query must produce a list").assets
    }

    /**
     * A wallet holding both quantity outputs and a mint authority for the same group offers only
     * the quantity outputs, and a wallet holding only quantity outputs still matches as before.
     */
    @Test
    fun assetInfoOffersTokensNotAuthorities()
    {
        val rpc = rpcOrNull() ?: return
        val holder = newFundedAccount(rpc, "tpAssetHolder", 2000)

        // The node issues the group and keeps the genesis authorities
        val nodeAddr = rpc.getnewaddress()
        val (groupIdStr, _) = rpc.tokenNew(address = nodeAddr, tokenTicker = "AFT", tokenName = "AssetFilterTest")
        rpc.tokenMint(groupIdStr, nodeAddr, 1000)
        rpc.generate(1)
        val groupId = GroupId(groupIdStr)
        val filterHex = assetFilterHex(groupId)

        val qty = 25L
        rpc.tokenSend(groupIdStr, holder.wallet.getNewAddress().toString(), qty.toInt())
        rpc.generate(1)
        waitUntil(60_000, "holder received the tokens") { groupUtxos(holder, groupId).first.isNotEmpty() }

        // Regression: a wallet holding only regular asset tokens matches as before
        val tokensOnly = requestAssets(holder, "assetfilter.regtest", filterHex)
        assertEquals(1, tokensOnly.size, "the holder's single token UTXO must be offered")
        assertEquals(qty, replyGroupInfo(tokensOnly[0]).tokenAmount)

        // Now mint a mint-authority for the same group into the same wallet
        rpc.tokenAuthorityCreate(groupIdStr, holder.wallet.getNewAddress().toString(), listOf("mint"))
        rpc.generate(1)
        waitUntil(60_000, "holder received the authority") { groupUtxos(holder, groupId).second.isNotEmpty() }

        // The authority's script does satisfy the asset filter -- only the isAuthority() guard
        // keeps it out of the reply, so without that guard this wallet would offer it.
        val authority = groupUtxos(holder, groupId).second.first()
        val asSent = SatoshiScript(cs, SatoshiScript.Type.SATOSCRIPT, filterHex.fromHex())
        assertNotNull(authority.priorOutScript.matches(asSent, true), "the asset filter must match the authority script")

        val withAuthority = requestAssets(holder, "assetfilter.regtest", filterHex)
        assertEquals(tokensOnly.map { it.outpointHash }.toSet(), withAuthority.map { it.outpointHash }.toSet(),
          "holding an authority must not change what the wallet offers")
        for (entry in withAuthority) assertFalse(replyGroupInfo(entry).isAuthority(), "offered ${entry.outpointHash} is an authority")
    }

    /** A wallet holding only an authority for the requested group offers nothing. */
    @Test
    fun assetInfoIgnoresAuthorityOnlyWallet()
    {
        val rpc = rpcOrNull() ?: return
        val account = newFundedAccount(rpc, "tpAssetAuthority", 2000)

        val nodeAddr = rpc.getnewaddress()
        val (groupIdStr, _) = rpc.tokenNew(address = nodeAddr, tokenTicker = "AOT", tokenName = "AuthorityOnlyTest")
        rpc.generate(1)
        val groupId = GroupId(groupIdStr)

        rpc.tokenAuthorityCreate(groupIdStr, account.wallet.getNewAddress().toString(), listOf("mint", "melt"))
        rpc.generate(1)
        waitUntil(60_000, "wallet received the authority") { groupUtxos(account, groupId).second.isNotEmpty() }
        assertTrue(groupUtxos(account, groupId).first.isEmpty(), "this wallet must hold no quantity outputs")

        val matches = requestAssets(account, "authorityonly.regtest", assetFilterHex(groupId))
        assertEquals(0, matches.size, "an authority-only wallet must offer nothing: $matches")
    }

    /** MR !895: list an asset with one account, select another, then receive the sale offer */
    @Test
    fun saleOfferIsSignedByTheAccountHoldingTheAsset()
    {
        val rpc = rpcOrNull() ?: return
        val seller = newFundedAccount(rpc, "tpOfferSeller", 2000)
        val other = newFundedAccount(rpc, "tpOfferOther", 2000)

        val nodeAddr = rpc.getnewaddress()
        val (groupIdStr, _) = rpc.tokenNew(address = nodeAddr, tokenTicker = "SOT", tokenName = "SaleOfferTest")
        rpc.tokenMint(groupIdStr, nodeAddr, 1000)
        rpc.generate(1)
        val groupId = GroupId(groupIdStr)
        val qty = 25L
        rpc.tokenSend(groupIdStr, seller.wallet.getNewAddress().toString(), qty.toInt())
        rpc.generate(1)
        waitUntil(60_000, "seller received the tokens") { groupUtxos(seller, groupId).first.isNotEmpty() }

        val listed = requestAssets(seller, "offer.regtest", assetFilterHex(groupId)).single()
        val asset = groupUtxos(seller, groupId).first.single()
        assertEquals(listed.outpointHash, asset.outpoint!!.toHex())

        val buyer = PayAddress(rpc.getnewaddress())
        fun offer(): iTransaction
        {
            val tx = txFor(cs)
            tx.add(txInputFor(Spendable(cs, asset.outpoint!!, asset.amount)))
            tx.add(txOutputFor(cs, asset.amount, buyer.groupedLockingScript(groupId, qty)))
            return tx
        }
        fun offerSession(flags: Int): TricklePaySession
        {
            val tp = TricklePaySession(wallyApp!!.tpDomains)
            tp.handleTxAutopay(Uri.parse("tdpp://offer.regtest/tx?chain=${chainToURI[cs]}&tx=${offer().toHex()}&flags=$flags&inamt=${asset.amount}"))
            return tp
        }
        val niftyFlags = TDPP_FLAG_PARTIAL or TDPP_FLAG_NOFUND

        setSelectedAccount(other)

        // The original issue: signed by the selected account, the asset input stays unsigned
        val old = TricklePaySession(wallyApp!!.tpDomains)
        old.chainSelector = cs
        old.pill.account.value = other
        val unsigned = offer()
        val oldAnalysis = old.analyzeCompleteAndSignTx(unsigned, asset.amount, niftyFlags)
        assertEquals(other, oldAnalysis.account)
        assertTrue(oldAnalysis.myInputTokenInfo.isEmpty())
        assertEquals(0, unsigned.inputs[0].script.size)

        val partial = offerSession(niftyFlags)
        val pa = partial.proposalAnalysis.value!!
        assertEquals(seller, pa.account, "analysed with ${pa.account.name}")
        assertEquals(listOf(seller), partial.pill.choices)
        assertEquals(qty, pa.myInputTokenInfo[groupId])
        assertTrue(partial.proposedTx!!.inputs[0].script.size > 0, "the asset input was left unsigned")
        partial.stopWatching()
        partial.releaseIfUndecided()

        // The holder's signature is valid on chain: complete the offer and broadcast it
        setSelectedAccount(other)
        val funded = offerSession(0)
        assertEquals(seller, funded.proposalAnalysis.value!!.account)
        assertEquals(null, funded.proposalAnalysis.value!!.completionException)
        rpc.sendrawtransaction(funded.proposedTx!!.toHex())
        rpc.generate(1)
        waitUntil(60_000, "the asset left the seller") { groupUtxos(seller, groupId).first.isEmpty() }
        funded.stopWatching()
    }

    /**
     * A TDPP "/sendto" whose address carries tokens (like the faucet's "Return 10 faucet tokens" code) really sends them: the wallet
     * funds both the tokens (FUND_GROUPS) and the native coin, and the transaction is accepted on chain.  Before, only native coin was
     * funded, so the wallet "paid" with a transaction that has token outputs but no token inputs, which the network rejects.
     */
    @Test
    fun sendToAnAssetAddressPaysTheTokens()
    {
        val rpc = rpcOrNull() ?: return
        val holder = newFundedAccount(rpc, "tpSendToAsset", 2000)

        val nodeAddr = rpc.getnewaddress()
        val (groupIdStr, _) = rpc.tokenNew(address = nodeAddr, tokenTicker = "STA", tokenName = "SendToAssetTest")
        rpc.tokenMint(groupIdStr, nodeAddr, 1000)
        rpc.generate(1)
        val groupId = GroupId(groupIdStr)
        val held = 25L
        rpc.tokenSend(groupIdStr, holder.wallet.getNewAddress().toString(), held.toInt())
        rpc.generate(1)
        waitUntil(60_000, "holder received the tokens") { groupUtxos(holder, groupId).first.isNotEmpty() }
        setSelectedAccount(holder)

        // A site registered for automatic payments: tokens are still never sent without asking
        val host = "sendtoasset.regtest"
        val topic = "tokens"
        val entitySecret = ByteArray(32) { (it + 21).toByte() }
        val entityAddr = PayAddress(cs, PayAddressType.P2PKH, libnexa.hash160(libnexa.getPubKey(entitySecret)))
        val domain = TdppDomain(host, topic, entityAddr.toString(), "NEX", 1_000_000_000L, -1, -1, -1,
          "per", "day", "week", "month", true, "", "", "")
        wallyApp!!.tpDomains.load()
        wallyApp!!.tpDomains.insert(domain)
        try
        {
            // The site asks for 10 of the tokens back, to the node's address (as the faucet's return code does)
            val returnQty = 10L
            val returnScript = PayAddress(rpc.getnewaddress()).groupedLockingScript(groupId, returnQty)
            val returnAddr = PayAddress(cs, PayAddressType.TEMPLATE, returnScript.asSerializedByteArray())
            val params = mapOf("addr0" to returnAddr.toString(), "amt0" to dust(cs).toString(), "chain" to chainToURI[cs]!!,
              "cookie" to "c1", "topic" to topic)
            val unsigned = "$TDPP_URI_SCHEME://$host/sendto?" + params.keys.sorted().joinToString("&") { it + "=" + params[it]!!.urlEncode() }
            val sig = libnexa.signMessage(unsigned.encodeToByteArray(), entitySecret)!!
            val uri = Uri.parse(unsigned + "&sig=" + Codec.encode64(sig).urlEncode())

            assertFalse(HandleTdpp(uri) { _, _, _ -> }, "an asset payment was made without asking")
            val tp = assertNotNull(nav.curData.value as? TricklePaySession, "no authorization screen")
            val analysis = assertNotNull(tp.proposalAnalysis.value)
            assertEquals(null, analysis.completionException, "the wallet could not complete the asset payment")

            // The completed tx funds the tokens it sends, and its native coin, from the wallet
            val tx = assertNotNull(tp.proposedTx)
            val inputGroups = tx.inputs.map { it.spendable.groupInfo() }
            assertTrue(inputGroups.any { it?.groupId == groupId && !it.isAuthority() }, "no token input: $tx")
            assertTrue(inputGroups.any { it == null }, "no native coin input: $tx")

            tp.acceptSendToRequest()
            waitUntil(60_000, "the payment reached the node's mempool") { runCatching { rpc.getrawtransaction(tx.idem.toHex()) }.isSuccess }
            rpc.generate(1)
            waitUntil(60_000, "the tokens left the holder") {
                groupUtxos(holder, groupId).first.sumOf { it.groupInfo()!!.tokenAmount } == held - returnQty
            }
            tp.stopWatching()
        }
        finally
        {
            wallyApp!!.tpDomains.remove(domain)
        }
    }
}
