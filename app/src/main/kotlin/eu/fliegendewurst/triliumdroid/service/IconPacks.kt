package eu.fliegendewurst.triliumdroid.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.Log
import androidx.core.content.res.ResourcesCompat
import eu.fliegendewurst.triliumdroid.R
import org.json.JSONObject

/**
 * Color icon packs bundled with the app, built from open-source icon collections
 * by https://github.com/Aervorn/Trilium_Color-Icon-Packs (see icon_packs_LICENSES.txt).
 * Refresh them with scripts/update-icon-packs.py.
 *
 * A pack is a COLRv1 font plus the Trilium manifest
 * {"icons": {"<prefix>-<name>": {"glyph": "...", "terms": [...]}}}. All packs
 * hand out the same private-use code points, so an icon class
 * ("<prefix> <prefix>-<name>", e.g. "fl fl-rocket") is always resolved through
 * the pack named by its prefix -- the rule the desktop frontend states as
 * ".<prefix> { font-family: ... }".
 */
object IconPacks {
	private const val TAG = "IconPacks"

	/** release the bundled fonts and manifests come from */
	const val RELEASE = "2026.12.17-24"

	class Pack internal constructor(val prefix: String, val title: String, internal val font: Int) {
		internal val icons = LinkedHashMap<String, PackIcon>()
		internal var typeface: Typeface? = null
	}

	class PackIcon internal constructor(
		val pack: Pack,
		/** key in the manifest, e.g. "fl-rocket" */
		val name: String,
		val glyph: String,
		/** display name: the first search term */
		val label: String,
		/** search terms, lowercase, one per line */
		val terms: String
	) {
		/** value for the note's iconClass label */
		val cssClass get() = "${pack.prefix} $name"
	}

	/** in the order of the release, which is also the order of the picker's pack filter */
	val packs = listOf(
		Pack("di", "Dashboard Icons (color)", R.font.icon_pack_di),
		Pack("dev", "Devicon (color)", R.font.icon_pack_dev),
		Pack("ex", "Extra Icons (color)", R.font.icon_pack_ex),
		Pack("fc", "Flat Color Icons", R.font.icon_pack_fc),
		Pack("fl", "Fluent Emoji (color)", R.font.icon_pack_fl),
		Pack("fs", "Fluent UI System Icons (color)", R.font.icon_pack_fs),
		Pack("mat", "Material Icon Theme (color)", R.font.icon_pack_mat),
		Pack("sh", "selfh.st Icons (color)", R.font.icon_pack_sh),
		Pack("si", "Simple Icons (brand colors)", R.font.icon_pack_si),
	)
	private val packsByPrefix = packs.associateBy { it.prefix }
	private val whitespace = Regex("\\s+")

	@Volatile
	private var loaded = false

	/** whether this device paints the pack fonts in color, see [paintsColor] */
	@Volatile
	var colorSupported = true
		private set

	/** Loads every pack; the first call does the work, later calls return at once. */
	fun ensureLoaded(context: Context) {
		val callStart = System.currentTimeMillis()
		synchronized(this) {
			val waited = System.currentTimeMillis() - callStart
			if (waited > 50) {
				// matters on the main thread only: a visible stall
				Log.d(TAG, "waited ${waited} ms for the loading thread, on ${Thread.currentThread().name}")
			}
			if (loaded) return
			val start = System.currentTimeMillis()
			for (pack in packs) {
				try {
					val entries = JSONObject(
						context.assets.open("icon_packs/${pack.prefix}.manifest.json")
							.bufferedReader().use { it.readText() }
					).getJSONObject("icons")
					for (name in entries.keys()) {
						val entry = entries.getJSONObject(name)
						val terms = entry.getJSONArray("terms")
						val searchable = StringBuilder()
						for (i in 0 until terms.length()) {
							searchable.append(terms.optString(i).lowercase()).append('\n')
						}
						pack.icons[name] = PackIcon(
							pack, name, entry.getString("glyph"), terms.optString(0), searchable.toString()
						)
					}
					pack.typeface = ResourcesCompat.getFont(context, pack.font)
				} catch (e: Exception) {
					Log.e(TAG, "cannot load icon pack ${pack.prefix}", e)
				}
			}
			colorSupported = paintsColor()
			loaded = true
			Log.d(
				TAG,
				"loaded ${packs.sumOf { it.icons.size }} icons in ${packs.size} packs " +
					"in ${System.currentTimeMillis() - start} ms, color=$colorSupported"
			)
		}
	}

	/**
	 * The pack icon an icon class names, or null when the class does not belong
	 * to a bundled pack. Accepts "fl fl-rocket" as well as a bare "fl-rocket".
	 */
	fun find(iconClass: String): PackIcon? {
		val tokens = iconClass.trim().split(whitespace)
		val pack = tokens.firstNotNullOfOrNull { packsByPrefix[it] }
			?: tokens.firstNotNullOfOrNull { token -> packs.firstOrNull { token.startsWith("${it.prefix}-") } }
			?: return null
		val name = tokens.firstOrNull { it != pack.prefix && pack.icons.containsKey(it) } ?: return null
		return pack.icons[name]
	}

	/** Like [find], but null as well where the device does not paint the packs in color. */
	fun resolve(iconClass: String, context: Context): PackIcon? {
		ensureLoaded(context)
		if (!colorSupported) return null
		return find(iconClass)?.takeIf { it.pack.typeface != null }
	}

	/** All pack icons in pack order, for the picker; empty where the device does not paint them. */
	fun pickerIcons(): List<PackIcon> {
		if (!colorSupported) return emptyList()
		return packs.filter { it.typeface != null }.flatMap { it.icons.values }
	}

	internal fun typefaceOf(icon: PackIcon): Typeface = icon.pack.typeface ?: Typeface.DEFAULT

	/**
	 * Whether this device paints the COLRv1 layers of the pack fonts, found out
	 * once by drawing a solid red pack icon: Android 10 draws nothing there,
	 * Android 14 and 15 draw the color. Where color is missing, pack icons are
	 * treated like unknown icon classes instead of leaving empty squares.
	 */
	private fun paintsColor(): Boolean {
		val probe = packs.firstNotNullOfOrNull { pack ->
			pack.icons["fl-red-circle"]?.takeIf { pack.typeface != null }
		} ?: return true
		val size = 64
		val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
		val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
			typeface = probe.pack.typeface
			textSize = 48f
			color = Color.WHITE
		}
		Canvas(bitmap).drawText(probe.glyph, 8f, 56f, paint)
		val pixels = IntArray(size * size)
		bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
		val hsv = FloatArray(3)
		return pixels.any {
			Color.colorToHSV(it, hsv)
			hsv[1] > 0.5f && hsv[2] > 0.5f
		}
	}
}
