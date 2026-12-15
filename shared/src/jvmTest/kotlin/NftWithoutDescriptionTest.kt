import org.nexa.assets.AssetInfo
import org.nexa.assets.AssetLoadState
import org.nexa.assets.AssetManager
import org.nexa.assets.assetManagerStorage
import org.nexa.assets.nftFileName
import org.nexa.libnexakotlin.*
import java.io.File
import kotlin.test.*

/** An NFT's or SFT's file (zip) is used even if its token description document or its icon does not load */
class NftWithoutDescriptionTest
{
    init { initializeLibNexa() }

    private val zip = listOf("exampleNft", "../exampleNft").map { File(it) }.first { it.isDirectory }
        .listFiles()!!.first { it.name.startsWith("trvpkvv9") }.readBytes()  // its card is a JPEG
    private val noElectrum: () -> ElectrumClient = { throw ElectrumRequestTimeout() }

    private fun withCachedNft(seed: Int, zipBytes: ByteArray = zip, test: (GroupId, AssetManager) -> Unit)
    {
        val gid = GroupId(ChainSelector.NEXAREGTEST, ByteArray(64) { (it + seed).toByte() })
        val am = AssetManager()
        am.storeAssetFile(nftFileName(gid), zipBytes)
        try { test(gid, am) }
        finally
        {
            for (f in listOf(nftFileName(gid), gid.toHex() + ".td")) try { assetManagerStorage().deleteAssetFile(f) } catch (_: Exception) {}
        }
    }

    /** A cached description, which says where the document is and what the icon is */
    private fun describe(am: AssetManager, gid: GroupId, docUrl: String, icon: String)
    {
        val tgi = TokenGenesisInfo(null, docUrl, 1, "Token", "TKN", gid.toHex(), "", "")
        am.storeTokenDesc(gid, TokenDesc("TKN", name = "Token", icon = icon, genesisInfo = tgi, pubkey = byteArrayOf(1, 2, 3)))
    }

    @Test
    fun nftIsShownWithoutAnyDescription() = withCachedNft(1) { gid, am ->
        val ai = AssetInfo(gid)
        ai.load(connectBlockchain(ChainSelector.NEXAREGTEST), am, noElectrum)  // does not throw: to be retried
        assertNotNull(ai.nft)
        assertNotNull(ai.iconImage)
        assertEquals(AssetLoadState.UNLOADED, ai.loadState, "its description must still be loaded later")
    }

    @Test
    fun nftLoadsDespiteABadIcon()
    {
        for ((i, icon) in listOf("http://[bad", "http://127.0.0.1:1/icon.png", "/icon.png").withIndex()) withCachedNft(20 + i) { gid, am ->
            describe(am, gid, "http://127.0.0.1:1/token.json", icon)
            val ai = AssetInfo(gid)
            ai.load(connectBlockchain(ChainSelector.NEXAREGTEST), am, noElectrum)
            assertNotNull(ai.iconImage, icon)
            assertEquals(AssetLoadState.COMPLETED, ai.loadState, icon)
        }
    }

    @Test
    fun nftLoadsDespiteABadDocumentUrl()
    {
        for ((i, url) in listOf("", "http://[bad", "token.json").withIndex()) withCachedNft(40 + i) { gid, am ->
            describe(am, gid, url, "/icon.png")
            val ai = AssetInfo(gid)
            ai.load(connectBlockchain(ChainSelector.NEXAREGTEST), am, noElectrum)
            assertNotNull(ai.iconImage, url)
            assertEquals(AssetLoadState.COMPLETED, ai.loadState, url)
        }
    }

    @Test
    fun aDamagedCachedFileIsDeletedToBeFetchedAgain() = withCachedNft(60, ByteArray(500) { 7 }) { gid, am ->
        val ai = AssetInfo(gid)
        ai.load(connectBlockchain(ChainSelector.NEXAREGTEST), am, noElectrum)
        assertNull(ai.iconImage)
        assertFails { am.loadAssetFile(nftFileName(gid)) }
    }

    /** Nothing is cached but the parent group's description: the file is found where that says, and proven by the subgroup id */
    @Test
    fun nftIsFetchedFromTheParentsSite()
    {
        val parent = GroupId(ChainSelector.NEXAREGTEST, ByteArray(32) { (it + 80).toByte() })
        val gid = GroupId(ChainSelector.NEXAREGTEST, parent.toByteArray() + libnexa.hash256(zip))
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/raw/") { x ->
            requests.add(x.requestURI.path)
            x.sendResponseHeaders(200, zip.size.toLong())
            x.responseBody.use { it.write(zip) }
        }
        server.start()
        val am = AssetManager()
        try
        {
            describe(am, parent, "http://127.0.0.1:${server.address.port}/token.json", "/icon.png")
            val ai = AssetInfo(gid)
            ai.load(connectBlockchain(ChainSelector.NEXAREGTEST), am, noElectrum)
            assertEquals(listOf("/raw/" + gid.toStringNoPrefix()), requests.toList())
            assertNotNull(ai.iconImage)
            assertEquals(AssetLoadState.UNLOADED, ai.loadState)
        }
        finally
        {
            server.stop(0)
            for (f in listOf(nftFileName(gid), gid.toHex() + ".td", parent.toHex() + ".td")) try { assetManagerStorage().deleteAssetFile(f) } catch (_: Exception) {}
        }
    }

    /** Subgroup data of 32 bytes or more: its first 32 are looked up as an NFT file's hash.  They may be something else, so
     * until a file turns up, the asset shows what its description says. */
    @Test
    fun longerSubgroupsAreCheckedForAnNft()
    {
        val icon = java.io.ByteArrayOutputStream().also {
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it)
        }.toByteArray()
        val parent = GroupId(ChainSelector.NEXAREGTEST, ByteArray(32) { (it + 90).toByte() })
        val extra = ByteArray(8) { 5 }
        val nft = parent.subgroup(libnexa.hash256(zip) + extra)
        val sft = parent.subgroup(ByteArray(32) { 9 } + extra)
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { x ->
            requests.add(x.requestURI.path)
            val reply = when (x.requestURI.path)
            {
                "/raw/" + parent.subgroup(libnexa.hash256(zip)).toStringNoPrefix() -> zip  // without the extra data
                "/icon.png" -> icon
                else -> null
            }
            x.sendResponseHeaders(if (reply != null) 200 else 404, reply?.size?.toLong() ?: -1)
            x.responseBody.use { if (reply != null) it.write(reply) }
        }
        server.start()
        val am = AssetManager()
        val chain = connectBlockchain(ChainSelector.NEXAREGTEST)
        try
        {
            for (gid in listOf(nft, sft)) describe(am, gid, "http://127.0.0.1:${server.address.port}/token.json", "/icon.png")

            val n = AssetInfo(nft)
            n.load(chain, am, noElectrum)
            assertNotNull(n.nft)
            assertEquals(AssetLoadState.COMPLETED, n.loadState)

            val s = AssetInfo(sft)
            s.load(chain, am, noElectrum)
            assertTrue("/raw/" + parent.subgroup(ByteArray(32) { 9 }).toStringNoPrefix() in requests, "its file was not looked for")
            assertNull(s.nft)
            assertEquals("Token", s.name)
            assertNotNull(s.iconImage, "its description's icon is not shown")
            assertEquals(AssetLoadState.UNLOADED, s.loadState, "its file must be looked for again later")
        }
        finally
        {
            server.stop(0)
            for (gid in listOf(nft, sft)) for (f in listOf(nftFileName(gid), gid.toHex() + ".td")) try { assetManagerStorage().deleteAssetFile(f) } catch (_: Exception) {}
        }
    }

    /** Several threads (UI, asset loader, jobs) may start tracking a stored asset at once */
    @Test
    fun anAssetIsOnlyTrackedOnce()
    {
        val am = AssetManager()
        for (i in 0 until 50)
        {
            val gid = GroupId(ChainSelector.NEXAREGTEST, ByteArray(32) { (it + i + 100).toByte() })
            am.storeAssetInfo(AssetInfo(gid).also { it.name = "stored"; it.loadState = AssetLoadState.COMPLETED })
            try
            {
                val start = java.util.concurrent.CountDownLatch(1)
                val got = java.util.Collections.synchronizedList(mutableListOf<AssetInfo>())
                val threads = (1..8).map { kotlin.concurrent.thread { start.await(); got.add(am.track(gid)) } }
                start.countDown()
                threads.forEach { it.join() }
                assertEquals(8, got.size)
                assertTrue(got.all { it === am.assets[gid] }, "a thread got an asset object that the manager does not have")
            }
            finally { try { assetManagerStorage().deleteAssetFile(gid.toStringNoPrefix() + ".ai") } catch (_: Exception) {} }
        }
    }
}
