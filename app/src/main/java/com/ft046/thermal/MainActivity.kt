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
            if (ACTION_USB_PERMISSION == intent?.action) {
                synchronized(this) {
                    val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }

                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        device?.let { handleDeviceConnected(it) }
                    } else {
                        Toast.makeText(this@MainActivity, "В доступе к USB отказано", Toast.LENGTH_SHORT).show()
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

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)

        setupListeners()
        scanUsbDevices()
    }

    private fun setupListeners() {
        // Подключение UART
        binding.btnConnectUart.setOnClickListener {
            val connected = uartController.connect()
            val msg = if (connected) "UART подключен (115200 8N1)" else "Ошибка: UART адаптер не готов"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        // Шторка NUC (Калибровка)
        binding.btnNuc.setOnClickListener {
            if (uartController.isConnected()) {
                uartController.triggerShutter()
                Toast.makeText(this, "Команда NUC отправлена", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Сначала подключите UART!", Toast.LENGTH_SHORT).show()
            }
        }

        // Переключение зума
        binding.btnZoom.setOnClickListener {
            if (uartController.isConnected()) {
                currentZoom = (currentZoom + 1) % 4
                uartController.setZoom(currentZoom)
                binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
            }
        }

        // Переключение палитр (White Hot, Black Hot, Rainbow, Ironbow)
        binding.btnPalette.setOnClickListener {
            if (uartController.isConnected()) {
                currentPalette = (currentPalette + 1) % 6
                uartController.setPaletteMode(currentPalette)
                Toast.makeText(this, "Палитра ID: $currentPalette", Toast.LENGTH_SHORT).show()
            }
        }

        // Запись видео справа по центру
        binding.btnRecord.setOnClickListener {
            if (isRecording) stopRecording() else startRecording()
        }
    }

    private fun scanUsbDevices() {
        val deviceList = usbManager.deviceList
        if (deviceList.isEmpty()) {
            Toast.makeText(this, "USB устройства не найдены", Toast.LENGTH_LONG).show()
            return
        }

        for (device in deviceList.values) {
            if (!usbManager.hasPermission(device)) {
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
                val permissionIntent = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
                usbManager.requestPermission(device, permissionIntent)
            } else {
                handleDeviceConnected(device)
            }
        }
    }

    private fun handleDeviceConnected(device: UsbDevice) {
        // Проверяем, является ли устройство UART-мостом
        val serialDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        val isSerial = serialDrivers.any { it.device.deviceId == device.deviceId }

        if (isSerial) {
            uartController.connect(device)
            Toast.makeText(this, "UART определен и подключен", Toast.LENGTH_SHORT).show()
        } else {
            // Иначе инициализируем как видеокамеру FT046
            videoReceiver?.stop()
            videoReceiver = UsbBulkVideoReceiver(usbManager, device) { bitmap ->
                runOnUiThread {
                    binding.cameraView.setImageBitmap(bitmap)
                    if (isRecording) {
                        videoRecorder?.encodeFrame(bitmap)
                    }
                }
            }
            videoReceiver?.start()
            Toast.makeText(this, "Видеокамера запущена", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startRecording() {
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val outputDir = getExternalFilesDir(null) ?: filesDir
        val videoFile = File(outputDir, "FT046_$timeStamp.mp4")

        videoRecorder = VideoRecorder(videoFile, 640, 512).apply { start() }
        isRecording = true
        binding.btnRecord.alpha = 0.5f
        Toast.makeText(this, "Запись: ${videoFile.name}", Toast.LENGTH_SHORT).show()
    }

    private fun stopRecording() {
        videoRecorder?.stop()
        videoRecorder = null
        isRecording = false
        binding.btnRecord.alpha = 1.0f
        Toast.makeText(this, "Видео сохранено", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(usbReceiver)
        if (isRecording) stopRecording()
        videoReceiver?.stop()
        uartController.disconnect()
    }
}
