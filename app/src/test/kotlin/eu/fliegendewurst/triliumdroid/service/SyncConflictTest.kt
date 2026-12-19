package eu.fliegendewurst.triliumdroid.service

import eu.fliegendewurst.triliumdroid.database.Blobs
import eu.fliegendewurst.triliumdroid.database.Notes
import eu.fliegendewurst.triliumdroid.sync.Sync
import eu.fliegendewurst.triliumdroid.util.Preferences
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * A note edited on the phone while offline, and on the desktop in the
 * meantime: the pull runs before the push, so the server's version replaces
 * the local one -- which must not be lost silently.
 */
@OptIn(ExperimentalEncodingApi::class)
class SyncConflictTest : TestDatabase() {
	companion object {
		private const val SERVER_UTC = "2026-12-04 12:00:00.000Z"
		private const val COPY_TITLE = "entry one (local edit before sync conflict)"
	}

	@Test
	fun offlineEditOverwrittenByTheServerIsKeptAsChildNote() = runBlocking {
		pullNote(ENTRY_ONE, "entry one", "original")
		pullBranch("${MONTH}_$ENTRY_ONE", ENTRY_ONE, MONTH)
		editLocally(ENTRY_ONE, "<p>typed on the phone offline</p>")

		assertApplied(serverVersion(ENTRY_ONE, "entry one", "<p>typed on the desktop</p>"), pushedUpTo = 0)

		assertEquals("<p>typed on the desktop</p>", contentOf(ENTRY_ONE))
		val copy = childNotes(ENTRY_ONE).single()
		assertEquals(COPY_TITLE, titleOf(copy))
		assertTrue(contentOf(copy)!!.contains("typed on the phone offline"))
		assertNothingLost()
		// the copy is a regular note on its way to the server
		assertTrue(rows("SELECT 1 FROM entity_changes WHERE entityName = 'notes' AND entityId = ?", copy).isNotEmpty())
	}

	/** Nothing to keep when our change had been pushed before (no conflict). */
	@Test
	fun nothingIsKeptWhenTheLocalChangeWasAlreadyPushed() = runBlocking {
		pullNote(ENTRY_ONE, "entry one", "original")
		pullBranch("${MONTH}_$ENTRY_ONE", ENTRY_ONE, MONTH)
		editLocally(ENTRY_ONE, "<p>typed on the phone</p>")
		val pushedUpTo = scalar("SELECT COALESCE(MAX(id), 0) FROM entity_changes")!!

		assertApplied(serverVersion(ENTRY_ONE, "entry one", "<p>typed on the desktop</p>"), pushedUpTo.toInt())

		assertEquals("<p>typed on the desktop</p>", contentOf(ENTRY_ONE))
		assertEquals(emptyList<String>(), childNotes(ENTRY_ONE))
	}

	/** Deleted on the desktop while edited here: the edit is kept under the former parent. */
	@Test
	fun editOfANoteDeletedByTheServerIsKeptUnderTheParent() = runBlocking {
		pullNote(ENTRY_ONE, "entry one", "original")
		pullBranch("${MONTH}_$ENTRY_ONE", ENTRY_ONE, MONTH)
		editLocally(ENTRY_ONE, "<p>typed on the phone offline</p>")

		assertApplied(serverVersion(ENTRY_ONE, "entry one", "original", deleted = true), pushedUpTo = 0)

		assertEquals(setOf(ENTRY_ONE), deletedNotes())
		val copy = childNotes(MONTH).filter { titleOf(it) == COPY_TITLE }.single()
		assertTrue(contentOf(copy)!!.contains("typed on the phone offline"))
		assertEquals("the kept edit is not visible in the tree", liveNotes(), notesInTree())
	}

	/** Erased on the server while edited here: same thing. */
	@Test
	fun editOfANoteErasedByTheServerIsKeptUnderTheParent() = runBlocking {
		pullNote(ENTRY_ONE, "entry one", "original")
		pullBranch("${MONTH}_$ENTRY_ONE", ENTRY_ONE, MONTH)
		editLocally(ENTRY_ONE, "<p>typed on the phone offline</p>")

		assertApplied(erased("notes", ENTRY_ONE), pushedUpTo = 0)

		assertTrue("note row should be erased", rows("SELECT 1 FROM notes WHERE noteId = ?", ENTRY_ONE).isEmpty())
		val copy = childNotes(MONTH).filter { titleOf(it) == COPY_TITLE }.single()
		assertTrue(contentOf(copy)!!.contains("typed on the phone offline"))
		assertNothingLost("typed on the phone offline")
	}

	/** Notes that are not HTML are kept byte for byte, under a blob of their own. */
	@Test
	fun codeNoteIsKeptByteForByte() = runBlocking {
		pullNote(ENTRY_ONE, "script", "print('old')")
		database().execSQL("UPDATE notes SET type = 'code', mime = 'text/x-python' WHERE noteId = ?", arrayOf(ENTRY_ONE))
		pullBranch("${MONTH}_$ENTRY_ONE", ENTRY_ONE, MONTH)
		editLocally(ENTRY_ONE, "print('typed on the phone')", mime = "text/x-python")

		assertApplied(serverVersion(ENTRY_ONE, "script", "print('desktop')"), pushedUpTo = 0)

		assertEquals("print('desktop')", contentOf(ENTRY_ONE))
		val copy = childNotes(ENTRY_ONE).single()
		assertEquals("print('typed on the phone')", contentOf(copy))
		assertEquals("script (local edit before sync conflict)", titleOf(copy))
	}

	/** A blob the server erased is not removed while a live note still uses it. */
	@Test
	fun blobStillNeededLocallyIsNotErased() = runBlocking {
		pullNote(ENTRY_TWO, "entry two", "entry two")

		assertApplied(erased("blobs", Blobs.calcHash("entry two".encodeToByteArray(), false).id), pushedUpTo = 0)

		assertEquals("entry two", contentOf(ENTRY_TWO))
	}

	/**
	 * The sync's coroutine is what decides whether a chunk is applied at all.
	 * The check was once wired up the wrong way round, so that every pull was
	 * thrown away as "cancelled" while the unit tests stayed green.
	 */
	@Test
	fun pulledChunkIsAppliedWhileTheSyncRuns() = runBlocking {
		pullNote(ENTRY_ONE, "entry one", "original")
		pullBranch("${MONTH}_$ENTRY_ONE", ENTRY_ONE, MONTH)

		assertTrue(applyPulled(serverVersion(ENTRY_ONE, "entry one", "<p>from the desktop</p>"), pushedUpTo = 0, Job()))

		assertEquals("<p>from the desktop</p>", contentOf(ENTRY_ONE))
		assertEquals("the pull cursor advanced", "900", scalar("SELECT value FROM options WHERE name = 'lastSyncedPull'"))
	}

	/** Once the sync is cancelled the chunk is thrown away whole: nothing applied, cursor where it was. */
	@Test
	fun pulledChunkOfACancelledSyncIsNotApplied() = runBlocking {
		pullNote(ENTRY_ONE, "entry one", "original")
		pullBranch("${MONTH}_$ENTRY_ONE", ENTRY_ONE, MONTH)

		val completed = applyPulled(
			serverVersion(ENTRY_ONE, "entry one", "<p>from the desktop</p>"), pushedUpTo = 0, Job().apply { cancel() }
		)

		assertTrue("a cancelled pull must report itself as such", !completed)
		assertEquals("original", contentOf(ENTRY_ONE))
		assertEquals("no pull cursor written", emptyList<String>(), rows("SELECT value FROM options WHERE name = 'lastSyncedPull'").flatten())
	}

	// --- helpers -------------------------------------------------------------

	private suspend fun assertApplied(changes: JSONArray, pushedUpTo: Int) {
		assertTrue("chunk cancelled", applyPulled(changes, pushedUpTo, Job()))
	}

	/**
	 * What [Sync.sync] does with a pulled chunk, minus the network: apply it
	 * and keep the local versions it overwrote.
	 *
	 * @param job the job of the running sync, as the app's coroutine context carries it
	 * @return whether the chunk was applied completely
	 */
	private suspend fun applyPulled(changes: JSONArray, pushedUpTo: Int, job: Job): Boolean {
		val overwritten = mutableListOf<Notes.LocalNoteVersion>()
		val completed = Sync.applyChunk(
			database(), changes, 900, false, Preferences.instanceId(), pushedUpTo, overwritten, job as CoroutineContext
		)
		if (completed) {
			Notes.saveConflictingLocalVersions(overwritten)
		}
		return completed
	}

	/** What the editor does to a note while offline (see Notes.setNoteContent). */
	private fun editLocally(noteId: String, content: String, mime: String = "text/html") {
		val bytes = content.encodeToByteArray()
		val blobId = Blobs.calcHash(bytes, false).id
		upsert("blobs", "blobId" to blobId, "content" to bytes, "dateModified" to NOW, "utcDateModified" to UTC)
		database().execSQL("UPDATE notes SET blobId = ?, mime = ? WHERE noteId = ?", arrayOf(blobId, mime, noteId))
		upsert(
			"entity_changes", "entityName" to "notes", "entityId" to noteId, "hash" to "local", "isErased" to 0,
			"changeId" to "local-notes-$noteId", "componentId" to "Android", "instanceId" to Preferences.instanceId(),
			"isSynced" to 1, "utcDateChanged" to UTC
		)
	}

	/** The server's newer version of a note, as records like the server sends them. */
	private fun serverVersion(
		noteId: String,
		title: String,
		content: String,
		deleted: Boolean = false
	): JSONArray {
		val bytes = content.encodeToByteArray()
		val blobId = Blobs.calcHash(bytes, false).id
		val changes = JSONArray()
		val record = { entityName: String, entityId: String, entity: JSONObject ->
			changes.put(
				JSONObject()
					.put(
						"entityChange",
						JSONObject().put("entityName", entityName).put("entityId", entityId).put("hash", "server")
							.put("isErased", 0).put("changeId", "server-$entityName-$entityId")
							.put("componentId", "desktop").put("instanceId", "desktop").put("isSynced", 1)
							.put("utcDateChanged", SERVER_UTC)
					)
					.put("entity", entity)
			)
		}
		val blob = JSONObject().put("blobId", blobId).put("content", Base64.encode(bytes))
			.put("dateModified", NOW).put("utcDateModified", UTC)
		val note = JSONObject().put("noteId", noteId).put("title", title).put("isProtected", 0).put("type", "text")
			.put("mime", "text/html").put("blobId", blobId).put("isDeleted", if (deleted) 1 else 0)
			.put("deleteId", JSONObject.NULL).put("dateCreated", NOW).put("dateModified", NOW)
			.put("utcDateCreated", UTC).put("utcDateModified", SERVER_UTC)
		record("blobs", blobId, blob)
		record("notes", noteId, note)
		return changes
	}

	/** The server telling us an entity was erased. */
	private fun erased(entityName: String, entityId: String): JSONArray = JSONArray().put(
		JSONObject().put(
			"entityChange",
			JSONObject().put("entityName", entityName).put("entityId", entityId).put("hash", "server")
				.put("isErased", 1).put("changeId", "server-erased-$entityName-$entityId")
				.put("componentId", "desktop").put("instanceId", "desktop").put("isSynced", 1)
				.put("utcDateChanged", SERVER_UTC)
		)
	)
}
