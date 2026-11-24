package io.github.gua123.mediagate.data.storage.webdav

import io.github.gua123.mediagate.data.storage.api.RangeStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * 把一段流读到 EOF（单测里反复用）。
 *
 * @param bufferSize 单次读的字节数。默认 8 是给"请求次数"类断言用的（小缓冲 = 多次读）；
 *   并行窗口的用例要读几 MiB，用 8 字节缓冲会白跑几十万次循环，那些用例传 64 KiB。
 */
internal suspend fun readAll(stream: RangeStream, bufferSize: Int = 8): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(bufferSize)
    while (true) {
        val n = stream.read(buffer, 0, buffer.size)
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

internal fun utf8(text: String): ByteArray = text.toByteArray(StandardCharsets.UTF_8)

internal fun text(bytes: ByteArray): String = String(bytes, StandardCharsets.UTF_8)
