import info.bitcoinunlimited.www.wally.*
import org.nexa.libnexakotlin.*
import org.nexa.threads.millinow
import kotlin.random.Random
import androidx.compose.ui.test.*
import kotlin.test.*

/** A TDPP domain's activity (its annotated transactions) over the last day, week and month, and the limits that count it */
class TdppActivityTest : ui.WallyUiTestBase()
{
    private val cs = ChainSelector.NEXA
    private val now = millinow()
    private val hour = 60L * 60 * 1000

    private fun domain(name: String = "shop.example") = TdppDomain(name, "t").apply {
        addr = Pay2PubKeyTemplateDestination(cs, UnsecuredSecret(Random.nextBytes(32)), 0).address.toString()
        maxper = 1_000_000; maxday = -1; maxweek = -1; maxmonth = -1; automaticEnabled = true
    }

    private val payee = Pay2PubKeyTemplateDestination(cs, UnsecuredSecret(ByteArray(32) { 9 }), 0).lockingScript()

    /** A transaction in [w]'s history, [ago] before now, paying out [paid] and receiving [received] (finest units), for [d] if given */
    private fun history(w: MockWallet, ago: Long, paid: Long = 0, received: Long = 0, d: TdppDomain? = null,
      spends: iTxOutpoint? = null, rejected: Boolean = false): TransactionHistory
    {
        val tx = txFor(cs)
        if (spends != null) tx.add(txInputFor(Spendable(cs, spends, 1000)))
        tx.add(NexaTxOutput(cs, Random.nextLong(1000, 1_000_000), payee))  // (a unique idem)
        val h = TransactionHistory(cs, tx)
        h.date = now - ago
        h.outgoingAmt = paid
        h.incomingAmt = received
        if (rejected) h.confirmedHeight = Long.MIN_VALUE
        if (d != null) h.relatedTo[d.relationKey] = "tdpp://${d.domain}/tx".encodeUtf8()
        w.mockTxHistory[tx.idem] = h
        return h
    }

    @BeforeTest
    fun clearPending() = TdppTxAnnotator.clear()

    @Test
    fun activityIsTalliedForEachPeriod()
    {
        val w = MockWallet("activity", cs)
        val d = domain()
        history(w, 1 * hour, paid = 1000, d = d)
        history(w, 2 * 24 * hour, paid = 2000, d = d)
        history(w, 10 * 24 * hour, paid = 4000, d = d)
        history(w, 40 * 24 * hour, paid = 8000, d = d)          // older than a month
        history(w, 2 * hour, received = 5000, d = d)             // a giveaway: received, so not paid
        history(w, 1 * hour, paid = 300, d = domain("other.example"))  // another domain
        history(w, 1 * hour, paid = 600)                         // not a TDPP transaction
        history(w, 1 * hour, paid = 900, d = d, rejected = true) // rejected by the network

        val p = tdppActivity(d, now, listOf(w))
        assertEquals(1000, p.day.paid)
        assertEquals(3000, p.week.paid)
        assertEquals(7000, p.month.paid)
        assertEquals(2, p.day.count)
        assertEquals(5000 - 1000L, p.day.native)
        assertEquals(4, p.month.count)
    }

    @Test
    fun aTransactionTheDomainCompletesIsRecognizedByTheCoinsItSpends()
    {
        val w = MockWallet("pending", cs)
        val d = domain()
        val mine = NexaTxOutpoint(Hash256(Random.nextBytes(32)))
        // The partial transaction this wallet signed, which the domain then completed (another idem), spending the same coin
        val partial = txFor(cs).also { it.add(txInputFor(Spendable(cs, mine, 1000))) }
        TdppTxAnnotator.expect(w, d, "tdpp://${d.domain}/tx?x", partial, listOf(mine))
        val completed = history(w, 1 * hour, paid = 1500, spends = mine)

        assertEquals(1500, tdppActivity(d, now, listOf(w)).day.paid)
        // and it is now annotated in the history
        assertEquals("tdpp://${d.domain}/tx?x", completed.relatedTo[d.relationKey]?.decodeUtf8())
    }

    @Test
    fun aTransactionAlreadyInTheHistoryIsAnnotatedRightAway()
    {
        val w = MockWallet("now", cs)
        val d = domain()
        val h = history(w, 0, paid = 100)
        TdppTxAnnotator.expect(w, d, "tdpp://${d.domain}/sendto?x", h.tx)
        assertTrue(h.relatedTo.containsKey("tdpp_${d.addr}"), "annotated with the signing address: ${h.relatedTo.keys}")
    }

    /** The reason [s] gives for exceeding [period]'s limit: the spend it would make and the limit, as the session shows amounts: in its
     *  account's units (e.g. "51.00 NEXA"), or plain numbers if there is no account (whether there is depends on the tests run before) */
    private fun exceeds(s: TricklePaySession, period: TdppPeriod, spend: Long, max: Long): String
    {
        fun amt(a: Long) = try { s.getRelevantAccount().let { it.format(it.fromFinestUnit(a)) + " " + it.currencyCode } } catch (e: Exception) { a.toString() }
        return i18n(S.TpExceededPeriod) % mapOf("period" to period.title, "cur" to amt(spend), "max" to amt(max))
    }

    private fun session(d: TdppDomain, w: Wallet, spending: Long) = TricklePaySession(wallyApp!!.tpDomains).apply {
        activityWallets = { listOf(w) }
        totalNexaSpent = spending
        domain = d
    }

    @Test
    fun theDailyAndWeeklyLimitsCountWhatWasAlreadyPaid()
    {
        val w = MockWallet("limits", cs)
        val d = domain().apply { maxday = 3000; maxweek = 10_000 }
        history(w, 1 * hour, paid = 2500, d = d)
        history(w, 3 * 24 * hour, paid = 7000, d = d)

        // 2500 today + 400 is within 3000 a day, and 9500 + 400 within 10000 a week
        assertEquals(TdppAction.ACCEPT, session(d, w, 400).let { it.determineAction(d) })
        // + 1000 is over the daily limit (3500), and the weekly one (10500): the user is asked, and told both
        session(d, w, 1000).let {
            assertEquals(TdppAction.ASK, it.determineAction(d))
            assertEquals(listOf(exceeds(it, TdppPeriod.DAY, 3500, 3000), exceeds(it, TdppPeriod.WEEK, 10_500, 10_000)), it.askReasons)
            assertEquals(setOf(TdppPeriod.DAY, TdppPeriod.WEEK), it.exceededPeriods)
        }
        // Without a daily limit, + 600 is over the weekly one (9500 + 600 > 10000)
        d.maxday = -1
        session(d, w, 600).let {
            assertEquals(TdppAction.ASK, it.determineAction(d))
            assertEquals(listOf(exceeds(it, TdppPeriod.WEEK, 10_100, 10_000)), it.askReasons)
        }
        // A limit set to deny refuses instead of asking
        d.maxweekExceeded = TdppAction.DENY
        session(d, w, 600).let {
            assertEquals(TdppAction.DENY, it.determineAction(d))
            assertEquals(exceeds(it, TdppPeriod.WEEK, 10_100, 10_000), it.denyReason)
        }
    }

    @Test
    fun theMonthlyLimitAndNoLimit()
    {
        val w = MockWallet("month", cs)
        val d = domain().apply { maxmonth = 5000 }
        history(w, 20 * 24 * hour, paid = 4900, d = d)
        session(d, w, 200).let {
            assertEquals(TdppAction.ASK, it.determineAction(d))
            assertEquals(listOf(exceeds(it, TdppPeriod.MONTH, 5100, 5000)), it.askReasons)
        }
        // A negative limit is no limit for that period
        d.maxmonth = -1
        assertEquals(TdppAction.ACCEPT, session(d, w, 200).determineAction(d))
    }

    @Test
    fun activitySummaryLine()
    {
        val w = MockWallet("summary", cs)
        val d = domain()
        history(w, 1 * hour, paid = 3000L * SATperNEX, d = d)
        assertEquals("-3K Nexa", tdppActivity(d, now, listOf(w)).day.summaryLine(cs))
    }

    @Test
    fun aPeriodCountsNothingBeforeItsReset()
    {
        val w = MockWallet("reset", cs)
        val d = domain()
        history(w, 1 * hour, paid = 1000, d = d)
        history(w, 5 * hour, paid = 2000, d = d)
        history(w, 3 * 24 * hour, paid = 4000, d = d)
        // The day was reset 3 hours ago, the week 2 days ago; the month never
        d.resetDay = (now - 3 * hour) / 1000
        d.resetWeek = (now - 2 * 24 * hour) / 1000
        val p = tdppActivity(d, now, listOf(w))
        assertEquals(1000, p.day.paid)
        assertEquals(3000, p.week.paid)
        assertEquals(7000, p.month.paid)
        // What the user is shown is the true activity: the resets do not matter
        val shown = tdppActivity(d, now, listOf(w), honorResets = false)
        assertEquals(3000, shown.day.paid)
        assertEquals(7000, shown.week.paid)
        assertEquals(7000, shown.month.paid)
    }

    @Test
    fun acceptAndResetResetsOnlyTheExceededPeriods()
    {
        val w = MockWallet("acceptreset", cs)
        val d = domain().apply { maxday = 3000; maxweek = 100_000; maxmonth = 100_000 }
        wallyApp!!.tpDomains.insert(d)
        try
        {
            history(w, 1 * hour, paid = 2500, d = d)
            val s = session(d, w, 1000)
            assertEquals(TdppAction.ASK, s.determineAction(d))
            assertEquals(setOf(TdppPeriod.DAY), s.exceededPeriods)

            s.resetExceededPeriods()
            assertTrue(d.resetDay * 1000 >= now - 1000, "the day was not reset")
            assertEquals(0, d.resetWeek, "the week was within its limit, so is not reset")
            assertEquals(0, d.resetMonth)
            // The earlier payment no longer counts against the day, so the same request is within it
            assertEquals(TdppAction.ACCEPT, session(d, w, 1000).determineAction(d))
            // and the reset is stored
            assertEquals(d.resetDay, wallyApp!!.tpDomains.loadDomain(d.domain, d.topic)?.resetDay)
        }
        finally { wallyApp!!.tpDomains.remove(d) }
    }

    @Test
    fun resetsAreStored()
    {
        val d = domain().apply { resetDay = 111; resetWeek = 222; resetMonth = 333 }
        val back = d.copyOf()  // (through the stored form)
        assertEquals(listOf(111L, 222L, 333L), listOf(back.resetDay, back.resetWeek, back.resetMonth))
    }

    /**
     * "Reset and Accept", under the reasons on the payment screen: restarts the tallies of the periods this payment exceeds just after
     * now (so the payment, dated when it is sent, is not in the new ones), and pays it
     */
    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test
    fun resetAndAcceptOnThePaymentScreen()
    {
        val account = ui.mockAccount()
        info.bitcoinunlimited.www.wally.ui.setSelectedAccount(account)
        val w = MockWallet("screenlimits", cs)
        val d = domain("limits.example.com").apply { maxday = 3000; maxweek = 1_000_000 }
        wallyApp!!.tpDomains.insert(d)
        try
        {
            history(w, 1 * hour, paid = 2500, d = d)  // already paid to it today
            androidx.compose.ui.test.v2.runComposeUiTest {
                val tp = session(d, w, 1000).apply {
                    host = d.domain
                    topic = d.topic
                    proposalUrl = com.eygraber.uri.Uri.parse("https://${d.domain}/sendto?cookie=k1")
                    proposedDestinations = listOf(Pair(PayAddress(d.addr), 1000L))
                    pill.account.value = account
                }
                assertEquals(TdppAction.ASK, tp.determineAction(d))
                val reason = tp.askReasons.single()
                setContent { info.bitcoinunlimited.www.wally.ui.SendToPermScreen(tp, info.bitcoinunlimited.www.wally.ui.ScreenNav()) }
                waitForIdle()

                onNodeWithText(reason).assertIsDisplayed()
                onNodeWithText(i18n(S.TpResetAndAccept)).assertIsDisplayed()
                val pressed = millinow() / 1000
                onNodeWithTag("TpResetAndAccept").performClick()
                waitForIdle()
                // Only the day was over its limit: it restarts 5 seconds after the press; the week is not reset
                assertTrue(d.resetDay in (pressed + TDPP_RESET_DELAY_SECONDS)..(pressed + TDPP_RESET_DELAY_SECONDS + 2), "day reset to ${d.resetDay}, pressed at $pressed")
                assertEquals(0, d.resetWeek)
                // and the payment was made (or attempted: this mock account has no money)
                assertTrue(tp.proposedDestinations == null, "the payment was not attempted")
            }
            // A payment made at the press is before the new day, so it is not counted in it
            history(w, 0, paid = 1000, d = d)
            assertEquals(0, tdppActivity(d, millinow() + (TDPP_RESET_DELAY_SECONDS + 1) * 1000, listOf(w)).day.paid)
        }
        finally { wallyApp!!.tpDomains.remove(d) }
    }
}
