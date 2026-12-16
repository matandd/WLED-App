package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.repository.DeviceRepository

object AndroidBleIdentity : BleIdentityWriter {
    override fun stamp(device: Device, platformId: String): Device =
        device.copy(bleIdAndroid = platformId, bleCapable = true)

    override suspend fun persist(repository: DeviceRepository, macAddress: String, platformId: String) {
        repository.updateBleAndroidId(macAddress, platformId)
    }
}
