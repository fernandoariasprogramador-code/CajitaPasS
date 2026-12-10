'use strict';

/**
 * ============================================================================
 * CAJITAPAAS (CPS) · FRONTEND MODERNO Y AMIGABLE
 * ============================================================================
 * - Compatible tanto con el servidor productivo (server.js) como con el
 *   servidor de previsualización (preview-server.js).
 * - Envía simultáneamente Authorization Bearer (JWT) y X-API-Key.
 * - Maneja sesión en localStorage/sessionStorage de forma transparente.
 * - Incluye bloqueo de pantalla en actualizaciones, confeti de éxito y
 *   pantalla naranja suave de auto-protección si un paquete falla.
 * ============================================================================
 */

const TOKEN_STORAGE_KEY = 'cps_auth_jwt_token';

let isBusyDeploying = false;
let heartbeatTimer = null;
let cachedActiveSlots = {};

// Vistas Principales
const viewLogin = document.getElementById('viewLogin');
const viewDashboard = document.getElementById('viewDashboard');
const btnLogout = document.getElementById('btnLogout');

// Elementos del Login y Onboarding (Primera Vez)
const cardFirstTimeSetup = document.getElementById('cardFirstTimeSetup');
const cardRegularLogin = document.getElementById('cardRegularLogin');
const setupForm = document.getElementById('setupForm');
const inputSetupPass = document.getElementById('inputSetupPass');
const inputSetupConfirm = document.getElementById('inputSetupConfirm');
const btnToggleSetupPass = document.getElementById('btnToggleSetupPass');
const btnSetupSubmit = document.getElementById('btnSetupSubmit');
const setupError = document.getElementById('setupError');

const loginForm = document.getElementById('loginForm');
const inputSecretKey = document.getElementById('inputSecretKey');
const btnTogglePass = document.getElementById('btnTogglePass');
const btnLoginSubmit = document.getElementById('btnLoginSubmit');
const loginError = document.getElementById('loginError');

// Elementos del Semáforo de Estado Global
const statusHero = document.getElementById('statusHero');
const statusOrb = document.getElementById('statusOrb');
const statusTitle = document.getElementById('statusTitle');
const statusSubtitle = document.getElementById('statusSubtitle');
const btnRefreshAll = document.getElementById('btnRefreshAll');

// Elementos de Subida de Apps (.ZIP y GitHub)
const zipAppName = document.getElementById('zipAppName');
const zipAppRole = document.getElementById('zipAppRole');
const zipRouteSelect = document.getElementById('zipRouteSelect');
const zipCustomRouteWrap = document.getElementById('zipCustomRouteWrap');
const zipRoutePath = document.getElementById('zipRoutePath');
const zipDbName = document.getElementById('zipDbName');
const zipDeployMode = document.getElementById('zipDeployMode');
const zipPreservePaths = document.getElementById('zipPreservePaths');
const zipFileInput = document.getElementById('zipFileInput');
const zipDropzone = document.getElementById('zipDropzone');
const zipChosenText = document.getElementById('zipChosenText');
const btnDeployZip = document.getElementById('btnDeployZip');

const gitAppName = document.getElementById('gitAppName');
const gitAppRole = document.getElementById('gitAppRole');
const gitRouteSelect = document.getElementById('gitRouteSelect');
const gitCustomRouteWrap = document.getElementById('gitCustomRouteWrap');
const gitRoutePath = document.getElementById('gitRoutePath');
const gitDbName = document.getElementById('gitDbName');
const gitDeployMode = document.getElementById('gitDeployMode');
const gitPreservePaths = document.getElementById('gitPreservePaths');
const gitRepoUrl = document.getElementById('gitRepoUrl');
const gitBranch = document.getElementById('gitBranch');
const btnDeployGit = document.getElementById('btnDeployGit');

const CUSTOM_ROUTE_OPTION = '__other__';
const PUBLIC_ROUTE_PRESET_GROUPS = [
  {
    label: '🖥️ Web / Frontend / Sistema Completo',
    options: [
      { value: '/', label: '/ — Raíz principal (Frontend / Fullstack)' },
      { value: '/app/*', label: '/app/* — Subruta Web o SPA' },
      { value: '/web/*', label: '/web/* — Portal Web secundario' },
      { value: '/panel/*', label: '/panel/* — Panel / Dashboard' },
      { value: '/admin/*', label: '/admin/* — Portal Administrativo' },
      { value: '/tienda/*', label: '/tienda/* — Tienda / Ecommerce' }
    ]
  },
  {
    label: '⚙️ Backend / API REST y Documentación',
    options: [
      { value: '/api/*', label: '/api/* — API REST estándar' },
      { value: '/api/*,/media/*,/docs/*', label: '/api/*,/media/*,/docs/* — API + Media / Imágenes + Swagger' },
      { value: '/api/*,/swagger/*', label: '/api/*,/swagger/* — API + Swagger (.NET / OpenAPI)' },
      { value: '/api/*,/media/*', label: '/api/*,/media/* — API + Imágenes / Media' },
      { value: '/api/*,/uploads/*', label: '/api/*,/uploads/* — API + Archivos Uploads' },
      { value: '/api/v1/*', label: '/api/v1/* — API Versionada v1' },
      { value: '/api/*,/health', label: '/api/*,/health — API + Healthcheck directo' }
    ]
  },
  {
    label: '🔌 Microservicios y Endpoints Específicos',
    options: [
      { value: '/auth/*', label: '/auth/* — Autenticación / Login / OAuth' },
      { value: '/graphql/*', label: '/graphql/* — API GraphQL' },
      { value: '/ws/*', label: '/ws/* — WebSockets / Tiempo real' },
      { value: '/webhook/*', label: '/webhook/* — Webhooks / Callbacks' }
    ]
  }
];

function getDefaultRouteForRole(role) {
  return role === 'backend' ? '/api/*' : '/';
}

function normalizeRoutePathInput(rawValue) {
  const trimmed = String(rawValue || '').trim();
  if (!trimmed) {
    return {
      valid: false,
      value: '',
      error: 'Ingresá al menos una ruta web válida que empiece con / (ej: / ó /api/*).'
    };
  }

  const rawTokens = trimmed.split(',').map((t) => t.trim()).filter(Boolean);
  if (rawTokens.length === 0) {
    return {
      valid: false,
      value: '',
      error: 'Ingresá al menos una ruta web válida que empiece con / (ej: / ó /api/*).'
    };
  }

  const normalized = [];
  for (const token of rawTokens) {
    let seg = token.replace(/\/{2,}/g, '/');
    if (!seg.startsWith('/')) seg = `/${seg}`;
    if (seg === '/_control' || seg.startsWith('/_control/')) {
      return {
        valid: false,
        value: '',
        error: 'La ruta /_control/* está reservada para el Panel Administrativo CPS.'
      };
    }
    if (!/^\/[a-zA-Z0-9/_*.-]*$/.test(seg)) {
      return {
        valid: false,
        value: '',
        error: `Ruta inválida ("${seg}"). Usá letras, números, "/", "-", "_", "." o "*".`
      };
    }
    if (!normalized.includes(seg)) {
      normalized.push(seg);
    }
  }

  return {
    valid: true,
    value: normalized.join(','),
    segments: normalized
  };
}

function populateRoutePresetSelect(selectEl) {
  if (!selectEl) return;
  selectEl.innerHTML = '';

  for (const group of PUBLIC_ROUTE_PRESET_GROUPS) {
    const optGroup = document.createElement('optgroup');
    optGroup.label = group.label;
    for (const item of group.options) {
      const opt = document.createElement('option');
      opt.value = item.value;
      opt.textContent = item.label;
      optGroup.appendChild(opt);
    }
    selectEl.appendChild(optGroup);
  }

  const otherOpt = document.createElement('option');
  otherOpt.value = CUSTOM_ROUTE_OPTION;
  otherOpt.textContent = '✏️ Otro (Cargar ruta personalizada o varias con coma...)';
  selectEl.appendChild(otherOpt);
}

function createRouteSelectorController({
  selectEl,
  customWrapEl,
  customInputEl,
  roleSelectEl = null,
  previewEl = null,
  defaultRoute = '/'
}) {
  if (!selectEl) {
    return {
      setValue: () => {},
      getValue: () => ({ valid: true, value: defaultRoute }),
      updatePreview: () => {}
    };
  }

  populateRoutePresetSelect(selectEl);

  const presetValues = new Set();
  for (const group of PUBLIC_ROUTE_PRESET_GROUPS) {
    for (const item of group.options) {
      presetValues.add(item.value);
    }
  }

  function updatePreview(rawStr) {
    if (!previewEl) return;
    const text = String(rawStr || '').trim() || '/';
    const parts = text.split(',').map((s) => s.trim()).filter(Boolean);
    previewEl.textContent = parts.length > 0 ? parts.join('   ·   ') : '/';
  }

  function setValue(routeStr) {
    const cleaned = String(routeStr || '').trim() || defaultRoute;
    const norm = normalizeRoutePathInput(cleaned);
    const canonical = norm.valid ? norm.value : cleaned;

    if (presetValues.has(canonical)) {
      selectEl.value = canonical;
      if (customWrapEl) customWrapEl.classList.add('hidden');
      if (customInputEl) customInputEl.value = canonical;
      updatePreview(canonical);
    } else {
      selectEl.value = CUSTOM_ROUTE_OPTION;
      if (customWrapEl) customWrapEl.classList.remove('hidden');
      if (customInputEl) customInputEl.value = canonical;
      updatePreview(canonical);
    }
  }

  function getValue({ validateCustom = false } = {}) {
    if (selectEl.value !== CUSTOM_ROUTE_OPTION) {
      return { valid: true, value: selectEl.value };
    }
    const raw = customInputEl ? customInputEl.value : '';
    const check = normalizeRoutePathInput(raw);
    if (!check.valid) {
      if (validateCustom) {
        return check;
      }
      return { valid: true, value: defaultRoute };
    }
    return check;
  }

  selectEl.addEventListener('change', () => {
    if (selectEl.value === CUSTOM_ROUTE_OPTION) {
      if (customWrapEl) customWrapEl.classList.remove('hidden');
      if (customInputEl) {
        if (!customInputEl.value.trim()) {
          customInputEl.value = roleSelectEl ? getDefaultRouteForRole(roleSelectEl.value) : defaultRoute;
        }
        customInputEl.focus();
        customInputEl.select();
        updatePreview(customInputEl.value);
      }
    } else {
      if (customWrapEl) customWrapEl.classList.add('hidden');
      if (customInputEl) customInputEl.value = selectEl.value;
      updatePreview(selectEl.value);
    }
  });

  if (customInputEl) {
    customInputEl.addEventListener('input', () => {
      updatePreview(customInputEl.value);
    });
  }

  if (roleSelectEl) {
    roleSelectEl.addEventListener('change', () => {
      setValue(getDefaultRouteForRole(roleSelectEl.value));
    });
  }

  setValue(defaultRoute);

  return { setValue, getValue, updatePreview };
}

const zipRouteCtrl = createRouteSelectorController({
  selectEl: zipRouteSelect,
  customWrapEl: zipCustomRouteWrap,
  customInputEl: zipRoutePath,
  roleSelectEl: zipAppRole,
  defaultRoute: '/'
});

const gitRouteCtrl = createRouteSelectorController({
  selectEl: gitRouteSelect,
  customWrapEl: gitCustomRouteWrap,
  customInputEl: gitRoutePath,
  roleSelectEl: gitAppRole,
  defaultRoute: '/api/*'
});

function syncDeployFormFromExistingSlot(rawName, roleEl, routeCtrl, dbEl, preserveEl) {
  const slug = formatSlug(rawName || '');
  const slot = slug ? cachedActiveSlots[slug] : null;
  if (!slot) return;
  if (roleEl && slot.appRole) roleEl.value = slot.appRole;
  if (routeCtrl && slot.routePath) routeCtrl.setValue(slot.routePath);
  if (dbEl && !dbEl.value.trim() && (slot.dbName || slot.database)) {
    dbEl.value = slot.dbName || slot.database;
  }
  if (preserveEl && !preserveEl.value.trim() && slot.preservePaths) {
    preserveEl.value = slot.preservePaths;
  }
}

if (zipAppName) {
  zipAppName.addEventListener('change', () =>
    syncDeployFormFromExistingSlot(zipAppName.value, zipAppRole, zipRouteCtrl, zipDbName, zipPreservePaths)
  );
}
if (gitAppName) {
  gitAppName.addEventListener('change', () =>
    syncDeployFormFromExistingSlot(gitAppName.value, gitAppRole, gitRouteCtrl, gitDbName, gitPreservePaths)
  );
}

const appsListContainer = document.getElementById('appsListContainer');
const btnReloadProjects = document.getElementById('btnReloadProjects');

// Elementos de Base de Datos y Modo PC (DBeaver)
const dbeaverSwitch = document.getElementById('dbeaverSwitch');
const bridgeModeSelect = document.getElementById('bridgeModeSelect');
const bridgeRestrictIp = document.getElementById('bridgeRestrictIp');
const bridgeStateTitle = document.getElementById('bridgeStateTitle');
const bridgeTimerText = document.getElementById('bridgeTimerText');
const dbeaverConnectionBox = document.getElementById('dbeaverConnectionBox');

const btnCreateDb = document.getElementById('btnCreateDb');
const btnReloadDbs = document.getElementById('btnReloadDbs');
const dbsTableBody = document.getElementById('dbsTableBody');
const btnRunSql = document.getElementById('btnRunSql');

// Modales (Actualizando / Resultado)
const modalUpdating = document.getElementById('modalUpdating');
const updatingAppLabel = document.getElementById('updatingAppLabel');

const modalResult = document.getElementById('modalResult');
const resultModalBox = document.getElementById('resultModalBox');
const resultModalIcon = document.getElementById('resultModalIcon');
const resultModalTitle = document.getElementById('resultModalTitle');
const resultModalDesc = document.getElementById('resultModalDesc');
const resultModalPill = document.getElementById('resultModalPill');
const resultModalLogWrap = document.getElementById('resultModalLogWrap');
const resultModalLogPre = document.getElementById('resultModalLogPre');
const btnCopyResultErrorLog = document.getElementById('btnCopyResultErrorLog');
const btnCloseModalResult = document.getElementById('btnCloseModalResult');
const confettiContainer = document.getElementById('confettiContainer');

// ============================================================================
// 1. GESTIÓN TRANSPARENTE DE SESIÓN (BEARER TOKEN FIRMADO)
// ============================================================================

function saveCredentials(token) {
  try {
    if (token) {
      localStorage.setItem(TOKEN_STORAGE_KEY, token);
      sessionStorage.setItem(TOKEN_STORAGE_KEY, token);
    }
    localStorage.removeItem('cps_auth_api_key');
    sessionStorage.removeItem('cps_auth_api_key');
  } catch (_e) {}
}

function getToken() {
  try {
    return (
      localStorage.getItem(TOKEN_STORAGE_KEY) ||
      sessionStorage.getItem(TOKEN_STORAGE_KEY) ||
      ''
    );
  } catch (_e) {
    return '';
  }
}

function clearToken() {
  try {
    localStorage.removeItem(TOKEN_STORAGE_KEY);
    sessionStorage.removeItem(TOKEN_STORAGE_KEY);
    localStorage.removeItem('cps_auth_api_key');
    sessionStorage.removeItem('cps_auth_api_key');
  } catch (_e) {}
}

function authHeaders(extra = {}) {
  const token = getToken();
  return {
    ...extra,
    Authorization: `Bearer ${token}`
  };
}

/**
 * Copia texto al portapapeles de forma universal:
 * - Usa Clipboard API cuando hay contexto seguro (HTTPS / localhost).
 * - Usa respaldo con textarea + document.execCommand('copy') para HTTP en IP LAN (http://192.168.x.x:4000)
 *   o WebViews Android donde navigator.clipboard no está disponible.
 */
async function copyTextToClipboard(rawText) {
  const text = String(rawText ?? '');
  if (!text) return false;

  if (navigator.clipboard && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text);
      return true;
    } catch (_e) {}
  }

  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.setAttribute('autocomplete', 'off');
    ta.setAttribute('autocorrect', 'off');
    ta.style.position = 'fixed';
    ta.style.top = '0';
    ta.style.left = '0';
    ta.style.width = '2em';
    ta.style.height = '2em';
    ta.style.padding = '0';
    ta.style.border = 'none';
    ta.style.outline = 'none';
    ta.style.boxShadow = 'none';
    ta.style.background = 'transparent';
    ta.style.opacity = '0.01';
    ta.style.zIndex = '25000';
    document.body.appendChild(ta);
    ta.focus();
    ta.select();
    ta.setSelectionRange(0, text.length);
    const copied = document.execCommand('copy');
    ta.remove();
    return Boolean(copied);
  } catch (_err) {
    return false;
  }
}

function stripJsonCommentsClient(raw) {
  let noComments = '';
  let inStr = false;
  let esc = false;
  for (let i = 0; i < raw.length; i++) {
    const c = raw[i];
    const next = i + 1 < raw.length ? raw[i + 1] : '';
    if (inStr) {
      noComments += c;
      if (esc) esc = false;
      else if (c === '\\') esc = true;
      else if (c === '"') inStr = false;
      continue;
    }
    if (c === '"') {
      inStr = true;
      noComments += c;
      continue;
    }
    if (c === '/' && next === '/') {
      i += 2;
      while (i < raw.length && raw[i] !== '\n') i++;
      i--;
      continue;
    }
    if (c === '/' && next === '*') {
      i += 2;
      while (i + 1 < raw.length && !(raw[i] === '*' && raw[i + 1] === '/')) i++;
      i++;
      continue;
    }
    noComments += c;
  }
  let res = '';
  inStr = false;
  esc = false;
  for (let i = 0; i < noComments.length; i++) {
    const c = noComments[i];
    if (inStr) {
      res += c;
      if (esc) esc = false;
      else if (c === '\\') esc = true;
      else if (c === '"') inStr = false;
      continue;
    }
    if (c === '"') {
      inStr = true;
      res += c;
      continue;
    }
    if (c === ',') {
      let j = i + 1;
      while (j < noComments.length && /\s/.test(noComments[j])) j++;
      if (j < noComments.length && (noComments[j] === '}' || noComments[j] === ']')) {
        continue;
      }
    }
    res += c;
  }
  return res;
}

function flattenJsonVarsClient(obj, prefix = '', out = []) {
  if (!obj || typeof obj !== 'object') return out;
  for (const [k, v] of Object.entries(obj)) {
    const fullKey = prefix ? `${prefix}__${k}` : k;
    if (v !== null && typeof v === 'object' && !Array.isArray(v)) {
      flattenJsonVarsClient(v, fullKey, out);
    } else if (Array.isArray(v)) {
      out.push({ key: fullKey, value: JSON.stringify(v) });
    } else if (v !== undefined && v !== null) {
      out.push({ key: fullKey, value: String(v) });
    }
  }
  return out;
}

// ============================================================================
// 2. NAVEGACIÓN ENTRE VISTAS Y PESTAÑAS
// ============================================================================

async function showLoginView(errorMsg = '') {
  stopHeartbeatLoop();
  viewDashboard.classList.add('hidden');
  btnLogout.classList.add('hidden');
  viewLogin.classList.remove('hidden');

  // Consultar al servidor si ya existe una contraseña de administrador configurada
  let isInitialized = true;
  try {
    const res = await fetch('./api/auth/setup-status');
    if (res.ok) {
      const data = await res.json();
      isInitialized = Boolean(data.initialized);
    }
  } catch (_e) {}

  if (!isInitialized) {
    clearToken();
    if (cardFirstTimeSetup) cardFirstTimeSetup.classList.remove('hidden');
    if (cardRegularLogin) cardRegularLogin.classList.add('hidden');
    if (setupError) setupError.classList.add('hidden');
    return;
  }

  if (cardFirstTimeSetup) cardFirstTimeSetup.classList.add('hidden');
  if (cardRegularLogin) cardRegularLogin.classList.remove('hidden');

  if (errorMsg) {
    loginError.textContent = errorMsg;
    loginError.classList.remove('hidden');
  } else {
    loginError.classList.add('hidden');
  }
}

function showDashboardView() {
  loginError.classList.add('hidden');
  viewLogin.classList.add('hidden');
  viewDashboard.classList.remove('hidden');
  btnLogout.classList.remove('hidden');

  syncAllData();
}

function syncAllData() {
  checkServerStatus();
  loadProjects();
  loadDatabases();
  fetchBridgeStatus();
  fetchTunnelStatus();
  fetchFailoverStatus();
  fetchExpertConfig();
  fetchResourcesSnapshot();
  fetchSystemInfoAndSecurity();
  fetchAnalyticsSummary();
  fetchApiErrors();
  updateResourcesPollTimer();
}

// Cambio de pestañas (Mis Apps vs Mis Bases de Datos vs Red vs Recursos vs Analítica)
document.querySelectorAll('.tab-btn').forEach((btn) => {
  btn.addEventListener('click', () => {
    document.querySelectorAll('.tab-btn').forEach((b) => b.classList.remove('active'));
    document.querySelectorAll('.tab-panel').forEach((p) => p.classList.remove('active'));
    btn.classList.add('active');
    document.getElementById(btn.dataset.tab).classList.add('active');
    if (btn.dataset.tab === 'tab-resources') {
      fetchResourcesSnapshot();
    } else if (btn.dataset.tab === 'tab-analytics') {
      fetchAnalyticsSummary();
      fetchApiErrors();
    }
    updateResourcesPollTimer();
  });
});

// ============================================================================
// 3. ONBOARDING (PRIMERA VEZ) Y LOGIN HABITUAL
// ============================================================================

if (btnToggleSetupPass) {
  btnToggleSetupPass.addEventListener('click', () => {
    const isPass = inputSetupPass.type === 'password';
    inputSetupPass.type = isPass ? 'text' : 'password';
    inputSetupConfirm.type = isPass ? 'text' : 'password';
    btnToggleSetupPass.textContent = isPass ? '🙈 Ocultar contraseñas' : '👁️ Mostrar contraseñas';
  });
}

if (setupForm) {
  setupForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    const pass = inputSetupPass.value.trim();
    const confirm = inputSetupConfirm.value.trim();

    if (pass.length < 6) {
      setupError.textContent = 'Tu contraseña debe tener al menos 6 caracteres.';
      setupError.classList.remove('hidden');
      inputSetupPass.focus();
      return;
    }

    if (pass !== confirm) {
      setupError.textContent = 'Las dos contraseñas no coinciden. Revisalas por favor.';
      setupError.classList.remove('hidden');
      inputSetupConfirm.focus();
      return;
    }

    btnSetupSubmit.disabled = true;
    btnSetupSubmit.textContent = '⏳ Guardando tu contraseña...';
    setupError.classList.add('hidden');

    try {
      const res = await fetch('./api/auth/setup', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ password: pass })
      });
      const data = await res.json().catch(() => ({}));

      if (!res.ok) {
        setupError.textContent = data.error || 'No se pudo guardar la contraseña.';
        setupError.classList.remove('hidden');
        return;
      }

      saveCredentials(data.token);
      inputSetupPass.value = '';
      inputSetupConfirm.value = '';
      launchConfetti();
      showDashboardView();
    } catch (_err) {
      setupError.textContent = 'Error de conexión con CajitaPaaS.';
      setupError.classList.remove('hidden');
    } finally {
      btnSetupSubmit.disabled = false;
      btnSetupSubmit.textContent = '🔒 Guardar mi Contraseña y Entrar';
    }
  });
}

btnTogglePass.addEventListener('click', () => {
  const isPass = inputSecretKey.type === 'password';
  inputSecretKey.type = isPass ? 'text' : 'password';
  btnTogglePass.textContent = isPass ? '🙈 Ocultar contraseña' : '👁️ Ver contraseña';
});

loginForm.addEventListener('submit', async (e) => {
  e.preventDefault();
  const secret = inputSecretKey.value.trim();

  if (!secret) {
    loginError.textContent = 'Escribí tu contraseña de administrador antes de entrar.';
    loginError.classList.remove('hidden');
    inputSecretKey.focus();
    return;
  }

  btnLoginSubmit.disabled = true;
  btnLoginSubmit.textContent = '⏳ Entrando...';
  loginError.classList.add('hidden');

  try {
    const res = await fetch('./api/auth/login', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({ password: secret, apiKey: secret })
    });

    if (res.ok) {
      const data = await res.json().catch(() => ({}));
      saveCredentials(data.token);
      inputSecretKey.value = '';
      showDashboardView();
      return;
    }

    const errData = await res.json().catch(() => ({}));
    loginError.textContent = errData.error || 'Esa contraseña no es correcta. Probá de nuevo.';
    loginError.classList.remove('hidden');
  } catch (_err) {
    loginError.textContent = 'No pudimos conectar con CajitaPaaS. Fijate si el servidor está encendido.';
    loginError.classList.remove('hidden');
  } finally {
    btnLoginSubmit.disabled = false;
    btnLoginSubmit.textContent = '🚀 Entrar al Panel';
  }
});

btnLogout.addEventListener('click', () => {
  clearToken();
  showLoginView();
});

// ============================================================================
// 4. ESTADO GENERAL Y SEMÁFORO DE CAJITAPAAS
// ============================================================================

async function checkServerStatus() {
  try {
    let res = await fetch('./api/status', { headers: authHeaders() });

    // Fallback automático si está corriendo preview-server.js
    if (res.status === 404) {
      res = await fetch('./api/v1/projects', { headers: authHeaders() });
    }

    if (res.status === 401 || res.status === 403) {
      clearToken();
      showLoginView('Tu sesión se cerró por seguridad. Volvé a poner tu clave.');
      return;
    }

    if (res.ok) {
      statusHero.classList.remove('is-offline');
      statusOrb.textContent = '✔';
      statusTitle.textContent = 'CajitaPaaS está: FUNCIONANDO NORMALMENTE';
      statusSubtitle.textContent =
        'Servidor de apps y base de datos activos al 100% sin cortes.';
    } else {
      statusHero.classList.add('is-offline');
      statusOrb.textContent = '!';
      statusTitle.textContent = 'CajitaPaaS tiene una demora';
      statusSubtitle.textContent = 'Tocá "Actualizar estado" en unos segundos.';
    }
  } catch (_err) {
    statusHero.classList.add('is-offline');
    statusOrb.textContent = '!';
    statusTitle.textContent = 'Sin conexión con el celu';
    statusSubtitle.textContent = 'Revisá que estés conectado a la misma red Wi-Fi.';
  }
}

btnRefreshAll.addEventListener('click', syncAllData);
btnReloadProjects.addEventListener('click', loadProjects);
btnReloadDbs.addEventListener('click', loadDatabases);

// ============================================================================
// 5. SUBIR ACTUALIZACIÓN (.ZIP O GITHUB) CON PANTALLA BLOQUEANTE Y RESPUESTA
// ============================================================================

function formatSlug(raw) {
  return (
    String(raw || 'mi-app')
      .trim()
      .toLowerCase()
      .replace(/[^a-z0-9-]/g, '-')
      .replace(/-+/g, '-')
      .replace(/^-|-$/g, '') || 'mi-app'
  );
}

zipDropzone.addEventListener('click', () => {
  if (isBusyDeploying) return;
  zipFileInput.click();
});

zipFileInput.addEventListener('change', () => {
  const file = zipFileInput.files && zipFileInput.files[0];
  if (file) {
    zipChosenText.textContent = `📦 Archivo listo: ${file.name}`;
  } else {
    zipChosenText.textContent = '📂 Tocá acá para elegir tu archivo .ZIP';
  }
});

function resolveDeployRouteOrWarn(routeCtrl) {
  const check = routeCtrl.getValue({ validateCustom: true });
  if (!check.valid) {
    showResultModal({
      type: 'warning',
      title: 'Revisá la Ruta Web Pública',
      desc: check.error,
      pill: 'Elegí una ruta de la lista o ingresá una válida iniciada en / (ej: /crm/*).'
    });
    return null;
  }
  return check.value;
}

// Subir archivo .ZIP a /api/deploy/zip
btnDeployZip.addEventListener('click', async () => {
  if (isBusyDeploying) return;

  const file = zipFileInput.files && zipFileInput.files[0];
  if (!file) {
    zipFileInput.click();
    return;
  }

  if (!file.name.toLowerCase().endsWith('.zip')) {
    showResultModal({
      type: 'warning',
      title: 'Elegí un archivo .ZIP',
      desc: 'El archivo que seleccionaste no termina en .zip.',
      pill: 'Tu app actual no se tocó y sigue funcionando.'
    });
    return;
  }

  const appName = formatSlug(zipAppName.value);
  const appRole = zipAppRole ? zipAppRole.value : 'frontend';
  const routePath = resolveDeployRouteOrWarn(zipRouteCtrl);
  if (!routePath) return;
  const dbName = zipDbName ? zipDbName.value.trim() : '';
  const deployMode = zipDeployMode ? zipDeployMode.value : 'update';
  const preservePaths = zipPreservePaths ? zipPreservePaths.value.trim() : '';
  zipAppName.value = appName;

  const formData = new FormData();
  formData.append('appName', appName);
  formData.append('appRole', appRole);
  formData.append('routePath', routePath);
  formData.append('healthPath', '/health');
  formData.append('deployMode', deployMode);
  if (preservePaths) formData.append('preservePaths', preservePaths);
  if (dbName) formData.append('dbName', dbName);
  formData.append('artifact', file);

  const deployQuery = `?appName=${encodeURIComponent(appName)}&appRole=${encodeURIComponent(
    appRole
  )}&routePath=${encodeURIComponent(routePath)}&deployMode=${encodeURIComponent(deployMode)}${
    preservePaths ? `&preservePaths=${encodeURIComponent(preservePaths)}` : ''
  }${dbName ? `&dbName=${encodeURIComponent(dbName)}` : ''}`;

  await runProtectedUpdate({
    label: `Instalando ${file.name} en "${appName}" (${appRole} -> ${routePath})...`,
    fileName: file.name,
    appName,
    appRole,
    routePath,
    fetchPromiseFn: () =>
      fetch(`./api/deploy/zip${deployQuery}`, {
        method: 'POST',
        headers: authHeaders(),
        body: formData
      })
  });

  zipFileInput.value = '';
  zipChosenText.textContent = '📂 Tocá acá para elegir tu archivo .ZIP';
});

// Subir desde GitHub
btnDeployGit.addEventListener('click', async () => {
  if (isBusyDeploying) return;

  const appName = formatSlug(gitAppName.value);
  const appRole = gitAppRole ? gitAppRole.value : 'backend';
  const routePath = resolveDeployRouteOrWarn(gitRouteCtrl);
  if (!routePath) return;
  const repoUrl = gitRepoUrl.value.trim();
  const branch = gitBranch.value.trim() || 'main';
  const dbName = gitDbName ? gitDbName.value.trim() : '';
  const deployMode = gitDeployMode ? gitDeployMode.value : 'update';
  const preservePaths = gitPreservePaths ? gitPreservePaths.value.trim() : '';

  if (!repoUrl) {
    showResultModal({
      type: 'warning',
      title: 'Falta el link de GitHub',
      desc: 'Pegá la dirección de tu repositorio terminado en .git para poder descargarlo.',
      pill: 'Ejemplo: https://github.com/usuario/mi-app.git'
    });
    return;
  }

  gitAppName.value = appName;

  await runProtectedUpdate({
    label: `Descargando "${appName}" (${appRole} -> ${routePath}) desde GitHub...`,
    fileName: repoUrl,
    appName,
    appRole,
    routePath,
    fetchPromiseFn: () =>
      fetch('./api/v1/deploy/git', {
        method: 'POST',
        headers: {
          ...authHeaders(),
          'Content-Type': 'application/json'
        },
        body: JSON.stringify({
          appName,
          appRole,
          routePath,
          repoUrl,
          branch,
          healthPath: '/health',
          dbName,
          deployMode,
          preservePaths
        })
      })
  });
});

/**
 * Bloquea la pantalla con el mensaje tranquilizador y maneja la respuesta visual
 */
async function runProtectedUpdate({
  label,
  fileName = '',
  appName = 'mi-app',
  appRole = 'backend',
  routePath = '/',
  fetchPromiseFn
}) {
  isBusyDeploying = true;
  btnDeployZip.disabled = true;
  btnDeployGit.disabled = true;

  updatingAppLabel.textContent = label;
  modalUpdating.classList.remove('hidden');

  try {
    // Pequeña pausa mínima para que la animación de carga sea visible y clara (sin reintentar POST de despliegue para evitar doble swap concurrente)
    const [res] = await Promise.all([
      fetchPromiseFn(),
      new Promise((resolve) => setTimeout(resolve, 900))
    ]);

    // Si estamos en el preview-server en memoria que no tenía /api/deploy/zip (404),
    // simulamos el flujo completo (y si el archivo dice "error" o "malo", mostramos el aviso naranja)
    if (res.status === 404) {
      modalUpdating.classList.add('hidden');
      const simulateFail = /error|fail|malo|roto/i.test(fileName);

      if (simulateFail) {
        showResultModal({
          type: 'warning',
          title: 'El archivo nuevo tenía un problema.',
          desc: 'El sistema antiguo sigue funcionando sin problemas.',
          pill: '🛡️ Tranqui: cancelamos el archivo con error automáticamente para que tu app nunca se caiga.'
        });
        return;
      }

      // Registrar en el preview-server para que aparezca en la lista de apps activas
      await fetch('./api/v1/deploy/git', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ appName, appRole, routePath })
      }).catch(() => {});

      launchConfetti();
      showResultModal({
        type: 'success',
        title: '¡Sistema actualizado con éxito!',
        desc: 'Tu nueva versión pasó la prueba y ya está online para todos sin haber cortado el servicio.',
        pill: '✨ ¡Todo andando de diez!'
      });
      loadProjects();
      return;
    }

    const data = await res.json().catch(() => ({}));
    modalUpdating.classList.add('hidden');

    if (res.status === 401 || res.status === 403) {
      clearToken();
      showLoginView('Tu sesión venció. Volvé a ingresar tu clave.');
      return;
    }

    // ÉXITO: Pantalla verde + tilde + confeti
    if (res.ok) {
      launchConfetti();
      const missingDeps = data?.deployment?.missingDependencies || [];
      loadProjects();
      checkServerStatus();
      fetchExpertConfig();

      if (Array.isArray(missingDeps) && missingDeps.length > 0) {
        openDependenciesModal(appName, true);
      } else {
        const preserved = Boolean(data?.deployment?.preservedData);
        showResultModal({
          type: 'success',
          title: preserved ? '¡App actualizada sin perder datos!' : '¡Sistema actualizado con éxito!',
          desc: preserved
            ? 'El código nuevo pasó la prueba y tus carpetas de datos, uploads y .env se mantuvieron intactos.'
            : 'Tu nueva versión pasó la prueba y ya está online para todos sin haber cortado el servicio.',
          pill: '✨ ¡Todo andando de diez!'
        });
      }
      return;
    }

    // FALLO DE LA NUEVA VERSIÓN (Auto-protección / conserva la versión anterior)
    const detailedLog = [
      data?.error ? `Error: ${data.error}` : '',
      data?.logs ? `\n--- LOGS DEL FALLO ---\n${data.logs}` : ''
    ]
      .filter(Boolean)
      .join('\n')
      .trim() || `HTTP ${res.status} al intentar actualizar "${appName}".`;

    showResultModal({
      type: 'warning',
      title: data?.rolledBack ? 'Rollback automático completado' : 'El archivo nuevo tenía un problema.',
      desc: data?.message || data?.error || 'El sistema antiguo sigue funcionando sin problemas.',
      pill: '🛡️ Tranqui: cancelamos el paquete con error automáticamente para que tu app nunca se caiga.',
      errorLog: detailedLog
    });
  } catch (err) {
    modalUpdating.classList.add('hidden');
    showResultModal({
      type: 'warning',
      title: 'Se cortó la conexión al subir',
      desc: 'El sistema antiguo sigue funcionando sin problemas.',
      pill: 'Revisá tu Wi-Fi y volvé a intentarlo.',
      errorLog: err?.message ? `Detalle de red: ${err.message}` : 'Error de red o timeout al subir el paquete.'
    });
  } finally {
    isBusyDeploying = false;
    btnDeployZip.disabled = false;
    btnDeployGit.disabled = false;
  }
}

function showResultModal({ type, title, desc, pill, errorLog = '' }) {
  resultModalBox.classList.remove('is-success', 'is-warning');

  if (type === 'success') {
    resultModalBox.classList.add('is-success');
    resultModalIcon.textContent = '✔';
    btnCloseModalResult.className = 'btn';
    btnCloseModalResult.textContent = '🙌 ¡Genial, volver al panel!';
  } else {
    resultModalBox.classList.add('is-warning');
    resultModalIcon.textContent = '🛡️';
    btnCloseModalResult.className = 'btn btn-amber';
    btnCloseModalResult.textContent = '👌 Entendido, volver al panel';
  }

  resultModalTitle.textContent = title;
  resultModalDesc.textContent = desc;
  resultModalPill.textContent = pill;

  if (resultModalLogWrap && resultModalLogPre) {
    const cleanLog = String(errorLog || '').trim();
    if (cleanLog && type !== 'success') {
      resultModalLogPre.textContent = cleanLog;
      resultModalLogWrap.classList.remove('hidden');
      if (btnCopyResultErrorLog) btnCopyResultErrorLog.textContent = '📋 Copiar log';
    } else {
      resultModalLogPre.textContent = '';
      resultModalLogWrap.classList.add('hidden');
    }
  }

  modalResult.classList.remove('hidden');
}

if (btnCopyResultErrorLog) {
  btnCopyResultErrorLog.addEventListener('click', async () => {
    const text = resultModalLogPre ? resultModalLogPre.textContent || '' : '';
    if (!text) return;
    const ok = await copyTextToClipboard(text);
    btnCopyResultErrorLog.textContent = ok ? '✅ ¡Log copiado!' : '⚠️ Error al copiar';
    setTimeout(() => {
      btnCopyResultErrorLog.textContent = '📋 Copiar log';
    }, 1800);
  });
}

btnCloseModalResult.addEventListener('click', () => {
  modalResult.classList.add('hidden');
  confettiContainer.innerHTML = '';
});

function launchConfetti() {
  confettiContainer.innerHTML = '';
  const colors = ['#00e5a3', '#1890ff', '#ffea00', '#ffffff', '#ff4d6d'];

  for (let i = 0; i < 40; i++) {
    const piece = document.createElement('div');
    piece.className = 'confetti-piece';
    piece.style.left = `${Math.random() * 100}%`;
    piece.style.backgroundColor = colors[i % colors.length];
    piece.style.animationDuration = `${2 + Math.random() * 1.6}s`;
    piece.style.animationDelay = `${Math.random() * 0.35}s`;
    confettiContainer.appendChild(piece);
  }

  setTimeout(() => {
    confettiContainer.innerHTML = '';
  }, 4200);
}

// ============================================================================
// 6. LISTA DE APPS ACTIVAS, CONSOLA EN VIVO, EDITOR .ENV, DEPENDENCIAS Y RAM
// ============================================================================

async function loadProjects() {
  try {
    const res = await fetch('./api/v1/projects', { headers: authHeaders() });
    if (!res.ok) return;
    const data = await res.json();

    appsListContainer.innerHTML = '';
    const expertPerAppRamList = document.getElementById('expertPerAppRamList');
    if (expertPerAppRamList) expertPerAppRamList.innerHTML = '';

    if (!data.pm2Processes || data.pm2Processes.length === 0) {
      appsListContainer.innerHTML = `
        <div class="app-item">
          <span style="color: var(--text-muted);">Todavía no subiste ninguna app. ¡Elegí un .ZIP arriba para empezar!</span>
        </div>
      `;
      if (expertPerAppRamList) {
        expertPerAppRamList.innerHTML = `<div style="color: var(--text-muted); font-size: 0.85rem;">No hay apps activas todavía.</div>`;
      }
      return;
    }

    const activeSlots = data.activeSlots || {};
    cachedActiveSlots = activeSlots;
    const lanHost = data.lanIp || window.location.hostname || '127.0.0.1';
    const defaultMaxRam = data.defaultMaxRamMb || 256;

    for (const proc of data.pm2Processes) {
      if (proc.name === 'cajita-control-plane') continue;
      const baseAppName = proc.name.replace(/-(blue|green)$/, '');
      const slotInfo = activeSlots[baseAppName] || {};
      const role = slotInfo.appRole || (baseAppName.includes('front') || baseAppName.includes('portal') ? 'frontend' : 'backend');
      const route = slotInfo.routePath || (role === 'frontend' ? '/' : '/api/*');
      const port = slotInfo.activePort || (role === 'frontend' ? 3001 : 3004);
      const isWebFront = role === 'frontend' || role === 'fullstack';
      const firstGatewayPrefix = route.split(',')[0].trim().replace(/\*$/, '') || '/';
      const primaryUrl = isWebFront
        ? slotInfo.gatewayUrl || `http://${lanHost}:8080`
        : slotInfo.directPortUrl || slotInfo.appUrl || `http://${lanHost}:${port}`;
      const secondaryNote = isWebFront
        ? `(También en :${port})`
        : `(Proxy en :8080${firstGatewayPrefix})`;
      const btnOpenLabel = isWebFront ? '🌐 Abrir Web (:8080)' : `🔌 Abrir API (:${port})`;
      const slotColor = (slotInfo.activeColor || (proc.name.endsWith('-blue') ? 'blue' : 'green')).toUpperCase();
      const maxRamMb = slotInfo.maxRamMb || defaultMaxRam;
      const restartCount = slotInfo.restartCount || 0;
      const missingDeps = Array.isArray(slotInfo.missingDependencies) ? slotInfo.missingDependencies : [];
      const lanOnly = Boolean(slotInfo.lanOnly);
      const escApp = escapeResHtml(baseAppName);
      const escRoute = escapeResHtml(route);

      const roleBadge =
        role === 'frontend'
          ? '<span style="background:rgba(24,144,255,0.2);color:#52a9ff;padding:0.15rem 0.5rem;border-radius:6px;font-size:0.75rem;font-weight:800;margin-left:0.4rem;">🖥️ FRONTEND</span>'
          : role === 'backend'
          ? '<span style="background:rgba(0,229,163,0.18);color:#00e5a3;padding:0.15rem 0.5rem;border-radius:6px;font-size:0.75rem;font-weight:800;margin-left:0.4rem;">⚙️ BACKEND API</span>'
          : '<span style="background:rgba(255,255,255,0.12);color:#fff;padding:0.15rem 0.5rem;border-radius:6px;font-size:0.75rem;font-weight:800;margin-left:0.4rem;">🚀 FULLSTACK</span>';

      const missingDepsBadge =
        missingDeps.length > 0
          ? `<button type="button" class="btn-open-deps" data-app="${escApp}" style="background:rgba(255,179,0,0.2);border:1px solid var(--amber);color:#ffd54f;padding:0.15rem 0.55rem;border-radius:6px;font-size:0.74rem;font-weight:800;margin-left:0.4rem;cursor:pointer;">⚠️ Faltan ${missingDeps.length} dependencias (Autorizar)</button>`
          : '';

      const lanOnlyBadge = lanOnly
        ? '<span style="background:rgba(255,179,0,0.2);border:1px solid var(--amber);color:#ffd54f;padding:0.15rem 0.5rem;border-radius:6px;font-size:0.74rem;font-weight:800;margin-left:0.4rem;">🔒 SOLO LAN PRIVADA</span>'
        : '';

      const item = document.createElement('div');
      item.className = 'app-item';
      item.innerHTML = `
        <div class="app-item-info">
          <span class="live-dot"></span>
          <div>
            <div class="app-item-name" style="display:flex;align-items:center;flex-wrap:wrap;gap:0.25rem;">
              ${escApp} ${roleBadge} ${lanOnlyBadge} ${missingDepsBadge}
            </div>
            <div class="app-item-meta">
              URL Principal: <a href="${primaryUrl}" target="_blank" rel="noopener" style="color:var(--accent-mint);font-weight:800;font-family:monospace;">${primaryUrl}</a>
              <span style="opacity:0.8;">${secondaryNote}</span> ·
              Ruta: <strong>${escRoute}</strong> ·
              Slot <strong>${slotColor}</strong>
              ${role !== 'frontend' ? ` · BD: <strong style="color:var(--accent-mint); font-family:monospace;">${slotInfo.dbName || slotInfo.database || 'cajitapaas'}</strong> · RAM máx: <strong>${maxRamMb} MB</strong>${restartCount > 0 ? ` · Reinicios: <strong style="color:var(--amber);">${restartCount}</strong>` : ''}` : ''}
            </div>
          </div>
        </div>
        <div style="display:flex; gap:0.45rem; align-items:center; flex-wrap:wrap;">
          <a
            href="${primaryUrl}"
            target="_blank"
            rel="noopener"
            class="btn btn-small"
            style="text-decoration:none;"
          >
            ${btnOpenLabel}
          </a>
          ${role !== 'frontend' ? `
          <button
            type="button"
            class="btn btn-secondary btn-small btn-open-console"
            data-app="${escApp}"
            title="Ver consola y logs en vivo"
          >
            📜 Consola
          </button>
          <button
            type="button"
            class="btn btn-secondary btn-small btn-open-env"
            data-app="${escApp}"
            title="Editar variables de entorno .env"
          >
            ⚙️ Variables .env
          </button>
          <button
            type="button"
            class="btn btn-secondary btn-small btn-open-deps"
            data-app="${escApp}"
            style="${missingDeps.length > 0 ? 'border-color:var(--amber);color:#ffd54f;' : ''}"
            title="Ver o autorizar dependencias NPM"
          >
            📦 Dependencias${missingDeps.length > 0 ? ` (${missingDeps.length})` : ''}
          </button>
          <button
            type="button"
            class="btn btn-small btn-change-db"
            data-app="${escApp}"
            data-db="${escapeResHtml(slotInfo.dbName || slotInfo.database || 'cajitapaas')}"
            style="background:rgba(0, 229, 163, 0.15); border: 1px solid rgba(0, 229, 163, 0.4); color: var(--accent-mint);"
          >
            🗄️ Cambiar BD
          </button>
          ` : ''}
          <button
            type="button"
            class="btn btn-secondary btn-small btn-edit-route"
            data-app="${escApp}"
            data-route="${escRoute}"
            title="Elegir o personalizar la Ruta Web Pública en Gateway :8080 / Cloudflare"
          >
            🛣️ Ruta
          </button>
          <button
            type="button"
            class="btn btn-secondary btn-small btn-toggle-lan-only"
            data-app="${escApp}"
            data-lan-only="${lanOnly ? '1' : '0'}"
            style="${lanOnly ? 'background:rgba(255,179,0,0.18);border-color:var(--amber);color:#ffd54f;' : 'border-color:rgba(0,229,163,0.45);color:var(--accent-mint);'}"
            title="${lanOnly ? 'Exposición pública deshabilitada (solo LAN privada). Tocá para volver a permitir acceso externo.' : 'Visible hacia afuera por Túnel/Internet. Tocá para restringir solo a la LAN privada.'}"
          >
            ${lanOnly ? '🔒 Solo LAN' : '🌐 Pública: ON'}
          </button>
          <button
            type="button"
            class="btn btn-secondary btn-small btn-open-resources"
            data-app="${escApp}"
            title="Ver CPU, RAM y Disco consumido/libre y modificar límites"
          >
            📊 Recursos
          </button>
          <button
            type="button"
            class="btn btn-secondary btn-small btn-open-analytics"
            data-app="${escApp}"
            title="Ver visitas, clics y configuración de analítica para esta app"
          >
            📈 Analítica
          </button>
          <button
            type="button"
            class="btn btn-secondary btn-small btn-select-app"
            data-app="${escApp}"
            data-role="${escapeResHtml(role)}"
            data-route="${escRoute}"
            data-db="${escapeResHtml(slotInfo.dbName || slotInfo.database || '')}"
          >
            ✏️ Actualizar
          </button>
          <button type="button" class="btn btn-danger btn-small btn-stop-app" data-app="${escApp}">
            🛑 Apagar
          </button>
        </div>
      `;
      appsListContainer.appendChild(item);

      // Añadir fila en el panel de Modo Experto para ajustar la RAM individual de esta app
      if (expertPerAppRamList && role !== 'frontend') {
        const ramRow = document.createElement('div');
        ramRow.style.cssText = 'display:flex;align-items:center;justify-content:space-between;gap:0.75rem;padding:0.55rem 0.85rem;background:var(--bg-input);border:1px solid var(--border);border-radius:10px;flex-wrap:wrap;';
        ramRow.innerHTML = `
          <div>
            <strong style="color:var(--accent-mint);font-family:monospace;">${escApp}</strong>
            <span style="font-size:0.8rem;color:var(--text-muted);margin-left:0.4rem;">(Puerto :${port})</span>
          </div>
          <div style="display:flex;align-items:center;gap:0.5rem;">
            <span style="font-size:0.82rem;color:var(--text-muted);">RAM máx:</span>
            <select class="expert-app-ram-input" data-app="${escApp}" style="width:auto;min-height:38px;padding:0.35rem 0.7rem;font-size:0.88rem;">
              <option value="128" ${maxRamMb === 128 ? 'selected' : ''}>128 MB</option>
              <option value="192" ${maxRamMb === 192 ? 'selected' : ''}>192 MB</option>
              <option value="256" ${maxRamMb === 256 ? 'selected' : ''}>256 MB</option>
              <option value="384" ${maxRamMb === 384 ? 'selected' : ''}>384 MB</option>
              <option value="512" ${maxRamMb === 512 ? 'selected' : ''}>512 MB</option>
              <option value="768" ${maxRamMb === 768 ? 'selected' : ''}>768 MB</option>
              <option value="1024" ${maxRamMb === 1024 ? 'selected' : ''}>1024 MB</option>
            </select>
          </div>
        `;
        expertPerAppRamList.appendChild(ramRow);
      }
    }

    if (expertPerAppRamList && expertPerAppRamList.children.length === 0) {
      expertPerAppRamList.innerHTML = `<div style="color: var(--text-muted); font-size: 0.85rem;">Subí un Backend API para asignarle un límite de memoria específico.</div>`;
    }

    appsListContainer.querySelectorAll('.btn-open-console').forEach((btn) => {
      btn.addEventListener('click', () => openLiveConsoleModal(btn.dataset.app));
    });

    appsListContainer.querySelectorAll('.btn-open-env').forEach((btn) => {
      btn.addEventListener('click', () => openEnvEditorModal(btn.dataset.app));
    });

    appsListContainer.querySelectorAll('.btn-open-deps').forEach((btn) => {
      btn.addEventListener('click', () => openDependenciesModal(btn.dataset.app, false));
    });

    appsListContainer.querySelectorAll('.btn-edit-route').forEach((btn) => {
      btn.addEventListener('click', () => openRouteEditorModal(btn.dataset.app, btn.dataset.route));
    });

    appsListContainer.querySelectorAll('.btn-toggle-lan-only').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const app = btn.dataset.app;
        const currentlyLanOnly = btn.dataset.lanOnly === '1';
        const nextLanOnly = !currentlyLanOnly;
        btn.disabled = true;
        btn.textContent = '⏳ Guardando...';
        try {
          const res = await fetch(`./api/v1/projects/${encodeURIComponent(app)}/lan-only`, {
            method: 'POST',
            headers: { ...authHeaders(), 'Content-Type': 'application/json' },
            body: JSON.stringify({ lanOnly: nextLanOnly })
          });
          const d = await res.json().catch(() => ({}));
          if (!res.ok) {
            alert(d.error || 'No se pudo cambiar la visibilidad de red');
          }
          await loadProjects();
        } catch (_err) {
          alert('Error de conexión al cambiar la visibilidad de red');
          btn.disabled = false;
        }
      });
    });

    appsListContainer.querySelectorAll('.btn-open-resources').forEach((btn) => {
      btn.addEventListener('click', () => openAppResourcesModal(btn.dataset.app));
    });

    appsListContainer.querySelectorAll('.btn-open-analytics').forEach((btn) => {
      btn.addEventListener('click', () => openAnalyticsForApp(btn.dataset.app));
    });

    appsListContainer.querySelectorAll('.btn-change-db').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const app = btn.dataset.app;
        const currentDb = btn.dataset.db || 'cajitapaas';
        const newDb = prompt(`Ingresá el nombre de la base de datos para "${app}":`, currentDb);
        if (!newDb || newDb.trim() === currentDb) return;
        try {
          const res = await fetch(`./api/v1/projects/${encodeURIComponent(app)}/database`, {
            method: 'POST',
            headers: { ...authHeaders(), 'Content-Type': 'application/json' },
            body: JSON.stringify({ database: newDb.trim() })
          });
          const d = await res.json();
          if (res.ok) {
            loadProjects();
            loadDatabases();
            showResultModal({
              type: 'success',
              title: '¡Base de Datos Actualizada!',
              desc: `El servicio "${app}" ahora está conectado dinámicamente a la base "${newDb.trim()}".`,
              pill: '🗄️ Cambio aplicado en caliente y sincronizado con .env'
            });
          } else {
            alert(d.error || 'Error al cambiar la base de datos');
          }
        } catch (_err) {
          alert('Error de conexión al cambiar la base de datos');
        }
      });
    });

    appsListContainer.querySelectorAll('.btn-select-app').forEach((btn) => {
      btn.addEventListener('click', () => {
        const appName = btn.dataset.app;
        const slot = cachedActiveSlots[appName] || {};
        const role = btn.dataset.role;
        const route = btn.dataset.route;
        const db = btn.dataset.db || '';
        const preserve = slot.preservePaths || '';
        zipAppName.value = appName;
        gitAppName.value = appName;
        if (zipAppRole) zipAppRole.value = role;
        if (gitAppRole) gitAppRole.value = role;
        zipRouteCtrl.setValue(route);
        gitRouteCtrl.setValue(route);
        if (zipDbName) zipDbName.value = db;
        if (gitDbName) gitDbName.value = db;
        if (zipPreservePaths) zipPreservePaths.value = preserve;
        if (gitPreservePaths) gitPreservePaths.value = preserve;
        if (zipDeployMode) zipDeployMode.value = 'update';
        if (gitDeployMode) gitDeployMode.value = 'update';
        window.scrollTo({ top: 0, behavior: 'smooth' });
      });
    });

    appsListContainer.querySelectorAll('.btn-stop-app').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const appName = btn.dataset.app;
        btn.disabled = true;
        btn.textContent = 'Apagando...';
        await fetch(`./api/v1/projects/${encodeURIComponent(appName)}`, {
          method: 'DELETE',
          headers: authHeaders()
        });
        loadProjects();
      });
    });
  } catch (_err) {}
}

// ============================================================================
// 6.0 MODAL DE EDICIÓN DE RUTA WEB PÚBLICA (GATEWAY :8080 / CLOUDFLARE)
// ============================================================================

const modalRouteEditor = document.getElementById('modalRouteEditor');
const routeModalAppName = document.getElementById('routeModalAppName');
const routeModalSelect = document.getElementById('routeModalSelect');
const routeModalCustomWrap = document.getElementById('routeModalCustomWrap');
const routeModalCustomInput = document.getElementById('routeModalCustomInput');
const routeModalPreview = document.getElementById('routeModalPreview');
const btnCloseRouteModalTop = document.getElementById('btnCloseRouteModalTop');
const btnCancelRouteModal = document.getElementById('btnCancelRouteModal');
const btnSaveRouteModal = document.getElementById('btnSaveRouteModal');

let activeRouteModalApp = '';

const routeModalCtrl = createRouteSelectorController({
  selectEl: routeModalSelect,
  customWrapEl: routeModalCustomWrap,
  customInputEl: routeModalCustomInput,
  previewEl: routeModalPreview,
  defaultRoute: '/'
});

function openRouteEditorModal(appName, currentRoute) {
  if (!modalRouteEditor) return;
  activeRouteModalApp = appName || '';
  if (routeModalAppName) routeModalAppName.textContent = activeRouteModalApp;
  routeModalCtrl.setValue(currentRoute || '/');
  modalRouteEditor.classList.remove('hidden');
}

function closeRouteEditorModal() {
  if (modalRouteEditor) modalRouteEditor.classList.add('hidden');
  activeRouteModalApp = '';
}

if (btnCloseRouteModalTop) btnCloseRouteModalTop.addEventListener('click', closeRouteEditorModal);
if (btnCancelRouteModal) btnCancelRouteModal.addEventListener('click', closeRouteEditorModal);

if (btnSaveRouteModal) {
  btnSaveRouteModal.addEventListener('click', async () => {
    if (!activeRouteModalApp) return;
    const routePath = resolveDeployRouteOrWarn(routeModalCtrl);
    if (!routePath) return;

    btnSaveRouteModal.disabled = true;
    const prevText = btnSaveRouteModal.textContent;
    btnSaveRouteModal.textContent = '⏳ Guardando ruta...';
    try {
      const res = await fetch(`./api/v1/projects/${encodeURIComponent(activeRouteModalApp)}/route`, {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ routePath })
      });
      const data = await res.json().catch(() => ({}));
      if (res.ok) {
        const updatedApp = activeRouteModalApp;
        closeRouteEditorModal();
        loadProjects();
        showResultModal({
          type: 'success',
          title: '¡Ruta Web Pública Actualizada!',
          desc: data.message || `El servicio "${updatedApp}" ahora responde en: ${routePath}.`,
          pill: '🛣️ Gateway :8080 y Cloudflare actualizados en vivo sin reiniciar tu app'
        });
      } else {
        alert(data.error || 'No se pudo actualizar la Ruta Web Pública');
      }
    } catch (_err) {
      alert('Error de conexión actualizando la Ruta Web Pública');
    } finally {
      btnSaveRouteModal.disabled = false;
      btnSaveRouteModal.textContent = prevText;
    }
  });
}

// ============================================================================
// 6.1 MODAL DE DEPENDENCIAS NPM (CON AUTORIZACIÓN PREVIA DEL USUARIO)
// ============================================================================

const modalDependencies = document.getElementById('modalDependencies');
const depModalAppName = document.getElementById('depModalAppName');
const depAuthWarningBox = document.getElementById('depAuthWarningBox');
const depListContainer = document.getElementById('depListContainer');
const inputExtraNpmPkg = document.getElementById('inputExtraNpmPkg');
const btnInstallSinglePkg = document.getElementById('btnInstallSinglePkg');
const btnAuthorizeInstallDeps = document.getElementById('btnAuthorizeInstallDeps');
const btnCancelDepModal = document.getElementById('btnCancelDepModal');
const btnCloseDepModalTop = document.getElementById('btnCloseDepModalTop');

let activeDepAppName = '';

async function openDependenciesModal(appName, isAutoPrompt = false) {
  activeDepAppName = appName;
  if (!modalDependencies) return;
  depModalAppName.textContent = appName;
  depListContainer.innerHTML = `<div style="color:var(--text-muted);padding:0.5rem;">🔍 Escaneando package.json de "${appName}"...</div>`;
  modalDependencies.classList.remove('hidden');

  try {
    const res = await fetch(`./api/v1/projects/${encodeURIComponent(appName)}/dependencies`, {
      headers: authHeaders()
    });
    const data = await res.json();
    renderDependenciesModalContent(data, isAutoPrompt);
  } catch (_err) {
    depListContainer.innerHTML = `<div style="color:var(--danger);padding:0.5rem;">No se pudo leer las dependencias del proyecto.</div>`;
  }
}

function renderDependenciesModalContent(data, isAutoPrompt = false) {
  const deps = Array.isArray(data?.dependencies) ? data.dependencies : [];
  const missing = Array.isArray(data?.missing) ? data.missing : [];

  if (missing.length > 0) {
    depAuthWarningBox.classList.remove('hidden');
    depAuthWarningBox.innerHTML = `
      ⚠️ <strong>Autorización requerida:</strong> El proyecto <strong>${data.appName}</strong> necesita instalar <strong>${missing.length} dependencia(s)</strong> (${missing.map((m) => `<code>${m.name}</code>`).join(', ')}).<br/>
      ¿Autorizás a CajitaPaaS a descargarlas e instalarlas en el almacén compartido del teléfono?
    `;
    btnAuthorizeInstallDeps.disabled = false;
    btnAuthorizeInstallDeps.textContent = `✅ Autorizar e Instalar (${missing.length})`;
  } else {
    depAuthWarningBox.classList.add('hidden');
    btnAuthorizeInstallDeps.disabled = true;
    btnAuthorizeInstallDeps.textContent = '✔ Todas las dependencias están instaladas';
  }

  if (deps.length === 0) {
    depListContainer.innerHTML = `
      <div style="color:var(--text-muted);padding:0.5rem;">
        ${data?.hasPackageJson ? 'Este proyecto no declara dependencias adicionales en su package.json.' : 'Este proyecto no incluye archivo package.json (usa los módulos globales de CajitaPaaS).'}
      </div>
    `;
    return;
  }

  depListContainer.innerHTML = deps
    .map((d) => {
      let badge = '';
      if (d.status === 'preinstalled') {
        badge = '<span style="color:var(--accent-mint);font-weight:800;font-size:0.8rem;">🟢 Incluida de fábrica</span>';
      } else if (d.status === 'shared') {
        badge = '<span style="color:#52a9ff;font-weight:800;font-size:0.8rem;">📦 En almacén compartido</span>';
      } else if (d.status === 'local') {
        badge = '<span style="color:#b388ff;font-weight:800;font-size:0.8rem;">📂 En carpeta local</span>';
      } else if (d.status === 'builtin') {
        badge = '<span style="color:var(--text-muted);font-weight:700;font-size:0.8rem;">⚙️ Nativa Node.js</span>';
      } else {
        badge = '<span style="color:var(--amber);font-weight:800;font-size:0.8rem;">🟠 Falta instalar (Requiere autorización)</span>';
      }
      return `
        <div style="display:flex;justify-content:space-between;align-items:center;padding:0.45rem 0.5rem;border-bottom:1px solid var(--border);gap:0.5rem;flex-wrap:wrap;">
          <div>
            <strong style="font-family:monospace;color:var(--text-main);">${d.name}</strong>
            <span style="color:var(--text-muted);font-size:0.8rem;margin-left:0.35rem;">${d.version || ''}</span>
          </div>
          <div>${badge}</div>
        </div>
      `;
    })
    .join('');
}

async function triggerAuthorizedNpmInstall(customPackages = null) {
  if (!activeDepAppName) return;
  btnAuthorizeInstallDeps.disabled = true;
  if (btnInstallSinglePkg) btnInstallSinglePkg.disabled = true;
  const origBtnText = btnAuthorizeInstallDeps.textContent;
  btnAuthorizeInstallDeps.textContent = '⏳ Descargando e instalando en almacén compartido...';

  try {
    const bodyPayload = customPackages ? { packages: customPackages } : {};
    const res = await fetch(`./api/v1/projects/${encodeURIComponent(activeDepAppName)}/dependencies/install`, {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify(bodyPayload)
    });
    const data = await res.json();
    if (res.ok) {
      if (inputExtraNpmPkg) inputExtraNpmPkg.value = '';
      if (data.dependencyReport) {
        renderDependenciesModalContent(data.dependencyReport, false);
      }
      loadProjects();
      fetchExpertConfig();
      launchConfetti();
    } else {
      alert(data.error || 'No se pudieron instalar las dependencias.');
      btnAuthorizeInstallDeps.textContent = origBtnText;
      btnAuthorizeInstallDeps.disabled = false;
    }
  } catch (_err) {
    alert('Error de red al descargar paquetes desde NPM.');
    btnAuthorizeInstallDeps.textContent = origBtnText;
    btnAuthorizeInstallDeps.disabled = false;
  } finally {
    if (btnInstallSinglePkg) btnInstallSinglePkg.disabled = false;
  }
}

if (btnAuthorizeInstallDeps) {
  btnAuthorizeInstallDeps.addEventListener('click', () => triggerAuthorizedNpmInstall(null));
}
if (btnInstallSinglePkg) {
  btnInstallSinglePkg.addEventListener('click', () => {
    const pkg = inputExtraNpmPkg ? inputExtraNpmPkg.value.trim() : '';
    if (!pkg) return;
    triggerAuthorizedNpmInstall([pkg]);
  });
}
[btnCancelDepModal, btnCloseDepModalTop].forEach((b) => {
  if (b) b.addEventListener('click', () => modalDependencies.classList.add('hidden'));
});

// ============================================================================
// 6.2 MODAL EDITOR VISUAL DE VARIABLES DE ENTORNO (.ENV)
// ============================================================================

const modalEnvEditor = document.getElementById('modalEnvEditor');
const envModalAppName = document.getElementById('envModalAppName');
const envModalSubtitle = document.getElementById('envModalSubtitle');
const envRowsContainer = document.getElementById('envRowsContainer');
const envRawContainer = document.getElementById('envRawContainer');
const envRawTextarea = document.getElementById('envRawTextarea');
const btnAddEnvRow = document.getElementById('btnAddEnvRow');
const btnFillDefaultDbEnv = document.getElementById('btnFillDefaultDbEnv');
const btnToggleRawEnvMode = document.getElementById('btnToggleRawEnvMode');
const btnSaveEnvModal = document.getElementById('btnSaveEnvModal');
const btnCancelEnvModal = document.getElementById('btnCancelEnvModal');
const btnCloseEnvModalTop = document.getElementById('btnCloseEnvModalTop');

let activeEnvAppName = '';
let activeEnvInjectedDefaults = {};
let activeEnvConfigType = 'env';
let activeEnvRawContent = '';
let isRawEnvMode = false;

async function openEnvEditorModal(appName) {
  activeEnvAppName = appName;
  isRawEnvMode = false;
  if (!modalEnvEditor) return;

  envModalAppName.textContent = appName;
  envRowsContainer.classList.remove('hidden');
  envRawContainer.classList.add('hidden');
  if (btnToggleRawEnvMode) btnToggleRawEnvMode.textContent = '📝 Modo Texto .env';
  envRowsContainer.innerHTML = `<div style="color:var(--text-muted);padding:0.5rem;">Cargando configuración de "${appName}"...</div>`;
  modalEnvEditor.classList.remove('hidden');

  try {
    const res = await fetch(`./api/v1/projects/${encodeURIComponent(appName)}/env`, {
      headers: authHeaders()
    });
    const data = await res.json();
    activeEnvInjectedDefaults = data.injectedDefaults || {};
    activeEnvConfigType = data.configType || 'env';
    activeEnvRawContent = data.rawContent || '';

    if (btnToggleRawEnvMode) {
      btnToggleRawEnvMode.textContent =
        activeEnvConfigType === 'appsettings' ? '📝 Modo JSON (appsettings.json)' : '📝 Modo Texto .env';
    }

    if (envModalSubtitle) {
      if (activeEnvConfigType === 'appsettings') {
        envModalSubtitle.innerHTML = `🧩 Proyecto <strong>.NET</strong> · Mostrando las claves de <code>${data.envFileName || 'appsettings.json'}</code> (usa <code>__</code> para secciones anidadas). Al guardar se actualiza <code>appsettings.json</code> y se reinicia el servicio.`;
      } else {
        envModalSubtitle.innerHTML = data.hasEnvFile
          ? `📂 Mostrando los valores actuales del archivo <code>${data.envFileName || '.env'}</code> incluido en tu proyecto.`
          : `⚡ Tu proyecto no incluía un archivo <code>.env</code>; mostrando las variables activas inyectadas por CajitaPaaS.`;
      }
    }
    renderEnvRows(Array.isArray(data.variables) ? data.variables : []);
    if (envRawTextarea) envRawTextarea.value = activeEnvRawContent;
  } catch (_err) {
    envRowsContainer.innerHTML = `<div style="color:var(--danger);padding:0.5rem;">Error cargando las variables de configuración</div>`;
  }
}

function renderEnvRows(variables) {
  envRowsContainer.innerHTML = '';
  if (variables.length === 0) {
    addEnvRowToDom('', '');
    return;
  }
  for (const item of variables) {
    addEnvRowToDom(item.key || '', item.value ?? '');
  }
}

function addEnvRowToDom(key = '', value = '') {
  const row = document.createElement('div');
  row.className = 'env-kv-row';
  row.style.cssText = 'display:flex;gap:0.45rem;align-items:center;';
  row.innerHTML = `
    <input type="text" class="env-key-input" placeholder="CLAVE (ej. ConnectionStrings__CadenaSQL)" value="${String(key).replace(/"/g, '&quot;')}" style="flex:1;min-height:40px;padding:0.4rem 0.65rem;font-family:monospace;font-size:0.88rem;font-weight:700;color:var(--accent-mint);" />
    <span style="color:var(--text-muted);font-weight:800;">=</span>
    <input type="text" class="env-val-input" placeholder="Valor..." value="${String(value).replace(/"/g, '&quot;')}" style="flex:1.6;min-height:40px;padding:0.4rem 0.65rem;font-family:monospace;font-size:0.88rem;" />
    <button type="button" class="btn btn-danger btn-small btn-remove-env-row" style="min-height:40px;padding:0.35rem 0.65rem;" title="Eliminar variable">🗑️</button>
  `;
  row.querySelector('.btn-remove-env-row').addEventListener('click', () => {
    row.remove();
  });
  envRowsContainer.appendChild(row);
}

function collectEnvVariablesFromRows() {
  const vars = [];
  envRowsContainer.querySelectorAll('.env-kv-row').forEach((row) => {
    const k = row.querySelector('.env-key-input')?.value.trim() || '';
    const v = row.querySelector('.env-val-input')?.value.trim() ?? '';
    if (k) vars.push({ key: k, value: v });
  });
  return vars;
}

if (btnAddEnvRow) {
  btnAddEnvRow.addEventListener('click', () => {
    if (isRawEnvMode) {
      if (activeEnvConfigType === 'appsettings' && envRawTextarea.value.trim().startsWith('{')) {
        alert('En modo JSON edita directamente dentro de las llaves { } o cambia a "Modo Filas Visual" para añadir una fila.');
      } else {
        envRawTextarea.value += (envRawTextarea.value.endsWith('\n') || !envRawTextarea.value ? '' : '\n') + 'NUEVA_VARIABLE=valor\n';
      }
    } else {
      addEnvRowToDom('', '');
      envRowsContainer.scrollTop = envRowsContainer.scrollHeight;
    }
  });
}

if (btnFillDefaultDbEnv) {
  btnFillDefaultDbEnv.addEventListener('click', () => {
    const current = collectEnvVariablesFromRows();
    const map = new Map(current.map((i) => [i.key, i.value]));
    const dbHost = activeEnvInjectedDefaults.DB_HOST || '127.0.0.1';
    const dbPort = activeEnvInjectedDefaults.DB_PORT || '3306';
    const dbUser = activeEnvInjectedDefaults.DB_USER || 'cajita_admin';
    const dbPass = activeEnvInjectedDefaults.DB_PASSWORD || 'cajitapaas2026';
    const dbName = activeEnvInjectedDefaults.DB_NAME || 'cajitapaas';

    const defaults =
      activeEnvConfigType === 'appsettings'
        ? {
            ConnectionStrings__DefaultConnection: `Server=${dbHost};Port=${dbPort};Database=${dbName};Uid=${dbUser};Pwd=${dbPass};`,
            DB_HOST: dbHost,
            DB_PORT: dbPort,
            DB_USER: dbUser,
            DB_PASSWORD: dbPass,
            DB_NAME: dbName
          }
        : {
            DB_HOST: dbHost,
            DB_PORT: dbPort,
            DB_USER: dbUser,
            DB_PASSWORD: dbPass,
            DB_NAME: dbName
          };
    for (const [k, v] of Object.entries(defaults)) {
      map.set(k, v);
    }
    const merged = Array.from(map.entries()).map(([key, value]) => ({ key, value }));
    renderEnvRows(merged);
    if (envRawTextarea && activeEnvConfigType !== 'appsettings') {
      envRawTextarea.value = merged.map((i) => `${i.key}=${i.value}`).join('\n');
    }
  });
}

if (btnToggleRawEnvMode) {
  btnToggleRawEnvMode.addEventListener('click', () => {
    isRawEnvMode = !isRawEnvMode;
    if (isRawEnvMode) {
      if (activeEnvConfigType === 'appsettings') {
        try {
          const clean = stripJsonCommentsClient(activeEnvRawContent || '{}');
          const baseObj = clean.trim().startsWith('{') ? JSON.parse(clean) : {};
          for (const item of collectEnvVariablesFromRows()) {
            const segs = item.key.split(/__|:/).filter(Boolean);
            let cur = baseObj;
            for (let i = 0; i < segs.length - 1; i++) {
              if (!cur[segs[i]] || typeof cur[segs[i]] !== 'object' || Array.isArray(cur[segs[i]])) {
                cur[segs[i]] = {};
              }
              cur = cur[segs[i]];
            }
            const leaf = segs[segs.length - 1];
            const prev = cur[leaf];
            if (typeof prev === 'boolean' && /^(true|false)$/i.test(item.value)) {
              cur[leaf] = /^true$/i.test(item.value);
            } else if (typeof prev === 'number' && item.value !== '' && !Number.isNaN(Number(item.value))) {
              cur[leaf] = Number(item.value);
            } else {
              cur[leaf] = item.value;
            }
          }
          envRawTextarea.value = JSON.stringify(baseObj, null, 2);
        } catch (_e) {
          envRawTextarea.value = activeEnvRawContent || '{}';
        }
      } else {
        const vars = collectEnvVariablesFromRows();
        envRawTextarea.value = vars.map((i) => `${i.key}=${i.value}`).join('\n');
      }
      envRowsContainer.classList.add('hidden');
      envRawContainer.classList.remove('hidden');
      btnToggleRawEnvMode.textContent = '🔢 Modo Filas Visual';
    } else {
      const rawVal = envRawTextarea.value.trim();
      let parsed = [];
      if (rawVal.startsWith('{')) {
        try {
          const obj = JSON.parse(stripJsonCommentsClient(rawVal));
          parsed = flattenJsonVarsClient(obj, '', []);
          activeEnvRawContent = rawVal;
        } catch (err) {
          alert(`El JSON tiene un error de sintaxis antes de cambiar de vista: ${err.message}`);
          isRawEnvMode = true;
          return;
        }
      } else {
        envRawTextarea.value.split('\n').forEach((line) => {
          const t = line.trim();
          if (t && !t.startsWith('#') && t.includes('=')) {
            const idx = t.indexOf('=');
            parsed.push({
              key: t.slice(0, idx).trim(),
              value: t.slice(idx + 1).trim().replace(/^['"]|['"]$/g, '')
            });
          }
        });
      }
      renderEnvRows(parsed);
      envRawContainer.classList.add('hidden');
      envRowsContainer.classList.remove('hidden');
      btnToggleRawEnvMode.textContent =
        activeEnvConfigType === 'appsettings' ? '📝 Modo JSON (appsettings.json)' : '📝 Modo Texto .env';
    }
  });
}

if (btnSaveEnvModal) {
  btnSaveEnvModal.addEventListener('click', async () => {
    if (!activeEnvAppName) return;
    btnSaveEnvModal.disabled = true;
    btnSaveEnvModal.textContent = '⏳ Guardando y reiniciando...';
    try {
      const payload = isRawEnvMode
        ? { rawContent: envRawTextarea.value }
        : { variables: collectEnvVariablesFromRows() };
      const res = await fetch(`./api/v1/projects/${encodeURIComponent(activeEnvAppName)}/env`, {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      });
      const data = await res.json();
      if (res.ok) {
        modalEnvEditor.classList.add('hidden');
        loadProjects();
        loadDatabases();
        launchConfetti();
        showResultModal({
          type: 'success',
          title: '¡Configuración Actualizada!',
          desc: `Se guardaron los cambios de "${activeEnvAppName}" y el servicio se reinició con la nueva configuración.`,
          pill: '⚙️ Aplicado en caliente sin resubir el .ZIP'
        });
      } else {
        alert(data.error || 'No se pudo guardar la configuración');
      }
    } catch (_err) {
      alert('Error de conexión al guardar la configuración');
    } finally {
      btnSaveEnvModal.disabled = false;
      btnSaveEnvModal.textContent = '💾 Guardar .env y Reiniciar App';
    }
  });
}

[btnCancelEnvModal, btnCloseEnvModalTop].forEach((b) => {
  if (b) b.addEventListener('click', () => modalEnvEditor.classList.add('hidden'));
});

// ============================================================================
// 6.3 MODAL CONSOLA DE LOGS EN TIEMPO REAL
// ============================================================================

const modalLiveConsole = document.getElementById('modalLiveConsole');
const consoleModalAppName = document.getElementById('consoleModalAppName');
const consoleModalMeta = document.getElementById('consoleModalMeta');
const liveConsolePre = document.getElementById('liveConsolePre');
const btnConsoleRestartApp = document.getElementById('btnConsoleRestartApp');
const btnConsoleClearLogs = document.getElementById('btnConsoleClearLogs');
const btnConsoleCopyLogs = document.getElementById('btnConsoleCopyLogs');
const btnCloseConsoleModal = document.getElementById('btnCloseConsoleModal');

let activeConsoleAppName = '';
let liveConsolePollTimer = null;

async function openLiveConsoleModal(appName) {
  activeConsoleAppName = appName;
  if (!modalLiveConsole) return;
  consoleModalAppName.textContent = appName;
  liveConsolePre.textContent = 'Conectando con la salida estándar de la aplicación...';
  modalLiveConsole.classList.remove('hidden');

  await refreshLiveConsoleLogs();
  if (liveConsolePollTimer) clearInterval(liveConsolePollTimer);
  liveConsolePollTimer = setInterval(refreshLiveConsoleLogs, 1500);
}

function closeLiveConsoleModal() {
  if (liveConsolePollTimer) {
    clearInterval(liveConsolePollTimer);
    liveConsolePollTimer = null;
  }
  if (modalLiveConsole) modalLiveConsole.classList.add('hidden');
}

async function refreshLiveConsoleLogs() {
  if (!activeConsoleAppName || modalLiveConsole.classList.contains('hidden')) return;
  try {
    const res = await fetch(`./api/v1/projects/${encodeURIComponent(activeConsoleAppName)}/logs`, {
      headers: authHeaders()
    });
    if (!res.ok) return;
    const data = await res.json();
    const stateLabel = data.nodeRuntimeActive
      ? '<span style="color:var(--accent-mint);font-weight:800;">🟢 Proceso Activo</span>'
      : `<span style="color:var(--amber);font-weight:800;">🟠 Estado: ${data.watchdogState || 'Inactivo'}</span>`;
    consoleModalMeta.innerHTML = `${stateLabel} · Puerto: <strong>:${data.port || 3001}</strong> · Límite RAM: <strong>${data.maxRamMb || 256} MB</strong> · Reinicios Watchdog: <strong>${data.restartCount || 0}</strong>`;

    const lines = Array.isArray(data.lines) ? data.lines : [];
    const wasAtBottom = liveConsolePre.scrollHeight - liveConsolePre.scrollTop - liveConsolePre.clientHeight < 40;
    liveConsolePre.textContent = lines.length > 0
      ? lines.join('\n')
      : 'Sin registros en consola todavía. Las salidas y errores aparecerán aquí en vivo.';
    if (wasAtBottom) {
      liveConsolePre.scrollTop = liveConsolePre.scrollHeight;
    }
  } catch (_err) {}
}

if (btnConsoleRestartApp) {
  btnConsoleRestartApp.addEventListener('click', async () => {
    if (!activeConsoleAppName) return;
    btnConsoleRestartApp.disabled = true;
    btnConsoleRestartApp.textContent = '⏳ Reiniciando...';
    try {
      await fetch(`./api/v1/projects/${encodeURIComponent(activeConsoleAppName)}/restart`, {
        method: 'POST',
        headers: authHeaders()
      });
      await new Promise((r) => setTimeout(r, 600));
      await refreshLiveConsoleLogs();
      loadProjects();
    } finally {
      btnConsoleRestartApp.disabled = false;
      btnConsoleRestartApp.textContent = '🔄 Reiniciar App';
    }
  });
}

if (btnConsoleClearLogs) {
  btnConsoleClearLogs.addEventListener('click', async () => {
    if (!activeConsoleAppName) return;
    await fetch(`./api/v1/projects/${encodeURIComponent(activeConsoleAppName)}/logs/clear`, {
      method: 'POST',
      headers: authHeaders()
    });
    await refreshLiveConsoleLogs();
  });
}

if (btnConsoleCopyLogs) {
  btnConsoleCopyLogs.addEventListener('click', async () => {
    const text = liveConsolePre ? liveConsolePre.textContent || '' : '';
    const ok = await copyTextToClipboard(text);
    btnConsoleCopyLogs.textContent = ok ? '✅ ¡Copiado!' : '⚠️ Error al copiar';
    setTimeout(() => {
      btnConsoleCopyLogs.textContent = '📋 Copiar';
    }, 1800);
  });
}

if (btnCloseConsoleModal) {
  btnCloseConsoleModal.addEventListener('click', closeLiveConsoleModal);
}

// ============================================================================
// 6.4 MODO EXPERTO (LÍMITES DE RAM POR APP, WATCHDOG Y BUFFER INNODB)
// ============================================================================

const expertModeSwitch = document.getElementById('expertModeSwitch');
const expertModeBody = document.getElementById('expertModeBody');
const expertDefaultRamSelect = document.getElementById('expertDefaultRamSelect');
const expertInnoDbBufferSelect = document.getElementById('expertInnoDbBufferSelect');
const expertWatchdogSwitch = document.getElementById('expertWatchdogSwitch');
const expertWatchdogMaxRestarts = document.getElementById('expertWatchdogMaxRestarts');
const expertSharedStoreInfo = document.getElementById('expertSharedStoreInfo');
const btnSaveExpertConfig = document.getElementById('btnSaveExpertConfig');

if (expertModeSwitch && expertModeBody) {
  expertModeSwitch.addEventListener('change', () => {
    if (expertModeSwitch.checked) {
      expertModeBody.classList.remove('hidden');
      fetchExpertConfig();
    } else {
      expertModeBody.classList.add('hidden');
    }
  });
}

async function fetchExpertConfig() {
  if (!getToken()) return;
  try {
    const res = await fetch('./api/v1/runtime/expert-config', { headers: authHeaders() });
    if (!res.ok) return;
    const cfg = await res.json();
    if (expertDefaultRamSelect && cfg.defaultMaxRamMb) {
      expertDefaultRamSelect.value = String(cfg.defaultMaxRamMb);
    }
    if (expertInnoDbBufferSelect && cfg.innoDbBufferMb) {
      expertInnoDbBufferSelect.value = String(cfg.innoDbBufferMb);
    }
    if (expertWatchdogSwitch && cfg.watchdogEnabled !== undefined) {
      expertWatchdogSwitch.value = String(Boolean(cfg.watchdogEnabled));
    }
    if (expertWatchdogMaxRestarts && cfg.watchdogMaxRestarts) {
      expertWatchdogMaxRestarts.value = String(cfg.watchdogMaxRestarts);
    }
    if (expertSharedStoreInfo) {
      expertSharedStoreInfo.textContent = `📦 Paquetes en almacén compartido: ${cfg.sharedPackagesCount || 0}`;
    }
  } catch (_e) {}
}

if (btnSaveExpertConfig) {
  btnSaveExpertConfig.addEventListener('click', async () => {
    btnSaveExpertConfig.disabled = true;
    btnSaveExpertConfig.textContent = '⏳ Aplicando ajustes de experto...';
    try {
      const appRamOverrides = {};
      document.querySelectorAll('.expert-app-ram-input').forEach((sel) => {
        const app = sel.dataset.app;
        const val = Number(sel.value || 256);
        if (app && val >= 64) appRamOverrides[app] = val;
      });

      const payload = {
        defaultMaxRamMb: Number(expertDefaultRamSelect ? expertDefaultRamSelect.value : 256),
        innoDbBufferMb: Number(expertInnoDbBufferSelect ? expertInnoDbBufferSelect.value : 32),
        watchdogEnabled: expertWatchdogSwitch ? expertWatchdogSwitch.value === 'true' : true,
        watchdogMaxRestarts: Number(expertWatchdogMaxRestarts ? expertWatchdogMaxRestarts.value : 5),
        appRamOverrides
      };

      const res = await fetch('./api/v1/runtime/expert-config', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      });
      const data = await res.json();
      if (res.ok) {
        loadProjects();
        launchConfetti();
        showResultModal({
          type: 'success',
          title: '¡Configuración Experta Aplicada!',
          desc: `Límite de RAM por defecto: ${payload.defaultMaxRamMb} MB · Buffer InnoDB: ${payload.innoDbBufferMb} MB · Watchdog: ${payload.watchdogEnabled ? 'Activo' : 'Inactivo'}.`,
          pill: '🧠 Tus procesos ya corren con los nuevos límites'
        });
      } else {
        alert(data.error || 'No se pudo guardar la configuración experta');
      }
    } catch (_err) {
      alert('Error de conexión guardando configuración experta');
    } finally {
      btnSaveExpertConfig.disabled = false;
      btnSaveExpertConfig.textContent = '💾 Guardar Ajustes de Experto y Aplicar';
    }
  });
}

// ============================================================================
// 6.5 MONITOR Y GESTOR DE RECURSOS (CPU / RAM / DISCO POR APP Y DEL TELÉFONO)
// ============================================================================

const tabResourcesPanel = document.getElementById('tab-resources');
const btnRefreshResources = document.getElementById('btnRefreshResources');
const resHostRamUsed = document.getElementById('resHostRamUsed');
const resHostRamFree = document.getElementById('resHostRamFree');
const resHostRamBar = document.getElementById('resHostRamBar');
const resHostRamMeta = document.getElementById('resHostRamMeta');
const resHostDiskUsed = document.getElementById('resHostDiskUsed');
const resHostDiskFree = document.getElementById('resHostDiskFree');
const resHostDiskBar = document.getElementById('resHostDiskBar');
const resHostCpuMeta = document.getElementById('resHostCpuMeta');
const resMariaDbMeta = document.getElementById('resMariaDbMeta');
const resMariaDbLastLog = document.getElementById('resMariaDbLastLog');
const btnRestartMariaDb = document.getElementById('btnRestartMariaDb');
const resourcesAppsContainer = document.getElementById('resourcesAppsContainer');

const modalAppResources = document.getElementById('modalAppResources');
const resModalAppName = document.getElementById('resModalAppName');
const resModalRuntimeSubtitle = document.getElementById('resModalRuntimeSubtitle');
const btnCloseResModalTop = document.getElementById('btnCloseResModalTop');
const resModalRamUsed = document.getElementById('resModalRamUsed');
const resModalRamLimit = document.getElementById('resModalRamLimit');
const resModalRamFree = document.getElementById('resModalRamFree');
const resModalCpuPct = document.getElementById('resModalCpuPct');
const resModalThreads = document.getElementById('resModalThreads');
const resModalDiskUsed = document.getElementById('resModalDiskUsed');
const resModalHostFreeRam = document.getElementById('resModalHostFreeRam');
const resModalRamBar = document.getElementById('resModalRamBar');
const resModalRamSliderVal = document.getElementById('resModalRamSliderVal');
const btnResRamMinus = document.getElementById('btnResRamMinus');
const btnResRamPlus = document.getElementById('btnResRamPlus');
const resModalRamRange = document.getElementById('resModalRamRange');
const resModalCpuCoresSelect = document.getElementById('resModalCpuCoresSelect');
const resModalNiceSelect = document.getElementById('resModalNiceSelect');
const resModalWorkersSelect = document.getElementById('resModalWorkersSelect');
const resModalDiskLimitSelect = document.getElementById('resModalDiskLimitSelect');
const resModalRestartCheck = document.getElementById('resModalRestartCheck');
const btnResModalTogglePause = document.getElementById('btnResModalTogglePause');
const btnCancelResModal = document.getElementById('btnCancelResModal');
const btnSaveResModal = document.getElementById('btnSaveResModal');

let lastResourcesSnapshot = null;
let activeResourcesModalApp = '';
let resModalNeedsFormInit = false;
let resourcesPollTimer = null;
let isFetchingResources = false;

function escapeResHtml(str) {
  return String(str == null ? '' : str)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function formatResStorageMb(mb) {
  const n = Number(mb || 0);
  if (!Number.isFinite(n) || n <= 0) return '0 MB';
  if (n >= 1024) return `${(n / 1024).toFixed(2)} GB`;
  return `${Math.round(n)} MB`;
}

function formatResUptime(seconds) {
  const total = Math.max(0, Math.floor(Number(seconds || 0)));
  if (total <= 0) return '0s';
  const d = Math.floor(total / 86400);
  const h = Math.floor((total % 86400) / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (d > 0) return `${d}d ${h}h`;
  if (h > 0) return `${h}h ${m}m`;
  if (m > 0) return `${m}m ${s}s`;
  return `${s}s`;
}

function getResBarColor(pct, forceDanger) {
  if (forceDanger || pct >= 85) return 'var(--danger, #ff4d6d)';
  if (pct >= 70) return 'var(--amber, #ffb300)';
  return 'var(--accent-mint, #00e5a3)';
}

function setSelectValueSafe(selectEl, value, unitLabel) {
  if (!selectEl) return;
  const target = String(value);
  let found = false;
  for (let i = 0; i < selectEl.options.length; i++) {
    if (selectEl.options[i].value === target) {
      found = true;
      break;
    }
  }
  if (!found) {
    const opt = document.createElement('option');
    opt.value = target;
    opt.textContent = `${target}${unitLabel || ''}`;
    selectEl.appendChild(opt);
  }
  selectEl.value = target;
}

function syncCpuCoresOptions(hostCores) {
  if (!resModalCpuCoresSelect) return;
  const totalCores = Math.max(1, Number(hostCores || 8));
  const existingValues = new Set(Array.from(resModalCpuCoresSelect.options).map((o) => o.value));
  for (let c = 1; c <= totalCores; c++) {
    if (!existingValues.has(String(c))) {
      const opt = document.createElement('option');
      opt.value = String(c);
      opt.textContent = `${c} ${c === 1 ? 'núcleo' : 'núcleos'}`;
      resModalCpuCoresSelect.appendChild(opt);
    }
  }
}

function updateResourcesPollTimer() {
  const tabOpen = Boolean(tabResourcesPanel && tabResourcesPanel.classList.contains('active'));
  const modalOpen = Boolean(modalAppResources && !modalAppResources.classList.contains('hidden'));
  const shouldPoll = Boolean(getToken()) && (tabOpen || modalOpen);

  if (shouldPoll && !resourcesPollTimer) {
    resourcesPollTimer = setInterval(() => {
      if (!getToken()) {
        updateResourcesPollTimer();
        return;
      }
      fetchResourcesSnapshot();
    }, 2000);
  } else if (!shouldPoll && resourcesPollTimer) {
    clearInterval(resourcesPollTimer);
    resourcesPollTimer = null;
  }
}

function renderResourcesTab(snapshot) {
  if (!snapshot) return;
  const host = snapshot.host || {};
  const mariadb = snapshot.mariadb || {};
  const apps = Array.isArray(snapshot.apps) ? snapshot.apps : [];

  const hostRamPct = Math.min(100, Math.max(0, Number(host.ramUsagePct || 0)));
  if (resHostRamUsed) resHostRamUsed.textContent = `${host.usedRamMb ?? 0} MB`;
  if (resHostRamFree) resHostRamFree.textContent = `${host.freeRamMb ?? 0} MB libres`;
  if (resHostRamBar) {
    resHostRamBar.style.width = `${hostRamPct}%`;
    resHostRamBar.style.background = getResBarColor(hostRamPct, Boolean(host.lowMemory));
  }
  if (resHostRamMeta) {
    resHostRamMeta.textContent =
      `Total: ${host.totalRamMb ?? 0} MB · Apps en uso: ${host.appsRamUsedMb ?? 0} MB · ` +
      `Cuotas asignadas: ${host.allocatedRamMb ?? 0} MB · Disponible p/ asignar: ${host.availableToAllocateMb ?? 0} MB · ` +
      `Panel CPS: ${host.controlPlaneRamMb ?? 0} MB${host.lowMemory ? ' · ⚠️ Memoria Baja' : ''}`;
  }

  const hostDiskPct = Math.min(100, Math.max(0, Number(host.diskUsagePct || 0)));
  if (resHostDiskUsed) resHostDiskUsed.textContent = formatResStorageMb(host.usedDiskMb ?? 0);
  if (resHostDiskFree) resHostDiskFree.textContent = `${formatResStorageMb(host.freeDiskMb ?? 0)} libres`;
  if (resHostDiskBar) {
    resHostDiskBar.style.width = `${hostDiskPct}%`;
    resHostDiskBar.style.background = getResBarColor(hostDiskPct, hostDiskPct >= 90);
  }
  if (resHostCpuMeta) {
    resHostCpuMeta.textContent =
      `Núcleos CPU: ${host.cpuCores ?? 0} · Disco Total: ${formatResStorageMb(host.totalDiskMb ?? 0)} · ` +
      `Apps: ${formatResStorageMb(host.appsDiskUsedMb ?? 0)} · Shared Store: ${formatResStorageMb(host.sharedStoreDiskMb ?? 0)} · ` +
      `Hilos CPS: ${host.controlPlaneThreads ?? 0}`;
  }

  if (resMariaDbMeta) {
    const dbState = mariadb.healthy
      ? '<span style="color:var(--accent-mint);font-weight:800;">🟢 Activo</span>'
      : '<span style="color:var(--danger,#ff4d6d);font-weight:800;">🔴 Detenido</span>';
    resMariaDbMeta.innerHTML =
      `${dbState} · PID: <strong>${mariadb.pid > 0 ? mariadb.pid : '—'}</strong> · ` +
      `RAM RSS: <strong style="color:var(--accent-mint);">${mariadb.ramUsedMb ?? 0} MB</strong> (Pico: ${mariadb.ramPeakMb ?? 0} MB · InnoDB Buffer: ${mariadb.innoDbBufferMb ?? 32} MB) · ` +
      `CPU: <strong>${Number(mariadb.cpuPercent ?? 0).toFixed(1)}%</strong> · ` +
      `Hilos: <strong>${mariadb.threads ?? 0}</strong> · ` +
      `Disco BD: <strong>${formatResStorageMb(mariadb.diskUsedMb ?? 0)}</strong> · ` +
      `Conexiones activas: <strong>${mariadb.activeConnections ?? 0}</strong>`;
  }

  if (resMariaDbLastLog) {
    const lastLog = String(mariadb.lastLog || '').trim();
    if (!mariadb.healthy && lastLog) {
      resMariaDbLastLog.textContent = `Último log del motor: ${lastLog}`;
      resMariaDbLastLog.classList.remove('hidden');
    } else {
      resMariaDbLastLog.classList.add('hidden');
    }
  }

  if (!resourcesAppsContainer) return;
  if (apps.length === 0) {
    resourcesAppsContainer.innerHTML = `
      <div class="app-item">
        <span style="color: var(--text-muted);">No hay aplicaciones desplegadas todavía. Subí una app en la pestaña "1. Mis Apps".</span>
      </div>
    `;
    return;
  }

  resourcesAppsContainer.innerHTML = apps
    .map((app) => {
      const appNameEsc = escapeResHtml(app.appName);
      const rtLower = String(app.runtime || '').toLowerCase();
      const isStatic = rtLower === 'static' || rtLower.includes('estático') || rtLower.includes('estatico');
      const ramPct = Math.min(100, Math.max(0, Number(app.ramQuotaPct || 0)));
      const ramBarColor = getResBarColor(ramPct, false);

      const statusBadge = app.paused
        ? '<span style="background:rgba(255,179,0,0.18);color:#ffd54f;padding:0.15rem 0.5rem;border-radius:6px;font-size:0.74rem;font-weight:800;">⏸️ PAUSADA</span>'
        : app.alive
        ? `<span style="background:rgba(0,229,163,0.18);color:#00e5a3;padding:0.15rem 0.5rem;border-radius:6px;font-size:0.74rem;font-weight:800;">🟢 ACTIVA · PID ${app.pid}</span>`
        : isStatic
        ? '<span style="background:rgba(24,144,255,0.2);color:#52a9ff;padding:0.15rem 0.5rem;border-radius:6px;font-size:0.74rem;font-weight:800;">🌐 ESTÁTICA (PROXY CPS)</span>'
        : `<span style="background:rgba(255,77,109,0.2);color:#ff7b93;padding:0.15rem 0.5rem;border-radius:6px;font-size:0.74rem;font-weight:800;">🟠 ${escapeResHtml(app.watchdogState || 'DETENIDA')}</span>`;

      const runtimeLabel = rtLower.includes('dotnet') || rtLower.includes('.net')
        ? '.NET 10'
        : rtLower.includes('go')
        ? 'Go (ARM64)'
        : rtLower.includes('node')
        ? 'Node.js'
        : 'Estático';

      const niceLabel =
        Number(app.cpuPriorityNice || 0) === 0
          ? 'Normal (0)'
          : Number(app.cpuPriorityNice) > 0
          ? `Ahorro (+${app.cpuPriorityNice})`
          : `Alta (${app.cpuPriorityNice})`;

      const diskQuotaText =
        Number(app.diskLimitMb || 0) > 0
          ? `${formatResStorageMb(app.diskFreeInQuotaMb)} libres (de ${formatResStorageMb(app.diskLimitMb)})`
          : 'Sin límite de cuota';

      return `
        <div style="background:var(--bg-input);border:1px solid var(--border);border-radius:12px;padding:0.95rem 1.05rem;">
          <div style="display:flex;justify-content:space-between;align-items:flex-start;gap:0.75rem;flex-wrap:wrap;margin-bottom:0.75rem;">
            <div>
              <div style="display:flex;align-items:center;flex-wrap:wrap;gap:0.45rem;">
                <strong style="font-size:1.05rem;color:#fff;font-family:monospace;">${appNameEsc}</strong>
                ${statusBadge}
                <span style="background:rgba(255,255,255,0.08);color:var(--text-muted);padding:0.15rem 0.45rem;border-radius:6px;font-size:0.74rem;font-weight:700;">${escapeResHtml(runtimeLabel)} · ${escapeResHtml((app.role || 'app').toUpperCase())}</span>
              </div>
              <div style="font-size:0.8rem;color:var(--text-muted);margin-top:0.25rem;">
                Puerto :<strong>${app.port || '—'}</strong> ·
                Uptime: <strong>${formatResUptime(app.uptimeSeconds)}</strong>
                ${Number(app.restartCount || 0) > 0 ? ` · Reinicios Watchdog: <strong style="color:var(--amber);">${app.restartCount}</strong>` : ''}
              </div>
            </div>
            <div style="display:flex;gap:0.45rem;flex-wrap:wrap;">
              <button
                type="button"
                class="btn btn-small btn-res-adjust"
                data-app="${appNameEsc}"
              >
                🎛️ Ajustar Recursos
              </button>
              <button
                type="button"
                class="btn btn-secondary btn-small btn-res-toggle"
                data-app="${appNameEsc}"
                data-want-active="${app.paused ? 'true' : 'false'}"
                style="${app.paused ? 'border-color:var(--accent-mint);color:var(--accent-mint);' : 'border-color:var(--amber);color:#ffd54f;'}"
              >
                ${app.paused ? '▶️ Reanudar' : '⏸️ Pausar'}
              </button>
            </div>
          </div>

          <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(210px,1fr));gap:0.7rem;">
            <div style="background:rgba(0,0,0,0.22);border:1px solid var(--border);border-radius:9px;padding:0.6rem 0.75rem;">
              <div style="display:flex;justify-content:space-between;font-size:0.78rem;color:var(--text-muted);margin-bottom:0.25rem;">
                <span>🧠 Memoria RAM</span>
                <strong style="color:#fff;">${ramPct.toFixed(0)}% de cuota</strong>
              </div>
              <div style="font-size:0.9rem;color:#fff;font-weight:700;">
                ${app.ramUsedMb ?? 0} MB usados · <span style="color:var(--accent-mint);">${app.ramFreeInQuotaMb ?? 0} MB libres</span>
              </div>
              <div style="height:7px;background:rgba(255,255,255,0.09);border-radius:99px;overflow:hidden;margin:0.4rem 0 0.25rem;">
                <div style="height:100%;width:${ramPct}%;background:${ramBarColor};transition:width 0.3s ease;"></div>
              </div>
              <div style="font-size:0.74rem;color:var(--text-muted);">
                Límite asignado: <strong>${app.ramLimitMb ?? 256} MB</strong> · Pico: <strong>${app.ramPeakMb ?? 0} MB</strong>
              </div>
            </div>

            <div style="background:rgba(0,0,0,0.22);border:1px solid var(--border);border-radius:9px;padding:0.6rem 0.75rem;">
              <div style="font-size:0.78rem;color:var(--text-muted);margin-bottom:0.25rem;">⚙️ CPU e Hilos</div>
              <div style="font-size:0.9rem;color:#fff;font-weight:700;">
                ${Number(app.cpuPercent ?? 0).toFixed(1)}% CPU · ${app.threads ?? 0} hilos
              </div>
              <div style="font-size:0.74rem;color:var(--text-muted);margin-top:0.35rem;line-height:1.45;">
                Núcleos máx: <strong>${Number(app.cpuCoresLimit || 0) > 0 ? app.cpuCoresLimit : 'Auto (todos)'}</strong> ·
                Prioridad: <strong>${niceLabel}</strong> ·
                Workers: <strong>${app.workerThreads ?? 4}</strong>
              </div>
            </div>

            <div style="background:rgba(0,0,0,0.22);border:1px solid var(--border);border-radius:9px;padding:0.6rem 0.75rem;">
              <div style="font-size:0.78rem;color:var(--text-muted);margin-bottom:0.25rem;">💾 Almacenamiento</div>
              <div style="font-size:0.9rem;color:#fff;font-weight:700;">
                ${formatResStorageMb(app.diskUsedMb ?? 0)} ocupados
              </div>
              <div style="font-size:0.74rem;color:var(--text-muted);margin-top:0.35rem;line-height:1.45;">
                ${diskQuotaText}
              </div>
            </div>
          </div>
        </div>
      `;
    })
    .join('');

  resourcesAppsContainer.querySelectorAll('.btn-res-adjust').forEach((btn) => {
    btn.addEventListener('click', () => openAppResourcesModal(btn.dataset.app));
  });

  resourcesAppsContainer.querySelectorAll('.btn-res-toggle').forEach((btn) => {
    btn.addEventListener('click', () => {
      toggleAppPauseState(btn.dataset.app, btn.dataset.wantActive === 'true', btn);
    });
  });
}

function renderModalAppResources(snapshot) {
  if (!modalAppResources || modalAppResources.classList.contains('hidden') || !activeResourcesModalApp) return;
  const host = (snapshot && snapshot.host) || {};
  const apps = snapshot && Array.isArray(snapshot.apps) ? snapshot.apps : [];
  const app = apps.find((a) => a.appName === activeResourcesModalApp);
  if (!app) return;

  if (resModalAppName) resModalAppName.textContent = app.appName;
  if (resModalRuntimeSubtitle) {
    const rtLow = String(app.runtime || '').toLowerCase();
    const isStaticModal = rtLow === 'static' || rtLow.includes('estático') || rtLow.includes('estatico');
    const statusTxt = app.paused
      ? '⏸️ Pausada'
      : app.alive
      ? `🟢 PID ${app.pid} · Uptime ${formatResUptime(app.uptimeSeconds)}`
      : isStaticModal
      ? '🌐 Sitio Estático (Proxy CPS)'
      : `🟠 ${app.watchdogState || 'Detenida'}`;
    resModalRuntimeSubtitle.textContent =
      `Runtime: ${app.runtime || '—'} · Rol: ${app.role || '—'} · Puerto :${app.port || '—'} · ${statusTxt}`;
  }

  const ramPct = Math.min(100, Math.max(0, Number(app.ramQuotaPct || 0)));
  if (resModalRamUsed) resModalRamUsed.textContent = `${app.ramUsedMb ?? 0} MB`;
  if (resModalRamLimit) resModalRamLimit.textContent = `${app.ramLimitMb ?? 256} MB`;
  if (resModalRamFree) resModalRamFree.textContent = `${app.ramFreeInQuotaMb ?? 0} MB`;
  if (resModalCpuPct) resModalCpuPct.textContent = `${Number(app.cpuPercent ?? 0).toFixed(1)}%`;
  if (resModalThreads) resModalThreads.textContent = `${app.threads ?? 0}`;
  if (resModalDiskUsed) resModalDiskUsed.textContent = formatResStorageMb(app.diskUsedMb ?? 0);
  if (resModalHostFreeRam) resModalHostFreeRam.textContent = `${host.freeRamMb ?? 0} MB`;
  if (resModalRamBar) {
    resModalRamBar.style.width = `${ramPct}%`;
    resModalRamBar.style.background = getResBarColor(ramPct, false);
  }

  if (btnResModalTogglePause) {
    btnResModalTogglePause.textContent = app.paused
      ? '▶️ Reanudar App'
      : '⏸️ Pausar App (Liberar RAM/CPU)';
    btnResModalTogglePause.dataset.wantActive = app.paused ? 'true' : 'false';
  }

  if (resModalNeedsFormInit) {
    resModalNeedsFormInit = false;
    syncCpuCoresOptions(host.cpuCores || 8);

    if (resModalRamRange) {
      const hostMax = Math.max(
        1024,
        Math.min(4096, Math.floor(((Number(host.totalRamMb || 2048) * 0.75) / 32)) * 32)
      );
      resModalRamRange.min = '64';
      resModalRamRange.max = String(Math.max(hostMax, Number(app.ramLimitMb || 256)));
      resModalRamRange.step = '32';
      const initialRam = Math.max(64, Number(app.ramLimitMb || 256));
      resModalRamRange.value = String(initialRam);
      if (resModalRamSliderVal) resModalRamSliderVal.textContent = `${initialRam} MB`;
    }

    setSelectValueSafe(resModalCpuCoresSelect, app.cpuCoresLimit ?? 0, ' núcleos');
    setSelectValueSafe(resModalNiceSelect, app.cpuPriorityNice ?? 0, '');
    setSelectValueSafe(resModalWorkersSelect, app.workerThreads ?? 4, ' hilos');
    setSelectValueSafe(resModalDiskLimitSelect, app.diskLimitMb ?? 0, ' MB');
    if (resModalRestartCheck) resModalRestartCheck.checked = true;
  }
}

async function fetchResourcesSnapshot(preserveError) {
  if (!getToken() || isFetchingResources) return;
  isFetchingResources = true;
  try {
    const res = await fetch('./api/v1/resources', { headers: authHeaders() });
    if (!res.ok) return;
    const data = await res.json();
    lastResourcesSnapshot = data;
    renderResourcesTab(data);
    renderModalAppResources(data);
  } catch (_err) {
    if (!preserveError) {
      // Silencioso en sondeo en segundo plano
    }
  } finally {
    isFetchingResources = false;
  }
}

async function openAppResourcesModal(appName) {
  if (!modalAppResources || !appName) return;
  activeResourcesModalApp = appName;
  resModalNeedsFormInit = true;
  modalAppResources.classList.remove('hidden');
  updateResourcesPollTimer();

  if (lastResourcesSnapshot) {
    renderModalAppResources(lastResourcesSnapshot);
  }
  await fetchResourcesSnapshot(true);
}

function closeAppResourcesModal() {
  if (modalAppResources) modalAppResources.classList.add('hidden');
  activeResourcesModalApp = '';
  resModalNeedsFormInit = false;
  updateResourcesPollTimer();
}

async function toggleAppPauseState(appName, wantActive, triggerBtn) {
  if (!appName) return;
  const origText = triggerBtn ? triggerBtn.textContent : '';
  let toggledOk = false;
  if (triggerBtn) {
    triggerBtn.disabled = true;
    triggerBtn.textContent = wantActive ? '⏳ Reanudando...' : '⏳ Pausando...';
  }
  try {
    const res = await fetch(`./api/v1/projects/${encodeURIComponent(appName)}/resources/toggle`, {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ active: Boolean(wantActive) })
    });
    const data = await res.json();
    if (res.ok) {
      toggledOk = true;
      if (data.resources) {
        lastResourcesSnapshot = data.resources;
        renderResourcesTab(data.resources);
        renderModalAppResources(data.resources);
      } else {
        await fetchResourcesSnapshot(false);
      }
      loadProjects();
    } else {
      alert(data.error || 'No se pudo cambiar el estado de ejecución de la app');
    }
  } catch (_err) {
    alert('Error de conexión al pausar o reanudar la aplicación');
  } finally {
    if (triggerBtn) {
      triggerBtn.disabled = false;
      if (!toggledOk && origText) triggerBtn.textContent = origText;
    }
  }
}

if (btnRefreshResources) {
  btnRefreshResources.addEventListener('click', async () => {
    btnRefreshResources.disabled = true;
    const prevText = btnRefreshResources.textContent;
    btnRefreshResources.textContent = '⏳ Actualizando...';
    try {
      await fetchResourcesSnapshot(false);
    } finally {
      btnRefreshResources.disabled = false;
      btnRefreshResources.textContent = prevText;
    }
  });
}

if (btnRestartMariaDb) {
  btnRestartMariaDb.addEventListener('click', async () => {
    btnRestartMariaDb.disabled = true;
    const origText = btnRestartMariaDb.textContent;
    btnRestartMariaDb.textContent = '⏳ Reiniciando...';
    try {
      const res = await fetch('./api/v1/db/restart', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({})
      });
      const data = await res.json().catch(() => ({}));
      await fetchResourcesSnapshot(false);
      loadDatabases();
      if (!res.ok) {
        alert(data.message || data.error || 'No se pudo reiniciar MariaDB.');
      }
    } catch (_e) {
      alert('Error de conexión intentando reiniciar MariaDB.');
    } finally {
      btnRestartMariaDb.disabled = false;
      btnRestartMariaDb.textContent = origText;
    }
  });
}

if (resModalRamRange) {
  resModalRamRange.addEventListener('input', () => {
    if (resModalRamSliderVal) resModalRamSliderVal.textContent = `${resModalRamRange.value} MB`;
  });
}

if (btnResRamMinus && resModalRamRange) {
  btnResRamMinus.addEventListener('click', () => {
    const min = Number(resModalRamRange.min || 64);
    const cur = Number(resModalRamRange.value || 256);
    const next = Math.max(min, cur - 64);
    resModalRamRange.value = String(next);
    if (resModalRamSliderVal) resModalRamSliderVal.textContent = `${next} MB`;
  });
}

if (btnResRamPlus && resModalRamRange) {
  btnResRamPlus.addEventListener('click', () => {
    const max = Number(resModalRamRange.max || 2048);
    const cur = Number(resModalRamRange.value || 256);
    const next = Math.min(max, cur + 64);
    resModalRamRange.value = String(next);
    if (resModalRamSliderVal) resModalRamSliderVal.textContent = `${next} MB`;
  });
}

if (btnResModalTogglePause) {
  btnResModalTogglePause.addEventListener('click', () => {
    if (!activeResourcesModalApp) return;
    const wantActive = btnResModalTogglePause.dataset.wantActive === 'true';
    toggleAppPauseState(activeResourcesModalApp, wantActive, btnResModalTogglePause);
  });
}

if (btnSaveResModal) {
  btnSaveResModal.addEventListener('click', async () => {
    if (!activeResourcesModalApp) return;
    btnSaveResModal.disabled = true;
    const prevText = btnSaveResModal.textContent;
    btnSaveResModal.textContent = '⏳ Aplicando recursos...';
    try {
      const payload = {
        maxRamMb: Number(resModalRamRange ? resModalRamRange.value : 256),
        cpuCoresLimit: Number(resModalCpuCoresSelect ? resModalCpuCoresSelect.value : 0),
        cpuPriorityNice: Number(resModalNiceSelect ? resModalNiceSelect.value : 0),
        workerThreads: Number(resModalWorkersSelect ? resModalWorkersSelect.value : 4),
        maxDiskMb: Number(resModalDiskLimitSelect ? resModalDiskLimitSelect.value : 0),
        restartToApply: resModalRestartCheck ? Boolean(resModalRestartCheck.checked) : true
      };

      const res = await fetch(`./api/v1/projects/${encodeURIComponent(activeResourcesModalApp)}/resources`, {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      });
      const data = await res.json();
      if (res.ok) {
        if (data.resources) {
          lastResourcesSnapshot = data.resources;
          renderResourcesTab(data.resources);
        } else {
          await fetchResourcesSnapshot(false);
        }
        loadProjects();
        fetchExpertConfig();
        const savedName = activeResourcesModalApp;
        closeAppResourcesModal();
        showResultModal({
          type: 'success',
          title: '¡Recursos Actualizados!',
          desc:
            data.message ||
            `La aplicación "${savedName}" quedó configurada con ${payload.maxRamMb} MB de RAM máxima.`,
          pill: payload.restartToApply
            ? '🔄 Proceso reiniciado con los nuevos límites'
            : '💾 Límites guardados (se aplicarán en el próximo inicio)'
        });
      } else {
        alert(data.error || 'No se pudieron guardar los recursos de la app');
      }
    } catch (_err) {
      alert('Error de conexión guardando recursos de la aplicación');
    } finally {
      btnSaveResModal.disabled = false;
      btnSaveResModal.textContent = prevText;
    }
  });
}

if (btnCloseResModalTop) btnCloseResModalTop.addEventListener('click', closeAppResourcesModal);
if (btnCancelResModal) btnCancelResModal.addEventListener('click', closeAppResourcesModal);

// ============================================================================
// 7. MODO PC (PUENTE DBEAVER), BASES DE DATOS Y EXPORTAR/IMPORTAR .SQL
// ============================================================================

function renderBridgeStatus(rawPayload) {
  const bridge = rawPayload && rawPayload.bridge ? rawPayload.bridge : rawPayload;
  if (!bridge) return;
  dbeaverSwitch.checked = Boolean(bridge.enabled);

  if (bridge.enabled) {
    bridgeStateTitle.textContent = 'Modo PC: PRENDIDO (Listo para conectar)';
    bridgeStateTitle.style.color = '#00e5a3';
    const modeLabel =
      bridge.mode === 'session'
        ? 'Se apaga solo cuando cierres esta pestaña'
        : `Se apaga solo en ${Math.ceil((bridge.remainingSeconds || 0) / 60)} min`;
    bridgeTimerText.textContent = `${modeLabel} · Compus conectadas: ${bridge.activeConnections ?? 0}`;
    dbeaverConnectionBox.classList.remove('hidden');

    const dbHostEl = document.getElementById('dbHostVal');
    const dbPortEl = document.getElementById('dbPortVal');
    const dbNameEl = document.getElementById('dbNameVal');
    const dbUserEl = document.getElementById('dbUserVal');
    const dbPassEl = document.getElementById('dbPassVal');
    const dbAllowedIpEl = document.getElementById('dbAllowedIpVal');
    const dbActiveConnsEl = document.getElementById('dbActiveConnsVal');

    if (dbHostEl) dbHostEl.textContent = bridge.host || window.location.hostname || '127.0.0.1';
    if (dbPortEl) dbPortEl.textContent = bridge.port || 3306;
    if (dbNameEl) dbNameEl.textContent = bridge.database || 'cajitapaas';
    if (dbUserEl) dbUserEl.textContent = bridge.user || 'cajita_admin';
    if (dbPassEl) dbPassEl.textContent = bridge.password || 'cajitapaas2026';
    if (dbAllowedIpEl) dbAllowedIpEl.textContent = bridge.allowedIp || 'Cualquier PC de tu red Wi-Fi';
    if (dbActiveConnsEl) dbActiveConnsEl.textContent = bridge.activeConnections ?? 0;
  } else {
    bridgeStateTitle.textContent = 'Modo PC: APAGADO (Protegido)';
    bridgeStateTitle.style.color = '#f5f9fc';
    bridgeTimerText.textContent = 'Nadie desde afuera puede conectarse ahora mismo.';
    dbeaverConnectionBox.classList.add('hidden');
  }
}

async function fetchBridgeStatus() {
  if (!getToken()) return;
  try {
    const res = await fetch('./api/v1/db/bridge/status', { headers: authHeaders() });
    if (res.ok) {
      renderBridgeStatus(await res.json());
    }
  } catch (_e) {}
}

function startHeartbeatLoop() {
  stopHeartbeatLoop();
  heartbeatTimer = setInterval(async () => {
    if (!getToken() || !dbeaverSwitch.checked) return;
    try {
      const res = await fetch('./api/v1/db/bridge/heartbeat', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({})
      });
      if (res.ok) {
        const data = await res.json();
        renderBridgeStatus(data.bridge);
      }
    } catch (_e) {}
  }, 15000);
}

function stopHeartbeatLoop() {
  if (heartbeatTimer) {
    clearInterval(heartbeatTimer);
    heartbeatTimer = null;
  }
}

dbeaverSwitch.addEventListener('change', async () => {
  const enabled = dbeaverSwitch.checked;
  const rawMode = bridgeModeSelect.value;
  const isTtl = rawMode.startsWith('ttl:');
  const mode = isTtl ? 'ttl' : 'session';
  const ttlMinutes = isTtl ? Number(rawMode.split(':')[1]) : 15;
  const restrictToMyIp = bridgeRestrictIp.value === 'true';

  try {
    const res = await fetch('./api/v1/db/bridge/toggle', {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled, mode, ttlMinutes, restrictToMyIp })
    });
    const data = await res.json();
    if (res.ok && data.bridge) {
      renderBridgeStatus(data.bridge);
      if (data.bridge.enabled) startHeartbeatLoop();
      else stopHeartbeatLoop();
    } else {
      dbeaverSwitch.checked = !enabled;
    }
  } catch (_err) {
    dbeaverSwitch.checked = !enabled;
  }
});

window.addEventListener('pagehide', () => {
  if (dbeaverSwitch.checked && bridgeModeSelect.value === 'session' && getToken()) {
    fetch('./api/v1/db/bridge/heartbeat', {
      method: 'POST',
      keepalive: true,
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ closeNow: true })
    }).catch(() => {});
  }
});

async function loadDatabases() {
  try {
    const res = await fetch('./api/v1/db/databases', { headers: authHeaders() });
    if (!res.ok) return;
    const data = await res.json();
    dbsTableBody.innerHTML = '';

    if (!data.databases) return;
    for (const db of data.databases) {
      const tr = document.createElement('tr');
      tr.innerHTML = `
        <td><strong style="font-family:monospace;color:var(--accent-mint);">${db.name}</strong></td>
        <td>${db.isSystem ? 'Interna' : 'De tus Apps'}</td>
        <td>${db.tables && db.tables.length ? db.tables.join(', ') : '<em>Vacía</em>'}</td>
        <td>
          <button type="button" class="btn btn-secondary btn-small btn-row-export-sql" data-db="${db.name}" style="padding:0.3rem 0.65rem;min-height:34px;font-size:0.8rem;">
            📥 Backup .SQL
          </button>
        </td>
      `;
      dbsTableBody.appendChild(tr);
    }

    dbsTableBody.querySelectorAll('.btn-row-export-sql').forEach((btn) => {
      btn.addEventListener('click', () => exportDatabaseToSqlFile(btn.dataset.db));
    });
  } catch (_err) {}
}

const exportDbNameInput = document.getElementById('exportDbNameInput');
const btnExportDbSql = document.getElementById('btnExportDbSql');
const importDbNameInput = document.getElementById('importDbNameInput');
const sqlFileInput = document.getElementById('sqlFileInput');
const sqlFileDropzone = document.getElementById('sqlFileDropzone');
const sqlFileChosenText = document.getElementById('sqlFileChosenText');
const btnImportDbSql = document.getElementById('btnImportDbSql');

async function exportDatabaseToSqlFile(dbName) {
  const targetDb = (dbName || (exportDbNameInput ? exportDbNameInput.value : '') || 'cajitapaas').trim();
  if (!targetDb) return;
  if (btnExportDbSql) {
    btnExportDbSql.disabled = true;
    btnExportDbSql.textContent = `⏳ Generando backup de "${targetDb}"...`;
  }
  try {
    const res = await fetch(`./api/v1/db/export?database=${encodeURIComponent(targetDb)}`, {
      headers: authHeaders()
    });
    const data = await res.json();
    if (!res.ok || !data.sql) {
      alert(data.error || `No se pudo exportar la base "${targetDb}".`);
      return;
    }
    const blob = new Blob([data.sql], { type: 'application/sql;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = data.filename || `${targetDb}_backup.sql`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  } catch (_err) {
    alert('Error de conexión al exportar la base de datos.');
  } finally {
    if (btnExportDbSql) {
      btnExportDbSql.disabled = false;
      btnExportDbSql.textContent = '📥 Descargar Backup (.SQL)';
    }
  }
}

if (btnExportDbSql) {
  btnExportDbSql.addEventListener('click', () => {
    exportDatabaseToSqlFile(exportDbNameInput ? exportDbNameInput.value : 'cajitapaas');
  });
}

if (sqlFileDropzone && sqlFileInput) {
  sqlFileDropzone.addEventListener('click', () => sqlFileInput.click());
  sqlFileInput.addEventListener('change', () => {
    const f = sqlFileInput.files && sqlFileInput.files[0];
    if (f) {
      sqlFileChosenText.textContent = `📄 Archivo listo: ${f.name}`;
    } else {
      sqlFileChosenText.textContent = '📄 Tocá para elegir tu archivo .SQL';
    }
  });
}

if (btnImportDbSql) {
  btnImportDbSql.addEventListener('click', async () => {
    const file = sqlFileInput && sqlFileInput.files && sqlFileInput.files[0];
    if (!file) {
      if (sqlFileInput) sqlFileInput.click();
      return;
    }
    const targetDb = (importDbNameInput ? importDbNameInput.value.trim() : '') || 'cajitapaas';
    btnImportDbSql.disabled = true;
    btnImportDbSql.textContent = `⏳ Importando en "${targetDb}"...`;
    try {
      const sqlContent = await file.text();
      const res = await fetch('./api/v1/db/import', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ database: targetDb, sql: sqlContent })
      });
      const data = await res.json();
      if (res.ok) {
        sqlFileInput.value = '';
        if (sqlFileChosenText) sqlFileChosenText.textContent = '📄 Tocá para elegir tu archivo .SQL';
        loadDatabases();
        launchConfetti();
        showResultModal({
          type: 'success',
          title: `¡Archivo .SQL Importado en "${targetDb}"!`,
          desc: data.message || 'Todas las tablas y registros del archivo fueron cargados en MariaDB.',
          pill: '🗄️ Base de datos lista para tus aplicaciones'
        });
      } else {
        alert(data.error || 'Error al importar el archivo .SQL');
      }
    } catch (_err) {
      alert('Error leyendo o enviando el archivo .SQL');
    } finally {
      btnImportDbSql.disabled = false;
      btnImportDbSql.textContent = '📤 Subir e Importar .SQL';
    }
  });
}

btnCreateDb.addEventListener('click', async () => {
  const dbName = document.getElementById('newDbName').value.trim();
  const appUser = document.getElementById('newDbUser').value.trim();
  const appPassword = document.getElementById('newDbPass').value;

  if (!dbName) return;

  btnCreateDb.disabled = true;
  btnCreateDb.textContent = '⏳ Creando...';

  try {
    const res = await fetch('./api/v1/db/databases', {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ dbName, appUser, appPassword })
    });
    if (res.ok) {
      document.getElementById('newDbName').value = '';
      document.getElementById('newDbUser').value = '';
      document.getElementById('newDbPass').value = '';
      loadDatabases();
      fetchBridgeStatus();
      showResultModal({
        type: 'success',
        title: `¡Base "${dbName}" creada!`,
        desc: 'Ya está lista para guardar datos de tu aplicación.',
        pill: '✨ Disponible en tu servidor'
      });
    }
  } finally {
    btnCreateDb.disabled = false;
    btnCreateDb.textContent = '✨ Crear Base de Datos';
  }
});

btnRunSql.addEventListener('click', async () => {
  const database = document.getElementById('sqlTargetDb').value.trim();
  const sql = document.getElementById('sqlEditor').value;
  const wrapper = document.getElementById('sqlTableWrapper');

  try {
    const res = await fetch('./api/v1/db/query', {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ database, sql })
    });
    const data = await res.json();
    wrapper.innerHTML = '';

    if (Array.isArray(data.rows) && data.rows.length > 0) {
      const cols = data.columns?.length ? data.columns : Object.keys(data.rows[0]);
      const table = document.createElement('table');
      table.innerHTML = `
        <thead>
          <tr>${cols.map((c) => `<th>${c}</th>`).join('')}</tr>
        </thead>
        <tbody>
          ${data.rows
            .map(
              (row) =>
                `<tr>${cols
                  .map((c) => `<td>${row[c] !== null && row[c] !== undefined ? String(row[c]) : '-'}</td>`)
                  .join('')}</tr>`
            )
            .join('')}
        </tbody>
      `;
      wrapper.appendChild(table);
    } else {
      wrapper.innerHTML =
        '<p style="color: var(--text-muted); margin-top: 0.5rem;">Consulta ejecutada (sin filas para mostrar).</p>';
    }
  } catch (_err) {}
});

// ============================================================================
// 8. CONFIGURACIÓN DEL TÚNEL CLOUDFLARE Y OBTENCIÓN DE LA URL PÚBLICA
// ============================================================================

const topLanUrl = document.getElementById('topLanUrl');
const topLanIpVal = document.getElementById('topLanIpVal');
const topLanPortVal = document.getElementById('topLanPortVal');
const btnCopyLanUrl = document.getElementById('btnCopyLanUrl');

const topTunnelUrl = document.getElementById('topTunnelUrl');
const topTunnelBadge = document.getElementById('topTunnelBadge');
const btnCopyTunnelUrl = document.getElementById('btnCopyTunnelUrl');
const btnGoTunnelTab = document.getElementById('btnGoTunnelTab');

const tunnelPublicUrlVal = document.getElementById('tunnelPublicUrlVal');
const tunnelAdminUrlVal = document.getElementById('tunnelAdminUrlVal');
const tunnelLanUrlVal = document.getElementById('tunnelLanUrlVal');
const tunnelRealStatusBadge = document.getElementById('tunnelRealStatusBadge');
const tunnelEnabledSwitch = document.getElementById('tunnelEnabledSwitch');
const tunnelToggleTitle = document.getElementById('tunnelToggleTitle');
const tunnelToggleSubtitle = document.getElementById('tunnelToggleSubtitle');
const tunnelErrorBanner = document.getElementById('tunnelErrorBanner');
const tunnelTokenSavedBadge = document.getElementById('tunnelTokenSavedBadge');
const tunnelLogsPre = document.getElementById('tunnelLogsPre');
const btnRefreshTunnelStatus = document.getElementById('btnRefreshTunnelStatus');
const btnCopyOrigin8080 = document.getElementById('btnCopyOrigin8080');

const btnRegenerateQuickTunnel = document.getElementById('btnRegenerateQuickTunnel');
const btnSaveCustomTunnel = document.getElementById('btnSaveCustomTunnel');
const inputCustomDomain = document.getElementById('inputCustomDomain');
const inputTunnelToken = document.getElementById('inputTunnelToken');
const inputTunnelProtocol = document.getElementById('inputTunnelProtocol');

let tunnelHasSavedToken = false;

function renderTunnelInfo(tunnel) {
  if (!tunnel) return;
  const lanIp = tunnel.lanIp || window.location.hostname || '127.0.0.1';
  const lanPort = tunnel.lanPort || window.location.port || 4000;
  const lanAdminUrl = tunnel.lanAdminUrl || `http://${lanIp}:${lanPort}`;
  const lanAppsGatewayUrl = tunnel.lanUrl || `http://${lanIp}:8080`;

  const enabled = tunnel.enabled !== false;
  const status = String(tunnel.status || (enabled ? 'connecting' : 'disabled'));
  tunnelHasSavedToken = Boolean(tunnel.hasToken);

  if (tunnelEnabledSwitch) {
    tunnelEnabledSwitch.checked = enabled;
  }
  if (tunnelToggleTitle) {
    tunnelToggleTitle.textContent = enabled
      ? 'Túnel Público a Internet: ENCENDIDO'
      : 'Túnel Público a Internet: APAGADO (Solo Red Local)';
    tunnelToggleTitle.style.color = enabled ? 'var(--accent-mint)' : '#f5f9fc';
  }
  if (tunnelToggleSubtitle) {
    tunnelToggleSubtitle.textContent = enabled
      ? 'Apagalo si querés trabajar únicamente dentro de tu red Wi-Fi local sin exponer nada a Internet.'
      : 'Tus apps siguen funcionando en tu Wi-Fi local, pero no están expuestas a Internet.';
  }

  if (tunnelRealStatusBadge) {
    if (!enabled || status === 'disabled') {
      tunnelRealStatusBadge.textContent = '⚪ APAGADO (SOLO LAN)';
      tunnelRealStatusBadge.style.color = 'var(--text-muted)';
      tunnelRealStatusBadge.style.borderColor = 'var(--border)';
      tunnelRealStatusBadge.style.background = 'rgba(255,255,255,0.06)';
    } else if (status === 'online') {
      tunnelRealStatusBadge.textContent = '🟢 CONECTADO A CLOUDFLARE';
      tunnelRealStatusBadge.style.color = 'var(--accent-mint)';
      tunnelRealStatusBadge.style.borderColor = 'rgba(0, 229, 163, 0.45)';
      tunnelRealStatusBadge.style.background = 'rgba(0, 229, 163, 0.14)';
    } else if (status === 'error' || status === 'binary_missing') {
      tunnelRealStatusBadge.textContent = '🔴 ERROR DE CONEXIÓN';
      tunnelRealStatusBadge.style.color = '#ffb3c1';
      tunnelRealStatusBadge.style.borderColor = 'var(--danger)';
      tunnelRealStatusBadge.style.background = 'var(--danger-bg)';
    } else {
      tunnelRealStatusBadge.textContent = status === 'reconnecting' ? '🟠 RECONECTANDO...' : '🟡 CONECTANDO...';
      tunnelRealStatusBadge.style.color = 'var(--amber)';
      tunnelRealStatusBadge.style.borderColor = 'var(--amber)';
      tunnelRealStatusBadge.style.background = 'var(--amber-bg)';
    }
  }

  if (tunnelErrorBanner) {
    if (enabled && tunnel.lastError) {
      tunnelErrorBanner.textContent = `⚠️ Último error de Cloudflared: ${tunnel.lastError}`;
      tunnelErrorBanner.classList.remove('hidden');
    } else {
      tunnelErrorBanner.textContent = '';
      tunnelErrorBanner.classList.add('hidden');
    }
  }

  if (topLanUrl) {
    topLanUrl.textContent = lanAdminUrl;
    topLanUrl.href = lanAdminUrl;
  }
  if (topLanIpVal) topLanIpVal.textContent = lanIp;
  if (topLanPortVal) topLanPortVal.textContent = `${lanPort} (Panel) / 8080 y 3001 (Tus Apps)`;

  const rawPub = tunnel.publicUrl || '';
  const hasRealPublicUrl = enabled && (rawPub.startsWith('http://') || rawPub.startsWith('https://'));
  const displayPub = rawPub || `En tu Wi-Fi: ${lanAppsGatewayUrl}`;

  if (topTunnelUrl) {
    topTunnelUrl.textContent = displayPub;
    topTunnelUrl.href = hasRealPublicUrl ? rawPub : lanAppsGatewayUrl;
  }
  if (topTunnelBadge) {
    if (!enabled) {
      topTunnelBadge.textContent = 'SOLO RED LOCAL (APAGADO)';
    } else {
      topTunnelBadge.textContent =
        tunnel.mode === 'token' ? 'DOMINIO PROPIO FIJO' : 'MODO GRATIS (TryCloudflare)';
    }
  }
  if (tunnelPublicUrlVal) tunnelPublicUrlVal.textContent = displayPub;
  if (tunnelAdminUrlVal) tunnelAdminUrlVal.textContent = tunnel.adminUrl || lanAdminUrl;
  if (tunnelLanUrlVal) tunnelLanUrlVal.textContent = `${lanAppsGatewayUrl} (Apps) · ${lanAdminUrl} (Panel)`;

  if (inputCustomDomain && tunnel.customDomain && !inputCustomDomain.value && document.activeElement !== inputCustomDomain) {
    inputCustomDomain.value = tunnel.customDomain;
  }
  if (inputTunnelProtocol && tunnel.protocol) {
    inputTunnelProtocol.value = tunnel.protocol;
  }
  if (tunnelTokenSavedBadge) {
    if (tunnel.hasToken) {
      tunnelTokenSavedBadge.textContent = `🔒 Token guardado (${tunnel.tokenPreview || '••••'})`;
      tunnelTokenSavedBadge.classList.remove('hidden');
    } else {
      tunnelTokenSavedBadge.classList.add('hidden');
    }
  }
  if (tunnelLogsPre && typeof tunnel.logs === 'string') {
    tunnelLogsPre.textContent = tunnel.logs.trim()
      ? tunnel.logs
      : enabled
      ? 'Esperando salida de cloudflared...'
      : 'Túnel apagado (Modo Solo Red Local Wi-Fi).';
    tunnelLogsPre.scrollTop = tunnelLogsPre.scrollHeight;
  }
}

async function fetchTunnelStatus() {
  if (!getToken()) return;
  try {
    const res = await fetch('./api/v1/tunnel/status', { headers: authHeaders() });
    if (res.ok) {
      const data = await res.json();
      renderTunnelInfo(data);
    }
  } catch (_e) {}
}

if (tunnelEnabledSwitch) {
  tunnelEnabledSwitch.addEventListener('change', async () => {
    const enabled = tunnelEnabledSwitch.checked;
    try {
      const res = await fetch('./api/v1/tunnel/toggle', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled })
      });
      const data = await res.json();
      if (res.ok && data.tunnel) {
        renderTunnelInfo(data.tunnel);
      } else {
        tunnelEnabledSwitch.checked = !enabled;
      }
    } catch (_err) {
      tunnelEnabledSwitch.checked = !enabled;
    }
  });
}

const btnCopyTunnelLogs = document.getElementById('btnCopyTunnelLogs');

if (btnRefreshTunnelStatus) {
  btnRefreshTunnelStatus.addEventListener('click', async () => {
    btnRefreshTunnelStatus.disabled = true;
    btnRefreshTunnelStatus.textContent = '⏳ Actualizando...';
    await fetchTunnelStatus();
    btnRefreshTunnelStatus.disabled = false;
    btnRefreshTunnelStatus.textContent = '🔄 Actualizar Estado / Logs';
  });
}

if (btnCopyTunnelLogs) {
  btnCopyTunnelLogs.addEventListener('click', async () => {
    const text = tunnelLogsPre ? tunnelLogsPre.textContent || '' : '';
    const ok = await copyTextToClipboard(text);
    btnCopyTunnelLogs.textContent = ok ? '✅ ¡Logs Copiados!' : '⚠️ Error al copiar';
    setTimeout(() => {
      btnCopyTunnelLogs.textContent = '📋 Copiar Logs';
    }, 1800);
  });
}

if (btnCopyOrigin8080) {
  btnCopyOrigin8080.addEventListener('click', async () => {
    const ok = await copyTextToClipboard('http://127.0.0.1:8080');
    btnCopyOrigin8080.textContent = ok ? '✅ ¡Copiado!' : '⚠️ Error al copiar';
    setTimeout(() => {
      btnCopyOrigin8080.textContent = '📋 Copiar';
    }, 1500);
  });
}

if (btnCopyLanUrl) {
  btnCopyLanUrl.addEventListener('click', async () => {
    const urlText = topLanUrl ? topLanUrl.textContent.trim() : '';
    const ok = await copyTextToClipboard(urlText);
    btnCopyLanUrl.textContent = ok ? '✅ ¡IP:Puerto Copiado!' : '⚠️ Error al copiar';
    setTimeout(() => {
      btnCopyLanUrl.textContent = '📋 Copiar IP:Puerto Local';
    }, 2000);
  });
}

if (btnCopyTunnelUrl) {
  btnCopyTunnelUrl.addEventListener('click', async () => {
    const urlText = topTunnelUrl ? topTunnelUrl.textContent.trim() : '';
    const ok = await copyTextToClipboard(urlText);
    btnCopyTunnelUrl.textContent = ok ? '✅ ¡Link Copiado!' : '⚠️ Error al copiar';
    setTimeout(() => {
      btnCopyTunnelUrl.textContent = '📋 Copiar Link Público';
    }, 2000);
  });
}

if (btnGoTunnelTab) {
  btnGoTunnelTab.addEventListener('click', () => {
    const tabBtn = document.querySelector('[data-tab="tab-tunnel"]');
    if (tabBtn) tabBtn.click();
  });
}

if (btnRegenerateQuickTunnel) {
  btnRegenerateQuickTunnel.addEventListener('click', async () => {
    btnRegenerateQuickTunnel.disabled = true;
    btnRegenerateQuickTunnel.textContent = '⏳ Solicitando nueva URL a Cloudflare...';
    const protocol = inputTunnelProtocol ? inputTunnelProtocol.value : 'http2';
    try {
      const res = await fetch('./api/v1/tunnel/config', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode: 'quick', protocol })
      });
      const data = await res.json();
      if (res.ok && data.tunnel) {
        renderTunnelInfo(data.tunnel);
        launchConfetti();
        showResultModal({
          type: 'success',
          title: '¡Nueva URL Pública Generada!',
          desc: `Tu servidor ya responde en: ${data.tunnel.publicUrl}`,
          pill: '🌐 Túnel Cloudflare activo sin CGNAT'
        });
      }
    } finally {
      btnRegenerateQuickTunnel.disabled = false;
      btnRegenerateQuickTunnel.textContent = '🔄 Generar Nuevo Link Gratis (*.trycloudflare.com)';
    }
  });
}

if (btnSaveCustomTunnel) {
  btnSaveCustomTunnel.addEventListener('click', async () => {
    const customDomain = inputCustomDomain ? inputCustomDomain.value.trim() : '';
    const token = inputTunnelToken ? inputTunnelToken.value.trim() : '';
    const protocol = inputTunnelProtocol ? inputTunnelProtocol.value : 'http2';
    if (!token && !tunnelHasSavedToken) {
      showResultModal({
        type: 'warning',
        title: 'Falta el Token de Cloudflare',
        desc: 'Pegá el token que te da el panel de Cloudflare Zero Trust para vincular tu dominio fijo.',
        pill: 'Tu túnel actual sigue funcionando sin cambios.'
      });
      return;
    }

    btnSaveCustomTunnel.disabled = true;
    btnSaveCustomTunnel.textContent = '⏳ Conectando Dominio Fijo...';
    try {
      const res = await fetch('./api/v1/tunnel/config', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode: 'token', customDomain, token, protocol })
      });
      const data = await res.json();
      if (res.ok && data.tunnel) {
        if (inputTunnelToken) inputTunnelToken.value = '';
        renderTunnelInfo(data.tunnel);
        if (data.tunnel.status === 'error' || data.tunnel.lastError) {
          showResultModal({
            type: 'warning',
            title: 'Hubo un problema al conectar el Token',
            desc: data.tunnel.lastError || 'Cloudflare rechazó el token ingresado.',
            pill: 'Revisá el visor de Diagnóstico abajo para más detalles.'
          });
        } else {
          launchConfetti();
          showResultModal({
            type: 'success',
            title: '¡Dominio Fijo Configurado!',
            desc: `Tu CajitaPaaS se está conectando en ${data.tunnel.publicUrl}. Estado: ${data.tunnel.status === 'online' ? 'CONECTADO' : 'Conectando...'}`,
            pill: '🔒 Verificá el estado verde en el panel de diagnóstico'
          });
        }
      } else {
        showResultModal({
          type: 'warning',
          title: 'No se pudo guardar el Túnel',
          desc: data.error || 'Error al configurar el túnel con Token.',
          pill: 'Verificá tu Token y volvé a intentarlo.'
        });
      }
    } finally {
      btnSaveCustomTunnel.disabled = false;
      btnSaveCustomTunnel.textContent = '💾 Guardar Token y Conectar Dominio Fijo';
    }
  });
}

// ============================================================================
// 8.5 SUPERVIVENCIA DE RED WI-FI (FAILOVER A HOTSPOT / FAILBACK A ROUTER)
// ============================================================================

const failoverSwitch = document.getElementById('failoverSwitch');
const failoverIntervalSelect = document.getElementById('failoverIntervalSelect');
const failoverStateTitle = document.getElementById('failoverStateTitle');
const failoverStateSubtitle = document.getElementById('failoverStateSubtitle');
const failoverRadioBadge = document.getElementById('failoverRadioBadge');

function renderFailoverStatus(payload) {
  const info = payload && payload.failover ? payload.failover : payload;
  if (!info || !failoverSwitch) return;

  const enabled = Boolean(info.enabled);
  const pollMinutes = Number(info.pollIntervalMinutes || 10);
  const state = String(info.state || (enabled ? 'NORMAL_WIFI_STA' : 'DISABLED'));

  failoverSwitch.checked = enabled;
  if (failoverIntervalSelect) {
    const valStr = String(pollMinutes);
    if ([...failoverIntervalSelect.options].some((o) => o.value === valStr)) {
      failoverIntervalSelect.value = valStr;
    }
  }

  if (!enabled || state === 'DISABLED') {
    if (failoverStateTitle) {
      failoverStateTitle.textContent = 'Supervivencia Wi-Fi: DESACTIVADA';
      failoverStateTitle.style.color = '#f5f9fc';
    }
    if (failoverStateSubtitle) {
      failoverStateSubtitle.textContent =
        'El celular no encenderá la Zona Wi-Fi automáticamente si se corta el router.';
    }
    if (failoverRadioBadge) {
      failoverRadioBadge.textContent = '⚪ Monitoreo automático apagado';
      failoverRadioBadge.style.color = 'var(--text-muted)';
    }
    return;
  }

  if (failoverStateTitle) {
    failoverStateTitle.textContent = 'Supervivencia Wi-Fi: ACTIVADA (Auto-Hotspot Root)';
    failoverStateTitle.style.color = '#00e5a3';
  }
  if (failoverStateSubtitle) {
    failoverStateSubtitle.textContent = `Sondeo en Modo Ciego cada ${pollMinutes} min (ventana de reconexión: ${
      info.reconnectWindowSeconds || 30
    }s).`;
  }

  if (failoverRadioBadge) {
    if (state === 'FAILOVER_SOFTAP_ACTIVE') {
      failoverRadioBadge.textContent = '🟠 MODO EMERGENCIA: Emitiendo Zona Wi-Fi (Hotspot Activo)';
      failoverRadioBadge.style.color = 'var(--amber)';
    } else if (state === 'PROBING_ROUTER_FAILBACK') {
      failoverRadioBadge.textContent = '🔵 SONDEANDO ROUTER: Buscando red Wi-Fi del local (30s)...';
      failoverRadioBadge.style.color = '#52a9ff';
    } else {
      failoverRadioBadge.textContent = '🟢 Conectado al Router Wi-Fi (Modo Normal STA)';
      failoverRadioBadge.style.color = 'var(--accent-mint)';
    }
  }
}

async function fetchFailoverStatus() {
  if (!getToken()) return;
  try {
    const res = await fetch('./api/v1/network/failover/status', { headers: authHeaders() });
    if (res.ok) {
      renderFailoverStatus(await res.json());
    }
  } catch (_e) {}
}

async function pushFailoverConfig() {
  if (!failoverSwitch) return;
  const enabled = failoverSwitch.checked;
  const pollIntervalMinutes = failoverIntervalSelect ? Number(failoverIntervalSelect.value || 10) : 10;

  try {
    const res = await fetch('./api/v1/network/failover/toggle', {
      method: 'POST',
      headers: { ...authHeaders(), 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled, pollIntervalMinutes })
    });
    const data = await res.json();
    if (res.ok) {
      renderFailoverStatus(data);
    } else {
      failoverSwitch.checked = !enabled;
    }
  } catch (_err) {
    failoverSwitch.checked = !enabled;
  }
}

if (failoverSwitch) {
  failoverSwitch.addEventListener('change', pushFailoverConfig);
}
if (failoverIntervalSelect) {
  failoverIntervalSelect.addEventListener('change', pushFailoverConfig);
}

// ============================================================================
// 9. ARRANQUE INICIAL (VERIFICA SI ES EL PRIMER INGRESO TRAS INSTALAR)
// ============================================================================
window.addEventListener('DOMContentLoaded', async () => {
  try {
    const res = await fetch('./api/auth/setup-status');
    if (res.ok) {
      const data = await res.json();
      if (!data.initialized) {
        // Primera vez tras instalar: pedir que cree su propia contraseña admin
        clearToken();
        showLoginView();
        return;
      }
    }
  } catch (_e) {}

  if (getToken()) {
    showDashboardView();
  } else {
    showLoginView();
  }
});

// ============================================================================
// 10. ACTUALIZACIÓN OTA (APK), BACKUP COMPLETO Y SEGURIDAD DEL CONTROL PLANE
// ============================================================================

const cpsVersionBadge = document.getElementById('cpsVersionBadge');
const otaCurrentVerVal = document.getElementById('otaCurrentVerVal');
const otaStatusText = document.getElementById('otaStatusText');
const btnCheckOtaUpdate = document.getElementById('btnCheckOtaUpdate');
const btnInstallOtaUpdate = document.getElementById('btnInstallOtaUpdate');

const btnExportSystemBackup = document.getElementById('btnExportSystemBackup');
const systemBackupFileInput = document.getElementById('systemBackupFileInput');
const btnImportSystemBackup = document.getElementById('btnImportSystemBackup');
const systemBackupStatusText = document.getElementById('systemBackupStatusText');

const remoteControlOptInSwitch = document.getElementById('remoteControlOptInSwitch');
const remoteControlStateTitle = document.getElementById('remoteControlStateTitle');
const inputCurrentAdminPass = document.getElementById('inputCurrentAdminPass');
const inputNewAdminPass = document.getElementById('inputNewAdminPass');
const btnChangeAdminPass = document.getElementById('btnChangeAdminPass');
const btnRotateSessions = document.getElementById('btnRotateSessions');

async function fetchSystemInfoAndSecurity() {
  if (!getToken()) return;
  try {
    const infoRes = await fetch('./api/v1/system/info', { headers: authHeaders() });
    if (infoRes.ok) {
      const info = await infoRes.json();
      const label = `v${info.versionName || '1.0'} (#${info.versionCode || 1})`;
      if (cpsVersionBadge) cpsVersionBadge.textContent = `CPS ${label}`;
      if (otaCurrentVerVal) otaCurrentVerVal.textContent = label;
    }
  } catch (_e) {}

  try {
    const secRes = await fetch('./api/v1/security/remote-access', { headers: authHeaders() });
    if (secRes.ok) {
      const sec = await secRes.json();
      renderRemoteControlOptIn(Boolean(sec.allowRemoteControlPlane));
    }
  } catch (_e) {}
}

function renderRemoteControlOptIn(allowed) {
  if (remoteControlOptInSwitch) remoteControlOptInSwitch.checked = Boolean(allowed);
  if (remoteControlStateTitle) {
    remoteControlStateTitle.textContent = allowed
      ? 'Acceso remoto a /_control por Túnel: HABILITADO (Protegido con Bearer)'
      : 'Acceso remoto a /_control por Túnel: BLOQUEADO (Recomendado)';
    remoteControlStateTitle.style.color = allowed ? 'var(--amber)' : 'var(--accent-mint)';
  }
}

if (remoteControlOptInSwitch) {
  remoteControlOptInSwitch.addEventListener('change', async () => {
    const want = remoteControlOptInSwitch.checked;
    try {
      const res = await fetch('./api/v1/security/remote-access', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ allowRemoteControlPlane: want })
      });
      const data = await res.json().catch(() => ({}));
      if (res.ok) {
        renderRemoteControlOptIn(Boolean(data.allowRemoteControlPlane));
      } else {
        remoteControlOptInSwitch.checked = !want;
        alert(data.error || 'No se pudo cambiar la política de acceso remoto.');
      }
    } catch (_e) {
      remoteControlOptInSwitch.checked = !want;
    }
  });
}

if (btnChangeAdminPass) {
  btnChangeAdminPass.addEventListener('click', async () => {
    const currentPassword = inputCurrentAdminPass ? inputCurrentAdminPass.value.trim() : '';
    const newPassword = inputNewAdminPass ? inputNewAdminPass.value.trim() : '';
    if (!currentPassword || newPassword.length < 6) {
      alert('Ingresá tu contraseña actual y una nueva contraseña de al menos 6 caracteres.');
      return;
    }
    btnChangeAdminPass.disabled = true;
    try {
      const res = await fetch('./api/auth/change-password', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ currentPassword, newPassword })
      });
      const data = await res.json().catch(() => ({}));
      if (res.ok && data.token) {
        saveCredentials(data.token);
        if (inputCurrentAdminPass) inputCurrentAdminPass.value = '';
        if (inputNewAdminPass) inputNewAdminPass.value = '';
        showResultModal({
          type: 'success',
          title: 'Contraseña y sesiones actualizadas',
          desc: data.message || 'Se cambió la contraseña y se invalidaron todos los tokens anteriores.',
          pill: '🔐 Nuevo token HMAC emitido'
        });
      } else {
        alert(data.error || 'No se pudo cambiar la contraseña.');
      }
    } finally {
      btnChangeAdminPass.disabled = false;
    }
  });
}

if (btnRotateSessions) {
  btnRotateSessions.addEventListener('click', async () => {
    btnRotateSessions.disabled = true;
    try {
      const res = await fetch('./api/auth/rotate-token', {
        method: 'POST',
        headers: authHeaders()
      });
      const data = await res.json().catch(() => ({}));
      if (res.ok && data.token) {
        saveCredentials(data.token);
        showResultModal({
          type: 'success',
          title: 'Sesiones rotadas',
          desc: data.message || 'Todos los tokens anteriores fueron revocados.',
          pill: '🔄 Sesión actual renovada'
        });
      } else {
        alert(data.error || 'No se pudo rotar el token.');
      }
    } finally {
      btnRotateSessions.disabled = false;
    }
  });
}

if (btnCheckOtaUpdate) {
  btnCheckOtaUpdate.addEventListener('click', async () => {
    btnCheckOtaUpdate.disabled = true;
    if (otaStatusText) otaStatusText.textContent = 'Consultando GitHub Releases...';
    try {
      const res = await fetch('./api/v1/system/update/check', { headers: authHeaders() });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        if (otaStatusText) otaStatusText.textContent = data.error || 'Error verificando actualización.';
        return;
      }
      if (data.updateAvailable) {
        if (otaStatusText) {
          otaStatusText.innerHTML = `<strong style="color:var(--accent-mint);">Nueva versión v${escapeResHtml(data.remoteVersionName)} (#${data.remoteVersionCode}) disponible</strong> · ${escapeResHtml(data.changelog || '')}`;
        }
        if (btnInstallOtaUpdate) btnInstallOtaUpdate.classList.remove('hidden');
      } else {
        if (otaStatusText) otaStatusText.textContent = `Estás al día (v${data.currentVersionName || '1.0'}).`;
        if (btnInstallOtaUpdate) btnInstallOtaUpdate.classList.add('hidden');
      }
    } catch (_e) {
      if (otaStatusText) otaStatusText.textContent = 'Sin conexión con GitHub Releases.';
    } finally {
      btnCheckOtaUpdate.disabled = false;
    }
  });
}

if (btnInstallOtaUpdate) {
  btnInstallOtaUpdate.addEventListener('click', async () => {
    btnInstallOtaUpdate.disabled = true;
    btnInstallOtaUpdate.textContent = '⏳ Descargando y verificando SHA-256...';
    if (otaStatusText) otaStatusText.textContent = 'Descargando APK y verificando firma SHA-256...';
    try {
      const res = await fetch('./api/v1/system/update/download-install', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({})
      });
      const data = await res.json().catch(() => ({}));
      if (res.ok) {
        if (otaStatusText) otaStatusText.textContent = data.message || 'Instalador iniciado en el celular.';
        showResultModal({
          type: data.status === 'permission_required' ? 'warning' : 'success',
          title: data.status === 'permission_required' ? 'Permiso requerido en Android' : 'Actualización OTA lista',
          desc: data.message || 'Confirmá la instalación en la pantalla del teléfono. Tus apps y bases de datos quedan intactas.',
          pill: data.sha256Verified ? `🔒 SHA-256 verificado (${String(data.sha256 || '').slice(0, 12)}...)` : '📲 Instalador Android'
        });
      } else {
        if (otaStatusText) otaStatusText.textContent = data.error || 'Error en actualización OTA.';
        alert(data.error || 'No se pudo completar la actualización OTA.');
      }
    } catch (_e) {
      if (otaStatusText) otaStatusText.textContent = 'Error de conexión durante la descarga OTA.';
    } finally {
      btnInstallOtaUpdate.disabled = false;
      btnInstallOtaUpdate.textContent = '⬇️ Descargar e Instalar (SHA-256)';
    }
  });
}

if (btnExportSystemBackup) {
  btnExportSystemBackup.addEventListener('click', async () => {
    btnExportSystemBackup.disabled = true;
    if (systemBackupStatusText) systemBackupStatusText.textContent = 'Empaquetando apps, .env y bases de datos MariaDB...';
    try {
      const res = await fetch('./api/v1/system/backup/export', { headers: authHeaders() });
      if (!res.ok) {
        const err = await res.json().catch(() => ({}));
        if (systemBackupStatusText) systemBackupStatusText.textContent = err.error || 'Error exportando backup.';
        return;
      }
      const blob = await res.blob();
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `cajitapaas-backup-${new Date().toISOString().slice(0, 10)}.zip`;
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
      if (systemBackupStatusText) systemBackupStatusText.textContent = '✅ Backup completo descargado.';
    } catch (_e) {
      if (systemBackupStatusText) systemBackupStatusText.textContent = 'Error de conexión exportando backup.';
    } finally {
      btnExportSystemBackup.disabled = false;
    }
  });
}

if (btnImportSystemBackup && systemBackupFileInput) {
  btnImportSystemBackup.addEventListener('click', () => systemBackupFileInput.click());
  systemBackupFileInput.addEventListener('change', async () => {
    const file = systemBackupFileInput.files && systemBackupFileInput.files[0];
    if (!file) return;
    btnImportSystemBackup.disabled = true;
    if (systemBackupStatusText) systemBackupStatusText.textContent = `Restaurando ${file.name}...`;
    try {
      const fd = new FormData();
      fd.append('backup', file);
      const res = await fetch('./api/v1/system/backup/import', {
        method: 'POST',
        headers: authHeaders(),
        body: fd
      });
      const data = await res.json().catch(() => ({}));
      if (res.ok) {
        if (systemBackupStatusText) systemBackupStatusText.textContent = data.message || 'Backup restaurado.';
        syncAllData();
        launchConfetti();
        showResultModal({
          type: 'success',
          title: 'Backup restaurado con éxito',
          desc: data.message || 'Apps y bases de datos restauradas.',
          pill: '🧳 Migración completada'
        });
      } else {
        if (systemBackupStatusText) systemBackupStatusText.textContent = data.error || 'Error restaurando backup.';
        alert(data.error || 'Error restaurando backup.');
      }
    } finally {
      systemBackupFileInput.value = '';
      btnImportSystemBackup.disabled = false;
    }
  });
}

// ============================================================================
// PESTAÑA 5: ANALÍTICA WEB NATIVA (SIN COOKIES · MARIADB)
// ============================================================================

const analyticsAppSelect = document.getElementById('analyticsAppSelect');
const analyticsRangeSelect = document.getElementById('analyticsRangeSelect');
const btnRefreshAnalytics = document.getElementById('btnRefreshAnalytics');
const analyticsAppToggleCheck = document.getElementById('analyticsAppToggleCheck');
const analyticsAppToggleLabel = document.getElementById('analyticsAppToggleLabel');
const analyticsAppToggleHint = document.getElementById('analyticsAppToggleHint');
const analyticsRetentionSelect = document.getElementById('analyticsRetentionSelect');
const btnPurgeAnalytics = document.getElementById('btnPurgeAnalytics');
const kpiAnalyticsViews = document.getElementById('kpiAnalyticsViews');
const kpiAnalyticsUniques = document.getElementById('kpiAnalyticsUniques');
const kpiAnalyticsEvents = document.getElementById('kpiAnalyticsEvents');
const kpiAnalyticsRate = document.getElementById('kpiAnalyticsRate');
const analyticsChartContainer = document.getElementById('analyticsChartContainer');
const analyticsTopPages = document.getElementById('analyticsTopPages');
const analyticsTopEvents = document.getElementById('analyticsTopEvents');
const analyticsTopReferrers = document.getElementById('analyticsTopReferrers');
const analyticsDevicesCountries = document.getElementById('analyticsDevicesCountries');
const analyticsRecentEvents = document.getElementById('analyticsRecentEvents');
const btnCopyAnalyticsSnippet = document.getElementById('btnCopyAnalyticsSnippet');

let lastAnalyticsAppsMeta = [];

function openAnalyticsForApp(appName) {
  if (analyticsAppSelect && appName) {
    let found = false;
    for (const opt of analyticsAppSelect.options) {
      if (opt.value === appName) {
        found = true;
        break;
      }
    }
    if (!found) {
      const opt = document.createElement('option');
      opt.value = appName;
      opt.textContent = appName;
      analyticsAppSelect.appendChild(opt);
    }
    analyticsAppSelect.value = appName;
  }
  const tabBtn = document.querySelector('[data-tab="tab-analytics"]');
  if (tabBtn) tabBtn.click();
}

function syncAnalyticsAppSelect(appsMeta) {
  if (!analyticsAppSelect) return;
  lastAnalyticsAppsMeta = Array.isArray(appsMeta) ? appsMeta : [];
  const prev = analyticsAppSelect.value || 'all';
  analyticsAppSelect.innerHTML = '<option value="all">🌐 Todas las apps</option>';
  for (const item of lastAnalyticsAppsMeta) {
    const opt = document.createElement('option');
    opt.value = item.appName;
    opt.textContent = `${item.appName} (${item.appRole || 'frontend'})${item.analyticsEnabled ? '' : ' · pausada'}`;
    analyticsAppSelect.appendChild(opt);
  }
  const exists = Array.from(analyticsAppSelect.options).some((o) => o.value === prev);
  analyticsAppSelect.value = exists ? prev : 'all';
  updateAnalyticsAppToggleState();
}

function updateAnalyticsAppToggleState() {
  if (!analyticsAppToggleCheck || !analyticsAppSelect) return;
  const selected = analyticsAppSelect.value || 'all';
  if (selected === 'all') {
    analyticsAppToggleCheck.disabled = true;
    analyticsAppToggleCheck.checked = true;
    if (analyticsAppToggleLabel) analyticsAppToggleLabel.textContent = 'Vista global (todas las apps)';
    if (analyticsAppToggleHint) analyticsAppToggleHint.textContent = 'Elegí una app específica para activar o pausar su rastreo.';
    return;
  }
  const meta = lastAnalyticsAppsMeta.find((a) => a.appName === selected);
  analyticsAppToggleCheck.disabled = false;
  analyticsAppToggleCheck.checked = meta ? Boolean(meta.analyticsEnabled) : true;
  if (analyticsAppToggleLabel) analyticsAppToggleLabel.textContent = `Analítica activa en "${selected}"`;
  if (analyticsAppToggleHint) {
    analyticsAppToggleHint.textContent = analyticsAppToggleCheck.checked
      ? 'Registrando visitas en Gateway y eventos de clic.'
      : 'Pausada manualmente para esta app (no registra nuevos datos).';
  }
}

function renderAnalyticsBarList(container, items, labelKey, countKey, subKey, emptyText, accentColor) {
  if (!container) return;
  if (!Array.isArray(items) || items.length === 0) {
    container.innerHTML = `<div style="color:var(--text-muted);font-size:0.84rem;padding:0.4rem 0;">${escapeResHtml(emptyText)}</div>`;
    return;
  }
  const maxVal = Math.max(1, ...items.map((x) => Number(x[countKey] || 0)));
  container.innerHTML = items
    .map((item) => {
      const lbl = escapeResHtml(String(item[labelKey] || '-'));
      const count = Number(item[countKey] || 0);
      const pct = Math.max(4, Math.round((count / maxVal) * 100));
      const subText = subKey && item[subKey] !== undefined ? ` · ${Number(item[subKey])} únicos` : '';
      return `
        <div style="margin-bottom:0.55rem;">
          <div style="display:flex;justify-content:space-between;gap:0.5rem;font-size:0.84rem;margin-bottom:0.2rem;">
            <span style="color:var(--text-main);font-family:monospace;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="${lbl}">${lbl}</span>
            <span style="color:${accentColor};font-weight:700;white-space:nowrap;">${count}${subText}</span>
          </div>
          <div style="height:6px;background:var(--bg-input);border-radius:999px;overflow:hidden;">
            <div style="height:100%;width:${pct}%;background:${accentColor};border-radius:999px;"></div>
          </div>
        </div>
      `;
    })
    .join('');
}

function renderAnalyticsChartSvg(series) {
  if (!analyticsChartContainer) return;
  if (!Array.isArray(series) || series.length === 0) {
    analyticsChartContainer.innerHTML =
      '<div style="color:var(--text-muted);font-size:0.86rem;padding:2.2rem 0;text-align:center;">Todavía no hay tráfico registrado en este período. Abrí tu app desde el Gateway (:8080) o el túnel Cloudflare para ver datos en vivo.</div>';
    return;
  }

  const w = 680;
  const h = 190;
  const padL = 36;
  const padR = 14;
  const padT = 16;
  const padB = 34;
  const plotW = w - padL - padR;
  const plotH = h - padT - padB;
  const maxY = Math.max(1, ...series.map((s) => Math.max(Number(s.pageviews || 0), Number(s.events || 0))));
  const slotW = plotW / series.length;
  const barW = Math.max(4, Math.min(22, slotW * 0.36));

  let barsSvg = '';
  let labelsSvg = '';
  const step = Math.max(1, Math.ceil(series.length / 7));

  series.forEach((pt, idx) => {
    const pv = Number(pt.pageviews || 0);
    const ev = Number(pt.events || 0);
    const xCenter = padL + idx * slotW + slotW / 2;
    const pvH = Math.round((pv / maxY) * plotH);
    const evH = Math.round((ev / maxY) * plotH);
    const bucketLbl = escapeResHtml(String(pt.bucket || '').slice(-5));

    barsSvg += `<rect x="${(xCenter - barW - 1).toFixed(1)}" y="${padT + plotH - pvH}" width="${barW.toFixed(1)}" height="${pvH}" rx="2" fill="#00e5a3"><title>${escapeResHtml(pt.bucket)}: ${pv} visitas</title></rect>`;
    barsSvg += `<rect x="${(xCenter + 1).toFixed(1)}" y="${padT + plotH - evH}" width="${barW.toFixed(1)}" height="${evH}" rx="2" fill="#ffb300"><title>${escapeResHtml(pt.bucket)}: ${ev} clics</title></rect>`;

    if (idx % step === 0 || idx === series.length - 1) {
      labelsSvg += `<text x="${xCenter.toFixed(1)}" y="${h - 10}" text-anchor="middle" fill="#8ea4bc" font-size="10">${bucketLbl}</text>`;
    }
  });

  analyticsChartContainer.innerHTML = `
    <svg viewBox="0 0 ${w} ${h}" style="width:100%;height:auto;max-height:220px;display:block;">
      <line x1="${padL}" y1="${padT}" x2="${padL}" y2="${padT + plotH}" stroke="#223244" stroke-width="1" />
      <line x1="${padL}" y1="${padT + plotH}" x2="${w - padR}" y2="${padT + plotH}" stroke="#223244" stroke-width="1" />
      <text x="${padL - 6}" y="${padT + 8}" text-anchor="end" fill="#8ea4bc" font-size="10">${maxY}</text>
      <text x="${padL - 6}" y="${padT + plotH}" text-anchor="end" fill="#8ea4bc" font-size="10">0</text>
      ${barsSvg}
      ${labelsSvg}
    </svg>
  `;
}

async function fetchAnalyticsSummary() {
  if (!analyticsChartContainer) return;
  const app = analyticsAppSelect ? analyticsAppSelect.value || 'all' : 'all';
  const range = analyticsRangeSelect ? analyticsRangeSelect.value || '7d' : '7d';

  try {
    const res = await fetch(
      `./api/v1/analytics/summary?app=${encodeURIComponent(app)}&range=${encodeURIComponent(range)}`,
      { headers: authHeaders() }
    );
    if (!res.ok) return;
    const data = await res.json();
    if (Array.isArray(data.apps)) {
      syncAnalyticsAppSelect(data.apps);
    }
    if (analyticsRetentionSelect && data.retentionDays) {
      analyticsRetentionSelect.value = String(data.retentionDays);
    }

    const totals = data.totals || {};
    if (kpiAnalyticsViews) kpiAnalyticsViews.textContent = String(totals.pageviews ?? 0);
    if (kpiAnalyticsUniques) kpiAnalyticsUniques.textContent = String(totals.uniqueVisitors ?? 0);
    if (kpiAnalyticsEvents) kpiAnalyticsEvents.textContent = String(totals.events ?? 0);
    if (kpiAnalyticsRate) kpiAnalyticsRate.textContent = `${totals.eventRate ?? 0}%`;

    renderAnalyticsChartSvg(data.series || []);
    renderAnalyticsBarList(analyticsTopPages, data.topPages || [], 'path', 'views', 'uniques', 'Sin páginas vistas todavía.', '#00e5a3');
    renderAnalyticsBarList(analyticsTopEvents, data.topEvents || [], 'eventName', 'clicks', 'uniques', 'Sin clics registrados todavía.', '#ffb300');
    renderAnalyticsBarList(analyticsTopReferrers, data.topReferrers || [], 'referrer', 'views', null, 'Sin referrers registrados.', '#52a9ff');

    if (analyticsDevicesCountries) {
      const devs = Array.isArray(data.devices) ? data.devices : [];
      const ctrs = Array.isArray(data.countries) ? data.countries : [];
      if (devs.length === 0 && ctrs.length === 0) {
        analyticsDevicesCountries.innerHTML = '<div style="color:var(--text-muted);font-size:0.84rem;">Sin datos todavía.</div>';
      } else {
        const devHtml = devs
          .map((d) => `<span style="background:var(--bg-input);border:1px solid var(--border);padding:0.2rem 0.55rem;border-radius:8px;font-size:0.8rem;">${escapeResHtml(d.label)}: <strong style="color:var(--accent-mint);">${Number(d.views || 0)}</strong></span>`)
          .join(' ');
        const ctrHtml = ctrs
          .map((c) => `<span style="background:var(--bg-input);border:1px solid var(--border);padding:0.2rem 0.55rem;border-radius:8px;font-size:0.8rem;">${escapeResHtml(c.label)}: <strong style="color:#52a9ff;">${Number(c.views || 0)}</strong></span>`)
          .join(' ');
        analyticsDevicesCountries.innerHTML = `
          <div style="margin-bottom:0.65rem;"><strong style="font-size:0.8rem;color:var(--text-muted);display:block;margin-bottom:0.35rem;">Dispositivos:</strong><div style="display:flex;gap:0.4rem;flex-wrap:wrap;">${devHtml || '-'}</div></div>
          <div><strong style="font-size:0.8rem;color:var(--text-muted);display:block;margin-bottom:0.35rem;">Países:</strong><div style="display:flex;gap:0.4rem;flex-wrap:wrap;">${ctrHtml || '-'}</div></div>
        `;
      }
    }

    if (analyticsRecentEvents) {
      const rec = Array.isArray(data.recentEvents) ? data.recentEvents : [];
      if (rec.length === 0) {
        analyticsRecentEvents.innerHTML = '<div style="color:var(--text-muted);font-size:0.84rem;">Sin clics ni eventos recientes.</div>';
      } else {
        analyticsRecentEvents.innerHTML = rec
          .map((ev) => `
            <div style="padding:0.45rem 0;border-bottom:1px solid var(--border);display:flex;justify-content:space-between;gap:0.5rem;flex-wrap:wrap;">
              <div>
                <strong style="color:#ffd54f;">${escapeResHtml(ev.eventName)}</strong>
                <span style="color:var(--text-muted);font-size:0.78rem;"> en <code>${escapeResHtml(ev.appName)}</code> · <code>${escapeResHtml(ev.path)}</code></span>
              </div>
              <span style="color:var(--text-muted);font-size:0.76rem;font-family:monospace;">${escapeResHtml(ev.createdAt)}</span>
            </div>
          `)
          .join('');
      }
    }
  } catch (_e) {}
}

if (analyticsAppSelect) {
  analyticsAppSelect.addEventListener('change', () => {
    updateAnalyticsAppToggleState();
    fetchAnalyticsSummary();
    fetchApiErrors();
  });
}

if (analyticsRangeSelect) {
  analyticsRangeSelect.addEventListener('change', () => {
    fetchAnalyticsSummary();
    fetchApiErrors();
  });
}

if (btnRefreshAnalytics) {
  btnRefreshAnalytics.addEventListener('click', () => {
    fetchAnalyticsSummary();
    fetchApiErrors();
  });
}

if (analyticsAppToggleCheck) {
  analyticsAppToggleCheck.addEventListener('change', async () => {
    const appName = analyticsAppSelect ? analyticsAppSelect.value : 'all';
    if (!appName || appName === 'all') return;
    const enabled = Boolean(analyticsAppToggleCheck.checked);
    try {
      const res = await fetch('./api/v1/analytics/settings', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ appName, analyticsEnabled: enabled })
      });
      if (res.ok) {
        fetchAnalyticsSummary();
        loadProjects();
      }
    } catch (_e) {}
  });
}

if (analyticsRetentionSelect) {
  analyticsRetentionSelect.addEventListener('change', async () => {
    const days = Number(analyticsRetentionSelect.value || 90);
    try {
      await fetch('./api/v1/analytics/settings', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ retentionDays: days })
      });
    } catch (_e) {}
  });
}

if (btnPurgeAnalytics) {
  btnPurgeAnalytics.addEventListener('click', async () => {
    const appName = analyticsAppSelect ? analyticsAppSelect.value : 'all';
    const label = appName === 'all' ? 'TODAS las apps' : `la app "${appName}"`;
    if (!confirm(`¿Seguro que querés vaciar el historial de analítica de ${label}? Esta acción no afecta a tus bases de datos de apps.`)) {
      return;
    }
    try {
      const res = await fetch('./api/v1/analytics/purge', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ appName, olderThanDays: 0 })
      });
      if (res.ok) {
        fetchAnalyticsSummary();
      }
    } catch (_e) {}
  });
}

if (btnCopyAnalyticsSnippet) {
  btnCopyAnalyticsSnippet.addEventListener('click', async () => {
    const snippet = `<button data-cps-event="clic-comprar" data-cps-event-plan="pro">\n  Comprar\n</button>\n\n<!-- En apps Fullstack (.NET / Node SSR), incluí en tu layout: -->\n<script defer src="/_cps_m.js"></script>`;
    const ok = await copyTextToClipboard(snippet);
    btnCopyAnalyticsSnippet.textContent = ok ? '✅ ¡Ejemplo copiado!' : '⚠️ Error al copiar';
    setTimeout(() => {
      btnCopyAnalyticsSnippet.textContent = '📋 Copiar Ejemplo';
    }, 2000);
  });
}

// Logs de Errores de APIs (5xx por defecto + 4xx opcional + Runtime)
const analyticsLog4xxCheck = document.getElementById('analyticsLog4xxCheck');
const analyticsErrorLevelSelect = document.getElementById('analyticsErrorLevelSelect');
const btnPurgeApiErrors = document.getElementById('btnPurgeApiErrors');
const errCount5xx = document.getElementById('errCount5xx');
const errCount4xx = document.getElementById('errCount4xx');
const errCountRuntime = document.getElementById('errCountRuntime');
const analyticsApiErrorsList = document.getElementById('analyticsApiErrorsList');

async function fetchApiErrors() {
  if (!analyticsApiErrorsList) return;
  const app = analyticsAppSelect ? analyticsAppSelect.value || 'all' : 'all';
  const range = analyticsRangeSelect ? analyticsRangeSelect.value || '7d' : '7d';
  const level = analyticsErrorLevelSelect ? analyticsErrorLevelSelect.value || 'all' : 'all';

  try {
    const res = await fetch(
      `./api/v1/analytics/errors?app=${encodeURIComponent(app)}&range=${encodeURIComponent(range)}&level=${encodeURIComponent(level)}`,
      { headers: authHeaders() }
    );
    if (!res.ok) return;
    const data = await res.json();

    if (analyticsLog4xxCheck && data.log4xxEnabled !== undefined) {
      analyticsLog4xxCheck.checked = Boolean(data.log4xxEnabled);
    }
    const totals = data.totals || {};
    if (errCount5xx) errCount5xx.textContent = String(totals.count5xx ?? 0);
    if (errCount4xx) errCount4xx.textContent = String(totals.count4xx ?? 0);
    if (errCountRuntime) errCountRuntime.textContent = String(totals.countRuntime ?? 0);

    const rows = Array.isArray(data.errors) ? data.errors : [];
    if (rows.length === 0) {
      analyticsApiErrorsList.innerHTML =
        '<div style="color:var(--text-muted);padding:0.6rem 0;">✅ Sin errores registrados para los filtros seleccionados.</div>';
      return;
    }

    analyticsApiErrorsList.innerHTML = rows
      .map((item) => {
        const isRuntime = item.source === 'runtime';
        const code = Number(item.statusCode || 500);
        const badgeStyle = isRuntime
          ? 'background:rgba(168,85,247,0.2);color:#d8b4fe;border:1px solid rgba(168,85,247,0.45);'
          : code >= 500
          ? 'background:rgba(255,82,82,0.2);color:#ff8a80;border:1px solid rgba(255,82,82,0.45);'
          : 'background:rgba(255,179,0,0.2);color:#ffd54f;border:1px solid rgba(255,179,0,0.45);';
        const badgeText = isRuntime ? 'RUNTIME' : String(code);
        const durText = !isRuntime && Number(item.durationMs || 0) > 0 ? ` · ${Number(item.durationMs)} ms` : '';
        return `
          <div style="padding:0.6rem 0.7rem;margin-bottom:0.45rem;background:var(--bg-input);border:1px solid var(--border);border-radius:10px;">
            <div style="display:flex;justify-content:space-between;align-items:center;gap:0.5rem;flex-wrap:wrap;margin-bottom:0.25rem;">
              <div style="display:flex;align-items:center;gap:0.45rem;flex-wrap:wrap;">
                <span style="${badgeStyle}padding:0.1rem 0.45rem;border-radius:6px;font-size:0.75rem;font-weight:800;font-family:monospace;">${badgeText}</span>
                <strong style="color:var(--accent-mint);font-family:monospace;">${escapeResHtml(item.appName)}</strong>
                <code style="color:var(--text-main);font-size:0.8rem;">${escapeResHtml(item.method)} ${escapeResHtml(item.path)}</code>
                <span style="color:var(--text-muted);font-size:0.76rem;">${durText}</span>
              </div>
              <span style="color:var(--text-muted);font-size:0.75rem;font-family:monospace;">${escapeResHtml(item.createdAt)}</span>
            </div>
            <div style="color:#d6e2ef;font-family:monospace;font-size:0.78rem;word-break:break-word;">${escapeResHtml(item.message || '-')}</div>
          </div>
        `;
      })
      .join('');
  } catch (_e) {}
}

if (analyticsLog4xxCheck) {
  analyticsLog4xxCheck.addEventListener('change', async () => {
    const log4xxEnabled = Boolean(analyticsLog4xxCheck.checked);
    try {
      await fetch('./api/v1/analytics/settings', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ log4xxEnabled })
      });
      fetchApiErrors();
    } catch (_e) {}
  });
}

if (analyticsErrorLevelSelect) {
  analyticsErrorLevelSelect.addEventListener('change', fetchApiErrors);
}

if (btnPurgeApiErrors) {
  btnPurgeApiErrors.addEventListener('click', async () => {
    const appName = analyticsAppSelect ? analyticsAppSelect.value : 'all';
    const label = appName === 'all' ? 'TODAS las apps' : `la app "${appName}"`;
    if (!confirm(`¿Vaciar el historial de errores de API de ${label}?`)) return;
    try {
      const res = await fetch('./api/v1/analytics/purge', {
        method: 'POST',
        headers: { ...authHeaders(), 'Content-Type': 'application/json' },
        body: JSON.stringify({ appName, olderThanDays: 0, target: 'errors' })
      });
      if (res.ok) {
        fetchApiErrors();
      }
    } catch (_e) {}
  });
}
