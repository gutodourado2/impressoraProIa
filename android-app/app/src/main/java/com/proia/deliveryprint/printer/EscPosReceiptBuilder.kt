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
 * - Letter-spacing compacto (ESC SP 0)
 * - Word-wrap inteligente (sem cortar palavras no meio)
 * - Alinhamento em 2 colunas (itens + preços e resumo financeiro à direita)
 * - Sem duplicação de adicionais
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

    private fun getFontCommand(): ByteArray {
        return when (config.fontSize) {
            "pequena" -> byteArrayOf(0x1B, 0x21, 0x01) // Font B compacta
            "grande" -> byteArrayOf(0x1B, 0x21, 0x08)  // Font A Negrito
            else -> byteArrayOf(0x1B, 0x21, 0x00)      // Font A Normal limpa
        }
    }

    private fun ByteArrayOutputStream.writeCmd(vararg bytes: Int) {
        for (b in bytes) write(b)
    }

    private fun ByteArrayOutputStream.writeLine(text: String) {
        write((text + "\n").toByteArray(Charsets.US_ASCII))
    }

    private fun ByteArrayOutputStream.writeLabelValue(label: String, value: String, cols: Int) {
        val fullText = "$label ${removeAcentos(value)}"
        val lines = wrapText(fullText, cols)
        lines.forEachIndexed { idx, line ->
            if (idx == 0 && line.startsWith(label)) {
                writeCmd(0x1B, 0x45, 0x01) // Bold ON
                write(label.toByteArray(Charsets.US_ASCII))
                writeCmd(0x1B, 0x45, 0x00) // Bold OFF
                writeLine(line.substring(label.length))
            } else {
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
        val bodyFont = getFontCommand()
        val isGrande = config.fontSize == "grande"
        val isPequena = config.fontSize == "pequena"

        // Reset + PC437 + letter-spacing 0 (mais compacto) + line-spacing 28
        out.writeCmd(0x1B, 0x40)
        out.writeCmd(0x1B, 0x74, 0x00)
        out.writeCmd(0x1B, 0x20, 0x00)
        out.writeCmd(0x1B, 0x33, 28)

        // --- SEGUNDA VIA CABEÇALHO ---
        if (isSegundaVia) {
            out.writeCmd(0x1B, 0x61, 0x01) // Centralizar
            out.writeCmd(0x1B, 0x21, 0x08) // Negrito
            out.writeLine("*** SEGUNDA VIA ***")
            out.writeCmd(0x1B, 0x21, 0x00)
            out.writeLine(sep)
        }

        // --- CABEÇALHO PREMIUM CENTRALIZADO ---
        out.writeCmd(0x1B, 0x61, 0x01) // Centralizar
        val nomeLoja = if (!isVazio(config.nomeLoja)) {
            removeAcentos(config.nomeLoja).uppercase(Locale.ROOT)
        } else {
            "PROIA DELIVERY"
        }

        if (nomeLoja.length <= cols / 2) {
            out.writeCmd(0x1B, 0x21, 0x38) // Dupla altura + dupla largura + negrito
            out.writeLine(nomeLoja)
        } else {
            out.writeCmd(0x1B, 0x21, 0x18) // Dupla altura + negrito
            for (l in wrapText(nomeLoja, cols)) out.writeLine(l)
        }

        out.writeCmd(0x1B, 0x21, 0x00)
        val pedidoId = compra.opt("id")?.toString() ?: ""
        out.writeCmd(0x1B, 0x45, 0x01)
        out.writeLine("COMANDA OPERACIONAL #$pedidoId")
        out.writeCmd(0x1B, 0x45, 0x00)
        out.writeLine(formatDataComanda(compra.optString("created_at", "")))
        out.writeLine(sep)

        // --- DADOS DO CLIENTE E ENTREGA ---
        out.writeCmd(0x1B, 0x61, 0x00) // Esquerda
        out.write(bodyFont)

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

        out.writeLabelValue("CLIENTE:", clienteNome, cols)
        if (clienteFone.isNotEmpty()) {
            out.writeLabelValue("FONE:", clienteFone, cols)
        }
        out.writeLabelValue("TIPO:", tipoPedido, cols)
        if (temEndereco) {
            out.writeLabelValue("END:", endereco, cols)
        }

        out.writeCmd(0x1B, 0x21, 0x00)
        out.writeLine(sep)

        // --- ITENS DO PEDIDO (2 COLUNAS ALINHADAS) ---
        out.writeCmd(0x1B, 0x61, 0x00)
        out.writeCmd(0x1B, 0x45, 0x01)
        out.writeLine("ITENS:")
        out.writeCmd(0x1B, 0x45, 0x00)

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

                val itemLines = formatTwoColumns("${qtd}x $nomeProduto", subtotalStr, cols)
                if (isGrande) {
                    out.writeCmd(0x1B, 0x21, 0x18)
                } else {
                    out.write(bodyFont)
                }
                out.writeCmd(0x1B, 0x45, 0x01)
                for (l in itemLines) out.writeLine(l)
                out.writeCmd(0x1B, 0x45, 0x00)

                out.write(bodyFont)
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

                if (idx < itens.length() - 1 && (temAdicionaisEstruturados || embedded.isNotEmpty())) {
                    out.writeLine("")
                }
            }
        } else {
            out.write(bodyFont)
            out.writeLine("Nenhum item informado.")
        }

        // --- OBSERVAÇÕES ---
        val obs = compra.optString("observacoes", "")
        if (!isVazio(obs)) {
            out.writeLine("")
            out.write(bodyFont)
            out.writeLabelValue("OBS:", obs, cols)
        }

        out.writeCmd(0x1B, 0x21, 0x00)
        out.writeLine(sep)

        // --- RESUMO FINANCEIRO (2 COLUNAS ALINHADAS À DIREITA) ---
        out.writeCmd(0x1B, 0x61, 0x00)
        out.writeCmd(0x1B, 0x21, 0x00)

        val taxaEntrega = compra.optDouble("taxa_entrega", 0.0)
        if (!isVazio(compra.opt("taxa_entrega")) && taxaEntrega > 0.0) {
            out.writeCmd(0x1B, 0x45, 0x01)
            for (l in formatTwoColumns("TAXA ENTREGA:", formatBRL(taxaEntrega), cols)) {
                out.writeLine(l)
            }
            out.writeCmd(0x1B, 0x45, 0x00)
        }

        if (!isVazio(compra.opt("valor_total"))) {
            if (isPequena) {
                out.writeCmd(0x1B, 0x21, 0x08)
            } else {
                out.writeCmd(0x1B, 0x21, 0x18)
            }
            for (l in formatTwoColumns("TOTAL:", formatBRL(compra.optDouble("valor_total", 0.0)), cols)) {
                out.writeLine(l)
            }
            out.writeCmd(0x1B, 0x21, 0x00)
        }

        val formaPgto = compra.optString("forma_pagamento", "")
        if (!isVazio(formaPgto)) {
            for (l in formatTwoColumns("PAGAMENTO:", formaPgto, cols)) {
                out.writeLine(l)
            }
        }

        val trocoPara = compra.optDouble("troco_para", 0.0)
        if (!isVazio(compra.opt("troco_para")) && trocoPara > 0.0) {
            for (l in formatTwoColumns("TROCO PARA:", formatBRL(trocoPara), cols)) {
                out.writeLine(l)
            }
        }

        // --- SEGUNDA VIA RODAPÉ ---
        if (isSegundaVia) {
            out.writeCmd(0x1B, 0x61, 0x01)
            out.writeCmd(0x1B, 0x45, 0x01)
            out.writeLine("")
            out.writeLine("*** SEGUNDA VIA ***")
            out.writeCmd(0x1B, 0x45, 0x00)
        }

        out.writeCmd(0x1B, 0x21, 0x00)
        out.writeLine(sep)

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
