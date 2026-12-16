package ca.cgagnier.wlednativeandroid.repository.migrations

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

private const val FROM_VERSION = 10
private const val TO_VERSION = 11

/**
 * Adds the phone's BLE identifiers and a capability flag to Device2.
 * Existing rows stay Wi-Fi only until a scan reads the INFO characteristic.
 */
val MIGRATION_10_11 = object : Migration(FROM_VERSION, TO_VERSION) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE `Device2` ADD COLUMN `bleIdAndroid` TEXT DEFAULT NULL")
        connection.execSQL("ALTER TABLE `Device2` ADD COLUMN `bleIdIos` TEXT DEFAULT NULL")
        connection.execSQL("ALTER TABLE `Device2` ADD COLUMN `bleCapable` INTEGER NOT NULL DEFAULT 0")
    }
}
