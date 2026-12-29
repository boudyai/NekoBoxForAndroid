package io.nekohasekai.sagernet.ui

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.text.style.ForegroundColorSpan
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.databinding.LayoutLogcatBinding
import io.nekohasekai.sagernet.databinding.LayoutLogcatControlsBinding
import io.nekohasekai.sagernet.ktx.onMainDispatcher
import io.nekohasekai.sagernet.ktx.readableMessage
import io.nekohasekai.sagernet.ktx.runOnIoDispatcher
import io.nekohasekai.sagernet.ktx.snackbar
import io.nekohasekai.sagernet.widget.ListListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import libcore.Libcore
import moe.matsuri.nb4a.utils.SendLog

class LogcatFragment : ToolbarFragment(R.layout.layout_logcat),
    Toolbar.OnMenuItemClickListener {

    companion object {
        private const val SEARCH_DEBOUNCE_MS = 150L
    }

    lateinit var binding: LayoutLogcatBinding
    private var controlsBinding: LayoutLogcatControlsBinding? = null

    private var allLines: List<LogcatStreamReader.LogLine> = emptyList()
    private var selectedLevel: LogcatStreamReader.LogLevel = LogcatStreamReader.LogLevel.ALL
    private var searchQuery: String = ""

    private var loadJob: Job? = null
    private var renderJob: Job? = null

    @SuppressLint("RestrictedApi", "WrongConstant")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        toolbar.setTitle(R.string.menu_log)

        toolbar.inflateMenu(R.menu.logcat_menu)
        toolbar.setOnMenuItemClickListener(this)

        binding = LayoutLogcatBinding.bind(view)

        val rootGroup = binding.root as ViewGroup
        val controls = LayoutLogcatControlsBinding.inflate(layoutInflater, rootGroup, false)
        rootGroup.addView(controls.root, 1)
        controlsBinding = controls

        controls.logcatSearch.addTextChangedListener { editable ->
            val query = editable?.toString() ?: ""
            controls.logcatSearchClear.isVisible = query.isNotEmpty()
            if (searchQuery != query) {
                searchQuery = query
                scheduleRender(debounceMs = SEARCH_DEBOUNCE_MS, scrollToBottom = false)
            }
        }
        controls.logcatSearchClear.setOnClickListener {
            controls.logcatSearch.text?.clear()
        }
        controls.logcatLevelGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull()
            val newLevel = when (checkedId) {
                R.id.chip_level_error -> LogcatStreamReader.LogLevel.ERROR
                R.id.chip_level_warn -> LogcatStreamReader.LogLevel.WARN
                R.id.chip_level_info -> LogcatStreamReader.LogLevel.INFO
                R.id.chip_level_debug -> LogcatStreamReader.LogLevel.DEBUG
                else -> LogcatStreamReader.LogLevel.ALL
            }
            if (selectedLevel != newLevel) {
                selectedLevel = newLevel
                scheduleRender(debounceMs = 0L, scrollToBottom = false)
            }
        }

        if (Build.VERSION.SDK_INT >= 23) {
            binding.textview.breakStrategy = 0 // simple
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.root, ListListener)

        reloadSession()
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        loadJob = null
        renderJob?.cancel()
        renderJob = null
        controlsBinding = null
        super.onDestroyView()
    }

    private fun isNightMode(): Boolean {
        val ctx = context ?: return false
        return (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    private fun reloadSession() {
        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    LogcatStreamReader.readTailUtf8Lines(
                        file = SendLog.nekoLogFile,
                        isCancelled = { !isActive },
                    )
                }.getOrElse { err ->
                    listOf(
                        LogcatStreamReader.LogLine(
                            text = err.stackTraceToString(),
                            level = LogcatStreamReader.LogLevel.ERROR,
                        )
                    )
                }
            }
            allLines = loaded
            scheduleRender(debounceMs = 0L, scrollToBottom = true)
        }
    }

    private fun scheduleRender(debounceMs: Long, scrollToBottom: Boolean) {
        renderJob?.cancel()
        val linesSnapshot = allLines
        val levelSnapshot = selectedLevel
        val querySnapshot = searchQuery
        val nightMode = isNightMode()

        renderJob = viewLifecycleOwner.lifecycleScope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            val spannable = withContext(Dispatchers.Default) {
                val filtered = LogcatStreamReader.filterLines(
                    lines = linesSnapshot,
                    level = levelSnapshot,
                    query = querySnapshot,
                )
                val builder = SpannableStringBuilder()
                for (index in filtered.indices) {
                    if (index % 256 == 0) {
                        coroutineContext.ensureActive()
                    }
                    val entry = filtered[index]
                    val start = builder.length
                    builder.append(entry.text)
                    val end = builder.length
                    if (end > start) {
                        builder.setSpan(
                            ForegroundColorSpan(LogcatStreamReader.levelColor(entry.level, nightMode)),
                            start,
                            end,
                            SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                    if (index < filtered.lastIndex) {
                        builder.append('\n')
                    }
                }
                builder
            }

            binding.textview.text = spannable
            binding.textview.clearFocus()
            if (scrollToBottom) {
                // Wait for TextView layout pass to finish before scrolling to the bottom
                binding.textview.doOnLayout {
                    binding.scroolview.scrollTo(0, binding.textview.height)
                }
            } else {
                binding.scroolview.scrollTo(0, 0)
            }
        }
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_clear_logcat -> {
                loadJob?.cancel()
                renderJob?.cancel()
                runOnIoDispatcher {
                    try {
                        io.nekohasekai.sagernet.SagerNet.ensureCoreInitialized()
                        Libcore.nekoLogClear()
                        Runtime.getRuntime().exec("/system/bin/logcat -c")
                    } catch (e: Exception) {
                        onMainDispatcher {
                            if (isAdded) {
                                snackbar(e.readableMessage).show()
                            }
                        }
                        return@runOnIoDispatcher
                    }
                    onMainDispatcher {
                        if (isAdded && view != null) {
                            allLines = emptyList()
                            binding.textview.text = ""
                        }
                    }
                }
            }

            R.id.action_send_logcat -> {
                val context = requireContext()
                runOnIoDispatcher {
                    SendLog.sendLog(context, "NB4A")
                }
            }

            R.id.action_refresh -> {
                reloadSession()
            }
        }
        return true
    }

}
