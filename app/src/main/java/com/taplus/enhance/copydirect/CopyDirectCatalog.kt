package com.taplus.enhance.copydirect

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.taplus.enhance.util.L
import org.json.JSONObject
import java.io.File

/** One read-only snapshot shared by the matcher and both settings pages. */
internal object CopyDirectCatalog {
    data class Section(val key: String, val title: String, val summary: String, val opensPage: Boolean)
    data class Rule(val section: String, val key: String, val name: String, val pkg: String, val onSecondary: Boolean, val payload: JSONObject)
    data class Snapshot(val sections: List<Section>, val rules: List<Rule>)

    @Volatile private var cached: Snapshot? = null

    fun read(ctx: Context): Snapshot = cached ?: synchronized(this) {
        cached ?: runCatching {
            // SQLite needs a real file. Always seed from this APK, not a prior installed version.
            val file = File.createTempFile("copy-direct-", ".db", ctx.cacheDir)
            try {
                checkNotNull(javaClass.getResourceAsStream("/copy_direct/rules.db")).use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                SQLiteDatabase.openDatabase(file.absolutePath, null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
                    check(db.version == 1)
                    val sections = db.rawQuery("SELECT key,title,summary,presentation FROM section ORDER BY position", null).use { cursor ->
                        buildList {
                            while (cursor.moveToNext()) add(Section(cursor.getString(0), cursor.getString(1),
                                cursor.getString(2), cursor.getString(3) == "page"))
                        }
                    }
                    val rules = db.rawQuery("SELECT section_key,switch_key,name,package_name,placement,payload FROM rule ORDER BY position", null).use { cursor ->
                        buildList {
                            while (cursor.moveToNext()) add(Rule(cursor.getString(0), cursor.getString(1),
                                cursor.getString(2), cursor.getString(3), cursor.getString(4) == "secondary", JSONObject(cursor.getString(5))))
                        }
                    }
                    Snapshot(sections, rules).also {
                        cached = it
                        L.i("CopyDirect", "SQLite catalog loaded: ${sections.size} sections, ${rules.size} rules")
                    }
                }
            } finally {
                file.delete()
            }
        }.onFailure { L.w("CopyDirect", "catalog unavailable: $it") }.getOrElse { Snapshot(emptyList(), emptyList()) }
    }
}