package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.bg.GuardedProcessPool
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import libcore.Libcore
import moe.matsuri.nb4a.net.LocalResolverImpl
import java.util.concurrent.atomic.AtomicBoolean

class TestInstance(profile: ProxyEntity, val link: String, private val timeout: Int) :
    BoxInstance(profile) {

    @Volatile
    private var managedByController = false

    suspend fun doTest(): Int {
        managedByController = true
        return runCancellableBoxTest(
            dispatcher = Dispatchers.IO,
            setupFatalHandler = { onFatal ->
                processes = GuardedProcessPool {
                    Logs.w(it)
                    onFatal(it)
                }
            },
            createBox = {
                init()
                box
            },
            startBox = {
                launch()
                if (processes.processCount > 0) {
                    // wait for plugin start
                    delay(500)
                }
            },
            runTest = { b ->
                Libcore.urlTest(b, link, timeout)
            },
            closeBox = { b ->
                b.close()
            },
            closeResources = {
                super.close()
            },
        )
    }

    override fun closeBox() {
        // When driven by runCancellableBoxTest, box.close() is exclusively owned by its
        // single-close guard so it is never closed twice or leaked across cancellation races.
        if (!managedByController) {
            super.closeBox()
        }
    }

    override fun buildConfig() {
        config = buildConfig(profile, true)
    }

    override suspend fun loadConfig() {
        // don't call destroyAllJsi here
        io.nekohasekai.sagernet.SagerNet.ensureCoreInitialized()
        if (BuildConfig.DEBUG) Logs.d(config.config)
        box = Libcore.newSingBoxInstance(config.config, LocalResolverImpl)
    }

    companion object {
        @OptIn(DelicateCoroutinesApi::class)
        internal suspend fun <B> runCancellableBoxTest(
            dispatcher: CoroutineDispatcher = Dispatchers.IO,
            setupFatalHandler: ((Throwable) -> Unit) -> Unit = {},
            createBox: suspend () -> B,
            startBox: suspend (B) -> Unit = {},
            runTest: suspend (B) -> Int,
            closeBox: (B) -> Unit,
            closeResources: () -> Unit = {},
        ): Int {
            val lock = Any()
            val cancelled = AtomicBoolean(false)
            var boxInstance: B? = null
            var boxStarted = false
            var boxClosed = false
            var resourcesClosed = false

            fun takeBoxToClose(): B? = synchronized(lock) {
                val b = boxInstance
                if (b != null && !boxClosed) {
                    boxClosed = true
                    b
                } else {
                    null
                }
            }

            fun closeBoxOnce() {
                takeBoxToClose()?.let { target ->
                    runCatching { closeBox(target) }
                }
            }

            fun closeResourcesOnce() {
                val shouldCloseRes = synchronized(lock) {
                    if (!resourcesClosed) {
                        resourcesClosed = true
                        true
                    } else {
                        false
                    }
                }
                if (shouldCloseRes) {
                    runCatching { closeResources() }
                }
            }

            return suspendCancellableCoroutine { c ->
                fun safeResume(result: Result<Int>) {
                    if (c.isActive) {
                        try {
                            c.resumeWith(result)
                        } catch (_: IllegalStateException) {
                        }
                    }
                }

                val workerJob = GlobalScope.launch(dispatcher, start = CoroutineStart.LAZY) {
                    try {
                        if (cancelled.get()) throw CancellationException("Cancelled before init")
                        val created = createBox()
                        val closeImmediately = synchronized(lock) {
                            boxInstance = created
                            if (cancelled.get() && !boxClosed) {
                                boxClosed = true
                                true
                            } else {
                                false
                            }
                        }
                        if (closeImmediately) {
                            runCatching { closeBox(created) }
                            throw CancellationException("Cancelled during init")
                        }
                        ensureActive()
                        if (cancelled.get()) throw CancellationException("Cancelled before start")
                        startBox(created)
                        val closeAfterStart = synchronized(lock) {
                            boxStarted = true
                            if (cancelled.get() && !boxClosed) {
                                boxClosed = true
                                true
                            } else {
                                false
                            }
                        }
                        if (closeAfterStart) {
                            runCatching { closeBox(created) }
                            throw CancellationException("Cancelled during start")
                        }
                        ensureActive()
                        val ping = runTest(created)
                        safeResume(Result.success(ping))
                    } catch (t: Throwable) {
                        // safeResume is a no-op when externally cancelled, and propagates
                        // internal CancellationException or Error without hanging the caller.
                        safeResume(Result.failure(t))
                    } finally {
                        closeBoxOnce()
                        closeResourcesOnce()
                    }
                }

                fun cancelAndCloseBoxAsync() {
                    val target = synchronized(lock) {
                        cancelled.set(true)
                        val b = boxInstance
                        // Only close asynchronously once startBox() has finished so close()
                        // never races with or precedes box.start(); earlier cancellation is
                        // handled synchronously in the worker coroutine's checks/finally.
                        if (b != null && boxStarted && !boxClosed) {
                            boxClosed = true
                            b
                        } else {
                            null
                        }
                    }
                    workerJob.cancel()
                    if (target != null) {
                        GlobalScope.launch(dispatcher) {
                            runCatching { closeBox(target) }
                        }
                    }
                }

                setupFatalHandler { error ->
                    cancelAndCloseBoxAsync()
                    safeResume(Result.failure(error))
                }

                c.invokeOnCancellation {
                    cancelAndCloseBoxAsync()
                }

                workerJob.start()
            }
        }
    }
}
