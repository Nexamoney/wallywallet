import info.bitcoinunlimited.www.wally.*
import org.nexa.libnexakotlin.*
import org.nexa.assets.AssetInfo
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** TransactionHistory.summaryLine: the one line telling the user how a transaction changes their wallet */
class TxSummaryTest
{
    init { initializeLibNexa() }
    private val cs = ChainSelector.NEXA
    private var savedStrings = arrayOf<String>()

    @BeforeTest
    fun loadEnglish()
    {
        savedStrings = LocaleStrings
        assertTrue(setLocale("en", "US"), "cannot load the English strings")
    }

    @AfterTest
    fun restoreStrings() { LocaleStrings = savedStrings }

    private fun newGroup() = GroupId(cs, Random.nextBytes(32).also { it[31] = (it[31].toInt() and 0xFC).toByte() })
    private val payee = Pay2PubKeyTemplateDestination(cs, UnsecuredSecret(ByteArray(32) { (it + 5).toByte() }), 0).lockingScript()

    private fun out(native: Long, group: GroupId? = null, tokens: Long = 0): iTxOutput =
      NexaTxOutput(cs, native, if (group == null) payee else payee.grouped(group, tokens))

    /** A history in which the wallet receives [received] and spends [spent] */
    private fun history(received: List<iTxOutput>, spent: List<iTxOutput> = listOf()): TransactionHistory
    {
        val tx = txFor(cs)
        for (o in received) tx.add(o)
        val h = TransactionHistory(cs, tx)
        h.incomingIdxes.addAll(received.indices.map { it.toLong() })
        h.incomingAmt = received.sumOf { it.amount }
        h.spentTxos.addAll(spent)
        h.outgoingAmt = spent.sumOf { it.amount }
        return h
    }

    private fun tickers(vararg t: Pair<GroupId, String>): (GroupId) -> AssetInfo? = { gid ->
        t.firstOrNull { it.first == gid }?.let { AssetInfo(gid).apply { ticker = it.second } }
    }

    @Test
    fun compactQuantities()
    {
        assertEquals("0", compactQuantity(0.0))
        assertEquals("0.25", compactQuantity(0.25))
        assertEquals("999", compactQuantity(999.0))
        assertEquals("30K", compactQuantity(30_000.0))
        assertEquals("1.5M", compactQuantity(1_500_000.0))
        assertEquals("100M", compactQuantity(100_000_000.0))
        assertEquals("1M", compactQuantity(999_990.0))  // not "1000K"
        assertEquals("2B", compactQuantity(2_000_000_000.0))
        assertEquals("1500B", compactQuantity(1.5e12))
    }

    @Test
    fun coinOnly()
    {
        assertEquals("+100M Nexa", history(listOf(out(100_000_000L * SATperNEX))).summaryLine())
        assertEquals("-1.5K Nexa", history(listOf(), listOf(out(1_500L * SATperNEX))).summaryLine())
        assertEquals("+100000000 Nexa", history(listOf(out(100_000_000L * SATperNEX))).summaryLine(succinct = false))
    }

    @Test
    fun coinAndSeveralAssets()
    {
        val a = newGroup(); val b = newGroup(); val c = newGroup()
        val h = history(listOf(out(100_000_000L * SATperNEX), out(546, a, 1), out(546, b, 2), out(546, c, 3)))
        assertEquals("+100M Nexa, +3 assets", h.summaryLine(assetInfo = tickers()))
    }

    @Test
    fun assetsOnlyLeavesOutTheDust()
    {
        // 1 of each of 7 test assets, each output carrying dust: no "Nexa" part
        val groups = (1..7).map { newGroup() }
        assertEquals("+7 assets", history(groups.map { out(546, it, 1) }).summaryLine(assetInfo = tickers()))
        // One received, one sent
        val a = newGroup(); val b = newGroup()
        assertEquals("+1 asset, -1 asset", history(listOf(out(546, a, 1)), listOf(out(546, b, 1))).summaryLine(assetInfo = tickers()))
    }

    @Test
    fun singleAssetByTicker()
    {
        val tok = newGroup()
        // Sending 30K TOK, paying a fee and getting change back: only the asset is said
        val h = history(listOf(out(5_000_000, null)), listOf(out(546, tok, 30_000), out(5_001_000, null)))
        assertEquals("-30K TOK", h.summaryLine(assetInfo = tickers(tok to "TOK")))
        assertEquals("-30000 TOK", h.summaryLine(succinct = false, assetInfo = tickers(tok to "TOK")))
        // Unless the coin changes by more than dust
        val bought = history(listOf(out(546, tok, 5)), listOf(out(2_000_000L * SATperNEX)))
        assertEquals("-2M Nexa, +5 TOK", bought.summaryLine(assetInfo = tickers(tok to "TOK")))
    }

    @Test
    fun notSuccinctNamesEveryAsset()
    {
        val a = newGroup(); val b = newGroup()
        val h = history(listOf(out(546, a, 1)), listOf(out(546, b, 2)))
        assertEquals("+1 AAA, -2 BBB", h.summaryLine(succinct = false, assetInfo = tickers(a to "AAA", b to "BBB")))
    }
}
