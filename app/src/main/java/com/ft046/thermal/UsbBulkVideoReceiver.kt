package com.ft046.thermal

import android.hardware.usb.*

class UsbBulkVideoReceiver(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onLog: (String) -> Unit
) {
    @Volatile
    private var isRunning = false
    private var cdcReadThread: Thread? = null

    private var connection: UsbDeviceConnection? = null

    private var cmdEp1: UsbEndpoint? = null // EP 0x02
    private var cmdEp2: UsbEndpoint? = null // EP 0x04
    private var cmdEp3: UsbEndpoint? = null // EP 0x03

    private var respEp1: UsbEndpoint? = null // EP 0x82
    private var respEp2: UsbEndpoint? = null // EP 0x86

    fun start() {
        if (isRunning) return
        isRunning = true
        initAndStartCdc()
    }

    fun stop() {
        isRunning = false
        cdcReadThread?.interrupt()
        cdcReadThread = null
        try { connection?.close() } catch (_: Exception) {}
        connection = null
    }

    fun sendCommandToAll(packet: ByteArray, desc: String) {
        val conn = connection ?: return

        var s1 = -1
        var s2 = -1
        var s3 = -1

        cmdEp1?.let { s1 = conn.bulkTransfer(it, packet, packet.size, 300) }
        cmdEp2?.let { s2 = conn.bulkTransfer(it, packet, packet.size, 300) }
        cmdEp3?.let { s3 = conn.bulkTransfer(it, packet, packet.size, 300) }

        onLog("-> $desc (EP2: $s1 B, EP4: $s2 B, EP3: $s3 B)")
    }

    fun triggerShutter() {
        val ff5a = byteArrayOf(
            0xFF.toByte(), 0x5A.toByte(), 0x00, 0x03, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xF4.toByte(), 0x57
        )
        sendCommandToAll(ff5a, "NUC [FF 5A]")

        val p7e = byteArrayOf(0x7E.toByte(), 0x02, 0x01, 0x01, 0x02, 0x00, 0x7E.toByte())
        sendCommandToAll(p7e, "NUC [7E]")
    }

    fun startSensorStream() {
        val cmdStart1 = byteArrayOf(0x7E.toByte(), 0x02, 0x05, 0x01, 0x06, 0x00, 0x7E.toByte())
        sendCommandToAll(cmdStart1, "Start Stream [7E]")

        val cmdStart2 = buildPacket(0x0001, 0x02, byteArrayOf(0x01))
        sendCommandToAll(cmdStart2, "Start Video [FF 5A]")
    }

    fun setZoom(level: Int) {
        val packet = buildPacket(0x0004, 0x00, byteArrayOf(level.toByte()))
        sendCommandToAll(packet, "Зум ${1 shl level}x")
    }

    fun setPalette(id: Int) {
        val packet = buildPacket(0x0002, 0x00, byteArrayOf(id.toByte()))
        sendCommandToAll(packet, "Палитра ID $id")
    }

    fun requestVersion() {
        val packet = byteArrayOf(
            0xFF.toByte(), 0x5A.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xC7.toByte(), 0x57
        )
        sendCommandToAll(packet, "Запрос версии")
    }

    private fun buildPacket(cmd: Int, subCmd: Int, payload: ByteArray): ByteArray {
        val packet = ByteArray(10 + payload.size + 2)
        packet[0] = 0xFF.toByte()
        packet[1] = 0x5A.toByte()
        packet[2] = 0x00.toByte()

        packet[3] = (cmd and 0xFF).toByte()
        packet[4] = ((cmd shr 8) and 0xFF).toByte()
        packet[5] = (subCmd and 0xFF).toByte()

        val len = payload.size
        packet[6] = (len and 0xFF).toByte()
        packet[7] = ((len shr 8) and 0xFF).toByte()
        packet[8] = ((len shr 16) and 0xFF).toByte()
        packet[9] = ((len shr 24) and 0xFF).toByte()

        if (len > 0) System.arraycopy(payload, 0, packet, 10, len)

        var crc = 0xFFFF
        for (i in 0 until 10 + len) {
            crc = crc xor (packet[i].toInt() and 0xFF)
            for (j in 0 until 8) {
                crc = if ((crc and 0x0001) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        packet[10 + len] = (crc and 0xFF).toByte()
        packet[10 + len + 1] = ((crc shr 8) and 0xFF).toByte()
        return packet
    }

    private fun formatBytes(buf: ByteArray, len: Int): String {
        val sb = StringBuilder()
        for (i in 0 until minOf(len, buf.size)) {
            sb.append(String.format("%02X ", buf[i]))
        }
        return sb.toString().trim()
    }

    private fun initAndStartCdc() {
        val conn = usbManager.openDevice(device)
        if (conn == null) {
            onLog("ОШИБКА: не удалось открыть устройство")
            return
        }
        connection = conn

        val lineCoding = byteArrayOf(
            0x00.toByte(), 0xC2.toByte(), 0x01.toByte(), 0x00.toByte(), // 115200
            0x00.toByte(), 0x00.toByte(), 0x08.toByte()
        )

        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            if (uif.interfaceClass == 2) {
                conn.claimInterface(uif, true)
                conn.controlTransfer(0x21, 0x20, 0, uif.id, lineCoding, lineCoding.size, 1000)
                conn.controlTransfer(0x21, 0x22, 0x0003, uif.id, null, 0, 1000)
            }
            if (uif.interfaceClass == 10) {
                conn.claimInterface(uif, true)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    val addr = ep.address and 0xFF
                    if (ep.direction == UsbConstants.USB_DIR_OUT) {
                        if (addr == 0x02) cmdEp1 = ep
                        if (addr == 0x04) cmdEp2 = ep
                    } else if (ep.direction == UsbConstants.USB_DIR_IN) {
                        if (addr == 0x82) respEp1 = ep
                        if (addr == 0x86) respEp2 = ep
                    }
                }
            }
            if (uif.id == 4 || uif.interfaceClass == 3) {
                conn.claimInterface(uif, true)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    val addr = ep.address and 0xFF
                    if (ep.direction == UsbConstants.USB_DIR_OUT && addr == 0x03) {
                        cmdEp3 = ep
                    }
                }
            }
        }

        onLog("Командные порты FT046 активированы.")

        cdcReadThread = Thread({
            val inBuf = ByteArray(512)
            var lastTempLog = 0L

            while (isRunning) {
                var hadData = false

                respEp1?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 20)
                    if (r > 0) {
                        hadData = true
                        onLog("<- Ответ [Порт 1]: ${formatBytes(inBuf, r)}")
                    }
                }

                respEp2?.let { ep ->
                    val r = conn.bulkTransfer(ep, inBuf, inBuf.size, 20)
                    if (r >= 8) {
                        hadData = true
                        for (i in 0 until r - 7) {
                            if (inBuf[i] == 0x7E.toByte() && inBuf[i + 1] == 0x04.toByte() && inBuf[i + 2] == 0x05.toByte()) {
                                val tLow = inBuf[i + 3].toInt() and 0xFF
                                val tHigh = inBuf[i + 4].toInt() and 0xFF
                                val rawTemp = (tHigh shl 8) or tLow
                                val tempC = rawTemp / 100.0

                                val now = System.currentTimeMillis()
                                if (now - lastTempLog > 2500) {
                                    lastTempLog = now
                                    onLog("🔥 Сенсор видит цель: %.2f °C".format(tempC))
                                }
                                break
                            }
                        }
                    }
                }

                if (!hadData) {
                    try { Thread.sleep(15) } catch (_: Exception) {}
                }
            }
        }, "FT046-Telemetry").apply { start() }

        // Стартовый взвод сенсора
        try { Thread.sleep(200) } catch (_: Exception) {}
        startSensorStream()
    }
}
