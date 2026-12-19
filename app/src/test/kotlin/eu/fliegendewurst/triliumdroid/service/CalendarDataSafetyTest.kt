package eu.fliegendewurst.triliumdroid.service

import eu.fliegendewurst.triliumdroid.data.NoteId
import eu.fliegendewurst.triliumdroid.database.Branches
import eu.fliegendewurst.triliumdroid.database.Notes
import eu.fliegendewurst.triliumdroid.database.Tree
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Data-safety invariants of the unattended calendar maintenance and of note
 * deletion, checked against a real database running the production code.
 */
class CalendarDataSafetyTest : TestDatabase() {
	/**
	 * The phone created the day note offline; the desktop created the same
	 * day's note and wrote journal entries into it. The post-sync tidy-up runs
	 * BEFORE the tree rebuild, so the pulled note is not in the cache and its
	 * children are unknown there.
	 */
	@Test
	fun tidyUpKeepsPulledDuplicateAndItsChildren() = runBlocking {
		pullPhoneDay()
		Tree.getTreeData("")
		pullDesktopDay()

		DateNotes.tidyUpDateNotes()

		assertNothingLost("desktop journal", "entry one", "entry two")
		assertEquals("the day still has two date notes", 1, notesWithLabel("dateNote", DAY).size)
	}

	/** Same as above with a warm cache: the duplicate's own content must survive too. */
	@Test
	fun tidyUpKeepsDuplicateContentEvenWithAWarmCache() = runBlocking {
		pullPhoneDay()
		pullDesktopDay()
		Tree.getTreeData("")

		DateNotes.tidyUpDateNotes()

		assertNothingLost("desktop journal", "entry one", "entry two")
		assertEquals("the day still has two date notes", 1, notesWithLabel("dateNote", DAY).size)
	}

	/** A whole month disappeared the same way when two month notes existed. */
	@Test
	fun tidyUpKeepsPulledDuplicateMonthAndItsDays() = runBlocking {
		pullNote(MONTH_PHONE, MONTH_TITLE)
		pullLabel("attr_month_phone", MONTH_PHONE, "monthNote", MONTH_LABEL)
		pullBranch("${YEAR}_$MONTH_PHONE", MONTH_PHONE, YEAR)
		Tree.getTreeData("")
		pullNote(MONTH_DESKTOP, MONTH_TITLE)
		pullLabel("attr_month_desktop", MONTH_DESKTOP, "monthNote", MONTH_LABEL)
		pullBranch("${YEAR}_$MONTH_DESKTOP", MONTH_DESKTOP, YEAR)
		for (day in 1..3) {
			pullNote("B0000000001$day", "journal day $day", "journal day $day")
			pullBranch("${MONTH_DESKTOP}_B0000000001$day", "B0000000001$day", MONTH_DESKTOP)
		}

		DateNotes.tidyUpDateNotes()

		assertNothingLost("journal day 1", "journal day 2", "journal day 3")
		assertEquals("the month still has two month notes", 1, notesWithLabel("monthNote", MONTH_LABEL).size)
	}

	/**
	 * Only the phone's note has content: it must be the one the calendar opens,
	 * the empty desktop note becomes its child.
	 */
	@Test
	fun tidyUpLetsTheNoteWithContentSurvive() = runBlocking {
		pullPhoneDay(content = "typed on the phone")
		pullNote(DAY_DESKTOP, DAY_TITLE)
		pullLabel("attr_day_desktop", DAY_DESKTOP, "dateNote", DAY)
		pullBranch("${MONTH}_$DAY_DESKTOP", DAY_DESKTOP, MONTH)
		Tree.getTreeData("")

		DateNotes.tidyUpDateNotes()

		assertNothingLost("typed on the phone")
		assertEquals(listOf(DAY_PHONE), notesWithLabel("dateNote", DAY))
	}

	/**
	 * Deleting a note deletes its whole subtree, as on the desktop -- decided in
	 * the database, not in a cache that may not know the children.
	 */
	@Test
	fun deleteNoteRemovesTheWholeSubtree() = runBlocking {
		pullDesktopDay()
		val branch = Branches.loadBranch(NoteId(MONTH), NoteId(DAY_DESKTOP))!!

		assertTrue(Notes.deleteNote(branch))

		assertEquals(setOf(DAY_DESKTOP, ENTRY_ONE, ENTRY_TWO), deletedNotes())
		assertEquals("deletion left invisible orphans", liveNotes(), notesInTree())
	}

	/**
	 * The note's own deletion must be registered for sync under its real id
	 * (it used to be registered as "DELETED", so only the branch deletion
	 * reached the server and the note stayed alive there without any parent).
	 */
	@Test
	fun deletedNoteIsRegisteredForSyncUnderItsRealId() = runBlocking {
		pullNote(ENTRY_ONE, "entry one", "entry one")
		pullBranch("${MONTH}_$ENTRY_ONE", ENTRY_ONE, MONTH)
		Tree.getTreeData("")
		val pushedUpTo = scalar("SELECT COALESCE(MAX(id), 0) FROM entity_changes")!!

		assertTrue(Notes.deleteNote(Branches.loadBranch(NoteId(MONTH), NoteId(ENTRY_ONE))!!))

		val pending = rows(
			"SELECT entityName, entityId FROM entity_changes WHERE isSynced = 1 AND id > ?",
			pushedUpTo
		)
		assertTrue(
			"note deletion not registered: $pending",
			pending.any { it[0] == "notes" && it[1] == ENTRY_ONE }
		)
		assertTrue("bogus DELETED entity change: $pending", pending.none { it[1] == "DELETED" })
	}

	/** Title normalization is a rename and nothing else. */
	@Test
	fun tidyUpRenamesWithoutTouchingAnythingElse() = runBlocking {
		pullNote(DAY_DESKTOP, "04 - piątek")
		pullLabel("attr_day_desktop", DAY_DESKTOP, "dateNote", DAY)
		pullBranch("${MONTH}_$DAY_DESKTOP", DAY_DESKTOP, MONTH)
		Tree.getTreeData("")

		DateNotes.tidyUpDateNotes()

		assertNothingLost()
		assertEquals(DAY_TITLE, titleOf(DAY_DESKTOP))
	}
}
