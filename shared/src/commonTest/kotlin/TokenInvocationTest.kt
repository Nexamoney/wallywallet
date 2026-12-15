import info.bitcoinunlimited.www.wally.*
import org.nexa.assets.tokenAppField
import org.nexa.libnexakotlin.*
import kotlin.random.Random
import kotlin.test.*

/** Invoking a token (spec tokens/nft.md, Invocation Rules and App Connection) */
class TokenInvocationTest
{
    init { initializeLibNexa() }

    private val cs = ChainSelector.NEXATESTNET

    @Test
    fun theAppConnectionGetsOurOwnCookie()
    {
        val a = newTokenAppCookie()
        val b = newTokenAppCookie()
        assertEquals(16, a.length)
        assertTrue(a.all { it.isLetterOrDigit() })
        assertNotEquals(a, b)

        assertTrue(isTokenAppConnection("tdpp://app.example.com/lp?rproto=https"))
        assertTrue(isTokenAppConnection("tdpp://app.example.com:7997/lp"))
        assertFalse(isTokenAppConnection("https://app.example.com/lp"))
        assertFalse(isTokenAppConnection("tdpp://app.example.com/sendto?amt=5"))

        assertEquals("tdpp://app.example.com/lp?rproto=https&cookie=$a", tokenAppConnectUri("tdpp://app.example.com/lp?rproto=https", a))
        assertEquals("tdpp://app.example.com/lp?cookie=$a", tokenAppConnectUri("tdpp://app.example.com/lp", a))
        // A cookie in the token's URI is replaced
        assertEquals("tdpp://app.example.com/lp?rproto=https&cookie=$a", tokenAppConnectUri("tdpp://app.example.com/lp?cookie=fixed&rproto=https", a))
    }

    @Test
    fun theInvocationProofSpendsTheTokenAndChallengesWithTheSyncedBlock()
    {
        val wallet = MockWallet("invoker", cs)
        val dest = Pay2PubKeyTemplateDestination(cs, UnsecuredSecret(ByteArray(32) { 5 }), 0)
        val token = GroupId(cs, Random.nextBytes(32).also { it[31] = 0 })
        fun utxo(script: SatoshiScript) = Spendable(cs, NexaTxOutpoint(Hash256(Random.nextBytes(32))), dust(cs)).also {
            it.priorOutScript = script
            it.backingPayDestination = dest
            wallet.mockSpendable[it.outpoint!!] = it
        }
        // Not the token: coins, another token, and an authority over the token
        utxo(dest.lockingScript())
        utxo(SatoshiScript.gp2pkt(cs, GroupId(cs, Random.nextBytes(32).also { it[31] = 0 }), 1, dest.pubkey!!))
        utxo(SatoshiScript.gAuthP2pkt(cs, token, GroupAuthorityFlags.ALL_AUTHORITIES, dest.pubkey!!))
        assertNull(tokenInvocationProof(wallet, token, "app.example.com"), "the wallet holds none of the token")

        val held = utxo(SatoshiScript.gp2pkt(cs, token, 1, dest.pubkey!!))
        wallet.mockSyncedHash = Random.nextBytes(32)
        val proof = tokenInvocationProof(wallet, token, "app.example.com")!!
        assertEquals(1, proof.inputs.size)
        assertEquals(held.outpoint!!.toHex(), proof.inputs[0].spendable.outpoint!!.toHex())
        assertTrue(((proof as NexaTransaction).version and OWNERSHIP_CHALLENGE_VERSION_MASK) != 0)
        // OP_RETURN, the app's host, then the block hash with a random byte before each of its bytes
        val pushes = proof.outputs.single().script.parsed().map { OP.parse(it) }
        assertContentEquals("app.example.com".encodeToByteArray(), pushes[1].data)
        assertContentEquals(wallet.mockSyncedHash, pushes[2].data!!.filterIndexed { i, _ -> i % 2 == 1 }.toByteArray())
        // and it is solved (its balances are not checked: a challenge transaction sends the token nowhere)
        assertNull(verifyTransactionScripts(proof, listOf(txOutputFor(cs, dust(cs), held.priorOutScript))))

        wallet.mockSyncedHash = byteArrayOf()
        assertNull(tokenInvocationProof(wallet, token, "app.example.com"), "no block is known")
    }

    @Test
    fun theNftsAppFieldsTakePrecedenceOverTheTokenDescriptionDocuments()
    {
        val app = "https://tdd.example.com/go"
        val cnx = "tdpp://tdd.example.com/lp"
        // A document its genesis commits to
        val committed = TokenDesc("TST", appuri = app, appconnect = cnx).also {
            it.tddHash = ByteArray(32) { 3 }
            it.genesisInfo = TokenGenesisInfo(it.tddHash!!.toHex(), "https://tdd.example.com/tdd.json", 1, "Test", "TST", "", "", "", 0)
        }
        assertEquals("https://nft.example.com", tokenAppField("https://nft.example.com", committed, { it.appuri }))
        assertEquals(app, tokenAppField(null, committed, { it.appuri }))
        assertEquals(app, tokenAppField("  ", committed, { it.appuri }), "a blank info.json field is none")
        // each field separately: an info.json appuri, with the document's appconnect
        assertEquals(cnx, tokenAppField(null, committed, { it.appconnect }))
        assertNull(tokenAppField(null, null, { it.appuri }))
        assertNull(tokenAppField(null, TokenDesc("TST", appuri = " "), { it.appuri }))

        // A document signed by the genesis address is the creator's too
        val signed = TokenDesc("TST", appuri = app).also { it.tddAddr = "nexatest:nqtsq5g5..." }
        assertEquals(app, tokenAppField(null, signed, { it.appuri }))
        // Neither committed to nor signed: whoever serves it could change it, so it is not used
        val unverified = TokenDesc("TST", appuri = app).also {
            it.tddHash = ByteArray(32) { 4 }
            it.genesisInfo = TokenGenesisInfo(ByteArray(32) { 5 }.toHex(), "https://tdd.example.com/tdd.json", 1, "Test", "TST", "", "", "", 0)
        }
        assertNull(tokenAppField(null, unverified, { it.appuri }))
        assertEquals("https://nft.example.com", tokenAppField("https://nft.example.com", unverified, { it.appuri }))
    }

    @Test
    fun anInfoJsonWithoutAppFieldsIsAnNft()
    {
        // appuri and appconnect are optional (spec tokens/nft.md): e.g. a token invoked through its token description document instead
        val nft = org.nexa.assets.nftDataFromInfoFile("""{"niftyVer":"2.0","title":"Nexa Faucet","author":"Nexa Faucet","keywords":["faucet"],
            "category":"test","info":"","data":{},"license":"none"}""".encodeToByteArray())
        assertNotNull(nft)
        assertEquals("", nft.appuri)
        assertNull(nft.appconnect)
        assertNull(org.nexa.assets.tokenAppField(nft.appuri, null, { it.appuri }))
    }
}
