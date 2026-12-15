import kotlinx.cinterop.*
import platform.posix.*
import org.nexa.libnexakotlin.GetLog

private val LogIt = GetLog("BU.wally.fdLeak")

@OptIn(ExperimentalForeignApi::class)
actual object LeakAssertions {
    private var lastCount = -1

    /** Logs the open file descriptor count, and a breakdown by kind, after each test. ktor-network's native
     * selector uses select(), which aborts the whole test process once any fd reaches FD_SETSIZE (1024), so
     * a slow fd leak across the suite crashes whichever test happens to open a socket after the limit. */
    actual fun assertNoLeaks(tag: String) {
        val kinds = mutableMapOf<String, Int>()
        var count = 0
        var maxFd = -1
        val top = getdtablesize()
        memScoped {
            val st = alloc<stat>()
            for (fd in 0 until top) {
                if (fcntl(fd, F_GETFD) == -1) continue
                count++
                maxFd = fd
                val kind = if (fstat(fd, st.ptr) != 0) "unknown" else when (st.st_mode.toInt() and S_IFMT) {
                    S_IFSOCK -> "socket"
                    S_IFIFO -> "pipe"
                    S_IFREG -> {
                        val buf = allocArray<ByteVar>(PATH_MAX)
                        if (fcntl(fd, F_GETPATH, buf) != -1) "file:" + buf.toKString().substringAfterLast('/') else "file"
                    }
                    S_IFCHR -> "chr"
                    S_IFDIR -> "dir"
                    else -> "other(${st.st_mode})"
                }
                kinds[kind] = (kinds[kind] ?: 0) + 1
            }
        }
        val delta = if (lastCount < 0) 0 else count - lastCount
        lastCount = count
        val cats = mutableMapOf<String, Int>()
        for ((k, v) in kinds) {
            // Group files by name with digits stripped, so per-test unique names (e.g. account_123.db) aggregate
            val c = k.replace(Regex("[0-9]+"), "#")
            cats[c] = (cats[c] ?: 0) + v
        }
        val breakdown = cats.entries.sortedByDescending { it.value }.take(12).joinToString { "${it.key}=${it.value}" }
        LogIt.info("FD census after $tag: open=$count (delta $delta) maxFd=$maxFd: $breakdown")
    }
}
