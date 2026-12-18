package info.bitcoinunlimited.www.wally

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.DefaultAlpha
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Document
import com.fleeksoft.ksoup.nodes.Node
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import kotlinx.coroutines.*
import org.nexa.libnexakotlin.*
import com.ionspin.kotlin.bignum.decimal.DecimalMode
import com.ionspin.kotlin.bignum.decimal.RoundingMode
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.util.cio.*
import kotlinx.coroutines.flow.Flow
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.format.char
import kotlinx.datetime.toLocalDateTime
import okio.BufferedSource
import org.nexa.threads.millinow
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private val LogIt = GetLog("BU.wally.utils")
enum class ScaleMode
{
    DISTORT,
    INSIDE,
    COVER
}
expect fun makeImageBitmap(imageBytes: ByteArray, width: Int, height: Int, scaleMode: ScaleMode): ImageBitmap?

/** Gets the ktor http client for this platform */
expect fun GetHttpClient(timeoutInMs: Number):HttpClient

expect fun PlatformHttpClient(block: HttpClientConfig<*>.() -> Unit = {}): HttpClient

/** Get a image from the file system (probably a QR code) and get a wally command string from it */
expect fun ImageQrCode(imageParsed: (String?)->Unit): Boolean

/** Provides a stack trace, without the provided lines */
expect fun stackTraceWithout(skipFirst: MutableSet<String>, ignoreFiles: MutableSet<String>?=null): String

val MAX_QR_LENGTH_BYTE_MODE = 2953

/** Generates a notification, returns a handle to remove the notification.
 * DO NOT call this to tell the user some information like $ has been received.
 * This API is only to be used when a user decision is needed, probably triggered by active use of a connected service.
 * onlyIfBackground is a suggestion as to what the platform specific implementation ought to do, but if true and there is no other
 * audible means of drawing the user's attention, a notification could be generated anyway.
 * @param title, if null, the app long name will be used -- "Wally Nexa Wallet"
 * @param content, notifications can have details
 * @param replace, if true this replaces the previous replaceable notification (there is one at a time for the request awaiting the
 * user's decision).  Pass false for a notification that must not hide, or be hidden by, that one (e.g. telling the user a request was rejected).
 * @param informational, true for a notification that only tells the user something (e.g. a request was accepted automatically): it
 * pops up, but has no buttons or color, is grouped with the others like it, and goes away by itself.  False for one that needs the user (a request awaiting their decision).
 * @param approve, for a notification that needs the user: what approving the request does without opening Wally (its "Approve" button):
 * true if it was approved.
 * Null: it has none (tapping it opens Wally, to review the request).
 * */
expect fun notify(title: String? = null, content: String = "", onlyIfBackground: Boolean=true, replace: Boolean = true,
  informational: Boolean = false, approve: (() -> Boolean)? = null): Int
/** Informational notifications (see [notify]) are [quiet] (they do not pop up), or pop up: the user's "quiet info notifications" setting */
expect fun setInfoNotificationsQuiet(quiet: Boolean)

/* Remove the notification returned by notify */
expect fun denotify(id: Int): Boolean

/**
 * The wallet's connections to sites (long polls) are now to [hosts] (none: it has no connections).  On Android this keeps a foreground
 * service running while there are any, so that the system does not stop them while another app (e.g. the site's browser) is in front.
 */
expect fun walletConnectionsChanged(hosts: List<String>)

/** Close Wally completely (a developer's tool, e.g. to test starting it afresh): end its connections to sites and end its process.
 * Not on iOS, where an app may not close itself. */
expect fun stopApp()

// For platforms that ktor can't do https on (ios)
// expect fun loadhttps(url: String):ByteArray

// Note this code might not work (to properly use the i18n number characters) because DecimalFormat might force the use of US ones
private var numberGroupingSeparator: String? = null
val NumberGroupingSeparator:String
    get()
    {
        // This code assumes that the language's number grouping separator will be between the hundreds and thousands
        return numberGroupingSeparator ?: run {

            val mode = DecimalMode(4L, RoundingMode.ROUND_HALF_AWAY_FROM_ZERO, 0L)  //!< tell the system details about how we want bigdecimal math handled
            val test = DecimalFormat("#,###").format(BigDecimal.fromInt(1111, mode))
            val r:String = test.replace("1","")
            numberGroupingSeparator = r
            r
        }

    }

// Note this code might not work (to properly use the i18n number characters) because NexaFormat might force the use of US ones
private var numberDecimalCharacter: String? = null
val NumberDecimalCharacter:String
    get()
    {
        // This code assumes that the language's number grouping separator will be between the hundreds and thousands
        return  numberDecimalCharacter?: run {
            val test = DecimalFormat("#.#").format(BigDecimal.fromFloat(1.1f))
            val r:String = test.replace("1","")
            numberDecimalCharacter = r
            r
        }
    }

// currentSystemDefault() re-parses a tzfile on every call on Kotlin/Native; resolve it once.
val systemTimeZone: TimeZone by lazy { TimeZone.currentSystemDefault() }

val DATE_TIME_FORMAT = kotlinx.datetime.LocalDateTime.Format {
    year()
    char('-')
    monthNumber()
    char('-')
    dayOfMonth()

    char(' ')

    hour()
    char(':')
    minute()
    char(':')
    second()
}

/*
    The current execution target
 */
enum class KotlinTarget
{
    iOS,
    Android,
    JVM
}

data class PlatformCharacteristics(
  val target: KotlinTarget,
  /** Does this platform support QR code scanning */
  val hasQrScanner: Boolean,
  val hasGallery: Boolean,
  /** Is this primarily a mouse device (or is it touch).  WRT laptops with touch: This affects the UX styles so the platform should guess based on
   * what people mostly use on that platform, and then the UX can allow a persistent override. */
  val usesMouse: Boolean,
  /** True if the frame (or other non-compose) portion this application is capable of displaying alerts */
  val hasAlert: Boolean,
  /** True if the frame (or other non-compose) portion this application or device has a back button */
  val hasBack: Boolean,
  /** True if the frame (or other non-compose) portion this application or device has a title bar */
  val hasNativeTitleBar: Boolean,
  /** True if this platform is typically space constrained (phones), verses tablets or desktops.  This will drive large UI changes like
   * collapsing subsections of the UX */
  val spaceConstrained: Boolean,
  /** True if this platform is landscape (wider than it is tall).  This will drive large UI layout changes.
   * If you don't want to the app to dynamically change when rotating your device, just return the same value regardless of orientation
   * (and as part of your native set-up, turn off rotating) */
  val landscape: Boolean,
  /** Return true if the platform supports the concept of "sharing" (setting to true adds a share button in various places in the UX) */
  val hasShare: Boolean,
  /** Return true if the platform supports the concept of background syncronization **/
  val supportsBackgroundSync: Boolean,
  /** How much does the bottom system bar overlap the application */
  var bottomSystemBarOverlap: Dp,
  /** True if the shopping screen is enabled for this platform, disabled for iOS because of app store rejections **/
  val hasLinkToNiftyArt: Boolean,
  /** Done button for input fields **/
  val hasDoneButton: Boolean,
  /** Efficient repaint  -- does a small change efficiently repaint the screen or does it need to rerender the whole thing?
   * If false (e.g. IOS), small animations like spinners will be rendered at lower frame rates.  */
  val efficientRepaint: Boolean,
)

/** Return details about this platform */
expect fun platform(): PlatformCharacteristics

/** Actually share this text using the platform's share functionality */
expect fun platformShare(textToShare: String)

expect fun platformRam():Long?


class ApplicationState(val runState:RunState)
{
    enum class RunState
    {
        ACTIVE, INACTIVE, BACKGROUND
    }

}
expect fun applicationState(): ApplicationState


/** Initiate a platform-level notification message.  Note that these messages visually disrupt the user's potentially unrelated task
 * and may play a sound, so this must be used sparingly.
 */
expect fun platformNotification(message:String, title: String? = null, onclickUrl:String? = null, severity: AlertLevel = AlertLevel.NOTICE)

class ImageContainer
{
    var defp: (@Composable ()->Painter)? = null
    var iv:ImageVector? = null
    var ib:ImageBitmap? = null
    var painter:Painter? = null

    constructor(dp:(@Composable ()->Painter)) { defp = dp }
    constructor(imv:ImageVector) { iv = imv}
    constructor(imb:ImageBitmap) { ib = imb}
    constructor(pt: Painter) { painter = pt}

    @Composable
    fun image(contentDescription: String?=null,
        modifier: Modifier = Modifier,
        alignment: Alignment = Alignment.Center,
        contentScale: ContentScale = ContentScale.Fit,
        alpha: Float = DefaultAlpha,
        colorFilter: ColorFilter? = null)
    {
        defp?.let { Image(it(), contentDescription, modifier, alignment, contentScale, alpha, colorFilter ); return }
        iv?.let { Image(it, contentDescription, modifier, alignment, contentScale, alpha, colorFilter ); return }
        ib?.let { Image(it, contentDescription, modifier, alignment, contentScale, alpha, colorFilter ); return }
        painter?.let { Image(it, contentDescription, modifier, alignment, contentScale, alpha, colorFilter); return }
    }


    @Composable
    fun icon(contentDescription: String?=null, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current)
    {
        defp?.let { Icon(it(), contentDescription, modifier, tint ); return }
        iv?.let { Icon(it, contentDescription, modifier, tint); return }
        ib?.let { Icon(it, contentDescription, modifier, tint); return }
        painter?.let { Icon(it, contentDescription, modifier, tint); return }
    }
}

fun String.onlyDigits(): Boolean
{
    for (ch in this)
    {
        if (!ch.isDigit())
        {
            return false
        }
    }
    return true
}
fun String.onlyDecimal(): Boolean
{
    for (ch in this)
    {
        if (!(ch.isDigit() || ch == ',' || ch == '.'))
        {
            return false
        }
    }
    return true
}

@Composable fun impreciseDisplayHtml(element: Node, textAlign: TextAlign = TextAlign.Unspecified)
{
    for (node in element.childNodes())
    {
        when (node)
        {
            is com.fleeksoft.ksoup.nodes.TextNode -> {
                val t = node.getWholeText()
                Text(t, Modifier.fillMaxWidth(), textAlign = textAlign, maxLines = 10000, softWrap = true, overflow = TextOverflow.Clip)
            }
            is com.fleeksoft.ksoup.nodes.Element -> impreciseDisplayHtml(node, textAlign)
            else -> impreciseDisplayHtml(node, textAlign)
        }
        Spacer(Modifier.height(1.dp))
    }
}


@Composable fun impreciseDisplayHtml(html: String, textAlign: TextAlign = TextAlign.Unspecified)
{
    // XML parser preserves whitespace.  We need this because this might not even be html
    val body = remember(html)
    {
        try
        {
            //val document: Document = Ksoup.parse(html, Parser.xmlParser())
            val document: Document = Ksoup.parse(html)
            document
        }
        catch (e: Exception)
        {
            LogIt.warning(e.toString())
            null  // Its probably text
        }
    }
    if (body != null)
    {
        impreciseDisplayHtml(body, textAlign)
    }
    else Text(html, textAlign = textAlign)
}

/** dig through text looking for addresses */
fun scanForFirstAddress(s: String):PayAddress?
{
    val words = s.split(" ",",","!",".","@","#","$","%","^","&","*","(",")","{","}","[","]","\\","|","/",">","<",";","\'","\"","~","+","=","-","_","`","~","?") // None of these characters are allowed in addresses so split the text on them
    for (w in words)
    {
        if (w.length > 32)  // cashaddr type addresses are pretty long
        {
            try
            {
                val pa = PayAddress(w)
                return pa
            }
            catch (e: Exception)
            {
                // not an address
            }
        }
    }
    return null
}

/** Convert a ChainSelector to its currency code at 100M/1000 units */
val chainToDisplayCurrencyCode: Map<ChainSelector, String> = mapOf(
  ChainSelector.NEXATESTNET to "tNEX", ChainSelector.NEXAREGTEST to "rNEX", ChainSelector.NEXA to "NEXA",
  ChainSelector.BCH to "uBCH", ChainSelector.BCHTESTNET to "tuBCH", ChainSelector.BCHREGTEST to "ruBCH"
)

val ChainSelector.currencyDecimals: Int
  get()
{
    return when (this)
    {
        ChainSelector.BCHTESTNET, ChainSelector.BCHREGTEST, ChainSelector.BCH -> uBchDecimals
        ChainSelector.NEXA, ChainSelector.NEXAREGTEST, ChainSelector.NEXATESTNET, ChainSelector.NEXASTORMTEST -> NexaDecimals
    }
}


/**
 * compute this^e.  This is not currently a high performing implementation
 */
fun Long.exp(e: Long): Long
{
    val mul = this
    var ret = 1L
    for (i in rangeTo(e))
    {
        ret = ret*mul
    }
    return ret
}

fun isCashAddrScheme(s: String): Boolean
{
    val chain = uriToChain[s.lowercase()]
    return chain != null
}

// This extension function is used to convert List to a single value, considering only the first element.
fun List<String>.first(): String = this[0]

// you can install your own coroutine threads here and this common code will use that instead of GlobalScope
var notInUIscope: CoroutineScope? = null

/** Report an exception that escaped a coroutine's work.
 * A CancellationException while this coroutine's own job is cancelled is the normal end of the coroutine (its scope was
 * cancelled, for example by CommonApp.shutdown), so it is rethrown quietly to complete the cancellation.
 * A CancellationException while this coroutine is still active did not come from cancelling it (a leaked timeout, or awaiting
 * something else that was cancelled), so it is reported like any other unexpected exception. */
suspend fun handleCoroutineException(e: Exception)
{
    if (e is CancellationException && !currentCoroutineContext().isActive) throw e
    handleThreadException(e)
}

/** Do whatever you pass but not within the user interface context, asynchronously */
fun later(scope: CoroutineScope? = null, fn: suspend () -> Unit): Unit
{
    val s = scope ?: notInUIscope ?: GlobalScope
    try
    {
        s.launch(exceptionHandler) {
            try
            {
                fn()
            } catch (e: Exception) // Uncaught exceptions will end the app
            {
                if (e !is CancellationException || currentCoroutineContext().isActive)
                    LogIt.info(sourceLoc(2) + ": General exception handler (should be caught earlier!)")
                handleCoroutineException(e)
            }
        }
    }
    catch (e: IllegalStateException)
    {
        // A scope that was cancelled and had its dispatcher closed (CommonApp.shutdown) throws on dispatch: the work is moot
        if (s.coroutineContext[Job]?.isCancelled != true) throw e
        LogIt.info(sourceLoc(2) + ": dropped coroutine launched into a shut down scope")
    }
}


fun dbgAssertGuiThread()
{
    if (!isUiThread())
    {
        val tname = "" // TODO this thread's name
        LogIt.warning("ASSERT GUI operations in thread " + tname)
        val e = AssertException("Executing GUI operations in thread " + tname)
        LogIt.warning(e.stackTraceToString())
        throw e
    }
}

fun dbgAssertNotGuiThread()
{
    // The iOS tests "main" thread and the GUI are the same so this exception is triggering during iOS test setup
    // in functions like creating accounts.
    if ((runningTheTests)&&(platform().target == KotlinTarget.iOS)) return

    if (isUiThread())
    {
        val tname = "" // TODO this thread's name
        LogIt.warning("ASSERT blocking operations in GUI thread " + tname)
        val e = AssertException("Executing blocking operations in GUI thread " + tname)
        LogIt.warning(e.stackTraceToString())
        throw e
    }
}


/** load this Uri (blocking).
 * @return The Uri body contents as a string, and the status code.  If status code 301 or 302 is returned (forwarding) then return the forwarding Uri in the first parameter.
 */
fun com.eygraber.uri.Uri.loadTextAndStatus(timeoutInMs: Number): Pair<String,Int>
{
    val client = PlatformHttpClient {
        install(HttpTimeout) {
            requestTimeoutMillis = timeoutInMs.toLong()
            // connectTimeoutMillis  // time to connect
            // socketTimeoutMillis   // time between 2 data packets
        }
    }
    var access = this.toString()

    return runBlocking {
        var tries = 0
        while (tries < 10)
        {
            tries++
            val resp = client.get(access)
            val status = resp.status.value
            if ((status >= 300) and (status < 400))  // Handle URL forwarding (often switching from http to https)
            {
                val newLoc = resp.headers.get(HttpHeaders.Location)
                if (newLoc != null) access = newLoc
                else throw CannotLoadException(access)
            }
            else if ((status == 429) || (status == 503))  // Too Many Requests -- just delay some and retry
            {
                delay(5000)
            }
            else return@runBlocking Pair(resp.bodyAsText(), status)
        }
        throw CannotLoadException(access)
    }
}


/** This helper function reads the contents of the URL.  This duplicates the API of other URL classes */
fun io.ktor.http.Url.readPostBytes(jsonBody: String, timeoutInMs: Number = 10000, maxReadSize: Number = 250000000): ByteArray
{
    val client = GetHttpClient(timeoutInMs.toLong())

    var url:io.ktor.http.Url = this
    return runBlocking {
        var tries = 0
        while (tries < 10)
        {
            tries = tries + 1
            val resp: HttpResponse = client.post(url) {
                // Configure request parameters exposed by HttpRequestBuilder
                setBody(jsonBody)
            }
            val status = resp.status.value
            if ((status >= 300) and (status < 400))  // Handle URL forwarding (often switching from http to https)
            {
                val newLoc = resp.headers.get(HttpHeaders.Location)
                if (newLoc != null) url = io.ktor.http.Url(newLoc)
                else throw CannotLoadException(url.toString())
            }
            else if ((status == 429) || (status == 503))  // Too Many Requests -- just delay some and retry
            {
                delay(5000)
            }
            else return@runBlocking resp.bodyAsChannel().toByteArray(maxReadSize.toInt())
        }
        throw CannotLoadException(url.toString())
    }
}

fun io.ktor.http.Url.resolve(relativeUrl: io.ktor.http.Url): io.ktor.http.Url
{
    val urb = URLBuilder(this).takeFrom(relativeUrl)
    return urb.build()
}

fun io.ktor.http.Url.resolve(relativeUrl: String): io.ktor.http.Url
{
    val urb = URLBuilder(this).takeFrom(relativeUrl)
    return urb.build()
}

suspend fun waitFor(maxTime: Int, predicate:()->Boolean)
{
    val start = millinow()
    if (predicate()) return
    while(millinow() < start + maxTime)
    {
        delay(20)
        if (predicate()) return
    }
}

fun String.trimToNull(): String?
{
    val ret = trim()
    return if (ret.isEmpty()) null else ret
}

/*
fun Uri.accessWithError(): Pair<String,Int>
{
    var err:Int = 0
    val client = HttpClient() {
        HttpResponseValidator {
            validateResponse {
                err = it.status.value
            }
        }
    }
    return Pair(runBlocking {
        val resp = client.get(this.toString())
        val rbody = resp.status.value


        resp.bodyAsText()
    }, err)
}

 */

suspend fun com.eygraber.uri.Uri.coaccess(): String
{
    val client = PlatformHttpClient()
    return client.get(this.toString()).bodyAsText()
}

fun com.eygraber.uri.Uri.body(): String
{
    val suri = toString()
    var start = suri.indexOf(':')
    var end = suri.indexOf('?')
    if (end == -1) end = suri.length
    return suri.slice(start + 1 .. end - 1)
}

/** Return the parameters in this Url.  If a parameter name is repeated, return only the first instance.
 */
fun com.eygraber.uri.Uri.queryMap(): Map<String, String>
{
    // painful, but we need to trick the standard code into seeing this as a "hierarchial" URI so that it will parse parameters.
    val suri = toString()
    val index = suri.indexOf('?')
    if (index == -1) return mapOf()
    val fakeHeirarchicalUri = "http://a.b/_" + suri.drop(index)
    // To decode the parameters, we drop our scheme (blockchain identifier) and replace with http, so the standard Url parser will do the job for us.
    val u = com.eygraber.uri.Uri.parse(fakeHeirarchicalUri)

    // The parameters property of Ktor's Url class already provides parsed and decoded query parameters.
    val parameters = mutableMapOf<String, String>()
    val keys = u.getQueryParameterNames()
    keys.forEach { name ->
        val values = u.getQueryParameters(name)
        if (values.size > 0)
            parameters[name] = values[0]
        else
            parameters[name] = ""
    }
    return parameters
}

// Add functions to ktor URL that is like Android Uri
// fun Uri.getQueryParameter(param: String): String? = parameters.get(param)

/** Converts an encoded URL to a raw string */
// in libnexakotlin expect fun String.urlDecode():String

/** Converts a string to a string that can be put into a URL */
// in libnexakotlin expect fun String.urlEncode():String

/** Get the clipboard.  Platforms that have a clipboard history should return that history, with the primary clip in index 0 */
expect fun getTextClipboard(): List<String>

/** Sets the clipboard, potentially asynchronously. */
expect fun setTextClipboard(msg: String)

/** Display an alert in the native manner (if it exists, see @platform()).  If there is no native manner, just return */
expect fun displayAlert(alert: Alert)

/** Returns true if this function is called within the UI thread
 * Many platforms have specific restrictions on what can be run within the UI (often the "main") thread.
 */
expect fun isUiThread(): Boolean

/** Access a file from the resource area */
// expect fun readResourceFile(filename: String): InputStream

/** Prevent screenshots and casting, may not be available on particular platforms.
 * If not available content() MUST still be executed. */
@Composable expect fun SecureWhileVisible(content: @Composable () -> Unit)

// iOS UIKitView requires UIKit interop in SecureWhileVisible which is not available in the test runner.
// Tests set secureViewEnabled = false to skip the UIKit secure container.
var secureViewEnabled = true

@Composable expect fun isImeVisible(): Boolean

@Composable expect fun getImeHeight(): Dp

/** Split into set splits a list of items, separate by comma or space, into a set of individual items
 * This defines the standard way in the UX to specify a list of items, so must be used for EVERY field that
 * asks for an item list.
 */
fun String.splitIntoSet():Set<String>
{
    return split(","," ").map({it.trim()}).filter({(it.isNotEmpty())&&(it.isNotBlank())}).toSet()
}

/** Node fields want a bare host[:port], but users routinely paste a full URL, so tolerate one by
 * dropping any scheme prefix and anything after the host (path, query or fragment).
 */
fun String.asHostPort():String
{
    val afterScheme = trim().substringAfter("://").trimStart('/')
    return afterScheme.substringBefore("/").substringBefore("?").substringBefore("#").trim()
}

/** Split a node list field the standard way, tolerating URLs where a bare host[:port] is wanted */
fun String.splitIntoNodeSet():Set<String>
{
    return splitIntoSet().map { it.asHostPort() }.filter { it.isNotBlank() }.toSet()
}

fun formatLocalDateTime(ldt: LocalDateTime,splitter:String=" "): String
{
    val year = ldt.year.toString()
    val month = ldt.monthNumber.toString().padStart(2, '0')
    val day = ldt.dayOfMonth.toString().padStart(2, '0')
    val hour = ldt.hour.toString().padStart(2, '0')
    val minute = ldt.minute.toString().padStart(2, '0')
    val second = ldt.second.toString().padStart(2, '0')

    // Format: YYYY-MM-DD HH:MM:SS
    return "$year-$month-$day$splitter$hour:$minute:$second"
}

@OptIn(ExperimentalTime::class)
fun formatLocalEpochMilliseconds(epochMs:Long, splitter:String=" "): String
{
    val instant = Instant.fromEpochMilliseconds(epochMs)
    val ldt = instant.toLocalDateTime(systemTimeZone)
    val year = ldt.year.toString()
    val month = ldt.month.toString().padStart(2, '0')
    val day = ldt.day.toString().padStart(2, '0')
    val hour = ldt.hour.toString().padStart(2, '0')
    val minute = ldt.minute.toString().padStart(2, '0')
    val second = ldt.second.toString().padStart(2, '0')
    // Format: YYYY-MM-DD HH:MM:SS
    return "$year-$month-$day$splitter$hour:$minute:$second"
}

expect fun getResourceFile(name: String): BufferedSource

private val resourceBytesLock = org.nexa.threads.Mutex()
private val resourceBytesCache = HashMap<String, ByteArray>()

/** Contents of a bundled resource, read once and cached.  The returned array is shared: read it, never modify it. */
fun getResourceBytes(name: String): ByteArray
{
    // the read is outside the lock: it blocks (runBlocking on iOS) and a caller must never wait on someone else's read
    resourceBytesLock.lock { resourceBytesCache[name] }?.let { return it }
    val bytes = getResourceFile(name).readByteArray()
    return resourceBytesLock.lock { resourceBytesCache.getOrPut(name) { bytes } }
}

expect fun openUrl(url: String)

interface VersionI
{
    val VERSION: String
    val VERSION_NUMBER: String
    val GIT_COMMIT_HASH: String
    val GITLAB_URL: String
    val BUILD_DATE: String
}

enum class ReviewCode(vararg val codes: Int) {
    NO_ERROR(0),
    STORE_NOT_FOUND(-1),
    INVALID_REQUEST(-2),
    INTERNAL_ERROR(-100, 2000),
    APP_NOT_RELEASED(101),
    RATING_SUBMITTED(102),
    COMMENT_SUBMITTED(103),
    SIGN_IN_STATUS_INVALID(104, 5000),
    CONDITIONS_NOT_MET(105),
    COMMENTING_DISABLED(106),
    COMMENTING_NOT_SUPPORTED(107),
    CANCEL(108),
    STORE_OUTDATED(200),
    USER_BANNED(201),
    APP_BANNED(202),
    REQUEST_LIMIT_REACHED(203),
    REVIEW_EXISTS(204),
    INVALID_REVIEW_INFO(205),
    MANDATORY_PARAMETER_NOT_AVAILABLE(1000),
    CONTENT_NOT_AVAILABLE(4002),
    REPEATED_REQUEST_IN_10_MINUTES(100015);

    companion object {
        fun fromCode(code: Int) = entries.firstOrNull { it.codes.contains(code) } ?: INTERNAL_ERROR
    }
}

interface InAppReviewDelegate {
    fun init() {}
    fun requestInAppReview(): Flow<ReviewCode>
    fun requestInMarketReview(): Flow<ReviewCode>
}

expect fun getReviewManager(): InAppReviewDelegate?

expect fun requestInAppReview(): Unit

// Convert the passed quantity to a string in the decimal format suitable for this currency
fun formatAmount(qty: BigDecimal, chain: ChainSelector = ChainSelector.NEXA): String
{
    //LogIt.info("format ${qty.toPlainString()} -> ${nexaFormat.format(qty)}")
    return when (chain)
    {
        ChainSelector.NEXA, ChainSelector.NEXAREGTEST, ChainSelector.NEXATESTNET, ChainSelector.NEXASTORMTEST -> NexaFormat.format(qty)
        ChainSelector.BCH, ChainSelector.BCHREGTEST, ChainSelector.BCHTESTNET -> uBchFormat.format(qty)
    }
}

private val SMALLEST_SHOWN_FIAT = CurrencyDecimal("0.01")
private const val FIAT_SIGNIFICANT_DIGITS = 4
private const val FIAT_MIN_DECIMALS = 2
private const val FIAT_MAX_DECIMALS = 12
private val TEN_BD = CurrencyDecimal(10)

fun formatFiatAmount(qty: BigDecimal, chain: ChainSelector): String
{
    if (chain.isMainNet) return FiatFormat.format(qty)
    val mag = qty.abs()
    if (mag.isZero() || (mag >= SMALLEST_SHOWN_FIAT)) return FiatFormat.format(qty)

    // zeros between the point and the first real digit: 2 for 0.0026, so 4 digits need 6 places
    var lead = 0
    var probe = mag
    while ((probe < CURRENCY_1) && (lead < FIAT_MAX_DECIMALS))
    {
        probe *= TEN_BD
        lead++
    }
    val decimals = (FIAT_SIGNIFICANT_DIGITS - 1 + lead).coerceIn(FIAT_MIN_DECIMALS, FIAT_MAX_DECIMALS)
    var text = DecimalFormat("###,###,###,##0." + "0".repeat(decimals)).format(qty)
    // fixed width pads 0.004 to "0.004000", so take it back off, but never below cents
    while (text.endsWith('0') && (text.substringAfterLast('.').length > FIAT_MIN_DECIMALS)) text = text.dropLast(1)
    return text
}

// [Android only] Enable or disable the meditation camouflage app name and icon instead of the normal Wally icon and app name
expect fun toggleMeditationCamouflage(enable: Boolean)

/** English fallback, and the desktop answer, for [abbreviatedMonthNames]. */
internal val EnglishMonthAbbreviations = listOf(
    "Jan", "Feb", "Mar", "Apr", "May", "Jun",
    "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
)
