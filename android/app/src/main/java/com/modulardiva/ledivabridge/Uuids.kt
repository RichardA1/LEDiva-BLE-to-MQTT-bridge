package com.modulardiva.ledivabridge

import java.util.UUID

/** GATT layout used by the LEDiva firmware (Nordic UART Service UUID convention). */
object Uuids {
    val SERVICE: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    /** Phone -> board (write). */
    val RX: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E")
    /** Board -> phone (notify). */
    val TX: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E")

    const val NAME_PREFIX = "LEDiva-"
    const val MAX_BOARDS = 5
    const val MTU = 247
}
