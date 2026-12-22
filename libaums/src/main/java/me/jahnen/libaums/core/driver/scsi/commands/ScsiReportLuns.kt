package me.jahnen.libaums.core.driver.scsi.commands

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * LOCAL PATCH (docs/VENDOR_FIXES.md V32): REPORT LUNS (SPC-4 6.33, opcode 0xA0), how a UAS
 * drive is asked which logical units it has. Bulk-Only's GET MAX LUN is a class request of
 * the Bulk-Only setting and is not defined on the UAS one. The response is a 4-byte list
 * length, 4 reserved bytes, then one 8-byte LUN per unit.
 */
class ScsiReportLuns(private val allocationLength: Int) :
    CommandBlockWrapper(allocationLength, Direction.IN, 0, LENGTH) {

    override fun serialize(buffer: ByteBuffer) {
        super.serialize(buffer)
        buffer.apply {
            order(ByteOrder.BIG_ENDIAN)
            put(OPCODE)
            put(0.toByte())                 // reserved
            put(0.toByte())                 // SELECT REPORT 0: every addressable unit
            put(0.toByte()); put(0.toByte()); put(0.toByte())
            putInt(allocationLength)
            put(0.toByte())
            put(0.toByte())                 // control
        }
    }

    // A name the release build's R8 cannot rename (as ScsiInquiry's).
    override fun toString() = "ScsiReportLuns [allocationLength=$allocationLength]"

    companion object {
        private const val LENGTH: Byte = 12
        private const val OPCODE: Byte = 0xA0.toByte()

        /**
         * The LUNs in a REPORT LUNS response of [length] bytes: single-level peripheral (0) or
         * flat (1) addressing, the two USB bridges use, as 0..255; other forms are skipped.
         */
        fun parse(response: ByteArray, length: Int): List<Int> {
            if (length < 8) return emptyList()
            val listed = ByteBuffer.wrap(response, 0, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffff_ffffL
            val n = (minOf(listed, (length - 8).toLong()) / 8).toInt()
            return (0 until n).mapNotNull { i ->
                val b0 = response[8 + i * 8].toInt() and 0xFF
                val b1 = response[9 + i * 8].toInt() and 0xFF
                val lun = when (b0 shr 6) {
                    0 -> if (b0 and 0x3F == 0) b1 else null   // peripheral, bus 0
                    1 -> ((b0 and 0x3F) shl 8) or b1           // flat
                    else -> null
                }
                lun?.takeIf { it in 0..255 }
            }.distinct().sorted()
        }
    }
}
