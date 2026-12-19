package com.proia.deliveryprint.printer

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.proia.deliveryprint.config.PrinterConfig
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

data class UsbPrinterInfo(
    val device: UsbDevice,
    val vendorId: Int,
    val productId: Int,
    val label: String,
    val hasPermission: Boolean
)

data class BtPrinterInfo(
    val address: String,
    val name: String
)

/**
 * Transporte RAW ESC/POS para Android:
 * - USB (adaptador OTG / Hub USB-C)
 * - Wi-Fi / Rede (TCP/IP porta 9100)
 * - Bluetooth Classic (SPP)
 */
class ThermalPrinterTransport(private val context: Context) {

    companion object {
        const val ACTION_USB_PERMISSION = "com.proia.deliveryprint.USB_PERMISSION"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    private val usbManager: UsbManager
        get() = context.getSystemService(Context.USB_SERVICE) as UsbManager

    fun listUsbDevices(): List<UsbPrinterInfo> {
        val devices = usbManager.deviceList?.values ?: return emptyList()
        return devices
            .filter { hasBulkOutEndpoint(it) }
            .sortedByDescending { isExplicitPrinterClass(it) }
            .map { dev ->
                val product = try { dev.productName } catch (_: Exception) { null }
                val manufacturer = try { dev.manufacturerName } catch (_: Exception) { null }
                val niceName = listOfNotNull(manufacturer, product)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                    .ifEmpty { "Impressora USB" }
                val label = "$niceName (VID:${dev.vendorId} PID:${dev.productId})"
                UsbPrinterInfo(
                    device = dev,
                    vendorId = dev.vendorId,
                    productId = dev.productId,
                    label = label,
                    hasPermission = usbManager.hasPermission(dev)
                )
            }
    }

    fun requestUsbPermission(device: UsbDevice) {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(context.packageName)
        }
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
        usbManager.requestPermission(device, pendingIntent)
    }

    @SuppressLint("MissingPermission")
    fun listPairedBluetoothDevices(): List<BtPrinterInfo> {
        return try {
            val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter: BluetoothAdapter? = btManager?.adapter
            if (adapter == null || !adapter.isEnabled) return emptyList()
            adapter.bondedDevices
                ?.map { dev ->
                    BtPrinterInfo(
                        address = dev.address,
                        name = dev.name ?: dev.address
                    )
                }
                ?.sortedBy { it.name.lowercase() }
                ?: emptyList()
        } catch (_: SecurityException) {
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun send(config: PrinterConfig, data: ByteArray) {
        when (config.connectionType) {
            "wifi" -> sendViaWifi(config.wifiHost, config.wifiPort, data)
            "bluetooth" -> sendViaBluetooth(config.bluetoothAddress, data)
            else -> sendViaUsb(config.usbVendorId, config.usbProductId, data)
        }
    }

    private fun sendViaUsb(vendorId: Int, productId: Int, data: ByteArray) {
        val devices = listUsbDevices()
        if (devices.isEmpty()) {
            throw IOException("Nenhuma impressora USB detectada. Verifique o cabo e o adaptador OTG.")
        }

        val target = devices.firstOrNull {
            vendorId > 0 && productId > 0 && it.vendorId == vendorId && it.productId == productId
        } ?: devices.first()

        val device = target.device
        if (!usbManager.hasPermission(device)) {
            requestUsbPermission(device)
            throw IOException("Sem permissão USB para ${target.label}. Toque em OK no aviso do Android e tente novamente.")
        }

        val (usbInterface, endpointOut) = findBulkOut(device)
            ?: throw IOException("Não foi encontrada porta de saída USB na impressora ${target.label}.")

        val connection = usbManager.openDevice(device)
            ?: throw IOException("Não foi possível abrir conexão USB com ${target.label}.")

        try {
            if (!connection.claimInterface(usbInterface, true)) {
                throw IOException("Falha ao reservar interface USB da impressora.")
            }

            val chunkSize = 4096
            var offset = 0
            while (offset < data.size) {
                val length = minOf(chunkSize, data.size - offset)
                val chunk = data.copyOfRange(offset, offset + length)
                val transferred = connection.bulkTransfer(endpointOut, chunk, length, 5000)
                if (transferred < 0) {
                    throw IOException("Erro ao transferir bytes para impressora USB (código $transferred).")
                }
                offset += length
            }
            Thread.sleep(250)
        } finally {
            try { connection.releaseInterface(usbInterface) } catch (_: Exception) {}
            try { connection.close() } catch (_: Exception) {}
        }
    }

    private fun sendViaWifi(host: String, port: Int, data: ByteArray) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) {
            throw IOException("IP da impressora Wi-Fi/Rede não configurado.")
        }
        val targetPort = if (port in 1..65535) port else 9100
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(cleanHost, targetPort), 6000)
            socket.soTimeout = 6000
            val out = socket.getOutputStream()
            out.write(data)
            out.flush()
            Thread.sleep(250)
        }
    }

    @SuppressLint("MissingPermission")
    private fun sendViaBluetooth(address: String, data: ByteArray) {
        val cleanAddr = address.trim()
        if (cleanAddr.isEmpty()) {
            throw IOException("Impressora Bluetooth não selecionada.")
        }
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
            ?: throw IOException("Bluetooth não disponível neste tablet.")
        if (!adapter.isEnabled) {
            throw IOException("Bluetooth está desligado no tablet.")
        }

        val device: BluetoothDevice = adapter.getRemoteDevice(cleanAddr)
        try { adapter.cancelDiscovery() } catch (_: Exception) {}

        val socket = try {
            device.createRfcommSocketToServiceRecord(SPP_UUID)
        } catch (_: Exception) {
            device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
        }

        socket.use { s ->
            s.connect()
            val out = s.outputStream
            val chunkSize = 1024
            var offset = 0
            while (offset < data.size) {
                val len = minOf(chunkSize, data.size - offset)
                out.write(data, offset, len)
                out.flush()
                offset += len
                if (offset < data.size) Thread.sleep(20)
            }
            Thread.sleep(400)
        }
    }

    private fun isExplicitPrinterClass(device: UsbDevice): Boolean {
        if (device.deviceClass == UsbConstants.USB_CLASS_PRINTER) return true
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_PRINTER) {
                return true
            }
        }
        return false
    }

    private fun hasBulkOutEndpoint(device: UsbDevice): Boolean = findBulkOut(device) != null

    private fun findBulkOut(device: UsbDevice): Pair<UsbInterface, UsbEndpoint>? {
        // Prioriza interface explicitamente da classe PRINTER (7)
        for (pass in 0..1) {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (pass == 0 && iface.interfaceClass != UsbConstants.USB_CLASS_PRINTER) continue
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        ep.direction == UsbConstants.USB_DIR_OUT
                    ) {
                        return Pair(iface, ep)
                    }
                }
            }
        }
        return null
    }
}
