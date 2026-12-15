import org.nexa.assets.AssetManager
import org.nexa.assets.assetManagerStorage
import org.nexa.assets.nftData
import org.nexa.assets.nftFileName
import org.nexa.libnexakotlin.*
import kotlin.test.*

/**
 * Wally's loader on the testnet faucet's six test assets, one per way the NFT spec lets an SFT define its NFT data file (its document in
 * the parent group's genesis or its own, crossed with the file's hash as the subgroup id, in an 88888889 genesis record, or as the
 * document's nftId).  Needs the network, so it runs only when NEXA_TESTNET_TESTS=1.
 */
class NftStylesTestnetTest
{
    init { initializeLibNexa() }

    @Test
    fun everyFaucetTestAssetLoads()
    {
        if (System.getenv("NEXA_TESTNET_TESTS") != "1") return
        val ec = ElectrumClient(ChainSelector.NEXATESTNET, "testnet-electrum.nexa.org", 30001, useSSL = false, connectTimeoutMs = 10000)
        val assets = mapOf(
          "Nexa Faucet" to "nexatest:tz93edglvpvp3uwsnwne7ppdz74awu4328tg2wksm5uyrlsvp5qqqenpw43k2aqavauuz7c",
          "Faucet Hydrant" to "nexatest:tpknt6rk7trtarh5evzad7f0akfuqgnqd99gqm0mvzagvgrykcqqqfcwg626hlqmkjmpk7w0aa35v33secdu8lqacg4yzq90yct4vnq6344ysnq5",
          "Faucet Rainbow" to "nexatest:tp7dyqth44f923ygxe0ctnr34merlavh28u5ghnunj0yscdw65qqqunpd9hxymmhqwqssxcu",
          "Faucet Pitcher" to "nexatest:tpwphf3xyrx8lfpvdvl508xay7c9l086p0rt4lc247vypvqd4yqqqurfw33ksetjq7x5s0ey",
          "Faucet Fountain" to "nexatest:tr9kl987585p8awv0gvtg8j9gg4qnszaauyh4g6s3dzvlxud3qqqqqqpcqwde9c8a77sthpex5attps92g2qgw3lw3snk6cdxuvgwlelekdh2yr3",
          "Faucet Waterfall" to "nexatest:tqhfuj7kj686suq40rgph45yc8eqltwy5xfvzryf8d9h92xnwuqqqampw3jhyenpd3kqj82e3wkc",
          "Faucet Rain" to "nexatest:tzvxz8k9vxa93qml5cvjzamm3nv9mxntjzrdtv3hsd27kpy39cqqqwcuus65afe7",
        )
        val am = AssetManager()
        try
        {
            for ((name, id) in assets)
            {
                val gid = GroupId(id)
                try { assetManagerStorage().deleteAssetFile(nftFileName(gid)) } catch (_: Exception) {}  // load it, not the cached one
                val td = getAssetTokenInfo(gid, { ec }, null)  // what AssetManager.getTokenDesc does
                assertEquals(name, td.name)
                assertTrue(td.documentMatchesGenesis(), "$name: its genesis does not commit to its document")
                val zip = assertNotNull(am.getNftFile(td, gid, { ec }), "$name: no NFT data file")
                val nft = try { nftData(zip.second) } finally { zip.second.close() }
                assertEquals(name, nft?.title, "$name: the wrong NFT data file")
                println("$name: loaded from ${zip.first}")
                // What invoking it uses (each field from its info.json, else its token description document) ...
                val ai = org.nexa.assets.AssetInfo(gid).also { it.nft = nft; it.tokenInfo = td }
                println("$name: appuri ${ai.appUri} appconnect ${ai.appConnect}")
                assertNotNull(ai.appUri, "$name: no appuri")
                if (name in setOf("Nexa Faucet", "Faucet Hydrant", "Faucet Rainbow")) assertNotNull(ai.appConnect, "$name: no appconnect")
                // ... survives the asset cache (.ai files: see AssetManager.storeAssetInfo and loadAssetInfo)
                val js = kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true }
                val cached = js.decodeFromString(org.nexa.assets.AssetInfo.serializer(), js.encodeToString(org.nexa.assets.AssetInfo.serializer(), ai))
                assertEquals(ai.appUri, cached.appUri, "$name: the cache loses appuri")
                assertEquals(ai.appConnect, cached.appConnect, "$name: the cache loses appconnect")
                assetManagerStorage().deleteAssetFile(nftFileName(gid))
            }
        }
        finally { ec.close("test done") }
    }

    /** As the app loads them: token info from full nodes over P2P first (AssetInfo.load passes chain.net) */
    @Test
    fun everyFaucetTestAssetLoadsViaP2p()
    {
        if (System.getenv("NEXA_TESTNET_TESTS") != "1") return
        val cm = GetCnxnMgr(ChainSelector.NEXATESTNET, "nftp2p", true)
        var waited = 0
        while ((cm.p2pCnxns.count { it.supportsTokenInfo() } < 1) && (waited < 60)) { Thread.sleep(1000); waited++ }
        println("P2P nodes supporting token info: ${cm.p2pCnxns.count { it.supportsTokenInfo() }}")
        val ec = ElectrumClient(ChainSelector.NEXATESTNET, "testnet-electrum.nexa.org", 30001, useSSL = false, connectTimeoutMs = 10000)
        val am = AssetManager()
        val problems = mutableListOf<String>()
        try
        {
            for (id in listOf(
              "nexatest:tz93edglvpvp3uwsnwne7ppdz74awu4328tg2wksm5uyrlsvp5qqqenpw43k2aqavauuz7c",
              "nexatest:tpknt6rk7trtarh5evzad7f0akfuqgnqd99gqm0mvzagvgrykcqqqfcwg626hlqmkjmpk7w0aa35v33secdu8lqacg4yzq90yct4vnq6344ysnq5",
              "nexatest:tp7dyqth44f923ygxe0ctnr34merlavh28u5ghnunj0yscdw65qqqunpd9hxymmhqwqssxcu",
              "nexatest:tpwphf3xyrx8lfpvdvl508xay7c9l086p0rt4lc247vypvqd4yqqqurfw33ksetjq7x5s0ey",
              "nexatest:tr9kl987585p8awv0gvtg8j9gg4qnszaauyh4g6s3dzvlxud3qqqqqqpcqwde9c8a77sthpex5attps92g2qgw3lw3snk6cdxuvgwlelekdh2yr3",
              "nexatest:tqhfuj7kj686suq40rgph45yc8eqltwy5xfvzryf8d9h92xnwuqqqampw3jhyenpd3kqj82e3wkc",
              "nexatest:tzvxz8k9vxa93qml5cvjzamm3nv9mxntjzrdtv3hsd27kpy39cqqqwcuus65afe7"))
            {
                val gid = GroupId(id)
                try { assetManagerStorage().deleteAssetFile(nftFileName(gid)) } catch (_: Exception) {}
                val td = getAssetTokenInfo(gid, { ec }, cm)
                val gi = td.genesisInfo
                println("P2P ${td.name}: doc ${gi?.document_url} hash ${gi?.document_hash} tddHash ${td.tddHash?.toHex()} matches ${td.documentMatchesGenesis()} nftId ${td.nftId}")
                val zip = am.getNftFile(td, gid, { ec })
                println("P2P ${td.name}: NFT file ${zip?.first}")
                if (zip == null) problems.add("${td.name}") else zip.second.close()
                assetManagerStorage().deleteAssetFile(nftFileName(gid))
            }
        }
        finally { ec.close("test done") }
        assertTrue(problems.isEmpty(), "no NFT file via P2P: $problems")
    }

    /** Electrum is down, but the fountain's subgroup id is its NFT file's hash, and full nodes know where its document is, so it loads */
    @Test
    fun theNftFileIsUsedWithoutElectrum()
    {
        if (System.getenv("NEXA_TESTNET_TESTS") != "1") return
        val gid = GroupId("nexatest:tr9kl987585p8awv0gvtg8j9gg4qnszaauyh4g6s3dzvlxud3qqqqqqpcqwde9c8a77sthpex5attps92g2qgw3lw3snk6cdxuvgwlelekdh2yr3")
        val chain = connectBlockchain(ChainSelector.NEXATESTNET)
        var waited = 0
        while ((chain.net.p2pCnxns.count { it.supportsTokenInfo() } < 1) && (waited < 60)) { Thread.sleep(1000); waited++ }
        val files = listOf(nftFileName(gid), gid.toHex() + ".td", gid.parentGroup().toHex() + ".td")
        fun clean() { for (f in files) try { assetManagerStorage().deleteAssetFile(f) } catch (_: Exception) {} }
        clean()
        try
        {
            val ai = org.nexa.assets.AssetInfo(gid)
            ai.load(chain, AssetManager(), { throw ElectrumRequestTimeout() })
            assertEquals("Faucet Fountain", ai.nft?.title)
            assertNotNull(ai.iconImage, "no picture")
        }
        finally { clean() }
    }

    /** Many subgroups (e.g. a collection of NFTs) share their parent group's description: it is looked up once for all of them */
    @Test
    fun aParentGroupIsLookedUpOnceForItsSubgroups()
    {
        if (System.getenv("NEXA_TESTNET_TESTS") != "1") return
        val parent = GroupId("nexatest:tqv4uy2wg3sdzlsjdyzysp77tcx38yqfx6qujpkj5200hx6rqyqqqy55rj9yf")  // testnet NexaWarriors
        val chain = connectBlockchain(ChainSelector.NEXATESTNET)
        val ec = ElectrumClient(ChainSelector.NEXATESTNET, "testnet-electrum.nexa.org", 30001, useSSL = false, connectTimeoutMs = 10000)
        val am = AssetManager()
        try
        {
            try { assetManagerStorage().deleteAssetFile(parent.toHex() + ".td") } catch (_: Exception) {}  // not from the disk cache
            val results = java.util.Collections.synchronizedList(mutableListOf<org.nexa.libnexakotlin.TokenDesc>())
            val start = System.currentTimeMillis()
            val threads = (1..8).map { kotlin.concurrent.thread { results.add(am.parentTokenDesc(chain, parent, { ec })) } }
            threads.forEach { it.join() }
            val firstMs = System.currentTimeMillis() - start
            assertEquals(8, results.size)
            assertTrue(results.all { it.name == results[0].name } && !results[0].name.isNullOrBlank())
            assertEquals(8, results.map { System.identityHashCode(it) }.toSet().size, "each caller gets its own copy")
            // Now it is known: no lookup at all
            val t = System.currentTimeMillis()
            assertEquals(results[0].name, am.parentTokenDesc(chain, parent, { ec }).name)
            val againMs = System.currentTimeMillis() - t
            println("parent ${results[0].name}: 8 at once in $firstMs ms, then $againMs ms")
            assertTrue(againMs < 200, "the second lookup took $againMs ms")
        }
        finally { ec.close("test done") }
    }
}
