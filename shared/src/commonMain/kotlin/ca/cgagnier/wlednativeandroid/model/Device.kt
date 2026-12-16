package ca.cgagnier.wlednativeandroid.model

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import ca.cgagnier.wlednativeandroid.shared.currentTimeMillis

const val AP_MODE_MAC_ADDRESS = "AP-MODE"
const val DEFAULT_WLED_AP_IP = "4.3.2.1"

/**
 * Represents a stateless WLED device
 */
@Entity(tableName = "Device2")
data class Device(
    @PrimaryKey
    val macAddress: String,

    val address: String,

    val isHidden: Boolean = false,

    @ColumnInfo(defaultValue = "")
    val originalName: String = "",

    @ColumnInfo(defaultValue = "")
    val customName: String = "",

    @ColumnInfo(defaultValue = "")
    val skipUpdateTag: String = "",

    @ColumnInfo(defaultValue = "UNKNOWN")
    val branch: Branch = Branch.UNKNOWN,

    @ColumnInfo(defaultValue = "0")
    val lastSeen: Long = currentTimeMillis(),

    @ColumnInfo(defaultValue = "1")
    val repositoryId: Long = Repository.DEFAULT_ID,

    /** Android BLE address. Null when this phone has not seen the device over BLE. */
    @ColumnInfo(defaultValue = "NULL")
    val bleIdAndroid: String? = null,

    /** iOS CoreBluetooth peripheral UUID. Null on Android and until the first BLE discovery. */
    @ColumnInfo(defaultValue = "NULL")
    val bleIdIos: String? = null,

    /** True once INFO has identified this device as a ble_json peripheral. */
    @ColumnInfo(defaultValue = "0")
    val bleCapable: Boolean = false,
) {

    fun getDeviceUrl(): String = "http://$address"
}

const val BLE_ONLY_ADDRESS_PREFIX = "ble:"
private const val MAC_HEX_LENGTH = 12

/** Wi-Fi MAC as stored by WLED: lowercase hex, no separators. */
fun normalizeWledMac(raw: String): String = raw.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }

fun bleOnlyAddress(mac: String): String = "$BLE_ONLY_ADDRESS_PREFIX${normalizeWledMac(mac)}"

fun Device.isBleOnlyAddress(): Boolean = address.startsWith(BLE_ONLY_ADDRESS_PREFIX)

fun Device.hasNetworkAddress(): Boolean = address.isNotBlank() && !isBleOnlyAddress()

fun Device.canUseBle(): Boolean = bleCapable && !platformBleId().isNullOrBlank()

/** Address line for cards. A BLE-only row shows the MAC instead of the `ble:` storage prefix. */
fun Device.displayAddress(): String {
    if (!isBleOnlyAddress()) return address
    val mac = normalizeWledMac(address.removePrefix(BLE_ONLY_ADDRESS_PREFIX))
    if (mac.length != MAC_HEX_LENGTH) return mac
    return mac.chunked(PAIR).joinToString(":")
}

fun macLookupKeys(raw: String): List<String> {
    val normalized = normalizeWledMac(raw)
    if (normalized.isEmpty()) return listOf(raw)
    val colon = normalized.chunked(PAIR).joinToString(":")
    return listOf(raw, raw.lowercase(), normalized, colon).distinct()
}

expect fun Device.platformBleId(): String?

private const val PAIR = 2
