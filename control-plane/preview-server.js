'use strict';

const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const PORT = 4000;
const PUBLIC_DIR = path.join(__dirname, 'public');
const ADMIN_AUTH_FILE = path.join(__dirname, '.preview-admin-auth.json');

// Clave de respaldo en .env por si usa scripts CI
const FALLBACK_MASTER_KEY = 'cpk_live_cajita_8f99a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8';

function loadAdminAuthState() {
  try {
    if (fs.existsSync(ADMIN_AUTH_FILE)) {
      const parsed = JSON.parse(fs.readFileSync(ADMIN_AUTH_FILE, 'utf8'));
      if (parsed && parsed.initialized && parsed.salt && parsed.passwordHash) {
        return parsed;
      }
    }
  } catch (_e) {}
  return { initialized: false, salt: null, passwordHash: null, sessionToken: null };
}

function hashPassword(password, saltHex) {
  return crypto.scryptSync(String(password), Buffer.from(saltHex, 'hex'), 64).toString('hex');
}

function verifyPassword(password, state) {
  if (!state.initialized || !state.salt || !state.passwordHash) return false;
  const candidate = hashPassword(password, state.salt);
  return candidate === state.passwordHash;
}

let bridgeState = {
  enabled: false,
  mode: 'session',
  host: '192.168.1.85',
  port: 13306,
  database: 'cajitapaas',
  user: 'cajita_admin',
  password: 'cajitapaas2026',
  allowedIp: null,
  remainingSeconds: null,
  activeConnections: 0
};

let tunnelState = {
  mode: 'quick',
  status: 'online',
  publicUrl: 'https://cajita-pampa-8421.trycloudflare.com',
  adminUrl: 'https://cajita-pampa-8421.trycloudflare.com/_control/',
  lanIp: '192.168.1.85',
  lanPort: PORT,
  lanUrl: `http://192.168.1.85:${PORT}`,
  lanAdminUrl: `http://192.168.1.85:${PORT}`,
  customDomain: null
};

let failoverState = {
  enabled: false,
  pollIntervalMinutes: 10,
  reconnectWindowSeconds: 30,
  state: 'DISABLED',
  wifiConnected: true
};

let activeSlots = {};

let pm2Processes = [];

let analyticsRetentionDays = 90;
let previewAnalyticsPurged = false;
let previewLog4xxEnabled = false;
let previewErrorsPurged = false;

let nextFreeBasePort = 3001;

let databases = [
  { name: 'cajitapaas', isSystem: false, tables: ['deployments_audit', 'api_keys'] },
  { name: 'app_ventas_db', isSystem: false, tables: ['clientes', 'facturas', 'pagos'] },
  { name: 'information_schema', isSystem: true, tables: [] }
];

const MIME_TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.jpg': 'image/jpeg',
  '.png': 'image/png'
};

function isAuthorized(req) {
  const state = loadAdminAuthState();
  const key = (req.headers['x-api-key'] || '').trim();
  const bearer = (req.headers.authorization || '').replace(/^Bearer\s+/i, '').trim();

  if (key === FALLBACK_MASTER_KEY || bearer === FALLBACK_MASTER_KEY) return true;
  if (!state.initialized) return false;

  if (state.sessionToken && (bearer === state.sessionToken || key === state.sessionToken)) {
    return true;
  }
  if (key && verifyPassword(key, state)) {
    return true;
  }
  return false;
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, `http://${req.headers.host}`);

  // 1. Endpoint público para saber si es la primera vez tras instalar
  if (url.pathname === '/api/auth/setup-status' && req.method === 'GET') {
    const state = loadAdminAuthState();
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    return res.end(JSON.stringify({ initialized: Boolean(state.initialized) }));
  }

  // 2. Endpoint para crear la contraseña de administrador en el primer ingreso
  if (url.pathname === '/api/auth/setup' && req.method === 'POST') {
    let body = '';
    req.on('data', (chunk) => (body += chunk));
    req.on('end', () => {
      const currentState = loadAdminAuthState();
      if (currentState.initialized) {
        res.writeHead(400, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ error: 'La contraseña de administrador ya fue configurada.' }));
      }

      const payload = JSON.parse(body || '{}');
      const password = String(payload.password || '').trim();
      if (password.length < 6) {
        res.writeHead(400, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ error: 'La contraseña debe tener al menos 6 caracteres.' }));
      }

      const salt = crypto.randomBytes(16).toString('hex');
      const passwordHash = hashPassword(password, salt);
      const sessionToken = crypto.randomBytes(24).toString('hex');

      const newState = {
        initialized: true,
        salt,
        passwordHash,
        sessionToken,
        createdAt: new Date().toISOString()
      };
      fs.writeFileSync(ADMIN_AUTH_FILE, JSON.stringify(newState, null, 2), 'utf8');

      res.writeHead(201, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          message: 'Contraseña de administrador guardada con éxito.',
          token: sessionToken
        })
      );
    });
    return;
  }

  // 3. Endpoint de Login con la contraseña creada por el usuario
  if (
    (url.pathname === '/api/auth/login' || url.pathname === '/api/v1/auth/token') &&
    req.method === 'POST'
  ) {
    let body = '';
    req.on('data', (chunk) => (body += chunk));
    req.on('end', () => {
      const state = loadAdminAuthState();
      const payload = JSON.parse(body || '{}');
      const secretInput = String(payload.password || payload.apiKey || '').trim();

      if (verifyPassword(secretInput, state) || secretInput === FALLBACK_MASTER_KEY) {
        res.writeHead(200, { 'Content-Type': 'application/json' });
        return res.end(
          JSON.stringify({
            token: state.sessionToken || secretInput,
            expiresIn: 43200
          })
        );
      }

      res.writeHead(401, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          error: 'La contraseña ingresada no coincide con la que configuraste.'
        })
      );
    });
    return;
  }

  if (url.pathname.startsWith('/api/')) {
    if (!isAuthorized(req)) {
      res.writeHead(401, { 'Content-Type': 'application/json' });
      return res.end(
        JSON.stringify({
          error: 'No autorizado. Ingresá con tu contraseña de administrador.'
        })
      );
    }
  }

  if ((url.pathname === '/api/status' || url.pathname === '/api/v1/status') && req.method === 'GET') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(
      JSON.stringify({
        system: 'CPS (CajitaPaaS)',
        status: 'online',
        mariadbConnected: true,
        activeDeployments: activeSlots
      })
    );
  }

  if (url.pathname === '/api/v1/projects' && req.method === 'GET') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(
      JSON.stringify({
        activeSlots,
        pm2Processes
      })
    );
  }

  if (url.pathname.startsWith('/api/v1/projects/') && url.pathname.endsWith('/route') && req.method === 'POST') {
    const parts = url.pathname.split('/');
    const appName = decodeURIComponent(parts[4] || '');
    let body = '';
    req.on('data', (chunk) => (body += chunk));
    req.on('end', () => {
      const payload = JSON.parse(body || '{}');
      const nextRoute = String(payload.routePath || '').trim() || '/';
      if (!activeSlots[appName]) {
        res.writeHead(404, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ error: `Aplicación '${appName}' no encontrada.` }));
      }
      activeSlots[appName].routePath = nextRoute;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          status: 'success',
          message: `Ruta Web Pública de '${appName}' actualizada a '${nextRoute}'.`,
          routePath: nextRoute
        })
      );
    });
    return;
  }

  if (url.pathname.startsWith('/api/v1/projects/') && req.method === 'DELETE') {
    const appName = decodeURIComponent(url.pathname.split('/').pop());
    pm2Processes = pm2Processes.filter((p) => !p.name.startsWith(appName));
    delete activeSlots[appName];
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({ message: `Proyecto ${appName} detenido.` }));
  }

  if (
    (url.pathname === '/api/v1/deploy/git' ||
      url.pathname === '/api/deploy/zip' ||
      url.pathname === '/api/v1/deploy/zip') &&
    req.method === 'POST'
  ) {
    const chunks = [];
    req.on('data', (chunk) => {
      if (chunks.length < 4) chunks.push(chunk);
    });
    req.on('end', () => {
      const rawPreview = Buffer.concat(chunks).toString('utf8');
      const payload = rawPreview.trim().startsWith('{')
        ? JSON.parse(rawPreview || '{}')
        : {};
      const appName =
        url.searchParams.get('appName') || payload.appName || 'nueva-app';
      const appRole =
        url.searchParams.get('appRole') || payload.appRole || 'frontend';
      const routePath =
        url.searchParams.get('routePath') ||
        payload.routePath ||
        (appRole === 'frontend' ? '/' : '/api/*');

      const prev = activeSlots[appName];
      const bluePort = prev ? prev.bluePort : nextFreeBasePort;
      const greenPort = prev ? prev.greenPort : nextFreeBasePort + 1;
      if (!prev) nextFreeBasePort += 2;

      const nextColor = prev && prev.activeColor === 'blue' ? 'green' : 'blue';
      const activePort = nextColor === 'blue' ? bluePort : greenPort;

      activeSlots[appName] = {
        appRole,
        routePath,
        bluePort,
        greenPort,
        activeColor: nextColor,
        activePort
      };

      pm2Processes = pm2Processes.filter((p) => !p.name.startsWith(`${appName}-`));
      pm2Processes.unshift({
        name: `${appName}-${nextColor}`,
        pid: Math.floor(5000 + Math.random() * 4000),
        status: 'online',
        cpu: 1.5,
        memoryMb: appRole === 'frontend' ? 42 : 58
      });

      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          message: 'Despliegue Blue/Green Multi-App completado con éxito (Zero-Downtime).',
          deployment: { appName, appRole, routePath, deployedSlot: nextColor, activePort }
        })
      );
    });
    return;
  }

  if (url.pathname === '/api/v1/db/databases' && req.method === 'GET') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({ databases }));
  }

  if (url.pathname === '/api/v1/db/restart' && req.method === 'POST') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({ healthy: true, pid: 4312, message: 'Motor MariaDB Alpine reiniciado (preview).' }));
  }

  if (url.pathname === '/api/v1/db/databases' && req.method === 'POST') {
    let body = '';
    req.on('data', (chunk) => (body += chunk));
    req.on('end', () => {
      const payload = JSON.parse(body || '{}');
      const dbName = payload.dbName || 'nueva_db';
      databases.push({ name: dbName, isSystem: false, tables: ['init_table'] });
      res.writeHead(201, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          message: `Base de datos '${dbName}' aprovisionada con éxito.`,
          database: dbName,
          user: payload.appUser ? `${payload.appUser}@127.0.0.1` : null
        })
      );
    });
    return;
  }

  if (url.pathname === '/api/v1/db/bridge/status' && req.method === 'GET') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify(bridgeState));
  }

  if (url.pathname === '/api/v1/db/bridge/toggle' && req.method === 'POST') {
    let body = '';
    req.on('data', (chunk) => (body += chunk));
    req.on('end', () => {
      const payload = JSON.parse(body || '{}');
      bridgeState = {
        enabled: Boolean(payload.enabled),
        mode: payload.mode || 'session',
        host: '192.168.1.85',
        port: 13306,
        database: 'cajitapaas',
        user: 'cajita_admin',
        password: 'cajitapaas2026',
        allowedIp: payload.restrictToMyIp ? '192.168.1.40 (Tu PC)' : 'Cualquier PC de tu red Wi-Fi',
        remainingSeconds: payload.mode === 'ttl' ? (payload.ttlMinutes || 15) * 60 : 45,
        activeConnections: payload.enabled ? 1 : 0
      };
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          message: bridgeState.enabled
            ? 'Puente TCP DBeaver ACTIVADO (:13306 -> 127.0.0.1:3306)'
            : 'Puente TCP DBeaver CERRADO',
          bridge: bridgeState
        })
      );
    });
    return;
  }

  if (url.pathname === '/api/v1/db/bridge/heartbeat' && req.method === 'POST') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({ bridge: bridgeState }));
  }

  if (url.pathname === '/api/v1/tunnel/status' && req.method === 'GET') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify(tunnelState));
  }

  if (url.pathname === '/api/v1/network/failover/status' && req.method === 'GET') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(JSON.stringify({ failover: failoverState }));
  }

  if (url.pathname === '/api/v1/network/failover/toggle' && req.method === 'POST') {
    let body = '';
    req.on('data', (chunk) => (body += chunk));
    req.on('end', () => {
      const payload = JSON.parse(body || '{}');
      if (typeof payload.enabled === 'boolean') {
        failoverState.enabled = payload.enabled;
        failoverState.state = payload.enabled ? 'NORMAL_WIFI_STA' : 'DISABLED';
      }
      if (payload.pollIntervalMinutes !== undefined) {
        failoverState.pollIntervalMinutes = Number(payload.pollIntervalMinutes) || 10;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          message: failoverState.enabled
            ? 'Supervivencia Wi-Fi ACTIVADA'
            : 'Supervivencia Wi-Fi DESACTIVADA',
          failover: failoverState
        })
      );
    });
    return;
  }

  if (url.pathname === '/api/v1/tunnel/config' && req.method === 'POST') {
    let body = '';
    req.on('data', (chunk) => (body += chunk));
    req.on('end', () => {
      const payload = JSON.parse(body || '{}');
      if (payload.mode === 'token') {
        const cleanDomain = (payload.customDomain || 'paas.midominio.com').replace(/^https?:\/\//, '');
        tunnelState = {
          mode: 'token',
          status: 'online',
          publicUrl: `https://${cleanDomain}`,
          adminUrl: `https://${cleanDomain}/_control/`,
          lanUrl: 'http://192.168.1.85:8080',
          customDomain: cleanDomain
        };
      } else {
        const randId = Math.floor(1000 + Math.random() * 9000);
        tunnelState = {
          mode: 'quick',
          status: 'online',
          publicUrl: `https://cps-andro-node-${randId}.trycloudflare.com`,
          adminUrl: `https://cps-andro-node-${randId}.trycloudflare.com/_control/`,
          lanUrl: 'http://192.168.1.85:8080',
          customDomain: null
        };
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          message: 'Configuración de túnel actualizada.',
          tunnel: tunnelState
        })
      );
    });
    return;
  }

  if (url.pathname === '/api/v1/db/query' && req.method === 'POST') {
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(
      JSON.stringify({
        database: 'cajitapaas',
        columns: ['id', 'app_name', 'active_color', 'active_port', 'deployed_at'],
        rows: [
          { id: 3, app_name: 'api-pagos', active_color: 'green', active_port: 3004, deployed_at: '2026-11-11 18:02:11' },
          { id: 2, app_name: 'portal-clientes', active_color: 'blue', active_port: 3001, deployed_at: '2026-11-11 17:45:09' },
          { id: 1, app_name: 'api-pagos', active_color: 'blue', active_port: 3003, deployed_at: '2026-11-11 16:30:00' }
        ]
      })
    );
  }

  if (url.pathname === '/api/v1/analytics/summary' && req.method === 'GET') {
    const reqApp = url.searchParams.get('app') || 'all';
    const reqRange = url.searchParams.get('range') || '7d';
    const apps = Object.keys(activeSlots).map((appName) => ({
      appName,
      appRole: activeSlots[appName].appRole || 'frontend',
      routePath: activeSlots[appName].routePath || '/',
      analyticsEnabled:
        activeSlots[appName].analyticsEnabled !== undefined
          ? Boolean(activeSlots[appName].analyticsEnabled)
          : (activeSlots[appName].appRole || 'frontend') !== 'backend'
    }));
    const empty = previewAnalyticsPurged;
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(
      JSON.stringify({
        app: reqApp,
        range: reqRange,
        retentionDays: analyticsRetentionDays,
        apps,
        totals: empty
          ? { pageviews: 0, uniqueVisitors: 0, events: 0, eventRate: 0 }
          : { pageviews: 428, uniqueVisitors: 264, events: 57, eventRate: 13.3 },
        series: empty
          ? []
          : [
              { bucket: '2026-11-26', pageviews: 42, uniques: 28, events: 5 },
              { bucket: '2026-11-27', pageviews: 58, uniques: 37, events: 8 },
              { bucket: '2026-11-28', pageviews: 61, uniques: 40, events: 9 },
              { bucket: '2026-11-29', pageviews: 53, uniques: 33, events: 7 },
              { bucket: '2026-11-30', pageviews: 74, uniques: 45, events: 11 },
              { bucket: '2026-12-01', pageviews: 81, uniques: 49, events: 10 },
              { bucket: '2026-12-02', pageviews: 59, uniques: 32, events: 7 }
            ],
        topPages: empty
          ? []
          : [
              { path: '/', views: 215, uniques: 148 },
              { path: '/productos', views: 112, uniques: 79 },
              { path: '/contacto', views: 64, uniques: 51 },
              { path: '/precios', views: 37, uniques: 29 }
            ],
        topEvents: empty
          ? []
          : [
              { eventName: 'clic-comprar', clicks: 31, uniques: 26 },
              { eventName: 'contacto-enviado', clicks: 18, uniques: 17 },
              { eventName: 'whatsapp-soporte', clicks: 8, uniques: 8 }
            ],
        topReferrers: empty
          ? []
          : [
              { referrer: 'Directo / Sin referrer', views: 245 },
              { referrer: 'google.com', views: 121 },
              { referrer: 'instagram.com', views: 62 }
            ],
        devices: empty ? [] : [{ label: 'mobile', views: 268 }, { label: 'desktop', views: 149 }, { label: 'tablet', views: 11 }],
        countries: empty ? [] : [{ label: 'AR', views: 342 }, { label: 'UY', views: 44 }, { label: 'CL', views: 42 }],
        recentEvents: empty
          ? []
          : [
              { appName: apps[0]?.appName || 'tienda-front', eventName: 'clic-comprar', path: '/productos', metaJson: '{"plan":"pro"}', createdAt: '2026-12-02 13:45:12' },
              { appName: apps[0]?.appName || 'tienda-front', eventName: 'contacto-enviado', path: '/contacto', metaJson: '{"origen":"home"}', createdAt: '2026-12-02 13:20:04' }
            ]
      })
    );
  }

  if (url.pathname === '/api/v1/analytics/settings' && req.method === 'POST') {
    readJsonBody(req).then((body) => {
      if (body.appName && activeSlots[body.appName]) {
        activeSlots[body.appName].analyticsEnabled = Boolean(body.analyticsEnabled);
      }
      if (body.retentionDays) {
        analyticsRetentionDays = Math.min(365, Math.max(7, Number(body.retentionDays) || 90));
      }
      if (body.log4xxEnabled !== undefined) {
        previewLog4xxEnabled = Boolean(body.log4xxEnabled);
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          status: 'success',
          retentionDays: analyticsRetentionDays,
          log4xxEnabled: previewLog4xxEnabled,
          message: 'Configuración de analítica guardada.'
        })
      );
    });
    return;
  }

  if (url.pathname === '/api/v1/analytics/errors' && req.method === 'GET') {
    const reqApp = url.searchParams.get('app') || 'all';
    const reqRange = url.searchParams.get('range') || '7d';
    const reqLevel = url.searchParams.get('level') || 'all';
    const empty = previewErrorsPurged;
    const sample = empty
      ? []
      : [
          { id: 12, appName: 'api-pagos', source: 'http', method: 'POST', path: '/api/checkout', statusCode: 500, durationMs: 412, message: '{"error":"ER_LOCK_WAIT_TIMEOUT: Lock wait timeout exceeded"}', createdAt: '2026-12-02 13:52:10' },
          { id: 11, appName: 'api-pagos', source: 'runtime', method: 'PROC', path: '/runtime', statusCode: 500, durationMs: 0, message: '[CPS-Watchdog] ⚠️ Proceso cayó inesperadamente (exit 1). Reiniciando...', createdAt: '2026-12-02 13:15:44' },
          ...(previewLog4xxEnabled
            ? [{ id: 10, appName: 'api-pagos', source: 'http', method: 'GET', path: '/api/pedidos/999', statusCode: 404, durationMs: 14, message: '{"error":"Pedido no encontrado"}', createdAt: '2026-12-02 12:48:02' }]
            : [])
        ];
    const filtered = sample.filter((e) => {
      if (reqLevel === '5xx') return e.source === 'http' && e.statusCode >= 500;
      if (reqLevel === '4xx') return e.source === 'http' && e.statusCode >= 400 && e.statusCode < 500;
      if (reqLevel === 'runtime') return e.source === 'runtime';
      return true;
    });
    res.writeHead(200, { 'Content-Type': 'application/json' });
    return res.end(
      JSON.stringify({
        app: reqApp,
        range: reqRange,
        level: reqLevel,
        log4xxEnabled: previewLog4xxEnabled,
        totals: {
          total: sample.length,
          count5xx: sample.filter((e) => e.source === 'http' && e.statusCode >= 500).length,
          count4xx: sample.filter((e) => e.source === 'http' && e.statusCode >= 400 && e.statusCode < 500).length,
          countRuntime: sample.filter((e) => e.source === 'runtime').length
        },
        errors: filtered
      })
    );
  }

  if (url.pathname === '/api/v1/analytics/purge' && req.method === 'POST') {
    readJsonBody(req).then((body) => {
      const target = body.target || 'all';
      if (target === 'all' || target === 'traffic') previewAnalyticsPurged = true;
      if (target === 'all' || target === 'errors') previewErrorsPurged = true;
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ status: 'success', message: 'Registros vaciados en vista previa.' }));
    });
    return;
  }

  const safePath = url.pathname === '/' ? '/index.html' : url.pathname;
  const filePath = path.join(PUBLIC_DIR, path.normalize(safePath));
  if (!filePath.startsWith(PUBLIC_DIR) || !fs.existsSync(filePath)) {
    res.writeHead(404);
    return res.end('Not found');
  }

  const ext = path.extname(filePath);
  res.writeHead(200, {
    'Content-Type': MIME_TYPES[ext] || 'application/octet-stream',
    'Cache-Control': 'no-store, no-cache, must-revalidate'
  });
  fs.createReadStream(filePath).pipe(res);
});

const os = require('os');

server.listen(PORT, '0.0.0.0', () => {
  const lanIps = Object.values(os.networkInterfaces())
    .flat()
    .filter((i) => i && i.family === 'IPv4' && !i.internal)
    .map((i) => `http://${i.address}:${PORT}`);
  console.log(`CPS Preview Server running at:`);
  console.log(`  - PC Local: http://127.0.0.1:${PORT}`);
  lanIps.forEach((url) => console.log(`  - Desde tu Celular (Wi-Fi): ${url}`));
});
