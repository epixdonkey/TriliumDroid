package eu.fliegendewurst.triliumdroid.service

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * A real SQLite database with the production schema, filled the way sync
 * fills it: rows arrive with REPLACE and are cached only by the next tree
 * rebuild. The calendar skeleton (root, calendar, year 2026, month 2026-12)
 * is already there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
abstract class TestDatabase {
	companion object {
		const val CAL = "calroot00000"
		const val YEAR = "y00000000000"
		const val MONTH = "m00000000000"
		const val MONTH_PHONE = "A00000000005"
		const val MONTH_DESKTOP = "B00000000006"

		/** created by the phone while it was offline; sorts before the desktop's */
		const val DAY_PHONE = "A00000000001"
		const val DAY_DESKTOP = "B00000000002"
		const val ENTRY_ONE = "B00000000003"
		const val ENTRY_TWO = "B00000000004"

		const val DAY = "2026-12-04"
		const val MONTH_LABEL = "2026-12"
		const val DAY_TITLE = "04 - Friday"
		const val MONTH_TITLE = "12 - December"

		const val NOW = "2026-12-04 10:00:00.000+0000"
		const val UTC = "2026-12-04 10:00:00.000Z"
	}

	lateinit var context: Context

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

	// --- fixtures: rows arrive the way sync applies them ---------------------

	fun database() = runBlocking { DB.internalGetDatabase()!! }

	fun upsert(table: String, vararg values: Pair<String, Any?>) {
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

	fun putOption(name: String, value: String) = upsert(
		"options", "name" to name, "value" to value, "isSynced" to 1, "utcDateModified" to UTC
	)

	fun noteRow(id: String, title: String, blobId: String) = arrayOf(
		"noteId" to id, "title" to title, "isProtected" to 0, "type" to "text", "mime" to "text/html",
		"blobId" to blobId, "isDeleted" to 0, "deleteId" to null, "dateCreated" to NOW, "dateModified" to NOW,
		"utcDateCreated" to UTC, "utcDateModified" to UTC
	)

	fun pullNote(id: String, title: String, content: String? = null) {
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
		upsert("notes", *noteRow(id, title, blobId))
	}

	fun pullBranch(id: String, note: String, parent: String) = upsert(
		"branches", "branchId" to id, "noteId" to note, "parentNoteId" to parent, "notePosition" to 0,
		"prefix" to null, "isExpanded" to 0, "isDeleted" to 0, "deleteId" to null, "utcDateModified" to UTC
	)

	fun pullLabel(id: String, note: String, name: String, value: String = "") = upsert(
		"attributes", "attributeId" to id, "noteId" to note, "type" to "label", "name" to name,
		"value" to value, "position" to 10, "utcDateModified" to UTC, "isDeleted" to 0, "deleteId" to null,
		"isInheritable" to 0
	)

	/** The phone's offline day note, cached by the tree in use at that time. */
	fun pullPhoneDay(content: String? = null) {
		pullNote(DAY_PHONE, DAY_TITLE, content)
		pullLabel("attr_day_phone", DAY_PHONE, "dateNote", DAY)
		pullBranch("${MONTH}_$DAY_PHONE", DAY_PHONE, MONTH)
	}

	/** The desktop's note for the same day, pulled by the next sync. */
	fun pullDesktopDay() {
		pullNote(DAY_DESKTOP, DAY_TITLE, "desktop journal")
		pullLabel("attr_day_desktop", DAY_DESKTOP, "dateNote", DAY)
		pullBranch("${MONTH}_$DAY_DESKTOP", DAY_DESKTOP, MONTH)
		pullNote(ENTRY_ONE, "entry one", "entry one")
		pullBranch("${DAY_DESKTOP}_$ENTRY_ONE", ENTRY_ONE, DAY_DESKTOP)
		pullNote(ENTRY_TWO, "entry two", "entry two")
		pullBranch("${DAY_DESKTOP}_$ENTRY_TWO", ENTRY_TWO, DAY_DESKTOP)
	}

	// --- state inspection ----------------------------------------------------

	fun rows(sql: String, vararg args: String): List<List<String?>> = database()
		.rawQuery(sql, args).use {
			val columns = it.columnCount
			val result = mutableListOf<List<String?>>()
			while (it.moveToNext()) {
				result.add((0 until columns).map { column -> if (it.isNull(column)) null else it.getString(column) })
			}
			result
		}

	fun scalar(sql: String, vararg args: String): String? =
		rows(sql, *args).firstOrNull()?.firstOrNull()

	fun liveNotes() = rows("SELECT noteId FROM notes WHERE isDeleted = 0").map { it[0]!! }.toSet()

	fun deletedNotes() = rows("SELECT noteId FROM notes WHERE isDeleted = 1").map { it[0]!! }.toSet()

	/** Notes reachable from the root through live branches: what the tree shows. */
	fun notesInTree() = rows(
		"WITH RECURSIVE sub(noteId) AS (SELECT 'root' UNION SELECT branches.noteId FROM branches " +
			"INNER JOIN sub ON branches.parentNoteId = sub.noteId " +
			"INNER JOIN notes ON notes.noteId = branches.noteId " +
			"WHERE branches.isDeleted = 0 AND notes.isDeleted = 0) " +
			"SELECT noteId FROM sub"
	).map { it[0]!! }.toSet()

	fun notesWithLabel(name: String, value: String) = rows(
		"SELECT notes.noteId FROM notes INNER JOIN attributes USING (noteId) WHERE attributes.name = ? " +
			"AND attributes.value = ? AND attributes.isDeleted = 0 AND notes.isDeleted = 0", name, value
	).map { it[0]!! }

	fun contentsOfLiveNotes() = rows(
		"SELECT CAST(blobs.content AS TEXT) FROM notes INNER JOIN blobs USING (blobId) WHERE notes.isDeleted = 0"
	).map { it[0] ?: "" }

	fun titleOf(noteId: String): String? = scalar("SELECT title FROM notes WHERE noteId = ?", noteId)

	fun contentOf(noteId: String): String? = scalar(
		"SELECT CAST(blobs.content AS TEXT) FROM notes INNER JOIN blobs USING (blobId) WHERE notes.noteId = ?", noteId
	)

	fun childNotes(noteId: String): List<String> = rows(
		"SELECT noteId FROM branches WHERE parentNoteId = ? AND isDeleted = 0", noteId
	).map { it[0]!! }

	/** Unattended maintenance must never delete anything, and everything live must stay visible. */
	fun assertNothingLost(vararg textsThatMustSurvive: String) {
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
