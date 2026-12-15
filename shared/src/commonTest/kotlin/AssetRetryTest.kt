import org.nexa.assets.AssetNetworkException
import org.nexa.assets.NftFileUnavailable
import org.nexa.assets.isAssetNetworkFailure
import org.nexa.assets.nftFileRetryMs
import org.nexa.libnexakotlin.CannotLoadException
import org.nexa.libnexakotlin.ChainSelector
import org.nexa.libnexakotlin.ElectrumNoNodesException
import org.nexa.libnexakotlin.ElectrumNotFound
import org.nexa.libnexakotlin.ElectrumRequestTimeout
import org.nexa.libnexakotlin.TokenDataException
import org.nexa.libnexakotlin.TokenGenesisInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which asset load failures are retried soon (on a 30 second timer, or at once on a new connection), and which keep a long backoff */
class AssetRetryTest
{
    private val tgi = TokenGenesisInfo(null, "https://example.com/token.json", 1, "Token", "TKN", "", "", "")

    @Test
    fun networkFailuresAreRetriedSoon()
    {
        assertTrue(isAssetNetworkFailure(ElectrumRequestTimeout()))
        assertTrue(isAssetNetworkFailure(ElectrumNoNodesException(ChainSelector.NEXATESTNET)))
        assertTrue(isAssetNetworkFailure(CannotLoadException("http 503")))
        assertTrue(isAssetNetworkFailure(AssetNetworkException("NFT file not fetched")))
        assertTrue(isAssetNetworkFailure(kotlinx.io.IOException("connection reset")))
        assertTrue(isAssetNetworkFailure(NftFileUnavailable("no place has it")))
        // The token description document could not be downloaded
        assertTrue(isAssetNetworkFailure(TokenDataException(tgi, CannotLoadException("http timeout"))))
        // Wrapped, as getNftFile and loadAttempt do
        assertTrue(isAssetNetworkFailure(AssetNetworkException("wrapped", ElectrumRequestTimeout())))
        assertTrue(isAssetNetworkFailure(Exception("outer", ElectrumRequestTimeout())))
    }

    @Test
    fun otherFailuresKeepTheirBackoff()
    {
        // Possibly for good (no such token): next block or 2 minutes, not every 30 seconds with a warning each time
        assertFalse(isAssetNetworkFailure(ElectrumNotFound("no genesis")))
        // A broken description document will not fix itself
        assertFalse(isAssetNetworkFailure(TokenDataException(tgi, IllegalArgumentException("Unexpected JSON token"))))
        assertFalse(isAssetNetworkFailure(IllegalStateException("bug")))
    }

    @Test
    fun theWaitForAnNftFileGrowsBy30Seconds()
    {
        assertEquals(listOf(30L, 60L, 90L, 120L), (1..4).map { nftFileRetryMs(it)/1000 })
    }
}
