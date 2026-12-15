package info.bitcoinunlimited.www.wally

import org.nexa.libnexakotlin.*
import org.nexa.assets.AssetInfo
import org.nexa.assets.tokenAmountString
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * In a summary, a change in the native coin no bigger than this (finest units: 100 NEX) is taken to be dust carrying assets, or the fee:
 * it is left out when assets change.
 */
const val SUMMARY_NATIVE_DUST: Long = 100L * SATperNEX

/** The change in the wallet's native coin balance from this transaction, in finest units (e.g. satoshis) */
val TransactionHistory.nativeChange: Long
    get() = incomingAmt - outgoingAmt

/** The change in the wallet's holding of each asset from this transaction (token quantities, in finest units).  Assets that do not change, and authorities, are left out. */
fun TransactionHistory.assetChanges(): Map<GroupId, Long>
{
    val changes = mutableMapOf<GroupId, Long>()
    fun add(out: iTxOutput, sign: Long)
    {
        val gi = out.script.groupInfo(out.amount) ?: return
        if (gi.isAuthority()) return
        changes[gi.groupId] = (changes[gi.groupId] ?: 0L) + sign * gi.tokenAmount
    }
    for (i in incomingIdxes) tx.outputs.getOrNull(i.toInt())?.let { add(it, 1L) }
    for (out in spentTxos) add(out, -1L)
    return changes.filterValues { it != 0L }
}

/** The name of [cs]'s coin in a summary, e.g. "Nexa" */
fun summaryCoinName(cs: ChainSelector): String = when (cs)
{
    ChainSelector.NEXA -> "Nexa"
    ChainSelector.NEXATESTNET -> "tNexa"
    ChainSelector.NEXAREGTEST -> "rNexa"
    else -> chainToCurrencyCode[cs] ?: ""
}

/** How many finest units (e.g. satoshis) make one of [cs]'s coins */
private fun finestPerCoin(cs: ChainSelector): Long = if (cs.isNexaFamily) SATperNEX else 100_000_000L

/** [v] with at most [decimals] decimal places, and no trailing zeros, e.g. 1.5, 30 */
private fun trimmedDecimal(v: Double, decimals: Int): String
{
    val scale = 10.0.pow(decimals).roundToLong()
    val scaled = (abs(v) * scale).roundToLong()
    val whole = scaled / scale
    val frac = (scaled % scale).toString().padStart(decimals, '0').trimEnd('0')
    return if (frac.isEmpty()) whole.toString() else "$whole.$frac"
}

/** [v] (not negative) shortened with K, M or B (thousand, million, billion), e.g. 30K, 1.5M, 0.25 */
fun compactQuantity(v: Double): String
{
    val suffixes = listOf(1e9 to "B", 1e6 to "M", 1e3 to "K")
    for ((size, suffix) in suffixes)
    {
        if (v >= size)
        {
            // 999,950 is "1M", not "1000K"
            val s = trimmedDecimal(v / size, 1)
            return if ((s == "1000") && (suffix != "B")) compactQuantity(size * 1000.0) else s + suffix
        }
    }
    return trimmedDecimal(v, 2)
}

/** The default way to find an asset's ticker and decimal places: from the app's asset manager */
val appAssetInfo: (GroupId) -> AssetInfo? = { gid -> wallyApp?.assetManager?.assets?.get(gid) }

/**
 * [amt] (finest units, not negative) of asset [gid] with its ticker, e.g. "30K TOK" (succinct: shortened with K, M, B) or "30000 TOK".
 * [assetInfo] finds its ticker and decimal places.
 */
fun assetAmountText(gid: GroupId, amt: Long, succinct: Boolean = true, assetInfo: (GroupId) -> AssetInfo? = appAssetInfo): String
{
    val info = assetInfo(gid)
    val decimals = info?.tokenInfo?.genesisInfo?.decimal_places ?: 0
    val ticker = info?.ticker?.ifBlank { null } ?: info?.tokenInfo?.ticker?.ifBlank { null } ?: info?.name ?: i18n(S.SummaryAssetUnknown)
    val qty = if (succinct) compactQuantity(amt.toDouble() / 10.0.pow(decimals)) else tokenAmountString(amt, decimals)
    return qty + " " + ticker
}

private fun signOf(v: Long): String = if (v > 0) "+" else if (v < 0) "-" else ""

/**
 * One line saying how this transaction changes the wallet: its native coin, then its assets.
 *
 * Succinct (the default), quantities are shortened (K, M, B) and several assets are counted, e.g. "+100M Nexa, +3 assets".  A transaction
 * that changes only one asset names it by ticker, e.g. "-30K TOK".  The native coin is left out if assets change and it changes by no more
 * than [SUMMARY_NATIVE_DUST] (the dust carrying them, or the fee).
 * Not succinct, quantities are exact and every asset is named, e.g. "+100000000 Nexa, +1 TOK, -2 PIX".
 *
 * [assetInfo] finds an asset's ticker and decimal places (by default, from the app's asset manager).
 */
fun TransactionHistory.summaryLine(succinct: Boolean = true, assetInfo: (GroupId) -> AssetInfo? = appAssetInfo): String =
  flowSummary(chainSelector, nativeChange, assetChanges(), succinct, assetInfo)

/**
 * One line saying how the native coin ([native], finest units) and [assets] (token quantities, by asset) of [chainSelector]'s wallet changed:
 * see [TransactionHistory.summaryLine].
 */
fun flowSummary(chainSelector: ChainSelector, native: Long, assets: Map<GroupId, Long>, succinct: Boolean = true, assetInfo: (GroupId) -> AssetInfo? = appAssetInfo): String
{
    val parts = mutableListOf<String>()
    if (assets.isEmpty() || (abs(native) > SUMMARY_NATIVE_DUST))
    {
        val coins = abs(native).toDouble() / finestPerCoin(chainSelector)
        val qty = if (succinct) compactQuantity(coins) else trimmedDecimal(coins, 2)
        parts.add(signOf(native) + qty + " " + summaryCoinName(chainSelector))
    }

    fun named(gid: GroupId, amt: Long): String = signOf(amt) + assetAmountText(gid, abs(amt), succinct, assetInfo)

    if (!succinct || (assets.size == 1)) for ((gid, amt) in assets) parts.add(named(gid, amt))
    else if (assets.isNotEmpty())
    {
        val received = assets.count { it.value > 0 }
        val sent = assets.count { it.value < 0 }
        fun count(n: Int) = i18n(if (n == 1) S.SummaryOneAsset else S.SummaryAssets) % mapOf("num" to n.toString())
        if (received > 0) parts.add("+" + count(received))
        if (sent > 0) parts.add("-" + count(sent))
    }
    return parts.joinToString(", ")
}

/**
 * A history record of [tx] as this wallet sees it (what it spends and receives), for a transaction that is not (yet) in its history, e.g.
 * one it has just signed for a site.
 */
fun Wallet.historyOf(tx: iTransaction): TransactionHistory
{
    val h = TransactionHistory(chainSelector, tx)
    for ((i, out) in tx.outputs.withIndex())
    {
        val a = out.script.address ?: continue
        if (isWalletAddress(a))
        {
            h.incomingAmt += out.amount
            h.incomingIdxes.add(i.toLong())
        }
    }
    for ((i, inp) in tx.inputs.withIndex())
    {
        val sp = inp.spendable
        val a = sp.address ?: continue
        if (isWalletAddress(a) && (sp.amount >= 0))
        {
            h.outgoingAmt += sp.amount
            h.outgoingIdxes.add(i.toLong())
            h.spentTxos.add(sp.prevout)
        }
    }
    return h
}
