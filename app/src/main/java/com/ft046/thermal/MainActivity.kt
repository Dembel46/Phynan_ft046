package com.ft046.thermal

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.view.SurfaceHolder
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.ft046.thermal.databinding.ActivityMainBinding
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper

class MainActivity : AppCompatActivity() {

    private val REQ_CAMERA_PERMISSION = 1001

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbManager: UsbManager

    // Официальный менеджер библиотеки UVCAndroid
    private var cameraHelper: CameraHelper? = null

    // Драйвер команд FT046 и телеметрии
    private var cmdDriver: UsbBulkVideoReceiver? = null

    private var currentZoom = 0
    private var currentPalette = 0
    private var isRecording = false

    private val stateCallback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) {
            log("USB UVC найдено: ${device.deviceName} (VID:0x${Integer.toHexString(device.vendorId)})")
            if (device.vendorId == 13001 || device.productId == 8196) {
                log("Выбор устройства FT046...")
                cameraHelper?.selectDevice(device)
            }
        }

        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            log("Доступ к устройству получен. Открытие камеры...")
            cameraHelper?.openCamera()
        }

        override fun onCameraOpen(device: UsbDevice) {
            log("UVC видеоядро открыто. Запуск потока...")
            cameraHelper?.startPreview()

            val surface = binding.cameraSurfaceView.holder.surface
            if (surface != null && surface.isValid) {
                cameraHelper?.addSurface(surface, false)
            }
            log("🎉 УСПЕХ! Видеопоток FT046 запущен на экране!")

            // Запуск управления и телеметрии сенсора
            if (cmdDriver == null) {
                cmdDriver = UsbBulkVideoReceiver(usbManager, device, ::log)
                cmdDriver?.start()
            }
        }

        override fun onCameraClose(device: UsbDevice) {
            log("UVC камера закрыта.")
        }

        override fun onDeviceClose(device: UsbDevice) {
            log("Устройство закрыто.")
            cmdDriver?.stop()
            cmdDriver = null
        }

        override fun onDetach(device: UsbDevice) {
            log("USB устройство отключено.")
            cmdDriver?.stop()
            cmdDriver = null
        }

        override fun onCancel(device: UsbDevice) {
            log("Пользователь отклонил запрос прав USB.")
        }

        override fun onError(device: UsbDevice, e: CameraException) {
            log("Ошибка UVC: ${e.message}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        setupButtons()
        setupSurface()
        initCameraHelper()
        checkPermissions()
    }

    private fun log(msg: String) {
        runOnUiThread {
            binding.tvStatus.append("$msg\n")
            binding.logScrollView.post {
                binding.logScrollView.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun setupSurface() {
        binding.cameraSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                cameraHelper?.addSurface(holder.surface, false)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                cameraHelper?.removeSurface(holder.surface)
            }
        })
    }

    private fun initCameraHelper() {
        cameraHelper = CameraHelper()
        cameraHelper?.setStateCallback(stateCallback)
    }

    private fun checkPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            log("Запрос системного разрешения КАМЕРЫ...")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), REQ_CAMERA_PERMISSION)
            return
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA_PERMISSION && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            log("Разрешение камеры получено.")
        }
    }

    private fun setupButtons() {
        binding.btnNuc.setOnClickListener {
            log("-> Клик: NUC (Калибровка)")
            Toast.makeText(this, "NUC калибровка", Toast.LENGTH_SHORT).show()
            cmdDriver?.triggerShutter()
        }

        binding.btnZoom.setOnClickListener {
            currentZoom = (currentZoom + 1) % 4
            binding.btnZoom.text = "Zoom: ${1 shl currentZoom}x"
            log("-> Клик: Зум ${1 shl currentZoom}x")
            cmdDriver?.setZoom(currentZoom)
        }

        binding.btnPalette.setOnClickListener {
            currentPalette = (currentPalette + 1) % 6
            log("-> Клик: Палитра $currentPalette")
            cmdDriver?.setPalette(currentPalette)
        }

        binding.btnPing.setOnClickListener {
            log("-> Клик: Запрос версии")
            cmdDriver?.requestVersion()
        }

        binding.btnToggleLog.setOnClickListener {
            if (binding.logScrollView.visibility == View.VISIBLE) {
                binding.logScrollView.visibility = View.GONE
                binding.btnToggleLog.text = "Лог ▼"
            } else {
                binding.logScrollView.visibility = View.VISIBLE
                binding.btnToggleLog.text = "Лог ▲"
            }
        }

        binding.btnCopyLog.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("FT046 Log", binding.tvStatus.text.toString())
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "Лог скопирован!", Toast.LENGTH_SHORT).show()
        }

        binding.btnRecord.setOnClickListener {
            isRecording = !isRecording
            binding.btnRecord.alpha = if (isRecording) 0.5f else 1.0f
            Toast.makeText(this, if (isRecording) "Запись начата" else "Запись остановлена", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cmdDriver?.stop()
        cameraHelper?.release()
    }
}
