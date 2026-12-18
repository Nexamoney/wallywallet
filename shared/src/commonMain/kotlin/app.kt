// Copyright (c) 2023 Bitcoin Unlimited
// Distributed under the MIT software license, see the accompanying file COPYING or http://www.opensource.org/licenses/mit-license.php.
package info.bitcoinunlimited.www.wally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import com.eygraber.uri.Uri
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import info.bitcoinunlimited.www.wally.ui.*
import info.bitcoinunlimited.www.wally.ui.views.fastForwardAccount
import info.bitcoinunlimited.www.wally.ui.views.showRecompositions
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.errors.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Runnable
import kotlinx.io.files.FileNotFoundException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.nexa.assets.AssetLoaderThread
import org.nexa.assets.AssetManager
import org.nexa.assets.triggerAssetCheck
import org.nexa.libnexakotlin.*
import org.nexa.threads.*
import kotlin.coroutines.CoroutineContext
import kotlin.concurrent.Volatile

private val LogIt = GetLog("BU.wally.app")

val i18nLbc = mapOf(
  RinsufficentBalance to S.insufficentBalance,
  RbadWalletImplementation to S.badWalletImplementation,
  RdataMissing to S.PaymentDataMissing,
  RwalletAndAddressIncompatible to S.chainIncompatibleWithAddress,
  RnotSupported to S.notSupported,
  Rexpired to S.expired,
  RsendMoreThanBalance to S.sendMoreThanBalance,
  RbadAddress to S.badAddress,
  RblankAddress to S.blankAddress,
  RblockNotForthcoming to S.blockNotForthcoming,
  RheadersNotForthcoming to S.headersNotForthcoming,
  RbadTransaction to S.badTransaction,
  RfeeExceedsFlatMax to S.feeExceedsFlatMax,
  RexcessiveFee to S.excessiveFee,
  Rbip70NoAmount to S.badAmount,
  RdeductedFeeLargerThanSendAmount to S.deductedFeeLargerThanSendAmount,
  RwalletDisconnectedFromBlockchain to S.walletDisconnectedFromBlockchain,
  RsendDust to S.sendDustError,
  RnoNodes to S.NoNodes,
  RwalletAddressMissing to S.badAddress,
  RunknownCryptoCurrency to S.unknownCryptoCurrency,
  RsendMoreTokensThanBalance to S.insufficentTokenBalance
)

// Includes both screen off AND app minimized
// This has to be long enough to not be tiresome if you are browsing some other app to interact with wally
const val LOCK_IF_PAUSED_FOR_MILLIS = 10*60*1000
// We want it to auto-lock if you minimize your screen and forget to lock, but it cannot be instant or its very irritating if you accidentally hit the blank button
const val LOCK_IF_SCREEN_OFF_FOR_MILLIS = 20*1000

var wallyApp: CommonApp? = null
var forTestingDoNotAutoCreateWallets = false
var kvpDb: KvpDatabase? = null

/** Queue [job] on this pool ([oneJob]: only if no job named [name] is already queued).  [CommonApp.shutdown] stops the app's
 * pools while other threads may still be queueing work into them, and a stopped pool throws "Job issued while pool is stopped",
 * which, uncaught, aborts the process.  Work issued to a stopped pool is moot, so drop it instead.  Returns false if dropped. */
fun ThreadJobPool.laterUnlessStopped(name: String?, oneJob: Boolean = false, job: () -> Unit): Boolean
{
    try
    {
        if (oneJob) oneLater(name!!, job) else later(name, job)
        return true
    }
    catch (e: IllegalStateException)
    {
        val st = poolState
        if (st != ThreadJobPool.ProcessingState.STOPPING && st != ThreadJobPool.ProcessingState.STOPPED) throw e
        LogIt.info(sourceLoc() + ": dropped job ${name ?: ""} issued to stopped pool ${this.name}")
        return false
    }
}

/** A dispatcher that runs on [pool] until [close], then sends any straggling work to [fallback] instead of throwing.
 *
 * [CommonApp.shutdown] closes the app's thread pool, but code outside [CommonApp.coMiscScope] can still be using
 * [CommonApp.coMiscCtxt] (e.g. withContext(wallyApp?.coMiscCtxt)), and shutdown cannot wait for it.  A closed native pool
 * throws from dispatch(), and when that dispatch is the *resume* of a suspended coroutine the throw lands on whatever
 * thread resumed it, outside the coroutine (no try/catch in the coroutine can see it): the process aborts and the
 * coroutine never completes.  Here such work instead finishes on [fallback] (IO, not Default: it has its own thread limit,
 * so stragglers cannot starve Default's coroutines).  Coroutines in a cancelled scope just run their cancellation there. */
class ShutdownSafeDispatcher(private val pool: CloseableCoroutineDispatcher, private val fallback: CoroutineDispatcher = Dispatchers.IO): CoroutineDispatcher()
{
    @kotlin.concurrent.Volatile
    private var closed = false

    override fun dispatch(context: CoroutineContext, block: Runnable)
    {
        if (closed) return fallback.dispatch(context, block)
        try
        {
            pool.dispatch(context, block)
        }
        catch (e: IllegalStateException)
        {
            if (!closed) throw e  // a real failure, not the close() race
            fallback.dispatch(context, block)
        }
    }

    fun close()
    {
        closed = true
        pool.close()
    }

    override fun toString(): String = "ShutdownSafe($pool)"
}

fun tlater(name: String?=null, job: ()->Unit)
{
    // if its null we are exiting
    wallyApp?.threadJobPool?.laterUnlessStopped(name, false, job)
}

fun onetlater(name: String, job: ()->Unit)
{
    // if its null we are exiting
    wallyApp?.threadJobPool?.laterUnlessStopped(name, true, job)
}

/** How many forwarded URLs a long poll connection remembers (see LongPollInfo.forwards); beyond this the oldest are forgotten */
const val LONG_POLL_MAX_FORWARDS = 50

/** A long poll reply that moves the connection to the URL that follows it (spec dpp.md, Wallet Connection) */
const val LONG_POLL_FORWARD = "FORWARD"

/** A long poll reply that opens another connection, to the URL that follows it, keeping this one (spec dpp.md, Wallet Connection) */
const val LONG_POLL_SPLIT = "SPLIT"

/** How many times a connection, and the connections split from it, may split (see LongPollInfo.splitsLeft) */
const val LONG_POLL_MAX_SPLITS = 3

@Serializable
data class LongPollInfo(val proto: String, val hostPort: String, val cookie: String?, var active: Boolean = true, var lastPing: Long = 0,
  /** The URLs this connection was forwarded to, most recent last: it polls the most recent.  "Q" goes back to the one before. */
  val forwards: MutableList<String> = mutableListOf(),
  /** The URL this connection was opened with, if it was split from another (otherwise it is made from [proto], [hostPort] and [cookie]) */
  val baseUrl: String? = null,
  /** How many more times this connection may split.  A split lowers it by one, and the new connection starts with the lowered value. */
  var splitsLeft: Int = LONG_POLL_MAX_SPLITS,
  /** The TDPP topic of the request that opened this connection, if any: it picks which registration's domain challenge is sent (see
   * registeredDomainChallenge) */
  val topic: String? = null)
{
    /** The URL this connection polls now: the most recent forward, or the original connection */
    fun url(): String
    {
        forwards.lastOrNull()?.let { return it }
        baseUrl?.let { return it }
        val cookieString = if (cookie != null) "?cookie=${cookie}" else ""
        val url = urlRoute() + cookieString
        return url
    }

    /** Move the connection to [url], forgetting the oldest forward if there are too many */
    fun forward(url: String)
    {
        forwards.add(url)
        while (forwards.size > LONG_POLL_MAX_FORWARDS) forwards.removeAt(0)
    }

    /**
     * Where this connection is kept (AccessHandler's active connections): by the URL it was opened with (not where it was forwarded to).
     * That includes its cookie, so a site's sessions (e.g. the same page open on a phone and a laptop) each have a connection.
     */
    fun key(): String = baseUrl ?: (urlRoute() + (if (cookie != null) "?cookie=${cookie}" else ""))

    /** Go back to the URL before the current forward.  Returns false if there was no forward (the connection should end). */
    fun back(): Boolean
    {
        if (forwards.isEmpty()) return false
        forwards.removeAt(forwards.size - 1)
        return true
    }
    fun urlRoute(): String
    {
        return proto + "://" + hostPort + "/_lp"
    }
}

/** incompatible changes, extra fields added, fields and field sizes are the same, but content may be extended (that is, addtl bits in enums) */
val WALLY_DATA_VERSION = byteArrayOf(1, 0, 0)

/** returns true if some old accounts existed */
expect fun convertOldAccounts(): Boolean

/**
 * Tests only: keep this run's files (databases, and the log if it is not open yet) in the directory the test launch names, if it names
 * one (on the JVM, the system property "wally.testDataDir", e.g. from gradle -PtestDataDir=/tmp/x), instead of the current directory.
 * So test runs, for example on several hosts sharing this source tree, do not share (and corrupt) one set of databases.
 */
expect fun useTestDataDirectory()

@Volatile var backgroundStop = false   // If true, tell the background loop to stop processing -- reset to false whenever we enter backgroundSync
@Volatile var backgroundOnly = true    // Set to false when the GUI is launched so we know that the app is also in the foreground
/**
    Execute a background sync.  Call the passed completion function when done, do not return until completed
 */
fun backgroundSync(completion: () -> Unit)
{
    org.nexa.threads.setThreadName("background_sync")
    // Perform your background synchronization work here
    // ...
    backgroundStop = false
    wallyApp!!.openAllAccounts()  // Creating an account will automatically launch blockchain and wallet sync threads
    millisleep(10000U)     // Give those threads time to connect to another node and get block headers.
                                  // Otherwise the system may think accounts are synced simply because it doesn't have any up to date info.

    // wait for all accounts to report being synced
    if (wallyApp!!.accountLock.lock { wallyApp!!.accounts.size } > 0)
    {
        var unsynced = 0
        do
        {
            unsynced = 0
            for (a in wallyApp!!.accountLock.lock { wallyApp!!.accounts.values.toList() })
            {
                // We only want to do this if we are in background mode, otherwise the foreground code handles it
                if (backgroundOnly == false) return
                val wal = a.wallet
                if (!wal.synced())
                {
                    LogIt.info("${wal.name}: background syncing at ${wal.chainstate?.syncedHeight} of ${wal.blockchain.curHeight}")
                    unsynced++
                }
            }
            LogIt.info(sourceLoc() + " Background work: Still syncing $unsynced accounts")
            if (backgroundStop) break
            millisleep(30000U)
        } while(unsynced != 0 && !backgroundStop)
    }
    for (a in wallyApp!!.accountLock.lock { wallyApp!!.accounts.values.toList() })
    {
        a.wallet.save(true)
    }
    LogIt.info("Background sync completed")
    // Once done, call completion()
    completion()
}

/**
    To be called shortly before the task’s background time expires.
    Cancel any ongoing work and to do any required cleanup in as short a time as possible.
    `cancelBackgroundSync()` is to be called by a background work expiration handler.
    The time allocated by the system for expiration handlers to cancel ongoing work doesn’t vary with the number of background tasks.
    `cancelBackgroundSync()` must complete before the allocated background task's time.
 */
fun cancelBackgroundSync()
{
    // DRAFT: Improve and test this function
    backgroundStop = true
    val acts = wallyApp!!.accountLock.lock { wallyApp!!.accounts.values }

    for (c in acts)
    {
        c.wallet.stop()
        c.chain.stop()
    }
}


/** The host part of [hostPort] (e.g. "example.com:7997" -> "example.com") */
fun hostOf(hostPort: String): String = hostPort.split(":")[0]

const val LONG_POLL_MAX_DISCONNECTED_AGE_MS = 1000 * 60 * 30  // 30 minutes in milliseconds

const val ACCOUNT_STARTUP_STAGGER_MS = 75UL  // delay between starting each account at launch (#652)
class AccessHandler(val app: CommonApp)
{
    @Volatile var done: Boolean = false
    var nextSave: Long = 0L

    val sync: iMutex = Mutex()
    protected val activeLongPolls = mutableMapOf<String, LongPollInfo>()

    /** The hosts (without port) the wallet has an active connection to, for the UI to show */
    val connectedHosts: MutableStateFlow<Set<String>> = MutableStateFlow(setOf())

    /** Tell the platform which sites the wallet is now connected to (see walletConnectionsChanged) */
    protected fun connectionsChanged()
    {
        val hosts = sync.synchronized { activeLongPolls.values.filter { it.active }.map { it.hostPort }.distinct() }
        connectedHosts.value = hosts.map { hostOf(it) }.toSet()
        try { walletConnectionsChanged(hosts) }
        catch (e: Exception) { LogIt.info(sourceLoc() + ": cannot report the wallet's connections: $e") }
    }

    /**
     * End every connection and forget them (Settings' Stop App), so that they are not restored the next time Wally starts: not even
     * when it starts in the background (e.g. for its background sync).  Closing Wally otherwise (e.g. swiping it away) keeps them.
     */
    fun endAllConnections()
    {
        sync.synchronized {
            for (lp in activeLongPolls.values) lp.active = false
            activeLongPolls.clear()
        }
        saveLongPollInfo(true)
        connectionsChanged()
    }

    /**
     * End every connection to [host] (port ignored), including connections split from them, and forget them (the user disconnected).
     * A poll in flight finishes but is not repeated.  Returns true if any connection was ended.
     */
    fun disconnect(host: String): Boolean
    {
        val h = hostOf(host)
        val ended = sync.synchronized {
            val matches = activeLongPolls.entries.filter { hostOf(it.value.hostPort) == h }
            for (m in matches)
            {
                m.value.active = false
                activeLongPolls.remove(m.key)
            }
            matches.any()
        }
        if (ended)
        {
            saveLongPollInfo(true)
            connectionsChanged()
        }
        return ended
    }

    /**
     * Connect to [hostPort] (a long poll), for the session [cookie].  [topic]: that of the request that asked for the connection, if any.
     * Each session (cookie) of a site has its own connection (spec dpp.md, Wallet behavior): a connection for another session of the
     * same site is kept.  Only a connection for this same session is replaced.
     */
    fun startLongPolling(proto: String, hostPort: String, cookie: String?, topic: String? = null)
    {
        val lpInfo = sync.synchronized()
        {
            val info = LongPollInfo(proto, hostPort, cookie, topic = topic)
            activeLongPolls[info.key()]?.let {
                LogIt.info("Already long polling ${info.key()}, replacing it with a new long poll.")
                it.active = false
            }
            activeLongPolls[info.key()] = info
            info
        }
        connectionsChanged()
        app.later { longPolling(lpInfo) }
    }

    /**
     * Open a connection to [url], split from [from] (a "SPLIT" reply), unless [from] may not split any more or a connection is already
     * polling [url].  Returns true if it was opened: then [from]'s splits left go down by one, and the new connection
     * starts with that many.
     */
    fun split(from: LongPollInfo, url: String): Boolean
    {
        if (from.splitsLeft <= 0) return false
        val u = try { Uri.parse(url) } catch (e: Exception) { return false }
        val host = u.host ?: return false
        val proto = u.scheme ?: return false
        val hostPort = if (u.port == -1) host else "$host:${u.port}"
        val child = sync.synchronized()
        {
            // Already polling this URL (a split, or any connection now at it): nothing to do.  Another URL on the same site is a new connection.
            if (activeLongPolls.values.any { it.active && (it.url() == url) }) return@synchronized null
            from.splitsLeft -= 1
            val c = LongPollInfo(proto, hostPort, null, baseUrl = url, splitsLeft = from.splitsLeft, topic = from.topic)
            activeLongPolls[c.key()] = c
            c
        } ?: return false
        connectionsChanged()
        app.later { longPolling(child) }
        return true
    }

    /** [lpInfo] has ended: forget it (unless it was already replaced by a new connection) */
    protected fun endLongPolling(lpInfo: LongPollInfo)
    {
        sync.synchronized {
            if (activeLongPolls[lpInfo.key()] === lpInfo) activeLongPolls.remove(lpInfo.key())
        }
        connectionsChanged()
    }

    /** The active connection now polling [url], if any (e.g. one split to it) */
    fun connectionPolling(url: String): LongPollInfo?
    {
        return sync.synchronized { activeLongPolls.values.firstOrNull { it.active && (it.url() == url) } }
    }

    fun saveLongPollInfo(force: Boolean = false)
    {
        if (force || (nextSave < epochMilliSeconds()))
          {
              val db = kvpDb
              if (db != null)  // Saving the long polling info is a convenience thing so tolerate it not working
              {
                  val lps = Json.encodeToString(activeLongPolls)
                  db.set("activeLongPolls", lps.toByteArray())
                  nextSave = epochMilliSeconds() + 15000L
              }
          }
    }

    /** Call on initialization to restore any long polling that has not timed out */
    fun restoreLongPolling()
    {
        val db = kvpDb
        if (db != null)  // Saving the long polling info is a convenience thing so tolerate it not working
        {
            val v = db.getOrNull("activeLongPolls")
            if (v != null)
            {
                val alps = Json.decodeFromString<MutableMap<String, LongPollInfo>>(v.decodeUtf8())
                val tooOld = epochMilliSeconds() - LONG_POLL_MAX_DISCONNECTED_AGE_MS
                for (a in alps)
                {
                    // (Kept by its key: older versions kept a connection by its host)
                    val key = a.value.key()
                    sync.synchronized {
                        if (!activeLongPolls.contains(key))  // We are not already connected
                        {
                            if (a.value.active && (a.value.lastPing > tooOld))  // We last connected to this long poll recently
                            {
                                activeLongPolls[key] = a.value  // add it to our active list
                                app.later { longPolling(a.value, quietStart = true) }  // Start polling
                            }
                        }
                    }
                }
            }
            saveLongPollInfo()
            connectionsChanged()
        }
    }

    /**
     * An active connection to [host] (not one split from another: those are found by their URL, see [connectionPolling]).  A host with a
     * port must match it, preferably; one without matches any port.  With [cookie], only a connection for that session matches (a site may
     * have several, one per session); without, any of them.
     */
    fun activeTo(host: String, cookie: String? = null): LongPollInfo?
    {
        val candidates = sync.synchronized {
            activeLongPolls.values.filter { it.active && (it.baseUrl == null) && ((cookie == null) || (it.cookie == cookie)) }
        }
        if (host.contains(":")) candidates.firstOrNull { it.hostPort == host }?.let { return it }
        return candidates.firstOrNull { hostOf(it.hostPort) == hostOf(host) }
    }

    protected suspend fun longPolling(lpInfo: LongPollInfo, quietStart: Boolean = false)
    {
        var connectProblems = 0
        var url = lpInfo.url()  // Changes when the connection is forwarded, or goes back


        val client = GetHttpClient(timeoutInMs=60000)

        var count = 0
        var avgResponse = 0.0f
        while (!done && lpInfo.active)
        {
            val start = epochMilliSeconds()
            try
            {
                LogIt.info(sourceLoc() + ": Long poll to $url begin.")
                // Connecting (the first poll, i=0): give a site this wallet is registered with its domain challenge, so that it can prove
                // its control of assets from now on (spec dpp.md, Registration Response), even in a session other than the one it registered in
                val chal = if (count == 0) domainChallengeParam(url, lpInfo.topic) else ""
                val response: HttpResponse = client.get(url + (if (url.contains("?")) "&" else "?") + "i=${count}" + chal) {}
                val respText = response.bodyAsText()
                connectProblems = 0

                // Server tells us to quit long polling
                if ((response.status == HttpStatusCode.BadRequest)||(response.status == HttpStatusCode.NotFound))
                {
                    LogIt.warning(sourceLoc() + ": Long polling to $url stopped due to error response ${response.status}.")
                    // You can get NotFound if you scan an old QR code
                    // don't show this if we are just starting up quietly
                    if (!(quietStart && count<5)) displayWarning(i18n(S.refreshQR))
                    endLongPolling(lpInfo)
                    return
                }

                if (respText == "A")  // Accept will only be returned if we provide a count of 0
                {
                    LogIt.info(sourceLoc() + ": Long poll to $url accepted.")
                    if (!quietStart) displaySuccess(S.connectionEstablished)
                    lpInfo.lastPing = epochMilliSeconds()
                }
                else if (respText.startsWith(LONG_POLL_FORWARD) && respText.substring(LONG_POLL_FORWARD.length).isNotBlank())
                {
                    // Poll this URL instead, from the start (i=0), remembering where we were (see "Q")
                    val to = respText.substring(LONG_POLL_FORWARD.length).trim()
                    LogIt.info(sourceLoc() + ": Long poll to $url forwarded to $to.")
                    lpInfo.lastPing = epochMilliSeconds()
                    lpInfo.forward(to)
                    url = lpInfo.url()
                    count = -1  // the count += 1 below makes the next poll i=0
                    saveLongPollInfo(true)
                }
                else if (respText.startsWith(LONG_POLL_SPLIT) && respText.substring(LONG_POLL_SPLIT.length).isNotBlank())
                {
                    // Also poll this URL, as a separate connection; this one carries on
                    val to = respText.substring(LONG_POLL_SPLIT.length).trim()
                    lpInfo.lastPing = epochMilliSeconds()
                    if (split(lpInfo, to)) LogIt.info(sourceLoc() + ": Long poll to $url split to $to (${lpInfo.splitsLeft} splits left).")
                    else LogIt.info(sourceLoc() + ": Long poll to $url not split to $to (already connected, or no splits left).")
                    saveLongPollInfo(true)
                }
                else if ((respText == "Q") && lpInfo.back())
                {
                    // Quit a forwarded connection: go back to the URL it was forwarded from, from the start (i=0)
                    LogIt.info(sourceLoc() + ": Long poll to $url ended (server request), returning to ${lpInfo.url()}.")
                    lpInfo.lastPing = epochMilliSeconds()
                    url = lpInfo.url()
                    count = -1  // the count += 1 below makes the next poll i=0
                    saveLongPollInfo(true)
                }
                else if (respText == "Q")
                {
                    LogIt.info(sourceLoc() + ": Long poll to $url ended (server request).")
                    // don't show this if we are just starting up quietly
                    if (!(quietStart && count<5)) displaySuccess(S.connectionClosed)
                    endLongPolling(lpInfo)
                    return // Server tells us to quit long polling
                }
                // error 503: This is a typical response from apache if the underlying server goes down
                else if ("Service Unavailable" in respText)
                {
                    LogIt.info(sourceLoc() + ": Long poll to $url ended (server returned 503).")
                    // don't show this if we are just starting up quietly
                    if (!(quietStart && count<5)) displayWarning(i18n(S.connectionClosed))
                    endLongPolling(lpInfo)
                    return // Server tells us to quit long polling
                }
                else if (respText != "")
                {
                    LogIt.info(sourceLoc() + ": Long poll to $url returned with this request: $respText")
                    lpInfo.lastPing = epochMilliSeconds()
                    app.handlePaste(respText)
                }
                else
                {
                    lpInfo.lastPing = epochMilliSeconds()
                    LogIt.info(sourceLoc() + ": Long poll to $url finished with no activity.")
                }
                saveLongPollInfo()  // It will only save every few seconds irrespective of how often the function is called
                count += 1
            }
            catch (e: Throwable)  // network error?
            {
                if (connectProblems > 600)
                {
                    LogIt.info(sourceLoc() + ": Long poll to $url connection exception $e, stopping.")
                    endLongPolling(lpInfo)
                    return
                }
                LogIt.info(sourceLoc() + ": Long poll to $url connection exception $e, retry count $connectProblems.")
                connectProblems += 1
                delay(3000)
            }
            val end = epochMilliSeconds()
            avgResponse = ((avgResponse*49f)+(end-start))/50.0f
            // limit runaway polling, if the server misbehaves by responding right away
            // but this will allow a burst of messages before things slow down
            if (avgResponse<1000)
                delay(500)
        }
        LogIt.info(sourceLoc() + ": Long poll to ${lpInfo.hostPort} ($url) ended (done).")
        endLongPolling(lpInfo)
    }
}

open class CommonApp(val runningTests: Boolean)
{
    // Set to true if this is the first time this app has ever been run
    var firstRun = false
    @Volatile
    var accountsClosed = true

    val accessHandler = AccessHandler(this)

    private val coMiscDispatcher = ShutdownSafeDispatcher(newFixedThreadPoolContext(8, "app"))
    val coMiscCtxt: CoroutineContext = coMiscDispatcher
    val coMiscScope: CoroutineScope = kotlinx.coroutines.CoroutineScope(coMiscCtxt + SupervisorJob())

    val threadJobPool = ThreadJobPool("tapp", 4)

    val accountLock = org.nexa.threads.Mutex()
    val accounts: MutableMap<String, Account> = mutableMapOf()

    // The currently selected account
    var focusedAccount: MutableStateFlow<Account?> = MutableStateFlow(null)

    // You can access the primary account object in a manner that throws an exception or returns a null, your choice
    var nullablePrimaryAccount: Account? = null

    val assetManager = AssetManager()
    val tpDomains: TricklePayDomains = TricklePayDomains()

    var assetLoaderThread: iThread? = null
    private val assetPassLock = org.nexa.threads.Mutex()
    var periodicAnalysisThread: iThread? = null

    @Volatile var isShutDown = false
    private val shutDownStarted = atomic(false)

    // these callbacks will be called when all the accounts are loaded up
    // unless whenReady is null, in which case the callback is called right away
    // protected because you should call runWhenReady
    protected var whenReady: MutableList<()->Unit>? = mutableListOf<()->Unit>()

    // Schedule something to run when all accounts are loaded
    fun runWhenReady(thunk:()->Unit)
    {
        if(accountLock.lock {
            val tmp = whenReady
            if (tmp != null)
            {
                tmp.add(thunk)
                false
            }
            else true
        }) thunk()
    }

    lateinit var preferenceDB: SharedPreferences

    init
    {
        threadJobPool.excessiveThreadHandler = {
            LogIt.info(sourceLoc() + ": Out of Wally Job threads Num threads: ${it.allThreads.size}  Available: ${it.availableThreads.value}  Jobs: ${it.jobs.size}  Total jobs run: ${it.totalJobsRun}")
            true
        }
        threadJobPool.start()
        if (runningTests)
        {
            runningTheTests = true
            useTestDataDirectory()
            TEST_PREF = "test_"
            forTestingDoNotAutoCreateWallets = true
            dbPrefix = "test_"
        }
        // Set up the libnexakotlin translations
        appI18n = { libErr: Int -> i18n(i18nLbc[libErr] ?: libErr) }
        // electrumLogging = true
    }

    /** Return an ordered map of the visible accounts (in display order) */
    fun orderedAccounts(visibleOnly: Boolean = true): ListifyMap<String, Account>
    {
        return accountLock.synchronized {
            ListifyMap(accounts, { if (visibleOnly) it.value.visible else true }, object : Comparator<String>
            {
                override fun compare(a: String, b: String): Int
                {
                    return a.compareTo(b)
                }
            })
        }
    }

    var primaryAccount: Account
        get()
        {
            return accountLock.synchronized {
                var tmp = nullablePrimaryAccount
                if (tmp == null)
                {
                    tmp = defaultPrimaryAccount()
                    nullablePrimaryAccount = tmp
                }
                tmp
            }
        }
        set(act: Account)
        {
            val name = accountLock.synchronized()
            {
                nullablePrimaryAccount = act
                act.name
            }
            with(preferenceDB.edit())
            {
                putString(PRIMARY_ACT_PREF, name)
                commit()
            }
        }

    /** Return some account that's visible in order of focused, primary, then any visible account starting with Nexa then testnet, regtest.
     * Throws throw PrimaryWalletInvalidException() is there is nothing */
    @Composable
    fun focusedAccount(): Account?
    {
        focusedAccount.collectAsState().value?.let { if (it.visible) return it }
        nullablePrimaryAccount?.let { if (it.visible) return it }
        return defaultPrimaryAccount()
    }

    /** Return some account that's visible in order of focused, primary, then any visible account starting with Nexa then testnet, regtest.
     * Throws throw PrimaryWalletInvalidException() is there is nothing */
    fun preferredVisibleAccount(): Account
    {
        focusedAccount.value?.let { if (it.visible) return it }
        nullablePrimaryAccount?.let { if (it.visible) return it }
        return defaultPrimaryAccount()
    }

    /** Return some account that's visible in order of focused, primary, then any visible account starting with Nexa then testnet, regtest.
     * @return null if there is no matching account */
    fun preferredVisibleAccountOrNull(): Account?
    {
        focusedAccount.value?.let { if (it.visible) return it }
        nullablePrimaryAccount?.let { if (it.visible) return it }
        return try
        {
            defaultPrimaryAccount()
        }
        catch (exception: PrimaryWalletInvalidException)
        {
            null
        }
    }

    // Returns a visible account that matches the blockchain of the passed address, in the following order of preference:
    // The passed account
    // The preferredVisibleAccount (focused/selected account)
    // The defaultPrimaryAccount
    // Order shown in the UI home page
    //
    // If no account matches the blockchain of the passed address (or if that text is not even an address), null is returned
    fun visibleAccountFor(address: String, defaultAccount: Account? = null): Account?
    {
        try
        {
            val p = PayAddress(address)
            if (defaultAccount?.wallet?.chainSelector == p.blockchain) return defaultAccount  // Stick with the current one if we can
            var cand = preferredVisibleAccountOrNull()  // Or try our preferred account
            if (cand?.wallet?.chainSelector == p.blockchain) return cand
            cand = kotlin.runCatching { defaultPrimaryAccount() }.getOrNull()
            if (cand?.wallet?.chainSelector == p.blockchain) return cand
            for (act in orderedAccounts(true))
            {
                if (act.wallet.chainSelector == p.blockchain) return act
            }
            // there's nothing that will handle this address
            return null
        }
        catch(e: Exception)  // not an address
        {
            return null
        }
    }

    fun defaultPrimaryAccount(): Account
    {
        val selectedAccountName = preferenceDB.getString(SELECTED_ACCOUNT_NAME_PREF, null)
        return accountLock.lock {
            // return the one stored in preferences
            val selectedAccountPref = accounts[selectedAccountName]
            if (selectedAccountPref != null && selectedAccountPref.visible)
            {
                return@lock selectedAccountPref
            }

            // return the first visible Nexa wallet
            for (i in accounts.values)
            {
                // LogIt.info("looking for primary at wallet " + i.name + "blockchain: " + i.chain.name)
                if ((i.wallet.chainSelector == ChainSelector.NEXA) && i.visible) return@lock i
            }
            for (i in accounts.values)
            {
                // LogIt.info("falling back to testnet")
                if ((i.wallet.chainSelector == ChainSelector.NEXATESTNET) && i.visible) return@lock i
            }
            for (i in accounts.values)
            {
                // LogIt.info("falling back to regtest")
                if ((i.wallet.chainSelector == ChainSelector.NEXAREGTEST) && i.visible) return@lock i
            }
            throw PrimaryWalletInvalidException()
        }
    }

    fun amIbackground():Boolean  // TODO return true if the app is in the background
    {
        return false
    }

    private val _hasAssetsState = MutableStateFlow<Boolean?>(null)
    /** True when any account holds assets, false when none do, null until counted -- null is not false. */
    val hasAssetsState: StateFlow<Boolean?> = _hasAssetsState.asStateFlow()

    /** Recompute [hasAssetsState] under [accountLock]: true beats null, null beats false. */
    fun updateHasAssets()
    {
        _hasAssetsState.value = accountLock.lock {
            val known = accounts.values.map { it.hasAssetsState.value }
            if (known.any { it == true }) true
            else if (known.any { it == null }) null
            else false
        }
    }

    /** Do whatever you pass but not within the user interface context, asynchronously.
     * Launching into these threads means your task will outlast the activity it was launched in */
    fun later(fn: suspend () -> Unit): Unit
    {
        // After shutdown() the scope is cancelled and its dispatcher closed: a closed native dispatcher throws on dispatch
        // (even for a coroutine born cancelled), so drop the work rather than abort whatever thread is issuing it.
        if (isShutDown) return
        try
        {
            launch(coMiscScope) {
                try
                {
                    fn()
                } catch (e: Exception) // Uncaught exceptions will end the app
                {
                    handleCoroutineException(e)
                }
            }
        }
        catch (e: IllegalStateException)
        {
            if (!isShutDown) throw e
            LogIt.info(sourceLoc() + ": dropped coroutine launched during app shutdown")
        }
    }

    /**  Handle an app-wide paste, scanned QR code, or any other way of getting a command into the wallet
     * @param urlStrParam the pasted info
     * @param autoHandle if true, do whatever you are supposed to do
     * @param then After analysis (and execution if autoHandle) call this function.  The parameters tell you what the next step ought to be (or was if autohandled)

      * We wouldn't notify if this app produced the Intent from active user input (like QR scan) but if it came from a long poll, then notify.
      * Notifying and startActivityForResult produces a double call to that intent
      * the callback takes what is loosely the response URL, the response POST data, and a true/false value that if provided,
      * sums up whether the paste was generally "accepted" or "rejected"
    */
    fun handlePaste(urlStrParam: String, autoHandle: Boolean = true, then: ((String,String, Boolean?)->Unit)?= null): Boolean
    {
        LogIt.info(sourceLoc() + ": QR/Paste is $urlStrParam")
        var urlStr = urlStrParam.trim()
        try
        {
            var uri = Uri.parse(urlStr)
            var scheme = uri.scheme?.lowercase()
            val app = wallyApp
            if (app == null) return false // should never occur

            // This is a workaround to support apps that only link http or https but android can launch it into wally
            // The transformation is http://fake_domain_to_trigger_the_wallet/<actual scheme>/<actual reply domain>/<rest of the intent>
            if (scheme == "http" || scheme == "https")
            {
                val uriq = if (uri.encodedQuery != null) "?" + uri.encodedQuery else ""
                val p = (uri.encodedPath?.drop(1) ?: "") + uriq
                var actualUri = ""
                // For blockchain URI schemes there is no domain so nexa/address -> nexa:address, not nexa://address
                for (c in uriToChain)
                {
                    val prefix = p.take(c.key.length).lowercase()
                    if (prefix == c.key)
                    {
                        actualUri = p.replaceFirst("/", ":")
                        break
                    }
                }
                if (actualUri == "")
                    actualUri = p.replaceFirst("/","://")
                urlStr = actualUri
                uri = Uri.parse(actualUri)
                scheme = uri.scheme?.lowercase()
            }

            // This is just saying open wally, no additional command (http://w.nexa.org, for example)
            if (urlStr == "") return true

            // see if this is an address without the prefix
            val whichChain = if (scheme == null)
            {
                try
                {
                    ChainSelectorFromAddress(urlStr)
                }
                catch (e: UnknownBlockchainException)
                {
                    //displayError(S.unknownCryptoCurrency, urlStr)
                    //return false
                    null
                }
            }
            else uriToChain[scheme]
            LogIt.info(sourceLoc() + ": QR code refers to $whichChain ${chainToName[whichChain]}")
            val attribs = uri.queryMap()
            if (whichChain != null)  // handle a blockchain address (by preparing the send to)
            {
                val stramt = attribs["amount"]
                val strlabel = attribs["label"]
                val strmessage = attribs["message"]
                var amt: BigDecimal? = null

                if (stramt != null)
                {
                    amt = try
                    {
                        stramt.toCurrency()
                    }
                    catch (e: NumberFormatException)
                    {
                        throw BadAmountException(S.detailsOfBadAmountFromIntent)
                    }
                    catch (e: ArithmeticException)  // Rounding error
                    {
                        // If someone is asking for sub-satoshi quantities, round up and overpay them
                        LogIt.warning("Sub-satoshi quantity ${stramt} requested.  Rounding up")
                        BigDecimal.fromString(stramt, NexaMathMode)
                    }
                }
                else
                {
                    // providing no amount is fine
                }

                val note = run {
                    val label = strlabel?.decodeURLPart()
                    val message = strmessage?.decodeURLPart()
                    if (label != null && message != null) label + ":" + message
                    else label ?: message
                }
                // When deep linking from native camera that is currently only supported on iOS, and handling the
                // String content from the QR code navigating directly to the desired screen is enough.
                // I don't think we need an external GUI drive to do this now that nav is a global variable
                val toAddress = chainToURI[whichChain] + ":" + uri.body()
                // The user must decide whether to pay: if this came while Wally is in the background (e.g. a connected site sent it),
                // a notification brings them to the send screen
                nav.go(
                  screen = ScreenId.Send,
                  data = SendScreenNavParams(
                    toAddress = toAddress,
                    amount = amt,
                    note = note
                  ),
                  notifyTitle = S.PaymentRequest,
                  // e.g. "1,000.00 tNEX Payment Request", to the address
                  notifyTitleText = amt?.let { i18n(S.TpPayNotifTitle) % mapOf("amt" to "${formatAmount(it, whichChain)} ${chainToCurrencyCode[whichChain] ?: ""}") },
                  notifyContent = toAddress
                )

            }
            else if (scheme == IDENTITY_URI_SCHEME)
            {
                if (then != null) HandleIdentity(uri, autoHandle, { nextreq, body, ok ->
                    if (ok==true)
                    {
                        val op = attribs["op"]
                        if (op == "login")
                        {
                            app.handleLogin(nextreq)
                        }
                        else if ((op == "reg") || (op == "info"))
                        {
                            app.handlePostLogin(nextreq, body)
                        }
                        else if (op == "sign")
                        {
                            val reply = attribs["reply"]
                            if (reply == null || reply == "true")
                            {
                                try
                                {
                                    val result = Url(nextreq).readBytes(HTTP_REQ_TIMEOUT_MS, 1000)
                                    if (result.size < 100) displayNotice(result.decodeUtf8())
                                }
                                catch (e: CannotLoadException)
                                {
                                    displayError(S.connectionException)
                                }
                                catch (e: Exception)
                                {
                                    displayUnexpectedException(e)
                                }
                            }
                        }
                    }
                    // After doing it, pass it on
                    then.invoke(nextreq, body, ok)
                    true
                } )
                else HandleIdentity(uri, autoHandle, null)
            }
            else if (scheme == TDPP_URI_SCHEME)
            {
                // TODO autoHandle
                HandleTdpp(uri, then)
            }
            else
            {
                return false
            }
            return true
        }
        catch (e: TdppException)
        {
            displayError(e.message ?: e.toString())
        }
        catch(e: Exception)
        {
            LogIt.info("unexpected exception handling QR code $urlStr")
            displayUnexpectedException(e)
        }
        return false
    }


    fun handleNonIntentText(text: String)
    {
        // NOTE: in certain contexts (app is background), the UI thread may not even be running so do not require completion of any laterUI tasks
        LogIt.info(sourceLoc() + "TODO: handleNonIntentText: " + text)

        /*
        // Clean out an old payment protocol if you are pasting a new send in
        paymentInProgress = null
        laterUI {
            updateSendBasedOnPaymentInProgress()
        }

        lastPaste = text
        if (text.contains('?'))  // BIP21 or BIP70
        {
            for (c in accounts.values)
            {
                if (text.contains(c.chain.uriScheme))  // TODO: prefix not contains
                {
                    handleSendURI(text)
                    return
                }
            }
        }
        else
        {
            val notify = amIbackground()
            laterUI {
                val a = updateSendAddress(text, !notify)
                if (notify)
                {
                    LogIt.info("Wally in background, sending notification")
                    var intent = Intent(this, MainActivity::class.java)
                    val addrString = a.toString() ?: ""
                    intent.data = addrString.toUri()
                    val nid = app?.notifyPopup(intent, i18n(R.string.sendRequestNotification), i18n(R.string.toColon) + addrString, this, false)
                    intent.extras?.putIntegerArrayList("notificationId", arrayListOf(nid))
                }
            }
            return
        }
        throw PasteUnintelligibleException()

         */
    }


    /** Execute a login request to a 3rd party web site via the nexid protocl.  This is done within the app context so that the login activity can return before the async login process
     * is completed.
     */
    fun handleLogin(loginReqParam: String)
    {
        val url = Url(loginReqParam)
        try
        {
            val result = url.readBytes()
            if (result.size < 100) displayNotice(result.decodeUtf8())  // sanity check result then display it
        }
        catch(e: CannotLoadException)
        {
            displayError(S.connectionException)
        }
        catch(e: Exception)  // java.net.ConnectException (connectin refused probably)
        {
            logThreadException(e, "attempting to GET to $url")
            displayError(S.connectionException)
        }
    }

    fun handlePostLogin(loginReqParam: String, jsonBody: String): Boolean
    {
        val url = Url(loginReqParam)
        try
        {
            LogIt.info("POSTing login ${url.toString()}")
            val result = url.readPostBytes(jsonBody, timeoutInMs = 3000)
            if (result.size < 100)
            {
                LogIt.info("POST returned ${result.decodeUtf8()}")
                displayNotice(result.decodeUtf8())
            }  // sanity check result then display it
        }
        catch(e: CannotLoadException)
        {
            displayError(S.connectionException)
            return false
        }
        catch(e: Exception)  // java.net.ConnectException (connectin refused probably)
        {
            logThreadException(e, "attempting to POST to $url with contents\n$jsonBody")
            displayError(S.connectionException)
            return false
        }
        return true
    }


    /** Returns true if accounts are synced */
    fun isSynced(visibleOnly: Boolean = true): Boolean
    {
        // take a copy because wallet.synced() is a blocking function
        val cpy = accountLock.lock { accounts.toMap() }
        for (ac in cpy)
        {
            if ((!visibleOnly || ac.value.visible) && (!ac.value.wallet.synced())) return false
        }
        return true
    }

    fun onCreate()
    {
        preferenceDB = getSharedPreferences(TEST_PREF + PREFERENCE_FILE_NAME, PREF_MODE_PRIVATE)
        notInUIscope = coMiscScope

        LogIt.info(sourceLoc(10) + " Wally Wallet App Started")

        val availableRam = platformRam()
        LogIt.info("Available RAM: $availableRam")

        if (availableRam != null && availableRam < 2048L*1024L*1024L)
        {
            LogIt.info("Using low RAM settings")
            DEFAULT_MAX_RECENT_BLOCK_CACHE = 2
            DEFAULT_MAX_RECENT_MERKLE_BLOCK_CACHE = 3
            DEFAULT_MAX_RECENT_TX_CACHE = 10
            DEFAULT_MAX_RECENT_HEADER_CACHE = 25
        }

        // Set up all the preference globals
        devMode = preferenceDB.getBoolean(DEV_MODE_PREF, false)
        allowAccessPriceData = preferenceDB.getBoolean(ACCESS_PRICE_DATA_PREF, true)
        localCurrency = defaultFiatCurrency(preferenceDB)
        fiatCurrencyCode = localCurrency  // what every balance in the UI is labelled with
        showIdentityPref.value = preferenceDB.getBoolean(SHOW_IDENTITY_PREF, false)
        showTricklePayPref.value = preferenceDB.getBoolean(SHOW_TRICKLE_PAY_PREF, false)
        showAssetsPref.value = preferenceDB.getBoolean(SHOW_ASSETS_PREF, true)
        experimentalUI.value = preferenceDB.getBoolean(EXPERIMENTAL_UX_MODE_PREF, false)
        soundEnabled.value = preferenceDB.getBoolean(SOUND_ENABLED_PREF, true)
        showRecompositions.value = preferenceDB.getBoolean(RECOMPOSITIONS_MODE_PREF, false)

        openKvpDbIfNeeded()
        openAccountsTriggerGui()
        laterJob { tpDomains.load() }

        assetLoaderThread = AssetLoaderThread({ nullablePrimaryAccount != null}, { !isShutDown }, assetPassLock) {
            accountLock.lock {
                accounts.values.toList()
            }
        }
        periodicAnalysisThread = uxPeriodicAnalysis { !isShutDown }

        later { autoFastForwardFocusedAccount() }
    }

    /** Watches the focused account and automatically starts a Fast Sync (fast-forward) the first time it becomes
     *  eligible, so the user doesn't have to trigger it manually while the chain slowly catches up.  This fires on
     *  exactly the condition that lights up the manual Fast Sync button (see [fastForwardAvailable]). */
    suspend fun autoFastForwardFocusedAccount()
    {
        focusedAccount
          .flatMapLatest { acct -> acct?.syncedDate?.map { acct } ?: flowOf(null) }
          .collect { acct ->
              if (acct == null || isShutDown) return@collect
              when
              {
                  // The user chose the careful (slow) sync at recovery: stay out of the way until they manually fast
                  // sync.  Once that slow sync has caught up, drop the suppression so the account rejoins automatic
                  // fast-sync (and the manual Fast Sync button disappears).
                  acct.autoFastForwardSuppressed ->
                  {
                      if (acct.fastforward == null && !acct.fastForwardAvailable()) acct.autoFastForwardSuppressed = false
                  }
                  acct.fastForwardAvailable() ->
                  {
                      if (!acct.autoFastForwardAttempted)
                      {
                          acct.autoFastForwardAttempted = true
                          LogIt.info(sourceLoc() + ": auto fast-forwarding ${acct.name}")
                          fastForwardAccount(acct)
                      }
                  }
                  // Not behind and nothing running -> caught up.  Re-arm so a future gap can auto-trigger again.
                  acct.fastforward == null -> acct.autoFastForwardAttempted = false
                  // else: a fast-forward is in progress -> leave the latch set.
              }
          }
    }

    /** Iterate through all the accounts, looping */
    fun nextAccount(accountIdx: Int):Pair<Int, Account?>
    {
        var actIdx = accountIdx
        val actList = visibleAccountNames()
        val ret = accountLock.lock {
            actIdx++
            if (actIdx >= actList.size) actIdx=0
            accounts[actList[actIdx]]
        }
        return Pair(actIdx, ret)
    }

    /** Return a list of all the visible accounts in the order they should be shown */
    fun visibleAccountNames(): Array<String>
    {
        val ret = mutableListOf<String>()
        accountLock.lock {
            for (ac in accounts)
            {
                if (ac.value.visible) ret.add(ac.key)
            }
        }
        return ret.toTypedArray()
    }

    /** Returns a list of visible accounts on the blockchain specified by native currency name */
    fun accountsFor(currencyType: String) = accountsFor(currencyCodeToChain[currencyType]!!)

    /** Returns a list of visible accounts on the provided blockchain */
    fun accountsFor(chain: ChainSelector): MutableList<Account>
    {
        val ret = mutableListOf<Account>()

        // put the selected account first
        focusedAccount.value?.let {
            if (chain == it.chain.chainSelector && it.visible) ret.add(it)
        }
        // put the primary account first
        nullablePrimaryAccount?.let {
            if (chain == it.chain.chainSelector && it.visible) ret.add(it)
        }

        accountLock.lock {
            // Look for any other match
            for (account in orderedAccounts(true))
            {
                if ((chain == account.wallet.chainSelector) && (nullablePrimaryAccount != account) && (focusedAccount.value != account))
                {
                    ret.add(account)
                }
            }
        }
        return ret
    }

    // When the accounts should lock if the UI is still hidden, or null if the UI is showing.  See onUiHidden
    @Volatile private var lockIfHiddenUntil: Long? = null

    /** Platform lifecycle hook (iOS, desktop): the UI was hidden (app backgrounded, window minimised, or the screen locked).
     * If the UI is not shown again within [lockAfterMillis], the accounts are locked when it is (see [onUiShown]).
     * Android does the same in CommonActivity.onResume and ScreenStateReceiver. */
    fun onUiHidden(lockAfterMillis: Long)
    {
        val deadline = millinow() + lockAfterMillis
        val prior = lockIfHiddenUntil
        if ((prior == null) || (deadline < prior)) lockIfHiddenUntil = deadline
    }

    /** Platform lifecycle hook (iOS, desktop): the UI is showing again.  Locks the accounts if it was hidden too long */
    fun onUiShown()
    {
        val deadline = lockIfHiddenUntil
        lockIfHiddenUntil = null
        if ((deadline != null) && (millinow() > deadline)) lockAccounts()
    }

    /** lock all previously unlocked accounts */
    fun lockAccounts()
    {
        val changed = mutableListOf<Account>()
        accountLock.lock {
            for (account in accounts.values)
            {
                if (account.pinEntered)
                {
                    account.pinEntered = false
                    changed.add(account)
                }
            }
        }
        if (changed.size > 0)
        {
            assignAccountsGuiSlots()
            triggerAccountsChanged(*changed.toTypedArray())
        }
    }

    /** Submit this PIN to all accounts, unlocking any that match */
    fun unlockAccounts(pin: String): Int
    {
        var unlocked = 0
        accountLock.lock {
            for (account in accounts.values)
            {
                unlocked += account.submitAccountPin(pin)
            }
        }
        if (unlocked > 0) notifyAccountUnlocked()
        return unlocked
    }

    /** Submit this PIN to all accounts, unlocking any that match */
    fun unlockAccountsThen(pin: String, doit: (Int)->Unit)
    {
        laterJob {
            var unlocked = 0
            val acts = accountLock.lock { accounts.values }

            for (account in acts)
            {
                unlocked += account.submitAccountPin(pin)
            }
            if (unlocked > 0) notifyAccountUnlocked()
            doit(unlocked)
        }
    }

    val interestedInAccountUnlock = mutableListOf<() -> Unit>()
    fun notifyAccountUnlocked()
    {
        for (f in interestedInAccountUnlock) f()
    }

    /** Save the account list to the database */
    fun saveActiveAccountList()
    {
        if (accountsClosed) return // do not save this if I've already closed some accounts

        val s: String = accountLock.lock { accounts.keys.joinToString(",") }
        val db = kvpDb!!
        LogIt.info("Saving active accounts: $s")
        db.set("activeAccountNames", s.toByteArray())
        db.set("wallyDataVersion", WALLY_DATA_VERSION)
    }

    /** Create a new account
     * @param name Account name 8 chars or less
     * @param flags
     * @param pin Account pin.  Should be numeric.  Pass "" for no PIN.
     * @param chainSelector What blockchain this account uses.
     * */
    fun newAccount(name: String, flags: ULong, pin: String, chainSelector: ChainSelector): Account?
    {
        dbgAssertNotGuiThread()
        // Reject names that would corrupt the comma-delimited account lists or the wallet filename.
        if (!isValidAccountName(name))
        {
            LogIt.warning(sourceLoc() + " refusing invalid account name '$name'")
            return null
        }
        // We should not be here, the UI should have prevented this name.
        if (isPendingDeletion(name))
        {
            LogIt.warning(sourceLoc() + " cannot create '$name': deletion still in progress")
            return null
        }
        // I only want to write the PIN once when the account is first created
        val epin = if (pin.length > 0)
        {
            EncodePIN(name, pin)
        } else null

        // When creating a new account, I want to make sure that the blockchain is opened so that I can use data from it
        // to fast forward the account to the current time
        val bc = connectBlockchain(chainSelector)
        val tip = bc.nearTip
        // If the blockchain appears to be behind the current time, give the system a short period to catch up.
        // Worst case if this does nothing, it will cause a longer wallet sync as the wallet's start point will be set to
        // whatever the stored blockchain height is rather than the real height.
        if (tip == null || tip.time < (epochMilliSeconds() / 1000L) - PREHISTORY_SAFEFTY_FACTOR) millisleep(250U)


        val ac = try
        {
            val prehistoryDate = (epochMilliSeconds() / 1000L) - PREHISTORY_SAFEFTY_FACTOR // Set prehistory to 2 hours ago to account for block timestamp variations
            AccountImpl(name, flags, chainSelector, startDate = prehistoryDate, startHeight = bc.curHeight)
        }
        catch (e: IllegalStateException)
        {
            LogIt.warning("Error creating account: ${e.message}")
            return null
        }

        ac.encodedPin = epin
        ac.pinEntered = true  // for convenience, new accounts begin as if the pin has been entered
        ac.start()
        ac.onChange()
        // I save a blank if no pin just in case there's old data in the database
        ac.saveAccountPin(epin)
        ac.wallet.save(true)

        accountLock.lock { accounts[name] = ac }
        // Write the list of existing accounts, so we know what to load
        saveActiveAccountList()
        // wallet is saved in wallet constructor so no need to: ac.wallet.SaveBip44Wallet()
        return ac

    }


    // Two-phase deletion: Phase A (sync) persists the name in "pendingDeletions", drops it from
    // the accounts map, and rewrites "activeAccountNames". Phase B (laterJob) runs the slow wallet
    // teardown + file delete and is idempotent so startup can resume it after a crash.

    // Dedicated lock for pendingDeletions read-modify-write
    private val pendingDeletionsLock = org.nexa.threads.Mutex()

    fun isPendingDeletion(name: String): Boolean = pendingDeletionsLock.lock {
        readPending().contains(name)
    }

    private fun pendingDeletions(): Set<String> = pendingDeletionsLock.lock { readPending() }

    private fun addPendingDeletion(name: String) = pendingDeletionsLock.lock {
        val s = readPending().toMutableSet().also { it.add(name) }
        writePending(s)
    }

    private fun removePendingDeletion(name: String): Boolean = pendingDeletionsLock.lock {
        val s = readPending().toMutableSet()
        val changed = s.remove(name)
        if (changed) writePending(s)
        changed
    }

    // Caller must hold pendingDeletionsLock.
    private fun readPending(): Set<String>
    {
        val db = kvpDb ?: return emptySet()
        val raw = db.getOrNull("pendingDeletions") ?: return emptySet()
        val s = raw.decodeUtf8()
        if (s.isEmpty()) return emptySet()
        return s.split(",").filter { it.isNotEmpty() }.toSet()
    }

    // Caller must hold pendingDeletionsLock.
    private fun writePending(s: Set<String>)
    {
        val db = kvpDb ?: return
        db.set("pendingDeletions", s.joinToString(",").toByteArray())
    }

    /** Remove an account. Returns once it's gone from the UI; slow teardown finishes asynchronously
     *  (and resumes on next startup if the app is closed before it completes). */
    fun deleteAccount(act: Account)
    {
        val name = act.name
        // Persist intent before touching in-memory state so a crash here is recoverable.
        addPendingDeletion(name)
        accountLock.lock {
            accounts.remove(name)
            if (nullablePrimaryAccount == act) nullablePrimaryAccount = null
        }
        updateHasAssets()
        saveActiveAccountList()
        TdppPartialLedger.removeForWallet(act.wallet.name)
        // laterOneJob name-dedupes against a rapid double-tap.
        laterOneJob("deleteAccount-$name") { finalizeAccountDeletion(name, act) }
    }

    /** Phase B. [act] is non-null when called from deleteAccount, null on startup resume (no live
     *  wallet that session). Idempotent: act.delete() and deleteWalletFile both tolerate
     *  already-gone state, and the pending entry is cleared in `finally`. */
    private fun finalizeAccountDeletion(name: String, act: Account? = null)
    {
        // Skip the file-level backstop when act.delete() already succeeded -- wallet.delete()
        // does the file delete itself, and calling deleteWalletFile on an already-gone file logs
        // a misleading "Wallet database file not deleted" error.
        var needBackstop = act == null
        try
        {
            if (act != null)
            {
                try { act.delete() }
                catch (e: Exception)
                {
                    LogIt.warning("AccountImpl.delete() failed for $name: $e")
                    needBackstop = true
                }
            }
            if (needBackstop)
            {
                try { deleteWalletFile(wallyAccountDbFileName(name)) }
                catch (e: Exception) { LogIt.warning("deleteWalletFile failed for $name: $e") }
            }
        }
        finally
        {
            removePendingDeletion(name)
        }
    }

    /** Create an account given a recovery key and the account's earliest activity.
     * This call is time consuming and must be run async from the main or UI thread */
    fun recoverAccount(
      name: String,
      flags_p: ULong,
      pin: String,
      secretWords: String,
      chainSelector: ChainSelector,
      txhist: List<TransactionHistory>,
      dests: Set<PayDestination>,
      histEnd: iBlockHeader,
      histAddressCount: Int
    ): Account
    {
        // If the account is being restored from a recovery key, then the user must have it saved somewhere already
        val flags = flags_p or ACCOUNT_FLAG_HAS_VIEWED_RECOVERY_KEY
        dbgAssertNotGuiThread()
        // Don't race a still-running Phase B file teardown on the same name.
        if (isPendingDeletion(name))
            throw IllegalStateException("Account '$name' is still being deleted")
        if (!isValidAccountName(name))
            throw IllegalArgumentException("Invalid account name '$name'")
        // I only want to write the PIN once when the account is first created

        val p = pin.trim()
        val epin = try
        {
            if (p.length > 0) EncodePIN(name, p) else null
        }
        // catch (e: InvalidKeySpecException)
        catch (e: Exception)  // If the pin is bad (generally whitespace or null) ignore it
        {
            null
        }

        var earliestDate: Long = Long.MAX_VALUE
        var earliestHeight: Long = Long.MAX_VALUE
        for (txh in txhist)
        {
            if (txh.confirmedHeight < earliestHeight) earliestHeight = txh.confirmedHeight
            if (txh.date < earliestDate) earliestDate = txh.date
        }

        val ac = AccountImpl(name, flags, chainSelector, secretWords, earliestDate, earliestHeight, autoInit = false)
        accountLock.lock {  // We can show it early, although it might have the wrong data momentarily
                accounts[name] = ac
            }
        ac.encodedPin = epin
        ac.pinEntered = true // for convenience, new accounts begin as if the pin has been entered
        // normally this can be done asynchronously to account creation, but we need to do it before fastforwarding
        // because if it accidentally runs after the fast forward, it will set the sync point back to these start points
        ac.asyncInit(earliestHeight, earliestDate)
        ac.installChangeHandlers()  // Do this before starting the account so that the GUI sees the fastforward happening
        assignAccountsGuiSlots()
        triggerAccountsChanged(ac)

        // We need to pregenerate all the destinations used in the provided transactions, or we won't recognise these transactions as our own
        ac.wallet.prepareDestinations(histAddressCount, histAddressCount)
        (ac.wallet as CommonWallet).injectReceivingAddresses(dests.toList())
        ac.wallet.save(force=true)  // force the save
        // Write the list of existing accounts, so we know what to load
        saveActiveAccountList()
        ac.start()
        ac.wallet.fastForward(histEnd.height, histEnd.time, histEnd.hash, txhist)
        ac.constructAssetMap()
        ac.onChange()
        ac.saveAccountPin(epin)
        ac.wallet.save(force=true)  // force the save
        ac.wallet.saveBip44Wallet() // because we jammed in a bunch of tx
        return ac
    }

    /** Create an account given a recovery key and the account's earliest activity */
    fun recoverAccount(
      name: String,
      flags_p: ULong,
      pin: String,
      secretWords: String,
      chainSelector: ChainSelector,
      earliestActivity: Long?,
      earliestHeight: Long?,
      nonstandardActivity: MutableList<Pair<Bip44Wallet.HdDerivationPath, HDActivityBracket>>?,
      suppressAutoFastForward: Boolean = false
    ): Account
    {
        // If the account is being restored from a recovery key, then the user must have it saved somewhere already
        val flags = flags_p or ACCOUNT_FLAG_HAS_VIEWED_RECOVERY_KEY
        dbgAssertNotGuiThread()
        // Don't race a still-running Phase B file teardown on the same name.
        if (isPendingDeletion(name))
            throw IllegalStateException("Account '$name' is still being deleted")
        if (!isValidAccountName(name))
            throw IllegalArgumentException("Invalid account name '$name'")
        // I only want to write the PIN once when the account is first created

        val epin = if (pin.trim().length>0) try
        {
            EncodePIN(name, pin.trim())
        }
        // catch (e: InvalidKeySpecException)
        catch (e: Exception)  // If the pin is bad (generally whitespace or null) ignore it
        {
            null
        }
        else null

        var veryEarly = earliestActivity
        if (nonstandardActivity != null)
        {
            for (n in nonstandardActivity)
            {
                veryEarly = min(n.second.startTime, veryEarly ?: n.second.startTime)
            }
        }
        if (veryEarly != null) veryEarly = veryEarly - (30 * 60)  // Must be earlier than the first activity, so subtract 30 min

        // If I'm doing a recovery, the prehistory needs to be 1 block before the activity
        val eh = if (earliestHeight != null && earliestHeight > 0) earliestHeight - 1 else earliestHeight
        val ac = AccountImpl(name, flags, chainSelector, secretWords, veryEarly, eh, retrieveOnlyActivity = nonstandardActivity)
        ac.encodedPin = epin
        ac.pinEntered = true // for convenience, new accounts begin as if the pin has been entered
        // Set before start() so the auto-fast-forward collector can never fire in the gap before the flag is set.
        ac.autoFastForwardSuppressed = suppressAutoFastForward
        ac.start()
        ac.onChange()
        ac.saveAccountPin(epin)

        accountLock.lock { accounts[name] = ac }
        // Write the list of existing accounts, so we know what to load
        saveActiveAccountList()
        // wallet is saved in wallet constructor so no need to: ac.wallet.SaveBip44Wallet()
        return ac
    }

    /** Opens the key-value pair database (stored in the kvpDb global) if its not already opened
     * Returns true if it needed to be opened, otherwise false
     */
    private fun openKvpDbIfNeeded(): Boolean
    {
        return accountLock.lock {
            if (kvpDb == null)
            {
                val name = dbPrefix + "wpw"
                LogIt.info(sourceLoc(10) +" Opening KVP db ${name}")
                kvpDb = openKvpDB(name)
                true
            }
            else false // do not open multiple times
        }
    }

    fun shutdown()
    {
        if (!shutDownStarted.compareAndSet(false, true)) return
        isShutDown = true
        accessHandler.done = true
        triggerAssetCheck()
        assetPassLock.lock { }
        if (notInUIscope === coMiscScope) notInUIscope = null
        coMiscScope.cancel()
        threadJobPool.stop()
        assetManager.loadPool.stop()
        // Closing the dispatcher under a coroutine that is still resuming crashes it on iOS
        val job = coMiscScope.coroutineContext[Job]
        val deadline = millinow() + 5000
        while (job != null && !job.isCompleted && millinow() < deadline) millisleep(10U)
        if (job?.isCompleted != false) coMiscDispatcher.close()
        else LogIt.warning(sourceLoc() + ": app coroutines still running after shutdown, leaving their dispatcher open")
        closeAllAccounts()
        nullablePrimaryAccount = null
        focusedAccount.value = null
    }

    fun closeAllAccounts()
    {
        accountsClosed = true  // prevent any saving of the accounts list
        val acts = accountLock.lock {
            val snapshot = accounts.values.toList()
            accounts.clear()
            snapshot
        }
        for (a in acts)
        {
            // A test mock account has no real wallet behind it
            try { a.wallet.close() }
            catch (e: Exception) { LogIt.warning(sourceLoc() + ": could not close ${a.name}: $e") }
        }
    }

    fun openAllAccounts()
    {
        if (REG_TEST_ONLY)  // If I want a regtest only wallet for manual debugging, just create it directly
        {
            /*  Removed as our test infra has expanded
            accountLock.lock {
                accounts.getOrPut("RKEX") {
                    try
                    {
                        val c = Account("RKEX")
                        c
                    }
                    catch (e: DataMissingException)
                    {
                        val c = Account("RKEX", ACCOUNT_FLAG_NONE, ChainSelector.NEXAREGTEST)
                        c
                    }
                }
            }
             */
        }
        else  // OK, recreate the wallets saved on this phone
        {
            val db = kvpDb!!
            // LogIt.info(sourceLoc() + " Loading account names")
            val accountNames = try
            {
                // throw Exception("TESTING")  // TODO DBG force old account conversion for testing
                db.get("activeAccountNames")
            }
            catch (e: Exception)
            {
                LogIt.info(sourceLoc() + " No account names found")
                byteArrayOf()
            }

            // Ok maybe not first run but no wallets
            if (accountNames.size == 0)
            {
                if (!convertOldAccounts()) firstRun = true
            }

            val accountNameStr = accountNames.decodeUtf8()
            // pendingDeletions wins over activeAccountNames (handles a crash mid-Phase-A).
            val pendingDeletes = pendingDeletions()
            LogIt.info(sourceLoc() + " Loading active accounts: $accountNameStr (pending deletes: $pendingDeletes)")
            val accountNameList = accountNameStr.split(",").filter { it !in pendingDeletes }
            for (name in accountNameList)
            {
                if (name.length > 0)  // Note in kotlin "".split(",") results in a list of one element containing ""
                {
                    // isolate disk access into a coroutine so this function can complete quickly
                    LogIt.info(sourceLoc() + " " + name + ": Loading account")
                    try
                    {
                        val hasName = accountLock.lock { accounts.containsKey(name) }
                        if (!hasName)  // only create account if its not previously created
                        {
                            val ac = AccountImpl(name, prefDB = preferenceDB)
                            accountLock.lock { accounts[ac.name] = ac }
                        }
                        LogIt.info(sourceLoc() + " " + name + ": Loaded account")
                    }
                    catch (e: DataMissingException)
                    {
                        LogIt.warning(sourceLoc() + " " + name + ": Active account $name was not found in the database.  Error $e")
                        // Nothing to really do but ignore the missing account
                    }
                    catch (e: FileNotFoundException)
                    {
                        LogIt.warning(sourceLoc() + " " + name + ": Backing file for active account $name was not found.  Error $e")
                    }
                    catch (e: Exception)
                    {
                        LogIt.error(sourceLoc() + " " + name + ": Unknown exception attempting to open file.  Error $e")
                        displayError(S.accountCouldNotBeOpened, name)
                    }
                }
            }
            accountsClosed = false

            // Resume any deletions interrupted by the previous session's exit.
            for (name in pendingDeletes)
            {
                LogIt.info(sourceLoc() + " resuming deletion of $name from previous session")
                laterJob("resumeDelete-$name") { finalizeAccountDeletion(name, act = null) }
            }
        }
    }

    private fun openAccountsTriggerGui()
    {
        if (!forTestingDoNotAutoCreateWallets)  // If I'm running the unit tests, don't auto-create any wallets since the tests will do so
        {
            // Initialize the currencies supported by this wallet
            tlater {
                if (forTestingDoNotAutoCreateWallets) return@tlater
                openAllAccounts()
                accessHandler.restoreLongPolling()
                assignAccountsGuiSlots()

                var recoveryWarning: Account? = null
                accountLock.lock {
                    for (c in accounts.values)
                    {
                        if (((c.flags and ACCOUNT_FLAG_HAS_VIEWED_RECOVERY_KEY) == 0UL) && (c.wallet.balance > MAX_NO_RECOVERY_WARN_BALANCE))
                        {
                            recoveryWarning = c
                            break
                        }
                    }
                }

                if (firstRun == true)
                {
                    newAccount("nexa", ACCOUNT_FLAG_NONE,"", ChainSelector.NEXA)
                }
                // Cannot pick the primary account until accounts are loaded
                val primaryActName = preferenceDB.getString(PRIMARY_ACT_PREF, null)
                nullablePrimaryAccount = accountLock.lock { if (primaryActName != null) accounts[primaryActName] else null }
                try
                {
                    if (nullablePrimaryAccount == null) primaryAccount = defaultPrimaryAccount()
                    // If there is only one visible account, select it by default
                    if (visibleAccountNames().size == 1)
                    {
                        if (nullablePrimaryAccount?.visible == true) focusedAccount.value = nullablePrimaryAccount
                        else focusedAccount.value = defaultPrimaryAccount()
                        assert(focusedAccount.value?.visible ?: true)
                    }
                }
                catch(e:PrimaryWalletInvalidException)
                {
                    // nothing to do in the case where there is no account to pick
                }

                triggerAssignAccountsGuiSlots()

                // Stagger account startup so we don't spawn every wallet's threads at once (#652).
                val alist = accountLock.lock { accounts.values.toList() }
                val firstUp = focusedAccount.value ?: nullablePrimaryAccount
                val startupOrder = if (firstUp != null) listOf(firstUp) + alist.filter { it !== firstUp } else alist
                laterJob("account-warmup") {
                    var staggered = false
                    for (c in startupOrder)
                    {
                        if (staggered) millisleep(ACCOUNT_STARTUP_STAGGER_MS)
                        staggered = true
                        c.setBlockchainAccessModeFromPrefs()
                        c.start()
                        c.onChange()  // update all wallet UI fields since just starting up
                    }
                }
                // Going to block here until the GUI asks for this field
                if (recoveryWarning != null)
                {
                    isShowingRecoveryWarning.value = true
                    wallyApp?.focusedAccount?.value = recoveryWarning
                }
                UpdateNexaXchgRates(localCurrency)

                val readyCopy = accountLock.lock {
                    val tmp = whenReady
                    whenReady = null
                    tmp
                }
                if (readyCopy != null)
                {
                    while (readyCopy.isNotEmpty())
                    {
                        val task = readyCopy.removeAt(0)
                        task()
                    }
                }
            }
        }
    }

    /** If you need to do a POST operation within the App context (because you are ending the activity) call these functions */
    fun postThen(urlStr: String, contents: (HttpRequestBuilder) -> Unit, next: (()->Unit)?)
    {
        later {
            val client = PlatformHttpClient {
                install(ContentNegotiation) {
                    json()
                }
                install(HttpTimeout) { requestTimeoutMillis = HTTP_REQ_TIMEOUT_MS.toLong() }
            }

            var tries = 0
            var url = urlStr
            while (tries < 10)
            {
                tries += 1
                LogIt.info(sourceLoc() + ": POST response to server: $url, try #$tries")
                try
                {
                    val resp: HttpResponse = client.post(url, contents)
                    val status = resp.status.value
                    if ((status >= 300) and (status < 400))  // Handle URL forwarding (often switching from http to https)
                    {
                        val newLoc = resp.headers.get(HttpHeaders.Location)
                        if (newLoc != null) url = newLoc
                        else throw CannotLoadException(urlStr.toString())
                        continue
                    }
                    else if ((status == 429) || (status == 503))  // Too Many Requests -- just delay some and retry
                    {
                        delay(5000)
                        continue
                    }
                    val respText = resp.bodyAsText()
                    displayNotice(respText)
                    next?.invoke()
                    break
                }
                catch (e: IOException)
                {
                    displayError(S.connectionException)
                    delay(500)
                }
                catch (e: Exception)
                {
                    displayError(S.connectionException)
                    delay(500)
                }
            }
            client.close()
        }
    }

    fun post(url: String, contents: (HttpRequestBuilder) -> Unit) = postThen(url, contents, null)

}

