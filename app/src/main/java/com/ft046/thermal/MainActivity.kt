package com.ft046.thermal

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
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
    private var targetDevice: UsbDevice? = null

    private val hideHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable { hideControls() }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    log("USB подключено. Запуск диагностики...")
                    checkUsbAndRequest()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("USB устройство отключено.")
                    videoReceiver?.stop()
                    videoReceiver = null
                }
                ACTION_USB_PERMISSION -> {
                    synchronized(this) {
                        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        log("Результат запроса прав: granted=$granted")
                        if (granted) {
                            targetDevice?.let { startCamera(it) }
                        } else {
                            log("ОШИБКА: Доступ к USB не был предоставлен пользователем.")
                        }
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
        checkAndroidCameraSubsystem()
        checkUsbAndRequest()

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

    // Проверка, видит ли Android камеру через стандартный сервис Camera2
    private fun checkAndroidCameraSubsystem() {
        try {
            val camManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraIds = camManager.cameraIdList
            log("--- ПРОВЕРКА CAMERA2 API ---")
            log("Камер в ОС: ${cameraIds.size}")
            var externalFound = false
            for (id in cameraIds) {
                val chars = camManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_EXTERNAL) {
                    log("-> Обнаружена внешняя USB-камера в Camera2 (ID=$id)")
                    externalFound = true
                }
            }
            if (!externalFound) {
                log("-> Внешняя UVC камера не захвачена системой (свободна для Host API).")
            }
        } catch (e: Exception) {
            log("Camera2 ошибка: ${e.message}")
        }
    }

    // Полный опрос дескрипторов протокола камеры
    private fun dumpDeviceProtocol(device: UsbDevice) {
        log("=== ДИАГНОСТИКА ПРОТОКОЛА УСТРОЙСТВА ===")
        log("Имя: ${device.deviceName}")
        log("VID: 0x${Integer.toHexString(device.vendorId)} (${device.vendorId})")
        log("PID: 0x${Integer.toHexString(device.productId)} (${device.productId})")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            log("Производитель: ${device.manufacturerName ?: "н/д"}")
            log("Продукт: ${device.productName ?: "н/д"}")
        }
        log("Конфигураций: ${device.configurationCount}")

        for (c in 0 until device.configurationCount) {
            val config = device.getConfiguration(c)
            log("Config #$c (MaxPower: ${config.maxPower * 2} mA, Интерфейсов: ${config.interfaceCount}):")

            for (i in 0 until config.interfaceCount) {
                val uif = config.getInterface(i)
                val classDesc = when (uif.interfaceClass) {
                    14 -> "UVC Video (Класс 14)"
                    2 -> "CDC-ACM Control (Класс 2)"
                    10 -> "CDC Data (Класс 10)"
                    255 -> "Vendor-Specific (Класс 255)"
                    else -> "Класс ${uif.interfaceClass}"
                }
                val subDesc = when (uif.interfaceSubclass) {
                    1 -> "Video Control"
                    2 -> "Video Streaming"
                    else -> "Subclass ${uif.interfaceSubclass}"
                }

                log("  Intf #${uif.id} [Alt:${uif.alternateSetting}]: $classDesc / $subDesc (EPs: ${uif.endpointCount})")

                for (e in 0 until uif.endpointCount) {
                    val ep = uif.getEndpoint(e)
                    val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "IN (чтение)" else "OUT (запись)"
                    val type = when (ep.type) {
                        UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                        UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
                        UsbConstants.USB_ENDPOINT_XFER_INT -> "INT"
                        else -> "CTRL"
                    }
                    log("    EP #${ep.endpointNumber} (0x${Integer.toHexString(ep.address)}): $type $dir, пакет: ${ep.maxPacketSize} B")
                }
            }
        }
        log("=========================================")
    }

    private fun checkUsbAndRequest() {
        val deviceList = usbManager.deviceList
        log("Сканирование шины: найдено ${deviceList.size} устройств.")

        if (deviceList.isEmpty()) {
            log("Внимание: На шине нет устройств. Проверьте кабель/питание.")
            return
        }

        // Берем первое найденное USB-устройство
        val device = deviceList.values.first()
        targetDevice = device

        // Выводим дескрипторы протокола в лог
        dumpDeviceProtocol(device)

        if (usbManager.hasPermission(device)) {
            log("Разрешение уже предоставлено! Запуск...")
            startCamera(device)
        } else {
            log("Запрос системного разрешения у пользователя...")
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_MUTABLE else 0
            val intent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
            val pi = PendingIntent.getBroadcast(this, device.deviceId, intent, flags)
            usbManager.requestPermission(device, pi)
        }
    }

    private fun startCamera(device: UsbDevice) {
        log("Открытие видеопотока FT046...")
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
            checkUsbAndRequest()
        }

        binding.btnConnectUart.setOnClickListener {
            scheduleHideControls()
            targetDevice?.let { dev ->
                val ok = uartController.connect(dev)
                log(if (ok) "UART подключен!" else "UART не ответил")
            } ?: log("Камера не определена")
        }

        binding.btnNuc.setOnClickListener {
            scheduleHideControls()
            if (uartController.isConnected()) {
                uartController.triggerShutter()
                log("NUC калибровка отправлена")
            } else {
                Toast.makeText(this, "Подключите UART кнопкой", Toast.LENGTH_SHORT).show()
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
