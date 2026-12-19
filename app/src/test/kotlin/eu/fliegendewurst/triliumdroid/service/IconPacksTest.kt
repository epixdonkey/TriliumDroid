package eu.fliegendewurst.triliumdroid.service

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The bundled color icon packs, loaded from the real assets. Robolectric
 * paints nothing, so the color probe finds no color here and the app behaves
 * like on a device without COLRv1 support -- which is tested as that case.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IconPacksTest {
	private val context: Context = RuntimeEnvironment.getApplication()

	@Before
	fun load() {
		IconPacks.ensureLoaded(context)
	}

	@Test
	fun everyPackIsBundled() {
		assertEquals("di,dev,ex,fc,fl,fs,mat,sh,si", IconPacks.packs.joinToString(",") { it.prefix })
		assertEquals(11534, IconPacks.packs.sumOf { it.icons.size })
		assertEquals(1568, IconPacks.packs.single { it.prefix == "fl" }.icons.size)
	}

	@Test
	fun classResolvesThroughItsPack() {
		val rocket = IconPacks.find("fl fl-rocket")!!
		assertEquals("fl", rocket.pack.prefix)
		assertEquals("fl-rocket", rocket.name)
		assertEquals("fl fl-rocket", rocket.cssClass)
		assertEquals("rocket", rocket.label)
		// one supplementary-plane code point: two UTF-16 chars
		assertEquals(2, rocket.glyph.length)
		assertTrue(rocket.terms.contains("rocket"))

		// the same icon written more loosely
		assertEquals(rocket, IconPacks.find("fl-rocket"))
		assertEquals(rocket, IconPacks.find("  fl   fl-rocket "))

		assertEquals("mat", IconPacks.find("mat mat-json")!!.pack.prefix)
		assertEquals("sh", IconPacks.find("sh sh-proxmox")!!.pack.prefix)
	}

	@Test
	fun theSameCodePointInTwoPacksIsTwoIcons() {
		val fs = IconPacks.find("fs fs-add-circle")!!
		val fl = IconPacks.find("fl fl-1st-place-medal")!!
		// both packs number this icon U+F0000 (one supplementary code point = two UTF-16 chars):
		// the pack, not the glyph, tells them apart
		assertEquals(0xF0000, Character.codePointAt(fs.glyph, 0))
		assertEquals(0xF0000, Character.codePointAt(fl.glyph, 0))
		assertEquals(fs.glyph, fl.glyph)
		assertNotEquals(fs.pack, fl.pack)
	}

	@Test
	fun unknownClassesStayUnknown() {
		assertNull(IconPacks.find("bx bx-rocket"))
		assertNull(IconPacks.find("fl fl-does-not-exist"))
		// the Material Symbols pack that this fork used to bundle
		assertNull(IconPacks.find("mat mat_globe"))
		assertNull(IconPacks.find("fl"))
		assertNull(IconPacks.find(""))
	}

	@Test
	fun searchTermsCoverKeywords() {
		val icons = IconPacks.packs.flatMap { it.icons.values }
		// the manifest lists "Docker" and "docker"; the app keeps the lowercase form only
		assertTrue(icons.any { it.name == "sh-docker" && it.terms.contains("\ndocker\n") && it.label == "Docker" })
		assertTrue(icons.any { it.name == "fl-rocket" && it.terms.contains("rocket") })
		assertTrue(icons.none { it.terms != it.terms.lowercase() })
	}

	@Test
	fun withoutColorThePacksAreLeftOut() {
		assertFalse(IconPacks.colorSupported)
		assertNull(IconPacks.resolve("fl fl-rocket", context))
		assertTrue(IconPacks.pickerIcons().isEmpty())
	}

	@Test
	fun withoutColorBoxiconsStillResolve() {
		val icon = Icon.resolve("bx bx-rocket", context)!!
		assertEquals("\uebeb", icon.glyph)
		// boxicons were looked up trimmed before the packs existed
		assertEquals("\uebeb", Icon.resolve("  bx bx-rocket ", context)!!.glyph)
		assertNull(Icon.resolve("fl fl-rocket", context))
		assertNull(Icon.resolve("mat mat_globe", context))
		assertNotNull(icon.typeface)
	}
}
