package com.imperialreader.ui.more

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.widget.TextView
import com.imperialreader.data.db.CategoryEntity
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal data class CategoryNameStyle(
    val color: Int? = null,
    val font: String = SYSTEM_FONT,
    val weight: Int = 400,
    val italic: Boolean = false,
    val customFontUri: String? = null
) {
    fun applyTo(category: CategoryEntity) = category.copy(
        nameColor = color,
        nameFont = font,
        nameWeight = weight,
        nameItalic = italic,
        customFontUri = customFontUri
    )

    companion object {
        const val SYSTEM_FONT = "system"
        val colors = listOf(
            "Red" to Color.rgb(211, 47, 47),
            "Orange" to Color.rgb(239, 108, 0),
            "Amber" to Color.rgb(255, 179, 0),
            "Yellow" to Color.rgb(251, 192, 45),
            "Green" to Color.rgb(46, 125, 50),
            "Mint" to Color.rgb(0, 150, 136),
            "Cyan" to Color.rgb(0, 151, 167),
            "Blue" to Color.rgb(25, 118, 210),
            "Indigo" to Color.rgb(63, 81, 181),
            "Purple" to Color.rgb(123, 31, 162),
            "Pink" to Color.rgb(216, 27, 96),
            "White" to Color.WHITE,
            "Grey" to Color.rgb(117, 117, 117)
        )
        val fonts = listOf(
            "System" to SYSTEM_FONT,
            "Sans-serif" to "sans",
            "Serif" to "serif",
            "Monospace" to "mono",
            "Rounded" to "rounded",
            "Modern" to "modern",
            "Elegant" to "elegant",
            "Bold display" to "display"
        )
        private val families = mapOf(
            "sans" to "sans-serif",
            "serif" to "serif",
            "mono" to "monospace",
            "rounded" to "sans-serif-rounded",
            "modern" to "sans-serif-light",
            "elegant" to "cursive",
            "display" to "sans-serif-black"
        )

        fun family(font: String): String? = families[font]

        fun from(category: CategoryEntity) = CategoryNameStyle(
            color = category.nameColor,
            font = category.nameFont,
            weight = category.nameWeight,
            italic = category.nameItalic,
            customFontUri = category.customFontUri
        )
    }
}

internal fun parseCategoryHexColor(value: String): Int? {
    val hex = value.trim()
    if (!Regex("^#?(?:[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})$").matches(hex)) return null
    return runCatching { Color.parseColor(if (hex.startsWith("#")) hex else "#$hex") }.getOrNull()
}

internal object CategoryFontFiles {
    private const val MAX_FONT_BYTES = 10 * 1024 * 1024
    private val loaded = ConcurrentHashMap<String, Typeface>()

    fun load(context: Context, uriString: String?): Typeface? {
        val key = uriString?.takeIf(String::isNotBlank) ?: return null
        loaded[key]?.let { return it }
        val uri = runCatching { Uri.parse(key) }.getOrNull() ?: return null
        val file = cachedFile(context, uri) ?: return null
        return runCatching { Typeface.createFromFile(file) }.getOrNull()?.also { loaded[key] = it }
    }

    fun validateAndCache(context: Context, uri: Uri): Boolean =
        cachedFile(context, uri) != null

    private fun cachedFile(context: Context, uri: Uri): File? {
        val key = MessageDigest.getInstance("SHA-256")
            .digest(uri.toString().toByteArray())
            .joinToString("") { "%02x".format(it) }
        val dir = File(context.cacheDir, "category-fonts")
        val file = File(dir, "$key.font")
        if (file.isFile && runCatching { Typeface.createFromFile(file) }.isSuccess) return file
        return try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_FONT_BYTES) return null
                    output.write(buffer, 0, read)
                }
                output.toByteArray()
            } ?: return null
            if (!hasSupportedFontSignature(bytes)) return null
            dir.mkdirs()
            val temp = File(dir, "$key.tmp")
            temp.writeBytes(bytes)
            Typeface.createFromFile(temp)
            file.delete()
            if (!temp.renameTo(file)) {
                temp.delete()
                return null
            }
            file
        } catch (_: Exception) {
            null
        }
    }

    private fun hasSupportedFontSignature(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val signature = bytes.copyOfRange(0, 4)
        return signature.contentEquals(byteArrayOf(0, 1, 0, 0)) ||
            signature.contentEquals("OTTO".toByteArray()) ||
            signature.contentEquals("true".toByteArray())
    }
}

internal fun TextView.applyCategoryNameStyle(category: CategoryEntity) {
    setTextColor(category.nameColor ?: com.imperialreader.ui.theme.AppThemeManager.color(
        context,
        com.google.android.material.R.attr.colorOnSurface
    ))
    val customTypeface = CategoryFontFiles.load(context, category.customFontUri)
    val family = CategoryNameStyle.family(category.nameFont)
    val baseTypeface = customTypeface ?: Typeface.create(family ?: "sans-serif", Typeface.NORMAL)
    typeface = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Typeface.create(baseTypeface, category.nameWeight, category.nameItalic)
    } else {
        val bold = category.nameWeight >= 600
        val style = when {
            bold && category.nameItalic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            category.nameItalic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        Typeface.create(baseTypeface, style)
    }
}

internal fun CategoryEntity.hasCustomNameStyle() =
    nameColor != null || nameFont != CategoryNameStyle.SYSTEM_FONT || nameWeight != 400 ||
        nameItalic || customFontUri != null
