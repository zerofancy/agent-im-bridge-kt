package top.ntutn.agent.bridge.android

import okio.Buffer
import okio.BufferedSource
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

private val sseLineEnd = "\r\n".encodeUtf8()
private val sseBom = "\uFEFF".encodeUtf8()
private val sseColon = ":".encodeUtf8()
private val sseEvent = "event".encodeUtf8()
private val sseData = "data".encodeUtf8()
private val snapshotEvent = "snapshot".encodeUtf8()

internal fun readSnapshots(
    source: BufferedSource,
    maxSnapshotBytes: Long,
    emit: (ByteArray) -> Boolean,
) {
    val lines = SseLines(source, maxSnapshotBytes)
    val data = Buffer()
    var type = ByteString.EMPTY
    var hasData = false
    var firstLine = true
    while (true) {
        var line = lines.read() ?: return
        if (firstLine) {
            firstLine = false
            if (line.startsWith(sseBom)) {
                line = line.substring(sseBom.size)
            }
        }
        if (line.size == 0) {
            if (type == snapshotEvent && hasData && !emit(data.readByteArray())) {
                return
            }
            type = ByteString.EMPTY
            data.clear()
            hasData = false
            continue
        }
        val separator = line.indexOf(sseColon)
        val field =
            if (separator == -1) {
                line
            } else {
                line.substring(0, separator)
            }
        if (field != sseEvent && field != sseData) {
            continue
        }
        var valueStart =
            if (separator == -1) {
                line.size
            } else {
                separator + 1
            }
        if (valueStart < line.size && line[valueStart] == ' '.code.toByte()) {
            valueStart++
        }
        val value = line.substring(valueStart)
        if (field == sseEvent) {
            type = value
        } else {
            val newline =
                if (hasData) {
                    1
                } else {
                    0
                }
            if (data.size + newline + value.size > maxSnapshotBytes) {
                throw ChatPayloadTooLarge()
            }
            if (hasData) {
                data.writeByte('\n'.code)
            }
            data.write(value)
            hasData = true
        }
    }
}

/** Search only bytes already read. Endless lines cannot grow the buffer beyond one frame. */
private class SseLines(private val source: BufferedSource, private val maxSnapshotBytes: Long) {
    private var afterCarriageReturn = false

    fun read(): ByteString? {
        if (afterCarriageReturn && source.request(1) && source.buffer[0] == '\n'.code.toByte()) {
            source.skip(1)
        }
        var searched = 0L
        // SSE field prefix and a possible BOM are outside the data-byte limit.
        val maxLineBytes = maxSnapshotBytes + 16
        while (source.request(searched + 1)) {
            val end = source.buffer.indexOfElement(sseLineEnd, searched)
            if (end >= 0) {
                if (end > maxLineBytes) {
                    throw ChatPayloadTooLarge()
                }
                val line = source.readByteString(end)
                afterCarriageReturn = source.readByte() == '\r'.code.toByte()
                return line
            }
            searched = source.buffer.size
            if (searched > maxLineBytes) {
                throw ChatPayloadTooLarge()
            }
        }
        // EOF does not dispatch an event without its final blank line.
        return null
    }
}
