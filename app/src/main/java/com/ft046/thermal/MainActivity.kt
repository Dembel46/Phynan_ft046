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
                    log("USB подключено. Нажмите 'Подключить камеру' если окно не появилось.")
                    findTargetDevice()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("USB устройство отключено.")
                    videoReceiver?.stop()
                    videoReceiver = null
                }
                ACTION_USB_PERMISSION -> {
                    synchronized(this) {
                        val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                        log("Ответ системы на запрос прав: granted=$granted")
                        if (granted) {
                            val dev = targetDevice ?: findTargetDevice()
                            dev?.let { startCamera(it) }
                        } else {
                            log("ВНИМАНИЕ: Нажмите кнопку 'ПОДКЛЮЧИТЬ КАМЕРУ' и выберите 'Разрешить'!")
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
        findTargetDevice()

        // Запрашиваем права с задержкой 1 сек после полной отрисовки экрана,
        // чтобы Android не сбросил диалог из-за отсутствия фокуса
        Handler(Looper.getMainLooper()).postDelayed({
            requestUsbPermissionExplicitly()
        }, 1000)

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

    private fun findTargetDevice(): UsbDevice? {
        val list = usbManager.deviceList
        for (dev in list.values) {
            if (dev.vendorId == 0x32c9 || dev.productId == 0x2004) {
                targetDevice = dev
                return dev
            }
        }
        if (list.isNotEmpty()) {
            targetDevice = list.values.first()
            return targetDevice
        }
        return null
    }

    private fun requestUsbPermissionExplicitly() {
        val dev = targetDevice ?: findTargetDevice()
        if (dev == null) {
            log("Камера FT046 не найдена на шине. Проверьте провод.")
            return
        }

        if (usbManager.hasPermission(dev)) {
            log("Права доступа уже есть! Запуск...")
            startCamera(dev)
        } else {
            log("Отправка запроса прав для ircam (VID:0x32c9)...")
            val intent = Intent(ACTION_USB_PERMISSION).apply {
                setPackage(packageName)
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(this, 0, intent, flags)
            usbManager.requestPermission(dev, pi)
        }
    }

    private fun startCamera(device: UsbDevice) {
        log("Запуск прямого UVC Bulk-потока...")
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
        hideHandler.postDelayed(hideControlsRunnable, 5000)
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

        // Кнопка принудительного запроса прав по прямому клику
        binding.btnScanUsb.text = "Подключить камеру"
        binding.btnScanUsb.setOnClickListener {
            scheduleHideControls()
            log("Ручной запрос прав пользователем...")
            requestUsbPermissionExplicitly()
        }

        binding.btnConnectUart.setOnClickListener {
            scheduleHideControls()
            targetDevice?.let { dev ->
                val ok = uartController.connect(dev)
                log(if (ok) "Встроенный CDC-ACM UART подключен!" else "UART не ответил")
            } ?: log("Камера не найдена")
        }

        binding.btnNuc.setOnClickListener {
            scheduleHideControls()
            if (uartController.isConnected()) {
                uartController.triggerShutter()
                log("NUC затвор отправлен")
            } else {
                Toast.makeText(this, "Сначала нажмите UART Connect", Toast.LENGTH_SHORT).show()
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
        log("Запись начата: ${videoFile.name}")
    }

    private fun stopRecording() {
        videoRecorder?.stop()
        videoRecorder = null
        isRecording = false
        binding.btnRecord.alpha = 1.0f
        log("Запись сохранена")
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
