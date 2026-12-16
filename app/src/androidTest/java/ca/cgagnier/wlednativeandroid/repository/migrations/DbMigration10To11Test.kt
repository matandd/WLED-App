package ca.cgagnier.wlednativeandroid.repository.migrations

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ca.cgagnier.wlednativeandroid.repository.DevicesDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DbMigration10To11Test {
    private val testDb = "migration-test-10-11"
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath(testDb)

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        instrumentation = InstrumentationRegistry.getInstrumentation(),
        file = dbFile,
        driver = BundledSQLiteDriver(),
        databaseClass = DevicesDatabase::class,
    )

    @Before
    fun setUp() {
        context.deleteDatabase(testDb)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(testDb)
    }

    @Test
    fun migrate10To11_addsBleColumnsWithWifiDefaults() {
        helper.createDatabase(10).use { db ->
            db.execSQL(
                """
                INSERT INTO Device2 (
                    macAddress, address, isHidden, originalName, customName,
                    skipUpdateTag, branch, lastSeen, repositoryId
                ) VALUES (
                    'a1b2c3d4e5f6', '192.168.1.9', 0, 'Pendant', '',
                    '', 'UNKNOWN', 0, 1
                )
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(11, listOf(MIGRATION_10_11)).use { migrated ->
            migrated.prepare(
                "SELECT bleIdAndroid IS NULL, bleIdIos IS NULL, bleCapable FROM Device2",
            ).use { stmt ->
                assertTrue(stmt.step())
                assertEquals(1, stmt.getInt(0))
                assertEquals(1, stmt.getInt(1))
                assertEquals(0, stmt.getInt(2))
                assertFalse(stmt.step())
            }
        }
    }
}
