package ca.cgagnier.wlednativeandroid.service

import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.model.bleOnlyAddress
import ca.cgagnier.wlednativeandroid.model.hasNetworkAddress
import ca.cgagnier.wlednativeandroid.model.macLookupKeys
import ca.cgagnier.wlednativeandroid.model.normalizeWledMac
import ca.cgagnier.wlednativeandroid.model.wledapi.Info
import ca.cgagnier.wlednativeandroid.repository.DeviceRepository
import ca.cgagnier.wlednativeandroid.repository.RepositoryDao
import ca.cgagnier.wlednativeandroid.repository.getOrCreateRepositoryId
import ca.cgagnier.wlednativeandroid.service.api.DeviceApiFactory
import ca.cgagnier.wlednativeandroid.service.ble.BleIdentityProvider
import ca.cgagnier.wlednativeandroid.service.ble.BleInfoSummary
import ca.cgagnier.wlednativeandroid.service.ble.BleRequestGateway
import ca.cgagnier.wlednativeandroid.service.ble.BleSighting
import ca.cgagnier.wlednativeandroid.service.update.explicitRepository
import ca.cgagnier.wlednativeandroid.service.update.getRepositoryFromInfo
import ca.cgagnier.wlednativeandroid.util.isIpAddress
import ca.cgagnier.wlednativeandroid.util.sanitizeAddress
import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TAG = "DeviceFirstContactService"
private val logger = Logger.withTag(TAG)

/**
 * Failures of the first contact with a device.
 */
sealed class DeviceFirstContactException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class MissingMacAddress(val address: String) :
        DeviceFirstContactException("Could not retrieve MAC address for device at $address")

    class HttpError(val address: String, val statusCode: Int) :
        DeviceFirstContactException("Device at $address responded with HTTP $statusCode")

    class RequestFailed(val address: String, cause: Throwable) :
        DeviceFirstContactException("Request to device at $address failed: ${cause.message}", cause)
}

/**
 * Service responsible for handling the first contact with a device.
 * Fetches device info and handles the creation or update of the [Device] record in the repository.
 */
class DeviceFirstContactService(
    private val repositoryDao: RepositoryDao,
    private val repository: DeviceRepository,
    private val deviceApiFactory: DeviceApiFactory,
    private val onDeviceAddressUpdated: suspend (Device) -> Unit = {},
    private val bleGateway: BleRequestGateway = BleRequestGateway.Unavailable,
    private val bleIdentity: BleIdentityProvider = BleIdentityProvider(),
) {
    constructor(
        repositoryDao: RepositoryDao,
        repository: DeviceRepository,
        deviceApiFactory: DeviceApiFactory,
    ) : this(repositoryDao, repository, deviceApiFactory, {})

    private val bleLock = Mutex()
    private val bleKnown = mutableSetOf<String>()
    private val bleInFlight = mutableSetOf<String>()

    /**
     * Fetches device information using its address, then ensures a corresponding
     * device record exists in the database (creating or updating its address
     * as necessary). Returns the device.
     *
     * @param rawAddress The network address input (e.g., "http://192.168.1.1/" or "wled.local").
     * @return The created or updated [Device].
     * @throws DeviceFirstContactException if device info cannot be fetched or lacks a MAC address.
     */
    @Throws(DeviceFirstContactException::class, CancellationException::class)
    suspend fun fetchAndUpsertDevice(rawAddress: String): Device {
        val cleanAddress = rawAddress.sanitizeAddress()
        logger.d { "Trying to contact device at: $cleanAddress" }
        val info = fetchDeviceInfo(cleanAddress)

        val macAddress = info.macAddress
        if (macAddress.isNullOrEmpty()) {
            logger.e { "Could not retrieve MAC address for device at $cleanAddress. Response: $info" }
            throw DeviceFirstContactException.MissingMacAddress(cleanAddress)
        }

        val existingDevice = repository.findDeviceByMacAddress(macAddress)
        if (existingDevice == null) {
            logger.d { "No existing device found for MAC: $macAddress. Creating new entry." }
            return createDevice(macAddress, cleanAddress, info)
        }
        return updateExistingDevice(existingDevice, cleanAddress, info)
    }

    /**
     * Attempts to identify and update a device using only the MAC address from mDNS/Discovery.
     * This avoids a network call to the device if we already know who it is.
     *
     * @param macAddress The MAC address found via mDNS (can be null/empty).
     * @param rawAddress The new IP address or hostname.
     * @return true if the device was found and processed (updated or skipped), false otherwise.
     */
    suspend fun tryUpdateAddress(macAddress: String?, rawAddress: String): Boolean {
        if (macAddress.isNullOrEmpty()) {
            return false
        }
        val cleanAddress = rawAddress.sanitizeAddress()
        val existingDevice = repository.findDeviceByMacAddress(macAddress) ?: return false

        val effectiveAddress = resolveEffectiveAddress(existingDevice.address, cleanAddress)
        if (existingDevice.address != effectiveAddress) {
            logger.i { "Fast update: IP changed for ${existingDevice.originalName} ($macAddress)" }
            try {
                repository.updateAddress(existingDevice.macAddress, effectiveAddress)
                onDeviceAddressUpdated(existingDevice.copy(address = effectiveAddress))
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                logger.e(e) { "Failed to save fast update for $macAddress" }
            }
        } else {
            logger.d { "Fast update: Device address unchanged for $macAddress" }
        }
        return true
    }

    /**
     * Processes a device discovered on the local network via mDNS/Bonjour.
     *
     * Attempts the fast database-only address update first when a MAC address is known,
     * falling back to fetching device info over HTTP and upserting the device record.
     * Network or persistence failures are logged rather than thrown so discovery loops
     * continue uninterrupted.
     */
    suspend fun processDiscoveredDevice(device: DiscoveredDevice) {
        processDiscoveredDevice(rawAddress = device.address, macAddress = device.macAddress)
    }

    /**
     * Convenience overload of [processDiscoveredDevice] taking raw address and optional MAC address.
     */
    suspend fun processDiscoveredDevice(rawAddress: String, macAddress: String?) {
        try {
            if (!tryUpdateAddress(macAddress = macAddress, rawAddress = rawAddress)) {
                fetchAndUpsertDevice(rawAddress = rawAddress)
            }
        } catch (e: DeviceFirstContactException) {
            logger.e(e) { "Failed to fetch/upsert discovered device at $rawAddress" }
        }
    }

    private suspend fun createDevice(macAddress: String, address: String, info: Info): Device {
        logger.d { "Creating new device entry for MAC: $macAddress at address: $address" }
        val deviceRepositoryStr = getRepositoryFromInfo(info)
        val repoId = repositoryDao.getOrCreateRepositoryId(deviceRepositoryStr)

        val device = Device(
            macAddress = macAddress,
            address = address,
            originalName = info.name,
            repositoryId = repoId,
        )
        repository.insert(device)
        return device
    }

    private suspend fun updateExistingDevice(existingDevice: Device, newAddress: String, info: Info): Device {
        val effectiveAddress = resolveEffectiveAddress(existingDevice.address, newAddress)
        val repoId = info.explicitRepository()?.let { repositoryDao.getOrCreateRepositoryId(it) }
            ?: existingDevice.repositoryId

        val addressChanged = existingDevice.address != effectiveAddress
        val nameChanged = existingDevice.originalName != info.name
        val repoChanged = existingDevice.repositoryId != repoId

        if (!addressChanged && !nameChanged && !repoChanged) {
            logger.d { "Device already exists for MAC and is unchanged: ${existingDevice.macAddress}" }
            return existingDevice
        }

        logger.d { "Updating existing device for MAC: ${existingDevice.macAddress}" }
        val mac = existingDevice.macAddress
        if (addressChanged) {
            repository.updateAddress(mac, effectiveAddress)
        }
        if (nameChanged) {
            repository.updateOriginalName(mac, info.name)
        }
        if (repoChanged) {
            repository.updateRepositoryId(mac, repoId)
        }

        val updatedDevice = existingDevice.copy(
            address = effectiveAddress,
            originalName = info.name,
            repositoryId = repoId,
        )
        onDeviceAddressUpdated(updatedDevice)
        return updatedDevice
    }

    /**
     * A BLE advertisement. Reads INFO once to learn the Wi-Fi MAC, then joins or creates the device.
     * Later advertisements for the same peripheral only refresh the in-memory "known" set.
     */
    suspend fun processBleSighting(sighting: BleSighting) {
        val shouldRead = bleLock.withLock {
            if (sighting.platformId in bleKnown || sighting.platformId in bleInFlight) {
                false
            } else {
                bleInFlight += sighting.platformId
                true
            }
        }
        if (!shouldRead) return
        try {
            if (repository.findDeviceByPlatformBleId(sighting.platformId) != null) {
                rememberBle(sighting.platformId)
                return
            }
            val summary = bleGateway.readInfoSummary(sighting.platformId)
            upsertFromBleSummary(sighting.platformId, summary)
            rememberBle(sighting.platformId)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // A failed INFO read should be retried on the next advertisement.
            logger.e(e) { "BLE discovery failed for ${sighting.platformId}" }
        } finally {
            bleLock.withLock { bleInFlight.remove(sighting.platformId) }
        }
    }

    private suspend fun rememberBle(platformId: String) {
        bleLock.withLock {
            bleKnown += platformId
            bleInFlight.remove(platformId)
        }
    }

    private suspend fun upsertFromBleSummary(platformId: String, summary: BleInfoSummary) {
        val mac = normalizeWledMac(summary.mac)
        if (mac.isEmpty()) {
            logger.e { "BLE INFO for $platformId has no MAC: $summary" }
            return
        }
        val existing = findByMacKeys(summary.mac)
        if (existing == null) {
            val created = bleIdentity.writer.stamp(
                Device(
                    macAddress = mac,
                    address = bleOnlyAddress(mac),
                    originalName = summary.name,
                    bleCapable = true,
                ),
                platformId,
            )
            repository.insert(created)
            logger.i { "Added BLE device $mac (${summary.name})" }
            return
        }
        bleIdentity.writer.persist(repository, existing.macAddress, platformId)
        if (summary.name.isNotBlank() && summary.name != existing.originalName) {
            repository.updateOriginalName(existing.macAddress, summary.name)
        }
        if (!existing.hasNetworkAddress()) {
            logger.d { "BLE device ${existing.macAddress} still has no Wi-Fi address" }
        }
    }

    private suspend fun findByMacKeys(rawMac: String): Device? {
        for (key in macLookupKeys(rawMac)) {
            repository.findDeviceByMacAddress(key)?.let { return it }
        }
        return null
    }

    /**
     * Keeps user-defined hostnames (e.g. "wled.local") and only updates the stored address if the
     * existing address is an IP literal. This avoids overriding a hostname that may be reachable
     * across networks.
     */
    private fun resolveEffectiveAddress(existingAddress: String, newAddress: String): String =
        if (existingAddress.isIpAddress()) newAddress else existingAddress

    @Suppress("ThrowsCount")
    private suspend fun fetchDeviceInfo(address: String): Info {
        val response = try {
            deviceApiFactory.create(address).getInfo()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            throw DeviceFirstContactException.RequestFailed(address, e)
        }

        val info = response.body
        if (!response.isSuccessful || info == null) {
            logger.e { "Device at $address responded with HTTP ${response.code}" }
            throw DeviceFirstContactException.HttpError(address, response.code)
        }
        return info
    }
}
