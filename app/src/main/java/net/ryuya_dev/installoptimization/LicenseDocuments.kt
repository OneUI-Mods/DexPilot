package net.ryuya_dev.installoptimization

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ListView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat.Type
import androidx.core.widget.NestedScrollView
import com.google.android.material.R.attr as Attr
import com.google.android.material.R.style as Style
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView

internal object LicenseDocuments {
    fun button(context: Context): MaterialButton =
        MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            setText(R.string.license_documents_title)
            minHeight = (48 * resources.displayMetrics.density).toInt()
            setOnClickListener { show(context) }
        }

    fun show(context: Context) {
        context.startActivity(Intent(context, LicenseDocumentsActivity::class.java))
    }
}

class LicenseDocumentsActivity : AppCompatActivity() {
    private lateinit var root: LinearLayout
    private lateinit var toolbar: MaterialToolbar
    private lateinit var entries: List<LicenseEntry>
    private var catalog: ListView? = null
    private var reader: NestedScrollView? = null
    private var selected: LicenseEntry? = null
    private var query = ""
    private var first = 0
    private var offset = 0

    private val detailBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showCatalog()
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val frame = FrameLayout(this)
        val surface = MaterialColors.getColor(frame, Attr.colorSurface)
        frame.setBackgroundColor(surface)
        root = column()
        frame.addView(root, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
        frame.addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
            val available = right - left - view.paddingLeft - view.paddingRight
            val width = if (available > dp(704)) dp(704) else -1
            if (root.layoutParams.width != width) {
                root.layoutParams = root.layoutParams.apply { this.width = width }
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(frame) { view, insets ->
            val safe = insets.getInsets(Type.systemBars() or Type.displayCutout() or Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(frame)
        WindowCompat.getInsetsController(window, frame).apply {
            val light = ColorUtils.calculateLuminance(surface) > 0.5
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        ViewCompat.requestApplyInsets(frame)
        toolbar = MaterialToolbar(this).apply {
            setBackgroundColor(surface)
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            setNavigationContentDescription(R.string.license_back_action)
            setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
        }
        root.addView(toolbar, -1, -2)
        onBackPressedDispatcher.addCallback(this, detailBack)
        entries = runCatching {
            parseLicenses(getString(R.string.app_name)) { path ->
                assets.open(path).bufferedReader().use { it.readText() }
            }
        }.getOrElse {
            toolbar.setTitle(R.string.license_documents_title)
            root.addView(label(getString(R.string.license_cannot_read)).apply { gravity = Gravity.CENTER })
            return
        }
        query = state?.getString("query").orEmpty()
        first = state?.getInt("first") ?: 0
        offset = state?.getInt("offset") ?: 0
        val id = state?.getString("entry")
        val item = entries.find { it.id == id }
        if (item == null) showCatalog() else showDetail(item, state)
    }

    private fun rememberPosition() {
        catalog?.let {
            first = it.firstVisiblePosition
            offset = (it.getChildAt(0)?.top ?: it.paddingTop) - it.paddingTop
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        rememberPosition()
        outState.putInt("first", first)
        outState.putInt("offset", offset)
        outState.putString("query", query)
        outState.putString("entry", selected?.id)
        outState.putInt("scroll", reader?.scrollY ?: 0)
    }

    private fun showCatalog() {
        detailBack.isEnabled = false
        selected = null
        reader = null
        root.removeViews(1, root.childCount - 1)
        toolbar.menu.clear()
        toolbar.setTitle(R.string.license_documents_title)
        root.addView(label(getString(R.string.catalog_summary, entries.size)).apply {
            setPadding(dp(20), dp(4), dp(20), dp(12))
        })
        val list = ListView(this).apply {
            divider = null
            setPadding(dp(16), 0, dp(16), dp(24))
            clipToPadding = false
            isSaveEnabled = false
        }
        catalog = list
        val empty = label(getString(R.string.catalog_empty)).apply { gravity = Gravity.CENTER }
        val rows = CatalogRows()
        list.emptyView = empty
        list.adapter = rows
        if (entries.size >= 4) {
            val field = TextInputLayout(this).apply {
                boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_NONE
                isHintEnabled = false
                background = rounded(Attr.colorSurfaceContainerHigh, 28)
                setStartIconDrawable(android.R.drawable.ic_menu_search)
                endIconMode = TextInputLayout.END_ICON_CLEAR_TEXT
            }
            val input = TextInputEditText(field.context).apply {
                background = null
                minHeight = dp(56)
                setSingleLine()
                imeOptions = EditorInfo.IME_ACTION_SEARCH
                hint = getString(R.string.catalog_search)
                isSaveEnabled = false
                setText(query)
                setSelection(query.length)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: Editable?) {
                        query = s.toString()
                        rows.filter()
                        list.setSelection(0)
                    }
                })
            }
            field.addView(input, -1, -2)
            root.addView(field, LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(4)) })
        }
        root.addView(empty, LayoutParams(-1, 0, 1f))
        root.addView(list, LayoutParams(-1, 0, 1f))
        list.setSelectionFromTop(first, offset)
    }

    private inner class CatalogRows : BaseAdapter() {
        private var items = entries.filter { it.matches(query) }

        fun filter() {
            items = entries.filter { it.matches(query) }
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = items[position]
            val start = items.getOrNull(position - 1)?.isApp != item.isApp
            val end = items.getOrNull(position + 1)?.isApp != item.isApp
            val group = column()
            if (start) {
                val title = if (item.isApp) R.string.catalog_app else R.string.catalog_libraries
                group.addView(label(getString(title), Style.TextAppearance_Material3_TitleSmall,
                    androidx.appcompat.R.attr.colorPrimary).apply {
                    isAccessibilityHeading = true
                    setPadding(dp(8), dp(18), dp(8), dp(8))
                })
            }
            val row = LinearLayout(this@LicenseDocumentsActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(metadata(item, false), LayoutParams(0, -2, 1f))
                addView(label("›").apply {
                    textSize = 20f
                    gravity = Gravity.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, dp(20), -2)
            }
            val card = card(20).apply {
                val top = if (start) dp(20).toFloat() else 0f
                val bottom = if (end) dp(20).toFloat() else 0f
                shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                    .setTopLeftCornerSize(top).setTopRightCornerSize(top)
                    .setBottomLeftCornerSize(bottom).setBottomRightCornerSize(bottom).build()
                setOnClickListener { showDetail(item, null) }
                addView(column().apply {
                    addView(row, -1, -2)
                    if (!end) addView(MaterialDivider(context).apply {
                        dividerInsetStart = dp(16)
                        dividerInsetEnd = dp(16)
                    }, -1, -2)
                }, -1, -2)
            }
            group.addView(card, -1, -2)
            group.setOnClickListener { card.performClick() }
            group.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            return group
        }
    }

    private fun metadata(item: LicenseEntry, detail: Boolean): LinearLayout {
        val body = column()
        val titleStyle = if (detail) Style.TextAppearance_Material3_TitleLarge
            else Style.TextAppearance_Material3_TitleMedium
        body.addView(label(item.title, titleStyle, Attr.colorOnSurface))
        val meta = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val ink = if (detail) Attr.colorOnPrimaryContainer else Attr.colorOnSecondaryContainer
        meta.addView(label(item.license, Style.TextAppearance_Material3_LabelSmall, ink).apply {
            background = rounded(if (detail) Attr.colorPrimaryContainer else Attr.colorSecondaryContainer, 999)
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }, -2, -2)
        if (item.version.isNotBlank()) {
            meta.addView(label(item.version, Style.TextAppearance_Material3_BodySmall).apply {
                setPaddingRelative(dp(8), 0, 0, 0)
            })
        }
        body.addView(meta, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        if (detail && !item.isApp) {
            body.addView(label(item.id, Style.TextAppearance_Material3_BodySmall).apply {
                setPadding(0, dp(8), 0, 0)
            })
        }
        return body
    }

    private fun showDetail(item: LicenseEntry, state: Bundle?) {
        rememberPosition()
        catalog = null
        selected = item
        detailBack.isEnabled = true
        WindowCompat.getInsetsController(window, root).hide(Type.ime())
        root.removeViews(1, root.childCount - 1)
        toolbar.title = item.title
        toolbar.menu.add(android.R.string.copy).apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener {
                val text = item.body
                getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                    clipboard.setPrimaryClip(ClipData.newPlainText(item.title, text))
                    Toast.makeText(this@LicenseDocumentsActivity, R.string.catalog_copied, Toast.LENGTH_SHORT).show()
                }
                true
            }
        }
        val content = column().apply {
            setPadding(dp(16), dp(12), dp(16), dp(28))
            addView(metaCard(item), -1, -2)
        }
        val scroll = NestedScrollView(this)
        reader = scroll
        scroll.addView(content, -1, -2)
        root.addView(scroll, LayoutParams(-1, 0, 1f))
        content.addView(readerCard(item.body), LayoutParams(-1, -2).apply {
            topMargin = dp(16)
        })
        scroll.post { scroll.scrollTo(0, state?.getInt("scroll") ?: 0) }
    }

    private fun readerCard(value: String): MaterialCardView = card(16).apply {
        setCardBackgroundColor(color(Attr.colorSurfaceContainerLowest))
        strokeWidth = dp(1)
        strokeColor = color(Attr.colorOutlineVariant)
        setContentPadding(dp(16), dp(16), dp(16), dp(16))
        addView(label(value, ink = Attr.colorOnSurface).apply {
            setTextIsSelectable(true)
            textSize = 14f
            setLineSpacing(dp(4).toFloat(), 1f)
        }, -1, -2)
    }

    private fun metaCard(item: LicenseEntry) = card(20).apply {
        setContentPadding(dp(16), dp(16), dp(16), dp(16))
        addView(metadata(item, true), -1, -2)
    }

    private fun card(corners: Int) = MaterialCardView(this).apply {
        radius = dp(corners).toFloat()
        cardElevation = 0f
        strokeWidth = 0
        setCardBackgroundColor(color(Attr.colorSurfaceContainerLow))
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun label(value: String, style: Int = Style.TextAppearance_Material3_BodyMedium,
                      ink: Int = Attr.colorOnSurfaceVariant) = MaterialTextView(this).apply {
        setTextAppearance(style)
        setTextColor(color(ink))
        text = value
    }

    private fun rounded(ink: Int, corners: Int) = GradientDrawable().apply {
        setColor(color(ink))
        cornerRadius = dp(corners).toFloat()
    }

    private fun color(attr: Int) = MaterialColors.getColor(root, attr)
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
}
