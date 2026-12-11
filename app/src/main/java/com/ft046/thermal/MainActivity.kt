package com.ft046.thermal

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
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

    // Автоматическое скрытие панели кнопок
    private val hideHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable {
        hideControls()
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    log("USB подключено. Запуск сканирования...")
                    scanUsbDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("USB устройство отключено")
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    log("Разрешение получено: $granted")
                    if (granted) {
                        scanUsbDevices()
                    } else {
                        log("Пользователь отклонил запрос USB")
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

        // Запуск таймера автоскрытия кнопок через 5 секунд после старта
        scheduleHideControls()
    }

    private fun log(msg: String) {
        runOnUiThread {
            binding.tvStatus.append("$msg\n")
            // Автопрокрутка вниз при поступлении новых сообщений
            binding.logScrollView.post {
                binding.logScrollView.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun scheduleHideControls() {
        hideHandler.removeCallbacks(hideControlsRunnable)
        hideHandler.postDelayed(hideControlsRunnable, 4000) // скрыть через 4 секунды
    }

    private fun hideControls() {
        binding.controlsContainer.visibility = View.GONE
        binding.btnToggleControls.text = "Управление ▼"
    }

    private fun showControls() {
        binding.controlsContainer.visibility = View.VISIBLE
        binding.btnToggleControls.text = "Управление ▲"
        scheduleHideControls()
    }

    private fun setupButtons() {
        // Кнопка ручного открытия/закрытия панели кнопок
        binding.btnToggleControls.setOnClickListener {
            if (binding.controlsContainer.visibility == View.VISIBLE) {
                hideHandler.removeCallbacks(hideControlsRunnable)
                hideControls()
            } else {
                showControls()
            }
        }

        // Копирование всего лога в буфер обмена
        binding.btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("FT046 Log", binding.tvStatus.text.toString())
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Лог скопирован в буфер обмена!", Toast.LENGTH_SHORT).show()
        }

        // Любое нажатие на кнопки управления сбрасывает таймер их скрытия
        binding.btnScanUsb.setOnClickListener {
            scheduleHideControls()
            scanUsbDevices()
        }

        binding.btnConnectUart.setOnClickListener {
            scheduleHideControls()
            val ok = uartController.connect()
            log(if (ok) "UART подключен!" else "UART не отвечает")
        }

        binding.btnNuc.setOnClickListener {
            scheduleHideControls()
            if (uartController.isConnected()) {
                uartController.triggerShutter()
                log("NUC затвор отправлен")
            } else {
                Toast.makeText(this, "Подключите UART", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnZoom.setOnClickListener {
            scheduleHideControls()
            if (uartController.isConnected()) {
                currentZoom = (currentZoom + 1) % 4
                uartController.setZoom(currentZoom)
                binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
                log("Zoom: ${1 shl currentZoom}x")
            }
        }

        binding.btnPalette.setOnClickListener {
            scheduleHideControls()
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
        log("--- СКАНИРОВАНИЕ USB ---")
        log("Всего устройств на шине: ${deviceList.size}")

        if (deviceList.isEmpty()) {
            log("Шина USB пуста. Проверьте OTG/кабель.")
            return
        }

        for (device in deviceList.values) {
            val isSerial = isSerialDevice(device)
            val name = if (isSerial) "[UART]" else "[Камера]"
            log("$name VID:${device.vendorId} (0x${device.vendorId.toString(16)}) PID:${device.productId} (0x${device.productId.toString(16)})")

            if (!usbManager.hasPermission(device)) {
                log("Запрос прав для VID:${device.vendorId}...")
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
            log("UART статус: " + if (ok) "Подключен" else "Ошибка")
        } else {
            log("Инициализация камеры VID:${device.vendorId}...")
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
        log("Запись видео начата")
    }

    private fun stopRecording() {
        videoRecorder?.stop()
        videoRecorder = null
        isRecording = false
        binding.btnRecord.alpha = 1.0f
        log("Запись видео сохранена")
    }

    override fun onDestroy() {
        super.onDestroy()
        hideHandler.removeCallbacks(hideControlsRunnable)
        unregisterReceiver(usbReceiver)
        if (isRecording) stopRecording()
        videoReceiver?.stop()
        uartController.disconnect()
    }
}
