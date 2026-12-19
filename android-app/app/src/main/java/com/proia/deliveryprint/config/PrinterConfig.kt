package com.proia.deliveryprint.config

import android.content.Context

data class PrinterConfig(
    val empresaId: String = "",
    val nomeLoja: String = "",
    val fontSize: String = "media",       // pequena, media, grande
    val paperWidth: String = "80",        // 58 ou 80
    val extraLines: Int = 3,              // 0..10
    val copies: Int = 1,                  // 1..5
    val autoStart: Boolean = true,
    val configured: Boolean = false,
    // Conexão Android
    val connectionType: String = "usb",   // usb, wifi, bluetooth
    val usbVendorId: Int = -1,
    val usbProductId: Int = -1,
    val usbDeviceLabel: String = "",
    val wifiHost: String = "",
    val wifiPort: Int = 9100,
    val bluetoothAddress: String = "",
    val bluetoothName: String = ""
) {
    companion object {
        const val SUPABASE_URL = "https://askqkwvpjhotytmxcfqx.supabase.co"
        const val SUPABASE_SERVICE_KEY =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6ImFza3Frd3ZwamhvdHl0bXhjZnF4Iiwicm9sZSI6InNlcnZpY2Vfcm9sZSIsImlhdCI6MTc3MjY0NzE1MywiZXhwIjoyMDg4MjIzMTUzfQ.j3AHuquIhkE_n1-JqzVhUga_j1aEPbrCN0AogqdFO7o"
        const val SUPABASE_ANON_KEY =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6ImFza3Frd3ZwamhvdHl0bXhjZnF4Iiwicm9sZSI6ImFub24iLCJpYXQiOjE3NzI2NDcxNTMsImV4cCI6MjA4ODIyMzE1M30.GDFVXEYt0aZSMgZ6xhyrl9oA-DeKqP1i4JkyukWQ06A"
    }
}

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("proia_print_config", Context.MODE_PRIVATE)

    fun load(): PrinterConfig {
        return PrinterConfig(
            empresaId = prefs.getString("empresaId", "") ?: "",
            nomeLoja = prefs.getString("nomeLoja", "") ?: "",
            fontSize = prefs.getString("fontSize", "media") ?: "media",
            paperWidth = prefs.getString("paperWidth", "80") ?: "80",
            extraLines = prefs.getInt("extraLines", 3),
            copies = prefs.getInt("copies", 1),
            autoStart = prefs.getBoolean("autoStart", true),
            configured = prefs.getBoolean("configured", false),
            connectionType = prefs.getString("connectionType", "usb") ?: "usb",
            usbVendorId = prefs.getInt("usbVendorId", -1),
            usbProductId = prefs.getInt("usbProductId", -1),
            usbDeviceLabel = prefs.getString("usbDeviceLabel", "") ?: "",
            wifiHost = prefs.getString("wifiHost", "") ?: "",
            wifiPort = prefs.getInt("wifiPort", 9100),
            bluetoothAddress = prefs.getString("bluetoothAddress", "") ?: "",
            bluetoothName = prefs.getString("bluetoothName", "") ?: ""
        )
    }

    fun save(config: PrinterConfig) {
        prefs.edit()
            .putString("empresaId", config.empresaId.trim())
            .putString("nomeLoja", config.nomeLoja.trim())
            .putString("fontSize", config.fontSize)
            .putString("paperWidth", config.paperWidth)
            .putInt("extraLines", config.extraLines.coerceIn(0, 10))
            .putInt("copies", config.copies.coerceIn(1, 5))
            .putBoolean("autoStart", config.autoStart)
            .putBoolean("configured", config.configured)
            .putString("connectionType", config.connectionType)
            .putInt("usbVendorId", config.usbVendorId)
            .putInt("usbProductId", config.usbProductId)
            .putString("usbDeviceLabel", config.usbDeviceLabel)
            .putString("wifiHost", config.wifiHost.trim())
            .putInt("wifiPort", if (config.wifiPort > 0) config.wifiPort else 9100)
            .putString("bluetoothAddress", config.bluetoothAddress.trim())
            .putString("bluetoothName", config.bluetoothName.trim())
            .apply()
    }
}
