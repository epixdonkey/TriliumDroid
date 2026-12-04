package eu.fliegendewurst.triliumdroid.service

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import eu.fliegendewurst.triliumdroid.data.NoteId
import eu.fliegendewurst.triliumdroid.database.Attributes
import eu.fliegendewurst.triliumdroid.database.Blobs
import eu.fliegendewurst.triliumdroid.database.Branches
import eu.fliegendewurst.triliumdroid.database.Cache.Versions
import eu.fliegendewurst.triliumdroid.database.DB
import eu.fliegendewurst.triliumdroid.database.Notes
import eu.fliegendewurst.triliumdroid.database.Tree
import eu.fliegendewurst.triliumdroid.util.Preferences
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * Data-safety invariants of the unattended calendar maintenance (and of note
 * deletion in general), checked against a real SQLite database running the
 * production code. The fixtures mimic what sync leaves behind: rows arrive
 * with REPLACE and are cached only by the next tree rebuild.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CalendarDataSafetyTest {
	companion object {
		private const val CAL = "calroot00000"
		private const val YEAR = "y00000000000"
		private const val MONTH = "m00000000000"
		private const val MONTH_PHONE = "A00000000005"
		private const val MONTH_DESKTOP = "B00000000006"

		/** created by the phone while it was offline; sorts before the desktop's */
		private const val DAY_PHONE = "A00000000001"
		private const val DAY_DESKTOP = "B00000000002"
		private const val ENTRY_ONE = "B00000000003"
		private const val ENTRY_TWO = "B00000000004"

		private const val DAY = "2026-12-04"
		private const val MONTH_LABEL = "2026-12"
		private const val DAY_TITLE = "04 - Friday"
		private const val MONTH_TITLE = "12 - December"

		private const val NOW = "2026-12-04 10:00:00.000+0000"
		private const val UTC = "2026-12-04 10:00:00.000Z"
	}

	private lateinit var context: Context

	@Before
	fun setUp() {
		Locale.setDefault(Locale.ENGLISH)
		DB.closeDatabase()
		Notes.clearCache()
		Branches.branches.clear()
		context = RuntimeEnvironment.getApplication()
		context.deleteDatabase(Versions.DATABASE_NAME)
		DB.applicationContext = context
		Preferences.init(context)
		runBlocking {
			DB.initializeDatabase(context)
			// options, as synced from the server
			putOption("formattingLocale", "en")
			putOption("revisionSnapshotTimeInterval", "600")
			// skeleton of the calendar, as left by the initial sync
			pullNote("root", "root")
			pullBranch("none_root", "root", "none")
			pullNote(CAL, "Calendar")
			pullLabel("attr_cal", CAL, "calendarRoot")
			pullBranch("root_$CAL", CAL, "root")
			pullNote(YEAR, "2026")
			pullLabel("attr_year", YEAR, "yearNote", "2026")
			pullBranch("${CAL}_$YEAR", YEAR, CAL)
			pullNote(MONTH, MONTH_TITLE)
			pullLabel("attr_month", MONTH, "monthNote", MONTH_LABEL)
			pullBranch("${YEAR}_$MONTH", MONTH, YEAR)
			Tree.getTreeData("")
		}
	}

	@After
	fun tearDown() {
		DB.closeDatabase()
		Notes.clearCache()
		Branches.branches.clear()
	}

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
		assertFalse("bogus DELETED entity change: $pending", pending.any { it[1] == "DELETED" })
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
		assertEquals(DAY_TITLE, scalar("SELECT title FROM notes WHERE noteId = ?", DAY_DESKTOP))
	}

	// --- fixtures: rows arrive the way sync applies them ---------------------

	private fun database() = runBlocking { DB.internalGetDatabase()!! }

	private fun upsert(table: String, vararg values: Pair<String, Any?>) {
		val cv = ContentValues()
		for ((column, value) in values) {
			when (value) {
				null -> cv.putNull(column)
				is ByteArray -> cv.put(column, value)
				is Int -> cv.put(column, value)
				else -> cv.put(column, value.toString())
			}
		}
		database().insertWithOnConflict(table, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
	}

	private fun putOption(name: String, value: String) = upsert(
		"options", "name" to name, "value" to value, "isSynced" to 1, "utcDateModified" to UTC
	)

	private fun pullNote(id: String, title: String, content: String? = null) {
		val blobId = if (content == null) {
			Blobs.EMPTY_BLOB_ID.id
		} else {
			Blobs.calcHash(content.encodeToByteArray(), false).id.also {
				upsert(
					"blobs", "blobId" to it, "content" to content.encodeToByteArray(),
					"dateModified" to NOW, "utcDateModified" to UTC
				)
			}
		}
		upsert(
			"notes", "noteId" to id, "title" to title, "isProtected" to 0, "type" to "text",
			"mime" to "text/html", "blobId" to blobId, "isDeleted" to 0, "deleteId" to null,
			"dateCreated" to NOW, "dateModified" to NOW, "utcDateCreated" to UTC, "utcDateModified" to UTC
		)
	}

	private fun pullBranch(id: String, note: String, parent: String) = upsert(
		"branches", "branchId" to id, "noteId" to note, "parentNoteId" to parent, "notePosition" to 0,
		"prefix" to null, "isExpanded" to 0, "isDeleted" to 0, "deleteId" to null, "utcDateModified" to UTC
	)

	private fun pullLabel(id: String, note: String, name: String, value: String = "") = upsert(
		"attributes", "attributeId" to id, "noteId" to note, "type" to "label", "name" to name,
		"value" to value, "position" to 10, "utcDateModified" to UTC, "isDeleted" to 0, "deleteId" to null,
		"isInheritable" to 0
	)

	/** The phone's offline day note, cached by the tree in use at that time. */
	private fun pullPhoneDay(content: String? = null) {
		pullNote(DAY_PHONE, DAY_TITLE, content)
		pullLabel("attr_day_phone", DAY_PHONE, "dateNote", DAY)
		pullBranch("${MONTH}_$DAY_PHONE", DAY_PHONE, MONTH)
	}

	/** The desktop's note for the same day, pulled by the next sync. */
	private fun pullDesktopDay() {
		pullNote(DAY_DESKTOP, DAY_TITLE, "desktop journal")
		pullLabel("attr_day_desktop", DAY_DESKTOP, "dateNote", DAY)
		pullBranch("${MONTH}_$DAY_DESKTOP", DAY_DESKTOP, MONTH)
		pullNote(ENTRY_ONE, "entry one", "entry one")
		pullBranch("${DAY_DESKTOP}_$ENTRY_ONE", ENTRY_ONE, DAY_DESKTOP)
		pullNote(ENTRY_TWO, "entry two", "entry two")
		pullBranch("${DAY_DESKTOP}_$ENTRY_TWO", ENTRY_TWO, DAY_DESKTOP)
	}

	// --- state inspection ----------------------------------------------------

	private fun rows(sql: String, vararg args: String): List<List<String?>> = database()
		.rawQuery(sql, args).use {
			val columns = it.columnCount
			val result = mutableListOf<List<String?>>()
			while (it.moveToNext()) {
				result.add((0 until columns).map { column -> if (it.isNull(column)) null else it.getString(column) })
			}
			result
		}

	private fun scalar(sql: String, vararg args: String): String? =
		rows(sql, *args).firstOrNull()?.firstOrNull()

	private fun liveNotes() = rows("SELECT noteId FROM notes WHERE isDeleted = 0").map { it[0]!! }.toSet()

	private fun deletedNotes() = rows("SELECT noteId FROM notes WHERE isDeleted = 1").map { it[0]!! }.toSet()

	/** Notes reachable from the root through live branches: what the tree shows. */
	private fun notesInTree() = rows(
		"WITH RECURSIVE sub(noteId) AS (SELECT 'root' UNION SELECT branches.noteId FROM branches " +
			"INNER JOIN sub ON branches.parentNoteId = sub.noteId WHERE branches.isDeleted = 0) " +
			"SELECT noteId FROM sub"
	).map { it[0]!! }.toSet()

	private fun notesWithLabel(name: String, value: String) = rows(
		"SELECT notes.noteId FROM notes INNER JOIN attributes USING (noteId) WHERE attributes.name = ? " +
			"AND attributes.value = ? AND attributes.isDeleted = 0 AND notes.isDeleted = 0", name, value
	).map { it[0]!! }

	private fun contentsOfLiveNotes() = rows(
		"SELECT CAST(blobs.content AS TEXT) FROM notes INNER JOIN blobs USING (blobId) WHERE notes.isDeleted = 0"
	).map { it[0] ?: "" }

	/** Unattended maintenance must never delete anything, and everything live must stay visible. */
	private fun assertNothingLost(vararg textsThatMustSurvive: String) {
		val problems = mutableListOf<String>()
		deletedNotes().takeIf { it.isNotEmpty() }?.let { problems += "notes deleted in the background: $it" }
		(liveNotes() - notesInTree()).takeIf { it.isNotEmpty() }
			?.let { problems += "live notes no longer reachable from the tree: $it" }
		val contents = contentsOfLiveNotes()
		for (text in textsThatMustSurvive) {
			if (contents.none { it.contains(text) }) {
				problems += "content lost: '$text'"
			}
		}
		assertTrue(problems.joinToString("\n"), problems.isEmpty())
	}
}
