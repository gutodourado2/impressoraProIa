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
 * Gerador ESC/POS Premium (idêntico ao Desktop e à Comanda Operacional do ProIA Gestão)
 * - 3 tamanhos reais (pequena / media / grande)
 * - Entrelinha respirada (nunca gruda linhas)
 * - Word-wrap inteligente + alinhamento em 2 colunas + sem duplicação de adicionais
 */
class EscPosReceiptBuilder(private val config: PrinterConfig) {

    private fun getColumns(): Int = if (config.paperWidth == "58") 32 else 48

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

    private fun formatBRL(value: Double): String {
        return "R$ " + String.format(Locale.US, "%.2f", value).replace('.', ',')
    }

    private fun formatDataComanda(isoString: String?): String {
        val outputFormat = SimpleDateFormat("dd/MM/yyyy 'as' HH:mm", Locale("pt", "BR"))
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

    private fun wrapText(text: String, maxWidth: Int): List<String> {
        val clean = removeAcentos(text).replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return emptyList()
        val words = clean.split(" ")
        val lines = mutableListOf<String>()
        var current = ""

        for (word in words) {
            if (current.isEmpty()) {
                if (word.length <= maxWidth) {
                    current = word
                } else {
                    var rem = word
                    while (rem.length > maxWidth) {
                        lines.add(rem.substring(0, maxWidth))
                        rem = rem.substring(maxWidth)
                    }
                    current = rem
                }
            } else if (current.length + 1 + word.length <= maxWidth) {
                current += " $word"
            } else {
                lines.add(current)
                current = word
            }
        }
        if (current.isNotEmpty()) lines.add(current)
        return lines
    }

    private fun formatTwoColumns(leftText: String, rightText: String, width: Int): List<String> {
        val left = removeAcentos(leftText).replace(Regex("\\s+"), " ").trim()
        val right = removeAcentos(rightText).trim()
        val minGap = 2
        val maxFirstLeft = (width - right.length - minGap).coerceAtLeast(8)
        val wrappedLeft = wrapText(left, maxFirstLeft)
        if (wrappedLeft.isEmpty()) {
            return listOf(right.padStart(width, ' '))
        }
        val first = wrappedLeft.first()
        val spaces = (width - first.length - right.length).coerceAtLeast(1)
        val result = mutableListOf(first + " ".repeat(spaces) + right)
        for (i in 1 until wrappedLeft.size) {
            result.add(wrappedLeft[i])
        }
        return result
    }

    private fun extractEmbeddedAdicionais(nomeProduto: String): Pair<String, List<String>> {
        val regex = Regex("^(.*?)\\s*\\[Adicionais:\\s*(.+?)\\]\\s*$", RegexOption.IGNORE_CASE)
        val match = regex.find(nomeProduto.trim()) ?: return Pair(nomeProduto.trim(), emptyList())
        val cleanName = match.groupValues[1].trim()
        val embedded = match.groupValues[2]
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return Pair(cleanName, embedded)
    }

    private fun ByteArrayOutputStream.writeCmd(vararg bytes: Int) {
        for (b in bytes) write(b)
    }

    private fun ByteArrayOutputStream.writeLine(text: String) {
        write((text + "\n").toByteArray(Charsets.US_ASCII))
    }

    private fun ByteArrayOutputStream.writeLabelValue(
        label: String,
        value: String,
        cols: Int,
        bodyBold: ByteArray,
        bodyNormal: ByteArray
    ) {
        val fullText = "$label ${removeAcentos(value)}"
        val lines = wrapText(fullText, cols)
        lines.forEachIndexed { idx, line ->
            if (idx == 0 && line.startsWith(label)) {
                write(bodyBold)
                write(label.toByteArray(Charsets.US_ASCII))
                write(bodyNormal)
                writeLine(line.substring(label.length))
            } else {
                write(bodyNormal)
                writeLine(line)
            }
        }
    }

    fun buildReceipt(
        compra: JSONObject,
        itens: JSONArray,
        usuario: JSONObject? = null,
        isSegundaVia: Boolean = false
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val cols = getColumns()
        val sep = "-".repeat(cols)
        val isGrande = config.fontSize == "grande"
        val isPequena = config.fontSize == "pequena"
        val isMedia = !isGrande && !isPequena

        // 3 tamanhos reais calibrados + entrelinha respirada (nunca gruda!)
        val bodyNormal = if (isGrande) byteArrayOf(0x1B, 0x21, 0x10) else byteArrayOf(0x1B, 0x21, 0x00)
        val bodyBold = if (isGrande) byteArrayOf(0x1B, 0x21, 0x18) else byteArrayOf(0x1B, 0x21, 0x08)
        val itemTitleFont = if (isPequena) byteArrayOf(0x1B, 0x21, 0x08) else byteArrayOf(0x1B, 0x21, 0x18)
        val normal1x1 = byteArrayOf(0x1B, 0x21, 0x00)
        val bold1x1 = byteArrayOf(0x1B, 0x21, 0x08)

        val lineSpaceBody = when {
            isGrande -> byteArrayOf(0x1B, 0x33, 62) // 48 dots altura + 14 dots respiro
            isMedia -> byteArrayOf(0x1B, 0x33, 42)  // 24 dots altura + 18 dots respiro
            else -> byteArrayOf(0x1B, 0x33, 36)     // 24 dots altura + 12 dots respiro
        }
        val lineSpaceTall = byteArrayOf(0x1B, 0x33, 62)
        val lineSpaceSep = byteArrayOf(0x1B, 0x33, 34)

        fun feedSmall() = out.writeCmd(0x1B, 0x4A, 12)
        fun writeSeparator() {
            feedSmall()
            out.writeCmd(0x1B, 0x61, 0x00)
            out.write(lineSpaceSep)
            out.write(normal1x1)
            out.writeLine(sep)
            out.write(lineSpaceBody)
            feedSmall()
        }

        // Reset + PC437 + letter-spacing 0 + entrelinha respirada
        out.writeCmd(0x1B, 0x40)
        out.writeCmd(0x1B, 0x74, 0x00)
        out.writeCmd(0x1B, 0x20, 0x00)
        out.write(lineSpaceBody)

        // --- SEGUNDA VIA CABEÇALHO ---
        if (isSegundaVia) {
            out.writeCmd(0x1B, 0x61, 0x01)
            out.write(lineSpaceSep)
            out.write(bold1x1)
            out.writeLine("*** SEGUNDA VIA ***")
            out.write(normal1x1)
            feedSmall()
        }

        // --- CABEÇALHO PREMIUM CENTRALIZADO ---
        out.writeCmd(0x1B, 0x61, 0x01)
        val nomeLoja = if (!isVazio(config.nomeLoja)) {
            removeAcentos(config.nomeLoja).uppercase(Locale.ROOT)
        } else {
            "PROIA DELIVERY"
        }

        out.write(lineSpaceTall)
        if (nomeLoja.length <= cols / 2) {
            out.writeCmd(0x1B, 0x21, 0x38) // Dupla altura + dupla largura + negrito
            out.writeLine(nomeLoja)
        } else {
            out.writeCmd(0x1B, 0x21, 0x18) // Dupla altura + negrito
            for (l in wrapText(nomeLoja, cols)) out.writeLine(l)
        }

        out.write(lineSpaceBody)
        val pedidoId = compra.opt("id")?.toString() ?: ""
        out.write(bodyBold)
        out.writeLine("COMANDA OPERACIONAL #$pedidoId")
        out.write(bodyNormal)
        out.writeLine(formatDataComanda(compra.optString("created_at", "")))
        writeSeparator()

        // --- DADOS DO CLIENTE E ENTREGA ---
        out.writeCmd(0x1B, 0x61, 0x00)
        out.write(lineSpaceBody)

        val clienteNome = when {
            usuario != null && !isVazio(usuario.optString("nome")) -> usuario.optString("nome")
            !isVazio(compra.optString("nome_cliente")) -> compra.optString("nome_cliente")
            else -> "Cliente"
        }

        val clienteFone = when {
            usuario != null && !isVazio(usuario.optString("telefone")) -> usuario.optString("telefone")
            !isVazio(compra.optString("telefone_cliente")) -> compra.optString("telefone_cliente")
            usuario != null && !isVazio(usuario.optString("email")) -> usuario.optString("email")
            else -> ""
        }

        val endereco = compra.optString("endereco_entrega", "")
        val temEndereco = !isVazio(endereco)
        val tipoPedido = when {
            !isVazio(compra.optString("tipo_entrega")) -> compra.optString("tipo_entrega").uppercase(Locale.ROOT)
            temEndereco -> "DELIVERY"
            else -> "RETIRADA / BALCAO"
        }

        out.writeLabelValue("CLIENTE:", clienteNome, cols, bodyBold, bodyNormal)
        if (clienteFone.isNotEmpty()) {
            out.writeLabelValue("FONE:", clienteFone, cols, bodyBold, bodyNormal)
        }
        out.writeLabelValue("TIPO:", tipoPedido, cols, bodyBold, bodyNormal)
        if (temEndereco) {
            out.writeLabelValue("END:", endereco, cols, bodyBold, bodyNormal)
        }

        writeSeparator()

        // --- ITENS DO PEDIDO (2 COLUNAS ALINHADAS) ---
        out.writeCmd(0x1B, 0x61, 0x00)
        out.write(lineSpaceBody)
        out.write(bodyBold)
        out.writeLine("ITENS:")

        if (itens.length() > 0) {
            for (idx in 0 until itens.length()) {
                val item = itens.optJSONObject(idx) ?: continue
                val produtoObj = item.optJSONObject("produtos")
                val rawNome = when {
                    !isVazio(item.optString("produto_nome")) -> item.optString("produto_nome")
                    produtoObj != null && !isVazio(produtoObj.optString("produto")) -> produtoObj.optString("produto")
                    else -> "Produto"
                }

                val (cleanName, embedded) = extractEmbeddedAdicionais(rawNome)
                val adicionais = item.optJSONArray("adicionais")
                val temAdicionaisEstruturados = adicionais != null && adicionais.length() > 0

                val nomeProduto = removeAcentos(
                    if (temAdicionaisEstruturados || embedded.isNotEmpty()) cleanName else rawNome
                )
                val qtd = item.optInt("quantidade", 1).coerceAtLeast(1)
                val subtotalStr = formatBRL(item.optDouble("subtotal", 0.0))

                out.write(if (isPequena) lineSpaceBody else lineSpaceTall)
                out.write(itemTitleFont)
                for (l in formatTwoColumns("${qtd}x $nomeProduto", subtotalStr, cols)) {
                    out.writeLine(l)
                }

                out.write(lineSpaceBody)
                out.write(bodyNormal)
                if (temAdicionaisEstruturados && adicionais != null) {
                    for (a in 0 until adicionais.length()) {
                        val ad = adicionais.optJSONObject(a) ?: continue
                        val nomeAd = removeAcentos(ad.optString("nome", "Adicional"))
                        val qtdAd = ad.optInt("quantidade", 1).coerceAtLeast(1)
                        val precoAdVal = ad.optDouble("preco", 0.0)
                        val precoAdStr = if (precoAdVal > 0.0) " (+${formatBRL(precoAdVal)})" else ""
                        for (l in wrapText("+ ${qtdAd}x $nomeAd$precoAdStr", cols - 3)) {
                            out.writeLine("   $l")
                        }
                    }
                } else if (embedded.isNotEmpty()) {
                    for (adText in embedded) {
                        for (l in wrapText("+ $adText", cols - 3)) {
                            out.writeLine("   $l")
                        }
                    }
                }

                if (idx < itens.length() - 1) {
                    feedSmall()
                }
            }
        } else {
            out.write(bodyNormal)
            out.writeLine("Nenhum item informado.")
        }

        // --- OBSERVAÇÕES ---
        val obs = compra.optString("observacoes", "")
        if (!isVazio(obs)) {
            feedSmall()
            out.write(lineSpaceBody)
            out.writeLabelValue("OBS:", obs, cols, bodyBold, bodyNormal)
        }

        writeSeparator()

        // --- RESUMO FINANCEIRO (2 COLUNAS ALINHADAS À DIREITA) ---
        out.writeCmd(0x1B, 0x61, 0x00)
        out.write(lineSpaceBody)

        val taxaEntrega = compra.optDouble("taxa_entrega", 0.0)
        if (!isVazio(compra.opt("taxa_entrega")) && taxaEntrega > 0.0) {
            out.write(bodyBold)
            for (l in formatTwoColumns("TAXA ENTREGA:", formatBRL(taxaEntrega), cols)) {
                out.writeLine(l)
            }
        }

        if (!isVazio(compra.opt("valor_total"))) {
            out.write(lineSpaceTall)
            if (isPequena) {
                out.writeCmd(0x1B, 0x21, 0x18)
                for (l in formatTwoColumns("TOTAL:", formatBRL(compra.optDouble("valor_total", 0.0)), cols)) {
                    out.writeLine(l)
                }
            } else {
                out.writeCmd(0x1B, 0x21, 0x38) // Dupla largura + dupla altura + negrito
                for (l in formatTwoColumns("TOTAL:", formatBRL(compra.optDouble("valor_total", 0.0)), cols / 2)) {
                    out.writeLine(l)
                }
            }
            out.write(lineSpaceBody)
        }

        val formaPgto = compra.optString("forma_pagamento", "")
        if (!isVazio(formaPgto)) {
            out.write(bodyNormal)
            for (l in formatTwoColumns("PAGAMENTO:", formaPgto, cols)) {
                out.writeLine(l)
            }
        }

        val trocoPara = compra.optDouble("troco_para", 0.0)
        if (!isVazio(compra.opt("troco_para")) && trocoPara > 0.0) {
            out.write(bodyNormal)
            for (l in formatTwoColumns("TROCO PARA:", formatBRL(trocoPara), cols)) {
                out.writeLine(l)
            }
        }

        // --- SEGUNDA VIA RODAPÉ ---
        if (isSegundaVia) {
            feedSmall()
            out.writeCmd(0x1B, 0x61, 0x01)
            out.write(lineSpaceSep)
            out.write(bold1x1)
            out.writeLine("*** SEGUNDA VIA ***")
        }

        writeSeparator()

        // Linhas extras para corte
        val extraLines = config.extraLines.coerceIn(0, 10)
        out.writeCmd(0x1B, 0x64, extraLines)

        // Corte de papel (guillotine) - GS V 66 0
        out.writeCmd(0x1D, 0x56, 0x42, 0x00)

        return out.toByteArray()
    }

    fun buildTestReceipt(): ByteArray {
        val fakeOrder = JSONObject().apply {
            put("id", "TESTE")
            put("nome_cliente", "Cliente Demonstracao")
            put("telefone_cliente", "(11) 99999-8888")
            put("created_at", "")
            put("valor_total", 88.00)
            put("taxa_entrega", 8.00)
            put("forma_pagamento", "PIX na Entrega")
            put("endereco_entrega", "Av. Principal, 100 - Centro, Cidade - BA")
            put("observacoes", "Sem cebola / caprichar no molho especial")
        }

        val fakeItens = JSONArray().apply {
            put(JSONObject().apply {
                put("produto_nome", "Pizza Grande - 08 Fatias")
                put("quantidade", 1)
                put("preco_unitario", 45.00)
                put("subtotal", 50.00)
                put("adicionais", JSONArray().apply {
                    put(JSONObject().apply {
                        put("nome", "Borda Catupiry")
                        put("quantidade", 1)
                        put("preco", 5.00)
                    })
                    put(JSONObject().apply {
                        put("nome", "Pizza Calabresa")
                        put("quantidade", 1)
                        put("preco", 0.0)
                    })
                    put(JSONObject().apply {
                        put("nome", "Pizza Frango")
                        put("quantidade", 1)
                        put("preco", 0.0)
                    })
                })
            })
            put(JSONObject().apply {
                put("produto_nome", "Refrigerante de 2L")
                put("quantidade", 2)
                put("preco_unitario", 15.00)
                put("subtotal", 30.00)
                put("adicionais", JSONArray())
            })
        }

        return buildReceipt(fakeOrder, fakeItens, null, false)
    }
}
