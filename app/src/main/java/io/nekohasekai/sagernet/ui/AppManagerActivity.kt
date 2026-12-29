package io.nekohasekai.sagernet.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.TextUtils
import android.util.LruCache
import android.util.SparseBooleanArray
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Filter
import android.widget.Filterable
import androidx.annotation.UiThread
import androidx.core.util.contains
import androidx.core.util.set
import androidx.core.view.ViewCompat
import androidx.core.widget.addTextChangedListener
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.simplecityapps.recyclerview_fastscroll.views.FastScrollRecyclerView
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.databinding.LayoutAppsBinding
import io.nekohasekai.sagernet.databinding.LayoutAppsItemBinding
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.crossFadeFrom
import io.nekohasekai.sagernet.utils.PackageCache
import io.nekohasekai.sagernet.widget.ListListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.utils.NGUtil
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

class AppManagerActivity : ThemedActivity() {
    companion object {
        @SuppressLint("StaticFieldLeak")
        private var instance: AppManagerActivity? = null
        private const val SWITCH = "switch"
        private const val SAVE_DEBOUNCE_MS = 300L
        private const val FALLBACK_DRAWABLE_KB = 64
        private const val MIN_ICON_CACHE_KB = 2048
        private const val MAX_ICON_CACHE_KB = 8192

        private val cachedApps
            get() = run {
                PackageCache.awaitLoadSync()
                PackageCache.installedPackages.toMutableMap().apply {
                    remove(BuildConfig.APPLICATION_ID)
                }
            }
    }

    private class ProxiedApp(
        private val pm: PackageManager,
        private val appInfo: ApplicationInfo,
        val packageName: String,
    ) {
        val name: CharSequence = appInfo.loadLabel(pm) // cached for sorting
        val uid get() = appInfo.uid
        val sys get() = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0

        fun loadIcon(): Drawable = appInfo.loadIcon(pm)
    }

    private val iconCache: LruCache<String, Drawable> by lazy {
        val cacheSizeKb = (Runtime.getRuntime().maxMemory() / 1024L / 16L)
            .toInt()
            .coerceIn(MIN_ICON_CACHE_KB, MAX_ICON_CACHE_KB)
        object : LruCache<String, Drawable>(cacheSizeKb) {
            override fun sizeOf(key: String, value: Drawable): Int {
                val bitmapKb = (value as? BitmapDrawable)?.bitmap?.allocationByteCount?.div(1024)
                return (bitmapKb ?: FALLBACK_DRAWABLE_KB).coerceAtLeast(1)
            }
        }
    }

    private inner class AppViewHolder(val binding: LayoutAppsItemBinding) : RecyclerView.ViewHolder(
        binding.root
    ),
        View.OnClickListener {
        private lateinit var item: ProxiedApp
        private var iconJob: Job? = null
        private var boundPackageName: String? = null

        init {
            binding.root.setOnClickListener(this)
        }

        fun bind(app: ProxiedApp) {
            item = app
            boundPackageName = app.packageName
            binding.itemicon.tag = app.packageName
            iconJob?.cancel()
            iconJob = null

            val cachedIcon = iconCache.get(app.packageName)
            if (cachedIcon != null) {
                binding.itemicon.setImageDrawable(cachedIcon)
            } else {
                binding.itemicon.setImageDrawable(null)
                val targetPackage = app.packageName
                iconJob = lifecycleScope.launch {
                    val loaded = withContext(Dispatchers.IO) {
                        runCatching { app.loadIcon() }.getOrNull()
                    }
                    if (loaded != null) {
                        iconCache.put(targetPackage, loaded)
                        if (boundPackageName == targetPackage && binding.itemicon.tag == targetPackage) {
                            binding.itemicon.setImageDrawable(loaded)
                        }
                    }
                }
            }

            binding.title.text = app.name
            binding.desc.text = "${app.packageName} (${app.uid})"
            binding.itemcheck.isChecked = isProxiedApp(app)
        }

        fun cancelIconLoad() {
            iconJob?.cancel()
            iconJob = null
            boundPackageName = null
            binding.itemicon.tag = null
        }

        fun handlePayload(payloads: List<String>) {
            if (payloads.contains(SWITCH)) binding.itemcheck.isChecked = isProxiedApp(item)
        }

        override fun onClick(v: View?) {
            val targetUid = item.uid
            if (isProxiedApp(item)) proxiedUids.delete(targetUid) else proxiedUids[targetUid] = true
            scheduleSaveIndividual()
            appsAdapter.notifyUidChanged(targetUid)
        }
    }

    private inner class AppsAdapter : RecyclerView.Adapter<AppViewHolder>(),
        Filterable,
        FastScrollRecyclerView.SectionedAdapter {
        var filteredApps: List<ProxiedApp> = emptyList()
        private var filteredCheckedStates: BooleanArray = BooleanArray(0)

        fun notifyUidChanged(targetUid: Int) {
            for (index in filteredApps.indices) {
                if (filteredApps[index].uid == targetUid) {
                    val checked = isProxiedApp(filteredApps[index])
                    if (index < filteredCheckedStates.size) {
                        filteredCheckedStates[index] = checked
                    }
                    notifyItemChanged(index, SWITCH)
                }
            }
        }

        fun syncAllCheckedStates() {
            for (index in filteredApps.indices) {
                val checked = isProxiedApp(filteredApps[index])
                if (index >= filteredCheckedStates.size || filteredCheckedStates[index] != checked) {
                    if (index < filteredCheckedStates.size) {
                        filteredCheckedStates[index] = checked
                    }
                    notifyItemChanged(index, SWITCH)
                }
            }
        }

        suspend fun reload(selectedSnapshot: Set<Int>) {
            PackageCache.reload()
            apps = cachedApps.mapNotNull { (packageName, packageInfo) ->
                coroutineContext[Job]!!.ensureActive()
                packageInfo.applicationInfo?.let { ProxiedApp(packageManager, it, packageName) }
            }.sortedWith(compareBy({ it.uid !in selectedSnapshot }, { it.name.toString() }))
        }

        override fun onBindViewHolder(holder: AppViewHolder, position: Int) =
            holder.bind(filteredApps[position])

        override fun onBindViewHolder(holder: AppViewHolder, position: Int, payloads: List<Any>) {
            if (payloads.isNotEmpty()) {
                @Suppress("UNCHECKED_CAST") holder.handlePayload(payloads as List<String>)
                return
            }

            onBindViewHolder(holder, position)
        }

        override fun onViewRecycled(holder: AppViewHolder) {
            holder.cancelIconLoad()
            super.onViewRecycled(holder)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppViewHolder =
            AppViewHolder(LayoutAppsItemBinding.inflate(layoutInflater, parent, false))

        override fun getItemCount(): Int = filteredApps.size

        private val filterImpl = object : Filter() {
            override fun performFiltering(constraint: CharSequence) = FilterResults().apply {
                val source = apps
                var result = if (constraint.isEmpty()) source else source.filter {
                    it.name.contains(constraint, true) || it.packageName.contains(
                        constraint, true
                    ) || it.uid.toString().contains(constraint)
                }
                if (!sysApps) result = result.filter { !it.sys }
                count = result.size
                values = result
            }

            override fun publishResults(constraint: CharSequence, results: FilterResults) {
                @Suppress("UNCHECKED_CAST")
                val newList = (results.values as? List<ProxiedApp>) ?: emptyList()
                val oldList = filteredApps
                val oldChecked = filteredCheckedStates
                val newChecked = BooleanArray(newList.size) { idx -> isProxiedApp(newList[idx]) }
                val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                    override fun getOldListSize(): Int = oldList.size
                    override fun getNewListSize(): Int = newList.size
                    override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                        oldList[oldItemPosition].packageName == newList[newItemPosition].packageName

                    override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                        val oldItem = oldList[oldItemPosition]
                        val newItem = newList[newItemPosition]
                        return oldItem.uid == newItem.uid &&
                            oldItem.name == newItem.name &&
                            oldChecked[oldItemPosition] == newChecked[newItemPosition]
                    }

                    override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? {
                        val oldItem = oldList[oldItemPosition]
                        val newItem = newList[newItemPosition]
                        return if (oldItem.uid == newItem.uid && oldItem.name == newItem.name) {
                            SWITCH
                        } else {
                            null
                        }
                    }
                })
                filteredApps = newList
                filteredCheckedStates = newChecked
                diff.dispatchUpdatesTo(this@AppsAdapter)
            }
        }

        override fun getFilter(): Filter = filterImpl

        override fun getSectionName(position: Int): String {
            return filteredApps[position].name.firstOrNull()?.toString() ?: ""
        }
    }

    private val loading by lazy { findViewById<View>(R.id.loading) }

    private lateinit var binding: LayoutAppsBinding
    private val proxiedUids = SparseBooleanArray()
    private var loader: Job? = null
    private var saveJob: Job? = null
    private val saveGeneration = AtomicLong(0L)
    private val persistedGeneration = AtomicLong(0L)
    private val saveLock = Any()

    @Volatile
    private var apps = emptyList<ProxiedApp>()
    private val appsAdapter = AppsAdapter()

    private fun snapshotSelectedUids(): Set<Int> {
        val selected = HashSet<Int>(proxiedUids.size())
        for (i in 0 until proxiedUids.size()) {
            if (proxiedUids.valueAt(i)) {
                selected.add(proxiedUids.keyAt(i))
            }
        }
        return selected
    }

    private fun buildIndividualString(selectedUids: Set<Int> = snapshotSelectedUids()): String {
        return apps.asSequence()
            .filter { it.uid in selectedUids }
            .joinToString("\n") { it.packageName }
    }

    private fun scheduleSaveIndividual() {
        val targetGen = saveGeneration.incrementAndGet()
        saveJob?.cancel()
        saveJob = lifecycleScope.launch {
            delay(SAVE_DEBOUNCE_MS)
            if (saveGeneration.get() != targetGen) return@launch
            val payload = buildIndividualString()
            withContext(Dispatchers.IO) {
                synchronized(saveLock) {
                    if (saveGeneration.get() == targetGen) {
                        DataStore.individual = payload
                        persistedGeneration.set(targetGen)
                    }
                }
            }
        }
    }

    private fun flushPendingSaveSync() {
        saveJob?.cancel()
        saveJob = null
        if (persistedGeneration.get() >= saveGeneration.get()) return
        val targetGen = saveGeneration.incrementAndGet()
        val payload = buildIndividualString()
        synchronized(saveLock) {
            if (saveGeneration.get() == targetGen) {
                DataStore.individual = payload
                persistedGeneration.set(targetGen)
            }
        }
    }

    private fun initProxiedUids(str: String = DataStore.individual) {
        proxiedUids.clear()
        val cached = cachedApps
        for (line in str.lineSequence()) {
            val app = cached[line] ?: continue
            val uid = app.applicationInfo?.uid ?: continue
            proxiedUids[uid] = true
        }
    }

    private fun isProxiedApp(app: ProxiedApp) = proxiedUids[app.uid]

    @UiThread
    private fun loadApps() {
        loader?.cancel()
        val selectedSnapshot = snapshotSelectedUids()
        loader = lifecycleScope.launch {
            loading.crossFadeFrom(binding.list)
            val adapter = binding.list.adapter as AppsAdapter
            withContext(Dispatchers.IO) { adapter.reload(selectedSnapshot) }
            adapter.filter.filter(binding.search.text?.toString() ?: "")
            if (apps.isEmpty()) {
                binding.list.visibility = View.GONE
                binding.appPlaceholder.root.crossFadeFrom(loading)
            } else {
                binding.list.crossFadeFrom(loading)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = LayoutAppsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.appPlaceholder.openSettings.setOnClickListener {
            val intent =
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.fromParts("package", packageName, null)
                }
            startActivity(intent)
        }

        setSupportActionBar(binding.toolbar)
        supportActionBar?.apply {
            setTitle(R.string.proxied_apps)
            setDisplayHomeAsUpEnabled(true)
            setHomeAsUpIndicator(R.drawable.ic_navigation_close)
        }

        if (!DataStore.proxyApps) {
            DataStore.proxyApps = true
        }

        binding.bypassGroup.check(if (DataStore.bypass) R.id.appProxyModeBypass else R.id.appProxyModeOn)
        binding.bypassGroup.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.appProxyModeDisable -> {
                    flushPendingSaveSync()
                    DataStore.proxyApps = false
                    finish()
                }

                R.id.appProxyModeOn -> DataStore.bypass = false
                R.id.appProxyModeBypass -> DataStore.bypass = true
            }
        }
        binding.autoSelectProxyApps.setOnClickListener { selectProxyApp() }

        initProxiedUids()
        binding.list.layoutManager = LinearLayoutManager(this, RecyclerView.VERTICAL, false)
        binding.list.itemAnimator = DefaultItemAnimator()
        binding.list.adapter = appsAdapter

        ViewCompat.setOnApplyWindowInsetsListener(binding.root, ListListener)

        binding.search.addTextChangedListener {
            appsAdapter.filter.filter(it?.toString() ?: "")
        }

        binding.showSystemApps.isChecked = sysApps
        binding.showSystemApps.setOnCheckedChangeListener { _, isChecked ->
            sysApps = isChecked
            appsAdapter.filter.filter(binding.search.text?.toString() ?: "")
        }

        instance = this
        loadApps()
    }

    @Volatile
    private var sysApps = true

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.per_app_proxy_menu, menu)
        return true
    }

    private fun persistAndResortOnSelectionBulkChange() {
        saveJob?.cancel()
        val targetGen = saveGeneration.incrementAndGet()
        val selectedSnapshot = snapshotSelectedUids()
        val currentApps = apps
        val payload = buildIndividualString(selectedSnapshot)

        saveJob = lifecycleScope.launch {
            val sorted = withContext(Dispatchers.IO) {
                synchronized(saveLock) {
                    if (saveGeneration.get() == targetGen) {
                        DataStore.individual = payload
                        persistedGeneration.set(targetGen)
                    }
                }
                currentApps.sortedWith(compareBy({ it.uid !in selectedSnapshot }, { it.name.toString() }))
            }
            if (saveGeneration.get() == targetGen) {
                apps = sorted
                appsAdapter.filter.filter(binding.search.text?.toString() ?: "")
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_invert_selections -> {
                val proxiedUidsOld = proxiedUids.clone()
                for (app in apps) {
                    if (proxiedUidsOld.contains(app.uid)) {
                        proxiedUids.delete(app.uid)
                    } else {
                        proxiedUids[app.uid] = true
                    }
                }
                persistAndResortOnSelectionBulkChange()
                return true
            }

            R.id.action_clear_selections -> {
                proxiedUids.clear()
                persistAndResortOnSelectionBulkChange()
                return true
            }

            R.id.action_export_clipboard -> {
                flushPendingSaveSync()
                val success =
                    SagerNet.trySetPrimaryClip("${DataStore.bypass}\n${DataStore.individual}")
                Snackbar.make(
                    binding.list,
                    if (success) R.string.action_export_msg else R.string.action_export_err,
                    Snackbar.LENGTH_LONG
                ).show()
                return true
            }

            R.id.action_import_clipboard -> {
                val proxiedAppString =
                    SagerNet.clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                if (!proxiedAppString.isNullOrEmpty()) {
                    val i = proxiedAppString.indexOf('\n')
                    try {
                        val (enabled, importedApps) = if (i < 0) {
                            proxiedAppString to ""
                        } else proxiedAppString.substring(
                            0, i
                        ) to proxiedAppString.substring(i + 1)
                        saveJob?.cancel()
                        saveJob = null
                        val targetGen = saveGeneration.incrementAndGet()
                        binding.bypassGroup.check(if (enabled.toBoolean()) R.id.appProxyModeBypass else R.id.appProxyModeOn)
                        synchronized(saveLock) {
                            if (saveGeneration.get() == targetGen) {
                                DataStore.individual = importedApps
                                persistedGeneration.set(targetGen)
                            }
                        }
                        Snackbar.make(
                            binding.list, R.string.action_import_msg, Snackbar.LENGTH_LONG
                        ).show()
                        initProxiedUids(importedApps)
                        appsAdapter.syncAllCheckedStates()
                        return true
                    } catch (_: IllegalArgumentException) {
                    }
                }
                Snackbar.make(binding.list, R.string.action_import_err, Snackbar.LENGTH_LONG).show()
            }
        }
        return super.onOptionsItemSelected(item)
    }

    private fun selectProxyApp() {
        MaterialAlertDialogBuilder(this).setTitle(R.string.confirm)
            .setMessage(R.string.auto_select_proxy_apps_message)
            .setPositiveButton(R.string.yes) { _, _ ->
                try {
                    val needProxyAppsList = getAutoProxyApps("")
                    val bypass = DataStore.bypass
                    proxiedUids.clear()
                    for (app in cachedApps) {
                        val needProxy =
                            needProxyAppsList.contains(app.key) || (app.value.applicationInfo?.uid
                                ?: 0) == 1000
                        if (needProxy) {
                            if (!bypass) {
                                app.value.applicationInfo?.apply {
                                    proxiedUids[uid] = true
                                }
                            }
                        } else {
                            if (bypass) {
                                app.value.applicationInfo?.apply {
                                    proxiedUids[uid] = true
                                }
                            }
                        }
                    }
                    persistAndResortOnSelectionBulkChange()
                } catch (e: Exception) {
                    Logs.e(e)
                }
            }
            .setNegativeButton(R.string.no, null)
            .show()
    }

    private fun getAutoProxyApps(content: String): List<String> {
        var list = listOf<String>()
        try {
            val proxyApps = if (TextUtils.isEmpty(content)) {
                NGUtil.readTextFromAssets(app, "proxy_packagename.txt")
            } else {
                content
            }
            if (!TextUtils.isEmpty(proxyApps)) {
                list = proxyApps.split("\n")
            }
        } catch (_: Exception) {
        }
        return list
    }

    override fun supportNavigateUpTo(upIntent: Intent) =
        super.supportNavigateUpTo(upIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP))

    override fun onKeyUp(keyCode: Int, event: KeyEvent?) = if (keyCode == KeyEvent.KEYCODE_MENU) {
        if (binding.toolbar.isOverflowMenuShowing) binding.toolbar.hideOverflowMenu() else binding.toolbar.showOverflowMenu()
    } else super.onKeyUp(keyCode, event)

    override fun onPause() {
        flushPendingSaveSync()
        super.onPause()
    }

    override fun onStop() {
        flushPendingSaveSync()
        super.onStop()
    }

    override fun onDestroy() {
        flushPendingSaveSync()
        instance = null
        loader?.cancel()
        iconCache.evictAll()
        super.onDestroy()
    }
}
