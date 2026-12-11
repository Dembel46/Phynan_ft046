package com.ft046.thermal

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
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
    private var isRequesting = false

    private val hideHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable { hideControls() }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    log("Событие: USB подключено. Опрос шины...")
                    scanUsbDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("Событие: USB отключено")
                }
                ACTION_USB_PERMISSION -> {
                    isRequesting = false
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    log("Ответ на запрос прав: granted=$granted")
                    // Вне зависимости от ответа пересканируем, пробуя прямой openDevice
                    scanUsbDevices()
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

        // Проверяем, не было ли передано устройство прямо в Intent запуска
        val deviceFromIntent: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

        if (deviceFromIntent != null) {
            log("Камера получена из системного Intent запуска: VID:0x${deviceFromIntent.vendorId.toString(16)}")
            handleDevice(deviceFromIntent)
        } else {
            scanUsbDevices()
        }

        scheduleHideControls()
    }

    private fun log(msg: String) {
        runOnUiThread {
            binding.tvStatus.append("$msg\n")
            binding.logScrollView.post {
                binding.logScrollView.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun scheduleHideControls() {
        hideHandler.removeCallbacks(hideControlsRunnable)
        hideHandler.postDelayed(hideControlsRunnable, 4000)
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
        binding.btnToggleControls.setOnClickListener {
            if (binding.controlsContainer.visibility == View.VISIBLE) {
                hideHandler.removeCallbacks(hideControlsRunnable)
                hideControls()
            } else {
                showControls()
            }
        }

        binding.btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("FT046 Log", binding.tvStatus.text.toString())
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Лог скопирован!", Toast.LENGTH_SHORT).show()
        }

        binding.btnScanUsb.setOnClickListener {
            scheduleHideControls()
            isRequesting = false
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
                log("NUC калибровка отправлена")
            } else {
                Toast.makeText(this, "UART не активен", Toast.LENGTH_SHORT).show()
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
        log("Устройств в системе: ${deviceList.size}")

        if (deviceList.isEmpty()) {
            log("Шина USB пуста.")
            return
        }

        for (device in deviceList.values) {
            val hexVid = Integer.toHexString(device.vendorId)
            val hexPid = Integer.toHexString(device.productId)
            log("Найдено: VID:0x$hexVid PID:0x$hexPid (${device.deviceName})")

            // Пробуем прямой тест открытия (если система уже дала права в первом окне)
            val testConn = try { usbManager.openDevice(device) } catch (_: Exception) { null }
            if (testConn != null) {
                testConn.close()
                log("Доступ к устройству уже подтвержден системой!")
                handleDevice(device)
                continue
            }

            // Если прямого доступа нет, проверяем через hasPermission
            if (usbManager.hasPermission(device)) {
                handleDevice(device)
            } else {
                if (!isRequesting) {
                    isRequesting = true
                    log("Запрос разрешения у пользователя для VID:0x$hexVid...")
                    val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_MUTABLE else 0
                    val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
                    val pi = PendingIntent.getBroadcast(this, device.deviceId, intent, flags)
                    usbManager.requestPermission(device, pi)
                }
            }
        }
    }

    private fun hasVideoCapabilities(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            val uif = device.getInterface(i)
            // UVC Video Class = 14
            if (uif.interfaceClass == 14) return true
            for (e in 0 until uif.endpointCount) {
                val ep = uif.getEndpoint(e)
                if (ep.direction == UsbConstants.USB_DIR_IN &&
                    (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK || ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC)
                ) {
                    // Если это не интерфейс CDC-модема (класс 2 или 10)
                    if (uif.interfaceClass != 2 && uif.interfaceClass != 10) return true
                }
            }
        }
        return false
    }

    private fun isSerialCapable(device: UsbDevice): Boolean {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        return drivers.any { it.device.deviceId == device.deviceId }
    }

    private fun handleDevice(device: UsbDevice) {
        val isVideo = hasVideoCapabilities(device)
        val isSerial = isSerialCapable(device)
        log("Конфигурация устройства: Видео=$isVideo, UART=$isSerial")

        // 1. Запуск видео (если есть видео-интерфейс или эндпоинт)
        if (isVideo) {
            log("Запуск видеопотока FT046...")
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

        // 2. Параллельный запуск UART (если есть порт команд на том же или отдельном чипе)
        if (isSerial) {
            val ok = uartController.connect(device)
            log("UART интерфейс: " + if (ok) "Активирован (115200)" else "Не ответил")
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
