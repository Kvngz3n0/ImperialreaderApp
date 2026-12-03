package com.imperialreader.ui.more

import android.os.Bundle
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.TextUtils
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.room.withTransaction
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.color.MaterialColors
import com.imperialreader.R
import com.imperialreader.data.db.CategoryEntity
import com.imperialreader.ui.theme.AppThemeManager
import com.imperialreader.util.app
import com.imperialreader.util.dp
import com.imperialreader.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun categoryNameError(name: String, categories: List<CategoryEntity>, excludedId: Long? = null): String? {
    val trimmed = name.trim()
    return when {
        trimmed.isEmpty() -> "Enter a category name"
        trimmed.equals("Default", ignoreCase = true) -> "Default is a reserved category"
        categories.any { it.id != excludedId && it.name.trim().equals(trimmed, ignoreCase = true) } ->
            "A category with this name already exists"
        else -> null
    }
}

internal fun reorderedCategoryIds(current: List<CategoryEntity>, requested: List<Long>): List<Long>? {
    val currentIds = current.map { it.id }
    return requested.takeIf { it.size == currentIds.size && it.toSet() == currentIds.toSet() }
}

class CategoryManagementFragment : Fragment() {
    private lateinit var adapter: CategoryAdapter
    private lateinit var helper: ItemTouchHelper
    private lateinit var empty: TextView
    private var dragging = false
    private var savingOrder = false
    private var moved = false
    private var onImportedFont: ((String) -> Unit)? = null
    private val fontPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data ?: return@registerForActivityResult
        val ctx = context ?: return@registerForActivityResult
        if (result.resultCode != android.app.Activity.RESULT_OK) {
            return@registerForActivityResult
        }
        lifecycleScope.launch {
            val valid = withContext(Dispatchers.IO) { CategoryFontFiles.validateAndCache(ctx, uri) }
            if (!valid) {
                ctx.toast("Choose a valid TTF or OTF font (10 MB maximum)")
            } else {
                onImportedFont?.invoke(uri.toString())
                onImportedFont = null
            }
        }
    }

    override fun onCreateView(
        inflater: android.view.LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val ctx = requireContext()
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(AppThemeManager.color(ctx, android.R.attr.colorBackground))
        }
        val add = MaterialButton(ctx).apply {
            text = "Add category"
            isAllCaps = false
            minimumHeight = ctx.dp(52)
            setOnClickListener { showNameDialog(null) }
        }
        root.addView(add, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(ctx.dp(16), ctx.dp(8), ctx.dp(16), ctx.dp(8)) })
        root.addView(TextView(ctx).apply {
            text = "Default"
            textSize = 17f
            setTypeface(typeface, Typeface.NORMAL)
            setTextColor(AppThemeManager.color(ctx, com.google.android.material.R.attr.colorOnSurface))
            setPadding(ctx.dp(20), ctx.dp(18), ctx.dp(20), ctx.dp(18))
            contentDescription = "Default category, fixed"
        })
        empty = TextView(ctx).apply {
            text = "No custom categories yet. Add one to organize your Library."
            textSize = 15f
            setPadding(ctx.dp(20), ctx.dp(24), ctx.dp(20), ctx.dp(24))
            setTextColor(AppThemeManager.color(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant))
        }
        root.addView(empty)
        adapter = CategoryAdapter()
        val list = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = this@CategoryManagementFragment.adapter
            clipToPadding = false
            setPadding(0, ctx.dp(4), 0, ctx.dp(16))
        }
        helper = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
            override fun isLongPressDragEnabled() = false

            override fun onMove(recyclerView: RecyclerView, holder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val from = holder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (savingOrder || from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                adapter.move(from, to)
                moved = true
                return true
            }

            override fun onSwiped(holder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(holder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(holder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && holder != null) {
                    dragging = true
                    holder.itemView.alpha = 0.75f
                    holder.itemView.elevation = ctx.dp(8).toFloat()
                }
            }

            override fun clearView(recyclerView: RecyclerView, holder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, holder)
                holder.itemView.alpha = 1f
                holder.itemView.elevation = 0f
                dragging = false
                if (moved) {
                    moved = false
                    saveOrder(adapter.ids())
                } else {
                    refreshList()
                }
            }
        })
        helper.attachToRecyclerView(list)
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                requireContext().app.db.categoryDao().observeAll().collect { categories ->
                    if (!dragging && !savingOrder) showCategories(categories)
                }
            }
        }
    }

    private fun showCategories(categories: List<CategoryEntity>) {
        adapter.replace(categories)
        empty.visibility = if (categories.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun refreshList() {
        viewLifecycleOwner.lifecycleScope.launch {
            showCategories(requireContext().app.db.categoryDao().getAll())
        }
    }

    private fun saveOrder(ids: List<Long>) {
        savingOrder = true
        val ctx = requireContext()
        requireActivity().lifecycleScope.launch {
            try {
                val db = ctx.app.db
                val saved = db.withTransaction {
                    val ordered = reorderedCategoryIds(db.categoryDao().getAll(), ids)
                    if (ordered != null) {
                        ordered.forEachIndexed { index, id -> db.categoryDao().setSortOrder(id, index) }
                    }
                    ordered != null
                }
                ctx.toast(if (saved) "Category order saved" else "Categories changed; please reorder again")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("CategoryManagement", "Could not save category order", e)
                ctx.toast("Could not save category order")
            } finally {
                savingOrder = false
            }
            if (isAdded && view != null) showCategories(ctx.app.db.categoryDao().getAll())
        }
    }

    private fun showNameDialog(existing: CategoryEntity?) {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            id = R.id.category_name_input
            hint = "Category name"
            setSingleLine()
            setText(existing?.name.orEmpty())
            setSelection(text.length)
        }
        val box = LinearLayout(ctx).apply {
            setPadding(ctx.dp(24), ctx.dp(8), ctx.dp(24), 0)
            addView(input, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (existing == null) "New category" else "Rename category")
            .setView(box)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
        val button = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
        button.setOnClickListener {
            button.isEnabled = false
            val name = input.text.toString().trim()
            requireActivity().lifecycleScope.launch {
                try {
                    val db = ctx.app.db
                    val error = db.withTransaction {
                        val categories = db.categoryDao().getAll()
                        val validation = categoryNameError(name, categories, existing?.id)
                        val current = existing?.let { old -> categories.firstOrNull { it.id == old.id } }
                        when {
                            validation != null -> validation
                            existing != null && current == null -> "This category no longer exists"
                            current != null -> {
                                db.categoryDao().update(current.copy(name = name))
                                null
                            }
                            else -> {
                                categories.forEachIndexed { index, category ->
                                    db.categoryDao().setSortOrder(category.id, index)
                                }
                                db.categoryDao().insert(CategoryEntity(name = name, sortOrder = categories.size))
                                null
                            }
                        }
                    }
                    if (error == null) {
                        dialog.dismiss()
                        ctx.toast("Category saved")
                    } else {
                        input.error = error
                        button.isEnabled = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("CategoryManagement", "Could not save category", e)
                    ctx.toast("Could not save category")
                    button.isEnabled = true
                }
            }
        }
    }

    private fun confirmDelete(category: CategoryEntity) {
        val ctx = requireContext()
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Delete category?")
            .setMessage("“${category.name}” will be removed. Its entries will move to Default; their content will not be deleted.")
            .setPositiveButton("Delete") { _, _ ->
                requireActivity().lifecycleScope.launch {
                    try {
                        val db = ctx.app.db
                        db.withTransaction {
                            db.mangaDao().clearCategory(category.id)
                            db.categoryDao().delete(category.id)
                            db.categoryDao().getAll().forEachIndexed { index, remaining ->
                                db.categoryDao().setSortOrder(remaining.id, index)
                            }
                        }
                        releaseFontGrantIfUnused(category.customFontUri)
                        ctx.toast("Category deleted")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e("CategoryManagement", "Could not delete category", e)
                        ctx.toast("Could not delete category")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showEditOptions(category: CategoryEntity) {
        val index = adapter.ids().indexOf(category.id)
        if (index < 0 || savingOrder || dragging) return
        val actions = buildList {
            add("Rename")
            add("Style name")
            if (index > 0) add("Move up")
            if (index < adapter.itemCount - 1) add("Move down")
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Manage category")
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "Rename" -> showNameDialog(category)
                    "Style name" -> showStyleDialog(category)
                    "Move up", "Move down" -> {
                        val current = adapter.ids().indexOf(category.id)
                        val destination = current + if (actions[which] == "Move up") -1 else 1
                        if (!savingOrder && !dragging && current >= 0 && destination in 0 until adapter.itemCount) {
                            adapter.move(current, destination)
                            saveOrder(adapter.ids())
                        }
                    }
                }
            }
            .show()
    }

    private fun releaseFontGrantIfUnused(uri: String?) {
                        if (uri.isNullOrBlank()) return
                        viewLifecycleOwner.lifecycleScope.launch {
                            if (requireContext().app.db.categoryDao().getAll().none { it.customFontUri == uri }) {
                                runCatching {
                                    requireContext().contentResolver.releasePersistableUriPermission(
                                        Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    )
                                }
                            }
                        }
                    }

                    private fun showStyleDialog(category: CategoryEntity) {
                        val ctx = requireContext()
                        var draft = CategoryNameStyle.from(category)
                        val content = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), ctx.dp(8))
                        }
                        val preview = TextView(ctx).apply {
                            id = R.id.category_style_preview
                            text = category.name
                            textSize = 22f
                            gravity = Gravity.CENTER
                            minHeight = ctx.dp(72)
                            setPadding(ctx.dp(12), ctx.dp(12), ctx.dp(12), ctx.dp(12))
                            setBackgroundColor(MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurfaceVariant, Color.LTGRAY))
                        }
                        content.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        fun updatePreview() {
                            preview.tag = draft
                            preview.applyCategoryNameStyle(draft.applyTo(category))
                        }

                        fun heading(text: String) = TextView(ctx).apply {
                            this.text = text
                            textSize = 14f
                            setTypeface(typeface, Typeface.BOLD)
                            setTextColor(AppThemeManager.color(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant))
                            setPadding(0, ctx.dp(18), 0, ctx.dp(6))
                        }.also { content.addView(it) }

                        heading("Name colour")
                        val hex = EditText(ctx).apply {
                            id = R.id.category_style_hex
                            hint = "#RRGGBB"
                            setSingleLine()
                            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                            setText(draft.color?.let { String.format("#%06X", 0xFFFFFF and it) }.orEmpty())
                            contentDescription = "Custom colour hex value"
                        }
                        val swatches = GridLayout(ctx).apply {
                            columnCount = 4
                            alignmentMode = GridLayout.ALIGN_BOUNDS
                        }
                        val swatchButtons = mutableListOf<Triple<Int?, String, MaterialButton>>()
                        fun refreshSwatches() {
                            swatchButtons.forEach { (color, name, button) ->
                                val selected = draft.color == color
                                button.text = if (selected) "✓" else "●"
                                button.contentDescription = "$name colour${if (selected) ", selected" else ""}"
                            }
                        }
                        fun selectColor(color: Int?) {
                            draft = draft.copy(color = color)
                            val text = color?.let { String.format("#%06X", 0xFFFFFF and it) }.orEmpty()
                            if (hex.text.toString() != text) hex.setText(text)
                            refreshSwatches()
                            updatePreview()
                        }
                        val palette = listOf("Default" to null) + CategoryNameStyle.colors.map { it.first to it.second }
                        palette.forEach { (name, color) ->
                            val cell = LinearLayout(ctx).apply {
                                orientation = LinearLayout.VERTICAL
                                gravity = Gravity.CENTER
                                contentDescription = "$name colour sample"
                            }
                            val swatch = MaterialButton(ctx).apply {
                                if (name == "Blue") id = R.id.category_style_blue_swatch
                                text = if (draft.color == color) "✓" else "●"
                                isAllCaps = false
                                minWidth = 0
                                minimumWidth = ctx.dp(48)
                                minHeight = ctx.dp(44)
                                insetTop = 0
                                insetBottom = 0
                                setPadding(0, 0, 0, 0)
                                contentDescription = "$name colour${if (draft.color == color) ", selected" else ""}"
                                backgroundTintList = android.content.res.ColorStateList.valueOf(
                                    color ?: MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurface, Color.WHITE)
                                )
                                setTextColor(color?.let(::contrastTextColor) ?: Color.BLACK)
                                setOnClickListener { selectColor(color) }
                            }
                            swatchButtons += Triple(color, name, swatch)
                            cell.addView(swatch)
                            cell.addView(TextView(ctx).apply {
                                text = name
                                textSize = 10f
                                gravity = Gravity.CENTER
                                maxLines = 1
                            })
                            swatches.addView(cell, GridLayout.LayoutParams().apply {
                                width = ctx.dp(64)
                                height = ViewGroup.LayoutParams.WRAP_CONTENT
                                setMargins(ctx.dp(1), ctx.dp(2), ctx.dp(1), ctx.dp(2))
                            })
                        }
                        content.addView(swatches)
                        content.addView(hex, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        content.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                            id = R.id.category_style_custom_color
                            text = "Choose custom colour"
                            isAllCaps = false
                            minimumHeight = ctx.dp(48)
                            setOnClickListener {
                                val pickerContent = LinearLayout(ctx).apply {
                                    orientation = LinearLayout.VERTICAL
                                    setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), ctx.dp(8))
                                }
                                val pickerPreview = TextView(ctx).apply {
                                    id = R.id.category_color_picker_preview
                                    textSize = 18f
                                    gravity = Gravity.CENTER
                                    minHeight = ctx.dp(56)
                                }
                                val initial = draft.color ?: Color.WHITE
                                val channels = listOf(
                                    Triple("Red", Color.red(initial), R.id.category_color_picker_red),
                                    Triple("Green", Color.green(initial), R.id.category_color_picker_green),
                                    Triple("Blue", Color.blue(initial), R.id.category_color_picker_blue)
                                )
                                val sliders = mutableListOf<SeekBar>()
                                fun updatePickerPreview() {
                                    val color = Color.rgb(sliders[0].progress, sliders[1].progress, sliders[2].progress)
                                    pickerPreview.text = String.format("#%06X", 0xFFFFFF and color)
                                    pickerPreview.setBackgroundColor(color)
                                    pickerPreview.setTextColor(contrastTextColor(color))
                                    pickerPreview.tag = color
                                }
                                pickerContent.addView(pickerPreview)
                                channels.forEach { (label, value, viewId) ->
                                    pickerContent.addView(TextView(ctx).apply {
                                        text = label
                                        textSize = 14f
                                        setPadding(0, ctx.dp(8), 0, 0)
                                    })
                                    sliders += SeekBar(ctx).apply {
                                        id = viewId
                                        contentDescription = "$label colour channel"
                                        max = 255
                                        progress = value
                                        minimumHeight = ctx.dp(48)
                                        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                                            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) = updatePickerPreview()
                                            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                                            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                                        })
                                    }
                                    pickerContent.addView(sliders.last())
                                }
                                updatePickerPreview()
                                val pickerDialog = MaterialAlertDialogBuilder(ctx)
                                    .setTitle("Custom colour")
                                    .setView(pickerContent)
                                    .setPositiveButton("Use colour", null)
                                    .setNegativeButton("Cancel", null)
                                    .create()
                                pickerDialog.show()
                                pickerDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                                    selectColor(pickerPreview.tag as Int)
                                    pickerDialog.dismiss()
                                }
                            }
                        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        hex.addTextChangedListener(object : TextWatcher {
                            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                            override fun afterTextChanged(s: Editable?) {
                                val value = s?.toString()?.trim().orEmpty()
                                val parsed = parseCategoryHexColor(value)
                                if (value.isEmpty() || parsed != null) {
                                    draft = draft.copy(color = parsed)
                                    hex.error = null
                                    refreshSwatches()
                                    updatePreview()
                                } else {
                                    hex.error = "Enter #RRGGBB or #AARRGGBB"
                                }
                            }
                        })

                        heading("Font")
                        val fonts = GridLayout(ctx).apply { columnCount = 2 }
                        fonts.id = R.id.category_style_fonts
                        val fontButtons = mutableListOf<Pair<String, MaterialButton>>()
                        CategoryNameStyle.fonts.forEach { (label, key) ->
                            val button = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                                text = label
                                isAllCaps = false
                                isCheckable = true
                                minimumHeight = ctx.dp(48)
                                typeface = CategoryNameStyle.family(key)?.let { Typeface.create(it, Typeface.NORMAL) } ?: Typeface.DEFAULT
                                setOnClickListener {
                                    draft = draft.copy(font = key, customFontUri = null)
                                    fontButtons.forEach { (font, view) -> view.isChecked = font == key }
                                    updatePreview()
                                }
                            }
                            button.isChecked = key == draft.font && draft.customFontUri == null
                            fontButtons += key to button
                            fonts.addView(button, GridLayout.LayoutParams().apply {
                                width = 0
                                height = ViewGroup.LayoutParams.WRAP_CONTENT
                                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                                setMargins(ctx.dp(3), ctx.dp(2), ctx.dp(3), ctx.dp(2))
                            })
                        }
                        content.addView(fonts)
                        val importFontButton = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                            id = R.id.category_style_import_font
                            text = if (draft.customFontUri == null) "Import TTF / OTF font" else "Custom font selected"
                            isAllCaps = false
                            minimumHeight = ctx.dp(48)
                            setOnClickListener {
                                onImportedFont = { uri ->
                                    draft = draft.copy(font = CategoryNameStyle.SYSTEM_FONT, customFontUri = uri)
                                    fontButtons.forEach { it.second.isChecked = false }
                                    text = "Custom font selected"
                                    updatePreview()
                                }
                                fontPicker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                    addCategory(Intent.CATEGORY_OPENABLE)
                                    type = "*/*"
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                                })
                            }
                        }
                        content.addView(importFontButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                        heading("Weight and style")
                        val weightGroup = MaterialButtonToggleGroup(ctx).apply {
                            id = R.id.category_style_weights
                            isSingleSelection = true
                            isSelectionRequired = true
                        }
                        listOf(400 to "Regular", 500 to "Medium", 700 to "Bold").forEach { (weight, label) ->
                            val button = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                                id = View.generateViewId()
                                tag = weight
                                text = label
                                isAllCaps = false
                                isCheckable = true
                                minimumHeight = ctx.dp(48)
                            }
                            if (draft.weight == weight) button.isChecked = true
                            weightGroup.addView(button, RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        }
                        weightGroup.addOnButtonCheckedListener { group, checkedId, isChecked ->
                            if (isChecked) {
                                val weight = group.findViewById<View>(checkedId).tag as Int
                                draft = draft.copy(weight = weight)
                                updatePreview()
                            }
                        }
                        content.addView(weightGroup)
                        val italic = CheckBox(ctx).apply {
                            id = R.id.category_style_italic
                            text = "Italic"
                            minHeight = ctx.dp(48)
                            isChecked = draft.italic
                            setOnCheckedChangeListener { _, checked -> draft = draft.copy(italic = checked); updatePreview() }
                        }
                        content.addView(italic)
                        updatePreview()

                        val scroll = ScrollView(ctx).apply {
                            isFillViewport = true
                            addView(content)
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                kotlin.math.min((ctx.resources.displayMetrics.heightPixels * 0.62f).toInt(), ctx.dp(620))
                            )
                        }
                        val dialog = MaterialAlertDialogBuilder(ctx)
                            .setTitle("Style “${category.name}”")
                            .setView(scroll)
                            .setPositiveButton("Apply", null)
                            .setNegativeButton("Cancel", null)
                            .setNeutralButton("Reset", null)
                            .create()
                        dialog.setOnDismissListener { onImportedFont = null }
                        dialog.show()
                        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                            draft = CategoryNameStyle()
                            hex.setText("")
                            refreshSwatches()
                            fontButtons.forEach { it.second.isChecked = it.first == CategoryNameStyle.SYSTEM_FONT }
                            weightGroup.check(weightGroup.getChildAt(0).id)
                            italic.isChecked = false
                            importFontButton.text = "Import TTF / OTF font"
                            updatePreview()
                        }
                        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                            if (hex.error != null) return@setOnClickListener
                            saveCategoryStyle(category, draft, dialog)
                        }
                    }

                    private fun saveCategoryStyle(category: CategoryEntity, style: CategoryNameStyle, dialog: androidx.appcompat.app.AlertDialog) {
                        val ctx = requireContext()
                        val previousUri = category.customFontUri
                        val newUri = style.customFontUri
                        try {
                            if (!newUri.isNullOrBlank() && newUri != previousUri) {
                                ctx.contentResolver.takePersistableUriPermission(Uri.parse(newUri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                        } catch (e: SecurityException) {
                            Log.e("CategoryManagement", "Could not retain custom font access", e)
                            ctx.toast("Could not save access to this font")
                            return
                        }
                        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled = false
                        requireActivity().lifecycleScope.launch {
                            try {
                                val db = ctx.app.db
                                db.withTransaction {
                                    val current = db.categoryDao().getAll().firstOrNull { it.id == category.id }
                                        ?: throw IllegalStateException("This category no longer exists")
                                    db.categoryDao().update(style.applyTo(current))
                                }
                                dialog.dismiss()
                                ctx.toast("Category style saved")
                                if (previousUri != newUri) releaseFontGrantIfUnused(previousUri)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.e("CategoryManagement", "Could not save category style", e)
                                if (!newUri.isNullOrBlank() && newUri != previousUri) {
                                    runCatching {
                                        ctx.contentResolver.releasePersistableUriPermission(
                                            Uri.parse(newUri), Intent.FLAG_GRANT_READ_URI_PERMISSION
                                        )
                                    }
                                }
                                ctx.toast("Could not save category style")
                                dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).isEnabled = true
                            }
                        }
                    }
    private fun contrastTextColor(color: Int): Int {
        val red = Color.red(color) / 255.0
        val green = Color.green(color) / 255.0
        val blue = Color.blue(color) / 255.0
        val luminance = 0.2126 * red + 0.7152 * green + 0.0722 * blue
        return if (luminance > 0.55) Color.BLACK else Color.WHITE
    }

    private inner class CategoryAdapter : RecyclerView.Adapter<CategoryAdapter.Holder>() {
        private val items = mutableListOf<CategoryEntity>()

        init { setHasStableIds(true) }
        override fun getItemId(position: Int) = items[position].id
        override fun getItemCount() = items.size
        fun ids() = items.map { it.id }

        fun replace(categories: List<CategoryEntity>) {
            items.clear()
            items.addAll(categories)
            notifyDataSetChanged()
        }

        fun move(from: Int, to: Int) {
            items.add(to, items.removeAt(from))
            notifyItemMoved(from, to)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val ctx = parent.context
            val card = MaterialCardView(ctx).apply {
                radius = ctx.dp(16).toFloat()
                cardElevation = ctx.dp(1).toFloat()
                strokeWidth = ctx.dp(1)
                strokeColor = MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorOutlineVariant, Color.LTGRAY)
                setCardBackgroundColor(MaterialColors.getColor(ctx, com.google.android.material.R.attr.colorSurface, Color.WHITE))
                isClickable = true
                isFocusable = true
            }
            val content = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(10))
            }
            val titleRow = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
            val title = TextView(ctx).apply {
                textSize = 18f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, ctx.dp(4), 0, ctx.dp(4))
            }
            val summary = TextView(ctx).apply {
                textSize = 12f
                setTextColor(AppThemeManager.color(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant))
                setPadding(0, 0, 0, ctx.dp(6))
            }
            fun action(label: String) = MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = label
                isAllCaps = false
                minWidth = 0
                minimumHeight = ctx.dp(52)
                insetTop = 0
                insetBottom = 0
                setPadding(ctx.dp(4), 0, ctx.dp(4), 0)
            }
            val edit = action("Manage")
            val style = action("Style")
            val delete = action("Delete")
            val handle = action("≡").apply {
                minWidth = ctx.dp(48)
                minimumWidth = ctx.dp(48)
                minimumHeight = ctx.dp(48)
                contentDescription = "Hold and drag to reorder category"
                setTextColor(AppThemeManager.color(ctx, com.google.android.material.R.attr.colorOnSurface))
            }
            titleRow.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            titleRow.addView(handle)
            content.addView(titleRow)
            content.addView(summary)
            val actions = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
            listOf(edit, style, delete).forEach { button ->
                actions.addView(button, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = ctx.dp(4)
                })
            }
            content.addView(actions)
            card.addView(content)
            return Holder(card, title, summary, edit, style, delete, handle)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val category = items[position]
            holder.title.text = category.name
            holder.title.applyCategoryNameStyle(category)
            holder.summary.text = buildString {
                append(CategoryNameStyle.colors.firstOrNull { it.second == category.nameColor }?.first ?: if (category.nameColor == null) "Default colour" else "Custom colour")
                append("  ·  ")
                append(if (category.customFontUri != null) "Imported font" else CategoryNameStyle.fonts.firstOrNull { it.second == category.nameFont }?.first ?: "System")
                append("  ·  ")
                append(when (category.nameWeight) { 500 -> "Medium"; in 600..900 -> "Bold"; else -> "Regular" })
                if (category.nameItalic) append(" · Italic")
            }
            holder.edit.contentDescription = "Manage ${category.name}"
            holder.style.contentDescription = "Style ${category.name}"
            holder.delete.contentDescription = "Delete ${category.name}"
            holder.handle.contentDescription = "Hold to reorder ${category.name}"
            holder.edit.setOnClickListener { showEditOptions(category) }
            holder.style.setOnClickListener { showStyleDialog(category) }
            holder.delete.setOnClickListener { confirmDelete(category) }
            holder.itemView.setOnClickListener { showEditOptions(category) }
            holder.handle.setOnLongClickListener {
                if (!savingOrder && holder.bindingAdapterPosition != RecyclerView.NO_POSITION) {
                    helper.startDrag(holder)
                    true
                } else false
            }
        }

        inner class Holder(
            row: View, val title: TextView, val summary: TextView,
            val edit: MaterialButton, val style: MaterialButton,
            val delete: MaterialButton, val handle: MaterialButton
        ) : RecyclerView.ViewHolder(row)
    }
}
