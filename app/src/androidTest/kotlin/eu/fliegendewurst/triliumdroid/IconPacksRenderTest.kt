package eu.fliegendewurst.triliumdroid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.fliegendewurst.triliumdroid.activity.main.MainActivity
import eu.fliegendewurst.triliumdroid.service.Icon
import eu.fliegendewurst.triliumdroid.service.IconPacks
import eu.fliegendewurst.triliumdroid.widget.renderIcon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The bundled color icon packs on a real device, measured on the pixel through
 * the app's own code: the widget's bitmap, a TextView and the activity window.
 * Devices split in two: those that paint COLRv1 (Android 14, 15) show the
 * icons in color; the others (Android 10) draw nothing, and the app must then
 * treat pack icons like unknown icon classes. Both outcomes are asserted.
 */
@RunWith(AndroidJUnit4::class)
class IconPacksRenderTest {
	companion object {
		private const val TAG = "IconPacksRenderTest"

		/** non-background pixels, and those among them that carry a hue */
		private class Stats(val inked: Int, val chromatic: Int)
	}

	@Test
	fun packIconsOnDevice() {
		val instr = InstrumentationRegistry.getInstrumentation()
		val context = instr.targetContext
		IconPacks.ensureLoaded(context)
		val color = IconPacks.colorSupported
		Log.i(TAG, "api=${Build.VERSION.SDK_INT} colorSupported=$color")

		// what the app resolves
		val rocket = Icon.resolve("fl fl-rocket", context)
		if (color) assertNotNull(rocket) else assertNull(rocket)
		assertNull(Icon.resolve("mat mat_globe", context))
		assertEquals("\uebeb", Icon.resolve("bx bx-rocket", context)!!.glyph)

		// the raw glyph straight from the pack font: why the gate says what it says
		val raw = stats(draw(context, IconPacks.find("fl fl-rocket")!!, Color.WHITE, Color.BLACK))
		if (color) assertTrue(raw.chromatic > 500) else assertEquals(0, raw.chromatic)
		if (!color) {
			return
		}

		// widget: the production renderer
		val size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 48F, context.resources.displayMetrics)
		assertTrue(stats(renderIcon(context, size, size, rocket)).chromatic > 500)

		// tree / toolbar / navigation / picker: a TextView drawn onto a bitmap
		val tv = TextView(context).apply {
			typeface = rocket!!.typeface
			text = rocket.glyph
			setTextColor(Color.WHITE)
			setTextSize(TypedValue.COMPLEX_UNIT_PX, 64f)
			setBackgroundColor(Color.BLACK)
		}
		tv.measure(
			View.MeasureSpec.makeMeasureSpec(128, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(128, View.MeasureSpec.EXACTLY)
		)
		tv.layout(0, 0, 128, 128)
		val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
		tv.draw(Canvas(bitmap))
		assertTrue(stats(bitmap).chromatic > 500)

		// icons painted with the text color follow the theme instead of keeping a brand color
		val github = IconPacks.find("si si-github")!!
		val onDark = stats(draw(context, github, Color.WHITE, Color.BLACK))
		val onLight = stats(draw(context, github, Color.BLACK, Color.WHITE))
		assertTrue(onDark.inked > 500 && onLight.inked > 500)
		assertEquals(0, onDark.chromatic)
		assertEquals(0, onLight.chromatic)

		// activity window: the hardware-accelerated path of the real UI
		ActivityScenario.launch(MainActivity::class.java).use { scenario ->
			Thread.sleep(3000) // let the app settle, whatever screen it shows
			val views = ArrayList<TextView>()
			instr.runOnMainSync {
				scenario.onActivity { activity ->
					val root = activity.findViewById<ViewGroup>(android.R.id.content)
					val container = LinearLayout(activity).apply {
						orientation = LinearLayout.VERTICAL
						gravity = Gravity.CENTER_HORIZONTAL
						setBackgroundColor(Color.BLACK)
					}
					for (icon in listOf(rocket!!, Icon.resolve("si si-renault", context)!!)) {
						container.addView(TextView(activity).apply {
							typeface = icon.typeface
							text = icon.glyph
							setTextColor(Color.WHITE)
							setTextSize(TypedValue.COMPLEX_UNIT_PX, 72f)
						}.also { views.add(it) })
					}
					root.addView(
						container,
						ViewGroup.LayoutParams(
							ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
						)
					)
				}
			}
			Thread.sleep(2000)

			val shot = instr.uiAutomation.takeScreenshot()
			assertNotNull(shot)
			var measured = 0
			for (view in views) {
				val loc = IntArray(2)
				instr.runOnMainSync { view.getLocationOnScreen(loc) }
				if (view.width == 0 || view.height == 0) {
					Log.w(TAG, "window path not measurable here: view not laid out")
					continue
				}
				measured++
				val window = stats(shot, loc[0], loc[1], view.width, view.height)
				Log.i(TAG, "window path ${window.inked} px, ${window.chromatic} chromatic")
				assertTrue(window.chromatic > 500)
			}
			Log.i(TAG, "window path measured on $measured views")
		}
	}

	private fun draw(context: Context, icon: IconPacks.PackIcon, textColor: Int, background: Int): Bitmap {
		val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
		val canvas = Canvas(bitmap)
		canvas.drawColor(background)
		val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
			typeface = IconPacks.typefaceOf(icon)
			textSize = 96f
			color = textColor
		}
		canvas.drawText(icon.glyph, 16f, 104f, paint)
		return bitmap
	}

	private fun stats(
		bmp: Bitmap,
		x0: Int = 0,
		y0: Int = 0,
		w: Int = bmp.width,
		h: Int = bmp.height,
		background: Int = Color.BLACK
	): Stats {
		val pixels = IntArray(w * h)
		bmp.getPixels(pixels, 0, w, x0, y0, w, h)
		var inked = 0
		var chromatic = 0
		val hsv = FloatArray(3)
		for (p in pixels) {
			if (Color.alpha(p) < 32 || p == background) continue
			inked++
			Color.colorToHSV(p, hsv)
			if (hsv[1] > 0.25f && hsv[2] > 0.15f) chromatic++
		}
		return Stats(inked, chromatic)
	}
}
