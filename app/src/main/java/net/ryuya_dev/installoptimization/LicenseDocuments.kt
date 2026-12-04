package net.ryuya_dev.installoptimization

import android.content.Context
import android.widget.ScrollView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textview.MaterialTextView
import java.io.IOException

internal object LicenseDocuments {
    fun button(context: Context): MaterialButton =
        MaterialButton(context, null, androidx.appcompat.R.attr.borderlessButtonStyle).apply {
            setText(R.string.license_documents_title)
            minimumHeight = (48 * resources.displayMetrics.density).toInt()
            setOnClickListener { show(context) }
        }

    fun show(context: Context) {
        val documents = listOf(
            context.getString(R.string.license_project_title) to "ui-licenses/project.txt",
            "AndroidX, Material Components, libxposed service — Apache 2.0" to "ui-licenses/apache.txt",
        )
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.license_documents_title)
            .setItems(documents.map { it.first }.toTypedArray()) { _, index ->
                val (title, file) = documents[index]
                val content = try {
                    context.assets.open(file).bufferedReader().use { it.readText() }
                } catch (_: IOException) {
                    context.getString(R.string.license_cannot_read)
                }
                val density = context.resources.displayMetrics.density
                val padding = (24 * density).toInt()
                val body = MaterialTextView(context).apply {
                    text = content
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                    setTextIsSelectable(true)
                    setLineSpacing(4 * density, 1f)
                    setPaddingRelative(padding, padding / 2, padding, padding / 2)
                }
                MaterialAlertDialogBuilder(context)
                    .setTitle(title)
                    .setView(ScrollView(context).apply { addView(body) })
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.license_documents_title) { _, _ -> show(context) }
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
