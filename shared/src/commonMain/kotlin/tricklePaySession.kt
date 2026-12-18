package info.bitcoinunlimited.www.wally

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.Json
import kotlin.random.Random
import org.nexa.libnexakotlin.*
import org.nexa.nexacli.*
import org.nexa.libnexakotlin.simpleapi.NexaScript
import org.nexa.libnexakotlin.contracts.TimeLockVaultDestination
import org.nexa.nexacli.*
import com.eygraber.uri.*
import info.bitcoinunlimited.www.wally.ui.*
import info.bitcoinunlimited.www.wally.ui.views.AccountPill
import info.bitcoinunlimited.www.wally.ui.views.AssetViewModel
import io.ktor.http.Url
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.io.IOException
import kotlinx.serialization.Serializable
import org.nexa.assets.AssetInfo
import org.nexa.assets.AssetPerAccount
import org.nexa.assets.cachedNftDataFile
import org.nexa.threads.Mutex
import org.nexa.threads.millisleep
import kotlin.concurrent.Volatile

private val LogIt = GetLog("BU.wally.tpsess")

val TDPP_DEFAULT_PROTOCOL = "http"

const val TDPP_FLAG_FUND_GROUPS = 16

@Serializable data class TricklePaySendToReply(val resultCode:Int, val txid:String, val txidem: String, val tx: String, val error: String)

// Must be top level for the serializer to handle it
//@Keep
@Serializable
data class TricklePayAssetInfo(val outpointHash: String, val amt: Long, val prevout: String, val proof: String? = null)

//@Keep
@Serializable
data class TricklePayAssetList(val assets: List<TricklePayAssetInfo>)

// Structured data type to make it cleaner to return tx analysis data from the analysis function.
// otherInputSatoshis: BCH being brought into this transaction by other participants
data class TxAnalysisResults(
  val account : Account,
  val receivingSats: Long,  // I am receiving this amount of satoshis (NOT the net amount: use receivingSats - myInputSatoshis to determine that)
  val sendingSats: Long,
  val receivingTokenTypes: Long,
  val sendingTokenTypes: Long,
  val imSpendingTokenTypes: Long,  // The tx spends this number of token TYPES currently controlled by this wallet
  val otherInputSatoshis: Long?,  // If this is null, I'm not funding this tx (its likely a partial tx)
  val myInputSatoshis: Long,

  val myInputTokenInfo: Map<GroupId, Long>,  // This wallet inputting these tokens into this transaction
  val sendingTokenInfo: Map<GroupId, Long>,  // This wallet is sending these tokens to another wallet
  val receivingTokenInfo: Map<GroupId, Long>,  // This wallet is receiving these tokens
  val myNetTokenInfo: Map<GroupId, Long>,  // If < 0 this wallet is spending these tokens.  If > 0 this wallet is receiving tokens.  If == 0 (verses undefined) the wallet presented (sent to itself) the token type
  val assetViewModel: AssetViewModel,
  val completionException: Exception?,
  val foreignUnsignedInputs: List<Int> = listOf(),  // inputs that are not ours and lack signatures (when completion failed)
  val reservedCoinsWouldHelp: Boolean = false,  // completion failed for lack of funds, but would succeed using coins reserved by an earlier, never completed request from the same site
  val reservedCoinsIncludeTokens: Boolean = false  // some of those reserved coins carry tokens, so offering them is offering tokens
)
{
    /** Completion failed only because the wallet cannot (currently) supply enough coins or tokens.  Such a failure may resolve itself
     * as the wallet syncs, so the permission screen keeps re-checking it. */
    val isInsufficientFunds: Boolean
        get() = completionException is WalletNotEnoughBalanceException || completionException is WalletNotEnoughTokenBalanceException
}

/** How often the special transaction permission screen re-checks a proposal that could not be completed, when no wallet change event arrives */
const val TDPP_RECHECK_INTERVAL_MS = 5_000L

/** While a domain's asset control proof waits for a blockchain node to check it against: how long between looks, and how many looks */
const val PROOF_NODE_WAIT_MILLIS = 5_000L
const val PROOF_NODE_WAIT_TRIES = 30

private val tdppSessionCounter = atomic(0)

/** Summary of the coins a wallet could put into a transaction right now.  Used to skip pointless re-analysis of a proposal: if nothing
 * that could be spent has changed since the last failed attempt, the attempt would fail the same way. */
private data class SpendableFingerprint(val freeNative: Long, val freeTokens: Map<GroupId, Long>, val utxoCount: Int, val reservedByPartials: Int)


/* Information about payment delegations that have been accepted by the user
* To be stored/retrieved */
enum class TdppAction(val v: Byte)
{
    DENY(0),
    ASK(1),
    ACCEPT(2);

    companion object
    {
        fun of(v: Byte): TdppAction
        {
            return when (v)
            {
                DENY.v -> DENY
                ASK.v -> ASK
                ACCEPT.v -> ACCEPT
                else -> throw DeserializationException("Deserialization error in Trickle Pay data")
            }
        }
    }

    operator fun inc(): TdppAction
    {
        if (this == DENY) return ASK
        if (this == ASK) return ACCEPT
        if (this == ACCEPT) return DENY
        else return ASK
    }

    override fun toString(): String
    {
        if (this == DENY) return i18n(S.deny)
        if (this == ASK) return i18n(S.ask)
        if (this == ACCEPT) return i18n(S.accept)
        return ""
    }
}

data class TdppDomain(
  @cli(Display.Simple, "Address of entity") var domain: String,
  @cli(Display.Simple, "Topic") var topic: String,
  @cli(Display.Simple, "Signing address") var addr: String,
  @cli(Display.Simple, "Currency") var uoa: String,
  // These are stored in the finest unit of the unit of account of the currency, i.e. Satoshis or cents.
  // But OFC they should be displayed in a more reasonable unit
  @cli(Display.Simple, "Maximum automatic payment") var maxper: Long,
  @cli(Display.Simple, "Maximum automatic per day") var maxday: Long,
  @cli(Display.Simple, "Maximum automatic per week") var maxweek: Long,
  @cli(Display.Simple, "Maximum automatic per month") var maxmonth: Long,
  var descper: String,
  var descday: String,
  var descweek: String,
  var descmonth: String,
  @cli(Display.Simple, "enable/disable all automatic payments to this entity") var automaticEnabled: Boolean,
  @cli(Display.Simple, "Single payment address") var mainPayAddress: String,
  @cli(Display.Simple, "Last payment address") var lastPayAddress: String,
  @cli(Display.Simple, "Associated account") var accountName: String,

) : BCHserializable
{
    @cli(Display.Simple, "Maximum automatic payment exeeded action")
    var maxperExceeded: TdppAction = TdppAction.ASK

    @cli(Display.Simple, "Maximum automatic payment per day exeeded action")
    var maxdayExceeded: TdppAction = TdppAction.ASK

    @cli(Display.Simple, "Maximum automatic payment per week exeeded action")
    var maxweekExceeded: TdppAction = TdppAction.ASK

    @cli(Display.Simple, "Maximum automatic payment per month exeeded action")
    var maxmonthExceeded: TdppAction = TdppAction.ASK

    /** Sharing ownership records of assets that are not this domain's own (see [ownAssetInfo]) */
    @cli(Display.Simple, "Asset information query (other assets)")
    var assetInfo: TdppAction = TdppAction.ASK

    /** Sharing ownership records of this domain's own assets: those of the groups it has proven it controls ([controlledGroups]) */
    @cli(Display.Simple, "Asset information query (this domain's own assets)")
    var ownAssetInfo: TdppAction = TdppAction.ACCEPT

    /** The challenge this wallet gave the domain when it registered (spec dpp.md, Registration Response); "" if none */
    var domainchal: String = ""

    /** The groups this domain has proven it controls (spec dpp.md, Asset Control Proof) */
    var controlledGroups: List<ControlledGroup> = listOf()

    /** Is [asset] one of this domain's own (proven) assets? */
    fun ownsAsset(asset: GroupId): Boolean = controlledGroups.covers(asset)

    @cli(Display.Simple, "Balance information query")
    var balanceInfo: TdppAction = TdppAction.ASK

    /** Tell the user (a notification) whenever a request from this domain is accepted without asking them */
    @cli(Display.Simple, "Notify on auto-accepted requests")
    var notifyAutoAccept: Boolean = true

    /**
     * When (epoch seconds) the user last reset the daily, weekly and monthly automatic payment tallies ("accept & reset"): a period's
     * tally counts nothing before its reset (see tdppActivity).  0: never reset.
     */
    var resetDay: Long = 0
    var resetWeek: Long = 0
    var resetMonth: Long = 0

    constructor(uri: Uri) : this("", "", "", "", -1, -1, -1, -1, "", "", "", "", false,"","","")
    {
        load(uri)
    }

    // This is the implicit registration constructor -- it does not authorize any automatic payments (they are disabled).  Its limits are
    // blank (-1: not used), as a registration's limits are when it names none, so that a registration of it later does not leave 0s in the
    // limits it does not name.
    constructor(_domain: String, _topic: String) : this(_domain, _topic, "", "", -1, -1, -1, -1, "", "", "", "", false, "","","")
    {
    }

    constructor(stream: BCHserialized) : this("", "", "", "", -1, -1, -1, -1, "", "", "", "", false,"","","")
    {
        BCHdeserialize(stream)
    }

    /** Deserialize as stored by TricklePayDomains version [ver] (1: before the asset control fields, 2: before notifyAutoAccept, 3: before
     * the period resets) */
    constructor(stream: BCHserialized, ver: Int) : this("", "", "", "", -1, -1, -1, -1, "", "", "", "", false,"","","")
    {
        BCHdeserialize(stream)
        if (ver >= 2) deserializeAssetControl(stream)
        if (ver >= 3) notifyAutoAccept = stream.deboolean()
        if (ver >= 4)
        {
            resetDay = stream.deint64()
            resetWeek = stream.deint64()
            resetMonth = stream.deint64()
        }
    }

    override fun BCHserialize(format: SerializationType): BCHserialized //!< Serializer
    {
        return BCHserialized(format).add(domain).add(topic).add(addr).add(uoa)
          .addInt64(maxper).addInt64(maxday).addInt64(maxweek).addInt64( maxmonth)
          .add(descper).add(descday).add(descweek).add(descmonth)
          .add(automaticEnabled).add(maxperExceeded.v).add(maxdayExceeded.v).add(maxweekExceeded.v).add(maxmonthExceeded.v)
          .add(assetInfo.v).add(balanceInfo.v)
          .add(mainPayAddress).add(lastPayAddress).add(accountName)
    }

    /** The fields after the version 1 ones (see [serializeAssetControl]), then notifyAutoAccept (version 3), then the period resets (4) */
    fun BCHserializeAll(format: SerializationType): BCHserialized = serializeAssetControl(BCHserialize(format)).add(notifyAutoAccept)
      .addInt64(resetDay).addInt64(resetWeek).addInt64(resetMonth)

    private fun serializeAssetControl(ser: BCHserialized): BCHserialized
    {
        ser.add(ownAssetInfo.v).add(domainchal).addInt32(controlledGroups.size)
        for (c in controlledGroups) ser.add(c.group.toString()).add(c.subgroups)
        return ser
    }

    private fun deserializeAssetControl(stream: BCHserialized)
    {
        ownAssetInfo = TdppAction.of(stream.debyte())
        domainchal = stream.deString()
        val n = stream.deint32()
        val groups = mutableListOf<ControlledGroup>()
        for (i in 0 until n)
        {
            val g = stream.deString()
            val sub = stream.deboolean()
            try { groups.add(ControlledGroup(GroupId(g), sub)) } catch (_: Exception) { }  // a blockchain this build does not know
        }
        controlledGroups = groups
    }

    override fun BCHdeserialize(stream: BCHserialized): BCHserialized //!< Deserializer
    {
        domain = stream.deString()
        topic = stream.deString()
        addr = stream.deString()
        uoa = stream.deString()

        maxper = stream.deint64()
        maxday = stream.deint64()
        maxweek = stream.deint64()
        maxmonth = stream.deint64()

        descper = stream.deString()
        descday = stream.deString()
        descweek = stream.deString()
        descmonth = stream.deString()

        automaticEnabled = stream.deboolean()

        maxperExceeded = TdppAction.of(stream.debyte())
        maxdayExceeded = TdppAction.of(stream.debyte())
        maxweekExceeded = TdppAction.of(stream.debyte())
        maxmonthExceeded = TdppAction.of(stream.debyte())

        assetInfo = TdppAction.of(stream.debyte())
        balanceInfo = TdppAction.of(stream.debyte())

        mainPayAddress = stream.deString()
        lastPayAddress = stream.deString()
        accountName = stream.deString()

        return stream
    }

    fun getParam(u: Uri, amtP: String, descP: String): Pair<Long, String>
    {
        val amount: Long = u.getQueryParameter(amtP).let {
            if (it == null) -1
            else it.toLong()
        }
        val desc: String = u.getQueryParameter(descP) ?: ""
        return Pair(amount, desc)
    }

    /* pick the bigger of what I've chosen and what is requested by the URI */
    fun merge(uri: Uri)
    {
        domain = uri.host ?: throw NotUriException()
        topic = uri.getQueryParameter("topic") ?: ""
        addr = uri.getQueryParameter("addr") ?: ""
        getParam(uri, "maxper", "descper").let { if (maxper < it.first) maxper = it.first; descper = it.second }
        getParam(uri, "maxday", "descday").let { if (maxday < it.first) maxday = it.first; descday = it.second }
        getParam(uri, "maxweek", "descweek").let { if (maxweek < it.first) maxweek = it.first; descweek = it.second }
        getParam(uri, "maxmonth", "descmonth").let { if (maxmonth < it.first) maxmonth = it.first; descmonth = it.second }
    }

    /** An independent copy of this domain, with every field (as stored) */
    fun copyOf(): TdppDomain = TdppDomain(BCHserialized(BCHserializeAll(SerializationType.DISK).toByteArray(), SerializationType.DISK), TDPP_DOMAINS_SER_VERSION.toInt())

    /**
     * A registration request ([uri]) for this domain, which this wallet already has.  A registration never lowers what the user allows:
     * each payment limit it names becomes the greater of the current one and the one it proposes (with the proposal's description, if it
     * raises it).  A current limit that is not set (blank, -1, or 0) is raised to any proposed one.  Its signing address is taken; everything
     * else is kept as it is now.  Returns the limits it raised (by their parameter name, e.g. "maxper"), each with its value before.  None:
     * the domain already allows all that the registration asks for.
     */
    fun applyRegistration(uri: Uri): Map<String, Long>
    {
        uri.getQueryParameter("addr")?.let { addr = it }
        val raised = mutableMapOf<String, Long>()
        fun limit(amtP: String, descP: String, cur: Long, setAmt: (Long) -> Unit, setDesc: (String) -> Unit)
        {
            val proposed = uri.getQueryParameter(amtP)?.toLongOrNull() ?: return
            if (proposed <= cur) return
            raised[amtP] = cur
            setAmt(proposed)
            uri.getQueryParameter(descP)?.let(setDesc)
        }
        limit("maxper", "descper", maxper, { maxper = it }, { descper = it })
        limit("maxday", "descday", maxday, { maxday = it }, { descday = it })
        limit("maxweek", "descweek", maxweek, { maxweek = it }, { descweek = it })
        limit("maxmonth", "descmonth", maxmonth, { maxmonth = it }, { descmonth = it })
        return raised
    }

    fun load(uri: Uri)
    {
        domain = uri.host ?: throw NotUriException()
        topic = uri.getQueryParameter("topic") ?: ""
        addr = uri.getQueryParameter("addr") ?: ""
        getParam(uri, "maxper", "descper").let { maxper = it.first; descper = it.second }
        getParam(uri, "maxday", "descday").let { maxday = it.first; descday = it.second }
        getParam(uri, "maxweek", "descweek").let { maxweek = it.first; descweek = it.second }
        getParam(uri, "maxmonth", "descmonth").let { maxmonth = it.first; descmonth = it.second }
    }
}

/** The version of TricklePayDomains' (and so TdppDomain's) stored form: see TricklePayDomains.SER_VERSION */
const val TDPP_DOMAINS_SER_VERSION: Byte = 4

/** The one process-wide handle to the "wallyData" database.  Every [TricklePayDomains] (one per CommonApp, and many tests
 * make their own) used to open a private handle that was never closed: 2 fds each (db + wal), which on iOS ran the test
 * process past FD_SETSIZE and crashed ktor-network's select()-based selector. */
private val wallyDataDbLock = Mutex()
private var wallyDataDbShared: KvpDatabase? = null
fun wallyDataDb(): KvpDatabase? = wallyDataDbLock.lock {
    wallyDataDbShared ?: openKvpDB("wallyData").also { wallyDataDbShared = it }
}

class TricklePayDomains()
{
    /** 2: each domain also has its asset control fields (TdppDomain.BCHserializeAll).  3: and notifyAutoAccept.  4: and the period resets */
    val SER_VERSION: Byte = TDPP_DOMAINS_SER_VERSION

    val dataLock = Mutex()

    var db: KvpDatabase? = null

    fun domainKey(host: String, topic: String? = null): String = host + "/" + (topic ?: "")
    var domains: MutableStateFlow<Map<String, TdppDomain>> = MutableStateFlow(mapOf())
    var domainsLoaded: Boolean = false

    val size:Int
        get() = domains.value.size

    fun insert(d: TdppDomain)
    {
        dataLock.lock {
            readStoreIfNeeded()
            val key = domainKey(d.domain, d.topic)
            val tmp = domains.value.toMutableMap()
            val replaced = tmp[key]
            // A StateFlow ignores a value equal to its current one, and TdppDomain equality is only its constructor fields (not, e.g.,
            // domainchal).  So to replace an equal but different record, it must first be removed.
            if ((replaced != null) && (replaced !== d) && (replaced == d)) domains.value = tmp.filterKeys { it != key }
            tmp[key] = d
            domains.value = tmp
        }
        save()
    }

    fun remove(d: TdppDomain)
    {
        dataLock.lock {
            readStoreIfNeeded()
            val tmp = domains.value.toMutableMap()
            tmp.remove(domainKey(d.domain, d.topic))
            domains.value = tmp
        }
        save()
    }

    fun clear()
    {
        dataLock.lock {
            readStoreIfNeeded()
            domains.value = mapOf()
        }
        save()
    }

    /** Load domain if it exists or create it */
    fun loadCreateDomain(host: String, topic:String): TdppDomain
    {
        return dataLock.lock {
            readStoreIfNeeded()
            var d = domains.value[domainKey(host, topic)]
            if (d == null)
            {
                d = TdppDomain(host, topic)
                val tmp = domains.value.toMutableMap()
                tmp[domainKey(host, topic)] = d
                domains.value = tmp
                save()
            }
            d
        }
    }

    /** Load domain if it exists or create it */
    fun loadDomain(host: String, topic:String): TdppDomain?
    {
        return dataLock.lock {
            readStoreIfNeeded()
            domains.value[domainKey(host, topic)]
        }
    }

    fun load()
    {
        dataLock.lock { readStoreIfNeeded() }
    }

    private fun readStoreIfNeeded()
    {
        if (domainsLoaded) return
        domainsLoaded = true
        if (db == null)
        {
            db = wallyDataDb()
        }

        db?.let {
            try
            {
                val ser = it.get("tdppDomains")
                if (ser.size != 0) // No data saved
                {
                    val bchser = BCHserialized(ser, SerializationType.DISK)
                    val ver = bchser.debytes(1)[0]
                    if ((ver >= 1.toByte()) && (ver <= SER_VERSION))
                    {
                        domains.value = bchser.demap({ it.deString() }, { TdppDomain(it, ver.toInt()) }) + domains.value
                    }
                }
            } catch (e: DataMissingException)
            {
                LogIt.info(sourceLoc() + "Note that no TDPP domains are registered (this is expected if the user has not registered with any services)")
            } catch (e: Exception)
            {
                logThreadException(e, "TDPP domain data corruption (or updated)", sourceLoc())
            }
        }
    }

    fun save()
    {
        laterJob {
            dataLock.lock {
                if (domainsLoaded)  // If we save the domains before we load them, we'll erase them!
                {
                    val ser = BCHserialized.uint8(SER_VERSION)
                    ser.add(BCHserialized.map(domains.value,
                      {
                          BCHserialized(SerializationType.DISK).add(it)
                      },
                      {
                          it.BCHserializeAll(SerializationType.DISK)
                      }, SerializationType.DISK))
                    db?.set("tdppDomains", ser.toByteArray())
                }
            }
        }
    }
}

/** The group (or subgroup) that an asset filter names: its first push, if that is a group id; null if it names none */
fun filterGroup(filter: SatoshiScript): GroupId? = try
{
    filter.parsed().firstOrNull()?.let { OP.parse(it).data }?.takeIf { it.size >= 32 }?.let { GroupId(filter.chainSelector, it) }
}
catch (_: Exception) { null }

fun makeChallengeTx(sp: Spendable, challengerId: ByteArray, chalby: ByteArray): iTransaction?
{
    if (chalby.size < 8 || chalby.size > 64) return null
    val rb = Random.nextBytes(chalby.size)
    val moddedChal = ByteArray(chalby.size * 2)
    for (i in 0 until chalby.size)
    {
        moddedChal[i * 2] = rb[i]
        moddedChal[(i * 2) + 1] = chalby[i]
    }
    val cs = sp.chainSelector
    val tx = txFor(cs)
    tx.add(txInputFor(sp), SPENDABLE_UNRESERVED)  // We are just proving we CAN spend, so we do NOT want to reserve this UTXO
    tx.add(txOutputFor(cs, 0, SatoshiScript(cs, SatoshiScript.Type.SATOSCRIPT, OP.RETURN, OP.push(challengerId), OP.push(moddedChal))))
    (tx as NexaTransaction).version = OWNERSHIP_CHALLENGE_VERSION_MASK
    signTransaction(tx)
    return tx
}

/**
 * The proof that a token's invocation passes (spec tokens/nft.md, Invocation Rules): a challenge transaction from [appHost] (the appuri's host)
 * whose challenge is the hash of the block [wallet] has synced to (in its serialized byte order), spending a UTXO of [groupId] that
 * [wallet] holds (not an authority).  Null if the wallet holds none, or knows no block.
 */
fun tokenInvocationProof(wallet: Wallet, groupId: GroupId, appHost: String): iTransaction?
{
    // The block the wallet has synced to: the most recent one it knows of (as serialized bytes)
    val tip = wallet.syncedHash.takeIf { it.size == 32 } ?: return null
    var token: Spendable? = null
    wallet.forEachUtxo { sp ->
        val gi = sp.priorOutScript.groupInfo(sp.amount)
        if ((gi != null) && (gi.groupId == groupId) && !gi.isAuthority() && (gi.tokenAmount > 0))
        {
            token = sp
            true
        }
        else false
    }
    return makeChallengeTx(token ?: return null, appHost.encodeToByteArray(), tip)
}

/** Is [uri] a wallet connection (spec dpp.md, Wallet Connection), without its cookie: what a token's appconnect must be (spec tokens/nft.md) */
fun isTokenAppConnection(uri: String): Boolean = try
{
    val u = Uri.parse(uri)
    (u.scheme?.lowercase() == TDPP_URI_SCHEME) && (u.host != null) && (u.path == "/lp")
}
catch (_: Exception) { false }

private const val COOKIE_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

/** A new cookie for a token's app connection (spec tokens/nft.md, App Connection): 16 random letters and digits */
fun newTokenAppCookie(): String = CharArray(16) { COOKIE_CHARS[Random.nextInt(COOKIE_CHARS.length)] }.concatToString()

/** The token's appconnect URI [appconnect] with the connection's cookie [cookie] (replacing any cookie it has) */
fun tokenAppConnectUri(appconnect: String, cookie: String): String
{
    val base = appconnect.substringBefore('#')
    val query = base.substringAfter('?', "").split('&').filter { it.isNotEmpty() && (it.substringBefore('=') != "cookie") }
    return base.substringBefore('?') + "?" + (query + "cookie=$cookie").joinToString("&")
}

/**
 * The asset filters (hex) of an asset information request (spec dpp.md): "af", and "af0", "af1", ... (numbered from 0, ending at the first
 * missing number, like addrN).  A signed request cannot repeat a key, so several filters are numbered; a repeated "af" is still read.
 */
/** The values of [uri]'s field [name] and of its numbered forms (name0, name1, ..., stopping at the first missing number), not blank */
/** The share request's info value that asks for NFT data files (spec dpp.md, NFT Data File Request) */
const val NFT_DATA_INFO = "nftdata"
/** The NFT Data File Request's token id parameter (gid, and gid0, gid1, ...), also the parameter that names the file in each reply */
const val NFT_DATA_GROUP_PARAM = "gid"
/** The resultcode of an NFT Data File Request that the wallet does not support (e.g. over an Android intent) */
const val NFT_DATA_UNSUPPORTED = 405

/** The reply to an NFT Data File Request [req] that says this wallet does not support it over this carrier: resultcode 405 */
fun nftDataUnsupportedReply(req: Uri): String
{
    val rproto = req.getQueryParameter("rproto") ?: "http"
    val cookie = req.getQueryParameter("cookie")?.let { "&cookie=" + it.encodeURLParameter() } ?: ""
    return "$rproto://${req.authority}/_share?info=$NFT_DATA_INFO$cookie&resultcode=$NFT_DATA_UNSUPPORTED"
}

fun indexedParameters(uri: Uri, name: String): List<String>
{
    val ret = uri.getQueryParameters(name).toMutableList()
    var n = 0
    while (true)
    {
        val f = uri.getQueryParameter("$name$n") ?: break
        ret.add(f)
        n++
    }
    return ret.filter { it.isNotBlank() }
}

fun assetFilterParameters(uri: Uri): List<String>
{
    val ret = uri.getQueryParameters("af").toMutableList()
    var n = 0
    while (true)
    {
        val f = uri.getQueryParameter("af$n") ?: break
        ret.add(f)
        n++
    }
    return ret.filter { it.isNotBlank() }
}

@OptIn(ExperimentalUnsignedTypes::class)
fun VerifyTdppSignature(uri: Uri, addressParam:String? = null): Boolean?
{
    val addressStr = if ((addressParam==null) || (addressParam=="")) uri.getQueryParameter("addr") else addressParam
    if (addressStr == null) return null
    val sig = uri.getQueryParameter("sig")
    if (sig == null) return null

    // recast the URI into one with the parameters in the proper order, and no sig
    val suri = Uri.Builder()
    suri.scheme(uri.scheme)
    suri.encodedAuthority(uri.authority)
    suri.path(uri.path)
    val orderedParams = uri.queryMap().keys.toList().sorted()
    val queryParam = mutableListOf<String>()
    for (p in orderedParams)
    {
        if (p == "sig") continue
        val tmp = uri.getQueryParameter(p)
        if (tmp == null) continue
        val tmp2 = tmp.urlEncode()
        queryParam.add(p + "=" + tmp2)
        // this does normal URL encoding (e.g. %20 for space) not form encoding (e.g. + for space).  But we need form encoding
        //suri.appendQueryParameter(p, uri.getQueryParameter(p))
    }
    suri.encodedQuery(queryParam.joinToString("&"))

    val verifyThis = suri.build().toString()

    val pa = PayAddress(addressStr)

    LogIt.info("verification for: " + verifyThis + " Address: " + addressStr)
    LogIt.info("Message hex: " + verifyThis.toByteArray().toHex())
    LogIt.info("Raw Address: " + pa.data.toHex())
    val sigBytes = try
    {
        Codec.decode64(sig)
    } catch (e: IllegalStateException)
    {
        LogIt.info("Verification failed for: " + verifyThis + " Address: " + addressStr + " Cannot decode64 sig.")
        return false
    }
    LogIt.info("Sig: " + sigBytes.toHex())
    val result = libnexa.verifyMessage(verifyThis.toByteArray(), pa.data, sigBytes)
    if (result == null || result.size == 0)
    {
        LogIt.info("verification failed for: " + verifyThis + " Address: " + addressStr)
        return false
    }
    LogIt.info("verification good for: " + verifyThis + " Address: " + addressStr)
    return true
}

/** A change to a domain's settings that removes one reason a request was not paid automatically (see TricklePaySession.askFixes) */
sealed class TdppAskFix
{
    /** Turn automatic payments on */
    object EnableAutomatic : TdppAskFix()
    /** Raise the per-request maximum to [to] (finest units), what the request spends */
    class RaiseMaxPer(val to: Long) : TdppAskFix()
    /** Raise [period]'s maximum to [to] (finest units), what the period's spending would be with the request */
    class RaisePeriodMax(val period: TdppPeriod, val to: Long) : TdppAskFix()
}

class TricklePaySession(val tpDomains: TricklePayDomains, val whenDone: ((String, String, Boolean?)->Unit)?= null)
{
    var accepted: Boolean = false  // did the user accept this payment request
    var newDomain: Boolean = false // was a domain created during this session?
    var editDomain: Boolean = false // user just wants to look at and edit this domain (no changes are coming from the outside!)
    var proposalUrl: Uri? = null
    var host: String? = null
    var port: Int = 80
    var topic: String? = null
    var sigOk: Boolean? = null  // null means no sig was supplied
    var cookie: String? = null
    var reason: String? = null
    var rproto: String? = null
    var chainSelector: ChainSelector? = null
    var proposedDestinations: List<Pair<PayAddress, Long>>? = null
    val askReasons = mutableListOf<String>()
    /** Why this request was denied without asking the user, when it was (see tdppRejected) */
    var denyReason: String? = null
    /** The transaction this session's request was accepted with (signed and sent or returned), and the wallet that did it */
    var acceptedTx: Pair<Wallet, iTransaction>? = null

    /** The periods whose automatic payment limit this request exceeds (see [determineAction]): "accept & reset" resets them */
    val exceededPeriods = mutableSetOf<TdppPeriod>()

    /** For those of [askReasons] that a change of the domain's settings would remove, that change (by the reason's text) */
    val askFixes = mutableMapOf<String, TdppAskFix>()

    /**
     * Make the change [fix] to this session's domain (see [askFixes]), and save it.  It affects later requests; this one is still the
     * user's to accept or deny.  It does not change [exceededPeriods]: "Reset and Accept" (which resets the tallies of those periods) is
     * separate, and stays as it was.
     */
    fun applyAskFix(fix: TdppAskFix)
    {
        val d = domain ?: return
        when (fix)
        {
            is TdppAskFix.EnableAutomatic -> d.automaticEnabled = true
            is TdppAskFix.RaiseMaxPer -> d.maxper = maxOf(d.maxper, fix.to)
            is TdppAskFix.RaisePeriodMax ->
            {
                when (fix.period)
                {
                    TdppPeriod.DAY -> d.maxday = maxOf(d.maxday, fix.to)
                    TdppPeriod.WEEK -> d.maxweek = maxOf(d.maxweek, fix.to)
                    TdppPeriod.MONTH -> d.maxmonth = maxOf(d.maxmonth, fix.to)
                }
            }
        }
        tpDomains.insert(d)
    }

    /** [amt] (finest units) as the relevant account shows it, e.g. "3,000.00 tNEX" (just the number if there is no account) */
    private fun limitAmount(amt: Long): String = try { tdppAmount(this, amt) } catch (e: Exception) { amt.toString() }

    /**
     * The user reset the tallies of the periods whose limits this request exceeded ([exceededPeriods]), to accept it: they restart
     * [afterSeconds] from now.  So this request's payment, dated when it is sent (a wallet does not re-date its own transactions when they
     * confirm), is the last one of the old periods, and is not counted in the new ones.  The other periods are not reset.
     */
    fun resetExceededPeriods(afterSeconds: Long = 0)
    {
        val d = domain ?: return
        if (exceededPeriods.isEmpty()) return
        val at = org.nexa.threads.millinow() / 1000 + afterSeconds
        for (p in exceededPeriods) p.reset(d, at)
        tpDomains.insert(d)
    }

    /** The wallets whose histories the domain's daily, weekly and monthly limits count (every account's; tests may change this) */
    var activityWallets: () -> Collection<Wallet> = { wallyApp?.accounts?.values?.map { it.wallet } ?: listOf() }

    var tflags: Int = 0  // tx flags
    var inputSatoshis: Long = 0  // satoshis being supplied by inputs in this tx
    var originalTx: iTransaction? = null  // The original (unsigned) transaction coming from the TDPP request
    @Volatile var proposedTx: iTransaction? = null
    var proposalAnalysis: MutableStateFlow<TxAnalysisResults?> = MutableStateFlow(null)
    var assetInfoList:TricklePayAssetList? = null

    var totalNexaSpent: Long = 0  // How much does this proposal spend in nexa satoshis
    /** The assets a "/sendto" request sends and how many of each (its addresses can carry tokens), for the permission screen to show */
    val sendToAssets = AssetViewModel(false)

    /** The "/sendto" request is "editable": the user chooses every quantity (spec: dpp.md, Pay To Address Request) */
    var sendToEditable: Boolean = false
    /** The outputs of the "/sendto" request, holding the quantities to send (as requested, or as the user edited them) */
    var sendToLines: List<SendToLine> = listOf()

    // ---- Re-analysis of a special transaction proposal that could not be completed (see reanalyze) ----
    // Everything automatic is gated on originalTx != null, i.e. on the proposal having come from an actual TDPP request.
    val sessionId: Int = tdppSessionCounter.incrementAndGet()
    private val proposalLock = Mutex("tdppProposal")  // serialises analysis, accept, reject, supersede, release and retry
    private val busy = atomic(0)  // > 0 while an analysis or retry owns the proposal
    /** True while the proposal is being (re)analysed; the screen hides Accept and shows that a re-check is in progress */
    val analyzing = MutableStateFlow(false)
    /** The proposal has been decided (accepted, rejected, superseded) or cannot be completed any more: no more automatic work */
    @Volatile var proposalClosed = false
    /** Set when the screen goes away with the proposal undecided, so that coming back re-analyses instead of showing stale state */
    @Volatile var needsReanalysis = false
    /** The current proposal was completed with coins that an earlier partial transaction from the same site had reserved */
    val usingReservedCoins = MutableStateFlow(false)
    /** Bumped every time a new analysis is published (for tests) */
    val proposalRevision = MutableStateFlow(0)
    private val forceRequested = atomic(false)
    @Volatile private var lastFingerprint: SpendableFingerprint? = null
    // What the current (successful) attempt is holding on the user's behalf: the coins the completer reserved and the addresses it
    // consumed, in which wallet.  Released exactly once by releaseHeld(); a failed attempt holds nothing.
    @Volatile private var heldWallet: Wallet? = null
    @Volatile private var heldOutpoints: Set<iTxOutpoint> = emptySet()
    @Volatile private var boundAddresses: List<PayAddress> = emptyList()
    private val watchLock = Mutex("tdppWatch")
    @Volatile private var watching = false
    private var watchedWallet: Wallet? = null
    private var watchHandle = -1

    var uniqueAddress: Boolean = false

    var domain: TdppDomain? = null
    var proposedDomainChanges: TdppDomain? = null
    /** A registration of a domain this wallet already has: the limits it raises (see TdppDomain.applyRegistration), each with its value
     * before.  Empty for any other session. */
    var registrationRaised: Map<String, Long> = mapOf()
    /** Is this the registration (again) of a domain this wallet already has, proposing changes for the user to accept or deny? */
    val isReRegistration: Boolean get() = !newDomain && (proposedDomainChanges != null)

    // Share the global focused-account flow (same pattern as IdentitySession) so that updates
    // from populateRelevantAccounts propagate to the wallet UI, not just this session's screens.
    val pill = AccountPill(wallyApp!!.focusedAccount)

    /** All the possible accounts that can be used for this identity session */
    var candidateAccounts: ListifyMap<String, Account>? = null
        set(v)
        {
            field = v
            pill.choices = v?.toList()
        }

    val isSecureRequest:Boolean
        get()
        {
            // If a signature was provided, then that decides it.
            sigOk?.let { return it }
            // Otherwise look at the protocol
            if (proposalUrl?.scheme == "https") return true
            return false
        }

    // produce the correct reply protocol (without the :)
    val replyProtocol:String
        get()
        {
            rproto?.let {return it }
            proposalUrl?.let {
                val scheme = it.scheme
                if ((scheme!=null)&&(scheme != TDPP_URI_SCHEME)) return scheme
            }
            return TDPP_DEFAULT_PROTOCOL
        }

    val domainAndTopic: String
        get() {
            val d = domain?.domain ?: ""
            val t = topic ?: domain?.topic ?: ""
            return d + (if (t != "") (":" + t) else "")
        }

    val hostAndPort:String
        get()
        {
            val h = host
            val p = port
            if (h == null) throw TdppException(S.UnknownDomainRegisterFirst, "no domain specified")
            else if (p == -1)
                return h
            else return h + ":" + p
        }

    val cookieParam:String
        get()
        {
            val c = cookie
            return if (c != null) "cookie=$c" else ""
        }

    /** You need to clean up tx resources in this proposal if you are not going to accept it */
    fun abortProposal()
    {
        proposedTx?.let { tx->
            proposalAnalysis.value?.let { pa ->
                // A proposal built from a request only ever holds what the session recorded as held (see releaseHeld); anything else
                // in the tx is either not ours or was reserved by some other flow (an offer, say) and must stay reserved.
                if (originalTx != null) releaseHeld()
                else pa.account.wallet.abortTransaction(tx)
                proposalAnalysis.value = null
            }
            proposedTx = null
        }
    }

    // ---- Completion attempt bookkeeping ----

    /** Translate the TDPP request flags into transaction completion flags */
    private fun completionFlags(flags: Int?, sign: Boolean = true): Int
    {
        var cflags = TxCompletionFlags.FUND_NATIVE or TxCompletionFlags.BIND_OUTPUT_PARAMETERS
        if (sign) cflags = cflags or TxCompletionFlags.SIGN
        if (flags != null)
        {
            // If nofund flag is set turn off fund_native
            if ((flags and TDPP_FLAG_NOFUND) > 0) cflags = cflags and (TxCompletionFlags.FUND_NATIVE.inv())
            if ((flags and TDPP_FLAG_FIRSTN) > 0) cflags = cflags or TxCompletionFlags.FIRSTN
            if ((flags and TDPP_FLAG_FUND_GROUPS) > 0) cflags = cflags or TxCompletionFlags.FUND_GROUPS
            if ((flags and TDPP_FLAG_RANGE) > 0) cflags = cflags or TxCompletionFlags.RANGE
        }
        return cflags
    }

    /** Look at the inputs and match with UTXOs that I have, so I have the additional info required to sign them */
    private fun bindOwnInputs(tx: iTransaction, wal: Wallet)
    {
        for ((idx, inp) in tx.inputs.withIndex())
        {
            val utxo = wal.getTxo(inp.spendable.outpoint!!)
            if (utxo != null)
            {
                tx.inputs[idx].spendable = utxo
            }
        }
    }

    /** A fresh copy of the transaction as the server sent it, ready for another completion attempt */
    private fun cloneOriginalTx(): iTransaction?
    {
        val o = originalTx ?: return null
        return txFor(o.chainSelector, BCHserialized(o.toByteArray(), SerializationType.NETWORK))
    }

    /** The address the domain asked all payments to go to, if any */
    private fun payAddressOverride(): PayAddress? = domain?.lastPayAddress?.let { if (it == "") null else PayAddress(it) }

    /** The outpoints the request itself named as inputs (ours or not); everything else in a completed tx was added by the completer */
    private fun requestNamedOutpoints(): Set<iTxOutpoint> = originalTx?.inputs?.mapNotNull { it.spendable.outpoint }?.toSet() ?: emptySet()

    /** The accounts holding coins that [tx] spends and that still need a signature.
     *
     * Only unsigned inputs count: the completer leaves an input alone once its satisfier script is filled in, so a pre-signed
     * input (a seller's side of a purchase, for example) says nothing about which account should fund and sign the rest -- even
     * when that seller is another of our own accounts.
     */
    private fun accountsOwningUnsignedInputs(tx: iTransaction): List<Account>
    {
        val outpoints = tx.inputs.filter { it.script.size == 0 }.mapNotNull { it.spendable.outpoint }
        if (outpoints.isEmpty()) return emptyList()
        return (pill.choices ?: emptyList()).filter { acc -> outpoints.any { acc.wallet.getTxo(it) != null } }
    }

    /** Only an account holding the (still unsigned) coins [tx] spends can sign them */
    private fun selectAccountOwningInputs(tx: iTransaction)
    {
        val owners = accountsOwningUnsignedInputs(tx)
        if (owners.isEmpty()) return
        pill.choices = owners
        val cur = pill.account.value
        if (cur == null || cur !in owners)
        {
            LogIt.info(sourceLoc() + ": TDPP request spends coins of account ${owners[0].name}, not of the selected ${cur?.name}: using ${owners[0].name}")
            pill.account.value = owners[0]
        }
    }

    /** The inputs the completer added to [tx] */
    private fun completerAddedOutpoints(tx: iTransaction): Set<iTxOutpoint>
    {
        val named = requestNamedOutpoints()
        return tx.inputs.mapNotNull { it.spendable.outpoint }.filter { it !in named }.toSet()
    }

    /** The wallet addresses that a completion attempt consumed (output binding and change), so they can be handed back if the attempt is discarded */
    private fun boundAddressesOf(wal: Wallet, tx: iTransaction, override: PayAddress?): List<PayAddress>
    {
        val originalAddrs = originalTx?.outputs?.mapNotNull { it.script.address }?.toSet() ?: emptySet()
        return tx.outputs.mapNotNull { it.script.address }.filter { wal.isWalletAddress(it) && it !in originalAddrs && it != override }.distinct()
    }

    /** Give the reservations on [outpoints] and the [addresses] back to [wal].
     *
     * This goes through [Wallet.abortTransaction] on a synthetic transaction holding only those inputs, so nothing else the wallet has
     * reserved is touched and no transaction history entry can be matched and deleted.  Callers must only pass what they know to be
     * reserved on their own behalf right now: the wallet does not record who reserved a coin, so releasing a coin twice would undo a
     * reservation somebody else took on it in between. */
    private fun giveBack(wal: Wallet, outpoints: Collection<iTxOutpoint>, addresses: List<PayAddress>)
    {
        val synthetic = txFor(wal.chainSelector)
        for (op in outpoints) wal.getTxo(op)?.let { synthetic.add(txInputFor(it), SPENDABLE_UNRESERVED) }
        if (synthetic.inputs.isEmpty() && addresses.isEmpty()) return
        wal.abortTransaction(synthetic, returnUnusedAddresses = addresses.ifEmpty { null })
    }

    /** Record what a successful attempt is holding: the inputs the completer added to [tx] and the addresses it consumed */
    private fun hold(wal: Wallet, tx: iTransaction, addresses: List<PayAddress>)
    {
        heldWallet = wal
        heldOutpoints = completerAddedOutpoints(tx)
        boundAddresses = addresses
    }

    /** Give back whatever the current attempt is holding.  Idempotent: after one call there is nothing left to release. */
    private fun releaseHeld()
    {
        val wal = heldWallet ?: return
        val ops = heldOutpoints
        val addrs = boundAddresses
        heldWallet = null
        heldOutpoints = emptySet()
        boundAddresses = emptyList()
        giveBack(wal, ops, addrs)
    }

    /** What the wallet could spend right now.  One pass over the UTXOs, no completion. */
    private fun spendableFingerprint(wal: Wallet): SpendableFingerprint
    {
        var native = 0L
        var count = 0
        val tokens = mutableMapOf<GroupId, Long>()
        wal.forEachUtxo { sp ->
            if (sp.isUnspent && sp.reserved == 0L)
            {
                count++
                val gi = sp.groupInfo()
                if (gi == null) native += sp.amount
                else if (!gi.isAuthority()) tokens[gi.groupId] = (tokens[gi.groupId] ?: 0L) + gi.tokenAmount
            }
            false
        }
        return SpendableFingerprint(native, tokens, count, TdppPartialLedger.candidates(wal, host, topic).size)
    }

    /** Run a completion attempt on [tx] and settle what it holds: a failed attempt gives everything back right away (and finds out
     * whether coins reserved by earlier partial transactions would have helped), a successful one is recorded as holding its
     * reservations and the addresses it consumed, to be given back by [releaseHeld] if the proposal is discarded.
     * Whatever the previous attempt held is released first. */
    private fun attemptCompletion(tx: iTransaction): TxAnalysisResults
    {
        releaseHeld()
        val res = analyzeCompleteAndSignTx(tx, inputSatoshis, tflags)
        val override = payAddressOverride()
        val addrs = boundAddressesOf(res.account.wallet, tx, override)
        if (res.completionException == null)
        {
            hold(res.account.wallet, tx, addrs)
            return res
        }
        // The completer leaves what it managed to pull in reserved (and in the tx) when it fails: hold nothing while waiting
        giveBack(res.account.wallet, completerAddedOutpoints(tx), addrs)
        if (!res.isInsufficientFunds) return res
        val wal = res.account.wallet
        val helps = reservedCoinsWouldHelp(wal, override)
        val tokens = helps && usableReservedCoins(wal, TdppPartialLedger.candidates(wal, host, topic)).any { it.groupInfo()?.isAuthority() == false }
        return res.copy(reservedCoinsWouldHelp = helps, reservedCoinsIncludeTokens = tokens)
    }

    /** Publish [result] as the current proposal */
    private fun publish(tx: iTransaction, result: TxAnalysisResults, fingerprint: SpendableFingerprint?)
    {
        proposedTx = tx
        proposalAnalysis.value = result
        totalNexaSpent = result.myInputSatoshis - result.receivingSats
        lastFingerprint = fingerprint
        proposalRevision.value = proposalRevision.value + 1
    }

    /** No more automatic work on this proposal, and nothing stays held by it */
    private fun closeProposal()
    {
        proposalClosed = true
        stopWatching()
        releaseHeld()
    }

    private fun beginBusy()
    {
        if (busy.incrementAndGet() == 1) analyzing.value = true
    }

    private fun endBusy()
    {
        if (busy.decrementAndGet() == 0) analyzing.value = false
    }

    /** Try again to complete the proposal from the request's original transaction.
     *
     * Only meaningful for a proposal that came from a request (originalTx != null) and has not been decided.  Unless [force]d, nothing
     * happens if the current analysis succeeded, or if it failed for lack of funds and nothing spendable has changed since.  A failed
     * attempt holds nothing afterwards, and the analysis flow is never set to null (the screen would go away), so the previous result
     * stays on screen until the new one replaces it.  Once the screen has gone away undecided (see [screenHidden]) nothing runs until
     * it comes back.
     *
     * Runs a transaction completion, so must not be called on the UI thread.
     * @return true if this call ran a completion attempt and it succeeded (false when nothing was attempted)
     */
    fun reanalyze(force: Boolean = false): Boolean
    {
        return proposalLock.lock {
            if (originalTx == null || accepted || proposalClosed) return@lock false
            // The screen went away with the proposal undecided (see screenHidden): nothing to show a result to, and a successful attempt
            // would hold coins nobody is looking at.  It is re-run when the screen comes back (startWatching).
            if (needsReanalysis && !watching) return@lock false
            val cur = proposalAnalysis.value
            val wal = try { getRelevantAccount().wallet } catch (e: WalletInvalidException) { return@lock false }
            var forced = force || needsReanalysis

            // If a coin the current proposal depends on has since been spent: a coin the request itself named means the server's
            // transaction can never be completed now (terminal), a coin the completer picked just means the funds moved (try again).
            proposedTx?.let { tx ->
                val named = requestNamedOutpoints()
                val heldW = heldWallet ?: wal
                for (inp in tx.inputs)
                {
                    val op = inp.spendable.outpoint ?: continue
                    val isNamed = op in named
                    if (!isNamed && op !in heldOutpoints) continue  // a failed attempt's pick: nothing of ours rides on it
                    val txo = heldW.getTxo(op) ?: continue
                    if (txo.isUnspent) continue
                    if (isNamed)
                    {
                        LogIt.info(sourceLoc() + ": input ${op.toHex()} named by the TDPP request has been spent; proposal cannot be completed")
                        closeProposal()
                        if (cur != null) proposalAnalysis.value = cur.copy(completionException = TdppException(S.staleTransaction, "input ${op.toHex()} was spent"), reservedCoinsWouldHelp = false)
                        return@lock false
                    }
                    forced = true
                }
            }
            if (!forced && cur != null && !cur.isInsufficientFunds) return@lock false  // Nothing to fix

            if (forced) releaseHeld()  // so that the fingerprint (and the attempt) see the coins the previous attempt was holding
            val fp = spendableFingerprint(wal)
            if (!forced && fp == lastFingerprint) return@lock false  // Same coins as the last failed attempt: it would fail the same way

            beginBusy()
            try
            {
                val tx = cloneOriginalTx() ?: return@lock false
                val result = try
                {
                    attemptCompletion(tx)
                }
                catch (e: WalletInvalidException)
                {
                    return@lock false
                }
                publish(tx, result, fp)
                LogIt.info(sourceLoc() + ": re-analysed TDPP proposal (revision ${proposalRevision.value}): " + (result.completionException?.let { "cannot complete: ${it.message?.substringBefore('\n')}" } ?: "can be completed"))
                // If the screen went away while we were working, its queued releaseIfUndecided runs right after us (it needs this lock)
                // and gives back what this attempt holds.
                needsReanalysis = false
                if (watching && watchedWallet !== result.account.wallet)  // The account changed under us: follow it
                {
                    stopWatching()
                    startWatching()
                }
                result.completionException == null
            }
            finally
            {
                endBusy()
            }
        }
    }

    /** Ask for [reanalyze] to run on a worker thread.  Requests are coalesced into the one queued or running job; a force requested while a
     * job is running makes it run once more before it finishes, so a forced request is never lost. */
    fun requestReanalysis(force: Boolean)
    {
        if (originalTx == null || accepted || proposalClosed) return
        if (force) forceRequested.value = true
        if (busy.value > 0 && !force) return
        onetlater("tdppReanalyze_$sessionId") {
            do
            {
                try
                {
                    reanalyze(forceRequested.getAndSet(false))
                }
                catch (e: Exception)
                {
                    logThreadException(e, "re-analysing TDPP proposal")
                }
            } while (forceRequested.value)
        }
    }

    /** While the permission screen is showing, re-check an uncompletable proposal whenever the wallet sees a transaction, and every
     * [TDPP_RECHECK_INTERVAL_MS] regardless (the fingerprint check keeps the periodic re-check cheap when nothing changed). */
    fun startWatching()
    {
        if (originalTx == null || proposalClosed) return
        watchLock.lock {
            if (watching) return@lock
            val wal = proposalAnalysis.value?.account?.wallet ?: try { getRelevantAccount().wallet } catch (e: WalletInvalidException) { return@lock }
            watching = true
            watchedWallet = wal
            // Only a real transaction event (non-null list) is worth an immediate re-check; header syncs, aborts and similar pass null
            watchHandle = wal.setOnWalletChange { _, changed -> if (changed != null) requestReanalysis(false) }
            wallyApp?.threadJobPool?.periodically("tdppRecheck_$sessionId", TDPP_RECHECK_INTERVAL_MS) { requestReanalysis(false) }
        }
        if (needsReanalysis) requestReanalysis(true)
    }

    fun stopWatching()
    {
        watchLock.lock {
            if (!watching) return@lock
            watching = false
            wallyApp?.threadJobPool?.stopPeriodicJob("tdppRecheck_$sessionId")
            watchedWallet?.let { if (watchHandle >= 0) it.removeOnWalletChange(watchHandle) }
            watchHandle = -1
            watchedWallet = null
        }
    }

    /** The permission screen went away (back, another screen on top, activity gone) with the proposal still undecided: stop watching now,
     * give back what the proposal is holding, and make sure coming back re-analyses instead of accepting stale state. */
    fun screenHidden()
    {
        if (originalTx == null) return
        stopWatching()
        tlater("tdppRelease_$sessionId") { releaseIfUndecided(onlyIfHidden = true) }
    }

    /** Give back what the current attempt is holding but keep the analysis on screen; an undecided proposal is marked for re-analysis */
    fun releaseIfUndecided(onlyIfHidden: Boolean = false)
    {
        proposalLock.lock {
            if (originalTx == null || (onlyIfHidden && watching)) return@lock
            if (!accepted && !proposalClosed) needsReanalysis = true
            releaseHeld()
        }
    }

    /** A newer request from the same site replaced this proposal */
    fun supersede()
    {
        proposalLock.lock { closeProposal() }
    }

    /** Accept the proposal unless it is closed, being re-analysed, waiting for a re-analysis, or could not be completed.
     * Never blocks (safe on the UI thread).
     * @return false if the proposal was not accepted
     */
    fun tryAccept(breakIt: Boolean = false): Boolean
    {
        return proposalLock.trylock {
            if (busy.value > 0 || accepted || proposalClosed || (originalTx != null && needsReanalysis) || proposalAnalysis.value?.completionException != null) false
            else
            {
                acceptSpecialTx(breakIt)
                true
            }
        } ?: false
    }

    // ---- "Use reserved coins" ----

    /** The coins that earlier, never completed partial transactions from this same site are still holding reserved, restricted to the
     * kind the request could actually use: NEXA coins if the request lets the wallet fund NEXA, token coins only of the groups the
     * request's outputs carry and only if it lets the wallet fund groups. */
    private fun usableReservedCoins(wal: Wallet, entries: List<TdppPartialLedger.Entry>): List<Spendable>
    {
        val cflags = completionFlags(tflags)
        val wantsNative = (cflags and TxCompletionFlags.FUND_NATIVE) != 0
        val wantedGroups: Set<GroupId> = if ((cflags and TxCompletionFlags.FUND_GROUPS) != 0)
            originalTx?.outputs?.mapNotNull { it.script.groupInfo(it.amount) }?.filter { !it.isAuthority() }?.map { it.groupId }?.toSet() ?: emptySet()
        else emptySet()
        return TdppPartialLedger.stillReserved(wal, entries).filter { sp ->
            val gi = sp.groupInfo()
            if (gi == null) wantsNative else (!gi.isAuthority() && gi.groupId in wantedGroups)
        }
    }

    /** Would the request complete if the usable reserved coins were available?  Answered by a completion attempt that supplies those coins
     * as explicit inputs (explicit inputs are used as given, so their reservations are neither checked nor changed) and gives back
     * everything it selects afterwards.  The attempt only asks whether the transaction can be funded, so it neither signs nor runs the
     * final sanity checks (which would abort the whole trial transaction, reserved coins included). */
    private fun reservedCoinsWouldHelp(wal: Wallet, override: PayAddress?): Boolean
    {
        val cands = usableReservedCoins(wal, TdppPartialLedger.candidates(wal, host, topic))
        if (cands.isEmpty()) return false
        val trial = cloneOriginalTx() ?: return false
        bindOwnInputs(trial, wal)
        val keep = mutableSetOf<iTxOutpoint>()
        var extra = 0L
        for (sp in cands)
        {
            trial.add(txInputFor(sp), SPENDABLE_UNRESERVED)
            keep.add(sp.outpoint!!)
            if (sp.groupInfo() == null) extra += sp.amount  // a token coin's few native satoshis are not what the request is short of
        }
        val flags = completionFlags(tflags, sign = false) or (if ((tflags and TDPP_FLAG_RANGE) > 0) 0 else TxCompletionFlags.FIRSTN)
        val ok = try
        {
            wal.txCompleter(trial, 0, flags, inputSatoshis + extra, destinationAddress = override)
            true
        }
        catch (e: Exception)
        {
            LogIt.info(sourceLoc() + ": proposal would still not complete with ${cands.size} reserved coins: ${e.message?.substringBefore('\n')}")
            false
        }
        finally
        {
            giveBack(wal, completerAddedOutpoints(trial) - keep, boundAddressesOf(wal, trial, override))
        }
        if (ok) LogIt.info(sourceLoc() + ": proposal would complete with ${cands.size} coins reserved by earlier partial transactions from $host")
        return ok
    }

    /** Re-attempt the request, treating the usable coins that earlier partial transactions from this same site reserved as available.
     *
     * The coins are released only after the network confirms every one of them is still unspent: in the "wallet has not caught up
     * yet" case the earlier transaction may already have spent them, and releasing them then would just produce a transaction the
     * network rejects.  Nothing is sent to the server; a subsequent Accept replies to the request as usual.
     *
     * Does network I/O and a completion, so must not be called on the UI thread; see [requestRetryIgnoringReserved].
     * @return true if the request was re-attempted with the reserved coins and can now be accepted
     */
    fun retryIgnoringReserved(): Boolean
    {
        if (originalTx == null || proposalClosed || accepted) return false
        val wal = proposalAnalysis.value?.account?.wallet ?: return false
        if (busy.incrementAndGet() != 1)  // one retry (or analysis) at a time
        {
            busy.decrementAndGet()
            return false
        }
        analyzing.value = true
        try
        {
            val entries = TdppPartialLedger.candidates(wal, host, topic)
            val cands = usableReservedCoins(wal, entries)
            if (cands.isEmpty()) return false
            // 1. Ask the network while the coins are still reserved; every one of them needs an affirmative answer.  No connected node, or
            //    a node that cannot answer (an old protocol version), is the same as no answer: nothing is released.
            val nodes = wal.blockchain.net.getNodes()
            val reply = if (nodes.isEmpty()) listOf() else try
            {
                wal.blockchain.req.getUtxo(cands.map { it.outpoint!!.toByteArray(SerializationType.NETWORK) })
            }
            catch (e: Exception)
            {
                LogIt.info(sourceLoc() + ": could not ask the network about reserved coins: $e")
                listOf()
            }
            val ok = cands.filter { sp -> reply.firstOrNull { it.outpoint == sp.outpoint }?.let { it.exists && !it.spent } == true }
            if (ok.size != cands.size)
            {
                LogIt.info(sourceLoc() + ": ${cands.size - ok.size} of ${cands.size} reserved coins could not be confirmed unspent by ${nodes.size} nodes; keeping them reserved")
                displayNotice(S.TpReservedCoinsUnverified)
                return false
            }
            // 2. Release and re-analyse under the one lock so nobody else can grab the coins in between
            return proposalLock.lock {
                if (proposalClosed || accepted) return@lock false
                if (getRelevantAccount().wallet !== wal) return@lock false  // the account changed while we asked the network; the screen re-analyses
                TdppPartialLedger.release(wal, entries, ok.map { it.outpoint!! }.toSet())
                val completable = reanalyze(force = true)
                if (completable) usingReservedCoins.value = true
                completable
            }
        }
        finally
        {
            endBusy()
        }
    }

    /** Run [retryIgnoringReserved] on a worker thread (one at a time), reporting an unexpected failure instead of losing it */
    fun requestRetryIgnoringReserved()
    {
        onetlater("tdppUseReserved_$sessionId") {
            try
            {
                retryIgnoringReserved()
            }
            catch (e: Exception)
            {
                logThreadException(e, "retrying TDPP proposal with reserved coins")
                displayError(S.unknownError, e.message)
            }
        }
    }

    /**
     * [autoCreateDomain]: a domain this wallet does not know is made (else this throws).  [storeNewDomain]: that new domain is also stored
     * (a registration does not store it: the user has not accepted it yet).  [newDomain] says whether the domain was new.
     */
    fun parseCommonFields(uri: Uri, autoCreateDomain: Boolean = true, storeNewDomain: Boolean = true)
    {
        proposalUrl = uri
        val h = uri.host
        if (h == null) throw TdppException(S.UnknownDomainRegisterFirst, "no domain specified")
        host = h
        port = uri.port
        topic = uri.getQueryParameter("topic")
        cookie = uri.getQueryParameter("cookie")
        reason = uri.getQueryParameter("reason")
        rproto = uri.getQueryParameter("rproto")  // Load up the specific reply protocol, if there is one

        val addr = uri.getQueryParameter("addr")

        val chain = uri.getQueryParameter("chain")
        if (chain != null)
        {
            chainSelector = uriToChain[chain]
            if (chainSelector == null)
            {
                throw BadCryptoException()
            }
        }

        tpDomains.load()
        val known = tpDomains.loadDomain(h, topic ?: "")
        newDomain = (known == null)
        domain = known ?: run {
            if (!autoCreateDomain) throw TdppException(S.UnknownDomainRegisterFirst, "no domain specified")
            val d2 = if (storeNewDomain) tpDomains.loadCreateDomain(h, topic ?: "") else TdppDomain(h, topic ?: "")
            d2.addr = addr ?: ""
            d2
        }

        sigOk = VerifyTdppSignature(uri, domain?.addr)

        populateRelevantAccounts()
    }

    fun getRelevantAccount(preferredAccount: String? = null): Account
    {
        val preferred = if (!preferredAccount.isNullOrEmpty()) wallyApp?.accountLock?.lock { wallyApp?.accounts?.get(preferredAccount) } else null
        return preferred ?: pill.account.value ?: throw WalletInvalidException()
    }
    fun populateRelevantAccounts(preferredAccount: String? = null)
    {
        val cs = chainSelector
        // this api finds all accounts of the passed chainselector, and puts the selected one first
        val walChoices = if (cs == null) wallyApp!!.orderedAccounts(true) else wallyApp!!.accountsFor(cs)
        if (walChoices.size == 0)
        {
            throw WalletInvalidException()
        }
        pill.choices = walChoices
        // If this domain is bound to an account from a prior identity registration, prefer it so the
        // pill (and everything that reads from it) reflects the account that will actually serve the
        // request. Fall back to the focused account when no binding exists.
        val boundName = domain?.accountName
        val bound = if (boundName.isNullOrEmpty()) null else wallyApp!!.accountLock.lock { wallyApp!!.accounts[boundName] }
        val tmp = bound ?: wallyApp!!.preferredVisibleAccountOrNull()
        pill.account.value = if (walChoices.contains(tmp)) tmp else walChoices[0]
    }

    fun rejectSendToRequest()
    {
        // An asset payment was analyzed: give back whatever its completion reserved
        if (proposedTx != null) proposalLock.lock { closeProposal() }
        val urlStr = "$replyProtocol://$hostAndPort/sendto?$cookieParam&resultcode=300"
        val postData = TricklePaySendToReply(300, "", "", "", "")
        val postStr = Json.encodeToString(TricklePaySendToReply.serializer(), postData)
        respondWithError(urlStr, postStr)
    }

    /* Issue the sendto style transaction */
    fun acceptSendToRequest()
    {
        val d = domain ?: return
        val act = getRelevantAccount()
        val wal = act.wallet
        val domainSigningAddress = PayAddress(d.addr)
        val p = proposedDestinations ?: return
        // Prevent double send
        proposedDestinations = null

        val note = i18n(S.title_activity_trickle_pay) + " " + domainAndTopic + ". " + reason
        if (sendToEditable)
        {
            // Send what the user entered: lines with nothing to send are dropped, and there must be something left
            if (!sendToSendsAnything())
            {
                proposedDestinations = p
                throw BadAmountException(S.TpEnterAmountsToSend)
            }
            if (proposedTx != null) proposalLock.lock { closeProposal() }
            proposalClosed = false
            proposeSendTo()
        }
        val analyzed = proposedTx
        var sentBy: Wallet = wal
        val tx = if (analyzed == null) wal.send(p, false, note)
        else
        {
            // An asset payment: send the transaction the user was shown, as analyzed and signed
            proposalLock.lock {
                val pa = proposalAnalysis.value
                val ce = pa?.completionException
                if (ce != null)
                {
                    closeProposal()
                    throw (ce as? WalletException) ?: WalletException(ce.message ?: "", ce.message)
                }
                accepted = true
                proposalClosed = true
                proposedTx = null
                // Consumed for real now: the reservations belong to the sent transaction
                heldWallet = null
                heldOutpoints = emptySet()
                boundAddresses = emptyList()
                sentBy = pa?.account?.wallet ?: wal
                sentBy.send(analyzed, false, note)
            }
            analyzed
        }
        acceptedTx = Pair(sentBy, tx)
        // Annotate it with this domain (its daily, weekly and monthly limits count it)
        TdppTxAnnotator.expect(sentBy, d, proposalUrl?.toString() ?: "", tx)
        val postData = TricklePaySendToReply(200, tx.id.toHex(), tx.idem.toHex(), tx.toHex(), "")
        val js = Json

        val postStr = js.encodeToString(TricklePaySendToReply.serializer(), postData)
        val urlStr = "$replyProtocol://$hostAndPort/sendto?$cookieParam"
        respondWith(urlStr, postStr)
    }

    fun respondWithError(url: String, postResp: String)
    {
        val wd = whenDone
        if (wd != null) wd.invoke(url, postResp, true)
        else
        {
            wallyApp?.later {
                val client = PlatformHttpClient()
                try
                {
                    client.post(url) { setBody(postResp) }
                }
                catch (_: Exception)
                {
                }
                client.close()
            }
        }
    }
    fun respondWith(url: String, postResp: String)
    {
        val wd = whenDone
        if (wd != null) wd.invoke(url, postResp, true)
        else
        {
            wallyApp?.later {
                LogIt.info("responding to server")
                val client = PlatformHttpClient()
                {
                    install(HttpTimeout) { requestTimeoutMillis = 5000 }
                }

                try
                {
                    val response: HttpResponse = client.post(url) {
                        setBody(postResp)
                    }
                    val respText = response.bodyAsText()
                    displayNotice(S.accept, respText)
                }
                catch (e: IOException)
                {
                    displayError(S.connectionException)
                }
                client.close()
            }
        }
    }

    /**
     * The user accepted the registration [d] (spec dpp.md, Registration Response): give the domain a new challenge (which it can use to
     * prove control of assets), keep what an earlier registration of it proved, store it, and tell the domain.
     */
    fun acceptRegistration(d: TdppDomain)
    {
        val old = tpDomains.loadDomain(d.domain, d.topic)
        if ((old != null) && (old !== d))
        {
            // (Its ownAssetInfo is the proposal's: a registration of a domain this wallet has proposes a copy of it, which the user may change)
            d.controlledGroups = mergeControlledGroups(old.controlledGroups, d.controlledGroups)
        }
        // A domain this wallet already had keeps its challenge (it may have proven things with it); a new one gets one
        if (!isDomainChallenge(d.domainchal)) d.domainchal = old?.domainchal?.takeIf { isDomainChallenge(it) } ?: newDomainChallenge()
        tpDomains.insert(d)
        tpDomains.save()
        // With its topic, so that the entity knows which of its services (registrations) the challenge is for
        replyToRegistration("resultcode=200&$DOMAIN_CHALLENGE_PARAM=${d.domainchal}&topic=${d.topic.urlEncode()}", true)
    }

    /** The user rejected the registration */
    fun rejectRegistration() = replyToRegistration("resultcode=300", false)

    private fun replyToRegistration(params: String, ok: Boolean)
    {
        val url = try { "$replyProtocol://$hostAndPort/reg?" + listOf(cookieParam, params).filter { it.isNotEmpty() }.joinToString("&") }
        catch (_: Exception) { null }  // no host to reply to
        // Always sent (the entity needs the domainchal, whoever handles the result)
        if (url != null) wallyApp?.later {
            // Best effort: an entity that does not take the reply (older ones) is fine without it
            val client = PlatformHttpClient { install(HttpTimeout) { requestTimeoutMillis = 5000 } }
            try { client.post(url) { setBody("") } } catch (_: Exception) { }
            client.close()
        }
        whenDone?.invoke(url ?: proposalUrl.toString(), if (ok) "ok" else "", ok)
    }

    fun rejectAddressRequest()
    {
        val url = "$replyProtocol://$hostAndPort/address?$cookieParam&resultcode=300"
        respondWithError(url, "")
    }

    fun acceptAddressRequest(): String
    {
        LogIt.info("accepted address request")
        val url = "$replyProtocol://$hostAndPort/address?$cookieParam&resultcode=200"

        val d = domain
        if (d == null) throw TdppException(S.BadWebLink, "bad domain")

        // Once you've associated an address with this domain, you've also associated an account!
        val acc = getRelevantAccount(d.accountName)
        val wal = acc.wallet

        // If requester wants a unique address just give one.  Otherwise give the main address (if we have one; if not, make one)
        val addr:String = if (uniqueAddress)
        {
            wal.getCurrentDestination().address.toString()
        }
        else
        {
            if (d.mainPayAddress != "") d.mainPayAddress
            else
            {
                val tmp = wal.getCurrentDestination().address
                d.mainPayAddress = tmp.toString()
                tmp.toString()
            }
        }

        d.lastPayAddress = addr
        d.accountName = acc.name

        respondWith(url, addr)
        tpDomains.save()  // Because I changed the lastPayAddress and maybe mainPayAddress
        return "Sent to: " + url
    }

    fun rejectAssetRequest()
    {
        try
        {
            val url = replyProtocol + "://$hostAndPort/assets?$cookieParam&resultcode=300"
            respondWithError(url, "")
        }
        catch(_: Exception) // This is a best effort response
        {

        }
    }

    fun acceptAssetRequest():String
    {
        LogIt.info("accepted asset request")
        val assets = assetInfoList ?: TricklePayAssetList(listOf())

        val url = replyProtocol + "://" + hostAndPort + "/assets?" + cookieParam

        val wd = whenDone
        if (wd != null)
        {
            val js = Json
            val tmp = js.encodeToString(TricklePayAssetList.serializer(), assets)
            wd(url, tmp, true)
        }
        else // do the default accept action (send a response back to the server)
        {
            wallyApp?.later {
                LogIt.info("responding to server")
                val client = PlatformHttpClient()
                {
                    install(ContentNegotiation) {
                        json()
                    }
                    install(HttpTimeout) { requestTimeoutMillis = 5000 }
                }

                val js = Json
                try
                {
                    val response: HttpResponse = client.post(url) {
                        val tmp = js.encodeToString(TricklePayAssetList.serializer(), assets)
                        LogIt.info("JSON response ${tmp.length} : ${tmp}")
                        setBody(tmp)
                    }
                    val respText = response.bodyAsText()
                    // notice shown right when button pressed: displayNotice(S.TpAssetRequestAccepted, respText)
                }
                catch (e: IOException)
                {
                    displayError(S.connectionException)
                }
                client.close()
            }
        }
        return "Sent to: " + url
    }

    fun rejectSpecialTx()
    {
        val rp = replyProtocol
        val hp = hostAndPort
        val cp = cookieParam
        // Close right away (a running re-analysis then publishes into a closed proposal and its holdings are released below), but never
        // block the caller, which may be the UI thread, on a worker that is in the middle of a completion.
        proposalClosed = true
        stopWatching()
        val aborted = proposalLock.trylock { abortProposal(); true } ?: false
        if (!aborted) laterJob("tdppAbort_$sessionId") { proposalLock.lock { abortProposal() } }
        laterJob {
            val req = Url(rp + "://" + hp + "/tx?$cp&resultcode=300")  // 300 is user reject: https://spec.nexa.org/dpp/#pay-transaction-response
            LogIt.info("Sending special tx reject response: ${req}")
            try
            {
                req.readText(HTTP_REQ_TIMEOUT_MS)
            }
            catch (_: Exception)  // Best-effort reject notification but if it doesn't work out no big deal
            {
            }
        }
    }

    /**
     * Accept the proposed TDPP transaction.
     *
     * @param breakIt If true, mangle the signed tx for testing (drops a random input or blanks a
     *     random input's signature). Forces noPost — the mangled tx is not broadcast on chain.
     */
    fun acceptSpecialTx(breakIt: Boolean = false)
    {
        LogIt.info(sourceLoc() + ": accept trickle pay special transaction")
        proposalLock.lock {
            if (originalTx != null && proposalClosed)
            {
                LogIt.warning(sourceLoc() + ": ignoring accept of a TDPP proposal that is already closed")
                return@lock
            }
            accepted = true
            proposalClosed = true
            stopWatching()
            acceptSpecialTxLocked(breakIt)
        }
    }

    private fun acceptSpecialTxLocked(breakIt: Boolean)
    {
        val pTx = proposedTx
        val panalysis = proposalAnalysis

        if ((pTx != null)&&(panalysis.value != null))
        {
            // The wallet that funded and signed the proposal is the one that must submit it and that holds its reservations
            val analysisWallet = panalysis.value!!.account.wallet
            if (breakIt)
            {
                val choice = (0..2).random()
                when (choice)
                {
                    // remove an input
                    0 ->  pTx.inputs.removeAt((0 until pTx.inputs.size).random())
                    // remove a signature
                    1 ->
                    {
                        val inp = pTx.inputs.random()
                        inp.script = NexaScript()
                    }
                    // remove an output; this should work because some sig should have signed the whole tx (up to this point if partial)
                    2 ->
                    {
                        pTx.outputs.removeAt((0 until pTx.outputs.size).random())
                    }
                }
                LogIt.info(sourceLoc() + "Breaking this TDPP special transaction response: ${pTx.toHex()}")
            }

            proposedTx = null
            proposalUrl = null
            // Consumed for real now: the reservations belong to the submitted transaction, the addresses are used
            val added = if (originalTx != null) heldOutpoints else emptySet()
            heldWallet = null
            heldOutpoints = emptySet()
            boundAddresses = emptyList()
            LogIt.info(sourceLoc() + ": sign trickle pay special transaction")

            // TODO: put a record of this transaction somewhere so when it is completed by the server we can annotate the history with a reason.
            // This is tricky because it may not be fully formed so idem will change.  Maybe look up by signature
            // tx reason: i18n(R.string.title_activity_trickle_pay) + " " + domainAndTopic + ". " + reason)

            wallyApp?.let { app ->
                val noPost = (tflags and TDPP_FLAG_NOPOST) != 0 || breakIt
                // TDPP_FLAG_FIRSTN and TDPP_FLAG_RANGE mean the originator intends to complete this tx later (e.g.,
                // a marketplace storing a firm offer until a buyer matches). Even if every input we
                // can see is signed, the tx is not yet broadcastable as-is.
                val isPartial = (tflags and (TDPP_FLAG_FIRSTN or TDPP_FLAG_RANGE)) != 0
                var completed = !isPartial && pTx.inputs.isNotEmpty()
                for (inp in pTx.inputs)
                {
                    if (inp.script.size == 0)
                    {
                        LogIt.warning(sourceLoc() + ": TDPP special transaction: Transaction incomplete, counterparty still needs to sign")
                        completed = false
                    }
                }
                // A partial transaction (or one the server keeps to itself) leaves the coins the completer reserved for it held with nothing
                // in the wallet to say by whom; remember them so a later request from the same site can offer to reuse them if the server
                // abandons the transaction.
                if ((!completed || noPost) && added.isNotEmpty()) TdppPartialLedger.record(analysisWallet, host, topic, pTx, added)
                acceptedTx = Pair(analysisWallet, pTx)
                // Annotate it with this domain (its daily, weekly and monthly limits count it).  The domain may complete it (changing its
                // idem), so it is also recognized by this wallet's coins that it spends.
                domain?.let { d ->
                    val mine = pTx.inputs.mapNotNull { it.spendable.outpoint }.filter { analysisWallet.getTxo(it) != null }
                    TdppTxAnnotator.expect(analysisWallet, d, proposalUrl?.toString() ?: "", pTx, mine)
                }

                submitTdppCompletion(
                  pTx = pTx,
                  wallet = analysisWallet,
                  completed = completed,
                  noPost = noPost,
                  replyProtocol = replyProtocol,
                  hostAndPort = hostAndPort,
                  cookieParam = cookieParam,
                )
            }
        }
    }

    /* Based on this session, should I ACCEPT, ASK, or DENY? */
    fun determineAction(domain: TdppDomain?): TdppAction
    {
        if (domain == null)
        {
            denyReason = i18n(S.UnknownDomainRegisterFirst)
            return TdppAction.DENY
        }
        askReasons.clear()
        askFixes.clear()

        // A "/sendto" request's addresses can carry assets (even before there is an analysis, e.g. if the user chooses the amounts)
        if (sendToLines.any { it.groupId != null }) askReasons.add(i18n(S.TpSendingAssets))
        val pa = proposalAnalysis.value
        // It could not be completed for lack of funds (they may arrive as the wallet syncs: the screen keeps re-checking)
        if (pa?.isInsufficientFunds == true) askReasons.add(i18n(S.TpNotEnoughFunds))
        if (pa != null)
        {
            // If I'm sending tokens, always ask -- this is too complicated to do automatically right now
            // Clearly, any automatic spend must be based on the token type...
            if (pa.imSpendingTokenTypes > 0)
            {
                if (i18n(S.TpSendingAssets) !in askReasons) askReasons.add(i18n(S.TpSendingAssets))
                return TdppAction.ASK
            }
        }

        if (totalNexaSpent > domain.maxper)
        {
            if (domain.maxperExceeded == TdppAction.DENY)
            {
                denyReason = i18n(S.TpExceededMaxPer)
                return TdppAction.DENY
            }
            else
            {
                askReasons.add(i18n(S.TpExceededMaxPer))
                askFixes[i18n(S.TpExceededMaxPer)] = TdppAskFix.RaiseMaxPer(totalNexaSpent)
            }
        }

        // The daily, weekly and monthly limits: what the domain's transactions already paid in the period, plus this one (spec dpp.md,
        // Registration).  A negative limit is no limit for that period.
        exceededPeriods.clear()
        if ((domain.maxday >= 0) || (domain.maxweek >= 0) || (domain.maxmonth >= 0))
        {
            val periods = tdppActivity(domain, wallets = activityWallets())
            val checks = listOf(
              Triple(TdppPeriod.DAY, domain.maxday, domain.maxdayExceeded),
              Triple(TdppPeriod.WEEK, domain.maxweek, domain.maxweekExceeded),
              Triple(TdppPeriod.MONTH, domain.maxmonth, domain.maxmonthExceeded))
            for ((period, limit, exceeded) in checks)
            {
                val spend = periods[period].paid + totalNexaSpent
                if ((limit < 0) || (spend <= limit)) continue
                exceededPeriods.add(period)
                // e.g. "Day spend of 3,500.00 tNEX, maximum of 3,000.00 tNEX"
                val reason = i18n(S.TpExceededPeriod) % mapOf("period" to period.title, "cur" to limitAmount(spend), "max" to limitAmount(limit))
                if (exceeded == TdppAction.DENY)
                {
                    denyReason = reason
                    return TdppAction.DENY
                }
                askReasons.add(reason)
                askFixes[reason] = TdppAskFix.RaisePeriodMax(period, spend)
            }
        }

        if (!domain.automaticEnabled)
        {
            askReasons.add(i18n(S.TpAutomaticDisabled))
            askFixes[i18n(S.TpAutomaticDisabled)] = TdppAskFix.EnableAutomatic
        }
        // The user chooses the amounts, so there is nothing to pay until they do
        if (sendToEditable) askReasons.add(i18n(S.TpEditableAmounts))

        if (askReasons.size == 0)
        {
            // A proposal that could not be completed cannot be paid automatically; showing it lets the wallet keep re-checking it
            // (the funds may arrive as the wallet syncs) instead of replying with an unfunded transaction.
            return if (pa?.completionException != null) TdppAction.ASK else TdppAction.ACCEPT
        }
        return TdppAction.ASK
    }

    /* Process a tx completion proposal, and decide what to do about it */
    fun handleTxAutopay(uri: Uri): TdppAction
    {
        proposalUrl = uri
        proposedTx = null
        proposedDestinations = null

        val txBin = run {
            val txHex = uri.getQueryParameter("tx")
            if (txHex == null)
            {
                val txB64u = uri.getQueryParameter("tx64")
                if (txB64u == null) throw TdppException(S.BadWebLink, "missing tx parameter")
                txB64u.fromBase64Url()
            }
            else txHex.fromHex()
        }

        parseCommonFields(uri)

        tflags = uri.getQueryParameter("flags")?.toInt() ?: 0

        // If we are funding then inputSatoshis must be provided
        val tmp = uri.getQueryParameter("inamt")?.toLongOrNull()  // ?: return displayError(R.string.BadLink)
        if ((tmp == null) && ((tflags and TDPP_FLAG_NOFUND) == 0))
        {
            throw TdppException(S.BadWebLink, "missing inamt parameter")
        }
        inputSatoshis = tmp ?: 0

        val tx = txFor(chainSelector!!, BCHserialized(txBin, SerializationType.NETWORK))
        //originalTx = tx.clone()
        originalTx = txFor(chainSelector!!, BCHserialized(txBin, SerializationType.NETWORK))  // TODO tx.clone()
        LogIt.info(sourceLoc() + ": Tx to autopay: " + tx.toHex())
        selectAccountOwningInputs(tx)

        // Analyze and sign transaction
        proposalLock.lock {
            val fp = spendableFingerprint(getRelevantAccount().wallet)
            val analysis = attemptCompletion(tx)
            LogIt.info(sourceLoc() + ": Completed tx: " + tx.toHex())
            publish(tx, analysis, fp)  // save the final tx to be issued later if user agrees and no problems
        }
        var action = determineAction(domain)
        return action
    }

    fun handleSendToAutopay(uri: Uri): TdppAction
    {
        val addrAmt = mutableListOf<Pair<PayAddress, Long>>()
        var count = 0
        var total = 0L
        parseCommonFields(uri)
        if (!isSecureRequest)
        {
            val d = domain
            if (d == null || d.addr.length == 0) throw TdppException(S.UnknownDomainRegisterFirst, "")
            else throw TdppException(S.ignoredInsecureRequest, "")
        }
        sendToEditable = isEditableFlag(uri)

        while (true)
        {
            val amtS = uri.getQueryParameter("amt" + count.toString())
            val addrS = uri.getQueryParameter("addr" + count.toString())

            // if one exists but not the other, request is bad
            if ((amtS != null) xor (addrS != null))
            {
                throw DataMissingException(i18n(S.BadWebLink))
                // return displayError(R.string.BadLink, "missing parameter")
            }
            // if either do not exist, done
            if ((amtS == null) || (addrS == null)) break

            val amt = amtS.toLong()
            // Only an editable request may leave a quantity to the user (0: no suggestion)
            if ((amt < 0) || ((amt == 0L) && !sendToEditable)) throw BadAmountException(S.Amount)
            val addrPa = PayAddress(addrS)
            val gi = addrPa.lockingScript().groupInfo(amt)
            if ((gi != null) && (gi.isAuthority() || ((gi.tokenAmount == 0L) && !sendToEditable))) throw BadAmountException(S.Amount)
            addrAmt.add(Pair(addrPa, amt))
            if (chainSelector == null) chainSelector = addrPa.blockchain
            else if (addrPa.blockchain != chainSelector)  // You can only send on one blockchain at once
            {
                throw BadCryptoException(i18n(S.badCryptoCode))
            }
            val priorTotal = total
            total += amt
            if (total < priorTotal)
            {
                throw BadAmountException(S.Amount)
            }  // amounts wrapped around
            count++
        }

        totalNexaSpent = total
        proposedDestinations = addrAmt
        sendToLines = addrAmt.map { (pa, amt) ->
            val gi = pa.lockingScript().groupInfo(amt)
            SendToLine(pa, amt, gi?.groupId, gi?.tokenAmount ?: 0L)
        }

        // What the addresses send in tokens, by group
        val tokens = sendToTokens()
        sendToAssets.amounts.value = tokens
        sendToAssets.assets.value = sendToLines.mapNotNull { it.groupId }.distinct().mapNotNull { wallyApp?.assetManager?.track(it) }

        // The user chooses the quantities, so nothing can be analyzed (or paid) until they have
        if (sendToEditable) return determineAction(domain)

        // An address is an encoded output script, so it can carry a token group and quantity.  Paying one transfers an asset, which
        // must go through the same transaction analysis as any other proposal (and so is never paid without asking while that is so).
        if (addrAmt.any { it.first.lockingScript().groupInfo(it.second) != null })
        {
            proposeSendTo()
            // The analysis counts only what this wallet funds; the request's own total is what the limits are about
            totalNexaSpent = total
        }
        return determineAction(domain)
    }

    /** The tokens the "/sendto" request sends now, by group (quantities as requested, or as the user edited them) */
    fun sendToTokens(): Map<GroupId, Long>
    {
        val ret = mutableMapOf<GroupId, Long>()
        for (l in sendToLines)
        {
            val g = l.groupId ?: continue
            val t = l.tokens.value
            if (t > 0) ret[g] = (ret[g] ?: 0L) + t
        }
        return ret
    }

    /** True if the "/sendto" request pays more than one destination (ignoring the assets the addresses carry) */
    fun sendToHasSeveralDestinations(): Boolean = sendToLines.map { it.destination.toHex() }.distinct().size > 1

    /** The native coin the "/sendto" request asks for, not counting the negligible dust that carries assets */
    fun sendToNative(): Long = (proposedDestinations ?: listOf()).sumOf { (pa, amt) ->
        val carriesAsset = pa.lockingScript().groupInfo(amt) != null
        if (carriesAsset && (amt > 0) && (amt <= dust(pa.blockchain))) 0L else amt
    }

    /** True if the "/sendto" request sends anything at all now (0 quantities are dropped) */
    fun sendToSendsAnything(): Boolean = sendToLines.any { it.output(chainSelector ?: it.address.blockchain) != null }

    /** The assets [acc] holds less of than the "/sendto" request sends: (group, how many the account holds) */
    fun sendToShortfalls(acc: Account): List<Pair<GroupId, Long>> =
        sendToTokens().mapNotNull { (gid, qty) ->
            val held = tokensHeld(acc.wallet, gid)
            if (held < qty) Pair(gid, held) else null
        }

    /** Build the "/sendto" transaction from [sendToLines] (dropping everything that sends nothing), complete it, and make it the proposal */
    private fun proposeSendTo()
    {
        val cs = chainSelector ?: throw BadCryptoException(i18n(S.badCryptoCode))
        val tx = txFor(cs)
        for (l in sendToLines)
        {
            val (script, amt) = l.output(cs) ?: continue
            tx.add(txOutputFor(cs, amt, script))
        }
        inputSatoshis = 0
        // The wallet pays the tokens too: without FUND_GROUPS only native coin is added, leaving the tokens unfunded (an invalid tx)
        tflags = TDPP_FLAG_FUND_GROUPS
        proposalLock.lock {
            val fp = spendableFingerprint(getRelevantAccount().wallet)
            publish(tx, attemptCompletion(tx), fp)
        }
    }

    fun handleAddressInfoRequest(uri: Uri): TdppAction
    {
        parseCommonFields(uri)
        val d = domain
        if (d == null) throw TdppException(S.BadWebLink, "bad domain")

        val bc = uri.getQueryParameter("blockchain") ?: chainToURI[ChainSelector.NEXA]
        chainSelector = uriToChain[bc]
        if (chainSelector == null) throw TdppException(S.BadWebLink, "unknown blockchain")

        uniqueAddress = uri.getQueryParameter("unique").toBoolean() ?: false

        return TdppAction.ACCEPT
    }

    fun handleAssetInfoRequest(uri: Uri): TdppAction
    {
        parseCommonFields(uri)
        val d = domain
        if (d == null) throw TdppException(S.BadWebLink, "bad domain")

        // Nothing is shared: other assets are denied, and so are the domain's own (or it has none, and is not proving any)
        if ((d.assetInfo == TdppAction.DENY) &&
          ((d.ownAssetInfo == TdppAction.DENY) || (d.controlledGroups.isEmpty() && (uri.getQueryParameter(ASSET_CONTROL_PROOF_PARAM) == null))))
        {
            denyReason = i18n(S.TpDeniedByServiceSettings)
            return TdppAction.DENY
        }

        val scriptTemplateHexList = assetFilterParameters(uri)
        if (scriptTemplateHexList.isEmpty())
        {
            throw TdppException(S.BadWebLink, "missing 'af' parameter")
        }

        val chalbyStr = uri.getQueryParameter("chalby")
        val chalby = chalbyStr?.fromHex()

        val acc = getRelevantAccount(d.accountName)
        val wal = acc.wallet
        val challengerId = host?.toByteArray()

        // The domain may prove it controls assets, so that their records follow its "own assets" policy (spec dpp.md, Asset Control Proof)
        uri.getQueryParameter(ASSET_CONTROL_PROOF_PARAM)?.let { learnAssetControl(d, it, wal) }

        val matches = mutableListOf<TricklePayAssetInfo>()
        val seen = mutableSetOf<String>()
        var anyAsk = false
        var anyDenied = false
        val filters = scriptTemplateHexList.map { SatoshiScript(chainSelector ?: wal.chainSelector, SatoshiScript.Type.SATOSCRIPT, it.fromHex()) }

        for (stemplate in filters)
        {
            LogIt.info(sourceLoc() + ": Asset filter: " + stemplate.toHex() + " ASM: " + stemplate.toAsm())

            wal.forEachUtxo { spendable ->
                val constraint = spendable.priorOutScript
                if (constraint.matches(stemplate, true) != null)
                {
                    val outpoint = spendable.outpoint!!
                    val serPrevout = spendable.prevout.BCHserialize(SerializationType.NETWORK).toHex()
                    // For now, also check that this output is an asset, not nexa.  Later we may want to allow provable nexa amounts...
                    val tmpl = constraint.parseTemplate(spendable.amount)
                    val gi = tmpl?.groupInfo
                    if (gi != null && !gi.isAuthority() && seen.add(outpoint.toHex()))  // an output that several filters match is sent once
                    {
                        val policy = if (d.ownsAsset(gi.groupId)) d.ownAssetInfo else d.assetInfo
                        if (policy == TdppAction.DENY) anyDenied = true
                        else
                        {
                            if (policy == TdppAction.ASK) anyAsk = true
                            matches.add(
                              TricklePayAssetInfo(
                                outpoint.toHex(), spendable.amount, serPrevout,
                                if (chalby != null && challengerId != null) makeChallengeTx(spendable, challengerId, chalby)?.toHex() else null,
                              )
                            )
                        }
                    }
                }
                else
                {
                    LogIt.info("Rejected: " + constraint.toHex() + "  ASM: " + constraint.toAsm())
                }
                false
            }
        }

        assetInfoList = TricklePayAssetList(matches)

        val result = when
        {
            anyAsk -> TdppAction.ASK
            matches.isNotEmpty() -> TdppAction.ACCEPT
            anyDenied -> TdppAction.DENY  // every asset it matched is one the user does not share with this domain
            // It matches nothing this wallet holds: answering says so, which follows the policy of the assets it asked about
            filters.all { f -> filterGroup(f)?.let { d.ownsAsset(it) } == true } -> d.ownAssetInfo
            else -> d.assetInfo
        }
        if (result == TdppAction.DENY) denyReason = i18n(S.TpDeniedByServiceSettings)
        return result
    }

    /**
     * Wait until [wal]'s blockchain has a P2P node to ask: without one, whether a proof's UTXOs exist cannot be known (and so the proof
     * would prove nothing).  Just after Wally starts, e.g. when a QR code opens it, it has none yet.  Checks every
     * [PROOF_NODE_WAIT_MILLIS], at most [PROOF_NODE_WAIT_TRIES] times; then gives up (the check goes ahead, and fails).
     */
    private fun awaitBlockchainNodes(wal: Wallet, h: String)
    {
        for (i in 1..PROOF_NODE_WAIT_TRIES)
        {
            if (wal.blockchain.req.net.numPeers() > 0) return
            if (i == 1) LogIt.info(sourceLoc() + ": $h's asset control proof waits for a blockchain node")
            millisleep(PROOF_NODE_WAIT_MILLIS.toULong())
        }
    }

    /** Verifies the asset control proof [apHex] (spec dpp.md, Asset Control Proof) against this wallet's challenge for [d], looking its
     * UTXOs up on [wal]'s blockchain (P2P), and remembers what it proves.  Without a challenge for [d], the proof is ignored. */
    fun learnAssetControl(d: TdppDomain, apHex: String, wal: Wallet, waitForNodes: Boolean = false): List<ControlledGroup>
    {
        val h = host ?: return listOf()
        if (!isDomainChallenge(d.domainchal))
        {
            LogIt.info(sourceLoc() + ": $h sent an asset control proof, but was given no challenge (it has not registered)")
            return listOf()
        }
        val proof = assetControlProofFromHex(chainSelector ?: wal.chainSelector, apHex) ?: return listOf()
        if (waitForNodes) awaitBlockchainNodes(wal, h)
        val proven = try { verifyAssetControlProof(proof, h, d.domainchal, wal.blockchain.req) }
        catch (e: Exception)
        {
            LogIt.info(sourceLoc() + ": cannot verify $h's asset control proof: $e")
            return listOf()
        }
        LogIt.info(sourceLoc() + ": $h proved it controls: ${proven.joinToString()}")
        if (proven.isEmpty()) return listOf()
        d.controlledGroups = mergeControlledGroups(d.controlledGroups, proven)
        tpDomains.save()
        return proven
    }

    /**
     * An Asset Authority Proof message (spec dpp.md, Asset Authority Proof) from a registered domain: verify its proof against this
     * wallet's challenge for the domain, and remember the groups it proves (as for an asset information request's proof).
     * Returns the groups it proves that the domain had not proven before (empty if it proves nothing new); throws if it proves nothing.
     * It may wait minutes for the blockchain's nodes (see [awaitBlockchainNodes]), so call it in a job.
     */
    fun handleAssetAuthorityProof(uri: Uri): List<ControlledGroup>
    {
        parseCommonFields(uri, autoCreateDomain = false)
        val d = domain ?: throw TdppException(S.UnknownDomainRegisterFirst, "no domain specified")
        if (!isDomainChallenge(d.domainchal)) throw TdppException(S.TpNoChallenge, "this wallet gave the domain no challenge")
        val ap = uri.getQueryParameter(ASSET_CONTROL_PROOF_PARAM) ?: throw TdppException(S.BadWebLink, "missing 'ap' parameter")
        val before = d.controlledGroups
        val proven = learnAssetControl(d, ap, getRelevantAccount(d.accountName).wallet, waitForNodes = true)
        if (proven.isEmpty()) throw TdppException(S.TpProofProvesNothing, "the proof proves nothing")
        return proven.filter { !before.covers(it.group) || (it.subgroups && before.none { b -> b.group == it.group && b.subgroups }) }
    }

    /** What an Asset Authority Proof Request asks this wallet to prove (see [handleAssetAuthorityProofRequest]): authorities covering
     * these assets (all, if none), with all of these flags, solving this challenge (null if there is none to solve) */
    var authorityProofAssets: List<GroupId> = listOf()
    var authorityProofFlags: ULong = 0UL
    var authorityProofChallenge: String? = null
    /** Is this session's request an Asset Authority Proof Request (so the asset information screen asks about administered assets)? */
    var isAuthorityProofRequest: Boolean = false

    /**
     * An Asset Authority Proof Request (spec dpp.md) from a registered domain: it asks this wallet to prove which asset authorities it holds.
     * That tells the domain which assets this wallet issues, so it follows the domain's policy for sharing other assets' records
     * ([TdppDomain.assetInfo]): for "ask", the user is asked on the asset information screen (see [isAuthorityProofRequest]).
     */
    fun handleAssetAuthorityProofRequest(uri: Uri): TdppAction
    {
        parseCommonFields(uri, autoCreateDomain = false)
        val d = domain ?: throw TdppException(S.UnknownDomainRegisterFirst, "no domain specified")
        if (sigOk == false)
        {
            denyReason = i18n(S.badSignature)
            return TdppAction.DENY
        }
        authorityProofAssets = try { indexedParameters(uri, ASSET_AUTHORITY_GROUP_PARAM).map { GroupId(it) } }
        catch (e: Exception) { throw TdppException(S.BadWebLink, "bad '$ASSET_AUTHORITY_GROUP_PARAM' parameter") }
        authorityProofFlags = uri.getQueryParameter(ASSET_AUTHORITY_FLAGS_PARAM)?.let {
            it.toULongOrNull() ?: throw TdppException(S.BadWebLink, "bad '$ASSET_AUTHORITY_FLAGS_PARAM' parameter")
        } ?: 0UL
        authorityProofChallenge = uri.getQueryParameter(DOMAIN_CHALLENGE_PARAM)?.takeIf { isDomainChallenge(it) }
          ?: d.domainchal.takeIf { isDomainChallenge(it) }
        isAuthorityProofRequest = true
        return when (d.assetInfo)
        {
            TdppAction.DENY -> { denyReason = i18n(S.TpDeniedByServiceSettings); TdppAction.DENY }
            else -> d.assetInfo
        }
    }

    /** Where this wallet replies to an Asset Authority Proof Request: the domain's assetAuthorityProof, with the request's cookie */
    private val authorityProofReplyUrl: String
        get() = "$replyProtocol://$hostAndPort$ASSET_AUTHORITY_PROOF_PATH?" + (if (cookieParam.isEmpty()) "" else "$cookieParam&")

    /**
     * Prove to the domain the authorities its Asset Authority Proof Request asks for: post a challenge transaction spending all of them
     * (spec dpp.md, Asset Authority Proof).  Returns how many it proves (0, and resultcode 304, if this wallet holds none that match).
     */
    fun acceptAssetAuthorityProofRequest(): Int
    {
        val d = domain ?: throw TdppException(S.BadWebLink, "bad domain")
        val chal = authorityProofChallenge
        if (chal == null)
        {
            respondWithError(authorityProofReplyUrl + "resultcode=305", "")
            throw TdppException(S.TpNoChallenge, "no challenge to solve")
        }
        val wal = getRelevantAccount(d.accountName).wallet
        val proof = makeAssetAuthorityProof(wal, authorityProofAssets, authorityProofFlags, host!!, chal)
        if (proof == null)
        {
            respondWithError(authorityProofReplyUrl + "resultcode=304", "")
            return 0
        }
        respondWith(authorityProofReplyUrl + "resultcode=200", proof.toHex())
        return proof.inputs.size
    }

    fun rejectAssetAuthorityProofRequest()
    {
        try { respondWithError(authorityProofReplyUrl + "resultcode=300", "") }
        catch (_: Exception) {}  // best effort
    }

    fun handleShareRequest(uri: Uri, then: ((what: Int)->Unit)? = null)
    {
        parseCommonFields(uri)

        /*  TODO -- right now always accepted because it comes from a QR code
        if (domain.infoRequest == TdppAction.DENY)
        {
            displayFragment(R.id.GuiTricklePayMain)
            return displayError(R.string.TpRequestAutoDeny)
        }
         */

        var whatInfo = uri.getQueryParameter("info")
        if (whatInfo == null)
        {
            whatInfo = "address"
        }

        val url = replyProtocol + "://" + hostAndPort + "/_share?" + cookieParam

        if (whatInfo == "address")
        {
            val addr = getRelevantAccount().currentReceive?.address?.toString()
            if (addr != null)
            {
                whenDone?.invoke(url, addr, true) ?: run {
                    wallyApp?.post(url, {
                        it.setBody(addr)
                    })
                }

                then?.invoke(S.Address)
            }
            else throw TdppException(S.NoAccounts, "no account to share an address from")
        }
        else if (whatInfo == "clipboard")
        {
            triggerClipboardAction {clipText ->
                if (clipText == null) then?.invoke(S.pasteIsEmpty)
                else
                {
                    whenDone?.invoke(url, clipText, true) ?: run {
                        wallyApp?.post(url) { hrb ->
                            hrb.setBody(clipText)
                        }
                    }
                    then?.invoke(S.clipboard)
                }
            }
        }
        else if (whatInfo == NFT_DATA_INFO)
        {
            handleNftDataRequest(uri, then)
        }
        else
        {
            then?.invoke(-1)
        }
    }

    /** Where [handleNftDataRequest] gets an asset's NFT data file (its zip): this wallet's copy, or null if it has none */
    var nftDataSource: (GroupId) -> ByteArray? = { gid -> cachedNftDataFile(gid) }
    /** How [handleNftDataRequest] sends one reply: POSTs [data] (a zip) to [url], or, if [data] is null, an error (the resultcode is in [url]) */
    var nftDataReply: (url: String, data: ByteArray?) -> Unit = { url, data ->
        if (data == null) respondWithError(url, "")
        else wallyApp?.post(url) { hrb ->
            hrb.contentType(ContentType.Application.Zip)
            hrb.setBody(data)
        }
    }

    /**
     * An NFT Data File Request (spec dpp.md): share?info=nftdata&gid=...[&gid0=...&gid1=...].  An asset's data file is public, so it is
     * shared without asking.  Each file goes in its own POST to /_share?info=nftdata&gid=<token id> (the zip is the body), and a
     * file this wallet does not have gets resultcode 404 instead.
     * Not supported over an Android intent (whenDone): its one reply cannot hold the files, so it gets resultcode 405.  Apps on the
     * device read the files from the wallet's documents provider instead.
     */
    fun handleNftDataRequest(uri: Uri, then: ((what: Int)->Unit)? = null)
    {
        whenDone?.let { wd ->
            LogIt.info(sourceLoc() + ": TDPP NFT data file request from $host over an intent: not supported")
            wd.invoke(nftDataUnsupportedReply(uri), "", false)
            return
        }
        val gids = try { indexedParameters(uri, NFT_DATA_GROUP_PARAM).map { GroupId(it) } }
        catch (e: Exception) { throw TdppException(S.BadWebLink, "bad '$NFT_DATA_GROUP_PARAM' parameter") }
        if (gids.isEmpty()) throw TdppException(S.BadWebLink, "no '$NFT_DATA_GROUP_PARAM' parameter")

        val base = "$replyProtocol://$hostAndPort/_share?info=$NFT_DATA_INFO" + (if (cookieParam.isEmpty()) "" else "&$cookieParam")
        var shared = 0
        for (gid in gids.distinct())
        {
            val url = base + "&$NFT_DATA_GROUP_PARAM=" + gid.toString().encodeURLParameter()
            val data = try { nftDataSource(gid) } catch (e: Exception) { null }
            if (data == null)
            {
                LogIt.info(sourceLoc() + ": TDPP NFT data file request from $host: no data file for $gid")
                nftDataReply("$url&resultcode=404", null)
            }
            else
            {
                LogIt.info(sourceLoc() + ": TDPP NFT data file request from $host: sharing ${data.size} bytes for $gid")
                shared++
                nftDataReply(url, data)
            }
        }
        if (shared > 0) then?.invoke(S.NFTs)
        else displayNotice(i18n(S.SharedNotification) % mapOf("what" to "0 " + i18n(S.NFTs)))
    }


    /** Will parse the string request and attempt an autopay.  Returns ASK if user needs to be asked.  Returns ACCEPT or DENY if
     * no need to ask and the request was accepted or denied.*/
    fun attemptAutopay(iuri: Uri): TdppAction
    {
        try
        {
            parseCommonFields(iuri, false)
        }
        catch(e: TdppException)
        {
            LogIt.info(sourceLoc() + ": TDPP payment request from ${iuri.host} refused: ${e.message}")
            denyReason = e.message
            return TdppAction.DENY
        }
        val result = handleSendToAutopay(iuri)
        if (result == TdppAction.ACCEPT)
            acceptSendToRequest()
        return result
    }

    /** Will parse the string request and attempt to autopay a special transaction.  Returns ASK if user needs to be asked.  Returns ACCEPT or DENY if
     * no need to ask and the request was accepted or denied.*/
    fun attemptSpecialTx(iuri: Uri): TdppAction
    {
        //val iuri: Uri = Uri.parse(req)
        try
        {
            parseCommonFields(iuri, false)
        }
        catch(e: TdppException)
        {
            LogIt.info(sourceLoc() + ": TDPP transaction request from ${iuri.host} refused: ${e.message}")
            denyReason = e.message
            return TdppAction.DENY
        }
        val result = handleTxAutopay(iuri)
        if (result == TdppAction.ACCEPT)
            acceptSpecialTx()
        return result
    }


    fun analyzeCompleteAndSignTx(tx: iTransaction, inputSatoshis: Long?, flags: Int?): TxAnalysisResults
    {
        val act = getRelevantAccount()
        val wal = act.wallet

        // Find out info about the outputs
        var outputSatoshis: Long = 0
        var receivingSats: Long = 0
        var sendingSats: Long = 0
        var receivingTokenTypes: Long = 0
        var sendingTokenTypes: Long = 0
        var imSpendingTokenTypes: Long = 0
        var iFunded: Long = 0
        val receivingTokenInfo = mutableMapOf<GroupId, Long>()
        val sendingTokenInfo = mutableMapOf<GroupId, Long>()
        val myInputTokenInfo = mutableMapOf<GroupId, Long>()

        val cflags = completionFlags(flags)

        // Look at the inputs and match with UTXOs that I have, so I have the additional info required to sign this input
        bindOwnInputs(tx, wal)

        // Complete and sign the transaction
        var completionException: Exception? = null
        try
        {
            wal.txCompleter(tx, 0, cflags, inputSatoshis, destinationAddress = payAddressOverride())
        }
        catch (e: Exception)  // Try to report on the tx even if we can't complete it.
        {
            completionException = e
        }

        var foreignUnsignedInputs = listOf<Int>()
        if (completionException != null)
            foreignUnsignedInputs = tx.inputs.withIndex().filter { it.value.script.size == 0 && wal.getTxo(it.value.spendable.outpoint!!) == null }.map { it.index }

        // LogIt.info("Completed tx: " + tx.toHex())

        for (inp in tx.inputs)
        {
            val address = inp.spendable.address
            if ((address != null) && (wal.isWalletAddress(address)))  // Is this coming from this wallet?
            {
                assert(inp.spendable.amount != -1L)  // Its -1 if I don't know the amount (in which case it ought to NOT be one of my inputs so should never happen)
                iFunded += inp.spendable.amount

                val iSuppliedTokens = inp.spendable.priorOutScript.groupInfo(inp.spendable.amount)
                if (iSuppliedTokens != null)
                {
                    imSpendingTokenTypes++
                    wallyApp?.assetManager?.track(iSuppliedTokens.groupId)
                    if (!iSuppliedTokens.isAuthority())
                        myInputTokenInfo[iSuppliedTokens.groupId] = (myInputTokenInfo[iSuppliedTokens.groupId] ?: 0) + iSuppliedTokens.tokenAmount
                }
            }
        }

        for (out in tx.outputs)
        {
            outputSatoshis += out.amount
            val address: PayAddress? = out.script.address
            val groupInfo: GroupInfo? = out.script.groupInfo(out.amount)

            if (address != null && wal.isWalletAddress(address))
            {
                receivingSats += out.amount
                if ((groupInfo != null) && (!groupInfo.isAuthority()))
                {
                    receivingTokenTypes++
                    wallyApp?.assetManager?.track(groupInfo.groupId)
                    receivingTokenInfo[groupInfo.groupId] = (receivingTokenInfo[groupInfo.groupId] ?: 0) + groupInfo.tokenAmount
                }
            }
            else
            {
                sendingSats += out.amount
                if ((groupInfo != null) && (!groupInfo.isAuthority()))
                {
                    wallyApp?.assetManager?.track(groupInfo.groupId)
                    sendingTokenTypes++
                    sendingTokenInfo[groupInfo.groupId] = (sendingTokenInfo[groupInfo.groupId] ?: 0) + groupInfo.tokenAmount
                }
            }
        }

        // Net ignores anything others are doing
        val myNetTokenInfo = mutableMapOf<GroupId, Long>()

        // Start with all that I received
        for ((k,v) in receivingTokenInfo.iterator())
        {
            val tmp = myNetTokenInfo.get(k) ?: 0L
            myNetTokenInfo[k] = tmp + v
        }
        // Subtract out what I spent
        for ((k,v) in myInputTokenInfo.iterator())
        {
            myNetTokenInfo[k] = (myNetTokenInfo.get(k) ?: 0L) - v
        }

        val avm = AssetViewModel(false)
        val alst = mutableListOf<AssetInfo>()
        for ((gid, amt) in myNetTokenInfo)
        {
            val ai = wallyApp?.assetManager?.assets[gid]  // This will always resolve because we call track above
            if (ai != null) alst.add(ai)
        }
        avm.amounts.value = myNetTokenInfo
        avm.assets.value = alst
        LogIt.info("trickle pay assets ${alst.size} myNetTokenInfo: ${myNetTokenInfo.size}\n$alst, ")

        return TxAnalysisResults(act, receivingSats, sendingSats, receivingTokenTypes, sendingTokenTypes, imSpendingTokenTypes, inputSatoshis, iFunded,
          myInputTokenInfo, sendingTokenInfo, receivingTokenInfo, myNetTokenInfo, avm, completionException, foreignUnsignedInputs)
    }
}


/** The kind of request a TDPP [path] is, for notifications (e.g. "Payment Request") */
fun tdppOperation(path: String?): Int = when (path)
{
    "/reg" -> S.TpRegistrationNotif
    "/sendto" -> S.PaymentRequest
    "/tx" -> S.SpecialTxNotif
    "/assets" -> S.AssetNotif
    "/address" -> S.TpAddressNotif
    "/share" -> S.TpShareNotif
    ASSET_AUTHORITY_PROOF_PATH -> S.TpAssetAuthorityProofNotif
    ASSET_AUTHORITY_PROOF_REQUEST_PATH -> S.TpAssetAuthorityProofRequestNotif
    else -> S.TpServiceRequestNotif
}

/** The reason to show the user for [e] */
fun tdppRejectionReason(e: Exception): String = when (e)
{
    is LibNexaExceptionI -> e.message  // its message is the translated error; its shortMsg is a detail for developers
    is LibNexaException -> e.shortMsg ?: e.message
    else -> e.message
} ?: i18n(S.unknownError)

/**
 * A TDPP request ([op], e.g. S.PaymentRequest) from [requester] was rejected without asking the user: tell them what was attempted and
 * [reason] it was rejected, with an alert and (if Wally is in the background) a notification.
 */
fun tdppRejected(op: Int, requester: String?, reason: String)
{
    val title = i18n(S.TpRequestRejected) % mapOf("op" to i18n(op))
    val detail = if (requester.isNullOrEmpty()) reason else i18n(S.TpRequestDetail) % mapOf("domain" to requester, "what" to reason)
    LogIt.info(sourceLoc() + ": TDPP $title: $detail")
    displayError(title, detail)
    try { notify(title, detail, false, replace = false, informational = true) }
    catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot notify the user of a rejected request: $e") }
}

/**
 * [tp]'s request ([op], e.g. S.PaymentRequest) was accepted without asking the user: unless its domain says not to
 * (TdppDomain.notifyAutoAccept), tell them [what] was done, with an alert and (if Wally is in the background) a notification.
 * The detail says who asked ("domain: what"), unless [whatOnly] (e.g. the full address that was shared).
 */
fun tdppAutoAccepted(tp: TricklePaySession, op: Int, what: String, whatOnly: Boolean = false)
{
    if (tp.domain?.notifyAutoAccept == false) return
    val title = i18n(S.TpRequestAutoAccepted) % mapOf("op" to i18n(op))
    val requester = tp.domainAndTopic.ifEmpty { tp.host ?: "" }
    val detail = if (whatOnly || requester.isEmpty()) what else i18n(S.TpRequestDetail) % mapOf("domain" to requester, "what" to what)
    tdppAutoAcceptNotice(title, detail)
}

/**
 * [tp]'s registration of a domain this wallet already has asked for nothing it does not already allow, so it was accepted as it is
 * (nothing changed, and the user was not asked): tell them, with an alert and (if Wally is in the background) a notification.
 */
fun tdppIgnoredRepeatRegistration(tp: TricklePaySession)
{
    val title = i18n(S.TpIgnoredRepeatRegistration)
    val detail = tp.domainAndTopic.ifEmpty { tp.host ?: "" }
    LogIt.info(sourceLoc() + ": TDPP $title: $detail")
    displayNotice(title, detail)
    try { notify(title, detail, false, replace = false, informational = true) }
    catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot notify the user of an ignored registration: $e") }
}

/**
 * [tp]'s transaction (or payment: [op]) was signed without asking the user: unless its domain says not to, tell them, titled shortly
 * ("Auto-accept Transaction"), with how it changes the wallet (TransactionHistory.summaryLine, e.g. "+100M Nexa, +3 assets").
 * [fallback] is said instead if the transaction is not known.
 */
fun tdppAutoAcceptedTx(tp: TricklePaySession, op: Int, fallback: String, paid: String? = null)
{
    if (tp.domain?.notifyAutoAccept == false) return
    val summary = try { tp.acceptedTx?.let { (wal, tx) -> wal.historyOf(tx).summaryLine() } }
    catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot summarize an accepted transaction: $e"); null }
    if (op == S.PaymentRequest)
    {
        // A payment: what it paid first, in its title, without the minus signs (a payment is paid out), e.g. "1K Nexa Payment Auto-approved",
        // then to whom
        val amt = summary?.split(", ")?.joinToString(", ") { it.removePrefix("-") } ?: paid ?: fallback
        tdppAutoAcceptNotice(i18n(S.TpAutoAcceptPayment) % mapOf("amt" to amt), i18n(S.TpPayNotifDetail) % mapOf("domain" to tp.domainAndTopic))
    }
    else tdppAutoAcceptNotice(i18n(S.TpAutoAcceptTx), summary ?: fallback)
}

private fun tdppAutoAcceptNotice(title: String, detail: String)
{
    LogIt.info(sourceLoc() + ": TDPP $title: $detail")
    displaySuccess(title, detail)
    try { notify(title, detail, false, replace = false, informational = true) }
    catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot notify the user of an accepted request: $e") }
}

/**
 * The user approved a request (an [op] from [requester]) from its notification, without opening Wally: [accept] it (true if it was), and
 * leave its screen.  If it cannot be accepted, the screen stays (the user can review it), and they are told why.  Returns true if it was
 * accepted (its notification then says so).
 */
fun tdppApproveFromNotification(op: Int, requester: String?, accept: () -> Boolean): Boolean
{
    try
    {
        if (accept())
        {
            nav.back()
            return true
        }
        return false
    }
    catch (e: Exception)
    {
        val title = i18n(S.TpApproveFailed) % mapOf("op" to i18n(op))
        val reason = tdppRejectionReason(e)
        val detail = if (requester.isNullOrEmpty()) reason else i18n(S.TpRequestDetail) % mapOf("domain" to requester, "what" to reason)
        LogIt.info(sourceLoc() + ": TDPP $title: $detail")
        displayError(title, detail)
        try { notify(title, detail, false, replace = false, informational = true) } catch (_: Exception) {}
        return false
    }
}

/** [amt] (finest units) formatted in [tp]'s account's currency */
/**
 * What [tp]'s "/sendto" request pays, for its notification: its native coin (e.g. "1,000.00 tNEX") and its assets: one asset by quantity and
 * ticker (e.g. "30 TOK"), several as "<N> asset types".  If it sends assets, the native coin carrying them (dust) is not mentioned.
 */
fun tdppSendToWhat(tp: TricklePaySession, assetInfo: (GroupId) -> AssetInfo? = appAssetInfo): String
{
    val assets = tp.sendToTokens()
    // The native coin it sends on its own (not the dust carrying assets)
    val native = if (assets.isEmpty()) tp.totalNexaSpent else tp.sendToLines.filter { it.groupId == null }.sumOf { it.native.value }
    val parts = mutableListOf<String>()
    if (assets.isEmpty() || (native > 0)) parts.add(tdppAmount(tp, native))
    if (assets.size == 1) assets.entries.first().let { (gid, amt) -> parts.add(assetAmountText(gid, amt, false, assetInfo)) }
    else if (assets.size > 1) parts.add(i18n(S.SummaryAssetTypes) % mapOf("num" to assets.size.toString()))
    return parts.joinToString(", ")
}

private fun tdppAmount(tp: TricklePaySession, amt: Long): String
{
    val acc = tp.getRelevantAccount()
    return acc.format(acc.fromFinestUnit(amt)) + " " + acc.currencyCode
}

/**
 * Handle the TDPP request [iuri].  A request that needs the user's decision opens its screen, with a notification (see ScreenNav.go);
 * one that is rejected without asking tells the user what was rejected and why (tdppRejected).
 */
fun HandleTdpp(iuri: Uri, then: ((String, String, Boolean?)->Unit)?= null): Boolean
{
    val bkg = wallyApp!!.amIbackground()  // if the app is backgrounded, we need to notify and not just change the GUI
    val scheme = iuri.scheme
    val path = iuri.path

    // For certain screens, just ignore duplicate requests
    var superseded = false
    if (nav.currentScreen.value == ScreenId.SpecialTxPerm)
    {
        val ctp = nav.curData.value as? TricklePaySession
        if (ctp != null)
        {
            if (ctp.proposalUrl == iuri) return false
            // A different transaction request from the same site while its previous one is still being shown: the site has moved on
            // (a new game, a re-issued offer), so drop the old proposal rather than stacking the two.
            if (path == "/tx" && ctp.originalTx != null && ctp.host == iuri.host && (ctp.topic ?: "") == (iuri.getQueryParameter("topic") ?: ""))
            {
                LogIt.info(sourceLoc() + ": TDPP request from ${ctp.host} supersedes the proposal being shown")
                ctp.supersede()
                nav.back()
                superseded = true
            }
        }
    }

    if (scheme?.lowercase() == TDPP_URI_SCHEME)
    {
        val op = tdppOperation(path)
        val requester = iuri.host
      try
      {
        // "cnx": also open a connection to the requester, whatever else this request does, even if the rest of it fails (spec dpp.md,
        // Optional Common Fields).  The "/lp" request below is only a connection, and opens it itself.
        if (path != "/lp") iuri.getQueryParameter("cnx")?.let { openTdppConnection(iuri, it) }
        val tp = TricklePaySession(wallyApp!!.tpDomains, then)
        // A registration does not store a domain this wallet does not have: the user has not accepted it yet
        tp.parseCommonFields(iuri, true, storeNewDomain = (path != "/reg"))
        val address = iuri.getQueryParameter("addr")
        if (path == "/reg")  // Handle registration
        {
            tp.proposedDomainChanges?.addr?.let {paddr ->
                tp.domain?.addr?.let {
                    if (it != paddr)  // If we have all this info, they better be the same
                    {
                        throw TdppException(S.badAddress, "Domain signing address is inconsistent with what was registered.")
                    }
                }
            }

            if (tp.sigOk == true)  // Registration requires a good signature
            {
                val current = tp.domain
                if (!tp.newDomain && (current != null))
                {
                    // A domain this wallet already has: its current state, with the limits this registration raises (never lowers)
                    val proposed = current.copyOf()
                    val raised = proposed.applyRegistration(iuri)
                    if (raised.isEmpty())
                    {
                        // It already allows all that the registration asks for: accepted as it is, without asking (a no-op), and said so
                        tp.acceptRegistration(proposed)
                        tdppIgnoredRepeatRegistration(tp)
                        return true
                    }
                    tp.registrationRaised = raised
                    tp.proposedDomainChanges = proposed
                }
                else tp.proposedDomainChanges = TdppDomain(iuri)
            }
            else
            {
                tdppRejected(op, requester, i18n(S.badSignature))
                return false
            }

            clearAlerts()  // If the user explicitly moved to a different screen, they must be aware of the alert
            nav.go(ScreenId.TricklePayRegistrations, data = tp)
            val regContent = tp.proposedDomainChanges?.let { d -> d.domain + (if (d.topic.isNotEmpty()) ": " + d.topic else "") } ?: (requester ?: "")
            nav.go(ScreenId.TricklePayRegistrations, screenSubState = "true".toByteArray(), data = tp, notifyTitle = S.TpRegistrationNotif, notifyContent = regContent,
              notifyApprove = {
                  tdppApproveFromNotification(op, requester) {
                      val d = tp.proposedDomainChanges ?: return@tdppApproveFromNotification false
                      tp.acceptRegistration(d)  // as its screen's Accept (or, for a service Wally has, Done)
                      displaySuccess(S.TpRegAccepted)
                      true
                  }
              })
            return true
        }
        if (path == "/sendto")
        {
            try
            {
                val result = tp.attemptAutopay(iuri)
                val acc = tp.getRelevantAccount()
                val amtS: String = acc.format(acc.fromFinestUnit(tp.totalNexaSpent)) + " " + acc.currencyCode
                when(result)
                {
                    TdppAction.ASK ->
                    {
                        if (bkg) platformNotification(i18n(S.PaymentRequest), i18n(S.AuthAutopay) % mapOf("domain" to tp.domainAndTopic, "amt" to amtS), iuri.toString())
                        // e.g. "1,000.00 tNEX Payment Request" / "To example.com:shop"
                        nav.go(ScreenId.SendToPerm, data = tp, notifyContent = i18n(S.TpPayNotifDetail) % mapOf("domain" to tp.domainAndTopic),
                          notifyTitleText = i18n(S.TpPayNotifTitle) % mapOf("amt" to tdppSendToWhat(tp)),
                          // Approving pays what the request asks (an editable one has no amounts until the user enters them: only Review)
                          notifyApprove = if (tp.sendToEditable) null else ({
                              tdppApproveFromNotification(op, requester) {
                                  tp.acceptSendToRequest()
                                  displaySuccess(S.TpSendRequestAccepted)
                                  true
                              }
                          }))
                        return false
                    }
                    TdppAction.ACCEPT ->
                    {
                        // TODO since this was auto-accepted, uri should go to the configuration page to stop auto-accepting
                        tdppAutoAcceptedTx(tp, op, i18n(S.TpAutoPaid) % mapOf("amt" to amtS), paid = amtS)
                        return true
                    }

                    TdppAction.DENY ->
                    {
                        tdppRejected(op, requester, tp.denyReason ?: i18n(S.TpRequestAutoDeny))
                        return true  // true because "autoHandle" returns whether the intent was "handled" automatically -- denial is handling it
                    }
                }
            }
            catch (e:WalletNotEnoughBalanceException)
            {
                tdppRejected(op, requester, i18n(S.insufficentBalance) + " (" + tdppRejectionReason(e) + ")")
                return false
            }
            catch (e:WalletNotEnoughTokenBalanceException)
            {
                tdppRejected(op, requester, i18n(S.insufficentBalance) + " (" + tdppRejectionReason(e) + ")")
                return false
            }
        }
        if (path == "/lp")  // we are already connected which is how this being called in the app context
        {
            //displayNotice(S.connected)
            // An open connection for this session is left as it is (spec dpp.md)
            if (!isTdppConnectionOpen(tp.replyProtocol, tp.hostAndPort, tp.cookie))
                wallyApp?.accessHandler?.startLongPolling(tp.replyProtocol, tp.hostAndPort, tp.cookie, tp.topic)
            displaySuccess(S.trying)
            return true
        }
        if (path == "/share")
        {
            tp.handleShareRequest(iuri) {
                if (it != -1)
                {
                    val msg: String = i18n(S.SharedNotification) % mapOf("what" to i18n(it))
                    if (tp.domain?.notifyAutoAccept == false) displayNotice(msg)  // it was asked for by scanning, so say it was done
                    else tdppAutoAccepted(tp, op, msg)
                }
                else tdppRejected(op, requester, i18n(S.TpUnsupportedRequest) % mapOf("path" to "share " + (iuri.getQueryParameter("info") ?: "")))
            }
        }
        else if (path == "/address")
        {
            val result = tp.handleAddressInfoRequest(iuri)

            when(result)
            {
                TdppAction.ASK ->  // ADDRESS
                {
                    TODO("always accept for now")
                    /*
                    var intent = Intent(this, TricklePayActivity::class.java)
                    intent.data = Uri.parse(intentUri)
                    if (act != null) autoPayNotificationId =
                      notifyPopup(intent, i18n(R.string.TpAssetInfoRequest), i18n(R.string.fromColon) + tp.domainAndTopic, act, false, autoPayNotificationId)
                    return false

                     */
                }
                TdppAction.ACCEPT -> // ADDRESS
                {
                    tp.acceptAddressRequest()
                    // Which address was shared, in full
                    val shared = tp.domain?.lastPayAddress?.ifEmpty { null }
                    tdppAutoAccepted(tp, op, shared ?: i18n(S.TpAutoSharedAddress), whatOnly = (shared != null))
                    return true
                }

                TdppAction.DENY ->
                {
                    tp.rejectAddressRequest()
                    tdppRejected(op, requester, tp.denyReason ?: i18n(S.TpRequestAutoDeny))
                    return true // true because "autoHandle" returns whether the intent was "handled" automatically -- denial is handling it
                }
            }
        }
        else if (path == "/assets")
        {
            // Repeated asset info requests makes no sense, just ignore if I'm already in the asset info page
            if (nav.currentScreen.value == ScreenId.AssetInfoPerm)
            {
                return false
            }
            val result = tp.handleAssetInfoRequest(iuri)

            when(result)
            {
                TdppAction.ASK ->  // ASSETS
                {
                    nav.go(ScreenId.AssetInfoPerm, data = tp, notifyContent = tp.domainAndTopic,
                      notifyApprove = {
                          tdppApproveFromNotification(op, requester) {
                              val details = tp.acceptAssetRequest()
                              displaySuccess(S.TpAssetRequestAccepted, details)
                              true
                          }
                      })
                }
                TdppAction.ACCEPT -> // ASSETS
                {
                    tp.acceptAssetRequest()
                    tdppAutoAccepted(tp, op, i18n(S.TpAutoSharedAssets) % mapOf("num" to (tp.assetInfoList?.assets?.size ?: 0).toString()))
                    return true
                }

                TdppAction.DENY ->
                {
                    tp.rejectAssetRequest()
                    tdppRejected(op, requester, tp.denyReason ?: i18n(S.TpRequestAutoDeny))
                    return true  // true because "autoHandle" returns whether the intent was "handled" automatically -- denial is handling it
                }
            }
        }
        else if (path == ASSET_AUTHORITY_PROOF_PATH)  // the domain proves it holds asset authorities (spec dpp.md, Asset Authority Proof)
        {
            // A proof is not something the user accepts, so it is never reported to them (neither when it proves something nor when it
            // fails): it only tells this wallet which of the domain's assets are its own (shown in the service's settings).
            // Checking it asks the blockchain's nodes, waiting for one if there is none yet, so it is checked in a job.
            wallyApp!!.later {
                try
                {
                    val learned = tp.handleAssetAuthorityProof(iuri)
                    LogIt.info(sourceLoc() + ": TDPP asset authority proof from $requester (topic '${tp.topic ?: ""}'): ${learned.size} newly proven asset groups")
                }
                catch (e: Exception)
                {
                    LogIt.info(sourceLoc() + ": TDPP asset authority proof from $requester (topic '${tp.topic ?: ""}') proves nothing: $e")
                }
            }
            return true
        }
        else if (path == ASSET_AUTHORITY_PROOF_REQUEST_PATH)  // the domain asks this wallet to prove its asset authorities
        {
            // As for asset info requests, a repeat while the user is being asked is ignored
            if (nav.currentScreen.value == ScreenId.AssetInfoPerm) return false
            when (tp.handleAssetAuthorityProofRequest(iuri))
            {
                TdppAction.ASK ->  // asked on the asset information screen, as "which assets you administer"
                {
                    nav.go(ScreenId.AssetInfoPerm, data = tp, notifyContent = tp.domainAndTopic,
                      notifyApprove = {
                          tdppApproveFromNotification(op, requester) {
                              val n = tp.acceptAssetAuthorityProofRequest()
                              displaySuccess(if (n > 0) i18n(S.TpProvedAuthorities) % mapOf("num" to n.toString()) else i18n(S.TpNoAuthoritiesToProve))
                              true
                          }
                      })
                }
                TdppAction.ACCEPT ->
                {
                    val n = tp.acceptAssetAuthorityProofRequest()
                    tdppAutoAccepted(tp, op, if (n > 0) i18n(S.TpProvedAuthorities) % mapOf("num" to n.toString()) else i18n(S.TpNoAuthoritiesToProve))
                }
                else ->
                {
                    tp.rejectAssetAuthorityProofRequest()
                    tdppRejected(op, requester, tp.denyReason ?: i18n(S.TpRequestAutoDeny))
                }
            }
            return true
        }
        else if (path == "/tx")
        {
            val result = try
            {
                tp.attemptSpecialTx(iuri)
            }
            catch (e: Exception)
            {
                if (superseded) displayNotice(S.TpProposalSuperseded)  // the proposal that was on screen is gone whatever became of the replacement
                throw e
            }
            if (superseded && result != TdppAction.ASK) displayNotice(S.TpProposalSuperseded)  // for ASK it is shown after nav.go, which clears alerts
            when(result)
            {
                TdppAction.ASK ->  // special tx
                {
                    // Approving signs it, unless its account must be unlocked first (then the user must open Wally: only Review)
                    val locked = tp.proposalAnalysis.value?.account?.locked ?: true
                    nav.go(ScreenId.SpecialTxPerm, data = tp, notifyContent = tp.domainAndTopic,
                      notifyApprove = if (locked) null else ({
                          tdppApproveFromNotification(op, requester) {
                              // Not accepted while the wallet re-checks it (e.g. its funds): the screen stays, for the user to review
                              if (tp.tryAccept()) true else { displayNotice(S.TpRecheckingFunds); false }
                          }
                      }))
                    if (superseded) displayNotice(S.TpProposalSuperseded)
                    return false
                }
                TdppAction.ACCEPT ->  // special tx auto accepted
                {
                    // attemptSpecialTx has already accepted (signed and submitted) it
                    tdppAutoAcceptedTx(tp, op, i18n(S.TpAutoSignedTx) % mapOf("amt" to tdppAmount(tp, tp.totalNexaSpent)))
                }
                // special tx auto-deny
                TdppAction.DENY ->
                {
                    tp.rejectSpecialTx()
                    tdppRejected(op, requester, tp.denyReason ?: i18n(S.TpRequestAutoDeny))
                    return true // true because "autoHandle" returns whether the intent was "handled" automatically -- denial is handling it
                }
            }
        }
        else
        {
            tdppRejected(op, requester, i18n(S.TpUnsupportedRequest) % mapOf("path" to (path ?: "")))
        }
      }
      catch (e: Exception)
      {
          // Nothing was shown to the user (a screen asking them would have returned above), so they are told it was rejected and why
          LogIt.info(sourceLoc() + ": TDPP request $iuri rejected: $e")
          tdppRejected(op, requester, tdppRejectionReason(e))
          return false
      }
    }
    return false
}


// ---------- TDPP submit-and-confirm helper ----------

private const val TDPP_NETWORK_TIMEOUT_MS: ULong = 60_000UL

private val tdppPendingLock = Mutex()
private val tdppPendingIdems = mutableSetOf<Hash256>()

fun isTdppPending(idem: Hash256): Boolean = tdppPendingLock.lock { tdppPendingIdems.contains(idem) }
private fun registerTdppPending(idem: Hash256)
{
    tdppPendingLock.lock { tdppPendingIdems.add(idem) }
}

private fun deregisterTdppPending(idem: Hash256)
{
    tdppPendingLock.lock { tdppPendingIdems.remove(idem) }
}

/**
 * Submit a TDPP-completed tx and resolve to a user-facing outcome.
 * Owns all user-facing feedback for this tx (success animation, error/warning/notice displays).
 *
 *  - completed = true  → the tx is fully signed. Success is shown once, as soon as the wallet
 *                        observes the tx land in the mempool (confirmedHeight == -1). The wallet
 *                        observer then stays registered (keeping the idem in tdppPendingIdems so
 *                        account.kt stays quiet) until the tx is mined, at which point it releases
 *                        the guard without re-animating. Originator response is advisory on success
 *                        and authoritative on error. 60s timeout fallback if the tx is never seen.
 *  - completed = false → the tx is a partial (firm offer / multi-party proposal). Nobody can
 *                        broadcast it as-is, and the buyer's eventual completion will have a
 *                        different idem so the wallet observer can never match. Originator
 *                        response is the only signal — no observer, no timeout.
 */
fun submitTdppCompletion(
  pTx: iTransaction,
  wallet: Wallet,
  completed: Boolean,
  noPost: Boolean,
  replyProtocol: String,
  hostAndPort: String,
  cookieParam: String,
)
{
    val idem = pTx.idem
    val resolved = atomic(false)
    val handleRef = atomic(-1)

    registerTdppPending(idem)

    fun cleanup()
    {
        deregisterTdppPending(idem)
        val h = handleRef.value
        if (h >= 0) wallet.removeOnWalletChange(h)
    }

    LogIt.info(sourceLoc() + " TDPP submit: idem=${idem.toHex()} completed=$completed noPost=$noPost hostAndPort=$hostAndPort")

    //Setup callback handlers and timeout
    if (completed)
    {
        // walletChanged is invoked with a non-null list at only a couple of sites in libnexakotlin;
        // the majority of invocations pass null. Look the tx up by idem on every callback so we don't
        // miss a state change that's signaled by a null-payload notification.
        handleRef.value = wallet.setOnWalletChange { _, _ ->
            val txh = wallet.getTx(idem) ?: return@setOnWalletChange
            val height = txh.confirmedHeight   // -1 = mempool, >0 = mined, Long.MIN_VALUE = rejected


            //REJECTED
            if (height == Long.MIN_VALUE)
            {
                // Network refused or evicted the tx.
                if (resolved.compareAndSet(false, true))
                {
                    // Same UI-settle race as the eviction handler at account.kt:446-450.
                    laterJob {
                        millisleep(1000U)
                        tdppRejected(S.SpecialTxNotif, hostAndPort, i18n(S.staleTransaction))
                    }
                }
                cleanup()
                return@setOnWalletChange
            }

            // ACCEPTED (mempool)
            // The accepted tx is in our wallet (mempool). Show acceptance success exactly once;
            // `resolved` gates against the repeated walletChange callbacks fired by unrelated
            // transactions -- getTx returns our tx every time, but we act only on the first.
            if (resolved.compareAndSet(false, true))
            {
                LogIt.info(sourceLoc() + " TDPP accepted: idem=${idem.toHex()} height=$height")
                laterJob {
                    specialTxSuccessAnimationIsPlaying.update { it + 1 }
                    // nav.back() runs clearScreenAlerts() right after acceptSpecialTx returns
                    // (ActionPermissionScreens.kt:379-382). If the wallet observer fires before that
                    // happens, the alert gets cleared. Delay so clearScreenAlerts runs first.
                    millisleep(1000U)
                    displaySuccess(S.TpTxAccepted)
                }
            }

            // Keep account.kt's cb1 suppressed (idem stays in tdppPendingIdems) for the ENTIRE
            // window in which cb1 could fire its receive animation -- which is while
            // confirmedHeight >= curHeight-1 (the tx is at the tip or one block below; see
            // account.kt:446). Releasing only once the tx is buried deeper than that makes the
            // suppression independent of callback ordering, of relatedTo persistence, and of
            // interestingTx re-processing the tx on the next block (wallet.kt:6215): while the tx is
            // still in that window cb1 skips it on the idem regardless of who runs first.
            if (height > 1 && wallet.blockchain.curHeight - height > 1) cleanup()
        }

        laterJob("tdppTimeout") {
            millisleep(TDPP_NETWORK_TIMEOUT_MS)
            if (resolved.compareAndSet(false, true))
            {
                LogIt.warning(sourceLoc() + " TDPP network timeout: idem=${idem.toHex()} not observed on network within ${TDPP_NETWORK_TIMEOUT_MS}ms")
                cleanup()
                tdppRejected(S.SpecialTxNotif, hostAndPort, i18n(S.TpNetworkTimeout))
            }
        }
    }
    // For !completed (partial tx): no observer, no timeout — the originator response below is the
    // only signal. The eventual broadcast (after a buyer completes the offer) will have a different
    // idem than pTx.idem so an observer here would never match anyway.

    // Only broadcast a fully-signed tx. Matches the original code's `if (completed) wallet.send(...)`
    // structure — partial txs can't be broadcast as-is.
    if (completed && !noPost)
    {
        try
        {
            wallet.send(pTx)
        }
        catch (e: Exception)
        {
            logThreadException(e)
            if (resolved.compareAndSet(false, true))
            {
                cleanup()
                // This branch runs synchronously inside acceptSpecialTx, before nav.back().
                // Defer the alert past the impending clearScreenAlerts to avoid losing it.
                laterJob {
                    millisleep(1000U)
                    tdppRejected(S.SpecialTxNotif, hostAndPort, tdppRejectionReason(e))
                }
            }
            return
        }
    }

    if (hostAndPort.isNotBlank())
    {
        val txHex = pTx.toHex()
        laterJob("tdppOriginatorPost") {
            val req = Url(replyProtocol + "://" + hostAndPort + "/tx?tx=" + txHex + "&" + cookieParam)
            LogIt.info("Sending special tx response: $req")
            val data: String = try
            {
                req.readText(HTTP_REQ_TIMEOUT_MS)
            }
            catch (e: Exception)
            {
                LogIt.info("Error submitting transaction: " + e.message)
                if (resolved.compareAndSet(false, true))
                {
                    cleanup()
                    millisleep(1000U)
                    tdppRejected(S.SpecialTxNotif, hostAndPort, i18n(S.WebsiteUnavailable))
                }
                return@laterJob
            }
            LogIt.info(sourceLoc() + " TP originator response: $data")

            when (classifyOriginatorReply(data))
            {
                OriginatorReply.UNKNOWN_SESSION ->
                    if (resolved.compareAndSet(false, true))
                    {
                        LogIt.info(sourceLoc() + " TDPP originator response classified as unknown-session")
                        cleanup()
                        // The server never stored the transaction, so nothing can ever complete it: free the coins it was holding
                        if (!completed || noPost) TdppPartialLedger.releaseFor(wallet, pTx)
                        millisleep(1000U)
                        tdppRejected(S.SpecialTxNotif, hostAndPort, i18n(S.TpNoSession))
                    }

                OriginatorReply.REJECTED ->
                {
                    if (resolved.compareAndSet(false, true))
                    {
                        LogIt.info(sourceLoc() + " TDPP originator response classified as reject: $data")
                        cleanup()
                        millisleep(1000U)
                        // The site's own reason, e.g. "Error: already used"
                        tdppRejected(S.SpecialTxNotif, hostAndPort, data.ifBlank { i18n(S.badTransaction) })
                    }
                }

                OriginatorReply.ACCEPTED ->
                {
                    if (!completed)
                    {
                        // Partial tx — the originator stored the offer, but no transaction has
                        // actually happened (and may never). Acknowledge the listing with a
                        // green banner but NO success animation (which would imply a completed
                        // on-chain tx).
                        if (resolved.compareAndSet(false, true))
                        {
                            LogIt.info(sourceLoc() + " TDPP partial-tx submission accepted by originator")
                            cleanup()
                            millisleep(1000U)
                            displaySuccess(S.TpPartialSubmitted)
                        }
                    }
                    else
                    {
                        // Completed tx — originator's positive response is advisory; wait for the
                        // wallet observer or timeout to resolve.
                        LogIt.info(sourceLoc() + " TDPP originator accepted submission; awaiting network confirmation for idem=${idem.toHex()}: $data")
                    }
                }
            }
        }
    }
}

enum class OriginatorReply { UNKNOWN_SESSION, REJECTED, ACCEPTED }

/** Unrecognised replies count as accepted */
/** True if there is an open long poll connection to [hostAndPort] with this protocol, for this session ([cookie]) */
fun isTdppConnectionOpen(proto: String, hostAndPort: String, cookie: String?): Boolean
{
    val lpi = wallyApp?.accessHandler?.activeTo(hostAndPort, cookie) ?: return false
    return lpi.active && (lpi.hostPort == hostAndPort) && (lpi.proto == proto) && (lpi.cookie == cookie)
}

/**
 * Open the connection that the request [uri]'s "cnx" field ([cnx]) asks for (spec dpp.md, Optional Common Fields): to the request's
 * host, for its session (cookie), with its reply protocol (rproto, else as replies go: see TricklePaySession.replyProtocol).  Only "lp" (long poll) is defined: an unsupported
 * protocol, or a request without a cookie, opens nothing.  An open connection for the same session is not reopened.
 * This needs nothing else from the request, so it works even if the rest of the request cannot be handled.
 * Returns true if a connection was opened.
 */
fun openTdppConnection(uri: Uri, cnx: String): Boolean
{
    val host = uri.host ?: return false
    if (cnx != "lp")
    {
        LogIt.info(sourceLoc() + ": ignoring unsupported TDPP connection protocol '$cnx' from $host")
        return false
    }
    val cookie = uri.getQueryParameter("cookie")
    if (cookie.isNullOrEmpty())
    {
        LogIt.info(sourceLoc() + ": TDPP request from $host asks for a connection, but has no cookie to identify it")
        return false
    }
    // As replies to the request go (see TricklePaySession.replyProtocol)
    val proto = uri.getQueryParameter("rproto") ?: uri.scheme?.takeIf { it.lowercase() != TDPP_URI_SCHEME } ?: TDPP_DEFAULT_PROTOCOL
    val hostAndPort = if (uri.port == -1) host else "$host:${uri.port}"
    if (isTdppConnectionOpen(proto, hostAndPort, cookie))
    {
        LogIt.info(sourceLoc() + ": TDPP connection to $hostAndPort for this session is already open")
        return false
    }
    val ah = wallyApp?.accessHandler ?: return false
    ah.startLongPolling(proto, hostAndPort, cookie, uri.getQueryParameter("topic"))
    return true
}

/**
 * The domain challenges this wallet gives [host] (port ignored) when a connection to it opens, by topic: for a connection with a [topic],
 * that topic's service (if this wallet has it); without one, every service of the host, so that the host can prove its asset authorities to
 * each.  A service that this wallet has given no challenge yet (e.g. one made by an identity login) is given one now.
 */
fun connectionDomainChallenges(host: String, topic: String?): Map<String, String>
{
    val tpd = wallyApp?.tpDomains ?: return mapOf()
    tpd.load()
    val h = hostOf(host)
    val services = tpd.domains.value.values.filter { (it.domain == h) && ((topic == null) || (it.topic == topic)) }
    var changed = false
    for (d in services) if (!isDomainChallenge(d.domainchal))
    {
        d.domainchal = newDomainChallenge()
        changed = true
    }
    if (changed) tpd.save()
    return services.associate { it.topic to it.domainchal }
}

/**
 * What to add to a connection's first poll of [url] (spec dpp.md, Polling): each challenge of [connectionDomainChallenges] with its topic,
 * as domainchal/topic, then domainchal0/topic0, domainchal1/topic1, ...  "" if this wallet has no service of the host.
 */
fun domainChallengeParam(url: String, topic: String?): String
{
    val host = try { Uri.parse(url).host } catch (_: Exception) { null } ?: return ""
    val chals = connectionDomainChallenges(host, topic).entries.toList()
    return chals.mapIndexed { i, (t, chal) ->
        val n = if (i == 0) "" else (i - 1).toString()
        "&$DOMAIN_CHALLENGE_PARAM$n=$chal&topic$n=${t.urlEncode()}"
    }.joinToString("")
}

/** A request's "editable" field: present with no value, or "true" (spec: dpp.md, Pay To Address Request) */
fun isEditableFlag(uri: Uri): Boolean
{
    if (!uri.getQueryParameterNames().contains("editable")) return false
    val v = uri.getQueryParameter("editable") ?: return true
    return v.isEmpty() || v.lowercase() == "true"
}

/** How many tokens of [groupId] [wallet] holds and can spend (not authorities, nor time-locked) */
fun tokensHeld(wallet: Wallet, groupId: GroupId): Long
{
    var ret = 0L
    wallet.forEachUtxo { sp ->
        val gi = sp.groupInfo()
        if ((gi != null) && (gi.groupId == groupId) && !gi.isAuthority() &&
          (sp.priorOutScript.parseTemplate(sp.amount)?.templateHash?.toHex() != TimeLockVaultDestination.TIME_LOCK_TEMPLATE_SCRIPT_HASH))
            ret += gi.tokenAmount
        false
    }
    return ret
}

/**
 * One output of a TDPP "/sendto" request: its [address] (which may carry an asset, [groupId]), and the quantities it sends, in finest
 * units.  When the request is "editable" the user changes [native] and [tokens]; 0 means none.
 */
class SendToLine(val address: PayAddress, requestedNative: Long, val groupId: GroupId?, requestedTokens: Long)
{
    val native = MutableStateFlow(requestedNative)
    val tokens = MutableStateFlow(requestedTokens)

    /** Where this line pays, without any asset: lines that differ only in their asset go to the same place */
    val destination: SatoshiScript = address.lockingScript().let { if (groupId != null) it.ungrouped() else it }

    /**
     * The native coin is only the dust that carries the asset: negligible, so it is neither shown nor editable, and it is sent only
     * with the asset (never on its own)
     */
    val nativeIsDust: Boolean = (groupId != null) && (requestedNative > 0) && (requestedNative <= dust(address.blockchain))

    /** The output (script, native amount) this line sends now, or null if it sends nothing (it is then left out of the transaction) */
    fun output(cs: ChainSelector): Pair<SatoshiScript, Long>?
    {
        val script = address.lockingScript()
        val n = native.value
        val t = tokens.value
        if ((groupId != null) && (t > 0))  // the asset, and its native coin (an output must carry at least dust)
            return Pair(script.grouped(groupId, t), maxOf(n, dust(cs)))
        if ((n > 0) && !nativeIsDust) return Pair(destination, n)  // native coin only, to the same destination
        return null
    }
}

fun classifyOriginatorReply(data: String): OriginatorReply
{
    if (data == "unknown session") return OriginatorReply.UNKNOWN_SESSION
    val lower = data.lowercase()
    if (lower.contains("invalid") || lower.contains("error") || lower.contains("rejected") || lower.contains("not signed"))
        return OriginatorReply.REJECTED
    return OriginatorReply.ACCEPTED
}
