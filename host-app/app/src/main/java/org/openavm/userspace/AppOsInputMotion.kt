// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

// Linux evdev scan codes from the GSI's Generic.kl. 102 is MOVE_HOME, not HOME.
internal enum class GuestKey(val code: Int) {
    POWER(116), WAKEUP(143), BACK(158), HOME(172), RECENTS(580),
}

/**
 * Per-session touch state. The view supplies coordinates in the displayed Guest content, 0..1.
 * AppOS 534fd482 gfxwire.rs expects one 32-byte REC_INPUT per evdev event on event1.
 */
internal class AppOsInputMotion {
    data class Point(val id: Int, val x: Float, val y: Float, val pressure: Float) {
        fun valid() = id in 0..31 && x in 0f..1f && y in 0f..1f && pressure.isFinite() && pressure >= 0f
    }

    private val ids = IntArray(10) { -1 }
    private val tracking = IntArray(ids.size) { -1 }
    private var nextTracking = 0
    val active: Boolean get() = ids.any { it >= 0 }

    fun down(id: Int, x: Float, y: Float, pressure: Float): ByteArray? {
        val point = Point(id, x, y, pressure)
        if (!point.valid() || id in ids) return null
        val slot = ids.indexOf(-1)
        if (slot < 0) return null
        // A finger can stay down across a wrap of the 16-bit tracking counter.
        while (nextTracking in tracking) nextTracking = (nextTracking + 1) and 0xffff
        ids[slot] = id
        tracking[slot] = nextTracking
        nextTracking = (nextTracking + 1) and 0xffff
        return batch(5) {
            abs(MT_SLOT, slot)
            abs(MT_TRACKING_ID, tracking[slot])
            position(point)
        }
    }

    /** A MOVE must describe exactly the active contacts, in any pointer order. */
    fun move(points: List<Point>): ByteArray? {
        if (points.isEmpty() || points.size != ids.count { it >= 0 }) return null
        var seen = 0
        for (point in points) {
            if (!point.valid() || point.id !in ids) return null
            val bit = 1 shl point.id
            if ((seen and bit) != 0) return null
            seen = seen or bit
        }
        return batch(4 * points.size) {
            for (point in points) {
                abs(MT_SLOT, ids.indexOf(point.id))
                position(point)
            }
        }
    }

    fun up(id: Int): ByteArray? {
        if (id !in 0..31) return null
        val slot = ids.indexOf(id)
        if (slot < 0) return null
        return batch(2) { release(slot) }
    }

    fun cancel(): ByteArray? {
        val count = ids.count { it >= 0 }
        if (count == 0) return null
        return batch(2 * count) {
            for (slot in ids.indices) if (ids[slot] >= 0) release(slot)
        }
    }

    private fun ByteBuffer.release(slot: Int) {
        abs(MT_SLOT, slot)
        abs(MT_TRACKING_ID, -1)
        ids[slot] = -1
        tracking[slot] = -1
    }

    private fun ByteBuffer.position(point: Point) {
        abs(MT_POSITION_X, (point.x * 32767).roundToInt())
        abs(MT_POSITION_Y, (point.y * 32767).roundToInt())
        // Zero pressure is a hover to Android's MultiTouchInputMapper.
        abs(MT_PRESSURE, (point.pressure.coerceAtMost(1f) * 1024).roundToInt().coerceAtLeast(1))
    }

    private inline fun batch(count: Int, emit: ByteBuffer.() -> Unit): ByteArray {
        val buffer = ByteBuffer.allocate((count + 1) * 32).order(ByteOrder.LITTLE_ENDIAN)
        buffer.emit()
        buffer.record(0, 0, 0) // EV_SYN / SYN_REPORT
        return buffer.array()
    }

    private fun ByteBuffer.abs(code: Int, value: Int) = record(3, code, value)

    /** Keep both reports together. Never interleave a key with an ongoing gesture. */
    fun keyTap(key: GuestKey): ByteArray? {
        if (active) return null
        val buffer = ByteBuffer.allocate(4 * 32).order(ByteOrder.LITTLE_ENDIAN)
        for (value in 1 downTo 0) {
            buffer.record(1, key.code, value, device = 0)
            buffer.record(0, 0, 0, device = 0)
        }
        return buffer.array()
    }

    private fun ByteBuffer.record(type: Int, code: Int, value: Int, device: Long = 1L) {
        putInt(19).putInt(0)
        putLong((device shl 32) or (type.toLong() shl 16) or code.toLong())
        putLong(value.toLong()).putLong(0)
    }

    private companion object {
        const val MT_SLOT = 0x2f
        const val MT_POSITION_X = 0x35
        const val MT_POSITION_Y = 0x36
        const val MT_TRACKING_ID = 0x39
        const val MT_PRESSURE = 0x3a
    }
}
