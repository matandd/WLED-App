package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.service.websocket.LinkTransport
import ca.cgagnier.wlednativeandroid.service.websocket.WebsocketStatus

/**
 * Prefer Wi-Fi. After the probe, a BLE-capable device is driven over BLE until Wi-Fi connects,
 * then BLE is dropped so the pendant's single client slot is free.
 */
data class TransportDecision(
    val reportedStatus: WebsocketStatus,
    val active: LinkTransport?,
    val startBle: Boolean,
    val stopBle: Boolean,
)

fun decideTransport(
    wifi: WebsocketStatus,
    ble: WebsocketStatus,
    bleAllowed: Boolean,
    probeElapsed: Boolean,
): TransportDecision {
    if (wifi == WebsocketStatus.CONNECTED) {
        return TransportDecision(
            reportedStatus = WebsocketStatus.CONNECTED,
            active = LinkTransport.WIFI,
            startBle = false,
            stopBle = ble != WebsocketStatus.DISCONNECTED,
        )
    }
    if (!bleAllowed || !probeElapsed) {
        return TransportDecision(
            reportedStatus = wifi,
            active = null,
            startBle = false,
            stopBle = ble != WebsocketStatus.DISCONNECTED,
        )
    }
    val reported = when {
        ble == WebsocketStatus.CONNECTED -> WebsocketStatus.CONNECTED
        ble == WebsocketStatus.CONNECTING || wifi == WebsocketStatus.CONNECTING -> WebsocketStatus.CONNECTING
        else -> WebsocketStatus.DISCONNECTED
    }
    return TransportDecision(
        reportedStatus = reported,
        active = if (ble == WebsocketStatus.CONNECTED) LinkTransport.BLE else null,
        startBle = ble == WebsocketStatus.DISCONNECTED,
        stopBle = false,
    )
}
