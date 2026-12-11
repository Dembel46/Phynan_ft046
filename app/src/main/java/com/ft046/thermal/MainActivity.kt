package com.ft046.thermal

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.ft046.thermal.databinding.ActivityMainBinding
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val ACTION_USB_PERMISSION = "com.ft046.thermal.USB_PERMISSION"

    private lateinit var binding: ActivityMainBinding
    private lateinit var uartController: Ft046UartController
    private lateinit var usbManager: UsbManager

    private var videoReceiver: UsbBulkVideoReceiver? = null
    private var videoRecorder: VideoRecorder? = null

    private var isRecording = false
    private var currentZoom = 0
    private var currentPalette = 0

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    log("USB подключено физически. Сканирование...")
                    scanUsbDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("USB отключено")
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    log("Разрешение получено: $granted")
                    if (granted) {
                        // Не читаем EXTRA_DEVICE во избежание бага Android 13/14,
                        // а сразу пересканируем список разрешенных устройств
                        scanUsbDevices()
                    } else {
                        log("Пользователь отклонил запрос прав USB")
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        uartController = Ft046UartController(this)

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        setupButtons()
        scanUsbDevices()
    }

    private fun log(msg: String) {
        runOnUiThread {
            val text = binding.tvStatus.text.toString()
            val lines = text.split("\n").takeLast(14).toMutableList()
            lines.add(msg)
            binding.tvStatus.text = lines.joinToString("\n")
        }
    }

    private fun setupButtons() {
        binding.btnScanUsb.setOnClickListener {
            scanUsbDevices()
        }

        binding.btnConnectUart.setOnClickListener {
            val ok = uartController.connect()
            log(if (ok) "UART подключен!" else "UART не отвечает")
        }

        binding.btnNuc.setOnClickListener {
            if (uartController.isConnected()) {
                uartController.triggerShutter()
                log("NUC калибровка отправлена")
            } else {
                Toast.makeText(this, "Подключите UART", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnZoom.setOnClickListener {
            if (uartController.isConnected()) {
                currentZoom = (currentZoom + 1) % 4
                uartController.setZoom(currentZoom)
                binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
                log("Зум: ${1 shl currentZoom}x")
            }
        }

        binding.btnPalette.setOnClickListener {
            if (uartController.isConnected()) {
                currentPalette = (currentPalette + 1) % 6
                uartController.setPaletteMode(currentPalette)
                log("Палитра: $currentPalette")
            }
        }

        binding.btnRecord.setOnClickListener {
            if (isRecording) stopRecording() else startRecording()
        }
    }

    private fun scanUsbDevices() {
        val deviceList = usbManager.deviceList
        log("Найдено USB устройств: ${deviceList.size}")

        if (deviceList.isEmpty()) {
            log("Шина пуста. Проверьте OTG/кабель.")
            return
        }

        for (device in deviceList.values) {
            val isSerial = isSerialDevice(device)
            val name = if (isSerial) "[UART]" else "[Камера]"
            log("$name VID:${device.vendorId} PID:${device.productId}")

            if (!usbManager.hasPermission(device)) {
                log("Запрос разрешения для VID:${device.vendorId}...")
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_MUTABLE else 0
                val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
                val pi = PendingIntent.getBroadcast(this, device.deviceId, intent, flags)
                usbManager.requestPermission(device, pi)
            } else {
                handleDevice(device)
            }
        }
    }

    private fun isSerialDevice(device: UsbDevice): Boolean {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        return drivers.any { it.device.deviceId == device.deviceId }
    }

    private fun handleDevice(device: UsbDevice) {
        if (isSerialDevice(device)) {
            val ok = uartController.connect(device)
            log("UART: " + if (ok) "Подключен" else "Ошибка")
        } else {
            log("Запуск видеопотока VID:${device.vendorId}...")
            videoReceiver?.stop()
            videoReceiver = UsbBulkVideoReceiver(usbManager, device, ::log) { bitmap ->
                runOnUiThread {
                    binding.cameraView.setImageBitmap(bitmap)
                    if (isRecording) {
                        videoRecorder?.encodeFrame(bitmap)
                    }
                }
            }
            videoReceiver?.start()
        }
    }

    private fun startRecording() {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val outputDir = getExternalFilesDir(null) ?: filesDir
        val videoFile = File(outputDir, "FT046_$timeStamp.mp4")

        videoRecorder = VideoRecorder(videoFile, 640, 512).apply { start() }
        isRecording = true
        binding.btnRecord.alpha = 0.5f
        log("Запись начата")
    }

    private fun stopRecording() {
        videoRecorder?.stop()
        videoRecorder = null
        isRecording = false
        binding.btnRecord.alpha = 1.0f
        log("Запись остановлена")
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(usbReceiver)
        if (isRecording) stopRecording()
        videoReceiver?.stop()
        uartController.disconnect()
    }
}
