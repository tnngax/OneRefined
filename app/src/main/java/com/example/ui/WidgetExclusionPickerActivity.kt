package com.example.ui

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.Bundle
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.Filter
import android.widget.Filterable
import android.widget.SectionIndexer
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.apppickerview.widget.AbsAdapter
import androidx.apppickerview.widget.AppPickerView
import androidx.core.view.MenuProvider
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.example.R
import com.example.data.SettingsRepository
import com.example.databinding.ActivityWidgetExclusionPickerBinding
import dev.oneuiproject.oneui.ktx.configureImmBottomPadding
import dev.oneuiproject.oneui.ktx.hideSoftInputOnScroll
import dev.oneuiproject.oneui.layout.ToolbarLayout
import dev.oneuiproject.oneui.utils.SearchHighlighter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale

class WidgetExclusionPickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWidgetExclusionPickerBinding
    private lateinit var repository: SettingsRepository
    private lateinit var searchHighlighter: SearchHighlighter

    private val selectedPackages = linkedSetOf<String>()
    private var allPackages: List<String> = emptyList()
    private var labelByPackage: Map<String, String> = emptyMap()
    private var currentQuery: String = ""
    private var isPickerInitialized: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        DarkModeUtils.applySavedNightMode(this)
        super.onCreate(savedInstanceState)

        repository = SettingsRepository(applicationContext)
        searchHighlighter = SearchHighlighter(this)
        selectedPackages.addAll(repository.loadConfig().homeWidgetUnblurPackages)

        binding = ActivityWidgetExclusionPickerBinding.inflate(layoutInflater).apply {
            setContentView(root)
            toolbarLayout.isExpandable = false
            toolbarLayout.setExpanded(false, false)
            toolbarLayout.setTitle(getString(R.string.home_widget_unblur_title))
            toolbarLayout.setSubtitle(null)
            toolbarLayout.showNavigationButtonAsBack = true
        }
        setupToolbarMenu()
        loadAndBindWidgetApps()
    }

    private fun setupToolbarMenu() {
        addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menuInflater.inflate(R.menu.menu_widget_picker, menu)
                    syncMenuState(menu)
                }

                override fun onPrepareMenu(menu: Menu) {
                    syncMenuState(menu)
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                    return when (menuItem.itemId) {
                        R.id.action_search_widget_apps -> {
                            startPickerSearchMode()
                            true
                        }
                        R.id.action_clear_widget_exclusions -> {
                            clearAllSelections()
                            true
                        }
                        else -> false
                    }
                }
            },
            this,
            Lifecycle.State.RESUMED,
        )
    }

    private fun syncMenuState(menu: Menu) {
        menu.findItem(R.id.action_search_widget_apps)?.isVisible = isPickerInitialized && allPackages.isNotEmpty()
        menu.findItem(R.id.action_clear_widget_exclusions)?.let { clearItem ->
            clearItem.isVisible = isPickerInitialized && allPackages.isNotEmpty()
            clearItem.isEnabled = selectedPackages.isNotEmpty()
        }
    }

    private fun startPickerSearchMode() {
        if (!isPickerInitialized || allPackages.isEmpty()) return
        binding.toolbarLayout.startSearchMode(
            object : ToolbarLayout.SearchModeListener {
                override fun onQueryTextSubmit(query: String?): Boolean {
                    applySearchFilter(query.orEmpty())
                    return true
                }

                override fun onQueryTextChange(newText: String?): Boolean {
                    applySearchFilter(newText.orEmpty())
                    return true
                }

                override fun onSearchModeToggle(searchView: SearchView, isSearchMode: Boolean) {
                    if (isSearchMode) {
                        searchView.queryHint = getString(R.string.home_widget_unblur_search_hint)
                    } else {
                        applySearchFilter("")
                    }
                }
            },
            ToolbarLayout.SearchModeOnBackBehavior.CLEAR_DISMISS,
        )
    }

    private fun applySearchFilter(query: String) {
        currentQuery = query
        if (!isPickerInitialized) return
        binding.appPickerView.setSearchFilter(query) { count ->
            binding.emptyWidgetApps.isVisible = count == 0
            binding.appPickerView.isVisible = count > 0
        }
    }

    private fun loadAndBindWidgetApps() {
        binding.loadingWidgetApps.isVisible = true
        binding.appPickerView.isVisible = false
        binding.emptyWidgetApps.isVisible = false

        val appContext = applicationContext
        lifecycleScope.launch {
            val loaded = loadWidgetApps(appContext)
            allPackages = loaded.map { it.packageName }
            labelByPackage = loaded.associate { it.packageName to it.label }

            binding.loadingWidgetApps.isVisible = false
            if (loaded.isEmpty()) {
                binding.emptyWidgetApps.isVisible = true
                invalidateOptionsMenu()
                return@launch
            }

            bindAppPickerView(loaded)
            isPickerInitialized = true
            binding.appPickerView.isVisible = true
            invalidateOptionsMenu()
        }
    }

    private fun bindAppPickerView(items: List<AppPickerView.AppLabelInfo>) {
        val packages = items.map { it.packageName }
        binding.appPickerView.apply {
            setAppPickerView(
                AppPickerView.TYPE_LIST_CHECKBOX_WITH_ALL_APPS,
                packages,
                AppPickerView.ORDER_ASCENDING_IGNORE_CASE,
                items,
            )
            (adapter as? AbsAdapter)?.let { baseAdapter ->
                adapter = WidgetSectionAdapter(this, baseAdapter) { packageName ->
                    labelByPackage[packageName]
                }
            }
            seslSetFillBottomEnabled(true)
            seslSetLastRoundedCorner(true)
            seslSetFastScrollerEnabled(true)
            seslSetGoToTopEnabled(true)
            seslSetSmoothScrollEnabled(true)
            seslSetIndexTipEnabled(false)
            hideSoftInputOnScroll()
            configureImmBottomPadding(binding.toolbarLayout)
        }
        binding.appPickerView.setOnBindListener { holder, _, packageName ->
            if (packageName == AppPickerView.KEY_APP_SEPARATOR) return@setOnBindListener
            val cb = holder.checkBox ?: return@setOnBindListener
            cb.setOnCheckedChangeListener(null)

            if (packageName == AppPickerView.ALL_APPS_STRING) {
                holder.appLabel?.setText(R.string.home_widget_unblur_all_apps)
                cb.isChecked = allPackages.isNotEmpty() && selectedPackages.containsAll(allPackages)
                cb.setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) {
                        selectedPackages.addAll(allPackages)
                    } else {
                        selectedPackages.clear()
                    }
                    persistSelections()
                    binding.appPickerView.post {
                        binding.appPickerView.adapter?.notifyDataSetChanged()
                    }
                }
                holder.item?.setOnClickListener { cb.toggle() }
                return@setOnBindListener
            }

            val rawLabel = labelByPackage[packageName] ?: holder.appLabel?.text?.toString().orEmpty()
            holder.appLabel?.text = if (currentQuery.isNotBlank()) {
                searchHighlighter(rawLabel, currentQuery)
            } else {
                rawLabel
            }
            cb.isChecked = selectedPackages.contains(packageName)
            cb.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) {
                    selectedPackages.add(packageName)
                } else {
                    selectedPackages.remove(packageName)
                }
                persistSelections()
                // Refresh only row 0 ("All apps") when unfiltered so the tapped checkbox animates smoothly.
                binding.appPickerView.post {
                    if (currentQuery.isBlank() && (binding.appPickerView.adapter?.itemCount ?: 0) > 0) {
                        binding.appPickerView.adapter?.notifyItemChanged(0)
                    }
                }
            }
            holder.item?.setOnClickListener { cb.toggle() }
        }
    }

    private fun clearAllSelections() {
        if (selectedPackages.isEmpty()) return
        selectedPackages.clear()
        persistSelections()
        if (isPickerInitialized) {
            binding.appPickerView.adapter?.notifyDataSetChanged()
        }
    }

    private fun persistSelections() {
        val normalized = selectedPackages.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()
        val updated = repository.loadConfig().copy(homeWidgetUnblurPackages = normalized)
        repository.saveConfig(updated)
        invalidateOptionsMenu()
    }

    private suspend fun loadWidgetApps(context: Context): List<AppPickerView.AppLabelInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val pm = context.packageManager
                val awm = AppWidgetManager.getInstance(context)
                val providers = awm.installedProviders.orEmpty()
                val byPkg = LinkedHashMap<String, AppPickerView.AppLabelInfo>()
                for (info in providers) {
                    val pkg = info.provider?.packageName ?: continue
                    if (byPkg.containsKey(pkg)) continue
                    val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
                    val label = appInfo?.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
                    byPkg[pkg] = createWidgetAppLabelInfo(pkg, label)
                }
                byPkg.values.sortedBy { it.label.lowercase() }
            }.getOrDefault(emptyList())
        }

    internal class SectionIndexData(
        val sections: Array<String>,
        val sectionToPosition: IntArray,
        val positionToSection: IntArray,
    )

    private class WidgetSectionAdapter(
        private val pickerView: AppPickerView,
        private val delegate: AbsAdapter,
        private val labelLookup: (String) -> String?,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>(), SectionIndexer, Filterable {

        private var sectionIndex = SectionIndexData(emptyArray(), IntArray(0), IntArray(0))

        private val observer = object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() {
                rebuildSections()
                notifyDataSetChanged()
            }

            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) {
                rebuildSections()
                notifyItemRangeChanged(positionStart, itemCount)
            }

            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) {
                rebuildSections()
                notifyItemRangeChanged(positionStart, itemCount, payload)
            }

            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                rebuildSections()
                notifyItemRangeInserted(positionStart, itemCount)
            }

            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) {
                rebuildSections()
                notifyItemRangeRemoved(positionStart, itemCount)
            }

            override fun onItemRangeMoved(fromPosition: Int, toPosition: Int, itemCount: Int) {
                rebuildSections()
                notifyItemMoved(fromPosition, toPosition)
            }
        }

        init {
            setHasStableIds(delegate.hasStableIds())
            rebuildSections()
            delegate.registerAdapterDataObserver(observer)
        }

        private fun rebuildSections() {
            val count = delegate.itemCount
            val labels = ArrayList<String?>(count)
            for (pos in 0 until count) {
                val info = pickerView.getAppLabelInfo(pos)
                if (info == null ||
                    info.packageName == AppPickerView.ALL_APPS_STRING ||
                    info.packageName == AppPickerView.KEY_APP_SEPARATOR ||
                    info.isSeparator
                ) {
                    labels.add(null)
                } else {
                    val label = info.label.takeIf { it.isNotBlank() } ?: labelLookup(info.packageName).orEmpty()
                    labels.add(label)
                }
            }
            sectionIndex = buildSectionIndex(labels)
        }

        override fun getItemCount(): Int = delegate.itemCount

        override fun getItemViewType(position: Int): Int = delegate.getItemViewType(position)

        override fun getItemId(position: Int): Long = delegate.getItemId(position)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            delegate.onCreateViewHolder(parent, viewType)

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            delegate.onBindViewHolder(holder, position)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            delegate.onBindViewHolder(holder, position, payloads)
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            delegate.onViewRecycled(holder)
        }

        override fun onFailedToRecycleView(holder: RecyclerView.ViewHolder): Boolean =
            delegate.onFailedToRecycleView(holder)

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            delegate.onViewAttachedToWindow(holder)
        }

        override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
            delegate.onViewDetachedFromWindow(holder)
        }

        override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
            delegate.onAttachedToRecyclerView(recyclerView)
        }

        override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
            runCatching { delegate.unregisterAdapterDataObserver(observer) }
            delegate.onDetachedFromRecyclerView(recyclerView)
        }

        override fun getFilter(): Filter = delegate.filter

        override fun getSections(): Array<Any> = Array(sectionIndex.sections.size) { sectionIndex.sections[it] }

        override fun getPositionForSection(sectionIndex: Int): Int {
            val positions = this.sectionIndex.sectionToPosition
            if (positions.isEmpty()) return 0
            return positions[sectionIndex.coerceIn(0, positions.lastIndex)]
        }

        override fun getSectionForPosition(position: Int): Int {
            val map = this.sectionIndex.positionToSection
            if (map.isEmpty()) return 0
            return map[position.coerceIn(0, map.lastIndex)]
        }
    }

    companion object {
        // AppLabelInfo constructor is (packageName, label, activityName); empty activityName uses One UI's icon tray loader.
        internal fun createWidgetAppLabelInfo(packageName: String, label: String): AppPickerView.AppLabelInfo =
            AppPickerView.AppLabelInfo(packageName, label, "")

        internal fun resolveSectionLabel(rawLabel: String): String {
            var idx = 0
            val len = rawLabel.length
            while (idx < len) {
                val cp = rawLabel.codePointAt(idx)
                val type = Character.getType(cp)
                if (!Character.isWhitespace(cp) &&
                    type != Character.FORMAT.toInt() &&
                    type != Character.CONTROL.toInt()
                ) {
                    val chStr = String(Character.toChars(cp))
                    if (!Character.isLetter(cp)) {
                        return "#"
                    }
                    val upper = chStr.uppercase(Locale.getDefault())
                    if (upper == "Đ") return "Đ"
                    val nfd = Normalizer.normalize(upper, Normalizer.Form.NFD)
                    val kept = StringBuilder(nfd.length)
                    for (i in 0 until nfd.length) {
                        val c = nfd[i]
                        val cType = Character.getType(c.code)
                        if (cType != Character.NON_SPACING_MARK.toInt() ||
                            c == '\u0302' || // circumflex: Â, Ê, Ô
                            c == '\u0306' || // breve: Ă
                            c == '\u031B'    // horn: Ơ, Ư
                        ) {
                            kept.append(c)
                        }
                    }
                    val result = Normalizer.normalize(kept.toString(), Normalizer.Form.NFC)
                    return result.ifEmpty { "#" }
                }
                idx += Character.charCount(cp)
            }
            return "#"
        }

        internal fun buildSectionIndex(labelsByPosition: List<String?>): SectionIndexData {
            val count = labelsByPosition.size
            if (count == 0) {
                return SectionIndexData(emptyArray(), IntArray(0), IntArray(0))
            }
            val sections = ArrayList<String>()
            val sectionPositions = ArrayList<Int>()
            val seen = HashMap<String, Int>()
            val posToSection = IntArray(count)
            var hasHeaderBeforeFirstSection = false

            for (pos in 0 until count) {
                val label = labelsByPosition[pos]
                if (label == null) {
                    if (sections.isEmpty()) {
                        hasHeaderBeforeFirstSection = true
                        posToSection[pos] = 0
                    } else {
                        posToSection[pos] = (sections.size - 1).coerceAtLeast(0)
                    }
                    continue
                }
                val sec = resolveSectionLabel(label)
                val existingIdx = seen[sec]
                val secIdx = if (existingIdx != null) {
                    existingIdx
                } else {
                    val newIdx = sections.size
                    sections.add(sec)
                    // Keep index 0 pinned at row 0 when "All apps" precedes the first section.
                    sectionPositions.add(if (newIdx == 0 && hasHeaderBeforeFirstSection) 0 else pos)
                    seen[sec] = newIdx
                    newIdx
                }
                posToSection[pos] = secIdx
            }

            if (sections.isEmpty()) {
                return SectionIndexData(emptyArray(), IntArray(0), IntArray(0))
            }
            return SectionIndexData(
                sections = sections.toTypedArray(),
                sectionToPosition = sectionPositions.toIntArray(),
                positionToSection = posToSection,
            )
        }
    }
}
