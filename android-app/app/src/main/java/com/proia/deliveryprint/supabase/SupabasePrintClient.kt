package com.proia.deliveryprint.supabase

import android.util.Log
import com.proia.deliveryprint.config.PrinterConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class FilaItem(
    val id: Long,
    val pedidoId: Long,
    val empresaId: Long,
    val status: String,
    val origem: String
)

data class OrderPrintData(
    val compra: JSONObject,
    val itens: JSONArray,
    val usuario: JSONObject?
)

class SupabasePrintClient {

    companion object {
        private const val TAG = "SupabasePrintClient"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val restUrl = "${PrinterConfig.SUPABASE_URL}/rest/v1"
    private val serviceKey = PrinterConfig.SUPABASE_SERVICE_KEY
    private val anonKey = PrinterConfig.SUPABASE_ANON_KEY

    private fun baseHeaders(builder: Request.Builder, useServiceKey: Boolean = true): Request.Builder {
        val key = if (useServiceKey) serviceKey else anonKey
        return builder
            .header("apikey", key)
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
    }

    private fun isoNowUtc(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    fun verifyConnection(): Boolean {
        val req = baseHeaders(
            Request.Builder().url("$restUrl/fila_impressao?select=id&limit=1").get()
        ).build()
        return try {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            Log.w(TAG, "verifyConnection falhou: ${e.message}")
            false
        }
    }

    fun resetStuckItems(empresaId: Long) {
        val body = JSONObject().put("em_processamento", false).toString().toRequestBody(JSON_MEDIA)
        val req = baseHeaders(
            Request.Builder()
                .url("$restUrl/fila_impressao?empresa_id=eq.$empresaId&status=eq.pendente&em_processamento=eq.true")
                .patch(body)
        ).build()
        try {
            httpClient.newCall(req).execute().close()
        } catch (e: Exception) {
            Log.w(TAG, "resetStuckItems aviso: ${e.message}")
        }
    }

    fun fetchPendingQueue(empresaId: Long): List<FilaItem> {
        val url =
            "$restUrl/fila_impressao?select=id,pedido_id,empresa_id,status,origem&empresa_id=eq.$empresaId&status=eq.pendente&em_processamento=eq.false&order=id.asc&limit=5"
        val req = baseHeaders(Request.Builder().url(url).get()).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Erro HTTP ${resp.code} ao consultar fila_impressao")
            }
            val text = resp.body?.string() ?: "[]"
            val arr = JSONArray(text)
            val result = mutableListOf<FilaItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                result.add(
                    FilaItem(
                        id = obj.optLong("id", 0L),
                        pedidoId = obj.optLong("pedido_id", 0L),
                        empresaId = obj.optLong("empresa_id", empresaId),
                        status = obj.optString("status", "pendente"),
                        origem = obj.optString("origem", "automatico")
                    )
                )
            }
            return result
        }
    }

    fun claimItem(filaId: Long, empresaId: Long): Boolean {
        // 1. Tenta RPC atômico claim_item_impressao
        try {
            val payload = JSONObject()
                .put("p_fila_id", filaId)
                .put("p_empresa_id", empresaId)
                .toString()
                .toRequestBody(JSON_MEDIA)

            val rpcReq = baseHeaders(
                Request.Builder().url("$restUrl/rpc/claim_item_impressao").post(payload)
            ).build()

            httpClient.newCall(rpcReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val bodyStr = resp.body?.string()?.trim() ?: "false"
                    return bodyStr == "true"
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "RPC claim_item_impressao falhou, tentando fallback PATCH: ${e.message}")
        }

        // 2. Fallback atômico via PATCH condicional
        return try {
            val payload = JSONObject()
                .put("em_processamento", true)
                .put("processando_inicio", isoNowUtc())
                .toString()
                .toRequestBody(JSON_MEDIA)

            val req = baseHeaders(
                Request.Builder()
                    .url("$restUrl/fila_impressao?id=eq.$filaId&empresa_id=eq.$empresaId&status=eq.pendente&em_processamento=eq.false")
                    .header("Prefer", "return=representation")
                    .patch(payload)
            ).build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val arr = JSONArray(resp.body?.string() ?: "[]")
                arr.length() > 0
            }
        } catch (e: Exception) {
            Log.e(TAG, "Fallback claim falhou: ${e.message}")
            false
        }
    }

    fun fetchOrderData(pedidoId: Long): OrderPrintData {
        // 1. Tenta RPC otimizado obter_dados_impressao_pedido
        try {
            val payload = JSONObject()
                .put("p_pedido_id", pedidoId)
                .toString()
                .toRequestBody(JSON_MEDIA)
            val rpcReq = baseHeaders(
                Request.Builder().url("$restUrl/rpc/obter_dados_impressao_pedido").post(payload)
            ).build()

            httpClient.newCall(rpcReq).execute().use { resp ->
                if (resp.isSuccessful) {
                    val text = resp.body?.string() ?: ""
                    if (text.startsWith("{")) {
                        val json = JSONObject(text)
                        val pedido = json.optJSONObject("pedido")
                        if (pedido != null) {
                            return OrderPrintData(
                                compra = pedido,
                                itens = json.optJSONArray("itens") ?: JSONArray(),
                                usuario = json.optJSONObject("usuario")
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "RPC obter_dados_impressao_pedido falhou, usando fallback REST: ${e.message}")
        }

        // 2. Fallback via queries REST diretas
        val pedidoReq = baseHeaders(
            Request.Builder().url("$restUrl/pedidos?select=*&id=eq.$pedidoId&limit=1").get()
        ).build()
        val compra: JSONObject = httpClient.newCall(pedidoReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Erro ao buscar pedido #$pedidoId (HTTP ${resp.code})")
            val arr = JSONArray(resp.body?.string() ?: "[]")
            if (arr.length() == 0) throw IOException("Pedido #$pedidoId não encontrado")
            arr.getJSONObject(0)
        }

        var usuario: JSONObject? = null
        val usuarioId = compra.optString("usuario_id", "")
        if (usuarioId.isNotBlank() && usuarioId != "null") {
            val userReq = baseHeaders(
                Request.Builder().url("$restUrl/usuario?select=*&user_id=eq.$usuarioId&limit=1").get()
            ).build()
            try {
                httpClient.newCall(userReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string() ?: "[]")
                        if (arr.length() > 0) usuario = arr.getJSONObject(0)
                    }
                }
            } catch (_: Exception) {}
        }

        val itensReq = baseHeaders(
            Request.Builder()
                .url("$restUrl/itens_pedido?select=id,quantidade,subtotal,preco_unitario,produto_nome,produtos(produto)&pedido_id=eq.$pedidoId")
                .get()
        ).build()
        val itens: JSONArray = httpClient.newCall(itensReq).execute().use { resp ->
            if (resp.isSuccessful) JSONArray(resp.body?.string() ?: "[]") else JSONArray()
        }

        if (itens.length() > 0) {
            val itemIds = mutableListOf<Long>()
            for (i in 0 until itens.length()) {
                val id = itens.optJSONObject(i)?.optLong("id", 0L) ?: 0L
                if (id > 0) itemIds.add(id)
            }
            if (itemIds.isNotEmpty()) {
                val idsParam = itemIds.joinToString(",")
                val adsReq = baseHeaders(
                    Request.Builder()
                        .url("$restUrl/itens_pedido_adicionais?select=*,opcoes_adicionais(*,produtos(*))&item_pedido_id=in.($idsParam)")
                        .get()
                ).build()
                try {
                    val adicionais = httpClient.newCall(adsReq).execute().use { resp ->
                        if (resp.isSuccessful) JSONArray(resp.body?.string() ?: "[]") else JSONArray()
                    }
                    for (i in 0 until itens.length()) {
                        val item = itens.optJSONObject(i) ?: continue
                        val itemId = item.optLong("id", 0L)
                        val mappedAds = JSONArray()
                        for (a in 0 until adicionais.length()) {
                            val ad = adicionais.optJSONObject(a) ?: continue
                            if (ad.optLong("item_pedido_id", -1L) == itemId) {
                                val nomeAd = ad.optJSONObject("opcoes_adicionais")
                                    ?.optJSONObject("produtos")
                                    ?.optString("produto", "Adicional")
                                    ?: "Adicional"
                                mappedAds.put(
                                    JSONObject()
                                        .put("nome", nomeAd)
                                        .put("quantidade", ad.optInt("quantidade", 1))
                                        .put("preco", ad.optDouble("preco_cobrado", 0.0))
                                )
                            }
                        }
                        item.put("adicionais", mappedAds)
                    }
                } catch (_: Exception) {}
            }
        }

        return OrderPrintData(compra = compra, itens = itens, usuario = usuario)
    }

    fun markPrinted(filaId: Long) {
        val body = JSONObject()
            .put("status", "impresso")
            .put("em_processamento", false)
            .put("impresso_em", isoNowUtc())
            .toString()
            .toRequestBody(JSON_MEDIA)

        val req = baseHeaders(
            Request.Builder().url("$restUrl/fila_impressao?id=eq.$filaId").patch(body)
        ).build()
        httpClient.newCall(req).execute().close()
    }

    fun markError(filaId: Long) {
        val body = JSONObject()
            .put("status", "erro")
            .put("em_processamento", false)
            .toString()
            .toRequestBody(JSON_MEDIA)

        val req = baseHeaders(
            Request.Builder().url("$restUrl/fila_impressao?id=eq.$filaId").patch(body)
        ).build()
        try {
            httpClient.newCall(req).execute().close()
        } catch (_: Exception) {}
    }

    /**
     * Abre conexão WebSocket com Supabase Realtime (Phoenix Channels)
     * para receber eventos instantâneos (broadcast + postgres_changes).
     */
    fun connectRealtime(
        empresaId: Long,
        onSubscribed: () -> Unit,
        onDisconnected: (String) -> Unit,
        onIncomingFilaItem: (FilaItem) -> Unit
    ): RealtimeConnection {
        val wsUrl = PrinterConfig.SUPABASE_URL
            .replace("https://", "wss://")
            .replace("http://", "ws://") +
            "/realtime/v1/websocket?apikey=$anonKey&vsn=1.0.0"

        val topic = "realtime:fila_impressao_empresa_$empresaId"
        val refCounter = AtomicInteger(1)
        val joinRef = refCounter.getAndIncrement().toString()

        val request = Request.Builder().url(wsUrl).build()
        var socketRef: WebSocket? = null

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val joinPayload = JSONObject().apply {
                    put("topic", topic)
                    put("event", "phx_join")
                    put("ref", joinRef)
                    put("payload", JSONObject().apply {
                        put("config", JSONObject().apply {
                            put("broadcast", JSONObject().put("self", false))
                            put("presence", JSONObject().put("key", ""))
                            put("postgres_changes", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("event", "INSERT")
                                    put("schema", "public")
                                    put("table", "fila_impressao")
                                    put("filter", "empresa_id=eq.$empresaId")
                                })
                                put(JSONObject().apply {
                                    put("event", "UPDATE")
                                    put("schema", "public")
                                    put("table", "fila_impressao")
                                    put("filter", "empresa_id=eq.$empresaId")
                                })
                            })
                        })
                    })
                }
                webSocket.send(joinPayload.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val msg = JSONObject(text)
                    val event = msg.optString("event", "")
                    val payload = msg.optJSONObject("payload")

                    when (event) {
                        "phx_reply" -> {
                            val ref = msg.optString("ref", "")
                            val status = payload?.optString("status", "")
                            if (ref == joinRef && status == "ok") {
                                onSubscribed()
                            }
                        }
                        "broadcast" -> {
                            val bEvent = payload?.optString("event", "")
                            if (bEvent == "fila_pendente") {
                                val rec = payload.optJSONObject("payload")
                                parseAndEmit(rec, empresaId, onIncomingFilaItem)
                            }
                        }
                        "postgres_changes" -> {
                            val data = payload?.optJSONObject("data")
                            val record = data?.optJSONObject("record")
                            parseAndEmit(record, empresaId, onIncomingFilaItem)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Erro ao processar mensagem Realtime: ${e.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onDisconnected(t.message ?: "WebSocket failure")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onDisconnected("Closed ($code): $reason")
            }
        }

        socketRef = httpClient.newWebSocket(request, listener)

        return RealtimeConnection(
            sendHeartbeat = {
                val hb = JSONObject()
                    .put("topic", "phoenix")
                    .put("event", "heartbeat")
                    .put("payload", JSONObject())
                    .put("ref", refCounter.getAndIncrement().toString())
                socketRef?.send(hb.toString()) ?: false
            },
            close = {
                try { socketRef?.close(1000, "Service stopped") } catch (_: Exception) {}
                socketRef = null
            }
        )
    }

    private fun parseAndEmit(
        rec: JSONObject?,
        expectedEmpresaId: Long,
        onIncomingFilaItem: (FilaItem) -> Unit
    ) {
        if (rec == null) return
        val status = rec.optString("status", "")
        if (status != "pendente") return
        val empId = rec.optLong("empresa_id", -1L)
        if (empId != expectedEmpresaId) return
        val filaId = rec.optLong("id", 0L)
        val pedidoId = rec.optLong("pedido_id", 0L)
        if (filaId <= 0L || pedidoId <= 0L) return

        onIncomingFilaItem(
            FilaItem(
                id = filaId,
                pedidoId = pedidoId,
                empresaId = empId,
                status = status,
                origem = rec.optString("origem", "automatico")
            )
        )
    }
}

class RealtimeConnection(
    val sendHeartbeat: () -> Boolean,
    val close: () -> Unit
)
