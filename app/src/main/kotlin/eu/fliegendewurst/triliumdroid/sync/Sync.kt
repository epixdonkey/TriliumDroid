package eu.fliegendewurst.triliumdroid.sync

import android.content.ContentValues
import android.database.AbstractWindowedCursor
import android.database.Cursor
import android.database.CursorWindow
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteCursorDriver
import android.database.sqlite.SQLiteQuery
import android.os.Build
import android.util.Log
import eu.fliegendewurst.triliumdroid.database.Cache.Versions
import eu.fliegendewurst.triliumdroid.database.Cache.utcDateModified
import eu.fliegendewurst.triliumdroid.database.DB
import eu.fliegendewurst.triliumdroid.database.Notes
import eu.fliegendewurst.triliumdroid.util.Preferences
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.roundToInt

@OptIn(ExperimentalEncodingApi::class)
object Sync {
	private const val TAG = "Sync"

	/**
	 * Number of syncs currently running (interactive + background pushes).
	 * The main activity checks this before closing the database, so a push
	 * still in flight when a share activity finishes cannot have its database
	 * yanked away mid-request.
	 */
	private val inFlight = AtomicInteger(0)

	fun isBusy(): Boolean = inFlight.get() > 0

	suspend fun syncPush(): Int = withContext(Dispatchers.IO) {
		inFlight.incrementAndGet()
		try {
			syncPushInternal()
		} finally {
			inFlight.decrementAndGet()
		}
	}

	private suspend fun syncPushInternal(): Int = withContext(Dispatchers.IO) {
		val instanceId = Preferences.instanceId()

		var lastSyncedPush = 0
		DB.rawQuery("SELECT value FROM options WHERE name = ?", arrayOf("lastSyncedPush"))
			.use {
				if (it.moveToFirst()) {
					lastSyncedPush = it.getInt(0)
				}
			}
		// One-time repair for pushes that were acknowledged locally without
		// waiting for the server (fire-and-forget push bug): roll the cursor
		// back so the most recent changes are sent again. The server skips
		// changeIds it has already applied, so re-sending is safe.
		val repairDone = DB.rawQuery(
			"SELECT value FROM options WHERE name = ?",
			arrayOf("pushCursorRepairDone")
		).use { it.moveToFirst() }
		if (!repairDone) {
			val repaired = StrictMath.max(0, lastSyncedPush - 100)
			Log.w(TAG, "push cursor repair: $lastSyncedPush -> $repaired (re-sending recent changes)")
			val utc =
				DateTimeFormatter.ISO_INSTANT.format(OffsetDateTime.now(ZoneOffset.UTC))
					.replace('T', ' ')
			DB.internalGetDatabase()!!.execSQL(
				"INSERT OR REPLACE INTO options (name, value, isSynced, utcDateModified) VALUES (?, ?, 0, ?)",
				arrayOf("lastSyncedPush", repaired.toString(), utc)
			)
			DB.internalGetDatabase()!!.execSQL(
				"INSERT OR REPLACE INTO options (name, value, isSynced, utcDateModified) VALUES (?, ?, 0, ?)",
				arrayOf("pushCursorRepairDone", "1", utc)
			)
			lastSyncedPush = repaired
		}
		Log.i(TAG, "last synced push: $lastSyncedPush")
		val logMarkerId = "trilium-droid"
		val changesUri = "/api/sync/update?logMarkerId=$logMarkerId"

		val data = JSONObject()
		data.put("instanceId", instanceId)
		val entities = JSONArray()
		var largestId = lastSyncedPush
		DB.rawQuery(
			"SELECT * FROM entity_changes WHERE isSynced = 1 AND id > ?",
			arrayOf(lastSyncedPush.toString())
		).use {

			while (it.moveToNext()) {
				val instanceIdSaved = it.getString(7)
				if (instanceIdSaved != instanceId) {
					continue
				}

				val id = it.getInt(0)
				largestId = StrictMath.max(largestId, id)
				val entityName = it.getString(1)
				val entityId = it.getString(2)
				val hash = it.getString(3)
				val isErased = it.getInt(4)
				val changeId = it.getString(5)
				val componentId = it.getString(6)
				val instanceIdHere = it.getString(7)
				val isSynced = it.getString(8)
				val utc = it.getString(9)

				val row = JSONObject()

				val entityChange = JSONObject()
				entityChange.put("id", id)
				entityChange.put("entityName", entityName)
				entityChange.put("entityId", entityId)
				entityChange.put("hash", hash)
				entityChange.put("isErased", isErased)
				entityChange.put("changeId", changeId)
				entityChange.put("componentId", componentId)
				entityChange.put("instanceId", instanceIdHere)
				entityChange.put("isSynced", isSynced)
				entityChange.put("utcDateChanged", utc)
				row.put("entityChange", entityChange)

				if (isErased == 0) {
					val entity = fetchEntity(entityName, entityId)
					row.put("entity", entity)
				}

				entities.put(row)
			}
		}
		data.put("entities", entities)

		if (entities.length() > 0) {
			ConnectionUtil.doSyncPushRequest(changesUri, data)
			Log.i(TAG, "synced up to $largestId")
			val utc =
				DateTimeFormatter.ISO_INSTANT.format(OffsetDateTime.now(ZoneOffset.UTC))
					.replace('T', ' ')
			// read-only mode: sync must still work
			DB.internalGetDatabase()!!.execSQL(
				"INSERT OR REPLACE INTO options (name, value, isSynced, utcDateModified) VALUES (?, ?, 0, ?)",
				arrayOf("lastSyncedPush", largestId.toString(), utc)
			)
		}
		return@withContext entities.length()
	}

	/**
	 * Get row from database table [entityName] with ID [entityId]
	 */
	private suspend fun fetchEntity(entityName: String, entityId: String): JSONObject =
		withContext(Dispatchers.IO) {
			val primaryKey = primaryKeyForTable(entityName)
			val obj = JSONObject()
			DB.rawQuery("SELECT * FROM $entityName WHERE $primaryKey = ?", arrayOf(entityId))
				.use {
					if (it.moveToNext()) {
						for (i in (0 until it.columnCount)) {
							var x: Any? = null
							when (it.getType(i)) {
								Cursor.FIELD_TYPE_NULL -> {
									x = null
								}

								Cursor.FIELD_TYPE_BLOB -> {
									x = it.getBlob(i)
								}

								Cursor.FIELD_TYPE_FLOAT -> {
									x = it.getDouble(i)
								}

								Cursor.FIELD_TYPE_INTEGER -> {
									x = it.getLong(i)
								}

								Cursor.FIELD_TYPE_STRING -> {
									x = it.getString(i)
								}
							}
							val column = it.getColumnName(i)
							if (x == null) {
								obj.put(column, null)
								continue
							}
							if (column == "content") {
								val data = when (x) {
									is String -> {
										x.encodeToByteArray()
									}

									is ByteArray -> {
										x
									}

									else -> {
										// impossible / null
										ByteArray(0)
									}
								}
								obj.put(column, Base64.encode(data))
							} else {
								obj.put(column, x)
							}
						}
					}
				}
			return@withContext obj
		}

	fun syncStart(
		callbackOutstanding: (Int) -> Unit,
		callbackError: (Exception) -> Unit,
		callbackDone: (Pair<Int, Int>) -> Unit
	) {
		DB.lastSync = System.currentTimeMillis()
		// first, verify correct sync version
		ConnectionUtil.getAppInfo {
			Log.d(TAG, "app info: $it")
			if (it != null) {
				Preferences.setDatabaseVersion(it.dbVersion)
				Preferences.setSyncVersion(it.syncVersion)
				if (Versions.SUPPORTED_SYNC_VERSIONS.contains(it.syncVersion) &&
					Versions.SUPPORTED_DATABASE_VERSIONS.contains(it.dbVersion)
				) {
					CoroutineScope(Dispatchers.IO).launch {
						sync(0, callbackOutstanding, callbackError, callbackDone)
					}
				} else {
					Log.e(
						TAG,
						"mismatched sync / database version (remote sync=${it.syncVersion}, remote db=${it.dbVersion}, supported sync=${Versions.SUPPORTED_SYNC_VERSIONS}, supported db=${Versions.SUPPORTED_DATABASE_VERSIONS})"
					)
					callbackError(Exception("mismatched sync / database version"))
				}
			} else {
				callbackError(IllegalStateException("did not receive app info"))
			}
		}
	}

	/**
	 * Apply one chunk of pulled changes in a single transaction, so readers
	 * never see a half-applied batch. NOTE: between begin and end no suspending
	 * DB helpers may be used -- Android transactions are confined to the thread
	 * that opened them and `DB.*` helpers may resume on another thread.
	 *
	 * The server's version wins over a local change to the same entity that
	 * was not pushed yet (the pull runs before the push). For notes that must
	 * not be silent: before the local version is replaced it is added to
	 * [overwritten], so the caller can keep it as a note of its own.
	 *
	 * [coroutineContext] is that of the running sync; the chunk is abandoned
	 * once its job is no longer active.
	 *
	 * @return false if the chunk was cancelled (and has to be pulled again)
	 */
	internal fun applyChunk(
		db: SQLiteDatabase,
		changes: JSONArray,
		lastEntityChangeId: Int,
		readOnly: Boolean,
		instanceId: String,
		lastSyncedPush: Int,
		overwritten: MutableList<Notes.LocalNoteVersion>,
		coroutineContext: CoroutineContext
	): Boolean {
		var cancelled = false
		var applied = 0
		var known = 0
		db.beginTransactionNonExclusive()
		try {
			for (i in 0 until changes.length()) {
				if (!coroutineContext.isActive) {
					cancelled = true
					break
				}
				val change = changes.get(i) as JSONObject
				val entityChange = change.optJSONObject("entityChange")!!
				val entityName = entityChange.getString("entityName")
				val changeId = entityChange.getString("changeId")
				val entity = change.optJSONObject("entity")
				if (entity == null) {
					// deleted (erased) entity
					if (!readOnly) {
						val primaryKey = primaryKeyForTable(entityName)
						val entityId = entityChange.getString("entityId")
						if (entityName == "notes") {
							collectOverwrittenNote(db, entityId, instanceId, lastSyncedPush, overwritten)
						}
						if (entityName != "blobs" || !blobInUse(db, entityId)) {
							db.delete(entityName, "$primaryKey = ?", arrayOf(entityId))
						}
					}
					continue
				}
				val alreadyHere = db.rawQuery(
					"SELECT 1 FROM entity_changes WHERE changeId = ?",
					arrayOf(changeId)
				).use {
					it.count != 0
				}
				if (alreadyHere) {
					known++
					continue
				}
				applied++

				// our unpushed version of the note is about to be replaced
				if (entityName == "notes") {
					collectOverwrittenNote(db, entityChange.getString("entityId"), instanceId, lastSyncedPush, overwritten)
				}

				if (entityName == "note_reordering") {
					for (key in entity.keys()) {
						val cvReordering = ContentValues(1)
						when (val positionValue = entity[key]) {
							is Int -> cvReordering.put("notePosition", positionValue)
							is Long -> cvReordering.put("notePosition", positionValue)
							is Double -> cvReordering.put("notePosition", positionValue)
							is String -> cvReordering.put("notePosition", positionValue)
							else -> cvReordering.put("notePosition", positionValue.toString())
						}
						db.update("branches", cvReordering, "branchId = ?", arrayOf(key))
					}
					continue
				}
				val keys = entity.keys().asSequence().toList()

				val cv = ContentValues(entity.length())
				keys.map { fieldName ->
					var x = entity.get(fieldName)
					if (x == JSONObject.NULL) {
						cv.putNull(fieldName)
					} else {
						if (fieldName.equals("content") && x is String) {
							val decoded = x.decodeBase64()
							if (decoded == null) {
								throw IllegalStateException("failed to base64-decode content column in sync response")
							}
							x = decoded.toByteArray()
						}
						when (x) {
							is String -> cv.put(fieldName, x)
							is Int -> cv.put(fieldName, x)
							is Double -> cv.put(fieldName, x)
							is ByteArray -> cv.put(fieldName, x)
							else -> Log.e(TAG, "failed to recognize sync entity value $x of type ${x.javaClass}")
						}
					}
				}
				// read-only mode: should still receive database updates
				db.insertWithOnConflict(
					entityName,
					null,
					cv,
					SQLiteDatabase.CONFLICT_REPLACE
				)
			}
			if (!cancelled) {
				// advance the pull cursor only after the chunk was applied completely
				Log.i(TAG, "applied $applied pulled changes ($known already here) up to $lastEntityChangeId")
				val utc = utcDateModified()
				val cvOption = ContentValues(3)
				cvOption.put("name", "lastSyncedPull")
				cvOption.put("value", lastEntityChangeId)
				cvOption.put("utcDateModified", utc)
				db.insertWithOnConflict("options", null, cvOption, SQLiteDatabase.CONFLICT_REPLACE)
				db.setTransactionSuccessful()
			}
		} catch (e: Exception) {
			Log.e(TAG, "failed to apply pulled changes (record $applied of ${changes.length()})", e)
			throw e
		} finally {
			db.endTransaction()
		}
		if (cancelled) {
			Log.w(TAG, "pull cancelled before completion")
		}
		return !cancelled
	}

	/**
	 * Whether one of our own changes to the entity is still waiting to be
	 * pushed. The pull runs before the push, so the server's version replaces it.
	 */
	private fun hasUnpushedChange(
		db: SQLiteDatabase,
		entityName: String,
		entityId: String,
		instanceId: String,
		lastSyncedPush: Int
	): Boolean = db.rawQuery(
		"SELECT 1 FROM entity_changes WHERE entityName = ? AND entityId = ? AND instanceId = ? " +
			"AND isSynced = 1 AND id > ? LIMIT 1",
		arrayOf(entityName, entityId, instanceId, lastSyncedPush.toString())
	).use { it.moveToFirst() }

	/**
	 * Remember the local version of the note (title, content, former parent)
	 * if it is about to be replaced before its change could be pushed.
	 */
	private fun collectOverwrittenNote(
		db: SQLiteDatabase,
		noteId: String,
		instanceId: String,
		lastSyncedPush: Int,
		overwritten: MutableList<Notes.LocalNoteVersion>
	) {
		if (overwritten.any { it.noteId == noteId }) {
			return
		}
		if (!hasUnpushedChange(db, "notes", noteId, instanceId, lastSyncedPush)) {
			return
		}
		// a note that is not here (any more) or was deleted here has nothing to
		// keep: the server's version just brings it back
		val local = db.rawQuery(
			"SELECT title, isProtected, type, mime, COALESCE(blobId, '') FROM notes WHERE noteId = ? AND isDeleted = 0",
			arrayOf(noteId)
		).use {
			if (it.moveToFirst()) {
				Notes.LocalNoteVersion(noteId, "", it.getString(0), it.getInt(1) == 1, it.getString(2), it.getString(3), it.getString(4), null)
			} else {
				null
			}
		} ?: return
		val content = readBlob(db, noteId, local.blobId) ?: return
		val parent = db.rawQuery(
			"SELECT parentNoteId FROM branches WHERE noteId = ? AND isDeleted = 0 LIMIT 1",
			arrayOf(noteId)
		).use {
			if (it.moveToFirst()) it.getString(0) else Notes.ROOT.id
		}
		overwritten.add(
			Notes.LocalNoteVersion(noteId, parent, local.title, local.isProtected, local.type, local.mime, local.blobId, content)
		)
	}

	/** Whether a live note still needs the blob (e.g. a kept local version). */
	private fun blobInUse(db: SQLiteDatabase, blobId: String): Boolean = db.rawQuery(
		"SELECT 1 FROM notes WHERE blobId = ? AND isDeleted = 0 LIMIT 1",
		arrayOf(blobId)
	).use { it.moveToFirst() }

	/** The blob as stored (still encrypted for protected notes), or null if it cannot be read. */
	private fun readBlob(db: SQLiteDatabase, noteId: String, blobId: String): ByteArray? {
		if (blobId.isEmpty()) {
			return ByteArray(0)
		}
		BlobCursorFactory.selectionArgs = arrayOf(blobId)
		return try {
			db.rawQueryWithFactory(BlobCursorFactory, "SELECT content FROM blobs WHERE blobId = ?", arrayOf(blobId), "blobs").use {
				if (!it.moveToFirst()) {
					Log.e(TAG, "blob $blobId of the locally edited note $noteId is missing, its version cannot be kept")
					null
				} else if (it.isNull(0)) {
					ByteArray(0)
				} else {
					it.getBlob(0)
				}
			}
		} catch (e: Exception) {
			Log.e(TAG, "failed to read blob $blobId of the locally edited note $noteId", e)
			null
		}
	}

	/** Same window trick as [DB.CursorFactory], private to the sync so the two cannot interleave. */
	private object BlobCursorFactory : SQLiteDatabase.CursorFactory {
		var selectionArgs: Array<String> = emptyArray()

		override fun newCursor(
			db: SQLiteDatabase?,
			masterQuery: SQLiteCursorDriver?,
			editTable: String?,
			query: SQLiteQuery?
		): Cursor {
			val cursor = db!!.rawQuery(query!!.toString().substring("SQLiteQuery: ".length), selectionArgs)
			(cursor as AbstractWindowedCursor).window = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
				CursorWindow("sync_blob", DB.MAX_BLOB_SIZE)
			} else {
				CursorWindow("sync_blob")
			}
			return cursor
		}
	}

	private suspend fun sync(
		alreadySynced: Int,
		callbackOutstanding: (Int) -> Unit,
		callbackError: (Exception) -> Unit,
		callbackDone: (Pair<Int, Int>) -> Unit
	): Unit = withContext(Dispatchers.IO) {
		inFlight.incrementAndGet()
		try {
			// pull FIRST, push afterwards: applying remote deletions before
			// pushing prevents resurrecting notes that were deleted on another
			// device while this client still had unpushed local changes for
			// them (the stale row was pushed and re-created the note)
			var totalSynced = alreadySynced
			var outstandingPullCount = 1
			val context = coroutineContext
			val instanceId = Preferences.instanceId()
			val readOnly = Preferences.readOnlyMode()
			val overwritten = mutableListOf<Notes.LocalNoteVersion>()

			while (outstandingPullCount > 0 && context.isActive) {
				var lastSyncedPull = 0
				DB.rawQuery("SELECT value FROM options WHERE name = ?", arrayOf("lastSyncedPull"))
					.use {
						if (it.moveToFirst()) {
							// NOTE: TriliumDroid will always save this as an int,
							// but the user may have imported a TriliumNext database where this is a float
							lastSyncedPull = it.getFloat(0).roundToInt()
						}
					}
				var lastSyncedPush = 0
				DB.rawQuery("SELECT value FROM options WHERE name = ?", arrayOf("lastSyncedPush"))
					.use {
						if (it.moveToFirst()) {
							lastSyncedPush = it.getInt(0)
						}
					}
				val logMarkerId = "trilium-droid"
				val changesUri =
					"/api/sync/changed?instanceId=${Preferences.instanceId()}&lastEntityChangeId=${lastSyncedPull}&logMarkerId=${logMarkerId}"

				var resp: JSONObject? = null
				var lastException: Exception? = null
				for (attempt in 1..5) {
					if (!context.isActive) break
					try {
						resp = ConnectionUtil.doSyncRequestSuspend(changesUri)
						break
					} catch (e: IOException) {
						lastException = e
						Log.w(TAG, "Sync network error on attempt $attempt/5: ${e.message}. Retrying in 1.5s...")
						if (attempt < 5) {
							delay(1500)
						}
					} catch (e: Exception) {
						lastException = e
						break
					}
				}

				if (resp == null) {
					throw lastException ?: IOException("Failed to fetch sync changes after retries")
				}

				outstandingPullCount = resp.getInt("outstandingPullCount")
				val entityChangeId = resp.getInt("lastEntityChangeId")
				Log.i(TAG, "sync outstanding $outstandingPullCount, lastEntityChangeId $entityChangeId")

				val changes = resp.getJSONArray("entityChanges")
				totalSynced += changes.length()

				val db = DB.internalGetDatabase()
				if (db == null || !db.isOpen) {
					throw IllegalStateException("database closed during sync")
				}
				val completed = applyChunk(
					db, changes, entityChangeId, readOnly, instanceId, lastSyncedPush, overwritten, context
				)
				if (!completed) {
					// the chunk was rolled back: nothing was replaced, nothing to keep
					overwritten.clear()
					break
				}

				if (outstandingPullCount > 0) {
					callbackOutstanding(outstandingPullCount)
					delay(50)
				}
			}

			// versions edited here that lost against the server are kept as notes of their own
			if (overwritten.isNotEmpty() && !readOnly) {
				val kept = Notes.saveConflictingLocalVersions(overwritten)
				Log.w(TAG, "${kept.size} local note version(s) overwritten by the server, kept as notes: $kept")
			}

			val totalPushed = syncPush()
			callbackDone(Pair(totalSynced, totalPushed))
		} catch (e: Exception) {
			Log.e(TAG, "sync error", e)
			callbackError(e)
		} finally {
			inFlight.decrementAndGet()
		}
	}

	private fun primaryKeyForTable(table: String) = when (table) {
		"attachments" -> "attachmentId"
		"attributes" -> "attributeId"
		"blobs" -> "blobId"
		"branches" -> "branchId"
		"entity_changes" -> "changeId"
		"etapi_tokens" -> "" // TODO
		"notes" -> "noteId"
		"note_contents" -> "noteId" // is this still relevant?
		"options" -> "name"
		"recent_notes" -> "" // TODO
		"revisions" -> "revisionId"
		"note_embeddings" -> "embedId"
		"embedding_queue" -> "noteId" // unclear if this is synchronized
		"embedding_providers" -> "providerId" // unclear if this is synchronized
		else -> ""
	}
}
