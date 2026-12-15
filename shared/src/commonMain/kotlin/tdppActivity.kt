package info.bitcoinunlimited.www.wally

import org.nexa.libnexakotlin.*
import org.nexa.threads.Mutex
import org.nexa.threads.millinow

/*
 * What each TDPP domain (service) has done with this wallet: every transaction made for a domain is annotated with it in the wallet's
 * history (TransactionHistory.relatedTo), so its activity over a period can be tallied, newest first, for its daily, weekly and monthly
 * automatic payment limits and to show the user.
 */

/** The prefix of the TransactionHistory.relatedTo key naming the TDPP domain a transaction was made for (see [TdppDomain.relationKey]) */
const val TDPP_RELATION_PREFIX = "tdpp_"

/**
 * The TransactionHistory.relatedTo key of this domain's transactions: "tdpp_" and its signing address (or, for a domain that has none,
 * its name and topic).  Its value is the request the transaction was made for.
 */
val TdppDomain.relationKey: String
    get() = TDPP_RELATION_PREFIX + addr.ifEmpty { "$domain/$topic" }

const val TDPP_DAY_MS = 24L * 60 * 60 * 1000
const val TDPP_WEEK_MS = 7 * TDPP_DAY_MS
const val TDPP_MONTH_MS = 30 * TDPP_DAY_MS

/** "Reset and Accept" restarts the exceeded periods this long after it is pressed, so that the payment it accepts is not in them */
const val TDPP_RESET_DELAY_SECONDS = 5L

/**
 * Annotates transactions with the TDPP domain they were made for.  A transaction is annotated when it is in the wallet's history; one that
 * is not there yet (it is posted later, or the domain completes it, changing its idem) is remembered, by its idem and by the wallet's coins
 * it spends, and annotated when it appears (see [domainOf]).  The pending ones are kept only while Wally runs.
 */
object TdppTxAnnotator
{
    private val lock = Mutex("tdppAnnotator")
    /** A pending annotation: the relatedTo key and its value (the request) */
    private class Pending(val key: String, val value: String)
    private val byIdem = mutableMapOf<Hash256, Pending>()
    private val byOutpoint = mutableMapOf<String, Pending>()

    /** Annotate [idem] in [wallet]'s history with [key] = [value]: false if it is not there (yet) */
    fun annotate(wallet: Wallet, idem: Hash256, key: String, value: String): Boolean
    {
        val txh = wallet.getTx(idem) ?: return false  // (the cached record, which the wallet saves when it is dirty)
        if (!txh.relatedTo.containsKey(key))
        {
            txh.relatedTo[key] = value.encodeUtf8()
            txh.dirty = true
        }
        return true
    }

    /**
     * [tx] was made for domain [d], for the request [request]: annotate it now if [wallet] has it, and else when it appears.  [inputs] are
     * this wallet's coins that it spends, which recognize it if the domain changes it (completing a partial transaction gives it another idem).
     */
    fun expect(wallet: Wallet, d: TdppDomain, request: String, tx: iTransaction, inputs: Collection<iTxOutpoint> = tx.inputs.mapNotNull { it.spendable.outpoint })
    {
        val p = Pending(d.relationKey, request)
        lock.lock {
            byIdem[tx.idem] = p
            for (op in inputs) byOutpoint[op.toHex()] = p
        }
        if (annotate(wallet, tx.idem, p.key, p.value)) lock.lock { byIdem.remove(tx.idem) }
    }

    /** The relatedTo key a pending annotation gives [txh] (null if none) */
    internal fun pendingKeyOf(txh: TransactionHistory): String? = pendingOf(txh)?.key

    private fun pendingOf(txh: TransactionHistory): Pending? = lock.lock {
        byIdem[txh.tx.idem] ?: txh.tx.inputs.firstNotNullOfOrNull { inp -> inp.spendable.outpoint?.let { byOutpoint[it.toHex()] } }
    }

    internal fun resolved(txh: TransactionHistory)
    {
        lock.lock {
            byIdem.remove(txh.tx.idem)
            for (inp in txh.tx.inputs) inp.spendable.outpoint?.let { byOutpoint.remove(it.toHex()) }
        }
    }

    /** Record in [wallet]'s history the pending annotation of [txh], if it has one */
    fun resolve(wallet: Wallet, txh: TransactionHistory)
    {
        val p = pendingOf(txh) ?: return
        if (annotate(wallet, txh.tx.idem, p.key, p.value)) resolved(txh)
    }

    /** Forget every pending annotation (for tests) */
    fun clear() = lock.lock { byIdem.clear(); byOutpoint.clear() }
}

/** Was [txh] made for [d]?  It is annotated with [d]'s relation key, or a pending annotation ([pendingKey]) gives it that */
fun TransactionHistory.isForTdppDomain(d: TdppDomain, pendingKey: String? = null): Boolean =
  relatedTo.containsKey(d.relationKey) || (pendingKey == d.relationKey)

/** A domain's activity in a period: how the wallet's native coin and assets changed, and how much native coin it paid out */
class TdppActivity
{
    /** The change in the native coin (finest units): received minus paid */
    var native: Long = 0
    /** The change in each asset (token quantities, finest units) */
    val assets: MutableMap<GroupId, Long> = mutableMapOf()
    /** The native coin paid by the domain's transactions that paid out (each one's paid minus received); what the limits count */
    var paid: Long = 0
    /** How many transactions */
    var count: Int = 0

    fun add(txh: TransactionHistory)
    {
        count++
        val change = txh.nativeChange
        native += change
        if (change < 0) paid -= change
        for ((g, q) in txh.assetChanges()) assets[g] = (assets[g] ?: 0L) + q
    }

    /** One line, as [TransactionHistory.summaryLine] (e.g. "-3K Nexa, +2 assets") */
    fun summaryLine(cs: ChainSelector, succinct: Boolean = true): String = flowSummary(cs, native, assets.filterValues { it != 0L }, succinct)
}

/** The periods of a domain's automatic payment limits */
enum class TdppPeriod(val window: Long)
{
    DAY(TDPP_DAY_MS), WEEK(TDPP_WEEK_MS), MONTH(TDPP_MONTH_MS);

    /** When (epoch seconds) the user last reset [d]'s tally for this period (0: never) */
    fun resetOf(d: TdppDomain): Long = when (this) { DAY -> d.resetDay; WEEK -> d.resetWeek; MONTH -> d.resetMonth }

    fun reset(d: TdppDomain, epochSeconds: Long) = when (this) { DAY -> d.resetDay = epochSeconds; WEEK -> d.resetWeek = epochSeconds; MONTH -> d.resetMonth = epochSeconds }

    /** When (epoch milliseconds, before [now]) [d]'s tally for this period starts: the period's start, or ([honorReset]) the last reset if later */
    fun start(d: TdppDomain, now: Long, honorReset: Boolean = true): Long = if (honorReset) maxOf(now - window, resetOf(d) * 1000) else now - window

    /** Its name, e.g. "Day" */
    val title: String get() = i18n(when (this) { DAY -> S.TpActivityDay; WEEK -> S.TpActivityWeek; MONTH -> S.TpActivityMonth })
}

/** A domain's activity in the last day, week and month (rolling: the last 24 hours, 7 days and 30 days, each since its last reset) */
class TdppPeriods(val day: TdppActivity, val week: TdppActivity, val month: TdppActivity)
{
    operator fun get(p: TdppPeriod): TdppActivity = when (p) { TdppPeriod.DAY -> day; TdppPeriod.WEEK -> week; TdppPeriod.MONTH -> month }
}

/**
 * [d]'s activity in the last day, week and month before [now], in [wallets]' histories (by default, every account's): their transactions
 * annotated with [d], newest first, until one is older than every period's start.  With [honorResets] (what the automatic payment limits
 * count), a period starts no earlier than its last reset (see [TdppPeriod.start]); without, this is all of its activity (what the user is
 * shown).  Rejected transactions are not counted.
 */
fun tdppActivity(d: TdppDomain, now: Long = millinow(), wallets: Collection<Wallet> = wallyApp?.accounts?.values?.map { it.wallet } ?: listOf(),
  honorResets: Boolean = true): TdppPeriods
{
    val ret = TdppPeriods(TdppActivity(), TdppActivity(), TdppActivity())
    val starts = TdppPeriod.entries.associateWith { it.start(d, now, honorResets) }
    val oldest = starts.values.min()
    for (w in wallets)
    {
        val toAnnotate = mutableListOf<TransactionHistory>()
        w.forEachTxByDate { txh ->
            if (txh.date < oldest) return@forEachTxByDate true  // newest first: the rest are older
            if (txh.confirmedHeight == Long.MIN_VALUE) return@forEachTxByDate false  // rejected
            val annotated = txh.relatedTo.containsKey(d.relationKey)
            val pending = if (annotated) null else TdppTxAnnotator.pendingKeyOf(txh)
            if (txh.isForTdppDomain(d, pending))
            {
                if (!annotated) toAnnotate.add(txh)
                for ((p, start) in starts) if (txh.date >= start) ret[p].add(txh)
            }
            false
        }
        // Record the pending annotations (not while iterating: that holds the wallet's lock)
        for (txh in toAnnotate) TdppTxAnnotator.resolve(w, txh)
    }
    return ret
}
