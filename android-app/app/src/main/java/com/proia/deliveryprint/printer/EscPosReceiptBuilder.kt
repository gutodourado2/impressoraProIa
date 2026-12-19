package com.proia.deliveryprint.printer

import com.proia.deliveryprint.config.PrinterConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Gerador ESC/POS 100% fiel ao ProIA Delivery Print Desktop v2.0.2
 */
class EscPosReceiptBuilder(private val config: PrinterConfig) {

    private fun isVazio(value: Any?): Boolean {
        if (value == null || value === JSONObject.NULL) return true
        if (value is String) {
            val limpo = value.trim().lowercase(Locale.ROOT)
            if (limpo.isEmpty() || limpo == "null" || limpo == "undefined") return true
            val semNull = limpo.replace("null", "").replace(Regex("[,\\-\\s]"), "")
            if (semNull.isEmpty()) return true
        }
        return false
    }

    private fun removeAcentos(input: String?): String {
        if (input.isNullOrBlank() || isVazio(input)) return ""
        val normalized = Normalizer.normalize(input, Normalizer.Form.NFD)
        return normalized
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace("ç", "c")
            .replace("Ç", "C")
            .replace("ñ", "n")
            .replace("Ñ", "N")
            .replace(Regex("[^\\x20-\\x7E\\n]"), "")
    }

    private fun getFontCommand(): ByteArray {
        return when (config.fontSize) {
            "pequena" -> byteArrayOf(0x1B, 0x21, 0x00)
            "grande" -> byteArrayOf(0x1B, 0x21, 0x18)
            else -> byteArrayOf(0x1B, 0x21, 0x08) // media (padrão)
        }
    }

    private fun getSeparator(): String {
        return if (config.paperWidth == "58") {
            "--------------------------------"
        } else {
            "================================================"
        }
    }

    private fun getDoubleSeparator(): String {
        return if (config.paperWidth == "58") {
            "================================"
        } else {
            "================================================"
        }
    }

    private fun ByteArrayOutputStream.writeCmd(vararg bytes: Int) {
        for (b in bytes) write(b)
    }

    private fun ByteArrayOutputStream.writeAscii(text: String) {
        write(text.toByteArray(Charsets.US_ASCII))
    }

    private fun formatCurrency(value: Double): String {
        return String.format(Locale.US, "%.2f", value)
    }

    private fun formatDateBr(isoString: String?): String {
        val outputFormat = SimpleDateFormat("dd/MM/yyyy, HH:mm:ss", Locale("pt", "BR"))
        if (isoString.isNullOrBlank() || isVazio(isoString)) {
            return outputFormat.format(Date())
        }
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSSSSXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )
        for (pattern in patterns) {
            try {
                val parser = SimpleDateFormat(pattern, Locale.US)
                if (pattern.endsWith("'Z'")) {
                    parser.timeZone = TimeZone.getTimeZone("UTC")
                }
                val parsed = parser.parse(isoString)
                if (parsed != null) return outputFormat.format(parsed)
            } catch (_: Exception) {
            }
        }
        return outputFormat.format(Date())
    }

    fun buildReceipt(
        compra: JSONObject,
        itens: JSONArray,
        usuario: JSONObject? = null,
        isSegundaVia: Boolean = false
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val sep = getSeparator()
        val dsep = getDoubleSeparator()
        val fontCmd = getFontCommand()
        val isGrande = config.fontSize == "grande"
        val isPequena = config.fontSize == "pequena"
        val is80mm = config.paperWidth == "80"

        // Reset impressora + Code Page PC437
        out.writeCmd(0x1B, 0x40)
        out.writeCmd(0x1B, 0x74, 0x00)

        // --- SEGUNDA VIA CABEÇALHO ---
        if (isSegundaVia) {
            out.writeCmd(0x1B, 0x61, 0x01) // Centralizar
            out.writeCmd(0x1B, 0x21, 0x30) // Negrito + Duplo
            out.writeAscii("*** SEGUNDA VIA ***\n")
            out.writeCmd(0x1B, 0x21, 0x00)
            out.writeAscii("$dsep\n")
        }

        // --- CABEÇALHO: Nome da Loja ---
        out.writeCmd(0x1B, 0x61, 0x01) // Centralizar
        if (!isVazio(config.nomeLoja)) {
            out.writeCmd(0x1B, 0x21, 0x30)
            out.writeAscii("${removeAcentos(config.nomeLoja)}\n")
            out.writeCmd(0x1B, 0x21, 0x00)
        }

        out.writeCmd(0x1B, 0x21, 0x00)
        out.writeAscii("$dsep\n")

        // Título NOVO PEDIDO
        out.writeCmd(0x1B, 0x21, 0x30)
        out.writeAscii("NOVO PEDIDO\n")
        out.writeCmd(0x1B, 0x21, 0x00)

        val pedidoId = compra.opt("id")?.toString() ?: ""
        out.writeAscii("#$pedidoId\n")
        out.writeAscii("$dsep\n")

        // Alinhar esquerda + fonte selecionada
        out.writeCmd(0x1B, 0x61, 0x00)
        out.write(fontCmd)

        // --- DATA ---
        val dataConvertida = formatDateBr(compra.optString("created_at", ""))
        out.writeAscii("Data: $dataConvertida\n")
        out.writeCmd(0x1B, 0x21, 0x00)
        out.writeAscii("$dsep\n")

        // --- CLIENTE ---
        val clienteNome = when {
            usuario != null && !isVazio(usuario.optString("nome")) -> usuario.optString("nome")
            !isVazio(compra.optString("nome_cliente")) -> compra.optString("nome_cliente")
            else -> "Cliente"
        }

        var contactLabel = "Contato"
        var clienteContato = "Nao informado"
        when {
            usuario != null && !isVazio(usuario.optString("telefone")) -> {
                clienteContato = usuario.optString("telefone")
                contactLabel = "Tel"
            }
            !isVazio(compra.optString("telefone_cliente")) -> {
                clienteContato = compra.optString("telefone_cliente")
                contactLabel = "Tel"
            }
            usuario != null && !isVazio(usuario.optString("email")) -> {
                clienteContato = usuario.optString("email")
                contactLabel = "E-mail"
            }
        }

        out.writeCmd(0x1B, 0x61, 0x00)
        out.writeCmd(0x1B, 0x21, 0x08) // Negrito
        out.writeAscii("CLIENTE:\n")

        val clienteFontCmd = when {
            isGrande -> byteArrayOf(0x1B, 0x21, 0x38)
            isPequena -> byteArrayOf(0x1B, 0x21, 0x08)
            is80mm -> byteArrayOf(0x1B, 0x21, 0x30)
            else -> byteArrayOf(0x1B, 0x21, 0x18)
        }
        out.write(clienteFontCmd)
        out.writeAscii("Nome: ${removeAcentos(clienteNome)}\n")

        out.write(fontCmd)
        if (clienteContato != "Nao informado") {
            out.writeAscii("$contactLabel: ${removeAcentos(clienteContato)}\n")
        }
        out.writeCmd(0x1B, 0x21, 0x00)
        out.writeAscii("$dsep\n")

        // --- ITENS ---
        if (isGrande) {
            out.writeCmd(0x1B, 0x21, 0x18)
        } else {
            out.writeCmd(0x1B, 0x21, 0x08)
        }
        out.writeAscii("ITENS DO PEDIDO:\n")
        out.writeCmd(0x1B, 0x21, 0x00)
        out.writeAscii("$sep\n")

        if (itens.length() > 0) {
            for (idx in 0 until itens.length()) {
                val item = itens.optJSONObject(idx) ?: continue
                val produtoObj = item.optJSONObject("produtos")
                val rawNome = when {
                    !isVazio(item.optString("produto_nome")) -> item.optString("produto_nome")
                    produtoObj != null && !isVazio(produtoObj.optString("produto")) -> produtoObj.optString("produto")
                    else -> "Produto"
                }
                val nomeProduto = removeAcentos(rawNome)
                val qtd = item.optInt("quantidade", 1).coerceAtLeast(1)
                val precoUnit = formatCurrency(item.optDouble("preco_unitario", 0.0))
                val subtotal = formatCurrency(item.optDouble("subtotal", 0.0))

                val itemFontCmd = when {
                    isGrande -> if (is80mm) byteArrayOf(0x1B, 0x21, 0x38) else byteArrayOf(0x1B, 0x21, 0x18)
                    isPequena -> byteArrayOf(0x1B, 0x21, 0x08)
                    else -> byteArrayOf(0x1B, 0x21, 0x18)
                }

                out.write(itemFontCmd)
                out.writeAscii("${idx + 1}. ${qtd}x $nomeProduto\n")

                out.write(fontCmd)
                out.writeAscii("   $qtd x R$$precoUnit = R$$subtotal\n")

                val adicionais = item.optJSONArray("adicionais")
                if (adicionais != null && adicionais.length() > 0) {
                    val adicionalFontCmd = if (isGrande) byteArrayOf(0x1B, 0x21, 0x18) else fontCmd
                    out.write(adicionalFontCmd)
                    for (a in 0 until adicionais.length()) {
                        val ad = adicionais.optJSONObject(a) ?: continue
                        val nomeAd = removeAcentos(ad.optString("nome", "Adicional"))
                        val qtdAd = ad.optInt("quantidade", 1).coerceAtLeast(1)
                        val precoAdVal = ad.optDouble("preco", 0.0)
                        val precoAdStr = if (precoAdVal > 0.0) " (+R$ ${formatCurrency(precoAdVal)})" else ""
                        out.writeAscii("   [+] ${qtdAd}x $nomeAd$precoAdStr\n")
                    }
                }
            }
        } else {
            out.write(fontCmd)
            out.writeAscii("Nenhum item informado.\n")
        }

        out.writeCmd(0x1B, 0x21, 0x00)
        out.writeAscii("$sep\n")

        // --- TOTAIS ---
        out.writeCmd(0x1B, 0x21, 0x08)
        if (!isVazio(compra.opt("valor_total"))) {
            out.writeCmd(0x1B, 0x21, 0x38)
            out.writeAscii("TOTAL: R$ ${formatCurrency(compra.optDouble("valor_total", 0.0))}\n")
        }
        out.write(fontCmd)

        val taxaEntrega = compra.optDouble("taxa_entrega", 0.0)
        if (!isVazio(compra.opt("taxa_entrega")) && taxaEntrega > 0.0) {
            out.writeAscii("Taxa Entrega: R$ ${formatCurrency(taxaEntrega)}\n")
        }

        val formaPgto = compra.optString("forma_pagamento", "")
        if (!isVazio(formaPgto)) {
            out.writeAscii("Pgto: ${removeAcentos(formaPgto)}\n")
        }

        val trocoPara = compra.optDouble("troco_para", 0.0)
        if (!isVazio(compra.opt("troco_para")) && trocoPara > 0.0) {
            out.writeAscii("Troco p/: R$ ${formatCurrency(trocoPara)}\n")
        }

        // --- ENDEREÇO ---
        val endereco = compra.optString("endereco_entrega", "")
        if (!isVazio(endereco)) {
            out.writeCmd(0x1B, 0x21, 0x00)
            out.writeAscii("$sep\n")
            out.writeCmd(0x1B, 0x21, 0x08)
            out.writeAscii("ENTREGA:\n")
            val entregaFontCmd = if (isGrande || !isPequena) byteArrayOf(0x1B, 0x21, 0x18) else fontCmd
            out.write(entregaFontCmd)
            out.writeAscii("${removeAcentos(endereco)}\n")
        }

        // --- OBSERVAÇÕES ---
        val obs = compra.optString("observacoes", "")
        if (!isVazio(obs)) {
            out.writeCmd(0x1B, 0x21, 0x00)
            out.writeAscii("$sep\n")
            out.writeCmd(0x1B, 0x21, 0x08)
            out.writeAscii("OBS:\n")
            val obsFontCmd = if (isGrande || !isPequena) byteArrayOf(0x1B, 0x21, 0x18) else fontCmd
            out.write(obsFontCmd)
            out.writeAscii("${removeAcentos(obs)}\n")
        }

        // --- SEGUNDA VIA RODAPÉ ---
        if (isSegundaVia) {
            out.writeCmd(0x1B, 0x61, 0x01)
            out.writeCmd(0x1B, 0x21, 0x08)
            out.writeAscii("*** SEGUNDA VIA ***\n")
            out.writeCmd(0x1B, 0x21, 0x00)
        }

        out.writeCmd(0x1B, 0x21, 0x00)
        out.writeAscii("$dsep\n")

        // Linhas extras para corte
        val extraLines = config.extraLines.coerceIn(0, 10)
        out.writeCmd(0x1B, 0x64, extraLines)

        // Corte de papel (guilhotina) - GS V 66 0
        out.writeCmd(0x1D, 0x56, 0x42, 0x00)

        return out.toByteArray()
    }

    fun buildTestReceipt(): ByteArray {
        val fakeOrder = JSONObject().apply {
            put("id", "TESTE")
            put("nome_cliente", "Cliente Demonstracao")
            put("telefone_cliente", "(11) 99999-8888")
            put("created_at", "")
            put("valor_total", 99.90)
            put("taxa_entrega", 5.00)
            put("forma_pagamento", "Cartao de Credito")
            put("endereco_entrega", "Av. Principal, 100 - Apto 22")
            put("observacoes", "Sem cebola / caprichar no molho especial")
        }

        val fakeItens = JSONArray().apply {
            put(JSONObject().apply {
                put("produto_nome", "X-Burguer Especial")
                put("quantidade", 2)
                put("preco_unitario", 29.95)
                put("subtotal", 59.90)
                put("adicionais", JSONArray().apply {
                    put(JSONObject().apply {
                        put("nome", "Bacon Extra")
                        put("quantidade", 1)
                        put("preco", 4.50)
                    })
                    put(JSONObject().apply {
                        put("nome", "Queijo Cheddar")
                        put("quantidade", 1)
                        put("preco", 3.50)
                    })
                })
            })
            put(JSONObject().apply {
                put("produto_nome", "Refrigerante Lata 350ml")
                put("quantidade", 1)
                put("preco_unitario", 8.00)
                put("subtotal", 8.00)
                put("adicionais", JSONArray())
            })
        }

        return buildReceipt(fakeOrder, fakeItens, null, false)
    }
}
