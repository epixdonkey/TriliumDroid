package eu.fliegendewurst.triliumdroid.database

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.core.database.getBlobOrNull
import androidx.core.database.getStringOrNull
import eu.fliegendewurst.triliumdroid.data.AttributeId
import eu.fliegendewurst.triliumdroid.data.Blob
import eu.fliegendewurst.triliumdroid.data.BlobId
import eu.fliegendewurst.triliumdroid.data.Branch
import eu.fliegendewurst.triliumdroid.data.BranchId
import eu.fliegendewurst.triliumdroid.data.Label
import eu.fliegendewurst.triliumdroid.data.Note
import eu.fliegendewurst.triliumdroid.data.NoteId
import eu.fliegendewurst.triliumdroid.data.Relation
import eu.fliegendewurst.triliumdroid.database.Cache.dateModified
import eu.fliegendewurst.triliumdroid.database.Cache.utcDateModified
import eu.fliegendewurst.triliumdroid.database.DB.CursorFactory
import eu.fliegendewurst.triliumdroid.database.DB.MAX_BLOB_SIZE
import eu.fliegendewurst.triliumdroid.service.ProtectedSession
import eu.fliegendewurst.triliumdroid.service.Util
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

object Notes {
	private const val TAG = "Notes"
	private const val LOCAL_VERSION_MARKER =
		"<p>Local version kept by TriliumDroid: the note was changed here before a newer change arrived from another device.</p>"
	private const val LOCAL_VERSION_TITLE_SUFFIX = " (local edit before sync conflict)"

	/**
	 * Unique root note of the note tree.
	 */
	val ROOT = NoteId("root")

	/**
	 * "Parent note" of the root note. Does not exist in the database!
	 * When used for [Branch.parentNote], indicates a note without parents.
	 */
	val NONE = NoteId("none")

	/**
	 * Root note of the Trilium-provided hidden notes.
	 */
	val HIDDEN = NoteId("_hidden")

	/**
	 * Root note of the user-provided hidden notes.
	 */
	val USER_HIDDEN = NoteId("_userHidden")

	val notes: MutableMap<NoteId, Note> = ConcurrentHashMap()

	init {
		notes[HiddenNotes.GEO_MAP_TEMPLATE.id] = HiddenNotes.GEO_MAP_TEMPLATE
	}

	fun clearCache() {
		notes.values.forEach { it.makeInvalid() }
		notes.clear()
	}

	suspend fun createChildNote(
		parentNote: Note,
		newNoteTitle: String?,
		type: String = "text",
		mime: String = "text/html"
	): Note {
		// create entries in notes, blobs, branches
		var newId = NoteId(DB.newId("notes", "noteId ") { Util.newNoteId() })
		val dateModified = dateModified()
		val utcDateModified = utcDateModified()

		val blob = Blobs.new(null)
		DB.insert(
			"notes",
			Pair("noteId", newId),
			Pair("title", newNoteTitle),
			Pair("isProtected", false),
			Pair("type", type),
			Pair("mime", mime),
			Pair("isDeleted", false),
			Pair("deleteId", null),
			Pair("dateCreated", dateModified),
			Pair("dateModified", dateModified),
			Pair("utcDateCreated", utcDateModified),
			Pair("utcDateModified", utcDateModified),
			Pair("blobId", blob.id)
		)
		// hash ["noteId", "title", "isProtected", "type", "mime", "blobId"]
		registerEntityChangeNote(
			Note(
				newId,
				mime,
				newNoteTitle ?: "",
				type,
				false,
				null,
				dateModified,
				dateModified,
				utcDateModified,
				utcDateModified,
				false,
				blob.id
			)
		)
		Branches.cloneNote(parentNote.id, newId)
		Tree.getTreeData("AND noteId = '$newId'")
		return getNote(newId)!!
	}

	suspend fun createSiblingNote(siblingNote: Note, newNoteTitle: String?): Note =
		withContext(Dispatchers.IO) {
			val parentNote = Branches.getNotePath(siblingNote.id)
			if (parentNote.size == 1) {
				// root note can't have siblings
				return@withContext createChildNote(siblingNote, newNoteTitle)
			}
			return@withContext createChildNote(getNote(parentNote[1].note)!!, newNoteTitle)
		}

	suspend fun getRootNote(): Note {
		val root = getNote(ROOT)
		if (root == null) {
			Log.e(TAG, "fatal: root note not found")
			throw IllegalStateException("fatal: root note not found")
		}
		return root
	}

	suspend fun getNotesByType(type: String): List<NoteId> = withContext(Dispatchers.IO) {
		val l = mutableListOf<NoteId>()
		DB.rawQuery("SELECT noteId FROM notes WHERE type = ?", arrayOf(type)).use {
			while (it.moveToNext()) {
				l.add(NoteId(it.getString(0)))
			}
		}
		return@withContext l
	}

	suspend fun getNote(id: NoteId): Note? {
		val note = notes[id]
		if (note != null && !note.invalid()) {
			return note
		}
		return getNoteInternal(id)
	}

	suspend fun getNoteWithContent(id: NoteId): Note? {
		val note = notes[id]
		if (note != null && !note.invalid() && note.content() != null) {
			return note
		}
		return getNoteInternal(id)
	}

	/**
	 * Like [getNote], but unconditionally reloads the note from the database,
	 * so labels and relations are populated -- cache entries created by the
	 * tree rebuild do not carry attributes.
	 */
	suspend fun getNoteWithRelations(id: NoteId): Note? =
		withContext(Dispatchers.IO) {
			getNoteInternal(id)
		}


	private suspend fun getNoteInternal(id: NoteId): Note? = withContext(Dispatchers.IO) {
		Log.d(TAG, "fetching note $id")
		var note: Note? = null
		CursorFactory.selectionArgs = arrayOf(id.id)
		val labels = mutableListOf<Label>()
		val relations = mutableListOf<Relation>()
		DB.rawQueryWithFactory(
			CursorFactory,
			"SELECT CASE WHEN LENGTH(content) > ${MAX_BLOB_SIZE - 256} THEN NULL ELSE content END as content," + // 0
					"mime," + // 1
					"title," + // 2
					"attributes.type," + // 3
					"attributes.name," + // 4
					"attributes.value," + // 5
					"notes.type," + // 6
					"notes.dateCreated," + // 7
					"notes.dateModified," + // 8
					"attributes.isInheritable," + // 9
					"attributes.isDeleted, " + // 10
					"notes.isProtected, " + // 11
					"notes.blobId, " + // 12
					"attributes.attributeId, " + // 13
					"blobs.dateModified, " + // 14
					"blobs.utcDateModified, " + // 15
					"notes.utcDateCreated, " + // 16
					"notes.utcDateModified, " + // 17
					"notes.isDeleted, " + // 18
					"notes.deleteId " + // 19
					"FROM notes LEFT JOIN blobs USING (blobId) " +
					"LEFT JOIN attributes USING(noteId)" +
					"WHERE notes.noteId = ? AND (attributes.isDeleted = 0 OR attributes.isDeleted IS NULL)",
			arrayOf(id.id),
			"notes"
		).use {
			if (it.moveToFirst()) {
				val noteContent = try {
					it.getBlobOrNull(0)
				} catch (e: IllegalStateException) {
					Log.e(TAG, "error fetching blob, perhaps too large? ", e)
					it.moveToFirst() // reset cursor state, maybe get the other columns at least?
					null
				}
				val blobId = BlobId(it.getString(12))
				val blobDateModified = it.getString(14)
				val blobUtcDateModified = it.getString(15)
				val utcDateCreated = it.getString(16)
				val utcDateModified = it.getString(17)
				val isDeleted = it.getInt(18).intValueToBool()
				val deleteId = it.getStringOrNull(19)
				note = Note(
					id,
					it.getString(1),
					it.getString(2),
					it.getString(6),
					isDeleted,
					deleteId,
					it.getString(7),
					it.getString(8),
					utcDateCreated,
					utcDateModified,
					it.getInt(11) != 0,
					blobId
				)
				if (noteContent != null) {
					val blob = Blob(blobId, noteContent, blobDateModified, blobUtcDateModified)
					Blobs.loadInternal(blob)
					note!!.updateContentRaw(blob)
				}
			}
			while (!it.isAfterLast) {
				if (!it.isNull(3)) {
					val type = it.getString(3)
					val inheritable = it.getInt(9) == 1
					val deleted = it.getInt(10) == 1
					val attributeId = AttributeId(it.getString(13))
					if (!deleted) {
						if (type == "label") {
							val name = it.getString(4)
							val value = it.getString(5)
							labels.add(
								Label(
									attributeId,
									name, value, inheritable,
									promoted = false,
									multi = false
								)
							)
						} else if (type == "relation") {
							val name = it.getString(4)
							// value = note ID
							val value = NoteId(it.getString(5))
							if (!notes.containsKey(value)) {
								notes[value] = invalidNote(value)
							}
							relations.add(
								Relation(
									attributeId, notes[value], name, inheritable,
									promoted = false,
									multi = false
								)
							)
						}
					}
				}
				it.moveToNext()
				note!!.setLabels(labels)
				note!!.setRelations(relations)
			}
		}
		if (note != null) {
			val previous = notes[id]
			note!!.branches = previous?.branches ?: mutableListOf()
			note!!.children = previous?.children
			if (note!!.icon == null) {
				note!!.icon = previous?.icon
			}
			previous?.setLabels(labels)
			previous?.setRelations(relations)
			notes[id] = note!!
		}
		return@withContext note
	}

	fun invalidNote(id: NoteId, blobId: BlobId = BlobId("INVALID")) = Note(
		id,
		"INVALID",
		"INVALID",
		"INVALID",
		true,
		"INVALID",
		"INVALID",
		"INVALID",
		"INVALID",
		"INVALID",
		false,
		blobId
	)

	suspend fun setNoteContent(id: NoteId, content: String) = withContext(Dispatchers.IO) {
		if (!notes.containsKey(id)) {
			getNoteInternal(id)
		}
		val data = content.encodeToByteArray()
		if (!notes[id]!!.updateContent(data)) {
			return@withContext
		}

		val date = dateModified()
		val utc = utcDateModified()
		DB.update(
			id,
			Pair("dateModified", date),
			Pair("utcDateModified", utc),
			Pair("isProtected", notes[id]!!.isProtected.boolToIntValue()),
			Pair("blobId", notes[id]!!.blobId.id)
		)
		notes[id]!!.modified = date
		notes[id]!!.utcModified = utc
		registerEntityChangeNote(notes[id]!!)
	}

	suspend fun setBlobId(id: NoteId, blobId: BlobId) = withContext(Dispatchers.IO) {
		val cv = ContentValues()
		cv.put("blobId", blobId.id)
		DB.update(id, Pair("blobId", blobId))
		registerEntityChangeNote(getNote(id)!!)
	}

	/**
	 * Update the note's date modified, and store all to the database.
	 */
	suspend fun refreshDatabaseRow(note: Note) = withContext(Dispatchers.IO) {
		val date = dateModified()
		val utc = utcDateModified()
		val cv = ContentValues()
		cv.put("dateModified", date)
		cv.put("utcDateModified", utc)
		cv.put("isProtected", note.isProtected.boolToIntValue())
		cv.put("blobId", note.blobId.id)
		DB.update(
			note.id,
			Pair("dateModified", date),
			Pair("utcDateModified", utc),
			Pair("isProtected", note.isProtected),
			Pair("blobId", note.blobId)
		)
		note.modified = date
		note.utcModified = utc
		registerEntityChangeNote(note)
	}

	suspend fun changeNoteProtection(id: NoteId, protection: Boolean) {
		if (!ProtectedSession.isActive()) {
			return
		}
		if (!notes.containsKey(id)) {
			getNoteInternal(id)
		}
		val note = notes[id] ?: return
		note.changeProtection(protection)
	}

	suspend fun renameNote(note: Note, title: String) = withContext(Dispatchers.IO) {
		note.updateTitle(title)
		DB.update(note.id, Pair("title", note.rawTitle()))
		registerEntityChangeNote(note)
	}

	suspend fun addInternalLink(note: Note, target: NoteId) {
		val relations = note.getRelations()
		if (relations.any { x -> x.target?.id == target && x.name == "internalLink" }) {
			return
		}
		Attributes.updateRelation(
			note,
			null,
			"internalLink",
			getNote(target) ?: return,
			false
		)
	}

	/**
	 * Delete the branch. If it is the note's last live branch, the note is
	 * deleted together with its whole subtree (soft delete, like on the
	 * desktop). Everything is decided in the database -- a stale cache must
	 * neither hide children (they would be left behind as invisible orphans)
	 * nor keep them alive.
	 */
	suspend fun deleteNote(branch: Branch): Boolean = deleteNote(branch, mutableSetOf())

	private suspend fun deleteNote(branch: Branch, visited: MutableSet<BranchId>): Boolean =
		withContext(Dispatchers.IO) {
			if (branch.note == ROOT) {
				return@withContext false
			}
			if (!visited.add(branch.id)) {
				Log.w(TAG, "branch cycle at ${branch.id}, stopping the subtree deletion here")
				return@withContext true
			}
			val note = getNote(branch.note) ?: return@withContext false
			Log.i(TAG, "deleting note ${branch.note}")
			// delete child notes if this is the last branch of this note
			if (liveBranchCount(branch.note) <= 1) {
				for (child in liveChildBranches(branch.note)) {
					if (!deleteNote(child, visited)) {
						return@withContext false
					}
				}
				notes.remove(branch.note)
				// TODO: deleteId?
				DB.update(branch.note, Pair("isDeleted", true), Pair("deleteId", Util.randomString(10)))
				// has to be registered under the real note id (the cached object
				// is only invalidated afterwards), otherwise the sync sends the
				// branch deletion alone and the note stays alive on the server
				// without any parent
				registerEntityChangeNote(note)
				note.id = NoteId("DELETED")
			}
			// remove branches
			Branches.delete(branch)
			note.branches.remove(branch)
			// clean up stale reference in parent
			val parentNote = notes[branch.parentNote]
			if (parentNote != null) {
				parentNote.children = null
			}
			return@withContext true
		}

	/** Live (not deleted) branches of the note, counted in the database. */
	private suspend fun liveBranchCount(id: NoteId): Int = DB.rawQuery(
		"SELECT COUNT(*) FROM branches WHERE noteId = ? AND isDeleted = 0",
		arrayOf(id.id)
	).use {
		if (it.moveToFirst()) it.getInt(0) else 0
	}

	/** Live branches of the note's direct children, loaded from the database. */
	private suspend fun liveChildBranches(parent: NoteId): List<Branch> {
		val children = mutableListOf<Branch>()
		DB.rawQuery(
			"SELECT branchId, noteId, parentNoteId, notePosition, prefix, isExpanded FROM branches " +
				"WHERE parentNoteId = ? AND isDeleted = 0",
			arrayOf(parent.id)
		).use {
			while (it.moveToNext()) {
				children.add(
					Branch(
						BranchId(it.getString(0)),
						NoteId(it.getString(1)),
						NoteId(it.getString(2)),
						it.getInt(3),
						it.getStringOrNull(4),
						it.getInt(5) == 1
					)
				)
			}
		}
		return children
	}

	/**
	 * Local version of a note that never reached the server: the note was
	 * changed here while a newer change to it arrived from another device.
	 */
	class LocalNoteVersion(
		val noteId: String,
		val parentNoteId: String,
		val title: String,
		val isProtected: Boolean,
		val type: String,
		val mime: String,
		val blobId: String,
		val content: ByteArray?
	)

	/**
	 * Keep the given local versions as child notes of their notes (or of the
	 * note's former parent, should the note no longer exist): they were
	 * overwritten by a sync pull before they could be pushed. The rows are
	 * copied as stored, so this also works for protected notes without a
	 * session. Returns the ids of the created notes.
	 */
	suspend fun saveConflictingLocalVersions(versions: List<LocalNoteVersion>): List<NoteId> {
		val created = mutableListOf<NoteId>()
		for (version in versions) {
			try {
				createLocalVersionCopy(version)?.let { created.add(it) }
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				Log.e(TAG, "failed to keep the local version of note ${version.noteId}", e)
			}
		}
		if (created.isNotEmpty()) {
			Tree.markFullRebuildPending()
		}
		return created
	}

	private suspend fun createLocalVersionCopy(version: LocalNoteVersion): NoteId? =
		withContext(Dispatchers.IO) {
			val parent = sequenceOf(version.noteId, version.parentNoteId)
				.map { NoteId(it) }
				.firstOrNull { noteIsLive(it) } ?: ROOT
			val stored = version.content ?: ByteArray(0)
			// text notes get a line saying what this is, which also gives the
			// copy a blob of its own; everything else is kept byte for byte
			val keptAsStored = version.isProtected || version.mime != "text/html"
			val content = if (keptAsStored) {
				stored
			} else {
				(LOCAL_VERSION_MARKER + stored.decodeToString()).encodeToByteArray()
			}
			val blobId = if (keptAsStored) {
				version.blobId.ifEmpty { Blobs.EMPTY_BLOB_ID.id }
			} else {
				Blobs.calcHash(content, false).id
			}
			ensureBlob(BlobId(blobId), content)
			val title = if (version.isProtected) version.title else version.title + LOCAL_VERSION_TITLE_SUFFIX
			val id = NoteId(DB.newId("notes", "noteId") { Util.newNoteId() })
			val date = dateModified()
			val utc = utcDateModified()
			DB.insert(
				"notes",
				Pair("noteId", id),
				Pair("title", title),
				Pair("isProtected", version.isProtected),
				Pair("type", version.type),
				Pair("mime", version.mime),
				Pair("isDeleted", false),
				Pair("deleteId", null),
				Pair("dateCreated", date),
				Pair("dateModified", date),
				Pair("utcDateCreated", utc),
				Pair("utcDateModified", utc),
				Pair("blobId", blobId)
			)
			val branchId = BranchId("${parent.rawId()}_${id.rawId()}")
			DB.insertWithConflict(
				"branches",
				SQLiteDatabase.CONFLICT_REPLACE,
				Pair("branchId", branchId),
				Pair("noteId", id),
				Pair("parentNoteId", parent),
				Pair("notePosition", 0),
				Pair("prefix", null),
				Pair("isExpanded", false),
				Pair("isDeleted", false),
				Pair("deleteId", null),
				Pair("utcDateModified", utc)
			)
			Cache.registerEntityChange(
				"notes",
				id.id,
				arrayOf(id.id, title, if (version.isProtected) "1" else "0", version.type, version.mime, blobId)
			)
			Cache.registerEntityChange("branches", branchId.id, arrayOf(branchId.id, id.id, parent.id, "null"))
			notes[parent]?.children = null
			id
		}

	/**
	 * Make sure the blob row exists (a pull may have erased it) and is
	 * registered for sync. Decided in the database: the blob cache may still
	 * hold an entry whose row is gone.
	 */
	private suspend fun ensureBlob(id: BlobId, content: ByteArray) {
		if (DB.rawQuery("SELECT 1 FROM blobs WHERE blobId = ? LIMIT 1", arrayOf(id.id)).use { it.moveToFirst() }) {
			return
		}
		val date = dateModified()
		val utc = utcDateModified()
		Blobs.loadInternal(Blob(id, content, date, utc))
		DB.insertWithConflict(
			"blobs",
			SQLiteDatabase.CONFLICT_REPLACE,
			Pair("blobId", id),
			Pair("content", content),
			Pair("dateModified", date),
			Pair("utcDateModified", utc)
		)
		Cache.registerEntityChange("blobs", id.id, listOf(id.id.encodeToByteArray(), content))
	}

	private suspend fun noteIsLive(id: NoteId): Boolean = DB.rawQuery(
		"SELECT 1 FROM notes WHERE noteId = ? AND isDeleted = 0 LIMIT 1",
		arrayOf(id.id)
	).use { it.moveToFirst() }
}

private suspend fun registerEntityChangeNote(note: Note) {
	// hash ["noteId", "title", "isProtected", "type", "mime", "blobId"]
	Cache.registerEntityChange(
		"notes",
		note.id.id,
		arrayOf(
			note.id.id,
			note.rawTitle(),
			note.isProtected.boolToIntString(),
			note.type,
			note.mime,
			note.blobId.id
		)
	)
}
