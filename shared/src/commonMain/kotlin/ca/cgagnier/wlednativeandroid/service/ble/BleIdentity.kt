package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.repository.DeviceRepository
import kotlin.concurrent.Volatile

/**
 * Writes the phone's BLE identifier into the column for this platform.
 * Android stores the peripheral address; iOS stores the CoreBluetooth UUID.
 */
interface BleIdentityWriter {
    fun stamp(device: Device, platformId: String): Device
    suspend fun persist(repository: DeviceRepository, macAddress: String, platformId: String)

    object None : BleIdentityWriter {
        override fun stamp(device: Device, platformId: String): Device = device

        override suspend fun persist(repository: DeviceRepository, macAddress: String, platformId: String) = Unit
    }
}

class BleIdentityProvider {
    @Volatile
    var writer: BleIdentityWriter = BleIdentityWriter.None
}
