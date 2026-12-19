const { app, BrowserWindow, Menu, shell, dialog, session } = require('electron');
const path = require('path');

const APP_URL = 'https://gestao.proia.com.br/';
const ALLOWED_HOSTS = new Set(['gestao.proia.com.br']);

let mainWindow = null;

// Garante apenas 1 instância aberta
const gotLock = app.requestSingleInstanceLock();
if (!gotLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (mainWindow) {
      if (mainWindow.isMinimized()) mainWindow.restore();
      mainWindow.focus();
    }
  });
}

function isInternalUrl(urlStr) {
  try {
    const parsed = new URL(urlStr);
    if (parsed.protocol === 'file:') return true;
    return ALLOWED_HOSTS.has(parsed.hostname);
  } catch {
    return false;
  }
}

function createMenu() {
  const isMac = process.platform === 'darwin';
  const template = [
    ...(isMac
      ? [{
          label: app.name,
          submenu: [
            { role: 'about', label: 'Sobre o ProIA Gestão' },
            { type: 'separator' },
            { role: 'hide', label: 'Ocultar' },
            { role: 'hideOthers', label: 'Ocultar Outros' },
            { role: 'unhide', label: 'Mostrar Todos' },
            { type: 'separator' },
            { role: 'quit', label: 'Sair' }
          ]
        }]
      : []),
    {
      label: 'Navegação',
      submenu: [
        {
          label: 'Página Inicial (Gestão)',
          accelerator: 'CmdOrCtrl+H',
          click: () => mainWindow && mainWindow.loadURL(APP_URL)
        },
        {
          label: 'Recarregar (Buscar Atualizações)',
          accelerator: 'CmdOrCtrl+R',
          click: () => mainWindow && mainWindow.webContents.reloadIgnoringCache()
        },
        {
          label: 'Limpar Cache e Recarregar',
          click: async () => {
            if (!mainWindow) return;
            await mainWindow.webContents.session.clearCache();
            mainWindow.loadURL(APP_URL);
          }
        },
        { type: 'separator' },
        { role: 'togglefullscreen', label: 'Tela Cheia' },
        { role: 'resetZoom', label: 'Zoom Padrão (100%)' },
        { role: 'zoomIn', label: 'Aumentar Zoom' },
        { role: 'zoomOut', label: 'Diminuir Zoom' }
      ]
    },
    {
      label: 'Editar',
      submenu: [
        { role: 'undo', label: 'Desfazer' },
        { role: 'redo', label: 'Refazer' },
        { type: 'separator' },
        { role: 'cut', label: 'Recortar' },
        { role: 'copy', label: 'Copiar' },
        { role: 'paste', label: 'Colar' },
        { role: 'selectAll', label: 'Selecionar Tudo' }
      ]
    }
  ];

  Menu.setApplicationMenu(Menu.buildFromTemplate(template));
}

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1366,
    height: 860,
    minWidth: 960,
    minHeight: 620,
    title: 'ProIA Gestão',
    backgroundColor: '#f8fafc',
    icon: path.join(__dirname, 'assets', 'icon.png'),
    webPreferences: {
      partition: 'persist:proia-gestao',
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      spellcheck: true
    },
    show: false
  });

  // Limpa apenas cache HTTP (mantém localStorage/cookies de login) para sempre carregar versão web mais recente
  mainWindow.webContents.session.clearCache().finally(() => {
    mainWindow.loadURL(APP_URL);
  });

  mainWindow.once('ready-to-show', () => {
    mainWindow.maximize();
    mainWindow.show();
  });

  // Links externos (WhatsApp, Maps, downloads de instaladores no GitHub, etc.) abrem no navegador do SO
  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    if (isInternalUrl(url)) {
      return { action: 'allow' };
    }
    shell.openExternal(url);
    return { action: 'deny' };
  });

  mainWindow.webContents.on('will-navigate', (event, url) => {
    if (!isInternalUrl(url)) {
      event.preventDefault();
      shell.openExternal(url);
    }
  });

  // Tratamento de erro de conexão (offline)
  mainWindow.webContents.on('did-fail-load', (event, errorCode, errorDescription, validatedURL, isMainFrame) => {
    if (!isMainFrame) return;
    // Ignora cancelamento intencional (-3)
    if (errorCode === -3) return;
    mainWindow.loadFile(path.join(__dirname, 'offline.html'));
  });

  mainWindow.on('closed', () => {
    mainWindow = null;
  });
}

app.whenReady().then(() => {
  app.setName('ProIA Gestão');

  if (process.platform === 'darwin' && app.dock) {
    try {
      app.dock.setIcon(path.join(__dirname, 'assets', 'icon.png'));
    } catch (_) {}
  }

  createMenu();
  createWindow();

  app.on('activate', () => {
    if (BrowserWindow.getAllWindows().length === 0) {
      createWindow();
    }
  });
});

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') {
    app.quit();
  }
});
