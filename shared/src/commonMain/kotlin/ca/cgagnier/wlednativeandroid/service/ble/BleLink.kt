package ca.cgagnier.wlednativeandroid.service.ble

import ca.cgagnier.wlednativeandroid.service.api.defaultJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile

/**
 * One request in flight over a connected peripheral.
 *
 * Matches `rid` on object replies. A bare JSON array (`rq` `fxdata`) has no `rid` and completes
 * the in-flight request. Paged envelopes are joined before the request returns. Error 2 (and the
 * legacy buffer-locked code 3) is retried. Pushes are not replies.
 */
class BleLink(
    private val peripheral: BlePeripheral,
    private val scope: CoroutineScope,
    private val json: Json = defaultJson,
    private val timeoutMs: Long = BleJsonProtocol.REQUEST_TIMEOUT_MS,
) {
    private val requestMutex = Mutex()
    private val reassembler = BleReassembler()
    private val pages = BlePageAssembler(json)
    private var collectJob: Job? = null
    private var pending: CompletableDeferred<JsonElement>? = null
    private var pendingRid: String? = null
    private var closed = false

    /** Set when a page of a multi-page reply arrives, so the wait is extended instead of failing. */
    @Volatile
    private var sawPage = false

    private val _pushes = MutableSharedFlow<JsonObject>(
        extraBufferCapacity = PUSH_BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val pushes: Flow<JsonObject> = _pushes.asSharedFlow()

    fun start() {
        if (collectJob?.isActive == true) return
        collectJob = scope.launch {
            peripheral.notifications.collect { chunk -> onChunk(chunk) }
        }
    }

    suspend fun request(body: JsonObject, timeoutMs: Long = this.timeoutMs): JsonElement = requestMutex.withLock {
        check(!closed) { "BLE link is closed" }
        val rid = body.ridOrNull() ?: nextRid()
        val payload = body.withRid(rid)
        var attempt = 0
        var result: JsonElement? = null
        while (result == null) {
            val reply = sendOnce(payload, rid, timeoutMs)
            val code = (reply as? JsonObject)?.errorCode()
            val retry = code != null &&
                BleJsonError.isRetryable(code) &&
                attempt < BleJsonProtocol.BUSY_RETRIES
            if (retry) {
                attempt++
                delay(BleJsonProtocol.BUSY_RETRY_DELAY_MS)
            } else {
                result = reply
            }
        }
        result
    }

    fun close() {
        if (closed) return
        closed = true
        collectJob?.cancel()
        collectJob = null
        val waiter = pending
        pending = null
        pendingRid = null
        if (waiter != null && !waiter.isCompleted) {
            waiter.completeExceptionally(BleUnavailableException("Bluetooth link closed"))
        }
    }

    private suspend fun sendOnce(payload: JsonObject, rid: String, timeoutMs: Long): JsonElement {
        val waiter = CompletableDeferred<JsonElement>()
        pending = waiter
        pendingRid = rid
        pages.reset()
        sawPage = false
        val bytes = json.encodeToString(JsonObject.serializer(), payload).encodeToByteArray()
        val chunkSize = peripheral.chunkSize().coerceIn(MIN_CHUNK, BleJsonProtocol.MAX_WRITE_CHUNK)
        for (chunk in BleJsonFraming.frame(bytes, chunkSize)) {
            peripheral.write(chunk, withResponse = true)
        }
        return awaitReply(waiter, rid, timeoutMs)
    }

    /**
     * Each page of a tunnel body (presets and other files can exceed 64 KB) restarts the wait.
     * A silent gap of [timeoutMs] still fails the request.
     */
    private suspend fun awaitReply(
        waiter: CompletableDeferred<JsonElement>,
        rid: String,
        timeoutMs: Long,
    ): JsonElement {
        while (!waiter.isCompleted) {
            sawPage = false
            try {
                return withTimeout(timeoutMs) { waiter.await() }
            } catch (e: TimeoutCancellationException) {
                if (sawPage && !waiter.isCompleted) continue
                if (pending === waiter) pending = null
                throw BleTimeoutException("no reply to rid=$rid", e)
            }
        }
        return waiter.await()
    }

    private fun onChunk(chunk: ByteArray) {
        val message = try {
            reassembler.feed(chunk)
        } catch (e: BleFramingException) {
            reassembler.reset()
            pending?.completeExceptionally(e)
            pending = null
            return
        } ?: return
        val element = try {
            json.parseToJsonElement(message.decodeToString())
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // A notify that is not JSON cannot satisfy the in-flight request.
            pending?.completeExceptionally(BleFramingException("non-JSON notify: ${e.message}"))
            pending = null
            return
        }
        when (val inbound = element.classifyInbound()) {
            is BleInbound.Push -> _pushes.tryEmit(inbound.body)
            is BleInbound.Page -> onPage(inbound.body)
            is BleInbound.Reply -> completeIfMatched(inbound.body)
        }
    }

    private fun onPage(page: JsonObject) {
        val rid = page.ridOrNull()
        if (pendingRid != null && rid != null && rid != pendingRid) return
        sawPage = true
        val document = try {
            pages.accept(page)
        } catch (e: BleFramingException) {
            pages.reset()
            pending?.completeExceptionally(e)
            pending = null
            return
        } ?: return
        completeIfMatched(document, ridAlreadyChecked = true)
    }

    private fun completeIfMatched(element: JsonElement, ridAlreadyChecked: Boolean = false) {
        val waiter = pending ?: return
        if (!ridAlreadyChecked && !matchesPending(element)) return
        pending = null
        pendingRid = null
        waiter.complete(element)
    }

    private fun matchesPending(element: JsonElement): Boolean {
        val obj = element as? JsonObject ?: return true
        val rid = obj.ridOrNull()
        if (rid == null) {
            val pendingAndNotPush = pendingRid != null && !obj.isStatePush()
            return obj.errorCode() != null || pendingAndNotPush
        }
        return rid == pendingRid
    }

    private fun nextRid(): String = "r${ridCounter++}"

    private companion object {
        const val PUSH_BUFFER = 32
        const val MIN_CHUNK = 20
        var ridCounter: Int = 1
    }
}

class BleTimeoutException(message: String, cause: Throwable? = null) : Exception(message, cause)

class BleUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A connected GATT session. [chunkSize] is the maximum ATT payload, header included. */
interface BlePeripheral {
    fun chunkSize(): Int
    val notifications: Flow<ByteArray>

    @Throws(BleUnavailableException::class, BleTimeoutException::class, CancellationException::class)
    suspend fun write(value: ByteArray, withResponse: Boolean)
    suspend fun close()
}
