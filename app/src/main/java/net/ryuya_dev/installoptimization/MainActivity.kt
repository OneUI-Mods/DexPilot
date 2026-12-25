package net.ryuya_dev.installoptimization

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity() {
    private enum class Action { SINGLE, ALL, PARTIAL, RESUME, AUTO }
    private data class PendingCompile(val action: Action, val packageName: String? = null, val ready: Boolean = false)
    private var pendingCompile: PendingCompile? = null
    private var visibleCount = 0
    private lateinit var resume: MaterialButton
    private val app get() = application as InstallOptimizationApplication
    private var mode = ModeState()
    private var dex = DexScreen()
    private var searchTerms = emptyList<String>()
    private var statusFilter: DexStatus? = null
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: InstalledAppAdapter
    private lateinit var modeSelector: MaterialAutoCompleteTextView
    private lateinit var registrationBoost: MaterialSwitch
    private lateinit var skipThermalStandby: MaterialSwitch
    private lateinit var coalesceSettingsWrites: MaterialSwitch
    private lateinit var cpuSelectors: Map<CpuWorkload, MaterialAutoCompleteTextView>
    private var cpuOptionMaximum = 0
    private lateinit var connectionHint: TextView
    private lateinit var crashGuardStatus: TextView
    private lateinit var resetCrashGuard: MaterialButton
    private lateinit var modeDescription: TextView
    private lateinit var refresh: MaterialButton
    private lateinit var compileAll: MaterialButton
    private lateinit var compilePartialAndUncompiled: MaterialButton
    private lateinit var stop: MaterialButton
    private lateinit var status: TextView
    private lateinit var progress: LinearProgressIndicator

    private val dexFilters: List<DexStatus?> = listOf(null) + DexStatus.entries
    private val modes = InstallMode.entries
    private val modeLabels = listOf(R.string.stock_mode, R.string.fast_mode, R.string.no_precompile_mode, R.string.compile_after_mode)
    private val modeDescriptions = listOf(
        R.string.stock_detail, R.string.fast_detail, R.string.no_precompile_detail, R.string.compile_after_detail,
    )
    private val cpuViews = mapOf(
        CpuWorkload.INSTALL to (R.id.cpu_install_layout to R.id.cpu_install),
        CpuWorkload.AFTER_INSTALL to (R.id.cpu_after_layout to R.id.cpu_after),
        CpuWorkload.BATCH to (R.id.cpu_batch_layout to R.id.cpu_batch),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingCompile = Action.entries.firstOrNull { it.name == savedInstanceState?.getString("pending_action") }
            ?.let { PendingCompile(it, savedInstanceState?.getString("pending_package"),
                savedInstanceState?.getBoolean("pending_ready") == true) }
        setContentView(R.layout.activity_main)
        insertMaterialYouCard(findViewById(R.id.license_documents))
        findViewById<android.view.View>(R.id.license_documents).setOnClickListener { LicenseDocuments.show(this) }
        val light = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.screen)) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        modeSelector = findViewById(R.id.mode_selector)
        modeSelector.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, modeLabels.map(::getString)))
        modeDescription = findViewById(R.id.mode_description)
        registrationBoost = findViewById(R.id.registration_boost)
        registrationBoost.setOnCheckedChangeListener { _, checked ->
            if (checked != mode.registrationBoost) app.selectRegistrationBoost(checked)
        }
        skipThermalStandby = findViewById(R.id.skip_thermal_standby)
        skipThermalStandby.setOnCheckedChangeListener { _, checked ->
            if (checked != mode.skipThermalStandby) app.selectSkipThermalStandby(checked)
        }
        coalesceSettingsWrites = findViewById(R.id.coalesce_settings_writes)
        coalesceSettingsWrites.setOnCheckedChangeListener { _, checked ->
            if (checked != mode.coalesceSettingsWrites) app.selectCoalesceSettingsWrites(checked)
        }
        cpuSelectors = cpuViews.mapValues { (workload, ids) ->
            findViewById<MaterialAutoCompleteTextView>(ids.second).apply {
                setOnItemClickListener { _, _, position, _ -> app.selectCpuCores(workload, position) }
            }
        }
        connectionHint = findViewById(R.id.framework_status)
        crashGuardStatus = findViewById(R.id.crash_guard_status)
        resetCrashGuard = findViewById<MaterialButton>(R.id.reset_crash_guard).apply {
            setOnClickListener { app.resetCrashGuard() }
        }
        refresh = findViewById(R.id.reload_apps)
        compileAll = findViewById(R.id.compile_all)
        compilePartialAndUncompiled = findViewById(R.id.compile_partial_uncompiled)
        stop = findViewById(R.id.cancel_compile)
        status = findViewById(R.id.apps_status)
        progress = findViewById(R.id.compile_progress)
        adapter = InstalledAppAdapter { packageName ->
            if (!mode.saving) withNotificationPermission(Action.SINGLE, packageName)
        }

        modeSelector.setOnItemClickListener { _, _, position, _ ->
            val selection = modes[position]
            if (selection == InstallMode.COMPILE_AFTER) {
                withNotificationPermission(Action.AUTO)
            } else {
                app.selectMode(selection)
            }
        }
        recycler = findViewById<RecyclerView>(R.id.installed_apps).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
        }
        findViewById<TextInputEditText>(R.id.app_search).apply {
            searchTerms = appSearchTerms(text)
            doAfterTextChanged { text ->
                searchTerms = appSearchTerms(text)
                renderApps(resetScroll = true)
            }
            setOnEditorActionListener { view, action, _ ->
                if (action != EditorInfo.IME_ACTION_SEARCH) {
                    false
                } else {
                    WindowCompat.getInsetsController(window, view).hide(WindowInsetsCompat.Type.ime())
                    view.clearFocus()
                    true
                }
            }
        }
        statusFilter = DexStatus.entries.firstOrNull { it.name == savedInstanceState?.getString("dex_filter") }
        findViewById<MaterialAutoCompleteTextView>(R.id.app_status_filter).apply {
            val labels = dexFilters.map { getString(it?.displayLabel ?: R.string.filter_all_apps) }
            setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_list_item_1, labels))
            setText(getString(statusFilter?.displayLabel ?: R.string.filter_all_apps), false)
            setOnItemClickListener { _, _, position, _ ->
                statusFilter = dexFilters[position]
                renderApps(resetScroll = true)
            }
        }
        refresh.setOnClickListener { if (!mode.saving) app.dexopt.refresh() }
        compileAll.setOnClickListener {
            if (!mode.saving) withNotificationPermission(Action.ALL)
        }
        compilePartialAndUncompiled.setOnClickListener {
            if (!mode.saving) withNotificationPermission(Action.PARTIAL)
        }
        resume = findViewById(R.id.resume_compile)
        resume.setOnClickListener { if (!mode.saving) withNotificationPermission(Action.RESUME) }
        stop.setOnClickListener {
            app.dexopt.stopAfterCurrent()
            it.isEnabled = false
        }

        val modePanel = findViewById<View>(R.id.mode_panel)
        val appsPanel = findViewById<View>(R.id.apps_panel)
        fun show(position: Int) {
            modePanel.isVisible = position == 0
            appsPanel.isVisible = position == 1
            if (position == 1) app.dexopt.ensureLoaded()
        }
        val tabs = findViewById<TabLayout>(R.id.tabs)
        tabs.addTab(tabs.newTab().setText(R.string.tab_mode))
        tabs.addTab(tabs.newTab().setText(R.string.tab_apps))
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = show(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
        val initialTab = savedInstanceState?.getInt("tab", 0)
            ?: if (intent.getBooleanExtra(CompileNotificationService.SHOW_APPS, false)) 1 else 0
        tabs.selectTab(tabs.getTabAt(initialTab))
        show(initialTab)

        app.mode.observe(this) {
            val controlsChanged = mode.saving != it.saving
            mode = it
            renderMode()
            if (controlsChanged) renderControls()
            dispatchPending()
        }
        app.dexopt.state.observe(this) {
            val previous = dex
            dex = it
            if (previous.busy != it.busy) renderMode()
            if (previous.apps !== it.apps) renderApps() else {
                if (previous.busy != it.busy || previous.rootReady != it.rootReady ||
                    previous.remaining !== it.remaining || !it.loaded
                ) renderControls()
                renderProgress()
            }
            dispatchPending()
        }
    }

    override fun onResume() {
        super.onResume()
        app.refreshCrashGuard()
        if (pendingCompile != null &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            pendingCompile = pendingCompile?.copy(ready = true)
            dispatchPending()
        }
    }

    private fun withNotificationPermission(action: Action, packageName: String? = null) {
        val granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        pendingCompile = PendingCompile(action, packageName, granted)
        if (granted) dispatchPending()
        else requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERMISSION_REQUEST)
    }

    private fun dispatchPending() {
        val pending = pendingCompile?.takeIf { it.ready } ?: return
        if (mode.saving || mode.crashGuardResetting) return
        if (pending.action == Action.AUTO) {
            if (mode.framework == null) return
        } else if (!dex.loaded || dex.busy) return
        pendingCompile = null
        when (pending.action) {
            Action.AUTO -> app.selectMode(InstallMode.COMPILE_AFTER)
            Action.SINGLE -> pending.packageName?.let(app.dexopt::compileApp)
            Action.ALL -> app.dexopt.compileAll()
            Action.PARTIAL -> app.dexopt.compilePartialAndUncompiled()
            Action.RESUME -> app.dexopt.resumeCompilation()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATION_PERMISSION_REQUEST) {
            // 通知を許可しない場合も既存の手動操作は続行する。
            pendingCompile = pendingCompile?.copy(ready = true)
            dispatchPending()
        }
    }

    private companion object {
        const val NOTIFICATION_PERMISSION_REQUEST = 3201
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab", findViewById<TabLayout>(R.id.tabs).selectedTabPosition)
        outState.putString("dex_filter", statusFilter?.name)
        pendingCompile?.let {
            outState.putString("pending_action", it.action.name)
            outState.putString("pending_package", it.packageName)
            outState.putBoolean("pending_ready", it.ready)
        }
        super.onSaveInstanceState(outState)
    }

    private fun renderMode() {
        // メーカー名による制限は設けず、Xposed 接続状態とフレームワーク側の契約一致で動作する
        val connected = mode.framework != null && !mode.saving && !mode.crashGuardResetting
        val modeIndex = mode.selection.ordinal
        modeSelector.setText(getString(modeLabels[modeIndex]), false)
        modeDescription.setText(modeDescriptions[modeIndex])
        findViewById<View>(R.id.mode_selector_layout).isEnabled = connected
        modeSelector.isEnabled = connected
        registrationBoost.isChecked = mode.registrationBoost
        registrationBoost.isEnabled = connected
        skipThermalStandby.isChecked = mode.skipThermalStandby
        skipThermalStandby.isEnabled = connected
        coalesceSettingsWrites.isChecked = mode.coalesceSettingsWrites
        coalesceSettingsWrites.isEnabled = connected
        renderCpuOptions(connected && !dex.busy)
        connectionHint.text = when {
            mode.saving -> getString(R.string.applying_mode)
            mode.cpuIssue == CpuIssue.ROOT_REQUIRED -> getString(R.string.cpu_root_required)
            mode.cpuIssue == CpuIssue.RESETPROP_MISSING -> getString(R.string.cpu_resetprop_missing)
            mode.cpuIssue == CpuIssue.SCOPE_REQUIRED -> getString(R.string.vector_required)
            mode.cpuIssue == CpuIssue.APPLY_FAILED -> getString(R.string.cpu_apply_failed)
            mode.error -> getString(R.string.mode_error)
            mode.framework == null -> getString(R.string.vector_required)
            else -> getString(R.string.vector_connected, mode.framework)
        }
        resetCrashGuard.isEnabled = connected
        crashGuardStatus.text = when {
            mode.framework == null -> getString(R.string.crash_guard_status_waiting)
            mode.crashGuardResetError -> getString(R.string.crash_guard_reset_failed)
            else -> when (val guard = mode.crashGuardStatus) {
                is SystemServerCrashGuard.ReportedStatus.Blocked ->
                    getString(R.string.crash_guard_status_blocked, guard.failures)
                SystemServerCrashGuard.ReportedStatus.RESET_PENDING ->
                    getString(R.string.crash_guard_status_reset_pending)
                SystemServerCrashGuard.ReportedStatus.Healthy ->
                    getString(R.string.crash_guard_status_normal)
                SystemServerCrashGuard.ReportedStatus.UNKNOWN ->
                    getString(R.string.crash_guard_status_unknown)
            }
        }
    }

    private fun renderCpuOptions(enabled: Boolean) {
        val maximum = maxOf(mode.cpu.maximum, mode.cpu.limits.values.maxOrNull() ?: 0)
        if (cpuOptionMaximum != maximum) {
            cpuOptionMaximum = maximum
            val labels = (0..maximum).map(::cpuLabel)
            cpuSelectors.values.forEach {
                it.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, labels))
            }
        }
        cpuSelectors.forEach { (workload, selector) ->
            findViewById<View>(cpuViews.getValue(workload).first).isEnabled = enabled
            selector.isEnabled = enabled
            selector.setText(cpuLabel(mode.cpu.count(workload)), false)
        }
    }

    private fun cpuLabel(count: Int): String = when (count) {
        0 -> getString(R.string.cpu_default)
        cpuOptionMaximum -> getString(R.string.cpu_maximum, count)
        else -> resources.getQuantityString(R.plurals.cpu_core_count, count, count)
    }

    private fun renderApps(resetScroll: Boolean = false) {
        val visible = dex.apps.filter { it.matches(searchTerms, statusFilter) }
        visibleCount = visible.size
        if (resetScroll) recycler.scrollToPosition(0)
        adapter.submitList(visible)
        renderControls()
        renderProgress()
    }

    private fun renderControls() {
        val ready = dex.rootReady && !dex.busy && !mode.saving
        adapter.allowCompilation = ready
        resume.isVisible = dex.remaining.isNotEmpty()
        resume.isEnabled = ready
        resume.text = getString(R.string.resume_compile, dex.remaining.size)
        refresh.isEnabled = !dex.busy && !mode.saving
        compileAll.isEnabled = ready && dex.apps.any { it.canCompile }
        compilePartialAndUncompiled.isEnabled = ready && dex.apps.any { it.canCompilePartialOrUncompiled }
    }

    private fun renderProgress() {
        stop.isVisible = (dex.progress?.total ?: 0) > 1
        if (!stop.isVisible) stop.isEnabled = true
        progress.isVisible = dex.busy
        val work = dex.progress
        if (work == null) {
            if (!progress.isIndeterminate) progress.isIndeterminate = true
        } else {
            if (progress.isIndeterminate) progress.isIndeterminate = false
            progress.max = work.total
            progress.progress = work.done
        }
        val summary = dex.summary
        status.text = when {
            work != null -> getString(R.string.compiling_status, work.done + 1, work.total, work.label)
            dex.issue == DexIssue.TIMED_OUT -> getString(R.string.compile_timeout)
            dex.issue == DexIssue.START_FAILED -> getString(R.string.compile_start_failed)
            dex.busy -> getString(R.string.reading_apps)
            dex.issue == DexIssue.ROOT_REQUIRED -> getString(R.string.root_required)
            dex.issue == DexIssue.READ_FAILED -> getString(R.string.art_read_failed)
            summary != null && summary.cancelled ->
                getString(R.string.compile_stopped, summary.compiled, summary.unchanged, summary.failed, summary.verified)
            summary != null -> getString(R.string.compile_finished, summary.compiled, summary.unchanged, summary.failed, summary.verified)
            visibleCount == 0 -> getString(R.string.no_apps)
            else -> resources.getQuantityString(R.plurals.visible_apps, visibleCount, visibleCount)
        }
    }
}

private val DexStatus.displayLabel: Int
    get() = when (this) {
        DexStatus.FULL -> R.string.dex_full
        DexStatus.PROFILE -> R.string.dex_profile
        DexStatus.PARTIAL -> R.string.dex_partial
        DexStatus.UNCOMPILED -> R.string.dex_uncompiled
        DexStatus.NO_DEX -> R.string.dex_no_code
        DexStatus.UNKNOWN -> R.string.dex_unknown
    }

internal class InstalledAppAdapter(private val compile: (String) -> Unit) :
    ListAdapter<InstalledApp, InstalledAppAdapter.Holder>(object : DiffUtil.ItemCallback<InstalledApp>() {
        override fun areItemsTheSame(oldItem: InstalledApp, newItem: InstalledApp): Boolean =
            oldItem.packageName == newItem.packageName

        override fun areContentsTheSame(oldItem: InstalledApp, newItem: InstalledApp): Boolean = oldItem == newItem
    }) {

    var allowCompilation = false
        set(value) {
            if (field == value) return
            field = value
            notifyItemRangeChanged(0, itemCount, Unit)
        }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.installed_app_row, parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val label: TextView = view.findViewById(R.id.app_label)
        private val name: TextView = view.findViewById(R.id.app_package)
        private val status: TextView = view.findViewById(R.id.app_dex_status)
        private val restriction: TextView = view.findViewById(R.id.app_dex_restriction)
        private val action: MaterialButton = view.findViewById(R.id.compile_one)

        fun bind(row: InstalledApp) {
            label.text = row.label
            name.text = row.packageName
            status.setText(row.status.displayLabel)
            val reason = when (row.restriction) {
                DexRestriction.DEBUGGABLE -> R.string.dex_restriction_debuggable
                DexRestriction.VM_SAFE_MODE -> R.string.dex_restriction_safe_mode
                DexRestriction.EMBEDDED_DEX -> R.string.dex_restriction_embedded_dex
                null -> null
            }
            restriction.isVisible = reason != null
            reason?.let(restriction::setText)
            action.isVisible = row.canCompile
            action.isEnabled = allowCompilation && row.canCompile
            action.contentDescription = action.context.getString(R.string.compile_named, row.label)
            action.setOnClickListener {
                val item = currentList.getOrNull(bindingAdapterPosition)
                if (allowCompilation && item?.canCompile == true) compile(item.packageName)
            }
        }
    }
}
