package com.sky.browser

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.com.sky.browser.data.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppDatabaseMigrationTest {

    private lateinit var context: Context
    private lateinit var databaseFile: File
    private var database: AppDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        databaseFile = context.getDatabasePath("sky_migration_test.db")
        databaseFile.parentFile?.mkdirs()
        if (databaseFile.exists()) databaseFile.delete()
        createVersion4Database(databaseFile)
    }

    @After
    fun tearDown() {
        database?.close()
        database = null
        if (databaseFile.exists()) databaseFile.delete()
    }

    @Test
    fun migration4To8_preservesProfilesAndAddsPrivacyAndIsolationDefaults() = runBlocking {
        database = Room.databaseBuilder(
            context,
            AppDatabase::class.java,
            "sky_migration_test.db"
        )
            .addMigrations(
                AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6,
                AppDatabase.MIGRATION_6_7, AppDatabase.MIGRATION_7_8
            )
            .allowMainThreadQueries()
            .build()

        // Force the open/upgrade path.
        database!!.openHelper.writableDatabase

        val profile = database!!.profileDao().getProfileById("default_personal")
        assertNotNull("Existing profile must survive the migration", profile)
        assertEquals("Personal", profile!!.displayName)
        assertEquals("DEFAULT", profile.fingerprintPreset)
        assertEquals("", profile.customUserAgent)
        assertTrue("New ad-block default must be enabled", profile.adBlockEnabled)
        assertTrue("New cookie default must be enabled", profile.blockThirdPartyCookies)
        assertTrue("New background-play default must be enabled", profile.backgroundPlayEnabled)
        assertTrue("New WebRTC leak shield default must be enabled", profile.webRtcProtectionEnabled)
        assertEquals("", profile.proxyUrl)
        assertEquals(false, profile.requireDeviceAuth)

        // v7 adds the userscript tables; a script + GM value round-trip.
        val dao = database!!.userScriptDao()
        val scriptId = dao.insertScript(
            com.sky.browser.data.model.UserScriptEntity(name = "Test", code = "// ==UserScript==")
        )
        assertEquals("Test", dao.getScriptById(scriptId)?.name)
        dao.setValueBlocking(
            com.sky.browser.data.model.UserScriptValueEntity(scriptId, "k", "\"v\"")
        )
        assertEquals("\"v\"", dao.getValueBlocking(scriptId, "k"))
        assertEquals(listOf("k"), dao.listValueKeysBlocking(scriptId))

        // v8 scopes site exceptions per profile; the pre-existing global row
        // must land on the default profile, not on every profile.
        val exceptions = database!!.privacyDao().getExceptionsForProfile("default_personal")
        assertEquals(1, exceptions.size)
        assertEquals("example.com", exceptions[0].domain)
        assertTrue(exceptions[0].isAdBlockDisabled)
        assertTrue(
            database!!.privacyDao().getExceptionsForProfile("some_other_profile").isEmpty()
        )
        dao.deleteValueBlocking(scriptId, "k")
        assertEquals(null, dao.getValueBlocking(scriptId, "k"))
    }

    private fun createVersion4Database(file: File) {
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            // Exactly the v4 schema. browser_profiles intentionally lacks the three new
            // per-profile privacy columns.
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `browser_profiles` (" +
                    "`id` TEXT NOT NULL, `displayName` TEXT NOT NULL, `iconName` TEXT NOT NULL, " +
                    "`colorHex` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `isPrivate` INTEGER NOT NULL, " +
                    "`fingerprintPreset` TEXT NOT NULL, `customUserAgent` TEXT NOT NULL, " +
                    "PRIMARY KEY(`id`))"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `browser_tabs` (`id` TEXT NOT NULL, `profileId` TEXT NOT NULL, " +
                    "`url` TEXT NOT NULL, `title` TEXT NOT NULL, `faviconUrl` TEXT, " +
                    "`lastAccessedAt` INTEGER NOT NULL, `isPrivate` INTEGER NOT NULL, " +
                    "`isDesktopMode` INTEGER NOT NULL, PRIMARY KEY(`id`))"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `bookmarks` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`profileId` TEXT NOT NULL, `folderName` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`url` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `history_entries` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`profileId` TEXT NOT NULL, `url` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                    "`visitedAt` INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `downloads` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`profileId` TEXT NOT NULL, `url` TEXT NOT NULL, `filename` TEXT NOT NULL, " +
                    "`mimeType` TEXT NOT NULL, `status` TEXT NOT NULL, `fileUri` TEXT, " +
                    "`fileSizeBytes` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `site_adblock_exceptions` (`domain` TEXT NOT NULL, " +
                    "`isAdBlockDisabled` INTEGER NOT NULL, `addedAt` INTEGER NOT NULL, PRIMARY KEY(`domain`))"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `custom_shortcuts` (`id` TEXT NOT NULL, `profileId` TEXT NOT NULL, " +
                    "`title` TEXT NOT NULL, `url` TEXT NOT NULL, `position` INTEGER NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `dismissed_shortcuts` (`id` TEXT NOT NULL, `profileId` TEXT NOT NULL, " +
                    "`url` TEXT NOT NULL, `dismissedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
            )
            db.execSQL(
                "INSERT INTO `browser_profiles` " +
                    "(`id`, `displayName`, `iconName`, `colorHex`, `createdAt`, `isPrivate`, " +
                    "`fingerprintPreset`, `customUserAgent`) " +
                    "VALUES ('default_personal', 'Personal', 'person', '#3B82F6', 1234, 0, 'DEFAULT', '')"
            )
            db.execSQL(
                "INSERT INTO `site_adblock_exceptions` " +
                    "(`domain`, `isAdBlockDisabled`, `addedAt`) VALUES ('example.com', 1, 1234)"
            )
            db.version = 4
        } finally {
            db.close()
        }
    }
}
