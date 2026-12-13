package jp.linkserver.glyphvisualizer

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Test

class AppLoggerTest {
    @Test fun concurrentTimestampsKeepTheOriginalLocalFormatAndMilliseconds() {
        val timestamps = LongArray(16) { 1_795_632_401_002L + it * 90_125_137L }
        val legacy = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val expected = timestamps.map { legacy.format(Date(it)) }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val writers = (0..1).map { worker ->
                pool.submit {
                    repeat(1_000) {
                        val index = worker * 8 + it % 8
                        assertEquals(expected[index], AppLogger.formatTimestamp(timestamps[index]))
                    }
                }
            }
            writers.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}
