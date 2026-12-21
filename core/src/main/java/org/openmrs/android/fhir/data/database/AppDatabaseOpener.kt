/*
* BSD 3-Clause License
*
* Redistribution and use in source and binary forms, with or without
* modification, are permitted provided that the following conditions are met:
*
* 1. Redistributions of source code must retain the above copyright notice, this
*    list of conditions and the following disclaimer.
*
* 2. Redistributions in binary form must reproduce the above copyright notice,
*    this list of conditions and the following disclaimer in the documentation
*    and/or other materials provided with the distribution.
*
* 3. Neither the name of the copyright holder nor the names of its
*    contributors may be used to endorse or promote products derived from
*    this software without specific prior written permission.
*
* THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
* AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
* IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
* DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
* FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
* DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
* SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
* CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
* OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
* OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
*/
package org.openmrs.android.fhir.data.database

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import java.io.File
import org.openmrs.android.fhir.multiuser.UserRegistry
import timber.log.Timber

private const val NAME = "openmrs_android_fhir"
private const val OLD_NAME = "$NAME.old"
private const val UNREADABLE_NAME = "$NAME.unreadable"

private val SUFFIXES = listOf("-wal", "-shm", "-journal", "")

/**
 * Set when the database came from a build that had no patient list tables: the lists that build
 * downloaded are only among the FHIR resources until they are put into the tables.
 */
object PatientListRestore {
  private const val KEY = "restore_patient_lists"

  private fun preferences(context: Context) =
    context.getSharedPreferences("app_database", Context.MODE_PRIVATE)

  fun isNeeded(context: Context): Boolean = preferences(context).getBoolean(KEY, false)

  fun request(context: Context) {
    preferences(context).edit().putBoolean(KEY, true).commit()
  }

  fun done(context: Context) {
    preferences(context).edit().remove(KEY).apply()
  }
}

/**
 * Opens the app database. One left by a build with another schema, which Room refuses to open, is
 * replaced by a database of this build holding the same rows. [OLD_NAME] exists for as long as that
 * takes, so that a copy cut short is done again on the next start.
 */
fun openAppDatabase(context: Context): AppDatabase {
  val file = context.getDatabasePath(NAME)
  val old = context.getDatabasePath(OLD_NAME)
  if (!old.exists()) {
    val database = build(context)
    try {
      database.openHelper.writableDatabase
      return database
    } catch (e: IllegalStateException) {
      Timber.e(e, "The app database is from another build of the app, rebuilding it")
      database.close()
    }
    move(file, old)
  }

  delete(file)
  build(context).apply {
    openHelper.writableDatabase
    close()
  }
  if (copyRows(context, from = old, to = file)) {
    delete(old)
  } else {
    val unreadable = context.getDatabasePath(UNREADABLE_NAME)
    delete(unreadable)
    move(old, unreadable)
  }
  return build(context).also { it.openHelper.writableDatabase }
}

private fun build(context: Context): AppDatabase =
  Room.databaseBuilder(context, AppDatabase::class.java, NAME).build()

private fun move(from: File, to: File) {
  SUFFIXES.forEach { suffix ->
    val source = File(from.path + suffix)
    if (source.exists()) {
      check(source.renameTo(File(to.path + suffix))) { "Could not move ${source.name}" }
    }
  }
}

private fun delete(database: File) {
  SUFFIXES.forEach { File(database.path + it).delete() }
}

private fun copyRows(context: Context, from: File, to: File): Boolean =
  try {
    SQLiteDatabase.openDatabase(from.path, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
      old.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
    }
    SQLiteDatabase.openDatabase(to.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
      database.execSQL("ATTACH DATABASE ? AS old", arrayOf(from.path))
      val owner = UserRegistry.firstUser(context).orEmpty()
      val oldTables = database.tables("old")
      if ("patient_list" !in oldTables) PatientListRestore.request(context)
      var complete = true
      database.beginTransaction()
      try {
        database.tables("main").intersect(oldTables).forEach { table ->
          complete = database.copyTable(table, owner) && complete
        }
        database.setTransactionSuccessful()
      } finally {
        database.endTransaction()
      }
      database.execSQL("DETACH DATABASE old")
      complete
    }
  } catch (e: Exception) {
    Timber.e(e, "Could not read the database of the previous build")
    false
  }

private fun SQLiteDatabase.tables(schema: String): Set<String> =
  rawQuery(
      "SELECT name FROM $schema.sqlite_master WHERE type = 'table' " +
        "AND name NOT LIKE 'sqlite_%' AND name NOT IN ('android_metadata', 'room_master_table')",
      null,
    )
    .use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

private class Column(val name: String, val type: String, val notNull: Boolean)

private fun SQLiteDatabase.columns(schema: String, table: String): List<Column> =
  rawQuery("PRAGMA $schema.table_info(`$table`)", null).use { cursor ->
    buildList {
      while (cursor.moveToNext()) {
        add(Column(cursor.getString(1), cursor.getString(2), cursor.getInt(3) == 1))
      }
    }
  }

private fun SQLiteDatabase.copyTable(table: String, owner: String): Boolean =
  try {
    val oldColumns = columns("old", table).map { it.name }.toSet()
    val columns = columns("main", table)
    val values =
      columns.map { column ->
        val source = "`${column.name}`".takeIf { column.name in oldColumns }
        when {
          !column.notNull -> source ?: "NULL"
          source != null -> "COALESCE($source, ${column.fallback(owner)})"
          else -> column.fallback(owner)
        }
      }
    execSQL(
      "INSERT OR IGNORE INTO main.`$table` (${columns.joinToString { "`${it.name}`" }}) " +
        "SELECT ${values.joinToString()} FROM old.`$table`",
    )
    val kept = DatabaseUtils.queryNumEntries(this, "main.`$table`")
    val had = DatabaseUtils.queryNumEntries(this, "old.`$table`")
    if (kept != had) Timber.e("Copied %d of the %d rows of %s", kept, had, table)
    kept == had
  } catch (e: Exception) {
    Timber.e(e, "Could not copy the table %s", table)
    false
  }

private fun Column.fallback(owner: String): String =
  when {
    name == "owner" -> DatabaseUtils.sqlEscapeString(owner)
    name == "patientResponses" -> "'{}'"
    type == "TEXT" -> "''"
    else -> "0"
  }
