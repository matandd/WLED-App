package ca.cgagnier.wlednativeandroid.service.ble

/**
 * GATT layout and chunk framing for the ble_json usermod (protocol v2, INFO `pv` 2).
 *
 * Framing matches `tools/ble_json_client.py`: a START chunk carries a uint16 little-endian
 * length, the low 6 bits of the header are the sequence, and a new START aborts the previous
 * message. Notification size is capped by the firmware; the reassembler does not assume it.
 */
object BleJsonProtocol {
    const val SERVICE_UUID = "6f0e0001-a3c4-4b8e-9d3e-1d7a5e0c2b10"
    const val RX_UUID = "6f0e0002-a3c4-4b8e-9d3e-1d7a5e0c2b10"
    const val TX_UUID = "6f0e0003-a3c4-4b8e-9d3e-1d7a5e0c2b10"
    const val INFO_UUID = "6f0e0004-a3c4-4b8e-9d3e-1d7a5e0c2b10"

    const val PROTOCOL_VERSION = 2
    const val MAX_RX_BYTES = 8192
    const val MAX_TX_BYTES = 16384
    const val MAX_WRITE_CHUNK = 512
    const val MAX_NOTIFY_CHUNK = 240
    const val ATT_OVERHEAD = 3
    const val REQUESTED_MTU = 517
    const val DEFAULT_ATT_MTU = 23

    const val FLAG_START = 0x80
    const val FLAG_END = 0x40
    const val SEQ_MASK = 0x3F
    const val LENGTH_PREFIX = 2
    const val BYTE_MASK = 0xFF
    const val BYTE_BITS = 8

    /** Wi-Fi is tried for this long before a BLE-capable device falls back. */
    const val WIFI_PROBE_MS = 1_500L

    const val REQUEST_TIMEOUT_MS = 10_000L
    const val BUSY_RETRIES = 3
    const val BUSY_RETRY_DELAY_MS = 50L
}

/**
 * Documented `error` values. Code 3 (JSON buffer locked) is in the v6 core and is absent from
 * the v2 readme table. It is still recognized so a retry can treat it like busy.
 */
object BleJsonError {
    const val BUSY = 2
    const val JSON_BUFFER = 3
    const val UNKNOWN_RQ = 4
    const val BAD_JSON = 9
    const val OVERSIZE = 40
    const val SEQUENCE = 41
    const val LENGTH = 42
    const val TIMEOUT = 43
    const val TOO_BIG = 44

    fun isRetryable(code: Int): Boolean = code == BUSY || code == JSON_BUFFER
}

/** `rq` values. v2 adds the reads the web UI uses; phase 1 calls `state`, `info`, `si`, and `cfg`. */
object BleRequest {
    const val STATE = "state"
    const val INFO = "info"
    const val SI = "si"
    const val EFFECTS = "eff"
    const val PALETTES = "pal"
    const val FXDATA = "fxdata"
    const val PALX = "palx"
    const val NODES = "nodes"
    const val CFG = "cfg"
    const val PINS = "pins"
    const val NET = "net"
    const val HTTP = "http"

    const val PAGE = "page"
    const val METHOD = "m"
    const val PATH = "p"
    const val BODY = "b"
    const val BODY_BASE64 = "b64"
    const val OFFSET = "off"
    const val MORE = "more"
    const val STATUS = "st"
    const val CONTENT_TYPE = "ct"
    const val RID = "rid"
    const val RQ = "rq"
    const val ERROR = "error"
    const val STATE_KEY = "state"
    const val INFO_KEY = "info"
    const val EFFECTS_KEY = "effects"
    const val PALETTES_KEY = "palettes"
    const val NETWORKS = "networks"
}

object BleJsonFraming {
    /**
     * Split [body] into ATT payloads of at most [chunkSize] bytes, including the 1-byte header.
     * [chunkSize] is the maximum write or notify value (ATT MTU minus 3), not the MTU itself.
     */
    fun frame(body: ByteArray, chunkSize: Int, declaredLength: Int? = null): List<ByteArray> {
        require(chunkSize > 1) { "chunkSize must leave room for the header" }
        val total = declaredLength ?: body.size
        val data = ByteArray(BleJsonProtocol.LENGTH_PREFIX + body.size)
        data[0] = (total and BleJsonProtocol.BYTE_MASK).toByte()
        data[1] = ((total shr BleJsonProtocol.BYTE_BITS) and BleJsonProtocol.BYTE_MASK).toByte()
        body.copyInto(data, destinationOffset = BleJsonProtocol.LENGTH_PREFIX)
        val room = chunkSize - 1
        val out = ArrayList<ByteArray>()
        var offset = 0
        var seq = 0
        do {
            val end = minOf(offset + room, data.size)
            val partLength = end - offset
            var header = seq and BleJsonProtocol.SEQ_MASK
            if (offset == 0) header = header or BleJsonProtocol.FLAG_START
            if (end >= data.size) header = header or BleJsonProtocol.FLAG_END
            val chunk = ByteArray(1 + partLength)
            chunk[0] = header.toByte()
            if (partLength > 0) {
                data.copyInto(chunk, destinationOffset = 1, startIndex = offset, endIndex = end)
            }
            out.add(chunk)
            offset = end
            seq = seq + 1 and BleJsonProtocol.SEQ_MASK
        } while (offset < data.size)
        return out
    }
}

class BleFramingException(message: String) : Exception(message)

/**
 * Reassembles framed chunks. A START drops any unfinished message. A sequence gap or a length
 * mismatch throws and clears the message so the next START can begin cleanly.
 */
class BleReassembler {
    private var buffer = ByteArray(0)
    private var expected = 0
    private var seq = 0
    private var active = false

    fun reset() {
        buffer = ByteArray(0)
        expected = 0
        seq = 0
        active = false
    }

    fun feed(chunk: ByteArray): ByteArray? {
        if (chunk.isEmpty()) throw BleFramingException("empty chunk")
        val header = chunk[0].toInt() and BleJsonProtocol.BYTE_MASK
        val payload = chunk.copyOfRange(1, chunk.size)
        if (header and BleJsonProtocol.FLAG_START != 0) {
            readStart(header, payload)
        } else {
            readContinuation(header, payload)
        }
        if (header and BleJsonProtocol.FLAG_END != 0) {
            return finish()
        }
        return null
    }

    private fun readStart(header: Int, payload: ByteArray) {
        if (payload.size < BleJsonProtocol.LENGTH_PREFIX) {
            reset()
            throw BleFramingException("short START")
        }
        expected = (payload[0].toInt() and BleJsonProtocol.BYTE_MASK) or
            ((payload[1].toInt() and BleJsonProtocol.BYTE_MASK) shl BleJsonProtocol.BYTE_BITS)
        buffer = payload.copyOfRange(BleJsonProtocol.LENGTH_PREFIX, payload.size)
        seq = header and BleJsonProtocol.SEQ_MASK
        active = true
    }

    private fun readContinuation(header: Int, payload: ByteArray) {
        val expectedSeq = seq + 1 and BleJsonProtocol.SEQ_MASK
        if (!active || header and BleJsonProtocol.SEQ_MASK != expectedSeq) {
            reset()
            throw BleFramingException("sequence gap")
        }
        seq = header and BleJsonProtocol.SEQ_MASK
        append(payload)
    }

    private fun finish(): ByteArray {
        active = false
        if (buffer.size != expected) {
            val size = buffer.size
            val declared = expected
            reset()
            throw BleFramingException("length $size != $declared")
        }
        val message = buffer
        buffer = ByteArray(0)
        return message
    }

    private fun append(payload: ByteArray) {
        if (payload.isEmpty()) return
        val next = ByteArray(buffer.size + payload.size)
        buffer.copyInto(next)
        payload.copyInto(next, destinationOffset = buffer.size)
        buffer = next
    }
}
