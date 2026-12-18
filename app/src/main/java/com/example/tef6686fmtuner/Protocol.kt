package com.example.tef6686fmtuner

import java.util.UUID

object Protocol {
    // Nordic UART Service — совпадает с defines в скетче
    val SERVICE_UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")

    // TX — приёмник → телефон (notify)
    val TX_UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")

    // RX — телефон → приёмник (write)
    val RX_UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
}
