package com.imperialreader.data.db

import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CategoryStyleMigrationTest {
    @Test
    fun migrationPreservesExistingCategoryNameAndOrderWithDefaultStyle() {
        val context = RuntimeEnvironment.getApplication()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE categories (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                                "name TEXT NOT NULL, sortOrder INTEGER NOT NULL)"
                        )
                        db.execSQL("INSERT INTO categories (id, name, sortOrder) VALUES (17, 'Reading', 3)")
                    }

                    override fun onUpgrade(
                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int
                    ) = Unit
                })
                .build()
        )
        try {
            val db = helper.writableDatabase
            AppDatabase.MIGRATION_5_6.migrate(db)
            db.query("SELECT * FROM categories WHERE id = 17").use { cursor ->
                assertEquals(1, cursor.count)
                cursor.moveToFirst()
                assertEquals("Reading", cursor.getString(cursor.getColumnIndexOrThrow("name")))
                assertEquals(3, cursor.getInt(cursor.getColumnIndexOrThrow("sortOrder")))
                assertNull(cursor.getString(cursor.getColumnIndexOrThrow("nameColor")))
                assertEquals("system", cursor.getString(cursor.getColumnIndexOrThrow("nameFont")))
                assertEquals(400, cursor.getInt(cursor.getColumnIndexOrThrow("nameWeight")))
                assertEquals(0, cursor.getInt(cursor.getColumnIndexOrThrow("nameItalic")))
                assertNull(cursor.getString(cursor.getColumnIndexOrThrow("customFontUri")))
            }
        } finally {
            helper.close()
        }
    }
}
