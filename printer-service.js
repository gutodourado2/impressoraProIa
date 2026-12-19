const { createClient } = require('@supabase/supabase-js');
const fs = require('fs');
const path = require('path');
const os = require('os');
const { exec } = require('child_process');

// ============================================
// FILA ASSÍNCRONA SEQUENCIAL (FIFO QUEUE)
// Impede que múltiplos pedidos atropelem a impressora térmica
// ============================================
class AsyncQueue {
  constructor() {
    this._queue = [];
    this._processing = false;
  }

  push(task) {
    return new Promise((resolve, reject) => {
      this._queue.push({ task, resolve, reject });
      this._processNext();
    });
  }

  async _processNext() {
    if (this._processing || this._queue.length === 0) return;
    this._processing = true;

    const { task, resolve, reject } = this._queue.shift();
    try {
      const result = await task();
      resolve(result);
    } catch (err) {
      reject(err);
    } finally {
      this._processing = false;
      this._processNext();
    }
  }

  size() {
    return this._queue.length + (this._processing ? 1 : 0);
  }
}

// ============================================
// PRINTER SERVICE — Motor Profissional de Impressão v2.0.2
// ============================================
class PrinterService {
  constructor(config) {
    this.config = config;
    this.supabase = null;
    this.supabaseRealtime = null;
    this.channel = null;
    this.isRunning = false;

    // Fila sequencial de execução
    this.queue = new AsyncQueue();

    // Controles de concorrência e deduplicação em memória
    this.processingFilaIds = new Set();
    this.recentlyPrintedFilaIds = new Map(); // filaId -> timestamp
    this.recentlyPrintedPedidoIds = new Map(); // pedidoId -> timestamp

    // Gerenciamento de sincronização inteligente
    this._pollingTimer = null;
    this._isPolling = false;
    this._reconnectTimer = null;
    this._reconnectAttempts = 0;
    this._stopped = false;
    this.realtimeStatus = 'DISCONNECTED';

    console.log('[PrinterService v2.0.2 Enterprise] Inicializado para Empresa #' + (config.empresaId || 'N/A'));
  }

  // Limpa IDs de pedidos antigos da memória para evitar vazamento
  _cleanOldMemoryCache() {
    const fifteenMinutesAgo = Date.now() - 15 * 60 * 1000;
    for (const [id, time] of this.recentlyPrintedFilaIds.entries()) {
      if (time < fifteenMinutesAgo) this.recentlyPrintedFilaIds.delete(id);
    }
    for (const [id, time] of this.recentlyPrintedPedidoIds.entries()) {
      if (time < fifteenMinutesAgo) this.recentlyPrintedPedidoIds.delete(id);
    }
  }

  // Remove acentos para impressoras térmicas
  removeAcentos(str) {
    if (!str || this.isVazio(str)) return '';
    return String(str)
      .replace(/[áàâãä]/gi, 'a')
      .replace(/[éèêë]/gi, 'e')
      .replace(/[íìîï]/gi, 'i')
      .replace(/[óòôõö]/gi, 'o')
      .replace(/[úùûü]/gi, 'u')
      .replace(/[ç]/gi, 'c')
      .replace(/[ñ]/gi, 'n');
  }

  // Verifica se valor é nulo/vazio
  isVazio(val) {
    if (val === null || val === undefined) return true;
    if (typeof val === 'string') {
      const limpo = val.trim().toLowerCase();
      if (limpo === '' || limpo === 'null' || limpo === 'undefined') return true;
      if (limpo.replace(/null/g, '').replace(/[,\-\s]/g, '').length === 0) return true;
    }
    return false;
  }

  // Largura útil em caracteres (colunas) para Font A
  getColumns() {
    return String(this.config.paperWidth) === '58' ? 32 : 48;
  }

  // Formata moeda no padrão brasileiro (ex: R$ 88,00)
  formatBRL(val) {
    const num = Number(val || 0);
    return 'R$ ' + num.toFixed(2).replace('.', ',');
  }

  // Formata data no padrão "19/12/2026 as 17:12"
  formatDataComanda(isoDate) {
    const d = isoDate ? new Date(isoDate) : new Date();
    const pad = (n) => String(n).padStart(2, '0');
    return `${pad(d.getDate())}/${pad(d.getMonth() + 1)}/${d.getFullYear()} as ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }

  // Quebra texto por palavras sem cortar no meio
  wrapText(text, maxWidth) {
    const clean = this.removeAcentos(text).replace(/\s+/g, ' ').trim();
    if (!clean) return [];
    const words = clean.split(' ');
    const lines = [];
    let current = '';

    for (const word of words) {
      if (!current) {
        if (word.length <= maxWidth) {
          current = word;
        } else {
          // Palavra maior que a linha: divide apenas quando inevitável
          let rem = word;
          while (rem.length > maxWidth) {
            lines.push(rem.slice(0, maxWidth));
            rem = rem.slice(maxWidth);
          }
          current = rem;
        }
      } else if (current.length + 1 + word.length <= maxWidth) {
        current += ' ' + word;
      } else {
        lines.push(current);
        current = word;
      }
    }
    if (current) lines.push(current);
    return lines;
  }

  // Formata duas colunas (esquerda + direita) com word-wrap na esquerda
  formatTwoColumns(leftText, rightText, width) {
    const left = this.removeAcentos(leftText).replace(/\s+/g, ' ').trim();
    const right = this.removeAcentos(rightText).trim();
    const minGap = 2;
    const maxFirstLeft = Math.max(8, width - right.length - minGap);
    const wrappedLeft = this.wrapText(left, maxFirstLeft);
    if (wrappedLeft.length === 0) {
      return [right.padStart(width, ' ')];
    }
    const first = wrappedLeft[0];
    const spaces = Math.max(1, width - first.length - right.length);
    const result = [first + ' '.repeat(spaces) + right];
    for (let i = 1; i < wrappedLeft.length; i++) {
      result.push(wrappedLeft[i]);
    }
    return result;
  }

  // Separa sufixo "[Adicionais: ...]" caso já venha embutido no nome do produto
  extractEmbeddedAdicionais(nomeProduto) {
    const match = String(nomeProduto || '').match(/^(.*?)\s*\[Adicionais:\s*(.+?)\]\s*$/i);
    if (!match) {
      return { cleanName: String(nomeProduto || '').trim(), embedded: [] };
    }
    const cleanName = match[1].trim();
    const rawList = match[2].split(',').map(s => s.trim()).filter(Boolean);
    return { cleanName, embedded: rawList };
  }

  // Tamanho base da fonte ESC/POS (controla o corpo do cupom)
  getFontCommand() {
    switch (this.config.fontSize) {
      case 'pequena':
        return Buffer.from([0x1B, 0x21, 0x01]); // Font B compacta
      case 'grande':
        return Buffer.from([0x1B, 0x21, 0x08]); // Font A Negrito
      default: // media (padrão premium)
        return Buffer.from([0x1B, 0x21, 0x00]); // Font A Normal limpa
    }
  }

  // Largura do separador baseado no papel
  getSeparator() {
    return '-'.repeat(this.getColumns());
  }

  getDoubleSeparator() {
    return '='.repeat(this.getColumns());
  }

  // Detecta impressora USB (Mac/Linux)
  detectPrinterDevice() {
    if (process.platform === 'win32') return null;

    try {
      const files = fs.readdirSync('/dev');
      const usbModem = files.find(f => f.startsWith('cu.usbmodem'));
      if (usbModem) return '/dev/' + usbModem;

      const usbSerial = files.find(f => f.startsWith('cu.usbserial'));
      if (usbSerial) return '/dev/' + usbSerial;
    } catch (e) { /* ignore */ }

    return null;
  }

  // Envia dados para impressora via USB direto (Mac/Linux)
  async printViaUSB(devicePath, buffer) {
    return new Promise((resolve, reject) => {
      const stream = fs.createWriteStream(devicePath);
      stream.on('open', () => {
        stream.write(buffer, () => {
          setTimeout(() => { stream.end(); resolve(); }, 1200);
        });
      });
      stream.on('error', reject);
    });
  }

  // Envia via CUPS lp (Mac/Linux fallback)
  async printViaLP(buffer) {
    const tmpPath = path.join(os.tmpdir(), 'cupom_' + Date.now() + '.bin');
    fs.writeFileSync(tmpPath, buffer);
    return new Promise((resolve, reject) => {
      const printerOpt = this.config.printerName
        ? '-d "' + this.config.printerName + '"'
        : '';
      exec('lp -o raw ' + printerOpt + ' "' + tmpPath + '"', (error, stdout) => {
        try { fs.unlinkSync(tmpPath); } catch (e) { }
        if (error) return reject(error);
        resolve(stdout);
      });
    });
  }

  // ============================================
  // WINDOWS RAW PRINTING (winspool.Drv)
  // ============================================
  _detectWindowsPort(printerName) {
    return new Promise((resolve) => {
      const filter = printerName
        ? "Name='" + printerName.replace(/'/g, "''") + "'"
        : "Default=TRUE";
      const cmd = 'wmic printer where "' + filter + '" get PortName /value';
      exec(cmd, { shell: 'cmd.exe', timeout: 10000 }, (err, stdout) => {
        const match = (stdout || '').match(/PortName=(\S+)/);
        resolve(match ? match[1].trim() : '');
      });
    });
  }

  _getCSharpSource() {
    const lines = [
      'using System;',
      'using System.Runtime.InteropServices;',
      'public class RawPH {',
      '    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Ansi)]',
      '    public class DOCINFOA {',
      '        [MarshalAs(UnmanagedType.LPStr)] public string pDocName;',
      '        [MarshalAs(UnmanagedType.LPStr)] public string pOutputFile;',
      '        [MarshalAs(UnmanagedType.LPStr)] public string pDataType;',
      '    }',
      '    [DllImport("winspool.Drv", EntryPoint = "OpenPrinterA", SetLastError = true, CharSet = CharSet.Ansi, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]',
      '    public static extern bool OpenPrinter([MarshalAs(UnmanagedType.LPStr)] string szPrinter, out IntPtr hPrinter, IntPtr pd);',
      '    [DllImport("winspool.Drv", EntryPoint = "ClosePrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]',
      '    public static extern bool ClosePrinter(IntPtr hPrinter);',
      '    [DllImport("winspool.Drv", EntryPoint = "StartDocPrinterA", SetLastError = true, CharSet = CharSet.Ansi, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]',
      '    public static extern bool StartDocPrinter(IntPtr hPrinter, Int32 level, [In, MarshalAs(UnmanagedType.LPStruct)] DOCINFOA di);',
      '    [DllImport("winspool.Drv", EntryPoint = "EndDocPrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]',
      '    public static extern bool EndDocPrinter(IntPtr hPrinter);',
      '    [DllImport("winspool.Drv", EntryPoint = "StartPagePrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]',
      '    public static extern bool StartPagePrinter(IntPtr hPrinter);',
      '    [DllImport("winspool.Drv", EntryPoint = "EndPagePrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]',
      '    public static extern bool EndPagePrinter(IntPtr hPrinter);',
      '    [DllImport("winspool.Drv", EntryPoint = "WritePrinter", SetLastError = true, ExactSpelling = true, CallingConvention = CallingConvention.StdCall)]',
      '    public static extern bool WritePrinter(IntPtr hPrinter, IntPtr pBytes, Int32 dwCount, out Int32 dwWritten);',
      '    public static bool SendRaw(string printerName, byte[] data) {',
      '        IntPtr pBytes = Marshal.AllocCoTaskMem(data.Length);',
      '        Marshal.Copy(data, 0, pBytes, data.Length);',
      '        bool ok = false;',
      '        IntPtr hPrn = IntPtr.Zero;',
      '        DOCINFOA di = new DOCINFOA();',
      '        di.pDocName = "ProIA RAW";',
      '        di.pDataType = "RAW";',
      '        if (OpenPrinter(printerName, out hPrn, IntPtr.Zero)) {',
      '            if (StartDocPrinter(hPrn, 1, di)) {',
      '                if (StartPagePrinter(hPrn)) {',
      '                    Int32 written = 0;',
      '                    ok = WritePrinter(hPrn, pBytes, data.Length, out written);',
      '                    EndPagePrinter(hPrn);',
      '                }',
      '                EndDocPrinter(hPrn);',
      '            }',
      '            ClosePrinter(hPrn);',
      '        }',
      '        Marshal.FreeCoTaskMem(pBytes);',
      '        return ok;',
      '    }',
      '}'
    ];
    return lines.join('\r\n');
  }

  _winPrintRawCSharp(filePath, printerName) {
    const self = this;
    return new Promise((resolve, reject) => {
      const safePath = filePath.replace(/\\/g, '\\\\').replace(/'/g, "''");
      const safePrinter = (printerName || '').replace(/'/g, "''");
      const csSrc = self._getCSharpSource();

      const ps = [
        '$ErrorActionPreference = "Stop"',
        '',
        '$cs = @"',
        csSrc,
        '"@',
        '',
        'try { Add-Type -TypeDefinition $cs } catch {',
        '  if ($_.Exception.Message -notlike "*already exists*") { throw }',
        '}',
        '',
        "$data = [System.IO.File]::ReadAllBytes('" + safePath + "')",
        '',
        "$pn = '" + safePrinter + "'",
        'if ([string]::IsNullOrWhiteSpace($pn)) {',
        '  $dp = Get-CimInstance -ClassName Win32_Printer -Filter "Default=True"',
        '  if ($dp) { $pn = $dp.Name }',
        '}',
        '',
        'if ([string]::IsNullOrWhiteSpace($pn)) {',
        '  throw "Nenhuma impressora encontrada"',
        '}',
        '',
        'Write-Host "Impressora: $pn | Bytes: $($data.Length)"',
        '$ok = [RawPH]::SendRaw($pn, $data)',
        'if (-not $ok) {',
        '  $e = [System.Runtime.InteropServices.Marshal]::GetLastWin32Error()',
        '  throw "SendRaw FALHOU - Win32 erro: $e"',
        '}',
        'Write-Host "OK"'
      ];

      const scriptContent = ps.join('\r\n');
      const scriptPath = path.join(os.tmpdir(), 'proia_raw_' + Date.now() + '.ps1');
      const bom = Buffer.from([0xEF, 0xBB, 0xBF]);
      const body = Buffer.from(scriptContent, 'utf8');
      fs.writeFileSync(scriptPath, Buffer.concat([bom, body]));

      const cmd = 'powershell.exe -NoProfile -ExecutionPolicy Bypass -File "' + scriptPath + '"';
      exec(cmd, { shell: 'cmd.exe', timeout: 30000 }, (error, stdout, stderr) => {
        console.log('[WIN-RAW] ' + (stdout || '').trim());
        if (stderr) console.log('[WIN-RAW-ERR] ' + stderr.trim());
        try { fs.unlinkSync(scriptPath); } catch (e) { }
        if (error) {
          return reject(new Error('C# RAW falhou: ' + (stderr || error.message)));
        }
        resolve();
      });
    });
  }

  _winPrintCopyPort(filePath, printerName) {
    const self = this;
    return new Promise((resolve, reject) => {
      self._detectWindowsPort(printerName).then((portName) => {
        if (!portName) return reject(new Error('Porta não encontrada'));
        console.log('[WIN-PORT] Porta: ' + portName);
        const copyCmd = 'copy /b "' + filePath + '" "\\\\.\\' + portName + '"';
        exec(copyCmd, { shell: 'cmd.exe', timeout: 15000 }, (err) => {
          if (err) return reject(new Error('COPY /B falhou: ' + err.message));
          resolve();
        });
      });
    });
  }

  async printViaWindows(buffer) {
    console.log('[WIN-PRINT] Enviando ' + buffer.length + ' bytes');
    const tmpPath = path.join(os.tmpdir(), 'cupom_' + Date.now() + '.bin');
    fs.writeFileSync(tmpPath, buffer);
    const printerName = this.config.printerName || '';
    const errors = [];

    // Estratégia 1: C# RawPrinterHelper
    try {
      await this._winPrintRawCSharp(tmpPath, printerName);
      console.log('[WIN-PRINT] ✅ C# RAW OK!');
      try { fs.unlinkSync(tmpPath); } catch (e) { }
      return;
    } catch (e) {
      console.log('[WIN-PRINT] ❌ C# RAW falhou: ' + e.message);
      errors.push(e.message);
    }

    // Estratégia 2: COPY /B para porta
    try {
      await this._winPrintCopyPort(tmpPath, printerName);
      console.log('[WIN-PRINT] ✅ COPY /B OK!');
      try { fs.unlinkSync(tmpPath); } catch (e) { }
      return;
    } catch (e) {
      console.log('[WIN-PRINT] ❌ COPY /B falhou: ' + e.message);
      errors.push(e.message);
    }

    try { fs.unlinkSync(tmpPath); } catch (e) { }
    throw new Error('Impressão Windows falhou: ' + errors.join(' | '));
  }

  async sendToPrinter(buffer) {
    if (process.platform === 'win32') {
      await this.printViaWindows(buffer);
    } else {
      const device = this.detectPrinterDevice();
      if (device) {
        try {
          await this.printViaUSB(device, buffer);
        } catch (e) {
          console.log('⚠️ USB direto falhou, tentando via CUPS...');
          await this.printViaLP(buffer);
        }
      } else {
        await this.printViaLP(buffer);
      }
    }
  }

  // ============================================
  // MONTAGEM DO CUPOM PREMIUM (ESC/POS)
  // 3 tamanhos reais (pequena / media / grande) + entrelinha respirada
  // ============================================
  buildReceipt(compra, itens, usuario = null, isSegundaVia = false) {
    const parts = [];
    const cols = this.getColumns();
    const sep = this.getSeparator();
    const isGrande = this.config.fontSize === 'grande';
    const isPequena = this.config.fontSize === 'pequena';
    const isMedia = !isGrande && !isPequena;

    const alignLeft = Buffer.from([0x1B, 0x61, 0x00]);
    const alignCenter = Buffer.from([0x1B, 0x61, 0x01]);

    // Modos de fonte calibrados para cada tamanho
    // pequena: corpo 12x24 normal (0x00), destaque 12x24 negrito (0x08), total 12x48 negrito (0x18)
    // media:   corpo 12x24 normal/negrito com entrelinha ampla, itens 12x48 negrito (0x18), total 24x48 negrito (0x38)
    // grande:  corpo TODO em 12x48 (0x10 normal / 0x18 negrito) com entrelinha 62 dots, total 24x48 negrito (0x38)
    const bodyNormal = isGrande ? Buffer.from([0x1B, 0x21, 0x10]) : Buffer.from([0x1B, 0x21, 0x00]);
    const bodyBold   = isGrande ? Buffer.from([0x1B, 0x21, 0x18]) : Buffer.from([0x1B, 0x21, 0x08]);
    const itemTitleFont = isPequena ? Buffer.from([0x1B, 0x21, 0x08]) : Buffer.from([0x1B, 0x21, 0x18]);
    const normal1x1  = Buffer.from([0x1B, 0x21, 0x00]);
    const bold1x1    = Buffer.from([0x1B, 0x21, 0x08]);

    // Entrelinhas (ESC 3 n) bem respiradas para nunca grudar
    const lineSpaceBody = isGrande
      ? Buffer.from([0x1B, 0x33, 62]) // 48 dots altura + 14 dots respiro
      : (isMedia ? Buffer.from([0x1B, 0x33, 42]) : Buffer.from([0x1B, 0x33, 36]));
    const lineSpaceTall = Buffer.from([0x1B, 0x33, 62]); // para linhas de dupla altura (48 dots)
    const lineSpaceSep  = Buffer.from([0x1B, 0x33, 34]); // separadores limpos

    const feedSmall = () => parts.push(Buffer.from([0x1B, 0x4A, 12])); // ESC J 12 (respiro sutil entre blocos)
    const pushLine = (txt) => parts.push(Buffer.from(txt + '\n', 'ascii'));

    const pushSeparator = () => {
      feedSmall();
      parts.push(alignLeft);
      parts.push(lineSpaceSep);
      parts.push(normal1x1);
      pushLine(sep);
      parts.push(lineSpaceBody);
      feedSmall();
    };

    const pushLabelValue = (label, value) => {
      const fullText = `${label} ${this.removeAcentos(value)}`;
      const lines = this.wrapText(fullText, cols);
      lines.forEach((line, idx) => {
        if (idx === 0 && line.startsWith(label)) {
          parts.push(bodyBold);
          parts.push(Buffer.from(label, 'ascii'));
          parts.push(bodyNormal);
          pushLine(line.slice(label.length));
        } else {
          parts.push(bodyNormal);
          pushLine(line);
        }
      });
    };

    // Reset impressora + Code Page PC437 + letter-spacing 0 + entrelinha respirada
    parts.push(Buffer.from([0x1B, 0x40]));
    parts.push(Buffer.from([0x1B, 0x74, 0x00]));
    parts.push(Buffer.from([0x1B, 0x20, 0x00])); // ESC SP 0
    parts.push(lineSpaceBody);

    // --- SEGUNDA VIA CABEÇALHO ---
    if (isSegundaVia) {
      parts.push(alignCenter);
      parts.push(lineSpaceSep);
      parts.push(bold1x1);
      pushLine('*** SEGUNDA VIA ***');
      parts.push(normal1x1);
      feedSmall();
    }

    // --- CABEÇALHO PREMIUM CENTRALIZADO ---
    parts.push(alignCenter);
    const nomeLoja = !this.isVazio(this.config.nomeLoja)
      ? this.removeAcentos(this.config.nomeLoja).toUpperCase()
      : 'PROIA DELIVERY';

    parts.push(lineSpaceTall);
    if (nomeLoja.length <= Math.floor(cols / 2)) {
      parts.push(Buffer.from([0x1B, 0x21, 0x38])); // Dupla altura + dupla largura + negrito
      pushLine(nomeLoja);
    } else {
      parts.push(Buffer.from([0x1B, 0x21, 0x18])); // Dupla altura + negrito
      for (const l of this.wrapText(nomeLoja, cols)) pushLine(l);
    }

    parts.push(lineSpaceBody);
    parts.push(bodyBold);
    pushLine(`COMANDA OPERACIONAL #${compra.id}`);
    parts.push(bodyNormal);
    pushLine(this.formatDataComanda(compra.created_at));
    pushSeparator();

    // --- DADOS DO CLIENTE E ENTREGA ---
    parts.push(alignLeft);
    parts.push(lineSpaceBody);

    let clienteNome = 'Cliente';
    if (usuario && !this.isVazio(usuario.nome)) {
      clienteNome = usuario.nome;
    } else if (!this.isVazio(compra.nome_cliente)) {
      clienteNome = compra.nome_cliente;
    }

    let clienteFone = '';
    if (usuario && !this.isVazio(usuario.telefone)) {
      clienteFone = usuario.telefone;
    } else if (!this.isVazio(compra.telefone_cliente)) {
      clienteFone = compra.telefone_cliente;
    } else if (usuario && !this.isVazio(usuario.email)) {
      clienteFone = usuario.email;
    }

    const temEndereco = !this.isVazio(compra.endereco_entrega);
    const tipoPedido = !this.isVazio(compra.tipo_entrega)
      ? String(compra.tipo_entrega).toUpperCase()
      : (temEndereco ? 'DELIVERY' : 'RETIRADA / BALCAO');

    pushLabelValue('CLIENTE:', clienteNome);
    if (clienteFone) {
      pushLabelValue('FONE:', clienteFone);
    }
    pushLabelValue('TIPO:', tipoPedido);
    if (temEndereco) {
      pushLabelValue('END:', compra.endereco_entrega);
    }

    pushSeparator();

    // --- ITENS DO PEDIDO (2 COLUNAS ALINHADAS) ---
    parts.push(alignLeft);
    parts.push(lineSpaceBody);
    parts.push(bodyBold);
    pushLine('ITENS:');

    if (itens && itens.length > 0) {
      itens.forEach((item, idx) => {
        const rawNome = item.produto_nome || (item.produtos ? item.produtos.produto : 'Produto');
        const { cleanName, embedded } = this.extractEmbeddedAdicionais(rawNome);
        const temAdicionaisEstruturados = Array.isArray(item.adicionais) && item.adicionais.length > 0;
        const nomeProduto = this.removeAcentos(
          temAdicionaisEstruturados || embedded.length > 0 ? cleanName : rawNome
        );
        const qtd = item.quantidade || 1;
        const subtotalStr = this.formatBRL(item.subtotal || 0);

        // Linha principal do item
        parts.push(isPequena ? lineSpaceBody : lineSpaceTall);
        parts.push(itemTitleFont);
        for (const l of this.formatTwoColumns(`${qtd}x ${nomeProduto}`, subtotalStr, cols)) {
          pushLine(l);
        }

        // Adicionais limpos e indentados (sem duplicar!)
        parts.push(lineSpaceBody);
        parts.push(bodyNormal);
        if (temAdicionaisEstruturados) {
          item.adicionais.forEach(ad => {
            const nomeAd = this.removeAcentos(ad.nome || 'Adicional');
            const qtdAd = ad.quantidade || 1;
            const precoAd = Number(ad.preco || 0) > 0 ? ` (+${this.formatBRL(ad.preco)})` : '';
            const adLines = this.wrapText(`+ ${qtdAd}x ${nomeAd}${precoAd}`, cols - 3);
            adLines.forEach(l => pushLine('   ' + l));
          });
        } else if (embedded.length > 0) {
          embedded.forEach(adText => {
            const adLines = this.wrapText(`+ ${adText}`, cols - 3);
            adLines.forEach(l => pushLine('   ' + l));
          });
        }

        // Respiro entre itens
        if (idx < itens.length - 1) {
          feedSmall();
        }
      });
    } else {
      parts.push(bodyNormal);
      pushLine('Nenhum item informado.');
    }

    // --- OBSERVAÇÕES ---
    if (!this.isVazio(compra.observacoes)) {
      feedSmall();
      parts.push(lineSpaceBody);
      pushLabelValue('OBS:', compra.observacoes);
    }

    pushSeparator();

    // --- RESUMO FINANCEIRO (2 COLUNAS ALINHADAS À DIREITA) ---
    parts.push(alignLeft);
    parts.push(lineSpaceBody);

    if (!this.isVazio(compra.taxa_entrega) && Number(compra.taxa_entrega) > 0) {
      parts.push(bodyBold);
      for (const l of this.formatTwoColumns('TAXA ENTREGA:', this.formatBRL(compra.taxa_entrega), cols)) {
        pushLine(l);
      }
    }

    if (!this.isVazio(compra.valor_total)) {
      parts.push(lineSpaceTall);
      if (isPequena) {
        parts.push(Buffer.from([0x1B, 0x21, 0x18])); // 12x48 negrito
        for (const l of this.formatTwoColumns('TOTAL:', this.formatBRL(compra.valor_total), cols)) {
          pushLine(l);
        }
      } else {
        // media e grande: TOTAL em 24x48 (dupla largura + dupla altura + negrito) usando cols/2 para alinhar exato!
        parts.push(Buffer.from([0x1B, 0x21, 0x38]));
        for (const l of this.formatTwoColumns('TOTAL:', this.formatBRL(compra.valor_total), Math.floor(cols / 2))) {
          pushLine(l);
        }
      }
      parts.push(lineSpaceBody);
    }

    if (!this.isVazio(compra.forma_pagamento)) {
      parts.push(bodyNormal);
      for (const l of this.formatTwoColumns('PAGAMENTO:', compra.forma_pagamento, cols)) {
        pushLine(l);
      }
    }

    if (!this.isVazio(compra.troco_para) && Number(compra.troco_para) > 0) {
      parts.push(bodyNormal);
      for (const l of this.formatTwoColumns('TROCO PARA:', this.formatBRL(compra.troco_para), cols)) {
        pushLine(l);
      }
    }

    // --- SEGUNDA VIA RODAPÉ ---
    if (isSegundaVia) {
      feedSmall();
      parts.push(alignCenter);
      parts.push(lineSpaceSep);
      parts.push(bold1x1);
      pushLine('*** SEGUNDA VIA ***');
    }

    pushSeparator();

    // Linhas extras para corte
    const extraLines = parseInt(this.config.extraLines, 10) || 3;
    parts.push(Buffer.from([0x1B, 0x64, extraLines]));

    // Comando de corte de papel (guillotine) - GS V 66 0
    parts.push(Buffer.from([0x1D, 0x56, 0x42, 0x00]));

    return Buffer.concat(parts);
  }

  // ============================================
  // BUSCA COMPLETA E OTIMIZADA DE DADOS DO PEDIDO
  // ============================================
  async _fetchOrderData(pedidoId) {
    // 1. Tenta usar o RPC otimizado (retorna tudo em 1 único round-trip)
    try {
      const { data, error } = await this.supabase
        .rpc('obter_dados_impressao_pedido', { p_pedido_id: Number(pedidoId) });

      if (!error && data && data.pedido) {
        return {
          compra: data.pedido,
          itens: data.itens || [],
          usuario: data.usuario || null
        };
      }
    } catch (e) {
      console.log('⚠️ RPC obter_dados_impressao_pedido falhou, usando fallback direto:', e.message);
    }

    // 2. Fallback resiliente via queries diretas se RPC não responder
    const pedidoResult = await this.supabase
      .from('pedidos')
      .select('*')
      .eq('id', pedidoId)
      .single();

    if (pedidoResult.error || !pedidoResult.data) {
      throw new Error('Pedido #' + pedidoId + ' não encontrado: ' + (pedidoResult.error ? pedidoResult.error.message : 'sem dados'));
    }

    const compra = pedidoResult.data;
    let usuario = null;

    if (compra.usuario_id) {
      const userResult = await this.supabase
        .from('usuario')
        .select('*')
        .eq('user_id', compra.usuario_id)
        .maybeSingle();
      if (userResult.data) usuario = userResult.data;
    }

    const itensResult = await this.supabase
      .from('itens_pedido')
      .select('id, quantidade, subtotal, preco_unitario, produto_nome, produtos(produto)')
      .eq('pedido_id', pedidoId);

    const itens = itensResult.data || [];

    if (itens.length > 0) {
      const itemIds = itens.map(item => item.id);
      const adsResult = await this.supabase
        .from('itens_pedido_adicionais')
        .select('*, opcoes_adicionais(*, produtos(*))')
        .in('item_pedido_id', itemIds);

      const adicionais = adsResult.data || [];
      itens.forEach(item => {
        item.adicionais = adicionais
          .filter(ad => ad.item_pedido_id === item.id)
          .map(ad => ({
            nome: ad.opcoes_adicionais && ad.opcoes_adicionais.produtos
              ? ad.opcoes_adicionais.produtos.produto
              : 'Adicional',
            quantidade: ad.quantidade || 1,
            preco: ad.preco_cobrado !== null ? Number(ad.preco_cobrado) : 0
          }));
      });
    }

    return { compra, itens, usuario };
  }

  // ============================================
  // PROCESSAMENTO SEGURO DE UM ITEM DA FILA
  // (Bloqueio atômico + Deduplicação em memória + Impressão precisa de cópias)
  // ============================================
  async processFilaItem(filaRecord) {
    const filaId = Number(filaRecord.id);
    const pedidoId = Number(filaRecord.pedido_id);
    const empresaId = Number(this.config.empresaId);
    const origem = filaRecord.origem || 'automatico';

    // 1. DEDUPLICAÇÃO EM MEMÓRIA
    this._cleanOldMemoryCache();

    if (this.processingFilaIds.has(filaId)) {
      console.log(`🛡️ [Deduplicação] Fila #${filaId} já está sendo processada em memória. Ignorando.`);
      return;
    }

    if (this.recentlyPrintedFilaIds.has(filaId)) {
      console.log(`🛡️ [Deduplicação] Fila #${filaId} já foi impressa recentemente. Ignorando.`);
      return;
    }

    // Marca como em processamento em memória
    this.processingFilaIds.add(filaId);

    try {
      // 2. BLOQUEIO ATÔMICO NO BANCO DE DADOS (PostgreSQL Exclusive Lock)
      // Chama a função RPC claim_item_impressao para garantir que NENHUM outro processo execute ao mesmo tempo
      let claimed = false;
      try {
        const { data: claimResult, error: claimError } = await this.supabase
          .rpc('claim_item_impressao', { p_fila_id: filaId, p_empresa_id: empresaId });

        if (claimError) {
          console.warn('⚠️ Erro ao executar claim_item_impressao RPC:', claimError.message);
          // Fallback atômico direto via UPDATE com filtro rigoroso
          const { data: updateData, error: updateError } = await this.supabase
            .from('fila_impressao')
            .update({ em_processamento: true, processando_inicio: new Date().toISOString() })
            .eq('id', filaId)
            .eq('empresa_id', empresaId)
            .eq('status', 'pendente')
            .eq('em_processamento', false)
            .select();

          claimed = !updateError && updateData && updateData.length > 0;
        } else {
          claimed = Boolean(claimResult);
        }
      } catch (err) {
        console.error('❌ Falha na tentativa de bloqueio do item:', err.message);
        claimed = false;
      }

      if (!claimed) {
        console.log(`🔒 [Lock Atômico] Fila #${filaId} (Pedido #${pedidoId}) já capturada por outro processo ou já concluída. Abortando.`);
        this.processingFilaIds.delete(filaId);
        return;
      }

      console.log(`\n🖨️ [Iniciando Impressão] Fila #${filaId} | Pedido #${pedidoId} | Origem: ${origem}`);

      // 3. BUSCA DOS DADOS DO PEDIDO
      let orderData = await this._fetchOrderData(pedidoId);

      // Segurança mínima caso os itens ainda estejam sendo finalizados
      if ((!orderData.itens || orderData.itens.length === 0) && origem === 'automatico') {
        await new Promise(r => setTimeout(r, 150));
        orderData = await this._fetchOrderData(pedidoId);
      }

      const { compra, itens, usuario } = orderData;

      // 4. MONTAGEM DO BUFFER ESC/POS
      const buffer = this.buildReceipt(compra, itens, usuario, false);

      // 5. IMPRESSÃO DA QUANTIDADE EXATA DE CÓPIAS CONFIGURADAS
      const configuredCopies = Math.max(1, parseInt(this.config.copies, 10) || 1);
      console.log(`📄 Imprimindo exatamente ${configuredCopies} comanda(s) configurada(s) para o Pedido #${pedidoId}...`);

      for (let i = 0; i < configuredCopies; i++) {
        console.log(`   -> Enviando cópia ${i + 1}/${configuredCopies}...`);
        await this.sendToPrinter(buffer);
        if (i < configuredCopies - 1) {
          // Pausa controlada para permitir o corte do papel e esvaziar o buffer da impressora
          await new Promise(r => setTimeout(r, 800));
        }
      }

      // 6. ATUALIZA STATUS NO BANCO PARA 'IMPRESSO' E LIBERA LOCK
      await this.supabase
        .from('fila_impressao')
        .update({
          status: 'impresso',
          em_processamento: false,
          impresso_em: new Date().toISOString()
        })
        .eq('id', filaId);

      // Registra no cache de recém-impressos
      this.recentlyPrintedFilaIds.set(filaId, Date.now());
      this.recentlyPrintedPedidoIds.set(pedidoId, Date.now());

      const label = origem === 'reimpressao' ? '🔄 REIMPRESSO COM SUCESSO' : '✅ IMPRESSO COM SUCESSO';
      console.log(`${label} — Pedido #${pedidoId} (${configuredCopies} cópia(s))`);

      if (this.config.onPrint) this.config.onPrint(pedidoId);

    } catch (error) {
      console.error(`❌ Erro durante impressão do Pedido #${pedidoId}:`, error.message);

      // Marca erro na fila e libera processamento
      try {
        await this.supabase
          .from('fila_impressao')
          .update({
            status: 'erro',
            em_processamento: false
          })
          .eq('id', filaId);
      } catch (e) { /* ignore */ }

      if (this.config.onError) this.config.onError(error.message);

    } finally {
      // Sempre remove da lista de processamento em memória
      this.processingFilaIds.delete(filaId);
    }
  }

  // Enfileira o item na fila sequencial (FIFO) para garantir execução ordenada
  enqueueFilaItem(filaRecord) {
    if (!filaRecord || !filaRecord.id) return;
    this.queue.push(() => this.processFilaItem(filaRecord));
  }

  // ============================================
  // REIMPRESSÃO MANUAL (SEGUNDA VIA)
  // ============================================
  async reprintOrder(pedidoId, isSegundaVia = true) {
    console.log('\n🖨️ [Reimpressão Manual Solicitada] Pedido #' + pedidoId);

    return this.queue.push(async () => {
      try {
        const { compra, itens, usuario } = await this._fetchOrderData(pedidoId);
        const buffer = this.buildReceipt(compra, itens, usuario, isSegundaVia);

        // Reimpressão manual emite 1 via
        await this.sendToPrinter(buffer);

        console.log('🔄 REIMPRESSÃO CONCLUÍDA — Pedido #' + pedidoId);
        if (this.config.onPrint) this.config.onPrint(pedidoId);
        return { success: true };

      } catch (error) {
        console.error('❌ Erro na reimpressão manual do Pedido #' + pedidoId + ':', error.message);
        if (this.config.onError) this.config.onError(error.message);
        throw error;
      }
    });
  }

  // ============================================
  // TESTE DE IMPRESSÃO
  // ============================================
  async printTest() {
    return this.queue.push(async () => {
      const fakeOrder = {
        id: 'TESTE',
        nome_cliente: 'Cliente Demonstracao',
        telefone_cliente: '(11) 99999-8888',
        created_at: new Date().toISOString(),
        valor_total: 99.90,
        taxa_entrega: 5.00,
        forma_pagamento: 'Cartao de Credito',
        troco_para: null,
        endereco_entrega: 'Av. Principal, 100 - Apto 22',
        observacoes: 'Sem cebola / caprichar no molho especial'
      };

      const fakeItens = [
        {
          produto_nome: 'X-Burguer Especial',
          quantidade: 2,
          preco_unitario: 29.95,
          subtotal: 59.90,
          adicionais: [
            { nome: 'Bacon Extra', quantidade: 1, preco: 4.50 },
            { nome: 'Queijo Cheddar', quantidade: 1, preco: 3.50 }
          ]
        },
        {
          produto_nome: 'Refrigerante Lata 350ml',
          quantidade: 1,
          preco_unitario: 8.00,
          subtotal: 8.00,
          adicionais: []
        }
      ];

      const buffer = this.buildReceipt(fakeOrder, fakeItens);
      const configuredCopies = Math.max(1, parseInt(this.config.copies, 10) || 1);

      console.log(`🖨️ Enviando teste (${configuredCopies} cópia(s))...`);
      for (let i = 0; i < configuredCopies; i++) {
        await this.sendToPrinter(buffer);
        if (i < configuredCopies - 1) {
          await new Promise(r => setTimeout(r, 800));
        }
      }
      console.log('✅ Teste de impressão concluído!');
    });
  }

  // ============================================
  // GERENCIAMENTO CENTRALIZADO DE STATUS
  // ============================================
  _updateStatus(newStatus) {
    if (this._currentStatus === newStatus) return;
    this._currentStatus = newStatus;
    console.log(`[Status] Mudança de status para: ${newStatus}`);
    if (this.config.onStatusChange) {
      this.config.onStatusChange(newStatus);
    }
  }

  // Testa conexão direta com o Supabase via REST
  async _verifyConnection() {
    try {
      const { error } = await this.supabase
        .from('fila_impressao')
        .select('id')
        .limit(1);
      return !error;
    } catch (e) {
      return false;
    }
  }

  // ============================================
  // INICIALIZAÇÃO E SINCRONIZAÇÃO INTELIGENTE
  // ============================================
  async start() {
    this._stopped = false;
    this._currentStatus = null;
    this._consecutivePollErrors = 0;

    const clientOptions = {
      realtime: {
        timeout: 30000,
        params: {
          eventsPerSecond: 10
        }
      }
    };

    // Cliente principal (service_role) para queries de dados — bypassa RLS
    this.supabase = createClient(this.config.supabaseUrl, this.config.supabaseKey, clientOptions);

    // Cliente Realtime (anon key) para subscrições via WebSocket
    if (this.config.supabaseAnonKey) {
      this.supabaseRealtime = createClient(this.config.supabaseUrl, this.config.supabaseAnonKey, clientOptions);
    } else {
      this.supabaseRealtime = this.supabase;
    }

    // 1. Verificação instantânea de conexão REST (fica VERDE em < 300ms)
    const isOnline = await this._verifyConnection();
    if (isOnline) {
      this.isRunning = true;
      this._updateStatus('conectado');
    } else {
      this._updateStatus('reconectando');
    }

    // 2. Limpeza preventiva na inicialização: destrava itens que possam ter ficado órfãos de sessões anteriores
    await this._resetStuckItems();

    // 3. Conecta ao Realtime filtrado por empresa
    this._connectRealtime();

    // 4. Inicia o Polling Adaptativo
    this._startAdaptivePolling();
  }

  // Reseta itens que possam ter ficado marcados como 'em_processamento' por fechamento abrupto anterior
  async _resetStuckItems() {
    if (!this.config.empresaId) return;
    try {
      await this.supabase
        .from('fila_impressao')
        .update({ em_processamento: false })
        .eq('empresa_id', this.config.empresaId)
        .eq('status', 'pendente')
        .eq('em_processamento', true);
      console.log('🧹 Limpeza de itens órfãos concluída.');
    } catch (e) {
      console.warn('⚠️ Aviso ao limpar itens órfãos:', e.message);
    }
  }

  // ============================================
  // CONEXÃO REALTIME FILTRADA E RESILIENTE
  // ============================================
  _connectRealtime() {
    if (!this.config.empresaId) return;

    if (this.channel) {
      try { this.supabaseRealtime.removeChannel(this.channel); } catch (e) { }
      this.channel = null;
    }

    const empresaIdStr = String(this.config.empresaId).trim();
    const filter = 'empresa_id=eq.' + empresaIdStr;

    console.log(`📡 Conectando Realtime para Empresa #${empresaIdStr}...`);

    this.channel = this.supabaseRealtime
      .channel('fila_impressao_empresa_' + empresaIdStr)
      // Canal Broadcast direto do trigger PostgreSQL (entrega instantânea mesmo se WAL CDC oscilar)
      .on(
        'broadcast',
        { event: 'fila_pendente' },
        (msg) => {
          const rec = msg && msg.payload;
          if (rec && rec.status === 'pendente') {
            this._handleIncomingRecord(rec, 'realtime_broadcast');
          }
        }
      )
      // Escuta novos pedidos inseridos via WAL CDC
      .on(
        'postgres_changes',
        { event: 'INSERT', schema: 'public', table: 'fila_impressao', filter: filter },
        (payload) => {
          if (payload.new && payload.new.status === 'pendente') {
            this._handleIncomingRecord(payload.new, 'realtime_insert');
          }
        }
      )
      // Escuta atualizações de pedidos que voltaram para pendente
      .on(
        'postgres_changes',
        { event: 'UPDATE', schema: 'public', table: 'fila_impressao', filter: filter },
        (payload) => {
          if (payload.new && payload.new.status === 'pendente') {
            this._handleIncomingRecord(payload.new, 'realtime_update');
          }
        }
      )
      .subscribe((status, err) => {
        console.log(`📡 Realtime status: ${status}` + (err ? ' | Detalhes: ' + err.message : ''));
        this.realtimeStatus = status;

        if (status === 'SUBSCRIBED') {
          console.log(`✅ Conectado ao Supabase Realtime da Empresa #${empresaIdStr}!`);
          this.isRunning = true;
          this._reconnectAttempts = 0;
          this._updateStatus('conectado');

          // Polling de segurança a cada 15s (WebSocket broadcast + postgres_changes entregam em <1s)
          this._adjustPollingInterval(15000);

          // Verifica pendentes iniciais imediatamente
          this._processPendingQueueSafe();

        } else if (status === 'CHANNEL_ERROR' || status === 'TIMED_OUT') {
          console.log('ℹ️ Realtime WebSocket em contingência/espera. Polling REST rápido (5s) ativo.');
          this.isRunning = true;
          // IMPORTANTE: NÃO marca 'reconectando' aqui! O REST polling mantém o sistema 100% ativo e verde.
          this._adjustPollingInterval(5000);
          this._scheduleReconnect();

        } else if (status === 'CLOSED') {
          console.log('🔌 Canal Realtime fechado.');
          if (!this._stopped) {
            this._adjustPollingInterval(5000);
            this._scheduleReconnect();
          }
        }
      });
  }

  // Validador de segurança para qualquer registro recebido
  _handleIncomingRecord(record, source) {
    if (!record || !record.id || !record.pedido_id) return;

    // Defesa em profundidade: rejeita registros que não pertençam à empresa configurada
    if (String(record.empresa_id) !== String(this.config.empresaId)) {
      return;
    }

    console.log(`🚨 NOVO EVENTO (${source}) -> Fila #${record.id} | Pedido #${record.pedido_id}`);
    this.enqueueFilaItem(record);
  }

  // Acorda imediatamente após suspensão do SO ou reconexão de rede
  forceSyncAndReconnect() {
    if (this._stopped || !this.config.empresaId) return;
    console.log('⚡ Wake-up detectado: sincronizando fila e verificando WebSocket...');
    this._processPendingQueueSafe();
    if (!this.channel || this.channel.state !== 'joined') {
      this._connectRealtime();
    }
  }

  // ============================================
  // POLLING ADAPTATIVO INTELIGENTE (SEM TRAVAMENTO)
  // ============================================
  _startAdaptivePolling() {
    this._processPendingQueueSafe();
    this._adjustPollingInterval(5000);
  }

  _adjustPollingInterval(ms) {
    if (this._pollingTimer) {
      clearInterval(this._pollingTimer);
    }
    this._pollingTimer = setInterval(() => {
      if (!this._stopped) {
        if ((!this.channel || this.channel.state !== 'joined') && !this._reconnectTimer) {
          this._connectRealtime();
        }
        this._processPendingQueueSafe();
      }
    }, ms);
  }

  // Processamento seguro da fila com trava de reentrância
  async _processPendingQueueSafe() {
    if (this._isPolling || this._stopped || !this.config.empresaId) return;
    this._isPolling = true;

    try {
      const { data: pendentes, error } = await this.supabase
        .from('fila_impressao')
        .select('id, pedido_id, empresa_id, status, origem, tentativas')
        .eq('empresa_id', this.config.empresaId)
        .eq('status', 'pendente')
        .eq('em_processamento', false)
        .order('id', { ascending: true })
        .limit(5);

      if (error) {
        console.warn('⚠️ Polling: Erro na leitura de pendentes:', error.message);
        if (this.realtimeStatus !== 'SUBSCRIBED') {
          this._consecutivePollErrors = (this._consecutivePollErrors || 0) + 1;
          if (this._consecutivePollErrors >= 3) {
            this._updateStatus('reconectando');
          }
        }
        return;
      }

      // Sucesso total no banco de dados! Garante que o status fique verde
      this._consecutivePollErrors = 0;
      this.isRunning = true;
      this._updateStatus('conectado');

      if (pendentes && pendentes.length > 0) {
        console.log(`📋 Polling encontrou ${pendentes.length} pedido(s) pendente(s). Enfileirando...`);
        for (const item of pendentes) {
          this.enqueueFilaItem(item);
        }
      }
    } catch (e) {
      console.warn('⚠️ Polling: Falha de conexão transitória:', e.message);
      if (this.realtimeStatus !== 'SUBSCRIBED') {
        this._consecutivePollErrors = (this._consecutivePollErrors || 0) + 1;
        if (this._consecutivePollErrors >= 3) {
          this._updateStatus('reconectando');
        }
      }
    } finally {
      this._isPolling = false;
    }
  }

  // Reconexão suave com backoff exponencial
  _scheduleReconnect() {
    if (this._stopped || this._reconnectTimer) return;

    this._reconnectAttempts = (this._reconnectAttempts || 0) + 1;
    const delay = Math.min(5000 * Math.pow(1.5, this._reconnectAttempts - 1), 60000);

    console.log(`🔄 Agendando tentativa Realtime em ${(delay / 1000).toFixed(0)}s (tentativa #${this._reconnectAttempts})...`);

    this._reconnectTimer = setTimeout(() => {
      this._reconnectTimer = null;
      if (!this._stopped) {
        this._connectRealtime();
      }
    }, delay);
  }

  // ============================================
  // ENCERRAMENTO SEGURO DO SERVIÇO
  // ============================================
  stop() {
    this._stopped = true;

    if (this._reconnectTimer) {
      clearTimeout(this._reconnectTimer);
      this._reconnectTimer = null;
    }

    if (this._pollingTimer) {
      clearInterval(this._pollingTimer);
      this._pollingTimer = null;
    }

    if (this.channel) {
      try { this.supabaseRealtime.removeChannel(this.channel); } catch (e) { }
      this.channel = null;
    }

    this.isRunning = false;
    if (this.config.onStatusChange) this.config.onStatusChange('desconectado');
    console.log('🛑 PrinterService encerrado com sucesso.');
  }
}

module.exports = PrinterService;
