package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.bg.proto.TestInstance
import io.nekohasekai.sagernet.database.GroupManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ui.LogcatStreamReader
import io.nekohasekai.sagernet.ui.PingBadgeStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PerformanceListsLogcatUnitTest {

    @Test
    fun pingBadgeClassifiesThreeTiersAtExactBoundaries() {
        assertEquals(PingBadgeStyle.PingTier.GOOD, PingBadgeStyle.classify(0))
        assertEquals(PingBadgeStyle.PingTier.GOOD, PingBadgeStyle.classify(42))
        assertEquals(PingBadgeStyle.PingTier.GOOD, PingBadgeStyle.classify(149))

        assertEquals(PingBadgeStyle.PingTier.MEDIUM, PingBadgeStyle.classify(150))
        assertEquals(PingBadgeStyle.PingTier.MEDIUM, PingBadgeStyle.classify(275))
        assertEquals(PingBadgeStyle.PingTier.MEDIUM, PingBadgeStyle.classify(400))

        assertEquals(PingBadgeStyle.PingTier.SLOW, PingBadgeStyle.classify(401))
        assertEquals(PingBadgeStyle.PingTier.SLOW, PingBadgeStyle.classify(1500))
    }

    @Test
    fun pingBadgePassesWcagAAOnLightAndDarkThemes() {
        val lightSurface = 0xFFFFFFFF.toInt()
        val darkCardSurface = 0xFF2B2B2B.toInt()
        val darkMaterialSurface = 0xFF1E1E1E.toInt()

        for (tier in PingBadgeStyle.PingTier.values()) {
            val light = PingBadgeStyle.colorsForTier(tier, isNightMode = false)
            val lightPillContrast = PingBadgeStyle.contrastRatio(light.textColor, light.backgroundColor)
            val lightSurfaceContrast = PingBadgeStyle.contrastRatio(light.textColor, lightSurface)
            assertTrue(
                "Light $tier pill contrast $lightPillContrast must be >= 4.5",
                lightPillContrast >= 4.5,
            )
            assertTrue(
                "Light $tier surface contrast $lightSurfaceContrast must be >= 4.5",
                lightSurfaceContrast >= 4.5,
            )

            val dark = PingBadgeStyle.colorsForTier(tier, isNightMode = true)
            val darkPillContrast = PingBadgeStyle.contrastRatio(dark.textColor, dark.backgroundColor)
            val darkCardContrast = PingBadgeStyle.contrastRatio(dark.textColor, darkCardSurface)
            val darkSurfaceContrast = PingBadgeStyle.contrastRatio(dark.textColor, darkMaterialSurface)
            assertTrue(
                "Dark $tier pill contrast $darkPillContrast must be >= 4.5",
                darkPillContrast >= 4.5,
            )
            assertTrue(
                "Dark $tier card contrast $darkCardContrast must be >= 4.5",
                darkCardContrast >= 4.5,
            )
            assertTrue(
                "Dark $tier surface contrast $darkSurfaceContrast must be >= 4.5",
                darkSurfaceContrast >= 4.5,
            )
        }
    }

    @Test
    fun logcatStreamReaderNeverSplitsMultibyteUtf8AcrossAnyOffset() {
        val tempFile = File.createTempFile("neko_utf8_tail_", ".log")
        try {
            val content = buildString {
                append("INFO[0001] Привет мир 🚀 старт\n")
                append("WARN[0002] 中文警告 🔥 проверка связи\n")
                append("ERROR[0003] Ошибка соединения ⚡ кириллица и emoji 🎉\n")
                append("DEBUG[0004] Конец лога ✅\n")
            }
            val bytes = content.toByteArray(Charsets.UTF_8)
            tempFile.writeBytes(bytes)

            // Test every possible maxBytes offset across multi-byte boundaries (2, 3, and 4 byte UTF-8)
            for (maxBytes in 1L..bytes.size.toLong()) {
                val linesNoDrop = LogcatStreamReader.readTailUtf8Lines(
                    file = tempFile,
                    maxBytes = maxBytes,
                    dropPartialFirstLine = false,
                )
                for (line in linesNoDrop) {
                    assertFalse(
                        "Found U+FFFD at maxBytes=$maxBytes (dropPartialFirstLine=false): ${line.text}",
                        line.text.contains('\uFFFD'),
                    )
                }

                val linesDrop = LogcatStreamReader.readTailUtf8Lines(
                    file = tempFile,
                    maxBytes = maxBytes,
                    dropPartialFirstLine = true,
                )
                for (line in linesDrop) {
                    assertFalse(
                        "Found U+FFFD at maxBytes=$maxBytes (dropPartialFirstLine=true): ${line.text}",
                        line.text.contains('\uFFFD'),
                    )
                }
            }

            // Single huge line without newlines should fall back to UTF-8 aligned offset without corruption
            val singleLine = "INFO[0000] " + "Привет🚀中文".repeat(50)
            tempFile.writeBytes(singleLine.toByteArray(Charsets.UTF_8))
            val singleTail = LogcatStreamReader.readTailUtf8Lines(
                file = tempFile,
                maxBytes = 73L,
                dropPartialFirstLine = true,
            )
            assertEquals(1, singleTail.size)
            assertFalse(singleTail[0].text.contains('\uFFFD'))
            assertTrue(singleTail[0].text.endsWith("Привет🚀中文"))
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun logcatStreamReaderRespectsExactNewlineBoundaryAndMaxLinesAndCancellation() {
        val tempFile = File.createTempFile("neko_lines_", ".log")
        try {
            val allText = (1..20).joinToString("\n") { i -> "INFO[%04d] line-$i".format(i) } + "\n"
            tempFile.writeText(allText, Charsets.UTF_8)

            // Exact boundary right after '\n' keeps the full line
            val tailBytes = "INFO[0020] line-20\n".toByteArray(Charsets.UTF_8).size.toLong()
            val exactLine = LogcatStreamReader.readTailUtf8Lines(
                file = tempFile,
                maxBytes = tailBytes,
                dropPartialFirstLine = true,
            )
            assertEquals(listOf("INFO[0020] line-20"), exactLine.map { it.text })

            // Bounded maxLines retains only the latest N lines
            val bounded = LogcatStreamReader.readTailUtf8Lines(
                file = tempFile,
                maxBytes = 0L,
                maxLines = 5,
            )
            assertEquals(5, bounded.size)
            assertEquals("INFO[0016] line-16", bounded.first().text)
            assertEquals("INFO[0020] line-20", bounded.last().text)

            // Cancellation stops reading early
            var checks = 0
            val cancelled = LogcatStreamReader.readStreamUtf8Lines(
                input = ByteArrayInputStream(allText.toByteArray(Charsets.UTF_8)),
                maxLines = 100,
                isCancelled = { checks++ >= 3 },
            )
            assertEquals(3, cancelled.size)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun logcatLevelDetectionAndFilteringWithStackTraceContinuation() {
        val sample = """
            DEBUG[0001] dial tcp 1.1.1.1:443
            INFO[0002] outbound/vless: connected to сервер
            WARN[0003] dns timeout on upstream
            ERROR[0004] failed to connect: EOF
                at io.nekohasekai.sagernet.bg.Test(Test.kt:42)
            Caused by: java.io.IOException: broken pipe
            plain startup banner
                indented detail under plain banner
        """.trimIndent()

        val parsed = LogcatStreamReader.readStreamUtf8Lines(
            ByteArrayInputStream(sample.toByteArray(Charsets.UTF_8))
        )
        assertEquals(8, parsed.size)
        assertEquals(LogcatStreamReader.LogLevel.DEBUG, parsed[0].level)
        assertEquals(LogcatStreamReader.LogLevel.INFO, parsed[1].level)
        assertEquals(LogcatStreamReader.LogLevel.WARN, parsed[2].level)
        assertEquals(LogcatStreamReader.LogLevel.ERROR, parsed[3].level)
        // Stack trace continuation lines inherit ERROR
        assertEquals(LogcatStreamReader.LogLevel.ERROR, parsed[4].level)
        assertEquals(LogcatStreamReader.LogLevel.ERROR, parsed[5].level)
        // Unprefixed line resets previousLevel so subsequent indented line does not inherit ERROR
        assertEquals(LogcatStreamReader.LogLevel.ALL, parsed[6].level)
        assertEquals(LogcatStreamReader.LogLevel.ALL, parsed[7].level)

        val errorsOnly = LogcatStreamReader.filterLines(parsed, LogcatStreamReader.LogLevel.ERROR, "")
        assertEquals(3, errorsOnly.size)

        val searchUnicode = LogcatStreamReader.filterLines(parsed, LogcatStreamReader.LogLevel.INFO, "СЕРВЕР")
        assertEquals(1, searchUnicode.size)
        assertTrue(searchUnicode[0].text.contains("сервер"))

        val combinedMismatch = LogcatStreamReader.filterLines(parsed, LogcatStreamReader.LogLevel.WARN, "broken pipe")
        assertTrue(combinedMismatch.isEmpty())
    }

    @Test
    fun groupManagerBulkDeleteRearrangesInSingleTransactionAndUpdatesOnlyChangedRows() {
        val db = (1..200).map { i ->
            ProxyEntity(id = i.toLong(), groupId = 7L, userOrder = i.toLong())
        }.toMutableList()

        // Delete 50 profiles scattered across the group
        val toDelete = db.filter { it.id % 4L == 0L }
        assertEquals(50, toDelete.size)

        var transactionCount = 0
        var deleteCalls = 0
        var loadCalls = 0
        var updateCalls = 0
        var updatedRowsTotal = 0

        val deleted = GroupManager.deleteAndRearrangeInTransaction(
            profiles = toDelete,
            runInTransaction = { block ->
                transactionCount++
                block()
            },
            deleteBatch = { batch ->
                deleteCalls++
                val ids = batch.mapTo(HashSet()) { it.id }
                val before = db.size
                db.removeAll { it.id in ids }
                before - db.size
            },
            loadByGroup = { groupId ->
                loadCalls++
                db.filter { it.groupId == groupId }.sortedBy { it.userOrder }
            },
            updateChanged = { changed ->
                updateCalls++
                updatedRowsTotal += changed.size
            },
        )

        assertEquals(50, deleted)
        assertEquals("Bulk delete + rearrange must execute in a single transaction", 1, transactionCount)
        assertEquals("Delete must happen in one batch call", 1, deleteCalls)
        assertEquals("Group must be loaded once, not K times", 1, loadCalls)
        assertEquals("Updated rows must be persisted in one batch call", 1, updateCalls)
        // First 3 rows (ids 1, 2, 3) already had userOrder 1, 2, 3 so only 147 rows needed updating
        assertEquals(147, updatedRowsTotal)
        assertEquals((1L..150L).toList(), db.map { it.userOrder })

        // Rearranging an already-normalized group triggers zero update writes
        var noopUpdateCalls = 0
        GroupManager.rearrangeGroupsInTransaction(
            groupIds = listOf(7L, 7L),
            runInTransaction = { it() },
            loadByGroup = { db.sortedBy { it.userOrder } },
            updateChanged = { noopUpdateCalls++ },
        )
        assertEquals(0, noopUpdateCalls)
    }

    @Test
    fun testInstanceCancellableRunnerCompletesAndClosesBoxOnce() = runBlocking {
        val closeBoxCount = AtomicInteger(0)
        val closeResCount = AtomicInteger(0)
        val ping = TestInstance.runCancellableBoxTest(
            dispatcher = Dispatchers.IO,
            createBox = { "box-ok" },
            startBox = {},
            runTest = { 87 },
            closeBox = { closeBoxCount.incrementAndGet() },
            closeResources = { closeResCount.incrementAndGet() },
        )
        assertEquals(87, ping)
        assertEquals(1, closeBoxCount.get())
        assertEquals(1, closeResCount.get())
    }

    @Test
    fun testInstanceCancellableRunnerClosesBoxExactlyOnceWhenCancelledMidUrlTest() = runBlocking {
        val enteredUrlTest = CompletableDeferred<Unit>()
        val unblocked = CountDownLatch(1)
        val closeBoxCount = AtomicInteger(0)
        val closeResCount = AtomicInteger(0)

        val job = async {
            TestInstance.runCancellableBoxTest(
                dispatcher = Dispatchers.IO,
                createBox = { "box-blocking" },
                startBox = {},
                runTest = {
                    enteredUrlTest.complete(Unit)
                    // Simulate blocking Go Libcore.urlTest that unblocks when box.close() is called
                    unblocked.await(5, TimeUnit.SECONDS)
                    throw IOException("box closed")
                },
                closeBox = {
                    closeBoxCount.incrementAndGet()
                    unblocked.countDown()
                },
                closeResources = { closeResCount.incrementAndGet() },
            )
        }

        enteredUrlTest.await()
        val startNanos = System.nanoTime()
        job.cancel()
        try {
            job.await()
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // Expected
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
        assertTrue("Cancellation must unblock promptly, took ${elapsedMs}ms", elapsedMs < 2000)

        // Wait briefly for async finally cleanup to finish
        delay(100)
        assertEquals("box.close() must be called exactly once", 1, closeBoxCount.get())
        assertEquals("resources must be closed exactly once", 1, closeResCount.get())
    }

    @Test
    fun testInstanceCancellableRunnerNeverLeaksOrDoubleClosesUnderConcurrentCancellationRaces() =
        runBlocking {
            repeat(40) { iter ->
                val createdCount = AtomicInteger(0)
                val closeBoxCount = AtomicInteger(0)
                val unblockLatch = CountDownLatch(1)

                val job = launch {
                    TestInstance.runCancellableBoxTest(
                        dispatcher = Dispatchers.IO,
                        createBox = {
                            if (iter % 3 == 0) delay(5)
                            createdCount.incrementAndGet()
                            "box-$iter"
                        },
                        startBox = {
                            if (iter % 3 == 1) delay(5)
                        },
                        runTest = {
                            unblockLatch.await(2, TimeUnit.SECONDS)
                            42
                        },
                        closeBox = {
                            closeBoxCount.incrementAndGet()
                            unblockLatch.countDown()
                        },
                    )
                }

                delay((iter % 8).toLong())
                job.cancel()
                job.join()
                delay(20)

                val created = createdCount.get()
                val closed = closeBoxCount.get()
                assertTrue(
                    "Iter $iter: closeCount ($closed) must equal createdCount ($created)",
                    closed == created && closed <= 1,
                )
            }
        }

    @Test
    fun testInstanceCancellableRunnerNeverClosesBeforeStartCompletesAndPropagatesError() =
        runBlocking {
            val enteredStart = CompletableDeferred<Unit>()
            val releaseStart = CountDownLatch(1)
            val closedDuringStart = AtomicInteger(0)
            val startFinished = AtomicInteger(0)
            val closeCount = AtomicInteger(0)

            val job = launch {
                TestInstance.runCancellableBoxTest(
                    dispatcher = Dispatchers.IO,
                    createBox = { "box-start-order" },
                    startBox = {
                        enteredStart.complete(Unit)
                        // Simulate non-cancellable blocking native box.start()
                        releaseStart.await(2, TimeUnit.SECONDS)
                        startFinished.set(1)
                    },
                    runTest = { 99 },
                    closeBox = {
                        if (startFinished.get() == 0) {
                            closedDuringStart.incrementAndGet()
                        }
                        closeCount.incrementAndGet()
                    },
                )
            }

            enteredStart.await()
            job.cancel()
            delay(40)
            assertEquals("box.close() must not race while startBox is in progress", 0, closedDuringStart.get())
            releaseStart.countDown()
            job.join()
            delay(40)
            assertEquals("box.close() must run once after startBox returns", 1, closeCount.get())

            // Verify AssertionError / LinkageError propagates instead of hanging
            val errCloseCount = AtomicInteger(0)
            try {
                TestInstance.runCancellableBoxTest(
                    dispatcher = Dispatchers.IO,
                    createBox = { "box-err" },
                    runTest = { throw LinkageError("simulated jni failure") },
                    closeBox = { errCloseCount.incrementAndGet() },
                )
                fail("Expected LinkageError")
            } catch (_: LinkageError) {
                // Expected
            }
            assertEquals(1, errCloseCount.get())
        }
}
