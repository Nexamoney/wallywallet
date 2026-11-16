import org.nexa.assets.MAX_INFLATED_FILE_SIZE
import org.nexa.assets.inflateRfc1951
import java.util.zip.Deflater
import kotlin.test.*

class InflateLimitTest
{
    /** Raw (RFC 1951, no zlib header) deflate of [data], the way zip entries store it */
    private fun deflateRaw(data: ByteArray): ByteArray
    {
        val d = Deflater(Deflater.BEST_COMPRESSION, true)
        d.setInput(data)
        d.finish()
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return out.toByteArray()
    }

    @Test
    fun inflatesWhenTheDeclaredSizeIsRight()
    {
        val data = ByteArray(300000) { (it % 251).toByte() }
        assertContentEquals(data, inflateRfc1951(deflateRaw(data), data.size.toLong()))
        assertContentEquals(byteArrayOf(), inflateRfc1951(deflateRaw(byteArrayOf()), 0))
    }

    @Test
    fun hugeOrNegativeDeclaredSizeIsRejectedWithoutAllocatingIt()
    {
        val small = deflateRaw(ByteArray(100))
        // These used to allocate the declared size: OutOfMemoryError (not an Exception, so nothing caught it) or NegativeArraySizeException
        for (declared in listOf(0x30000000L, 0x7FFFFFF0L, MAX_INFLATED_FILE_SIZE + 1, -1L))
            assertFailsWith<Exception> { inflateRfc1951(small, declared) }
    }

    @Test
    fun dataLargerThanDeclaredIsRejected()
    {
        val bomb = deflateRaw(ByteArray(10 * 1024 * 1024))  // about 10 KB that inflates to 10 MB
        assertFailsWith<Exception> { inflateRfc1951(bomb, 1000) }
        assertFailsWith<Exception> { inflateRfc1951(bomb, 10L * 1024 * 1024 - 1) }
    }

    @Test
    fun dataSmallerThanDeclaredIsRejected()
    {
        assertFailsWith<Exception> { inflateRfc1951(deflateRaw(ByteArray(100)), 101) }
    }
}
