package com.proia.deliveryprint

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.proia.deliveryprint.config.ConfigStore
import com.proia.deliveryprint.config.PrinterConfig
import com.proia.deliveryprint.printer.ThermalPrinterTransport
import com.proia.deliveryprint.service.PrinterForegroundService
import com.proia.deliveryprint.service.PrinterRuntimeState
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var configStore: ConfigStore
    private lateinit var transport: ThermalPrinterTransport

    // Views globais
    private lateinit var statusDot: View
    private lateinit var tvStatusBar: TextView
    private lateinit var layoutSetup: LinearLayout
    private lateinit var layoutDashboard: LinearLayout

    // Views Setup
    private lateinit var etNomeLoja: EditText
    private lateinit var etEmpresaId: EditText
    private lateinit var rgConnectionType: RadioGroup
    private lateinit var rbConnUsb: RadioButton
    private lateinit var rbConnWifi: RadioButton
    private lateinit var rbConnBluetooth: RadioButton
    private lateinit var panelUsb: LinearLayout
    private lateinit var panelWifi: LinearLayout
    private lateinit var panelBluetooth: LinearLayout
    private lateinit var tvUsbSelected: TextView
    private lateinit var btnScanUsb: MaterialButton
    private lateinit var etWifiHost: EditText
    private lateinit var etWifiPort: EditText
    private lateinit var tvBtSelected: TextView
    private lateinit var btnSelectBt: MaterialButton

    private lateinit var rgFontSize: RadioGroup
    private lateinit var rbFontSmall: RadioButton
    private lateinit var rbFontMedium: RadioButton
    private lateinit var rbFontLarge: RadioButton
    private lateinit var rgPaperWidth: RadioGroup
    private lateinit var rbPaper58: RadioButton
    private lateinit var rbPaper80: RadioButton
    private lateinit var sbExtraLines: SeekBar
    private lateinit var tvExtraLinesValue: TextView
    private lateinit var sbCopies: SeekBar
    private lateinit var tvCopiesValue: TextView
    private lateinit var swAutoStart: SwitchMaterial
    private lateinit var btnBatteryOpt: MaterialButton
    private lateinit var btnSetupTest: MaterialButton
    private lateinit var btnSaveStart: MaterialButton

    // Views Dashboard
    private lateinit var tvDashPrintCount: TextView
    private lateinit var tvDashCopies: TextView
    private lateinit var tvDashEmpresa: TextView
    private lateinit var btnDashTest: MaterialButton
    private lateinit var btnDashSettings: MaterialButton
    private lateinit var etReprintPedidoId: EditText
    private lateinit var btnReprint: MaterialButton
    private lateinit var tvPrintLog: TextView
    private lateinit var btnStopService: MaterialButton

    // Seleções temporárias
    private var selectedUsbVendorId: Int = -1
    private var selectedUsbProductId: Int = -1
    private var selectedUsbLabel: String = ""
    private var selectedBtAddress: String = ""
    private var selectedBtName: String = ""

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ThermalPrinterTransport.ACTION_USB_PERMISSION) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                }
                if (granted && device != null) {
                    Toast.makeText(context, "✅ Impressora USB autorizada!", Toast.LENGTH_SHORT).show()
                    selectedUsbVendorId = device.vendorId
                    selectedUsbProductId = device.productId
                    val label = "${device.productName ?: "Impressora USB"} (VID:${device.vendorId} PID:${device.productId})"
                    selectedUsbLabel = label
                    tvUsbSelected.text = "✅ $label"
                } else {
                    Toast.makeText(context, "⚠️ Permissão USB negada pelo usuário.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        configStore = ConfigStore(this)
        transport = ThermalPrinterTransport(this)

        bindViews()
        setupListeners()
        requestRuntimePermissions()

        val filter = IntentFilter(ThermalPrinterTransport.ACTION_USB_PERMISSION)
        ContextCompat.registerReceiver(
            this,
            usbPermissionReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        val saved = configStore.load()
        populateSetupFromConfig(saved)
        updateDashboardHeader(saved)

        if (saved.configured && saved.empresaId.isNotBlank()) {
            showDashboard()
            PrinterForegroundService.startService(this, PrinterForegroundService.ACTION_START)
        } else {
            showSetup()
            autoDetectFirstUsbIfEmpty()
        }

        observeRuntimeState()
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbPermissionReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun bindViews() {
        statusDot = findViewById(R.id.statusDot)
        tvStatusBar = findViewById(R.id.tvStatusBar)
        layoutSetup = findViewById(R.id.layoutSetup)
        layoutDashboard = findViewById(R.id.layoutDashboard)

        etNomeLoja = findViewById(R.id.etNomeLoja)
        etEmpresaId = findViewById(R.id.etEmpresaId)
        rgConnectionType = findViewById(R.id.rgConnectionType)
        rbConnUsb = findViewById(R.id.rbConnUsb)
        rbConnWifi = findViewById(R.id.rbConnWifi)
        rbConnBluetooth = findViewById(R.id.rbConnBluetooth)
        panelUsb = findViewById(R.id.panelUsb)
        panelWifi = findViewById(R.id.panelWifi)
        panelBluetooth = findViewById(R.id.panelBluetooth)
        tvUsbSelected = findViewById(R.id.tvUsbSelected)
        btnScanUsb = findViewById(R.id.btnScanUsb)
        etWifiHost = findViewById(R.id.etWifiHost)
        etWifiPort = findViewById(R.id.etWifiPort)
        tvBtSelected = findViewById(R.id.tvBtSelected)
        btnSelectBt = findViewById(R.id.btnSelectBt)

        rgFontSize = findViewById(R.id.rgFontSize)
        rbFontSmall = findViewById(R.id.rbFontSmall)
        rbFontMedium = findViewById(R.id.rbFontMedium)
        rbFontLarge = findViewById(R.id.rbFontLarge)
        rgPaperWidth = findViewById(R.id.rgPaperWidth)
        rbPaper58 = findViewById(R.id.rbPaper58)
        rbPaper80 = findViewById(R.id.rbPaper80)
        sbExtraLines = findViewById(R.id.sbExtraLines)
        tvExtraLinesValue = findViewById(R.id.tvExtraLinesValue)
        sbCopies = findViewById(R.id.sbCopies)
        tvCopiesValue = findViewById(R.id.tvCopiesValue)
        swAutoStart = findViewById(R.id.swAutoStart)
        btnBatteryOpt = findViewById(R.id.btnBatteryOpt)
        btnSetupTest = findViewById(R.id.btnSetupTest)
        btnSaveStart = findViewById(R.id.btnSaveStart)

        tvDashPrintCount = findViewById(R.id.tvDashPrintCount)
        tvDashCopies = findViewById(R.id.tvDashCopies)
        tvDashEmpresa = findViewById(R.id.tvDashEmpresa)
        btnDashTest = findViewById(R.id.btnDashTest)
        btnDashSettings = findViewById(R.id.btnDashSettings)
        etReprintPedidoId = findViewById(R.id.etReprintPedidoId)
        btnReprint = findViewById(R.id.btnReprint)
        tvPrintLog = findViewById(R.id.tvPrintLog)
        btnStopService = findViewById(R.id.btnStopService)
    }

    private fun setupListeners() {
        rgConnectionType.setOnCheckedChangeListener { _, checkedId ->
            panelUsb.visibility = if (checkedId == R.id.rbConnUsb) View.VISIBLE else View.GONE
            panelWifi.visibility = if (checkedId == R.id.rbConnWifi) View.VISIBLE else View.GONE
            panelBluetooth.visibility = if (checkedId == R.id.rbConnBluetooth) View.VISIBLE else View.GONE
        }

        sbExtraLines.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvExtraLinesValue.text = progress.toString()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        sbCopies.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvCopiesValue.text = (progress + 1).toString()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnScanUsb.setOnClickListener { openUsbDevicePicker() }
        btnSelectBt.setOnClickListener { openBluetoothPicker() }
        btnBatteryOpt.setOnClickListener { requestIgnoreBatteryOptimizations() }

        btnSetupTest.setOnClickListener {
            val cfg = readConfigFromForm(configured = configStore.load().configured)
            configStore.save(cfg)
            PrinterForegroundService.startService(this, PrinterForegroundService.ACTION_PRINT_TEST)
            Toast.makeText(this, "🖨️ Enviando cupom de teste...", Toast.LENGTH_SHORT).show()
        }

        btnSaveStart.setOnClickListener {
            val empId = etEmpresaId.text.toString().trim()
            if (empId.isEmpty() || empId.toLongOrNull() == null) {
                Toast.makeText(this, "Informe um ID da Empresa válido.", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val cfg = readConfigFromForm(configured = true)
            configStore.save(cfg)
            updateDashboardHeader(cfg)
            showDashboard()
            PrinterForegroundService.startService(this, PrinterForegroundService.ACTION_RELOAD_CONFIG)
            Toast.makeText(this, "✅ Configurações salvas! Serviço iniciado.", Toast.LENGTH_SHORT).show()
        }

        btnDashTest.setOnClickListener {
            PrinterForegroundService.startService(this, PrinterForegroundService.ACTION_PRINT_TEST)
            Toast.makeText(this, "🖨️ Enviando cupom de teste...", Toast.LENGTH_SHORT).show()
        }

        btnDashSettings.setOnClickListener {
            populateSetupFromConfig(configStore.load())
            showSetup()
        }

        btnReprint.setOnClickListener {
            val pedidoId = etReprintPedidoId.text.toString().trim().toLongOrNull()
            if (pedidoId == null || pedidoId <= 0L) {
                Toast.makeText(this, "Digite o número do pedido.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            PrinterForegroundService.startService(this, PrinterForegroundService.ACTION_REPRINT_ORDER, pedidoId)
            etReprintPedidoId.text.clear()
            Toast.makeText(this, "🔄 Reimprimindo 2ª via do Pedido #$pedidoId...", Toast.LENGTH_SHORT).show()
        }

        btnStopService.setOnClickListener {
            PrinterForegroundService.startService(this, PrinterForegroundService.ACTION_STOP)
            Toast.makeText(this, "⏹ Serviço pausado.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun observeRuntimeState() {
        lifecycleScope.launch {
            PrinterRuntimeState.state.collectLatest { ui ->
                tvDashPrintCount.text = ui.printCount.toString()

                val (colorRes, label) = when (ui.status) {
                    "conectado" -> R.color.status_green to "Conectado — Aguardando pedidos em tempo real"
                    "reconectando" -> R.color.status_yellow to "Reconectando ao servidor ProIA..."
                    "erro" -> R.color.status_red to "Erro na conexão"
                    else -> R.color.status_red to if (configStore.load().configured) "Serviço pausado / desconectado" else "Aguardando configuração..."
                }
                tvStatusBar.text = label
                val dotDrawable = statusDot.background as? GradientDrawable
                dotDrawable?.setColor(ContextCompat.getColor(this@MainActivity, colorRes))

                if (ui.logs.isEmpty()) {
                    tvPrintLog.text = "Aguardando pedidos..."
                } else {
                    tvPrintLog.text = ui.logs.joinToString("\n") { entry ->
                        val icon = if (entry.isError) "❌" else "✅"
                        "[${entry.time}] $icon ${entry.message}"
                    }
                }
            }
        }
    }

    private fun populateSetupFromConfig(cfg: PrinterConfig) {
        etNomeLoja.setText(cfg.nomeLoja)
        etEmpresaId.setText(cfg.empresaId)

        when (cfg.connectionType) {
            "wifi" -> rbConnWifi.isChecked = true
            "bluetooth" -> rbConnBluetooth.isChecked = true
            else -> rbConnUsb.isChecked = true
        }
        panelUsb.visibility = if (cfg.connectionType == "usb") View.VISIBLE else View.GONE
        panelWifi.visibility = if (cfg.connectionType == "wifi") View.VISIBLE else View.GONE
        panelBluetooth.visibility = if (cfg.connectionType == "bluetooth") View.VISIBLE else View.GONE

        selectedUsbVendorId = cfg.usbVendorId
        selectedUsbProductId = cfg.usbProductId
        selectedUsbLabel = cfg.usbDeviceLabel
        tvUsbSelected.text = if (selectedUsbLabel.isNotBlank()) "✅ $selectedUsbLabel" else "Nenhuma impressora USB selecionada (usará a 1ª conectada)"

        etWifiHost.setText(cfg.wifiHost)
        etWifiPort.setText(cfg.wifiPort.toString())

        selectedBtAddress = cfg.bluetoothAddress
        selectedBtName = cfg.bluetoothName
        tvBtSelected.text = if (selectedBtAddress.isNotBlank()) "✅ $selectedBtName ($selectedBtAddress)" else "Nenhuma impressora Bluetooth selecionada"

        when (cfg.fontSize) {
            "pequena" -> rbFontSmall.isChecked = true
            "grande" -> rbFontLarge.isChecked = true
            else -> rbFontMedium.isChecked = true
        }

        if (cfg.paperWidth == "58") rbPaper58.isChecked = true else rbPaper80.isChecked = true

        sbExtraLines.progress = cfg.extraLines.coerceIn(0, 10)
        tvExtraLinesValue.text = cfg.extraLines.coerceIn(0, 10).toString()

        val copiesClamped = cfg.copies.coerceIn(1, 5)
        sbCopies.progress = copiesClamped - 1
        tvCopiesValue.text = copiesClamped.toString()

        swAutoStart.isChecked = cfg.autoStart
    }

    private fun readConfigFromForm(configured: Boolean): PrinterConfig {
        val connType = when {
            rbConnWifi.isChecked -> "wifi"
            rbConnBluetooth.isChecked -> "bluetooth"
            else -> "usb"
        }
        val fontSize = when {
            rbFontSmall.isChecked -> "pequena"
            rbFontLarge.isChecked -> "grande"
            else -> "media"
        }
        val paperWidth = if (rbPaper58.isChecked) "58" else "80"

        return PrinterConfig(
            empresaId = etEmpresaId.text.toString().trim(),
            nomeLoja = etNomeLoja.text.toString().trim(),
            fontSize = fontSize,
            paperWidth = paperWidth,
            extraLines = sbExtraLines.progress,
            copies = sbCopies.progress + 1,
            autoStart = swAutoStart.isChecked,
            configured = configured,
            connectionType = connType,
            usbVendorId = selectedUsbVendorId,
            usbProductId = selectedUsbProductId,
            usbDeviceLabel = selectedUsbLabel,
            wifiHost = etWifiHost.text.toString().trim(),
            wifiPort = etWifiPort.text.toString().trim().toIntOrNull() ?: 9100,
            bluetoothAddress = selectedBtAddress,
            bluetoothName = selectedBtName
        )
    }

    private fun updateDashboardHeader(cfg: PrinterConfig) {
        tvDashCopies.text = cfg.copies.coerceIn(1, 5).toString()
        tvDashEmpresa.text = if (cfg.empresaId.isNotBlank()) "#${cfg.empresaId}" else "#--"
    }

    private fun showSetup() {
        layoutSetup.visibility = View.VISIBLE
        layoutDashboard.visibility = View.GONE
    }

    private fun showDashboard() {
        layoutSetup.visibility = View.GONE
        layoutDashboard.visibility = View.VISIBLE
    }

    private fun autoDetectFirstUsbIfEmpty() {
        if (selectedUsbVendorId > 0) return
        val devices = transport.listUsbDevices()
        if (devices.isNotEmpty()) {
            val first = devices.first()
            selectedUsbVendorId = first.vendorId
            selectedUsbProductId = first.productId
            selectedUsbLabel = first.label
            val prefix = if (first.hasPermission) "✅" else "⚠️ (toque em Detectar para autorizar)"
            tvUsbSelected.text = "$prefix ${first.label}"
        }
    }

    private fun openUsbDevicePicker() {
        val devices = transport.listUsbDevices()
        if (devices.isEmpty()) {
            Toast.makeText(
                this,
                "Nenhuma impressora USB encontrada. Verifique se está ligada na tomada e conectada no adaptador.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (devices.size == 1) {
            val d = devices.first()
            selectedUsbVendorId = d.vendorId
            selectedUsbProductId = d.productId
            selectedUsbLabel = d.label
            if (d.hasPermission) {
                tvUsbSelected.text = "✅ ${d.label}"
                Toast.makeText(this, "✅ Impressora USB pronta!", Toast.LENGTH_SHORT).show()
            } else {
                tvUsbSelected.text = "⏳ Aguardando permissão: ${d.label}"
                transport.requestUsbPermission(d.device)
            }
            return
        }

        val labels = devices.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Selecione a Impressora USB")
            .setItems(labels) { _, which ->
                val d = devices[which]
                selectedUsbVendorId = d.vendorId
                selectedUsbProductId = d.productId
                selectedUsbLabel = d.label
                if (d.hasPermission) {
                    tvUsbSelected.text = "✅ ${d.label}"
                } else {
                    tvUsbSelected.text = "⏳ Aguardando permissão: ${d.label}"
                    transport.requestUsbPermission(d.device)
                }
            }
            .show()
    }

    private fun openBluetoothPicker() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 202)
            return
        }

        val devices = transport.listPairedBluetoothDevices()
        if (devices.isEmpty()) {
            Toast.makeText(
                this,
                "Nenhum dispositivo Bluetooth pareado. Pareie a impressora nas Configurações do Android primeiro.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val labels = devices.map { "${it.name}\n${it.address}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Impressoras Bluetooth Pareadas")
            .setItems(labels) { _, which ->
                val d = devices[which]
                selectedBtAddress = d.address
                selectedBtName = d.name
                tvBtSelected.text = "✅ ${d.name} (${d.address})"
            }
            .show()
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (perms.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, perms.toTypedArray(), 201)
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "✅ App já está liberado para rodar 24h em segundo plano!", Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Abra Configurações > Aplicativos > ProIA Delivery Print > Bateria > Sem restrições.", Toast.LENGTH_LONG).show()
        }
    }
}
