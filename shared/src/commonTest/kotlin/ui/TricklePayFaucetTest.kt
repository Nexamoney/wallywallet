package ui

import com.eygraber.uri.Uri
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.setSelectedAccount
import org.nexa.libnexakotlin.*
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A "giveaway" /tx request, as sent by a faucet (e.g. nexaWebTemplate's testnet faucet): the site sends a tx with NO inputs and one
 * output whose script is a template (OP.C0 OP.TMPL_SCRIPT) that the wallet fills in with one of its own addresses.  The wallet
 * neither funds nor posts it (NOFUND | NOPOST), and it is PARTIAL because the site funds and signs it after the wallet returns it.
 *
 * Since the tx has no inputs, its "fee" (inputs - outputs) is negative.  That is fine for a PARTIAL tx.  A site that omits
 * TDPP_FLAG_PARTIAL here is buggy (the tx is still unfinished after the wallet's part), and the wallet rightly rejects its request.
 */
class TricklePayFaucetTest
{
    init {
        initializeLibNexa()
    }

    val cs = ChainSelector.NEXA

    @BeforeTest
    fun beforeTest()
    {
        newTestWallyApp()
        val account = mockAccount()
        wallyApp!!.accounts[account.name] = account
        setSelectedAccount(account)
        TdppPartialLedger.clear()
    }

    @AfterTest
    fun afterTest()
    {
        TdppPartialLedger.clear()
        discardWallyApp()
        deleteMockAccountDbs()
    }

    /** A real, empty account: someone claiming from a faucet may well have no coins at all */
    private fun makeAccount(): Account
    {
        val account = wallyApp!!.newAccount("tpfaucet", 0U, "", cs) ?: error("could not create the test account (a previous deletion still pending?)")
        setSelectedAccount(account)
        return account
    }

    /** The tx a faucet sends: no inputs, one output paying [amount] to an address the wallet must supply */
    private fun faucetTx(amount: Long): iTransaction
    {
        val tx = txFor(cs)
        tx.add(NexaTxOutput(cs, amount, SatoshiScript(cs, SatoshiScript.Type.TEMPLATE, OP.C0, OP.TMPL_SCRIPT)))
        return tx
    }

    private fun faucetSession(tx: iTransaction, flags: Int, inamt: Long = NEX): TricklePaySession
    {
        val domains = TricklePayDomains()
        domains.domainsLoaded = true
        val session = TricklePaySession(domains)
        session.chainSelector = cs
        val uri = Uri.parse("https://faucet.example/tx?host=faucet.example&port=8080&tx=${tx.toHex()}&flags=$flags&inamt=$inamt&topic=faucet&blockchain=nexa")
        session.handleTxAutopay(uri)
        assertNotNull(session.originalTx)
        assertNotNull(session.proposalAnalysis.value)
        return session
    }

    /** Give [wallet] a confirmed coin of [amount] satoshis (a made-up funding tx in an ancient block) */
    private fun fundWallet(wallet: Wallet, amount: Long): Spendable
    {
        val tx = txFor(cs)
        val from = Spendable(cs, NexaTxOutpoint(Hash256(ByteArray(32) { 3 }), 0), amount + 1000)
        tx.add(txInputFor(from), SPENDABLE_UNRESERVED)
        tx.add(NexaTxOutput(cs, amount, wallet.getNewDestination().address!!.outputScript()))
        (wallet as CommonWallet).interestingTx(listOf(tx), Hash256(ByteArray(32) { 4 }), 1L, 1_000_000_000_000L, "test funding")
        val sp = wallet.getTxo(NexaTxOutpoint(tx.idem, 0))
        assertNotNull(sp, "wallet did not record the funding output")
        return sp
    }

    /**
     * The pre-signed giveaway, built as nexaWebTemplate's createCompletableFaucetTx builds it: the faucet's input(s) and its change
     * output, signed with a "first N" sighash covering exactly those, leaving [giveaway] satoshis of input unclaimed.
     */
    private fun completableFaucetTx(faucet: Wallet, giveaway: Long): iTransaction
    {
        val tx = txFor(cs)
        tx.add(NexaTxOutput(cs, giveaway, SatoshiScript(cs, SatoshiScript.Type.TEMPLATE, OP.C0, OP.TMPL_SCRIPT)))
        faucet.txCompleter(tx, 0, TxCompletionFlags.FUND_NATIVE)
        tx.setOutputs(tx.outputs.drop(1).toMutableList())
        assertEquals(1, tx.outputs.size, "the faucet made no change output")
        (faucet as CommonWallet).signTransaction(tx, tx.firstnSighash(tx.inputs.size, tx.outputs.size))
        assertTrue(tx.inputs.all { it.script.size > 0 }, "the faucet did not sign its inputs")
        return tx
    }

    private fun countReserved(wallet: Wallet): Int
    {
        var n = 0
        wallet.forEachUtxo { if (it.isUnspent && it.reserved != 0L) n++; false }
        return n
    }

    @Test
    fun faucetGiveawayIsCompletedIntoThisWallet()
    {
        val account = makeAccount()
        val payout = 5 * KEX
        val session = faucetSession(faucetTx(payout), TDPP_FLAG_NOFUND or TDPP_FLAG_NOPOST or TDPP_FLAG_PARTIAL)
        val pa = session.proposalAnalysis.value!!

        assertNull(pa.completionException, "faucet tx should complete, got ${pa.completionException}")
        assertEquals(account, pa.account)

        // The wallet bound its own address into the payout, and spent nothing of its own
        assertEquals(payout, pa.receivingSats)
        assertEquals(0L, pa.sendingSats)
        assertEquals(0L, pa.myInputSatoshis)

        val tx = session.proposedTx
        assertNotNull(tx)
        assertEquals(0, tx.inputs.size, "the wallet must not fund a NOFUND request")
        assertEquals(1, tx.outputs.size)
        assertEquals(payout, tx.outputs[0].amount)
        val dest = tx.outputs[0].script.address
        assertNotNull(dest, "the template output was not bound to an address")
        assertTrue(account.wallet.isWalletAddress(dest), "the payout does not go to this wallet: $dest")

        assertEquals(0, countReserved(account.wallet))
        wallyApp!!.deleteAccount(account)
    }

    /**
     * The faucet's second QR code: a signed tx with more input than output.  Sent with no flags, the claiming wallet must take the
     * surplus by appending an output to itself, without adding inputs or touching the faucet's signatures, and the result is complete.
     */
    @Test
    fun preSignedGiveawayIsCompletedByTakingTheSurplus()
    {
        val faucet = wallyApp!!.newAccount("tpfauctsrc", 0U, "", cs) ?: error("could not create the faucet account")
        fundWallet(faucet.wallet, 100 * KEX)
        val claimer = makeAccount()  // empty, and selected

        val giveaway = 5 * KEX
        val tx = completableFaucetTx(faucet.wallet, giveaway)
        val faucetSigs = tx.inputs.map { it.script.toHex() }
        val faucetChange = tx.outputs[0]
        val faucetChangeScript = faucetChange.script.toHex()
        val faucetChangeAmount = faucetChange.amount

        val session = faucetSession(tx, flags = 0, inamt = tx.inputTotal)
        val pa = session.proposalAnalysis.value!!
        assertNull(pa.completionException, "pre-signed giveaway should complete, got ${pa.completionException}")
        assertEquals(claimer, pa.account)
        assertEquals(0L, pa.myInputSatoshis)

        val done = session.proposedTx
        assertNotNull(done)
        // The faucet's part is untouched
        assertEquals(faucetSigs, done.inputs.map { it.script.toHex() }, "the claimer added inputs or touched the faucet's signatures")
        assertEquals(faucetChangeScript, done.outputs[0].script.toHex())
        assertEquals(faucetChangeAmount, done.outputs[0].amount)
        // ... and the claimer appended exactly one output, to itself, taking the surplus less a modest fee
        assertEquals(2, done.outputs.size)
        val take = done.outputs[1]
        val dest = take.script.address
        assertNotNull(dest)
        assertTrue(claimer.wallet.isWalletAddress(dest), "the surplus does not go to the claimer: $dest")
        assertEquals(take.amount, pa.receivingSats)
        val fee = done.inputTotal - done.outputs.sumOf { it.amount }
        assertTrue(fee in 1..giveaway / 10, "unexpected fee $fee (took ${take.amount} of $giveaway)")
        assertTrue(fee >= done.size, "fee $fee is below 1 sat/byte for a ${done.size} byte tx")

        assertEquals(0, countReserved(claimer.wallet))
        wallyApp!!.deleteAccount(claimer)
        wallyApp!!.deleteAccount(faucet)
    }
}
