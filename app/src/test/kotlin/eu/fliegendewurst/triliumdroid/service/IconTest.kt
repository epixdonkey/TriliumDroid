package eu.fliegendewurst.triliumdroid.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IconTest {

	@Test
	fun boxiconsLookup() {
		assertEquals("\uead6", Icon.getUnicodeCharacter("bx bx-file-blank"))
		assertEquals("\uebeb", Icon.getUnicodeCharacter("bx bx-rocket"))
		assertEquals("\uee95", Icon.getUnicodeCharacter("bx bxs-rocket"))

		// anything else is not a boxicon
		assertNull(Icon.getUnicodeCharacter("fl fl-rocket"))
		assertNull(Icon.getUnicodeCharacter("mat mat_globe"))
	}

	@Test
	fun boxiconsOfThePickerAreSortedByName() {
		assertEquals(1634, Icon.boxicons.size)
		assertTrue(Icon.boxicons.zipWithNext { a, b -> a.first < b.first }.all { it })
		for ((cssClass, glyph) in Icon.boxicons) {
			assertEquals(cssClass, glyph, Icon.getUnicodeCharacter(cssClass))
		}
	}
}
