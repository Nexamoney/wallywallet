package ui

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.ScreenId
import info.bitcoinunlimited.www.wally.ui.SendScreenNavParams
import info.bitcoinunlimited.www.wally.ui.nav
import org.nexa.threads.millisleep
import org.nexa.libnexakotlin.newDomainChallenge
import org.nexa.libnexakotlin.isDomainChallenge
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.BeforeTest

private const val TEST_ADDRESS = "nexa:nqtsq5g53fjq76u7y5kfuw8xqj3s7almzsqsjgypt2gs8ne2"

/** A loopback server standing in for the wallet-connect server's /_lp route.
 * [reply] is called with the exchange and the 0-based index of this request. */
private class FakeLpServer(val reply: (HttpExchange, Int) -> Unit)
{
    val requests = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val exec = Executors.newSingleThreadExecutor()
    val hostPort = "127.0.0.1:" + server.address.port

    init
    {
        server.createContext("/") { exchange ->
            val idx = requests.size
            requests.add(exchange.requestURI.toString())
            reply(exchange, idx)
            exchange.close()
        }
        server.executor = exec
        server.start()
    }

    fun stop()
    {
        server.stop(0)
        exec.shutdownNow()
    }
}

private fun HttpExchange.respondWith(status: Int, body: String)
{
    val bytes = body.encodeToByteArray()
    if (bytes.isEmpty()) sendResponseHeaders(status, -1)
    else
    {
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }
}

private fun waitUntil(timeoutMs: Long = 20000, cond: () -> Boolean): Boolean
{
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline)
    {
        if (cond()) return true
        millisleep(50U)
    }
    return cond()
}

class AccessHandlerLongPollTest : WallyUiTestBase()
{
    private val servers = mutableListOf<FakeLpServer>()

    // Leave wallyApp itself alone: recreating it here would hand the account-dependent test
    // classes that run next an app with no accounts.
    /** Other tests stop the long poll handler when they finish */
    @BeforeTest
    fun startHandler() { wallyApp?.accessHandler?.done = false }

    @AfterTest
    fun cleanup()
    {
        val handler = wallyApp?.accessHandler
        for (s in servers)
        {
            handler?.activeTo(s.hostPort)?.active = false
            s.stop()
        }
        servers.clear()
    }

    private fun startPoll(server: FakeLpServer, cookie: String? = "cookie123"): LongPollInfo
    {
        servers.add(server)
        val handler = wallyApp!!.accessHandler
        handler.startLongPolling("http", server.hostPort, cookie)
        return handler.activeTo(server.hostPort)!!
    }

    @Test
    fun longPollSendsCookieAndIncrementingIndex()
    {
        val server = FakeLpServer { ex, _ -> ex.respondWith(200, "") }
        val lpInfo = startPoll(server)
        assertTrue(waitUntil { server.requests.size >= 2 }, "polled ${server.requests.size} times")
        lpInfo.active = false
        assertEquals("/_lp?cookie=cookie123&i=0", server.requests[0])
        assertEquals("/_lp?cookie=cookie123&i=1", server.requests[1])
        assertTrue(lpInfo.lastPing > 0)
    }

    @Test
    fun longPollWithoutCookieStillSendsIndexAsAQueryParameter()
    {
        // No cookie means no '?' yet, so the index starts the query: /_lp?i=0 (it used to be appended to the path: /_lp&i=0)
        val server = FakeLpServer { ex, _ -> ex.respondWith(200, "") }
        val lpInfo = startPoll(server, null)
        assertTrue(waitUntil { server.requests.isNotEmpty() })
        lpInfo.active = false
        assertEquals("/_lp?i=0", server.requests[0])
    }

    /** FORWARD moves the connection to another URL; Q there returns to the one before; Q with nothing to return to ends it */
    @Test
    fun forwardThenQuitReturnsThenQuitEnds()
    {
        val second = FakeLpServer { ex, i -> ex.respondWith(200, if (i == 0) "A" else "Q") }
        servers.add(second)
        val first = FakeLpServer { ex, i ->
            ex.respondWith(200, when (i)
            {
                0 -> "A"
                1 -> "FORWARD http://${second.hostPort}/elsewhere?cookie=fwd"
                2 -> "A"   // back from the forward: a new start
                else -> "Q"
            })
        }
        val lpInfo = startPoll(first)
        val handler = wallyApp!!.accessHandler
        assertTrue(waitUntil { handler.activeTo(first.hostPort) !== lpInfo }, "long poll did not end")
        assertEquals(listOf("/_lp?cookie=cookie123&i=0", "/_lp?cookie=cookie123&i=1", "/_lp?cookie=cookie123&i=0", "/_lp?cookie=cookie123&i=1"),
          first.requests.toList())
        assertEquals(listOf("/elsewhere?cookie=fwd&i=0", "/elsewhere?cookie=fwd&i=1"), second.requests.toList())
        assertTrue(lpInfo.forwards.isEmpty())
    }

    /** SPLIT opens another connection to the URL, and the first carries on; both have one split fewer left */
    @Test
    fun splitOpensASecondConnectionAndKeepsTheFirst()
    {
        val child = FakeLpServer { ex, i -> ex.respondWith(200, if (i == 0) "A" else "") }
        servers.add(child)
        val parent = FakeLpServer { ex, i -> ex.respondWith(200, when (i) { 0 -> "A"; 1 -> "SPLIT http://${child.hostPort}/other?cookie=s"; else -> "" }) }
        val lpInfo = startPoll(parent)
        val handler = wallyApp!!.accessHandler
        assertTrue(waitUntil { child.requests.size >= 2 && parent.requests.size >= 3 }, "parent ${parent.requests.size}, child ${child.requests.size}")
        assertEquals("/other?cookie=s&i=0", child.requests[0])
        assertEquals("/other?cookie=s&i=1", child.requests[1])
        assertEquals("/_lp?cookie=cookie123&i=2", parent.requests[2], "the first connection carries on")
        assertSame(lpInfo, handler.activeTo(parent.hostPort))
        assertTrue(lpInfo.active)
        assertEquals(LONG_POLL_MAX_SPLITS - 1, lpInfo.splitsLeft)
        assertEquals(LONG_POLL_MAX_SPLITS - 1, handler.connectionPolling("http://${child.hostPort}/other?cookie=s")?.splitsLeft)
        handler.connectionPolling("http://${child.hostPort}/other?cookie=s")?.active = false
    }

    /** SPLIT to a URL that is already being polled opens nothing, and uses up no split.  Another URL on the same site is a new connection. */
    @Test
    fun splitOnlyToAUrlNotAlreadyPolled()
    {
        val site = FakeLpServer { ex, _ -> ex.respondWith(200, "") }
        val main = startPoll(site, "sess")
        val handler = wallyApp!!.accessHandler
        val lpi = LongPollInfo("http", "nowhere.example.com", "c")
        // The URL the main connection polls: refused
        assertFalse(handler.split(lpi, main.url()))
        assertEquals(LONG_POLL_MAX_SPLITS, lpi.splitsLeft)
        // Another channel on the same site: a separate connection, alongside the main one
        val other = "http://${site.hostPort}/_lp?cookie=sess~lpSplit"
        assertTrue(handler.split(lpi, other))
        assertEquals(LONG_POLL_MAX_SPLITS - 1, lpi.splitsLeft)
        assertTrue(waitUntil { site.requests.contains("/_lp?cookie=sess~lpSplit&i=0") }, "${site.requests}")
        assertSame(main, handler.activeTo(site.hostPort), "the main connection is still the site's connection")
        assertTrue(main.active)
        // Splitting to it again: already polled
        assertFalse(handler.split(lpi, other))
        assertEquals(LONG_POLL_MAX_SPLITS - 1, lpi.splitsLeft)
        handler.connectionPolling(other)?.active = false
    }

    /** Splits nest at most 3 deep: each split lowers the budget of the connection that split, and the new one starts with that */
    @Test
    fun splitsNestThreeDeep()
    {
        val handler = wallyApp!!.accessHandler
        val dests = (1..4).map { FakeLpServer { ex, _ -> ex.respondWith(200, "") }.also { servers.add(it) } }
        fun urlOf(level: Int) = "http://${dests[level].hostPort}/_lp?cookie=l$level"
        var from = LongPollInfo("http", "root.example.com", "c")
        val root = from
        try
        {
            for (level in 0 until 3)
            {
                assertTrue(handler.split(from, urlOf(level)), "split $level")
                val child = handler.connectionPolling(urlOf(level))!!
                assertEquals(LONG_POLL_MAX_SPLITS - 1 - level, from.splitsLeft)
                assertEquals(from.splitsLeft, child.splitsLeft)
                from = child
            }
            assertEquals(0, from.splitsLeft)
            assertFalse(handler.split(from, urlOf(3)), "a fourth nested split")
            assertEquals(null, handler.connectionPolling(urlOf(3)))
            // The root can still split twice more on its own (it split once)
            assertEquals(LONG_POLL_MAX_SPLITS - 1, root.splitsLeft)
        }
        finally { for (level in 0..3) handler.connectionPolling(urlOf(level))?.active = false }
    }

    @Test
    fun forwardStackKeepsTheMostRecent50()
    {
        val lpi = LongPollInfo("http", "example.com", "c")
        val base = lpi.url()
        for (i in 1..60) lpi.forward("http://f$i/_lp")
        assertEquals(LONG_POLL_MAX_FORWARDS, lpi.forwards.size)
        assertEquals("http://f60/_lp", lpi.url())
        for (i in 59 downTo 11)
        {
            assertTrue(lpi.back())
            assertEquals("http://f$i/_lp", lpi.url())
        }
        // f1..f10 were forgotten: the next Q returns to the original connection, and the one after ends it
        assertTrue(lpi.back())
        assertEquals(base, lpi.url())
        assertFalse(lpi.back())
    }

    @Test
    fun connectingGivesARegisteredSiteItsDomainChallenge()
    {
        // This wallet is registered with the site (as topic "t"), and gave it a domain challenge then
        val d = TdppDomain("127.0.0.1", "t")
        d.domainchal = newDomainChallenge()
        wallyApp!!.tpDomains.load()
        wallyApp!!.tpDomains.insert(d)
        try
        {
            val server = FakeLpServer { ex, _ -> ex.respondWith(200, "") }
            servers.add(server)
            val handler = wallyApp!!.accessHandler
            handler.startLongPolling("http", server.hostPort, "c1", "t")
            val lpInfo = handler.activeTo(server.hostPort)!!
            assertTrue(waitUntil { server.requests.size >= 2 }, "polled ${server.requests.size} times")
            lpInfo.active = false
            // Given when connecting (the first poll), so that the site can prove its control of assets from then on; not on every poll
            assertEquals("/_lp?cookie=c1&i=0&domainchal=${d.domainchal}&topic=t", server.requests[0])
            assertEquals("/_lp?cookie=c1&i=1", server.requests[1])
        }
        finally { wallyApp!!.tpDomains.remove(d) }
    }

    @Test
    fun connectionTopicPicksItsServicesChallenge()
    {
        // Two services of the site: a connection's topic picks one, and with a topic matching neither, none is given
        val a = TdppDomain("127.0.0.1", "a").also { it.domainchal = newDomainChallenge() }
        val b = TdppDomain("127.0.0.1", "b").also { it.domainchal = newDomainChallenge() }
        wallyApp!!.tpDomains.load()
        wallyApp!!.tpDomains.insert(a)
        wallyApp!!.tpDomains.insert(b)
        try
        {
            assertEquals(mapOf("b" to b.domainchal), connectionDomainChallenges("127.0.0.1:8080", "b"))
            assertEquals(mapOf(), connectionDomainChallenges("127.0.0.1", "c"))
            assertEquals(mapOf(), connectionDomainChallenges("other.example.com", "a"))
        }
        finally
        {
            wallyApp!!.tpDomains.remove(a)
            wallyApp!!.tpDomains.remove(b)
        }
    }

    @Test
    fun connectionWithoutATopicGivesEveryServicesChallenge()
    {
        // A registered service, and one an identity login made (no challenge yet): a connection with no topic gives both a challenge,
        // each with its topic, so that the site can prove its asset authorities to each
        val reg = TdppDomain("127.0.0.1", "example").also { it.domainchal = newDomainChallenge() }
        val login = TdppDomain("127.0.0.1", "")
        wallyApp!!.tpDomains.load()
        wallyApp!!.tpDomains.insert(reg)
        wallyApp!!.tpDomains.insert(login)
        try
        {
            val chals = connectionDomainChallenges("127.0.0.1", null)
            assertEquals(setOf("example", ""), chals.keys)
            assertEquals(reg.domainchal, chals["example"])
            assertTrue(isDomainChallenge(chals[""]), "the identity login's service was given no challenge")
            assertEquals(chals[""], wallyApp!!.tpDomains.loadDomain("127.0.0.1", "")?.domainchal, "its challenge was not kept")
            val q = domainChallengeParam("http://127.0.0.1:8080/_lp?cookie=c", null)
            assertTrue(q.startsWith("&domainchal=") && q.contains("&topic=") && q.contains("&domainchal0=") && q.contains("&topic0="), q)
        }
        finally
        {
            wallyApp!!.tpDomains.remove(reg)
            wallyApp!!.tpDomains.remove(login)
        }
    }

    @Test
    fun disconnectEndsTheConnectionAndUpdatesConnectedHosts()
    {
        val server = FakeLpServer { ex, _ -> millisleep(200U); ex.respondWith(200, "") }
        val handler = wallyApp!!.accessHandler
        val lpInfo = startPoll(server)
        assertTrue("127.0.0.1" in handler.connectedHosts.value)
        assertTrue(handler.disconnect("127.0.0.1"))
        assertFalse(lpInfo.active)
        assertEquals(null, handler.activeTo(server.hostPort))
        assertFalse("127.0.0.1" in handler.connectedHosts.value)
        // The poll in flight finishes, then polling stops
        millisleep(500U)
        val n = server.requests.size
        millisleep(1000U)
        assertEquals(n, server.requests.size)
        assertFalse(handler.disconnect("127.0.0.1"))
    }

    /** Each session (cookie) of a site has its own connection (spec dpp.md, Wallet behavior): e.g. the same page on a phone and a laptop */
    @Test
    fun eachSessionOfASiteHasItsOwnConnection()
    {
        val server = FakeLpServer { ex, _ -> millisleep(200U); ex.respondWith(200, "") }
        val handler = wallyApp!!.accessHandler
        val laptop = startPoll(server, "laptopSession")
        handler.startLongPolling("http", server.hostPort, "phoneSession")
        val phone = assertNotNull(handler.activeTo(server.hostPort, "phoneSession"))
        // The second session did not replace the first: both are connected, and both poll
        assertTrue(laptop.active, "the first session's connection was closed")
        assertSame(laptop, handler.activeTo(server.hostPort, "laptopSession"))
        assertTrue(waitUntil { server.requests.any { it.contains("cookie=laptopSession") } && server.requests.any { it.contains("cookie=phoneSession") } },
          "polled: ${server.requests}")
        // The services list shows the site once
        assertEquals(1, handler.connectedHosts.value.count { it == "127.0.0.1" })

        // Reconnecting a session replaces only that session's connection
        handler.startLongPolling("http", server.hostPort, "phoneSession")
        assertFalse(phone.active)
        assertTrue(laptop.active)
        assertNotNull(handler.activeTo(server.hostPort, "phoneSession"))

        // Disconnecting the site ends every connection to it
        assertTrue(handler.disconnect("127.0.0.1"))
        assertFalse(laptop.active)
        assertEquals(null, handler.activeTo(server.hostPort, "phoneSession"))
        assertEquals(null, handler.activeTo(server.hostPort))
        assertFalse("127.0.0.1" in handler.connectedHosts.value)
    }

    @Test
    fun longPollAcceptKeepsConnectionActive()
    {
        alerts.clear()
        val server = FakeLpServer { ex, _ -> ex.respondWith(200, "A") }
        val lpInfo = startPoll(server)
        assertTrue(waitUntil { server.requests.size >= 2 }, "polled ${server.requests.size} times")
        assertSame(lpInfo, wallyApp!!.accessHandler.activeTo(server.hostPort))
        assertTrue(lpInfo.lastPing > 0)
        assertTrue(alerts.any { it.msg == i18n(S.connectionEstablished) })
        lpInfo.active = false
    }

    @Test
    fun longPollQuitResponseEndsPolling()
    {
        alerts.clear()
        val server = FakeLpServer { ex, _ -> ex.respondWith(200, "Q") }
        val lpInfo = startPoll(server)
        val handler = wallyApp!!.accessHandler
        assertTrue(waitUntil { handler.activeTo(server.hostPort) !== lpInfo }, "long poll did not end")
        val polls = server.requests.size
        millisleep(1500U)
        assertEquals(polls, server.requests.size)
        assertTrue(alerts.any { it.msg == i18n(S.connectionClosed) })
    }

    @Test
    fun longPollServiceUnavailableEndsPolling()
    {
        val server = FakeLpServer { ex, _ -> ex.respondWith(503, "<html><body>Service Unavailable</body></html>") }
        val lpInfo = startPoll(server)
        val handler = wallyApp!!.accessHandler
        assertTrue(waitUntil { handler.activeTo(server.hostPort) !== lpInfo }, "long poll did not end")
    }

    @Test
    fun longPollNotFoundEndsPollingAndAsksForNewQr()
    {
        alerts.clear()
        val server = FakeLpServer { ex, _ -> ex.respondWith(404, "not found") }
        val lpInfo = startPoll(server)
        val handler = wallyApp!!.accessHandler
        assertTrue(waitUntil { handler.activeTo(server.hostPort) !== lpInfo }, "long poll did not end")
        assertTrue(alerts.any { it.msg == i18n(S.refreshQR) })
    }

    @Test
    fun longPollBadRequestEndsPolling()
    {
        val server = FakeLpServer { ex, _ -> ex.respondWith(400, "bad request") }
        val lpInfo = startPoll(server)
        val handler = wallyApp!!.accessHandler
        assertTrue(waitUntil { handler.activeTo(server.hostPort) !== lpInfo }, "long poll did not end")
    }

    @Test
    fun longPollPayloadIsHandledAsAPaste()
    {
        val screen = nav.currentScreen.value
        val data = nav.curData.value
        try
        {
            val server = FakeLpServer { ex, i -> ex.respondWith(200, if (i == 0) TEST_ADDRESS else "Q") }
            val lpInfo = startPoll(server)
            assertTrue(waitUntil { (nav.curData.value as? SendScreenNavParams)?.toAddress?.contains(TEST_ADDRESS.substringAfter(":")) == true },
              "did not navigate to Send with the pasted address")
            assertEquals(ScreenId.Send, nav.currentScreen.value)
            assertTrue(lpInfo.lastPing > 0)
        }
        finally  // a Send screen left in nav.curData is cast to their own params by the screens that run next
        {
            nav.switch(screen, data = data)
        }
    }

    @Test
    fun longPollConnectionErrorKeepsRetrying()
    {
        val handler = wallyApp!!.accessHandler
        handler.startLongPolling("http", "127.0.0.1:1", "cookie123")
        val lpInfo = handler.activeTo("127.0.0.1:1")!!
        millisleep(4000U)
        assertSame(lpInfo, handler.activeTo("127.0.0.1:1"))
        lpInfo.active = false
    }
}
