@file:OptIn(ExperimentalUnsignedTypes::class)

package org.nexa.assets

import androidx.compose.ui.graphics.ImageBitmap
import androidx.savedstate.serialization.serializers.MutableStateFlowSerializer
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import info.bitcoinunlimited.www.wally.Account
import info.bitcoinunlimited.www.wally.S
import info.bitcoinunlimited.www.wally.ScaleMode
import info.bitcoinunlimited.www.wally.displayWarning
import info.bitcoinunlimited.www.wally.i18n
import info.bitcoinunlimited.www.wally.kvpDb
import info.bitcoinunlimited.www.wally.makeImageBitmap
import info.bitcoinunlimited.www.wally.resolve
import io.ktor.http.Url
import io.ktor.http.isAbsolutePath
import io.ktor.http.isRelativePath
import io.ktor.http.protocolWithAuthority
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.serialization.*
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import okio.FileNotFoundException
import org.nexa.assets.*
import org.nexa.libnexakotlin.*
import org.nexa.threads.*
import info.bitcoinunlimited.www.wally.laterUnlessStopped
import kotlin.coroutines.CoroutineContext

expect fun assetManagerStorage(): AssetManagerStorage

const val ASSET_ICON_SIZE = 100
const val MAX_UNCACHED_FILE_SIZE = 20000

val assetCoCtxt: CoroutineContext = newFixedThreadPoolContext(4, "asset")

/*
// on android this fails with couldn't find "libskiko-android-arm64.so", see https://github.com/JetBrains/skiko/issues/531
fun scaleUsingSurface(image: Image, width: Int, height: Int): Image
{
    //val bmp = Bitmap.makeFromImage(image)
    val bmp = Bitmap(width, height)
    val cvs = Canvas(bmp)
    val sfx = width.toFloat() / image.width.toFloat()
    val sfy = height.toFloat() / image.height.toFloat()
    // Pick the scale factor that's closest to no change (1)
    val sf = if (abs(1.0-sfx) > abs(1.0-sfy)) sfy else sfx
    cvs.scale(sf, sf)
    val ret = Image.
    return im
}

fun scaleTo(imageBytes: ByteArray, width: Int, height: Int): Image
{
    val imIn = Image.makeFromEncoded(imageBytes)
    imIn.
    val im = scaleUsingSurface(imIn, width, height)
    val d = im.encodeToData(outFormat)
    return d?.bytes
}

fun scaleTo(image: Image, width: Int, height: Int, outFormat: EncodedImageFormat): ByteArray?
{
    val im = scaleUsingSurface(image, width, height)
    val d = im.encodeToData(outFormat)
    return d?.bytes
}

actual fun scaleTo(imageBytes: ByteArray, width: Int, height: Int, outFormat: EncodedImageFormat): ByteArray?
{
    val imIn = Image.makeFromEncoded(imageBytes)
    val im = scaleUsingSurface(imIn, width, height)
    val d = im.encodeToData(outFormat)
    return d?.bytes
}
*/

private val LogIt = GetLog("BU.wally.assets")

// If true, do not cache asset info locally -- load it every time
var DBG_NO_ASSET_CACHE = false

val ASSET_ACCESS_TIMEOUT_MS = 60*1000L  // Check assets every minute even if nothing happened

/** How soon an asset whose load failed for a network reason (no Electrum, a timeout, a failed download) is tried again.
 * It is tried sooner if a new network connection comes up (see [noteNewAssetConnection]). */
const val ASSET_NETWORK_RETRY_MS = 30*1000L

/** Each time an asset's NFT file is not found, the wait before looking for it again grows by this: 30 seconds, then 60, 90, ... */
const val NFT_FILE_RETRY_STEP_MS = 30*1000L

/** How long to wait before looking for an NFT file again, when it has not been found [timesNotFound] times */
fun nftFileRetryMs(timesNotFound: Int): Long = NFT_FILE_RETRY_STEP_MS * maxOf(1, timesNotFound)

/** Counts new network connections: P2P peers becoming ready, and the asset loader opening a new Electrum connection.  An asset
 * whose load failed for a network reason is retried as soon as this changes (on the new connection), not [ASSET_NETWORK_RETRY_MS] later. */
val assetConnectionEpoch = atomic(0L)

/** When the next retry of a load that failed for a network reason is due (the earliest, of all assets), or Long.MAX_VALUE if none is
 * waiting.  The asset loader wakes for it, and a new connection wakes it at once.  The loader clears it at the start of each pass; any
 * asset still waiting sets it again. */
val assetNextNetworkRetry = atomic(Long.MAX_VALUE)

/** An asset is waiting to retry its load at [time] */
private fun noteAssetRetryAt(time: Long) = assetNextNetworkRetry.update { minOf(it, time) }

/** Counts asset loads that failed for a network reason, other than only its NFT file not being found.  The asset loader replaces its electrum connections when this grows (at most
 * every [ASSET_NETWORK_RETRY_MS]), since a connection that stopped answering is never closed, so is otherwise used forever. */
val assetNetworkFailures = atomic(0L)

/** A new network connection came up: assets whose loads failed for a network reason may load over it, so try them now */
fun noteNewAssetConnection()
{
    assetConnectionEpoch += 1
    if (assetNextNetworkRetry.value != Long.MAX_VALUE) triggerAssetCheck()
}

/** An asset's data could not be fetched for a reason that may go away (no connection, timeout, server not reachable).
 * Not the same as the data being missing or bad: the load is retried soon (see [ASSET_NETWORK_RETRY_MS]). */
class AssetNetworkException(msg: String, cause: Throwable? = null): Exception(msg, cause)

/** An NFT's file (one whose hash it commits to) was not found: no place it may be in could be reached, or had it.
 * Retried after a wait that grows each time (see [nftFileRetryMs]). */
class NftFileUnavailable(msg: String, cause: Throwable? = null): Exception(msg, cause)

/** Did this load fail for a reason that a retry, possibly on another connection, may fix? */
fun isAssetNetworkFailure(e: Throwable): Boolean = when (e)
{
    // Not found may well be for good (no such token, e.g. from another chain), so it keeps its own pace: the next block or 2 minutes
    is ElectrumNotFound -> false
    is AssetNetworkException, is NftFileUnavailable, is ElectrumException, is NetException -> true  // (ElectrumRequestTimeout, ElectrumNoNodes, CannotLoad...)
    is TokenDataException -> isAssetNetworkFailure(e.originalException)
    is kotlinx.io.IOException, is okio.IOException -> true  // http (ktor) and socket errors
    else -> e.cause?.let { it !== e && isAssetNetworkFailure(it) } ?: false
}

open class IncorrectTokenDescriptionDoc(details: String) : LibNexaException(details, "Incorrect token description document", ErrorSeverity.Expected)

val NIFTY_ART_IP = mapOf(
  ChainSelector.NEXA to "niftyart.cash",
  // Enable manually for niftyart development: ChainSelector.NEXAREGTEST to "192.168.1.5:8988"
  ChainSelector.NEXATESTNET to "testnet.niftyart.cash"
)
val NIFTY_ART_WEB = mapOf(
  ChainSelector.NEXA to "https://niftyart.cash",
  // Enable manually for niftyart development: ChainSelector.NEXAREGTEST to "192.168.1.5:8988"
  ChainSelector.NEXATESTNET to "https://testnet.niftyart.cash"
)
val NEXA_SPACE_WEB = mapOf(
  ChainSelector.NEXA to "https://nexa.space",
  ChainSelector.NEXATESTNET to "https://nexa.space"
)

fun String.runCommand(): String?
{
    throw UnimplementedException("cannot run executables on Android")
}

enum class AssetLoadState
{
    UNLOADED,
    LOADED_GENESIS_INFO,
    LOADED_TOKEN_DESC,
    // LOADED_NFT,  same as completed at this point
    COMPLETED
}

class AssetPerAccount(
  val groupInfo: GroupInfo,
  val assetInfo:AssetInfo,
  // display this amount if set (for quantity selection during send)
  var editableAmount: BigDecimal? = null
)
{
    fun tokenDecimalToFinestUnit(amt: BigDecimal): Long = assetInfo.tokenDecimalToFinestUnit(amt)
    fun tokenDecimalFromString(s: String): BigDecimal = assetInfo.tokenDecimalFromString(s)
    fun tokenDecimalFromFinestUnit(finestAmount: Long) = assetInfo.tokenDecimalFromFinestUnit(finestAmount)
}

// The asset check will wait 60 seconds if there is no activity between asset checks.
// If there is activity, such as block arrival, triggerAssetCheck() is called.
// In that case, the LeakyBucket allows there to be 2 quick asset checks in a row, but then paces them out to every 5 seconds at a minimum.
val assetCheckTrigger = Gate("assetCheckTrigger")
var assetCheckPacer = LeakyBucket(10*1000, 1000, 0)
var currentAssetCheckTriggerCount = atomic(0L)
var lastAssetChangeBlock = atomic(0L)
fun triggerAssetCheckOnBlock(height: Long)
{
    if (height > lastAssetChangeBlock.value)
    {
        lastAssetChangeBlock.value = height
        triggerAssetCheck()
    }
}
/** The name of the file an NFT's zip is stored under (see [AssetManagerStorage.storeAssetFile]) */
fun nftFileName(groupId: GroupId): String = groupId.toHex() + ".zip"

/** This wallet's copy of [groupId]'s NFT data file (its zip), or null if it has none (it is not an NFT, or not loaded yet) */
fun cachedNftDataFile(groupId: GroupId): ByteArray? = try
{
    val ef = assetManagerStorage().loadAssetFile(nftFileName(groupId)).second
    try { ef.openAt(0).readAndClose() } finally { ef.close() }
}
catch (e: Exception) { null }

/** Name of the extended attribute (iOS; Android uses NFT_GROUP_ID_COLUMN) giving a shared NFT file's group id, for
 * Nexa-aware apps that want to find NFTs by group id rather than by their "author - title" names. */
const val NFT_GROUP_ID_ATTRIBUTE = "org.nexa.groupid"

/** Android's name for the same group id document column.  It has no dots so it is safe as a SQL-style projection column name. */
const val NFT_GROUP_ID_COLUMN = "nexa_group_id"

/** How an NFT file is shown to other apps: its name, and its group id (e.g. "nexa:tq...") as NFT_GROUP_ID_ATTRIBUTE */
data class NftExport(val name: String, val groupId: String)

/** How other apps see these NFT files (file name -> its asset).  Names are "author - title.nft", with " (2)" etc.
 * added where NFTs would otherwise share a name.  An NFT whose info is not loaded yet is named by its token name or id
 * until the next asset check. */
fun nftExports(files: Map<String, AssetInfo>): Map<String, NftExport>
{
    val ret = mutableMapOf<String, NftExport>()
    val used = mutableSetOf<String>()
    for ((file, ai) in files.entries.sortedBy { it.key })  // sorted, so the same NFT keeps the same suffix
    {
        val nft = ai.nft
        val title = nft?.title?.trim()?.ifEmpty { null } ?: ai.name?.trim()?.ifEmpty { null } ?: ai.groupId.toStringNoPrefix()
        val author = nft?.author?.trim()
        // Other apps may save the file under this name, so leave out characters file systems reject
        val base = (if (author.isNullOrEmpty()) title else "$author - $title").replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").take(200)
        var name = "$base.nft"
        var n = 2
        while (name.lowercase() in used) name = "$base (${n++}).nft"
        used.add(name.lowercase())
        ret[file] = NftExport(name, ai.groupId.toString())
    }
    return ret
}

fun triggerAssetCheck()
{
    currentAssetCheckTriggerCount+=1
    assetCheckTrigger.wake()
}

fun AssetLoaderThread(ready:()->Boolean, keepRunning: () -> Boolean = { true }, passLock: iMutex = Mutex(), getAccounts:()->List<Account> ): iThread
{
    return org.nexa.threads.Thread("assetLoader")
    {
        var lastAssetCheckTrigger = currentAssetCheckTriggerCount.value

        // Constructing the asset list can use a lot of disk which interferes with startup
        // This will wait until all the accounts are loaded
        while (!ready())
        {
            if (!keepRunning()) return@Thread
            millisleep(5000UL)
        }
        // The NFT files each account owned when its assets were last fully checked, by account name
        val exportsByAccount = mutableMapOf<String, Map<String, AssetInfo>>()
        val ecCnxns = mutableMapOf<ChainSelector, ElectrumClient?>()
        // Chains whose electrum connection was dropped after network failures: the next one made for them is a new connection
        val ecReplaced = mutableSetOf<ChainSelector>()
        var lastEcReset = 0L
        var failuresAtLastReset = assetNetworkFailures.value
        // A P2P peer becoming ready is a new connection that assets whose loads failed (network) may load over, so wake for it
        val p2pWatches = mutableMapOf<CnxnMgr, Int>()

        fun getEc(chain:Blockchain): ElectrumClient
        {
            val cs: ChainSelector = chain.chainSelector
            var e = ecCnxns[cs]
            if ((e == null) || (e.open == false))
            {
                e = chain.net.getElectrum()
                LogIt.info("Got electrum for ${cs}: ${e}")
                ecCnxns[cs] = e
                if (ecReplaced.remove(cs)) noteNewAssetConnection()  // assets that failed on the old one may load on this one
            }
            return e
        }

        while (keepRunning())
        {
            LogIt.info(sourceLoc() + ": asset check")
            assetNextNetworkRetry.value = Long.MAX_VALUE  // any asset still waiting to retry sets it again during this pass
            passLock.lock<Unit> {
                if (!keepRunning()) return@lock
                try
                {
                    // Take a copy
                    val accounts = getAccounts()
                    for (a in accounts)
                    {
                        val net = a.chain.net
                        if (net !in p2pWatches)
                            p2pWatches[net] = net.changeCallback.add { if (it.first == CnxnMgr.Event.READY) noteNewAssetConnection() }
                    }

                    // Refresh all assets
                    for (a in accounts)
                    {
                        val walSyncedAt = a.wallet.chainstate?.syncedHeight ?: 0
                        if (a.chain.curHeight < walSyncedAt+4)  // Do not check for assets while syncing the wallet to the blockchain
                        {
                            // LogIt.info(sourceLoc() + ":   asset check for ${a.name}")
                            try
                            {
                                a.constructAssetMap({ getEc(a.chain) })
                                exportsByAccount[a.name] = a.assets.values.associate { nftFileName(it.groupInfo.groupId) to it.assetInfo }
                            }
                            catch (e: Exception)
                            {
                                // Not for the other accounts to miss their asset check over
                                LogIt.info(sourceLoc() + ": asset check of ${a.name} failed: $e")
                            }
                        }
                        else
                        {
                            // Still syncing (which can take a long time), so share the NFTs the wallet holds so far.
                            // Build its asset map once from what the wallet already holds (no network use), since it may not have been built yet;
                            // after that, the wallet keeps it up to date as it syncs.
                            if (a.name !in exportsByAccount) a.constructAssetMap()
                            exportsByAccount[a.name] = a.assets.values.associate { nftFileName(it.groupInfo.groupId) to it.assetInfo }
                        }
                    }

                    // Only publish once every account has been looked at, or the NFTs of an account not yet looked at would
                    // vanish from what other apps can see.
                    val names = accounts.map { it.name }.toSet()
                    exportsByAccount.keys.retainAll(names)
                    if (exportsByAccount.keys == names)
                    {
                        // Do not share NFTs held by hidden accounts that are currently locked
                        val visibleNames = accounts.filter { it.visible }.map { it.name }.toSet()
                        val files = mutableMapOf<String, AssetInfo>()
                        for ((acctName, e) in exportsByAccount) if (acctName in visibleNames) files.putAll(e)
                        assetManagerStorage().setExportedAssetFiles(nftExports(files))
                    }
                }
                catch(e: Exception)
                {
                    handleThreadException(e)
                }
            }
            LogIt.info(sourceLoc() + ": asset check complete pacer level: ${assetCheckPacer.level}, ${assetCheckPacer.done}")
            val now = millinow()

            // Loads failed for a network reason since the last reset: the electrum connections may have stopped answering (a
            // connection that does is not closed, so would be used forever).  Replace them, at most every ASSET_NETWORK_RETRY_MS.
            val failures = assetNetworkFailures.value
            if ((failures != failuresAtLastReset) && (now - lastEcReset >= ASSET_NETWORK_RETRY_MS))
            {
                failuresAtLastReset = failures
                lastEcReset = now
                for ((cs, e) in ecCnxns)
                {
                    try { e?.close("asset loads failing, replacing it") } catch (ex: Exception) {}
                    ecReplaced.add(cs)
                }
                ecCnxns.clear()
            }


            assetCheckPacer.take(5*1000)  // As an average minimum, wait for 5 seconds between asset checks
            // If a trigger happened while the pacer was waiting, fall right through
            // Assets waiting to retry a load that failed for a network reason: wake for their retry
            val nextRetry = assetNextNetworkRetry.value
            val waitMs = if (nextRetry == Long.MAX_VALUE) ASSET_ACCESS_TIMEOUT_MS
                else (nextRetry - millinow()).coerceIn(1000L, ASSET_ACCESS_TIMEOUT_MS)
            val result = assetCheckTrigger.timedwaitfor(waitMs, { currentAssetCheckTriggerCount.value > lastAssetCheckTrigger }) {
                lastAssetCheckTrigger = currentAssetCheckTriggerCount.value
            }
            if (result == null)  // Timeout wakeup
            {
                // Do not block, but take what we
                //assetCheckPacer.trytake(min(assetCheckPacer.level, 5000)) {}
                LogIt.info(sourceLoc() + ": asset delay timeout")
            }
            LogIt.info(sourceLoc() + ": asset check wakeup pacer level: ${assetCheckPacer.level} time delta: ${millinow() - now}")
        }
        for (e in ecCnxns.values)
        {
            try { e?.close("asset loader stopped") } catch (ex: Exception) {}
        }
        for ((net, handle) in p2pWatches) net.changeCallback.remove(handle)
    }
}

/*
object BigDecimalSerializer: JsonTransformingSerializer<BigDecimal>(tSerializer = object: KSerializer<BigDecimal>
{
    // java override fun deserialize(decoder: Decoder): BigDecimal = decoder.decodeString().toBigDecimal()
    override fun deserialize(decoder: Decoder): BigDecimal = BigDecimal.fromString(decoder.decodeString(), SerializationMode)
    override fun serialize(encoder: Encoder, value: BigDecimal) = encoder.encodeString(value.toPlainString())
    override val descriptor: SerialDescriptor
        get() = PrimitiveSerialDescriptor("BigDecimal", PrimitiveKind.STRING)
})
{
    override fun transformDeserialize(element: JsonElement): JsonElement
    {
        var s = element.toString()
        if (s[0] == '"') s = s.drop(1).dropLast(1)
        return JsonPrimitive(value = s)
    }
}
 */

object Hash256Serializer: KSerializer<Hash256>
{
    override val descriptor: SerialDescriptor
        get() = PrimitiveSerialDescriptor("Hash256", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): Hash256
    {
        return Hash256(decoder.decodeString())
    }
    override fun serialize(encoder: Encoder, value: Hash256)
    {
        encoder.encodeString(value.toHex())
    }
}

object UrlSerializer: KSerializer<io.ktor.http.Url>
{
    override val descriptor: SerialDescriptor
        get() = PrimitiveSerialDescriptor("Url", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): Url
    {
        return Url(decoder.decodeString())
    }
    override fun serialize(encoder: Encoder, value: Url)
    {
        encoder.encodeString(value.toString())
    }
}

/*
class MsfSerializer<T>(private val valueSer: KSerializer<T>): KSerializer<MutableStateFlow<T>>
{
    override val descriptor: SerialDescriptor
        get() = PrimitiveSerialDescriptor("msf", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): MutableStateFlow<T>
    {
        return MutableStateFlow(valueSer.deserialize(decoder))
    }
    override fun serialize(encoder: Encoder, value: MutableStateFlow<T>)
    {
        valueSer.serialize(encoder, value.value)
    }
}
 */

@Serializable
class AssetInfo(val groupId: GroupId) // :BCHserializable
{
    companion object
    {
        const val SERIALIZE_VERSION = 1.toByte()
    }
    @kotlinx.serialization.Transient var dataLock = Gate()
    var name: String? = null
        set(value) {
            _nameState.value = value
            field = value
        }
    @Transient private val _nameState: MutableStateFlow<String?> = MutableStateFlow(name)
    // The nameObservable is a "do what I mean" field.  Its the NFT title if this is an NFT, otherwise its the asset name
    @Transient val nameObservable = _nameState.asStateFlow()
    var ticker:String? = null
    var genesisHeight:Long = -1
    @Serializable(with = Hash256Serializer::class) var genesisTxidem: Hash256? = null
    @Serializable(with = Hash256Serializer::class) var docHash: Hash256? = null
    var docUrl: String? = null
    var tokenInfo: TokenDesc? = null
    @Serializable(with = MutableStateFlowSerializer::class) var iconBytes: MutableStateFlow<ByteArray?> = MutableStateFlow(null)
    @Transient var iconImageState: MutableStateFlow<ImageBitmap?> = MutableStateFlow(null)
    @Transient var iconImage: ImageBitmap? = null
        set(value)
        {
            iconImageState.value = value
            field = value
        }
    @Serializable(with = UrlSerializer::class) var iconUri: Url? = null
    var iconBackBytes: ByteArray? = null
    @Serializable(with = UrlSerializer::class) var iconBackUri: Url? = null

    var nft: NexaNFTv2? = null
        set(value) {
            _nftState.value = value
            field = value
        }
    @Transient private var _nftState: MutableStateFlow<NexaNFTv2?> = MutableStateFlow(nft)
    @Transient val nftObservable = _nftState.asStateFlow()

    /** The URI that invokes this token (spec tokens/nft.md, Invocation Rules), or null if it cannot be invoked: see [tokenAppField] */
    val appUri: String? get() = tokenAppField(nft?.appuri, tokenInfo, { it.appuri })

    /** The connection to open with this token's application when it is invoked (spec tokens/nft.md, App Connection): see [tokenAppField] */
    val appConnect: String? get() = tokenAppField(nft?.appconnect, tokenInfo, { it.appconnect })

    var publicMediaCache: String? = null   // local storage location (if it exists)
    @Serializable(with = UrlSerializer::class)
    var publicMediaUri: Url? = null        // canonical location (needed to find the file extension to get its type  at a minimum)
    @Transient
    var publicMediaBytes: ByteArray? = null

    var ownerMediaCache: String? = null
    @Serializable(with = UrlSerializer::class)
    var ownerMediaUri: Url? = null        // canonical location (needed to find the file extension to get its type at a minimum)
    @Transient
    var ownerMediaBytes: ByteArray? = null

    // If the load state is not complete, do not retry loading until after this time.
    // This can be used to space out retries based on prior failures.  For example, if the .json file fails to parse, that is much less likely to be solved via a retry
    // as compared to a http get timeout
    @Transient private var nextLoadAttempt: Long = 0L
    @Transient private var nextLoadAttemptBlock: Long = Long.MAX_VALUE
    /** If the last load failed for a network reason: the [assetConnectionEpoch] when it began (so a connection that came up during
     * it counts as new), else -1.  A new connection since then allows a retry before [nextLoadAttempt]. */
    @Transient private var networkRetryEpoch: Long = -1L

    // How many times this asset's NFT file was looked for and not found, when to look again, and the [assetConnectionEpoch] then.
    // Not saved: after a restart the waits begin at [NFT_FILE_RETRY_STEP_MS] again.
    @Transient private var nftFileNotFound: Int = 0
    @Transient private var nextNftFileAttempt: Long = 0L
    @Transient private var nftFileEpoch: Long = -1L

    /** This asset's NFT file was looked for and not found.  Returns how long to wait before looking again */
    private fun noteNftFileNotFound(): Long = synchronized(dataLock) {
        nftFileNotFound += 1
        val wait = nftFileRetryMs(nftFileNotFound)
        nextNftFileAttempt = org.nexa.threads.millinow() + wait
        nftFileEpoch = assetConnectionEpoch.value
        wait
    }

    /** Forget earlier failures: the next load is tried right away.  Does not take [dataLock], which a load holds while it downloads. */
    fun resetRetries()
    {
        nextLoadAttempt = 0L
        nextLoadAttemptBlock = Long.MAX_VALUE
        networkRetryEpoch = -1L
        nftFileNotFound = 0
        nextNftFileAttempt = 0L
        nftFileEpoch = -1L
    }

    var loadState: AssetLoadState = AssetLoadState.UNLOADED
        set(value) {
            _loadState.value = value
            field = value
        }
    @Transient private val _loadState: MutableStateFlow<AssetLoadState> = MutableStateFlow(loadState)
    @Transient var loadStateObservable = _loadState.asStateFlow()
    /*
    // We know our serialization format is stable so its the safest choice to use
    override fun BCHdeserialize(stream: BCHserialized): BCHserialized
    {
        val ver = stream.debyte()
        if (ver != SERIALIZE_VERSION) throw SerializationException("Invalid version deserializing AssetInfo: $ver")
        name = stream.denullString()
        ticker = stream.denullString()
        genesisHeight = stream.deint64()
        genesisTxidem = stream.denullHash()
        docHash = stream.denullHash()
        tokenInfo = stream.deNullable { TokenDesc.BCHdeserialize(it) }
        iconBytes = stream.denullByteArray()
        iconBackBytes = stream.denullByteArray()
        nft = NexaNFTv2.deserialize(stream)

        publicMediaCache = stream.denullString()
        publicMediaUri = stream.denullString()
    }

    override fun BCHserialize(format: SerializationType): BCHserialized
    {
        var ret = BCHserialized(format).add(SERIALIZE_VERSION).add(name).add(ticker).addInt64(genesisHeight).add(genesisTxidem ?: Hash256())
          .add(docHash ?: Hash256()).add(docUrl)
          .addNullable(tokenInfo)
          .addNullableVariableSized(iconBytes)
          .addNullableVariableSized(iconBackBytes)
          .addNullable(nft)

        ret.add(publicMediaCache)  // TODO do not want to serialize "null" .add(publicMediaUri.toString())
        // If we've stored the image locally, do not save its bytes
        if (publicMediaCache == null) ret.addNullableVariableSized(publicMediaBytes)
        else ret.addNullableVariableSized(null)

        ret.add(ownerMediaCache) // TODO do not want to serialize "null" .add(ownerMediaUri.toString())
        if (ownerMediaCache == null) ret.addNullableVariableSized(ownerMediaBytes)
        else ret.addNullableVariableSized(null)

        ret.addUint8(loadState.ordinal)
        return ret
    }

     */

    fun finalize()
    {
        dataLock.close()
    }

    /** Get the file associated with this NFT (if this is an NFT), or null
     * This function may retrieve this data from a local cache or remotely.
     * This is a function rather than a val with a getter to emphasize that this might be an expensive operation
     * */
    fun nftFile(am: AssetManager):Pair<String,EfficientFile>?
    {
        // TODO: cache both in RAM and on disk
        return am.getNftFile(tokenInfo, groupId)
    }

    fun extractNftData(am: AssetManager, grpId: GroupId, nftZip:EfficientFile)
    {
        zipForeach(nftZip) { zipDirRecord, data ->
            val fname = zipDirRecord.fileName
            if (fname.startsWith("cardf"))
            {
                // Note caching is NEEDED to show video (because videoview can only take a file)
                if (data != null)
                {
                    val bytes = data.readByteArray()
                    iconBytes.value = if (bytes.size < MAX_UNCACHED_FILE_SIZE) bytes else null
                    iconImage = makeImageBitmap(bytes, ASSET_ICON_SIZE,ASSET_ICON_SIZE, ScaleMode.INSIDE)
                    val tmp = am.storeCardFile(grpId.toStringNoPrefix() + "_" + fname, bytes)
                    iconUri = Url("file://" + tmp)
                }
                else
                {
                    iconBytes.value = null
                    iconUri = Url("file://" + fname)
                }
            }
            else if (fname.startsWith("cardb"))
            {
                if (data != null)
                {
                    val bytes = data.readByteArray()
                    iconBackBytes = if (bytes.size < MAX_UNCACHED_FILE_SIZE) bytes else null
                    // Note caching is NEEDED to show video (because videoview can only take a file)
                    if (iconBackBytes == null) iconBackUri = Url("file://" + am.storeCardFile(grpId.toStringNoPrefix() + "_" + fname, bytes))
                    else iconBackUri = Url("file://" + fname)
                }
            }
            else if (fname.startsWith("public"))
            {
                // I need to know the filename so I know the file format (how to decode the file).  So make a Uri with the filename
                publicMediaUri = Url("file://" + (if (!fname.startsWith("/")) "/" else "") + fname)
                val bytes = data?.readByteArray()
                val ptmp = am.cacheNftMedia(grpId, Pair(fname, bytes))
                publicMediaCache = ptmp.first
                publicMediaBytes = ptmp.second
            }
            else if (fname.startsWith("owner"))
            {
                // I need to know the filename so I know the file formant (how to decode the file).  So make a Uri with the filename
                ownerMediaUri = Url("file://" + (if (!fname.startsWith("/")) "/" else "") + fname)
                val bytes = data?.readByteArray()
                val otmp = am.cacheNftMedia(grpId, Pair(fname, bytes))
                ownerMediaCache = otmp.first
                ownerMediaBytes = otmp.second
            }
            else if (fname == "info.json")
            {
                val bytes = data?.readByteArray()

                if (bytes != null)
                {
                    nftDataFromInfoFile(bytes)?.let { nft = it }
                }
            }
            false
        }

    }

    /*
    fun extractNftDataSlow(am: AssetManager, grpId: GroupId, nftZip:ByteArray)
    {
        // TODO rewrite using zip.foreach to grab every piece of data at once for efficiency

        // grab image from zip file
        val (fname, data) = nftCardFront(nftZip)
        if (fname != null)
        {
            iconBytes = data
            // Note caching is NEEDED to show video (because videoview can only take a file)
            if (data != null)
            {
                val tmp = am.storeCardFile(grpId.toStringNoPrefix() + "_" + fname, data)
                iconUri = Url("file://" + tmp)
            }
            else iconUri = Url("file://" + fname)
        }
        val (bname, bdata) = nftCardBack(nftZip)
        if (bname != null)
        {
            iconBackBytes = bdata
            // Note caching is NEEDED to show video (because videoview can only take a file)
            if (bdata != null) iconBackUri = Url("file://" + am.storeCardFile(grpId.toStringNoPrefix() + "_" + bname, bdata))
            else iconBackUri = Url("file://" + bname)
        }

        // For the public and owner media, indicate that its there and possibly put it into the cache
        val pub = nftPublicMedia(nftZip)
        pub.first?.let {// I need to know the filename so I know the file formant (how to decode the file).  So make a Uri with the filename
            publicMediaUri = Url("file://" + (if (!it.startsWith("/")) "/" else "") + it)
        }
        val ptmp = am.cacheNftMedia(grpId, pub)
        publicMediaCache = ptmp.first
        publicMediaBytes = ptmp.second

        val own = nftOwnerMedia(nftZip)
        own.first?.let {// I need to know the filename so I know the file formant (how to decode the file).  So make a Uri with the filename
            ownerMediaUri = Url("file://" + (if (!it.startsWith("/")) "/" else "") + own.first)
        }
        val otmp = am.cacheNftMedia(grpId, own)
        ownerMediaCache = otmp.first
        ownerMediaBytes = otmp.second

        // grab NFT text data
        val nfti = nftData(nftZip)
        if (nfti != null)
        {
            nft = nfti
        }
    }

     */

    /** returns the Uri and the bytes, or null if nonexistent, cannot be loaded */
    fun getTddIcon(): Pair<Url?, ByteArray?>
    {
        val iconUrl = tokenInfo?.icon
        if (iconUrl != null)
        {
            try  // including a malformed URL: a bad icon must not stop an NFT from loading
            {
                var url = Url(iconUrl)
                // isRelativePath appears to be broken on android
                if ((url.isRelativePath) || (url.host == "localhost") || (iconUrl.startsWith("/")))
                {
                    val du = docUrl ?: return Pair(null, null)
                    url = Url(du).resolve(iconUrl)
                }
                val data = url.readBytes()
                return Pair(url, data)
            }
            catch (e: Exception)
            {
                return Pair(null, null)
            }
        }
        return Pair(null,null)
    }

    /** Attempt to find all asset info from a variety of data sources, unless an earlier attempt said to wait.
     * A failure for a network reason (see [isAssetNetworkFailure]) is not thrown: the load is retried after [ASSET_NETWORK_RETRY_MS]
     * (or, if what is missing is its NFT file, after a wait that grows each time: see [nftFileRetryMs]),
     * or as soon as a new connection comes up ([assetConnectionEpoch]).  Other failures are thrown. */
    fun load(chain: Blockchain, am: AssetManager, getEc: () -> ElectrumClient)
    {
        val now = org.nexa.threads.millinow()
        val epoch = assetConnectionEpoch.value
        val go = synchronized(dataLock) {
            val ret = when
            {
                loadState == AssetLoadState.COMPLETED -> false
                nextLoadAttemptBlock <= (chain.nearTip?.height ?: 0) ->  // Trigger load attempt on block arrival
                {
                    nextLoadAttemptBlock = Long.MAX_VALUE
                    true
                }
                (networkRetryEpoch >= 0) && (networkRetryEpoch != epoch) -> true  // a network failure, and a new connection since: try it
                nextLoadAttempt <= now -> true
                else -> false  // Do not retry yet
            }
            if (ret)
            {
                nextLoadAttempt = now + 4000 // By default refuse to allow multiple load attempts right away (stop multithreading from turning into a bunch of individual loads)
                networkRetryEpoch = -1
            }
            else if (networkRetryEpoch >= 0) noteAssetRetryAt(nextLoadAttempt)  // still waiting to retry: keep the loader waking for it
            ret
        }
        if (!go) return
        try
        {
            loadAttempt(chain, am, getEc, now)
        }
        catch (e: Exception)
        {
            if (!isAssetNetworkFailure(e))
            {
                // Not something a new connection would fix: wait at least as long as before this retry logic
                synchronized(dataLock) { nextLoadAttempt = maxOf(nextLoadAttempt, org.nexa.threads.millinow() + (2*60*1000)) }
                throw e
            }
            val nftFileMissing = e is NftFileUnavailable
            val wait = if (nftFileMissing) noteNftFileNotFound() else ASSET_NETWORK_RETRY_MS
            synchronized(dataLock) {
                nextLoadAttempt = org.nexa.threads.millinow() + wait
                // The NFT file was looked for last, over the connections there are now.  Otherwise, one that came up during the load is new.
                networkRetryEpoch = if (nftFileMissing) nftFileEpoch else epoch
                noteAssetRetryAt(nextLoadAttempt)
            }
            // A missing NFT file is no reason to replace the Electrum connections (and that would end its wait early)
            if (!nftFileMissing) assetNetworkFailures += 1
            LogIt.info(sourceLoc() + chain.name + ": asset ${groupId} not loaded (network), retrying in ${wait/1000}s or on a new connection: $e")
        }
    }

    /** Guess this token's market page on the site that [url] is on, or null if [url] is a local path or malformed */
    private fun marketUriAt(url: String): String? = try
    {
        if (url.startsWith("http://", true) || url.startsWith("https://", true)) Url(url).resolve("/token/" + groupId.toHex()).toString()
        else null
    }
    catch (e: Exception) { null }

    /** Fill in this asset from its NFT file, and close it.  Call with [dataLock] held. */
    private fun useNftFile(am: AssetManager, nftZip: EfficientFile)
    {
        try
        {
            extractNftData(am, groupId, nftZip)
            // Every NFT file has an info.json, but a damaged zip may just look empty
            if (nft == null) throw IllegalStateException("no NFT information in the file")
        }
        catch (e: Exception)
        {
            // Probably a damaged cached file (getNftFile returns the cached file unchecked): fetch it again
            logThreadException(e, "Exception opening NFT")
            am.deleteAssetFile(nftFileName(groupId))
            throw AssetNetworkException("cannot open NFT file of ${groupId}, fetching it again", e)
        }
        finally
        {
            nftZip.close()
        }
    }

    /** This asset's token description could not be loaded at all (not even its genesis info).  If it is an NFT or SFT, its file may still
     * be loadable (it is cached, or the subgroup id is its hash, or its genesis transaction can be read), so show that.
     * The asset is not marked completed, so the rest of its information is still loaded by a later retry.  Does not throw. */
    private fun loadNftWithoutDesc(chain: Blockchain, am: AssetManager, getEc: () -> ElectrumClient)
    {
        if (nft != null) return  // An earlier attempt already did
        // Looked for it not long ago: wait, unless there is a new connection since
        if ((org.nexa.threads.millinow() < nextNftFileAttempt) && (nftFileEpoch == assetConnectionEpoch.value)) return
        try
        {
            // The parent group's document location is one place to look for the file, and full nodes can supply it without Electrum.
            // Use nothing else of the parent's: its nftId is not this asset's file if this asset has a document of its own.
            val parentInfo = if (!groupId.isSubgroup()) null else try
            {
                am.parentTokenDesc(chain, groupId.parentGroup(), getEc).genesisInfo
            }
            catch (e: TokenDataException) { e.tgi }
            catch (e: Exception) { null }
            val where = parentInfo?.let { TokenDesc(it.ticker ?: "", it.name, genesisInfo = it) }

            val nftZipData = am.getNftFile(where, groupId, getEc) ?: return
            synchronized(dataLock) { useNftFile(am, nftZipData.second) }
            LogIt.info(sourceLoc() + chain.name + ": ${groupId} using its NFT file, although its token description is not available")
        }
        catch (e: Exception)
        {
            val again = if (e is NftFileUnavailable) ", looking for it again in ${noteNftFileNotFound()/1000}s or on a new connection" else ""
            LogIt.info(sourceLoc() + chain.name + ": ${groupId} has no token description, and no NFT file either$again: $e")
        }
    }

    /** Fill in this asset from its token description, while its NFT file cannot be found.  It stays incomplete.  Call with [dataLock] held. */
    private fun showTokenDesc(td: TokenDesc)
    {
        if (td.pubkey != null)  // the document signature passed
        {
            name = td.name
            ticker = td.ticker
        }
        tokenInfo = td
        if ((iconImage != null) || (iconBytes.value != null)) return  // An earlier attempt already got it
        val (iu, ib) = getTddIcon()
        if (ib == null) return
        iconUri = iu
        iconBytes.value = ib
        iconImage = makeImageBitmap(ib, ASSET_ICON_SIZE, ASSET_ICON_SIZE, ScaleMode.INSIDE)
    }

    private fun loadAttempt(chain: Blockchain, am: AssetManager, getEc: () -> ElectrumClient, now: Long)
    {
        // The token description document could not be fetched (network): go on with the genesis info, which may be enough
        // (e.g. a subgroup NFT), but if the asset does not load completely, retry soon rather than after the usual backoff
        var docNetworkFailure: Exception? = null
        LogIt.info(sourceLoc() + chain.name + ": Loading Asset: Get Token Desc ${groupId}")
        val td:TokenDesc = try {
            am.getTokenDesc(chain, groupId, getEc)
        } catch (e:TokenDataException)
        {
            // Retry in 5 minutes if JSON is broken (it'll probably never work) else 1 min for bad serialization
            // WHY does it make ANY SENSE to throw internal exceptions!!!! ...json.internal.JsonDecodingException: Unexpected JSON token
            if (e.originalException.message?.contains("Unexpected JSON") == true) nextLoadAttempt = now + (5*60*1000)
            else
            {
                if (isAssetNetworkFailure(e)) docNetworkFailure = e
                else nextLoadAttempt = now + (1*60*1000)
            }
            // But keep going with the genesis info
            TokenDesc(e.tgi.ticker ?: "", e.tgi.name, genesisInfo = e.tgi)
        } catch (e: ElectrumNotFound)
        {
            // Its probably unconfirmed, wait a max of the next block or 2 min
            nextLoadAttemptBlock = (chain.nearTip?.height ?: (Long.MAX_VALUE-1)) + 1
            nextLoadAttempt = now + (2*60*1000)
            loadNftWithoutDesc(chain, am, getEc)
            throw e
        }
        catch(e:Exception)
        {
            nextLoadAttempt = now + (2*60*1000)
            loadNftWithoutDesc(chain, am, getEc)
            throw e
        }
        //LogIt.info(sourceLoc() + chain.name + ": Get Token Desc complete: ${groupId} td: ${td}")
        synchronized(dataLock)
        {
            val tg = td.genesisInfo
            if (tg == null) return@synchronized
            //LogIt.info(sourceLoc() + chain.name + ": Loading Asset: Process genesis info ${groupId.toStringNoPrefix()} ${tg.name}")

            name = tg.name ?: td.name
            ticker = tg.ticker ?: td.ticker
            genesisHeight = tg.height
            genesisTxidem = if (tg.txidem.length > 0) Hash256(tg.txidem) else null

            val du = tg.document_url
            docUrl = du

            if (du != null)
            {
                //LogIt.info(sourceLoc() +": Getting NFT file for ${groupId}")
                // Ok find the NFT description
                val nftZipData = try
                {
                    am.getNftFile(td, groupId, getEc)
                }
                catch (e: NftFileUnavailable)
                {
                    // Its file may turn up later, or it may have none (32 or more bytes of subgroup data look like an NFT file's hash, but
                    // need not be one), so show what its token description says meanwhile.
                    showTokenDesc(td)
                    throw e
                }
                if (nftZipData != null)
                {
                    // First use the file: nothing wrong with the token description may stop that
                    useNftFile(am, nftZipData.second)
                    tokenInfo = td
                    if (td.marketUri == null)
                    {
                        // Where the file came from, if that is a real URI and not a local path, else where the document is
                        td.marketUri = marketUriAt(nftZipData.first) ?: marketUriAt(du)
                        am.storeTokenDesc(groupId, td)
                    }
                    if (iconBackUri == null) getTddIcon().let { iconBackUri = it.first; iconBackBytes = it.second }
                    LogIt.info("${sourceLoc()}: ${groupId} NFT download complete")
                    loadState = AssetLoadState.COMPLETED
                }
                else  // Not an NFT, so fill in the data from the TDD
                {
                    // Let this inconsistency through... if the signature matches, that's the real test
                    if (ticker != td.ticker)
                    {
                        LogIt.info(sourceLoc() + ": $name == ${td.name}, $ticker == ${td.ticker} ")
                        //throw IncorrectTokenDescriptionDoc("ticker $ticker does not match asset genesis transaction ${td.ticker}")
                    }

                    if (td.pubkey != null)  // the document signature passed
                    {
                        name = td.name
                        ticker = td.ticker
                    }
                    // Guess one location for the market
                    td.marketUri = marketUriAt(du)
                    tokenInfo = td  // ok save all the info
                    val iconUrl = td.icon
                    if (iconUrl != null)
                    {
                        val (iu, ib) = getTddIcon()
                        // Completing without the icon would be for good (the completed asset is stored), so retry instead
                        if (ib == null) throw AssetNetworkException("cannot fetch icon $iconUrl of ${groupId}")
                        iconUri = iu
                        iconBytes.value = ib
                        iconImage = makeImageBitmap(ib, ASSET_ICON_SIZE,ASSET_ICON_SIZE, ScaleMode.INSIDE)
                        loadState = AssetLoadState.COMPLETED
                    }
                    else
                    {
                        // Not an NFT (getNftFile throws if it is one it cannot fetch yet), and no icon to show: nothing more to
                        // fetch unless the token description changes, so back off to avoid hammering servers every 4 seconds.
                        nextLoadAttempt = now + (5*60*1000)
                    }
                    am.storeTokenDesc(groupId, td)
                }
            }
            else // Missing some standard token info, look around for an NFT file
            {
                val nftZipData = am.getNftFile(null, groupId, getEc)
                if (nftZipData != null)  // This is a verified NFT file
                {
                    useNftFile(am, nftZipData.second)
                    tokenInfo = td
                    if (td.marketUri == null) marketUriAt(nftZipData.first)?.let {
                        td.marketUri = it
                        am.storeTokenDesc(groupId, td)
                    }
                    loadState = AssetLoadState.COMPLETED
                }
            }
        }
        val docFail = docNetworkFailure
        if ((docFail != null) && (loadState != AssetLoadState.COMPLETED))
            throw AssetNetworkException("token description document of ${groupId} not fetched", docFail)
    }

    /** Given a BigDecimal amount, convert this to an integral quantity of this asset in its finest unit.
     * Basically, apply the "decimal_places" genesis info field to the passed BigDecimal */
    fun tokenDecimalToFinestUnit(amt: BigDecimal): Long
    {
        val decimalPlaces = tokenInfo?.genesisInfo?.decimal_places ?: 0
        return (amt * BigDecimal.fromInt(10, ).pow(decimalPlaces)).toLong()
    }

    /** Given a string, convert it into a BigDecimal that respects the decimal_places field in the genesis info */
    fun tokenDecimalFromString(s: String): BigDecimal
    {
        val dp = tokenInfo?.genesisInfo?.decimal_places ?: 0
        val dm = tokenDecimalMode(dp)
        val bd = BigDecimal.fromString(s, dm)
        return bd
    }

    /** Given a quantity in finest units, use the genesis info big_decimal field to convert this to a displayable quantity
     */
    fun tokenDecimalFromFinestUnit(finestAmount: Long): BigDecimal
    {
        val decimalPlaces = tokenInfo?.genesisInfo?.decimal_places ?: 0
        var tmp = BigDecimal.fromLong(finestAmount,tokenDecimalMode(decimalPlaces))
        tmp = tmp/(BigDecimal.fromInt(10).pow(decimalPlaces ?: 0))
        return tmp
    }

}


/** The asset manager storage class is a wrapper to store and retrieve NFT assets.
 *
 * Since different platforms have different chosen locations to store different media types,
 * this entire class was made expect/actual, rather than relying on a general purpose multiplatform
 * file library.
*/
interface AssetManagerStorage
{
    /** This should save data in a more permanent and possibly shared location; recommend "assets" directory */
    fun storeAssetFile(filename: String, data: ByteArray): String
    /** Load a file from the @storeAssetFile location */
    fun loadAssetFile(filename: String): Pair<String, EfficientFile>

    /** delete a particular asset file */
    fun deleteAssetFile(filename: String)

    /** delete all asset files */
    fun deleteAssetFiles()

    /** Save data in a temporary/cache location; it is only expected that this data continue to exist while the program
     * is running.  Recommend "wallyCache" directory.
     */
    fun storeCardFile(filename: String, data: ByteArray): String

    /** Load data from where it was stored using @storeCardFile */
    fun loadCardFile(filename: String): Pair<String, ByteArray>

    /** Chooses to cache the media or not depending on platform capabilities and the media size.
     *  It is only expected that this data continue to exist while the program is running.
     *  Note that some platforms CANNOT (due to API limitations) stream video from ByteArrays so on those platforms
     *  the cache is always used for video.
     *  If cached, must return a string Url that points to the local cached file in a path format appropriate for this platform, and null for bytearray
     *  If not cached, returns the global Uri location, most importantly including the filename (for media type determination), and data in the bytearray */
    fun cacheNftMedia(groupId: GroupId, media: Pair<String?, ByteArray?>): Pair<String?, ByteArray?>

    /** Replace the list of asset files that other apps on this device may read: each file's name (as passed to
     * @storeAssetFile) maps to how other apps see it.  A file not in this list is never shown to other apps,
     * even while it is still stored here.  Platforms that cannot share files with other apps ignore this. */
    fun setExportedAssetFiles(files: Map<String, NftExport>) {}
}


/** Hands out the same electrum client for [blockchain] until that client closes, and then a new one.  [close] gives the last
 * one back.  (This used to never keep the client it made, so every use opened a new, never closed, electrum connection.) */
class ElectrumClientSource(private val blockchain: Blockchain)
{
    private val lock = Mutex("ecSource")
    private var ec: ElectrumClient? = null

    fun get(): ElectrumClient = lock.lock {
        val cur = ec
        if (cur != null && cur.open) cur
        else retry(10) { blockchain.net.getElectrum() }.also { ec = it }
    }

    fun close()
    {
        val cur = lock.lock { ec.also { ec = null } } ?: return
        try { blockchain.net.returnElectrum(cur) } catch (e: Exception) { }
    }
}

class AssetManager(): AssetManagerStorage
{
    protected var access = Mutex("assetLock")
    var assets = mutableMapOf<GroupId, AssetInfo>()

    /** Loads assets (network: genesis, description document, NFT file).  Its own pool, so that loading many assets (e.g. after a
     * reload) cannot hold up the shared job pool's other work, such as computing account balances. */
    val loadPool = ThreadJobPool("assetLoad", 4, excessiveThreads = 16)

    /** Parent groups' token descriptions (JSON, see storeTokenDesc), looked up once for all their subgroups (see parentTokenDesc) */
    private val parentDescs = mutableMapOf<GroupId, String>()
    /** One lock per parent group, so that subgroups loading at the same time wait for one lookup of their parent */
    private val parentLocks = mutableMapOf<GroupId, iMutex>()

    /**
     * The token description of the parent group [parent] (a subgroup without its own document is described by its parent's).  Many
     * subgroups share a parent (e.g. a collection of NFTs), so it is looked up once, and those asking at the same time wait for that.
     * Each caller gets its own copy.
     */
    fun parentTokenDesc(chain: Blockchain, parent: GroupId, getEc: () -> ElectrumClient): TokenDesc
    {
        val lock = access.lock { parentLocks.getOrPut(parent) { Mutex("parentDesc") } }
        return lock.lock {
            val json = access.lock { parentDescs[parent] } ?: kotlinx.serialization.json.Json.encodeToString(TokenDesc.serializer(),
              getTokenDesc(chain, parent, getEc)).also { j -> access.lock { parentDescs[parent] = j } }
            kotlinx.serialization.json.Json.decodeFromString(TokenDesc.serializer(), json)
        }
    }

    fun nftUrl(s: String?, groupId: GroupId):List<String>
    {
        val id = groupId.toStringNoPrefix()
        if (s == null) // Look in well known locations
        {
            return listOf("${NIFTY_ART_WEB[groupId.blockchain]}/raw/$id",
              "${NEXA_SPACE_WEB[groupId.blockchain]}/raw/$id",
              )
        }
        else
        {
            val url = Url(s)
            // Look in canonical locations defined by this url (token genesis) URL first, then look in well known locations
            return listOf(url.protocolWithAuthority + "/raw/" + id, url.protocolWithAuthority + "/public/" + id,
              "${NIFTY_ART_WEB[groupId.blockchain]}/raw/$id",
              "${NEXA_SPACE_WEB[groupId.blockchain]}/raw/$id")
        }
    }


    /** Start tracking this asset & return the current info if already tracking.
     * If not tracking and the passed electrum client is null, this asset's info will be loaded asynchronously.
     * Otherwise the passed electrum client will be used to load the asset synchronously
     */
    fun track(groupId: GroupId, getEc: (() -> ElectrumClient)? = null): AssetInfo
    {
        var ret = access.lock { assets[groupId] }
        if (ret?.loadState == AssetLoadState.COMPLETED)
        {
            // LogIt.info(sourceLoc() + ": Asset manager: already tracking ${groupId.toString()}")
            return ret
        }
        if (ret==null) try  // Our cached version will always be the latest, but if we don't have it at all, load from disk
        {
            val ai = loadAssetInfo(groupId)
            // LogIt.info(sourceLoc() + ":   Asset manager: loaded ${ai.name} icon(${ai.iconBytes?.size ?: -1} bytes): ${ai.iconUri.toString()} group: ${groupId}")
            // If another thread began tracking it meanwhile, use its object.  There must be only one per asset: an account holding one
            // that is not in [assets] would never see it load, retry or be reset.
            val tracked = access.lock { assets.getOrPut(groupId) { ai } }
            if (tracked.loadState == AssetLoadState.COMPLETED)
                return tracked
        }
        catch (e: Throwable)  // out of memory?
        {
            // logThreadException(e, "Ignored exception loading asset info for ${groupId}")
        }
        catch (e: Exception)  // probably file not found which is expected
        {
            // logThreadException(e, "Ignored exception loading asset info for ${groupId}")
        }

        // LogIt.info(sourceLoc() + ": Asset manager: track ${groupId.toString()}")
        val blockchain = connectBlockchain(groupId.blockchain)

        // Init it with what we have or a new object
        ret = access.lock { assets.getOrPut(groupId) { AssetInfo(groupId) } }
        if (getEc != null)
        {
            // LogIt.info("Immediate asset load for ${groupId}")
            // One asset's failure must not throw out of here: the asset loader would skip every asset after it in this pass.
            // (Network failures are not thrown: AssetInfo.load schedules their retry.)
            try
            {
                ret.load(blockchain, this, getEc)
                if (ret.loadState == AssetLoadState.COMPLETED)
                    storeAssetInfo(ret)
            }
            catch (e: Exception)
            {
                LogIt.info(sourceLoc() + ": cannot load asset ${groupId}: $e")
            }
        }
        // By using laterOneJob with a name based on the groupId, I ensure that only one load job is enqueued for each particular token type
        else loadPool.laterUnlessStopped("load ${groupId.toHex()}", true) {
            millisleep(1000U)
            // LogIt.info("Deferred asset load for ${groupId} happening now")
            val ecs = ElectrumClientSource(blockchain)
            try
            {
                ret.load(blockchain, this, ecs::get)
                if (ret.loadState == AssetLoadState.COMPLETED)
                    storeAssetInfo(ret)
            }
            catch (e: Exception)
            {
                LogIt.info(sourceLoc() + ": cannot load asset ${groupId}: $e")
            }
            finally
            {
                ecs.close()
            }
        }
        return ret
    }

    fun storeTokenDesc(groupId: GroupId, td: TokenDesc)
    {
        val ser = kotlinx.serialization.json.Json.encodeToString(TokenDesc.serializer(), td)
        assetManagerStorage().storeAssetFile(groupId.toHex() + ".td", ser.toByteArray())
    }

    fun getTokenDesc(chain: Blockchain, groupId: GroupId, getEc: () -> ElectrumClient, forceReload:Boolean = false): TokenDesc
    {
        try
        {
            if (DBG_NO_ASSET_CACHE) throw Exception()
            if (forceReload) throw Exception()
            val ef = assetManagerStorage().loadAssetFile(groupId.toHex() + ".td").second
            val data = ef.openAt(0).readAndClose()
            ef.close()
            val s = data.decodeUtf8()
            val ret = kotlinx.serialization.json.Json.decodeFromString(TokenDesc.serializer(), s)
            if (((ret.genesisInfo?.height ?: 0) >= 0) && (ret.pubkey != null))  // If the data is valid in the asset file
                return ret
        }
        catch (e: Exception) // file not found, so grab it from the network
        {
        }

        LogIt.info(sourceLoc() + ": Token info not in cache or incomplete for ${groupId} (${groupId.toHex()})")
        // first load the token description doc (TDD)
        try
        {
                // An SFT's description is in its own genesis if that names a document, else in its parent group's
                val td = getAssetTokenInfo(groupId, getEc, chain.net) { parent -> parentTokenDesc(chain, parent, getEc) }
                LogIt.info(sourceLoc() + ": Got token info for ${groupId} (${groupId.toHex()})")
                val tg = td.genesisInfo
                if (tg == null)  // Should not happen except network
                {
                    LogIt.info(sourceLoc() + ": No token info available")
                    throw ElectrumRequestTimeout()
                }

                // If the genesis commitment to the doc matches the actual document, then we can use it
                val tddHash = td.tddHash
                if ((tddHash != null) && td.documentMatchesGenesis())
                {
                    LogIt.info(sourceLoc() + ": Saving token info for ${groupId}")
                    storeTokenDesc(groupId, td)  // We got good data, so cache it
                    return td
                }
                else
                {
                    LogIt.info(sourceLoc() + ": Incorrect or non-existent token desc document for ${groupId}")
                    return td
                }
        }
        catch(e: ElectrumNotFound)
        {
            LogIt.warning(sourceLoc() + ": Token genesis not found. parent: ${groupId.parentGroup().toHex()} token: ${groupId.toHex()}")
            //displayError("Token genesis not found.")
            displayWarning(i18n(S.TokenMissing))
            throw e
        }
        catch(e: TokenDataException)
        {
            throw e
        }
        catch(e: Exception)  // Normalize a bunch of internal exceptions
        {
            handleThreadException(e, "getting token info (assetmanager.getTokenDesc) for ${groupId}")
            // We cannot show this all the time, we are more or less tolerant to rostrum issues (although tokens may not load as quickly)
            // displayWarning(i18n(S.NetworkUnstable))
            throw ElectrumRequestTimeout()
        }
    }


    /** Checks various sources for the NFT file, and returns it, only if its hash matches one the asset commits to: its subgroup id, its
     * genesis transaction's NFT record (read via [getEc], if given) or the nftId of a token description document its genesis commits to
     * (see getNftReference).  This means that a source cannot lie about what the NFT file is, so we can check untrusted sources. */
    fun getNftFile(td: TokenDesc?, groupId: GroupId, getEc: (() -> ElectrumClient)? = null):Pair<String, EfficientFile>?
    {
        try
        {
            return assetManagerStorage().loadAssetFile(nftFileName(groupId))
        }
        catch(e: Exception) // file not found
        {
            LogIt.info(sourceLoc() +": ${groupId} NFT not in cache")
        }

        val ref = getNftReference(groupId, td, getEc)
        if (!ref.isNft)
        {
            // getNftReference reads the NFT record in the genesis transaction via Electrum, and goes on without it if that fails.  An
            // NFT whose only hash is there would then look like it is not an NFT, and be loaded (for good) as a plain token.
            if ((getEc != null) && !genesisReadable(groupId, getEc))
                throw AssetNetworkException("cannot read the genesis transaction of ${groupId} to look for its NFT record")
            LogIt.info(sourceLoc() + ": ${groupId} has no NFT data file hash, so it is not an NFT")
            return null
        }
        // Where the asset says first, then the canonical and well known locations
        val servedAs = ref.servedAs ?: groupId
        val docLocations = try { nftUrl(td?.genesisInfo?.document_url?.takeIf { it.isNotBlank() }, servedAs) }
            catch (e: Exception) { nftUrl(null, servedAs) }  // malformed document URL: the file may still be in the well known locations
        val possibleLocations = (ref.urls + docLocations).distinct()
        var lastFailure: Exception? = null

        for (url in possibleLocations)
        {
            var zipBytes: ByteArray? = null

            try
            {
                LogIt.info(sourceLoc() + ": ${groupId} trying NFT URL: " + url)
                zipBytes = Url(url).readBytes(context = tokenCoCtxt)
                LogIt.info(sourceLoc() + ": ${groupId} received ${zipBytes.size} for NFT URL: " + url)
            }
            catch (e: Exception)
            {
                LogIt.info(sourceLoc() + ": ${groupId} NFT URL $url failed: $e")
                lastFailure = e
            }

            if (zipBytes != null && zipBytes.size > 0)
            {
                LogIt.info("${sourceLoc()}: ${groupId} NFT file loaded from $url.")

                if (!ref.matches(zipBytes))
                {
                    LogIt.info(sourceLoc() + ": ${groupId} file from $url is not its NFT data file")
                    continue
                }
                val ef = EfficientFile(zipBytes)
                val nftData = try
                {
                    nftData(ef)  // Sanity check the file
                }
                catch (e: Throwable)  // a corrupt or oversized zip (including OutOfMemoryError) must not take down the background asset loader
                {
                    LogIt.error(sourceLoc() + ": cannot parse NFT file for token ${groupId}: $e")
                    null
                }
                if (nftData == null)
                {
                    LogIt.error(sourceLoc() + ": but is NOT an NFT file for token ${groupId}")
                    // If the hash matches, but the zip file is bad, we will never get a good one from another source, so give up
                    return null
                }
                storeAssetFile(nftFileName(groupId), zipBytes)
                return Pair(url, ef)
            }
        }

        // It is an NFT (it commits to a file hash), so its file exists somewhere, but none of these places gave it to us.  Returning null
        // would load it, for good, as a plain token, so retry instead (see nftFileRetryMs).
        throw NftFileUnavailable("NFT file of ${groupId} not found in ${possibleLocations.size} places", lastFailure)
    }

    /** Can the genesis transaction of [groupId] be read via Electrum (needed to know whether it has an NFT record)? */
    private fun genesisReadable(groupId: GroupId, getEc: () -> ElectrumClient): Boolean = try
    {
        val ec = getEc()
        val tgi = ec.getTokenGenesisInfo(groupId.toHex(), 10000)
        ec.getTx(tgi.txid)
        true
    }
    catch (e: Exception)
    {
        LogIt.info(sourceLoc() + ": cannot read genesis of ${groupId}: $e")
        false
    }

    fun storeAssetInfo(assetInfo: AssetInfo)
    {
        /* Asset info is too big for sqlite database
        val db = kvpDb!!
        val json = kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true }
        db.set(assetInfo.groupId.data, json.encodeToString(AssetInfo.serializer(), assetInfo).toByteArray())
         */
        try
        {
            val json = kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true }
            val ais = json.encodeToString(AssetInfo.serializer(), assetInfo).toByteArray()
            assetManagerStorage().storeAssetFile(assetInfo.groupId.toStringNoPrefix() + ".ai", ais)
        }
        catch(e:Exception)
        {
            LogIt.info("Cannot store asset info: ${assetInfo.name} exception: $e")
        }
    }

    fun loadAssetInfo(groupId: GroupId): AssetInfo
    {
        /* Asset info is too big for sqlite database
        val db = kvpDb!!
        val data = db.get(groupId.data)
        */
        val ef = assetManagerStorage().loadAssetFile(groupId.toStringNoPrefix() + ".ai")
        val json = kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true }
        val data = ef.second.openAt(0).readAndClose()
        val ret = json.decodeFromString<AssetInfo>(AssetInfo.serializer(), data.decodeToString())
        ef.second.close()
        if (ret.iconUri != null)
        {
            val bytes = if (ret.iconBytes.value != null) ret.iconBytes.value else
            {
                ret.iconUri?.toString()?.let {
                    try
                    {
                        val cf = loadCardFile(it)
                        cf.second
                    }
                    catch(e:FileNotFoundException)
                    {
                        LogIt.info("Note asset info for ${ret.name} loaded, but no card file ${it}")
                        null
                    }
                }
            }
            bytes?.let { ret.iconImage = makeImageBitmap(it, ASSET_ICON_SIZE, ASSET_ICON_SIZE, ScaleMode.INSIDE) }
            // Completed, but its picture is gone: a completed asset is never loaded again, so it would stay without one.
            // Load it again (an NFT's file is still cached, so this is quick).
            if (bytes == null) ret.loadState = AssetLoadState.UNLOADED
        }
        return ret
    }

    fun clear()
    {
        val assetKeys = access.lock { assets.keys.toList() }
        for (k in assetKeys)
           kvpDb?.delete(k.data)
        access.lock {
            for (v in assets.values)  // clean this data structure in case someone is holding a copy of it
            {
                v.iconUri = null
                v.iconBytes.value = null
                v.tokenInfo = null
                v.publicMediaUri = null
                v.publicMediaBytes = null
                v.ownerMediaUri = null
                v.ownerMediaCache = null
                v.nft = null
                v.loadState = AssetLoadState.UNLOADED
                v.resetRetries()
            }
        }
        // The (reset) AssetInfo objects stay: the accounts' asset lists hold them, and tracking them again reloads them in place
        access.lock { parentDescs.clear() }
        assetManagerStorage().deleteAssetFiles()
    }

    override fun storeAssetFile(filename: String, data: ByteArray): String
    {
        val ret = assetManagerStorage().storeAssetFile(filename, data)
        triggerAssetCheck()  // a newly received asset file should be exported to other apps
        return ret
    }

    override fun loadAssetFile(filename: String): Pair<String, EfficientFile>
        = assetManagerStorage().loadAssetFile(filename)

    override fun deleteAssetFile(filename: String) =
        assetManagerStorage().deleteAssetFile(filename)

    override fun deleteAssetFiles() = assetManagerStorage().deleteAssetFiles()

    override fun storeCardFile(filename: String, data: ByteArray): String
        = assetManagerStorage().storeCardFile(filename, data)

    override fun loadCardFile(filename: String): Pair<String, ByteArray>
        = assetManagerStorage().loadCardFile(filename)

    override fun cacheNftMedia(groupId: GroupId, media: Pair<String?, ByteArray?>): Pair<String?, ByteArray?>
        = assetManagerStorage().cacheNftMedia(groupId, media)

    override fun setExportedAssetFiles(files: Map<String, NftExport>) = assetManagerStorage().setExportedAssetFiles(files)
}

/**
 * A token's application field (appuri or appconnect, spec tokens/nft.md and tokens/tokenDescription.md): its NFT info.json's value
 * [nftValue], which takes precedence, else its token description document [tdd]'s ([tddValue]), each field separately.  The document's
 * value is used only if the document is the token creator's: its genesis commits to its hash, or it is signed by the genesis address.
 * (Otherwise whoever serves it could send the token's invocations elsewhere.)  Blank values are none.
 */
fun tokenAppField(nftValue: String?, tdd: TokenDesc?, tddValue: (TokenDesc) -> String?): String?
{
    nftValue?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    if ((tdd == null) || !(tdd.documentMatchesGenesis() || (tdd.tddAddr != null))) return null
    return tddValue(tdd)?.trim()?.takeIf { it.isNotEmpty() }
}
