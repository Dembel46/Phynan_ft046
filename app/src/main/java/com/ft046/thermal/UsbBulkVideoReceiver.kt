package com.ft046.thermal

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.*
import java.io.ByteArrayOutputStream

class UsbBulkVideoReceiver(
    private val usbManager: UsbManager,
    private val device: UsbDevice,
    private val onLog: (String) -> Unit,
    private val onFrameReady: (Bitmap) -> Unit
) {
    @Volatile
    private var isRunning = false
    private var workerThread: Thread? = null

    val width = 640
    val height = 512

    fun start() {
        if (isRunning) return
        isRunning = true
        workerThread = Thread({ readLoop() }, "FT046-Receiver").apply { start() }
    }

    fun stop() {
        isRunning = false
        workerThread?.interrupt()
        workerThread = null
    }

    private fun readLoop() {
        var targetInterface: UsbInterface? = null
        var targetEndpoint: UsbEndpoint? = null

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            onLog("ОШИБКА: openDevice вернул null (нет прав USB)")
            return
        }

        onLog("Поиск видеоэндпоинта во всех конфигурациях...")

        // Сканируем все конфигурации устройства (для поиска Alternate Settings)
        val configCount = device.configurationCount
        for (c in 0 until configCount) {
            val config = device.getConfiguration(c)
            for (i in 0 until config.interfaceCount) {
                val uif = config.getInterface(i)
                onLog("Config #$c -> Intf #${uif.id} (Alt: ${uif.alternateSetting}, EPs: ${uif.endpointCount})")

                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    val isInput = ep.direction == UsbConstants.USB_DIR_IN
                    val isVideoType = ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK ||
                                      ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC

                    if (isInput && isVideoType) {
                        targetEndpoint = ep
                        targetInterface = uif
                        onLog("Найден рабочий эндпоинт: Addr=0x${ep.address.toString(16)}, Alt=${uif.alternateSetting}")
                        break
                    }
                }
                if (targetEndpoint != null) break
            }
            if (targetEndpoint != null) break
        }

        // Если через UsbConfiguration не найден, проверяем базовый опрос
        if (targetInterface == null || targetEndpoint == null) {
            for (i in 0 until device.interfaceCount) {
                val uif = device.getInterface(i)
                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    if (ep.direction == UsbConstants.USB_DIR_IN) {
                        targetEndpoint = ep
                        targetInterface = uif
                        break
                    }
                }
                if (targetEndpoint != null) break
            }
        }

        if (targetInterface == null || targetEndpoint == null) {
            onLog("КРИТИЧЕСКАЯ ОШИБКА: Видеоэндпоинт отсутствует в дескрипторах!")
            connection.close()
            return
        }

        // 1. Захватываем интерфейс
        if (!connection.claimInterface(targetInterface, true)) {
            onLog("ОШИБКА: Не удалось захватить интерфейс #${targetInterface.id}")
            connection.close()
            return
        }

        // 2. Активируем Alternate Setting (критично для UVC, вывод из спящего режима 0-bandwidth)
        try {
            val altSet = connection.setInterface(targetInterface)
            onLog("Переключение в AltSetting ${targetInterface.alternateSetting}: $altSet")
        } catch (e: Exception) {
            onLog("Предупреждение: setInterface выбросил: ${e.message}")
        }

        // 3. Выполняем согласование UVC (GET_CUR -> SET_CUR)
        initUvcStream(connection, targetInterface.id)

        val packet = ByteArray(32768)
        val frameStream = ByteArrayOutputStream(128 * 1024)
        var totalBytesRead = 0L
        var framesCount = 0L
        var inJpegFrame = false

        onLog("Чтение видеопотока запущено...")

        while (isRunning) {
            val read = connection.bulkTransfer(targetEndpoint, packet, packet.size, 1000)

            if (read > 0) {
                totalBytesRead += read
                if (totalBytesRead == read.toLong()) {
                    onLog("Поток пошел: $read байт")
                }

                // Отсекаем UVC Header (байт 0 = длина заголовка, обычно 12 = 0x0C или 2 = 0x02)
                var offset = 0
                if (read >= 12 && packet[0] == 0x0C.toByte()) {
                    offset = 12
                } else if (read >= 2 && packet[0] == 0x02.toByte()) {
                    offset = 2
                }

                // Сборка кадров JPEG по маркерам SOI (FF D8) и EOI (FF D9)
                for (i in offset until read - 1) {
                    val b1 = packet[i].toInt() and 0xFF
                    val b2 = packet[i + 1].toInt() and 0xFF

                    // Start of Image
                    if (b1 == 0xFF && b2 == 0xD8) {
                        frameStream.reset()
                        frameStream.write(0xFF)
                        frameStream.write(0xD8)
                        inJpegFrame = true
                        continue
                    }

                    // End of Image
                    if (inJpegFrame && b1 == 0xFF && b2 == 0xD9) {
                        frameStream.write(0xFF)
                        frameStream.write(0xD9)
                        inJpegFrame = false

                        val jpegBytes = frameStream.toByteArray()
                        if (jpegBytes.size > 1024) {
                            val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                            if (bmp != null) {
                                framesCount++
                                if (framesCount % 30L == 0L) {
                                    onLog("Кадров MJPEG: $framesCount (${jpegBytes.size / 1024} KB)")
                                }
                                onFrameReady(bmp)
                            }
                        }
                        frameStream.reset()
                        continue
                    }

                    if (inJpegFrame) {
                        frameStream.write(b1)
                    }
                }
            } else if (read < 0) {
                try { Thread.sleep(5) } catch (_: Exception) {}
            }
        }

        try {
            connection.releaseInterface(targetInterface)
            connection.close()
        } catch (_: Exception) {}
        onLog("Поток закрыт.")
    }

    private fun initUvcStream(connection: UsbDeviceConnection, interfaceId: Int) {
        val probe = ByteArray(26)
        // Запрос текущих параметров видеопотока (UVC GET_CUR)
        val readCur = connection.controlTransfer(0xA1, 0x81, 0x0100, interfaceId, probe, probe.size, 1000)
        if (readCur > 0) {
            onLog("UVC GET_CUR: $readCur байт получено. Фиксация Commit...")
            connection.controlTransfer(0x21, 0x01, 0x0100, interfaceId, probe, probe.size, 1000)
            val commit = connection.controlTransfer(0x21, 0x01, 0x0200, interfaceId, probe, probe.size, 1000)
            onLog("UVC Commit статус: $commit")
        } else {
            onLog("Камера не требует UVC согласования, поток активен напрямую.")
        }
    }
}
