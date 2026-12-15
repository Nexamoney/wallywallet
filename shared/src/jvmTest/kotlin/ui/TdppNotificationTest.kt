package ui

import com.eygraber.uri.Uri
import info.bitcoinunlimited.www.wally.*
import info.bitcoinunlimited.www.wally.ui.ScreenId
import info.bitcoinunlimited.www.wally.ui.nav
import info.bitcoinunlimited.www.wally.ui.setSelectedAccount
import kotlin.random.Random
import org.nexa.libnexakotlin.ChainSelector
import org.nexa.libnexakotlin.rem
import org.nexa.libnexakotlin.urlEncode
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A TDPP request that is rejected without asking the user must tell them which operation was attempted, by whom, and why.
 * One that is accepted without asking must tell them what was done, unless the service is set not to (TdppDomain.notifyAutoAccept).
 * These load the English strings (other tests run with the string ids as placeholders), so that the alert's text can be checked.
 */
class TdppNotificationTest : WallyUiTestBase()
{
    private var savedStrings = arrayOf<String>()

    @BeforeTest
    fun loadEnglish()
    {
        savedStrings = LocaleStrings
        assertTrue(setLocale("en", "US"), "cannot load the English strings")
        // Without an account, every request is rejected for that reason before it is looked at
        val account = mockAccount(chainSelector = ChainSelector.NEXA)
        wallyApp!!.accounts[account.name] = account
        setSelectedAccount(account)
        nav.reset(ScreenId.Home)
        alerts.clear()
    }

    private var registered: TdppDomain? = null

    @AfterTest
    fun restoreStrings()
    {
        registered?.let { wallyApp!!.tpDomains.remove(it) }
        registered = null
        LocaleStrings = savedStrings
        nav.curData.value = null
        nav.reset(ScreenId.Home)
    }

    private fun site(prefix: String) = "$prefix${Random.nextInt(1000000)}.example.com"

    /** The rejection alert raised for [op] from [from] */
    private fun rejection(op: Int, from: String): Alert
    {
        val title = i18n(S.TpRequestRejected) % mapOf("op" to i18n(op))
        return assertNotNull(alerts.lastOrNull { it.msg == title && (it.details?.startsWith("$from: ") == true) },
          "no '$title' alert from $from: ${alerts.map { it.msg + " / " + it.details }}")
    }

    @Test
    fun unsupportedRequestIsReportedAsRejected()
    {
        val from = site("bogus")
        assertFalse(HandleTdpp(Uri.parse("tdpp://$from/bogus?topic=t")) { _, _, _ -> })
        val a = rejection(S.TpServiceRequestNotif, from)
        assertTrue(a.details!!.contains("/bogus"), a.details)
        assertEquals(AlertLevel.ERROR, a.level)
    }

    @Test
    fun paymentRequestFromAnUnregisteredSiteIsReportedWithItsReason()
    {
        val from = site("unregistered")
        HandleTdpp(Uri.parse("tdpp://$from/sendto?addr0=nexa:nqtsq5g5faf9dj54hv2c8kjpp84jy09twxnt7rpd0y0azwtl&amt0=1000&chain=nexa&cookie=c1&topic=t")) { _, _, _ -> }
        assertEquals(ScreenId.Home, nav.currentScreen.value, "the user was asked")
        val a = rejection(S.PaymentRequest, from)
        assertTrue(a.details!!.length > "$from: ".length, "no reason given: ${a.details}")
    }

    @Test
    fun unsignedRegistrationIsReportedAsRejected()
    {
        val from = site("unsignedreg")
        assertFalse(HandleTdpp(Uri.parse("tdpp://$from/reg?addr=nexa:nqtsq5g5faf9dj54hv2c8kjpp84jy09twxnt7rpd0y0azwtl&topic=t&maxper=1000")) { _, _, _ -> })
        assertEquals(ScreenId.Home, nav.currentScreen.value, "the user was asked")
        val a = rejection(S.TpRegistrationNotif, from)
        assertEquals("$from: " + i18n(S.badSignature), a.details)
    }

    /** Register [from] with topic "t", as the user would accept it (no automatic payments) */
    private fun register(from: String): TdppDomain
    {
        val d = TdppDomain(from, "t")
        wallyApp!!.tpDomains.load()
        wallyApp!!.tpDomains.insert(d)
        registered = d
        return d
    }

    private fun addressRequest(from: String): Boolean
    {
        var replied: String? = null
        HandleTdpp(Uri.parse("tdpp://$from/address?topic=t&cookie=c1")) { url, _, _ -> replied = url }
        return replied != null
    }

    @Test
    fun autoAcceptedRequestIsReported()
    {
        val from = site("autoaccept")
        assertTrue(register(from).notifyAutoAccept, "on by default")
        assertTrue(addressRequest(from), "the address was not sent")
        assertEquals(ScreenId.Home, nav.currentScreen.value, "the user was asked")
        val title = i18n(S.TpRequestAutoAccepted) % mapOf("op" to i18n(S.TpAddressNotif))
        val a = assertNotNull(alerts.lastOrNull { it.msg == title }, "no '$title' alert: ${alerts.map { it.msg + " / " + it.details }}")
        // The full address that was shared
        val shared = assertNotNull(wallyApp!!.tpDomains.domains.value.values.first { it.domain == from }.lastPayAddress)
        assertTrue(shared.contains(":") && !shared.contains("…"), "not a full address: $shared")
        assertEquals(shared, a.details)
        assertEquals(AlertLevel.SUCCESS, a.level)
    }

    @Test
    fun autoAcceptedRequestIsNotReportedWhenTheServiceSaysNot()
    {
        val from = site("quietaccept")
        register(from).notifyAutoAccept = false
        assertTrue(addressRequest(from), "the address was not sent")
        assertTrue(alerts.none { it.msg.startsWith("Approved") && it.msg.endsWith("automatically") }, "reported: ${alerts.map { it.msg }}")
    }

    // Asset Authority Proof (spec dpp.md)

    /** Send [from]'s [path] request, returning the wallet's reply URL (null if none) */
    private fun request(from: String, path: String, params: String = ""): String?
    {
        var replied: String? = null
        HandleTdpp(Uri.parse("tdpp://$from$path?chain=nexa&cookie=c1&topic=t$params")) { url, _, _ -> replied = url }
        return replied
    }

    private fun autoAccepted(op: Int): Alert
    {
        val title = i18n(S.TpRequestAutoAccepted) % mapOf("op" to i18n(op))
        return assertNotNull(alerts.lastOrNull { it.msg == title }, "no '$title' alert: ${alerts.map { it.msg + " / " + it.details }}")
    }

    @Test
    fun authorityProofRequestFollowsTheOtherAssetsPolicy()
    {
        val from = site("proofask")
        register(from).domainchal = org.nexa.libnexakotlin.newDomainChallenge()
        // "ask" (the default for other assets): the user is asked on the asset information screen, about the assets they administer
        assertNull(request(from, "/assetAuthorityProofRequest"), "answered without asking")
        assertEquals(ScreenId.AssetInfoPerm, nav.currentScreen.value, "the user was not asked")
        assertTrue(assertNotNull(nav.curData.value as? TricklePaySession).isAuthorityProofRequest)
    }

    @Test
    fun authorityProofRequestIsRejectedWhenOtherAssetsAreNotShared()
    {
        val from = site("proofdeny")
        register(from).apply { domainchal = org.nexa.libnexakotlin.newDomainChallenge(); assetInfo = TdppAction.DENY }
        val reply = assertNotNull(request(from, "/assetAuthorityProofRequest"), "the domain was not told")
        assertTrue(reply.contains("/assetAuthorityProof?cookie=c1&resultcode=300"), reply)
        assertEquals("$from: " + i18n(S.TpDeniedByServiceSettings), rejection(S.TpAssetAuthorityProofRequestNotif, from).details)
    }

    @Test
    fun authorityProofRequestWithNothingToProveSaysSo()
    {
        val from = site("proofnone")
        register(from).apply { domainchal = org.nexa.libnexakotlin.newDomainChallenge(); assetInfo = TdppAction.ACCEPT }
        // This (mock) wallet holds no authorities
        val reply = assertNotNull(request(from, "/assetAuthorityProofRequest", "&flags=4611686018427387904"))
        assertTrue(reply.contains("/assetAuthorityProof?cookie=c1&resultcode=304"), reply)
        assertEquals("$from:t: " + i18n(S.TpNoAuthoritiesToProve), autoAccepted(S.TpAssetAuthorityProofRequestNotif).details)
    }

    @Test
    fun authorityProofRequestWithoutAChallengeIsRejected()
    {
        val from = site("proofnochal")
        register(from).assetInfo = TdppAction.ACCEPT  // registered, but given no challenge, and the request names none
        val reply = assertNotNull(request(from, "/assetAuthorityProofRequest"))
        assertTrue(reply.contains("/assetAuthorityProof?cookie=c1&resultcode=305"), reply)
        assertEquals("$from: " + i18n(S.TpNoChallenge), rejection(S.TpAssetAuthorityProofRequestNotif, from).details)
    }

    @Test
    fun authorityProofRequestWithABadTokenIdIsRejected()
    {
        val from = site("proofbadgid")
        register(from).apply { domainchal = org.nexa.libnexakotlin.newDomainChallenge(); assetInfo = TdppAction.ACCEPT }
        request(from, "/assetAuthorityProofRequest", "&gid0=notatoken")
        rejection(S.TpAssetAuthorityProofRequestNotif, from)
    }

    @Test
    fun authorityProofsAreNeverReported()
    {
        // A proof is not accepted by the user, so whatever it proves (here: nothing), they are not told of it
        fun assertNotReported(from: String) =
          assertTrue(alerts.none { it.details?.startsWith("$from") == true || it.msg.startsWith(i18n(S.TpAssetAuthorityProofNotif)) },
            "reported: ${alerts.map { it.msg + " / " + it.details }}")

        // From a domain this wallet never registered
        val stranger = site("proofstranger")
        request(stranger, "/assetAuthorityProof", "&ap=00")
        assertNotReported(stranger)

        // From a registered domain that was given no challenge
        val nochal = site("proofnochal")
        register(nochal)
        request(nochal, "/assetAuthorityProof", "&ap=00")
        assertNotReported(nochal)

        // Not a proof
        wallyApp!!.tpDomains.remove(registered!!)
        val bad = site("proofbad")
        register(bad).domainchal = org.nexa.libnexakotlin.newDomainChallenge()
        request(bad, "/assetAuthorityProof", "&ap=0011")
        assertNotReported(bad)
        assertTrue(registered!!.controlledGroups.isEmpty())
    }

    // Registering again a domain this wallet already has

    private val regSecret = ByteArray(32) { (it + 3).toByte() }
    private val regAddr = org.nexa.libnexakotlin.PayAddress(ChainSelector.NEXA, org.nexa.libnexakotlin.PayAddressType.P2PKH,
      org.nexa.libnexakotlin.libnexa.hash160(org.nexa.libnexakotlin.libnexa.getPubKey(regSecret))).toString()

    /** [from]'s signed registration naming [params] (sorted by key, values form encoded, as a site signs it) */
    private fun signedRegistration(from: String, params: Map<String, String>): Uri
    {
        val unsigned = "tdpp://$from/reg?" + (params + mapOf("addr" to regAddr, "topic" to "t")).toSortedMap().entries
          .joinToString("&") { it.key + "=" + it.value.urlEncode() }
        val sig = org.nexa.libnexakotlin.Codec.encode64(org.nexa.libnexakotlin.libnexa.signMessage(unsigned.toByteArray(), regSecret)!!)
        return Uri.parse("$unsigned&sig=" + sig.urlEncode())
    }

    /** A known domain, as [from] registered it, with its state for these tests */
    private fun knownDomain(from: String, g: org.nexa.libnexakotlin.GroupId): TdppDomain
    {
        val known = register(from).apply {
            addr = regAddr; maxper = 5000; maxday = 9000; maxweek = -1; automaticEnabled = true; notifyAutoAccept = false
            domainchal = "KEEPCHALLENGE123"; assetInfo = TdppAction.ACCEPT; controlledGroups = listOf(org.nexa.libnexakotlin.ControlledGroup(g, true))
        }
        wallyApp!!.tpDomains.insert(known)
        return known
    }

    @Test
    fun registeringAKnownDomainAgainRaisesItsLimitsOnly()
    {
        val from = site("rereg")
        val g = org.nexa.libnexakotlin.GroupId(ChainSelector.NEXA, ByteArray(32) { 5 }.also { it[31] = 0 })
        knownDomain(from, g)

        // It raises the day limit and sets the week's (which was not set); it asks for less than the request limit already is
        HandleTdpp(signedRegistration(from, mapOf("maxday" to "12000", "descday" to "a day", "maxweek" to "30000", "maxper" to "100"))) { _, _, _ -> }
        // The services screen, configuring it (not accepting a new one)
        assertEquals(ScreenId.TricklePayRegistrations, nav.currentScreen.value)
        val tp = assertNotNull(nav.curData.value as? TricklePaySession)
        assertFalse(tp.newDomain)
        assertTrue(tp.isReRegistration)
        val p = assertNotNull(tp.proposedDomainChanges)
        // Each limit is the greater of the two
        assertEquals(12000, p.maxday)
        assertEquals("a day", p.descday)
        assertEquals(30000, p.maxweek)
        assertEquals(5000, p.maxper, "a registration never lowers a limit")
        // What it raised, and from what
        assertEquals(mapOf("maxday" to 9000L, "maxweek" to -1L), tp.registrationRaised)
        // Everything else is as it was (not the defaults)
        assertTrue(p.automaticEnabled)
        assertFalse(p.notifyAutoAccept)
        assertEquals("KEEPCHALLENGE123", p.domainchal)
        assertEquals(TdppAction.ACCEPT, p.assetInfo)
        assertEquals(listOf(org.nexa.libnexakotlin.ControlledGroup(g, true)), p.controlledGroups)
        // and nothing is stored until the user accepts the changes
        assertEquals(9000, wallyApp!!.tpDomains.loadDomain(from, "t")!!.maxday)
    }

    @Test
    fun registeringAKnownDomainAgainAskingForNothingNewIsIgnored()
    {
        val from = site("rerequal")
        val g = org.nexa.libnexakotlin.GroupId(ChainSelector.NEXA, ByteArray(32) { 6 }.also { it[31] = 0 })
        knownDomain(from, g)
        var replied: Boolean? = null
        // Limits no greater than those it has
        HandleTdpp(signedRegistration(from, mapOf("maxday" to "777", "maxper" to "5000"))) { _, _, ok -> replied = ok }
        // Accepted as it is, without asking: no page, nothing changed, and the user is told
        assertEquals(ScreenId.Home, nav.currentScreen.value)
        assertEquals(true, replied, "the domain was not told its registration was accepted")
        val d = assertNotNull(wallyApp!!.tpDomains.loadDomain(from, "t"))
        assertEquals(9000, d.maxday)
        assertEquals(5000, d.maxper)
        assertEquals("KEEPCHALLENGE123", d.domainchal)
        assertNotNull(alerts.lastOrNull { it.msg == i18n(S.TpIgnoredRepeatRegistration) }, "alerts: ${alerts.map { it.msg }}")
    }

    @Test
    fun aNewRegistrationIsNotStoredBeforeItIsAccepted()
    {
        val from = site("newreg")
        HandleTdpp(signedRegistration(from, mapOf("maxper" to "1000"))) { _, _, _ -> }
        val tp = assertNotNull(nav.curData.value as? TricklePaySession)
        assertTrue(tp.newDomain)
        assertEquals(1000, tp.proposedDomainChanges?.maxper)
        assertEquals(null, wallyApp!!.tpDomains.loadDomain(from, "t"), "stored before the user accepted it")
    }

    /** A request approved from its notification (its Approve button): if it cannot be done, the user is told why, and its screen stays */
    @Test
    fun approvingFromANotificationThatFailsSaysWhy()
    {
        nav.go(ScreenId.SendToPerm)
        tdppApproveFromNotification(S.PaymentRequest, "shop.example") { throw TdppException(S.TpNotEnoughFunds, "no money") }
        val a = assertNotNull(alerts.lastOrNull { it.msg == "Could not approve " + i18n(S.PaymentRequest) }, "alerts: ${alerts.map { it.msg }}")
        assertEquals("shop.example: " + i18n(S.TpNotEnoughFunds), a.details)
        assertEquals(ScreenId.SendToPerm, nav.currentScreen.value, "the request's screen should stay, for the user to review")

        // Approved: its screen is left
        tdppApproveFromNotification(S.PaymentRequest, "shop.example") { true }
        assertEquals(ScreenId.Home, nav.currentScreen.value)
    }
}
