package net.ryuya_dev.installoptimization

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Layout
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.textview.MaterialTextView
import java.io.IOException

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
    private data class Document(val title: String, val identifier: String?, val asset: String, val project: Boolean = false)
    private lateinit var documents: List<Document>
    private lateinit var toolbar: MaterialToolbar
    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private var selected = -1
    private var catalogOffset = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        documents = listOf(
            Document(getString(R.string.license_project_title), "MIT", "ui-licenses/project.txt", project = true),
            Document("AndroidX", "Apache-2.0", "ui-licenses/apache.txt"),
            Document("Material Components", "Apache-2.0", "ui-licenses/apache.txt"),
            Document("libxposed Service", "Apache-2.0", "ui-licenses/apache.txt"),
        )
        selected = state?.getInt("selected", -1)?.takeIf { it in documents.indices } ?: -1
        catalogOffset = state?.getInt("catalogOffset") ?: 0
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val surface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, javaClass.simpleName)
        val frame = FrameLayout(this).apply { setBackgroundColor(surface) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        frame.addView(column, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
        frame.addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
            val available = right - left - view.paddingLeft - view.paddingRight
            val width = if (available > dp(704)) dp(704) else -1
            val layout = column.layoutParams
            if (layout.width != width) {
                layout.width = width
                column.requestLayout()
            }
        }
        ViewCompat.setOnApplyWindowInsetsListener(frame) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        toolbar = MaterialToolbar(this).apply {
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            setNavigationContentDescription(R.string.license_back_action)
            setNavigationOnClickListener { goBack() }
        }
        column.addView(toolbar, LinearLayout.LayoutParams(-1, -2))
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(24), dp(12), dp(24), dp(32))
        }
        scroll = ScrollView(this).apply { addView(body) }
        column.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(frame)
        ViewCompat.requestApplyInsets(frame)
        val iconsAreDark = androidx.core.graphics.ColorUtils.calculateLuminance(surface) > .5
        WindowCompat.getInsetsController(window, frame).apply {
            isAppearanceLightStatusBars = iconsAreDark
            isAppearanceLightNavigationBars = iconsAreDark
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = goBack()
        })
        render(if (selected == -1) catalogOffset else state?.getInt("documentOffset") ?: 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selected", selected)
        outState.putInt("catalogOffset", if (selected < 0) scroll.scrollY else catalogOffset)
        outState.putInt("documentOffset", scroll.scrollY)
        super.onSaveInstanceState(outState)
    }

    private fun goBack() {
        if (selected < 0) finish() else {
            selected = -1
            render(catalogOffset)
        }
    }

    private fun render(scrollOffset: Int = 0) {
        body.removeAllViews()
        toolbar.menu.clear()
        if (selected < 0) {
            toolbar.setTitle(R.string.license_documents_title)
            section(R.string.license_app_section, documents.withIndex().filter { it.value.project })
            section(R.string.license_libraries_section, documents.withIndex().filterNot { it.value.project })
        } else {
            showDocument(documents[selected])
        }
        scroll.post { scroll.scrollTo(0, scrollOffset) }
    }

    private fun section(title: Int, entries: List<IndexedValue<Document>>) {
        if (entries.isEmpty()) return
        val heading = label(getString(title), com.google.android.material.R.style.TextAppearance_Material3_TitleSmall).apply {
            setTextColor(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
            isAccessibilityHeading = true
            setPaddingRelative(dp(16), dp(4), 0, dp(8))
        }
        body.addView(heading)
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val surface = MaterialCardView(this).apply {
            cardElevation = 0f
            radius = dp(20).toFloat()
            strokeWidth = 0
            setCardBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerLow))
            addView(rows)
        }
        body.addView(surface, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(20) })
        entries.forEachIndexed { position, (index, document) ->
            if (position > 0) rows.addView(MaterialDivider(this).apply {
                dividerInsetStart = dp(16)
                dividerInsetEnd = dp(16)
            })
            rows.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPaddingRelative(dp(16), dp(12), dp(16), dp(12))
                val selectable = android.util.TypedValue()
                if (theme.resolveAttribute(android.R.attr.selectableItemBackground, selectable, true)) {
                    setBackgroundResource(selectable.resourceId)
                }
                addView(label(document.title, com.google.android.material.R.style.TextAppearance_Material3_TitleMedium))
                document.identifier?.let {
                    addView(label(it, com.google.android.material.R.style.TextAppearance_Material3_BodySmall).apply {
                        setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
                    })
                }
                setOnClickListener {
                    catalogOffset = scroll.scrollY
                    selected = index
                    render()
                }
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun showDocument(document: Document) {
        toolbar.title = document.title
        val original = try {
            assets.open(document.asset).bufferedReader().use { it.readText() }
        } catch (_: IOException) {
            body.addView(label(getString(R.string.license_cannot_read), com.google.android.material.R.style.TextAppearance_Material3_BodyLarge))
            return
        }
        toolbar.menu.add(R.string.license_copy_action).apply {
            setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_IF_ROOM)
            setOnMenuItemClickListener {
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText(document.title, original))
                true
            }
        }
        val readingText = original.lineSequence().joinToString("\n") { it.trimStart() }
        body.addView(label(readingText, com.google.android.material.R.style.TextAppearance_Material3_BodyLarge).apply {
            setTextIsSelectable(true)
            breakStrategy = Layout.BREAK_STRATEGY_HIGH_QUALITY
            setPadding(0, dp(8), 0, 0)
        })
    }

    private fun label(value: String, style: Int) = MaterialTextView(this).apply {
        text = value
        setTextAppearance(style)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
}
