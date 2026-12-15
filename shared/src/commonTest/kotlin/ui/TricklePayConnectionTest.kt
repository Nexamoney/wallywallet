package ui

import com.eygraber.uri.Uri
import info.bitcoinunlimited.www.wally.*
import org.nexa.threads.millisleep
import kotlin.random.Random
import kotlin.test.*

/** The "cnx" common field (spec dpp.md): any TDPP request can also open a connection to the requester */
class TricklePayConnectionTest : WallyUiTestBase()
{
    private val handler get() = wallyApp!!.accessHandler
    private val opened = mutableListOf<String>()

    /** Other tests stop the long poll handler when they finish */
    @BeforeTest
    fun startHandler() { handler.done = false }

    @AfterTest
    fun closeConnections()
    {
        for (h in opened) handler.activeTo(h)?.active = false
        opened.clear()
    }

    private fun host() = "cnx${Random.nextInt(1000000)}.example.com:8080".also { opened.add(it) }

    /** Handle [uri] as a scanned request, ignoring whatever the request itself does (or fails to do) */
    private fun scan(uri: String)
    {
        runCatching { HandleTdpp(Uri.parse(uri)) { _, _, _ -> } }
        millisleep(300U)
    }

    @Test
    fun cnxLpOpensALongPollWhateverTheRequestDoes()
    {
        val h = host()
        // An unsigned payment request is refused, but the connection is still opened
        scan("tdpp://$h/sendto?addr0=nexa:nqtsq5g5faf9dj54hv2c8kjpp84jy09twxnt7rpd0y0azwtl&amt0=1000&chain=nexa&cnx=lp&cookie=sess1&rproto=http&topic=t")
        val lpi = assertNotNull(handler.activeTo(h), "no connection was opened")
        assertTrue(lpi.active)
        assertEquals("sess1", lpi.cookie)
        assertEquals("http", lpi.proto)
        assertEquals("http://$h/_lp?cookie=sess1", lpi.url())
    }

    @Test
    fun unsupportedProtocolOrNoCookieOpensNothing()
    {
        val h1 = host()
        scan("tdpp://$h1/sendto?addr0=nexa:nqtsq5g5faf9dj54hv2c8kjpp84jy09twxnt7rpd0y0azwtl&amt0=1000&chain=nexa&cnx=websocket&cookie=s&topic=t")
        assertNull(handler.activeTo(h1), "an unsupported connection protocol opened a connection")

        val h2 = host()
        scan("tdpp://$h2/sendto?addr0=nexa:nqtsq5g5faf9dj54hv2c8kjpp84jy09twxnt7rpd0y0azwtl&amt0=1000&chain=nexa&cnx=lp&topic=t")
        assertNull(handler.activeTo(h2), "a connection was opened without a cookie to identify the session")
    }

    @Test
    fun openConnectionDirectly()
    {
        val h = host()
        fun req(cookie: String) = Uri.parse("tdpp://$h/assets?chain=nexa&cookie=$cookie")
        assertFalse(openTdppConnection(req("abc"), "other"))
        assertTrue(openTdppConnection(req("abc"), "lp"))
        millisleep(300U)
        val first = assertNotNull(handler.activeTo(h))
        assertEquals("abc", first.cookie)
        assertEquals(TDPP_DEFAULT_PROTOCOL, first.proto, "as replies go, unless rproto says otherwise")

        // Already open for this session: not reopened (the same connection carries on)
        assertFalse(openTdppConnection(req("abc"), "lp"))
        millisleep(300U)
        assertSame(first, handler.activeTo(h))
        assertTrue(first.active)

        // Another session (e.g. the same page on another device): its own connection, and the first one stays (spec dpp.md, Wallet behavior)
        assertTrue(openTdppConnection(req("xyz"), "lp"))
        millisleep(300U)
        assertEquals("xyz", handler.activeTo(h, "xyz")?.cookie)
        assertSame(first, handler.activeTo(h, "abc"))
        assertTrue(first.active)
    }
}
