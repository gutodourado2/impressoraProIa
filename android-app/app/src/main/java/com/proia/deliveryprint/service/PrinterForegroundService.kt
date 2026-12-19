package com.proia.deliveryprint.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.proia.deliveryprint.MainActivity
import com.proia.deliveryprint.R
import com.proia.deliveryprint.config.ConfigStore
import com.proia.deliveryprint.config.PrinterConfig
import com.proia.deliveryprint.printer.EscPosReceiptBuilder
import com.proia.deliveryprint.printer.ThermalPrinterTransport
import com.proia.deliveryprint.supabase.FilaItem
import com.proia.deliveryprint.supabase.RealtimeConnection
import com.proia.deliveryprint.supabase.SupabasePrintClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class PrinterForegroundService : Service() {

    companion object {
        private const val TAG = "ProIAPrintService"
        private const val CHANNEL_SERVICE_ID = "proia_print_service_channel"
        private const val CHANNEL_ALERTS_ID = "proia_print_alerts_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.proia.deliveryprint.ACTION_START"
        const val ACTION_STOP = "com.proia.deliveryprint.ACTION_STOP"
        const val ACTION_RELOAD_CONFIG = "com.proia.deliveryprint.ACTION_RELOAD_CONFIG"
        const val ACTION_PRINT_TEST = "com.proia.deliveryprint.ACTION_PRINT_TEST"
        const val ACTION_REPRINT_ORDER = "com.proia.deliveryprint.ACTION_REPRINT_ORDER"
        const val EXTRA_PEDIDO_ID = "extra_pedido_id"

        fun startService(context: Context, action: String = ACTION_START, pedidoId: Long? = null) {
            val intent = Intent(context, PrinterForegroundService::class.java).apply {
                this.action = action
                if (pedidoId != null) putExtra(EXTRA_PEDIDO_ID, pedidoId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var configStore: ConfigStore
    private lateinit var transport: ThermalPrinterTransport
    private val supabase = SupabasePrintClient()

    private var currentConfig: PrinterConfig = PrinterConfig()
    private var realtimeConn: RealtimeConnection? = null
    private var pollingJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val isRealtimeSubscribed = AtomicBoolean(false)
    private val isPollingNow = AtomicBoolean(false)
    private var consecutivePollErrors = 0
    private var reconnectAttempts = 0

    // Fila FIFO sequencial de tarefas de impressão
    private val printQueue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    // Deduplicação em memória (igual ao Desktop)
    private val processingFilaIds = ConcurrentHashMap.newKeySet<Long>()
    private val recentlyPrintedFilaIds = ConcurrentHashMap<Long, Long>()

    override fun onCreate() {
        super.onCreate()
        configStore = ConfigStore(this)
        transport = ThermalPrinterTransport(this)
        createNotificationChannels()
        startForeground(NOTIFICATION_ID, buildStatusNotification("Inicializando serviço..."))
        acquireWakeLock()

        // Worker sequencial FIFO da fila de impressão
        serviceScope.launch {
            for (task in printQueue) {
                try {
                    task()
                } catch (e: Exception) {
                    Log.e(TAG, "Erro na tarefa da fila: ${e.message}")
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        when (action) {
            ACTION_STOP -> {
                stopMonitoring()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PRINT_TEST -> {
                currentConfig = configStore.load()
                enqueuePrintTest()
            }
            ACTION_REPRINT_ORDER -> {
                currentConfig = configStore.load()
                val pedidoId = intent?.getLongExtra(EXTRA_PEDIDO_ID, -1L) ?: -1L
                if (pedidoId > 0L) {
                    enqueueReprintOrder(pedidoId)
                }
            }
            ACTION_RELOAD_CONFIG, ACTION_START -> {
                startMonitoring()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopMonitoring()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ProIAPrint::ServiceWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Aviso WakeLock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
    }

    private fun startMonitoring() {
        stopMonitoring()
        currentConfig = configStore.load()

        val empresaId = currentConfig.empresaId.toLongOrNull()
        if (empresaId == null || empresaId <= 0L) {
            updateStatus("desconectado", false, "Aguardando configuração do ID da Empresa")
            return
        }

        serviceScope.launch {
            updateStatus("reconectando", true, "Conectando ao servidor ProIA...")

            val online = supabase.verifyConnection()
            if (online) {
                updateStatus("conectado", true, "Conectado — Aguardando pedidos (Empresa #$empresaId)")
            } else {
                updateStatus("reconectando", true, "Reconectando ao servidor...")
            }

            supabase.resetStuckItems(empresaId)
            connectRealtime(empresaId)
            startAdaptivePolling(empresaId)
        }
    }

    private fun stopMonitoring() {
        pollingJob?.cancel()
        pollingJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        realtimeConn?.close()
        realtimeConn = null
        isRealtimeSubscribed.set(false)
        PrinterRuntimeState.updateStatus("desconectado", false)
    }

    private fun connectRealtime(empresaId: Long) {
        realtimeConn?.close()
        heartbeatJob?.cancel()
        isRealtimeSubscribed.set(false)

        realtimeConn = supabase.connectRealtime(
            empresaId = empresaId,
            onSubscribed = {
                isRealtimeSubscribed.set(true)
                reconnectAttempts = 0
                updateStatus("conectado", true, "Conectado (Tempo Real) — Empresa #$empresaId")
                startHeartbeat()
                serviceScope.launch { pollOnce(empresaId) }
            },
            onDisconnected = { reason ->
                Log.i(TAG, "Realtime desconectado ($reason). Polling REST 5s ativo.")
                isRealtimeSubscribed.set(false)
                heartbeatJob?.cancel()
                scheduleRealtimeReconnect(empresaId)
            },
            onIncomingFilaItem = { item ->
                enqueueFilaItem(item)
            }
        )
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive && isRealtimeSubscribed.get()) {
                delay(25_000)
                try {
                    realtimeConn?.sendHeartbeat()
                } catch (_: Exception) {}
            }
        }
    }

    private fun scheduleRealtimeReconnect(empresaId: Long) {
        if (reconnectJob?.isActive == true) return
        reconnectAttempts++
        val delayMs = minOf(5_000L * reconnectAttempts, 30_000L)
        reconnectJob = serviceScope.launch {
            delay(delayMs)
            if (isActive && !isRealtimeSubscribed.get()) {
                connectRealtime(empresaId)
            }
        }
    }

    private fun startAdaptivePolling(empresaId: Long) {
        pollingJob?.cancel()
        pollingJob = serviceScope.launch {
            while (isActive) {
                pollOnce(empresaId)
                val interval = if (isRealtimeSubscribed.get()) 15_000L else 5_000L
                delay(interval)
            }
        }
    }

    private suspend fun pollOnce(empresaId: Long) {
        if (!isPollingNow.compareAndSet(false, true)) return
        try {
            val pendentes = supabase.fetchPendingQueue(empresaId)
            consecutivePollErrors = 0
            updateStatus("conectado", true, "Conectado — Aguardando pedidos (Empresa #$empresaId)")
            for (item in pendentes) {
                enqueueFilaItem(item)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Polling erro: ${e.message}")
            if (!isRealtimeSubscribed.get()) {
                consecutivePollErrors++
                if (consecutivePollErrors >= 3) {
                    updateStatus("reconectando", true, "Sem internet — Tentando reconectar...")
                }
            }
        } finally {
            isPollingNow.set(false)
        }
    }

    private fun cleanOldMemoryCache() {
        val cutoff = System.currentTimeMillis() - 15 * 60 * 1000L
        recentlyPrintedFilaIds.entries.removeIf { it.value < cutoff }
    }

    private fun enqueueFilaItem(item: FilaItem) {
        printQueue.trySend {
            processFilaItem(item)
        }
    }

    private suspend fun processFilaItem(item: FilaItem) {
        cleanOldMemoryCache()
        if (processingFilaIds.contains(item.id) || recentlyPrintedFilaIds.containsKey(item.id)) {
            return
        }
        processingFilaIds.add(item.id)

        try {
            val cfg = configStore.load()
            val empresaId = cfg.empresaId.toLongOrNull() ?: return

            val claimed = supabase.claimItem(item.id, empresaId)
            if (!claimed) {
                return
            }

            var orderData = supabase.fetchOrderData(item.pedidoId)
            if (orderData.itens.length() == 0 && item.origem == "automatico") {
                delay(200)
                orderData = supabase.fetchOrderData(item.pedidoId)
            }

            val builder = EscPosReceiptBuilder(cfg)
            val buffer = builder.buildReceipt(
                compra = orderData.compra,
                itens = orderData.itens,
                usuario = orderData.usuario,
                isSegundaVia = false
            )

            val copies = cfg.copies.coerceIn(1, 5)
            for (i in 0 until copies) {
                transport.send(cfg, buffer)
                if (i < copies - 1) delay(800)
            }

            supabase.markPrinted(item.id)
            recentlyPrintedFilaIds[item.id] = System.currentTimeMillis()

            val msg = if (item.origem == "reimpressao") {
                "Pedido #${item.pedidoId} reimpresso ($copies via)"
            } else {
                "Pedido #${item.pedidoId} impresso ($copies via)"
            }
            PrinterRuntimeState.recordPrintSuccess(msg, incrementCounter = true)
            showAlertNotification("Pedido #${item.pedidoId} Impresso!", msg)
        } catch (e: Exception) {
            val errMsg = e.message ?: "Erro desconhecido na impressão"
            Log.e(TAG, "Erro ao imprimir pedido #${item.pedidoId}: $errMsg")
            supabase.markError(item.id)
            PrinterRuntimeState.recordLog("Erro Pedido #${item.pedidoId}: $errMsg", isError = true)
            showAlertNotification("Erro ao imprimir #${item.pedidoId}", errMsg)
        } finally {
            processingFilaIds.remove(item.id)
        }
    }

    private fun enqueuePrintTest() {
        printQueue.trySend {
            try {
                val cfg = configStore.load()
                val buffer = EscPosReceiptBuilder(cfg).buildTestReceipt()
                val copies = cfg.copies.coerceIn(1, 5)
                for (i in 0 until copies) {
                    transport.send(cfg, buffer)
                    if (i < copies - 1) delay(800)
                }
                PrinterRuntimeState.recordPrintSuccess("Impressão de teste concluída ($copies via)", incrementCounter = false)
            } catch (e: Exception) {
                val errMsg = e.message ?: "Falha na impressão de teste"
                PrinterRuntimeState.recordLog("Erro no teste: $errMsg", isError = true)
                showAlertNotification("Erro no Teste de Impressão", errMsg)
            }
        }
    }

    private fun enqueueReprintOrder(pedidoId: Long) {
        printQueue.trySend {
            try {
                val cfg = configStore.load()
                val orderData = supabase.fetchOrderData(pedidoId)
                val buffer = EscPosReceiptBuilder(cfg).buildReceipt(
                    compra = orderData.compra,
                    itens = orderData.itens,
                    usuario = orderData.usuario,
                    isSegundaVia = true
                )
                transport.send(cfg, buffer)
                PrinterRuntimeState.recordPrintSuccess("2ª Via do Pedido #$pedidoId impressa", incrementCounter = true)
            } catch (e: Exception) {
                val errMsg = e.message ?: "Falha ao reimprimir #$pedidoId"
                PrinterRuntimeState.recordLog("Erro 2ª Via #$pedidoId: $errMsg", isError = true)
                showAlertNotification("Erro na 2ª Via #$pedidoId", errMsg)
            }
        }
    }

    private fun updateStatus(status: String, isRunning: Boolean, notifText: String) {
        PrinterRuntimeState.updateStatus(status, isRunning)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildStatusNotification(notifText))
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE_ID,
                "Serviço de Impressão Automática",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantém o ProIA Delivery Print conectado em segundo plano"
            }
            val alertChannel = NotificationChannel(
                CHANNEL_ALERTS_ID,
                "Alertas de Impressão",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notificações de pedidos impressos e erros de impressora"
            }
            nm.createNotificationChannel(serviceChannel)
            nm.createNotificationChannel(alertChannel)
        }
    }

    private fun buildStatusNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_SERVICE_ID)
            .setContentTitle("ProIA Delivery Print")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_send)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun showAlertNotification(title: String, body: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notif = NotificationCompat.Builder(this, CHANNEL_ALERTS_ID)
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(android.R.drawable.ic_menu_send)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % 100000).toInt() + 2000, notif)
        } catch (_: Exception) {}
    }
}
