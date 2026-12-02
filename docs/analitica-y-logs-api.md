# 📈 Guía de Analítica Web Nativa y Logs de Errores API

> [⬅️ Volver al README principal](../README.md) · [🖥️ Guía Frontend](./guia-frontend.md) · [⚙️ Guía Backend / API](./guia-backend-api.md) · [🚀 Guía Sistema Completo (Fullstack)](./guia-sistema-completo.md)

CajitaPaaS incluye de fábrica un sistema integrado de **analítica web sin cookies** y **registro persistente de errores de API**, almacenado directamente en tu instancia local de **MariaDB 10.11** sin necesidad de instalar Umami, PostgreSQL, Docker ni servicios externos.

---

## 1. Qué mide y cómo funciona por dentro

Toda la captura aprovecha el tráfico que pasa por el **Gateway HTTP (`:8080`)** y el proxy interno hacia tus backends, con impacto mínimo en CPU, RAM y memoria flash:

1. **Visitas sin doble conteo (`cps_pageviews`):**
   - Al responder `200 OK` con HTML (`text/html`) desde un **Frontend estático/SPA** o un **Sistema Fullstack**, el Gateway registra la visita inicial en servidor (filtrando bots conocidos y archivos estáticos como `.css`, `.js`, imágenes o fuentes).
   - Para aplicaciones SPA (React, Vue, Angular), el micro-script `/_cps_m.js` escucha cambios virtuales de ruta (`pushState` / `popstate`) para registrar la navegación interna sin duplicar la carga inicial.
2. **Privacidad sin cookies:**
   - No guarda cookies ni direcciones IP reales en MariaDB.
   - Calcula un identificador anónimo diario (`visitor_hash = SHA-256(salt_diario + ip + user_agent)`) con un *salt* aleatorio en memoria que rota automáticamente cada día.
   - Detecta dispositivo/navegador desde `User-Agent`, país desde la cabecera `CF-IPCountry` (cuando entra por Cloudflare Tunnel) y dominio origen desde `Referer`.
3. **Clics y eventos personalizados (`cps_events`):**
   - El script *first-party* `/_cps_m.js` se sirve bajo el mismo dominio/origen de tu aplicación (evitando errores de CORS y bloqueos habituales de ad-blockers) y envía eventos de clic de forma asíncrona mediante `navigator.sendBeacon('/_cps_c', ...)` (con respaldo `fetch(..., { keepalive: true })`).
4. **Logs persistentes de errores de APIs (`cps_api_errors`):**
   - **Por defecto:** captura respuestas HTTP **`5xx`** (`500`–`599`), respuestas vacías (`502`), fallos de conexión/timeout (`503`) en `proxyToLocalNodeServer`, y caídas o excepciones críticas de consola/Watchdog en `appendAppLog` (`source = 'runtime'`).
   - **Opcional manual:** desde el panel puedes activar el checkbox **Capturar 4xx (400–499)** para auditar errores de cliente (`400`, `401`, `403`, `404`, `422`, etc.). Los reintentos internos automáticos de prefijo `/api` que resuelven bien no generan falsos positivos `404`.
5. **Escritura asíncrona por lotes (*batching*) y anti-tormenta:**
   - Ninguna petición web espera a MariaDB: los registros entran a colas en memoria (`ConcurrentLinkedQueue`) y el hilo `CPS-Analytics-Flusher` ejecuta un único `INSERT` por lotes cada **10 segundos**.
   - Los errores de API cuentan con un límite anti-tormenta (máx. 30 registros por minuto por combinación `app + status + ruta` o firma de runtime, y tope de cola de 1.000 elementos).
   - Por seguridad, **nunca** se guardan cabeceras (`Authorization`, `Cookie`, `X-API-Key`), parámetros de query ni cuerpos enviados por el cliente; solo un extracto acotado de la respuesta de error (máx. 400 caracteres).

---

## 2. Activación por aplicación y respaldo de datos

| Rol de la aplicación | Estado inicial | Cómo se inyecta `/_cps_m.js` | Cómo desactivar / activar |
| :--- | :--- | :--- | :--- |
| **🖥️ Frontend (Estático / SPA)** | **Activada por defecto** | Inyección automática en `index.html` (`injectCpsApiBridgeIntoHtml`) | Toggle individual en **📈 5. Analítica** |
| **🚀 Sistema Completo (Fullstack)** | **Activada por defecto** | Visitas pasivas automáticas; agrega `<script defer src="/_cps_m.js"></script>` en tu layout para clics | Toggle individual en **📈 5. Analítica** |
| **⚙️ Backend / API puro** | **Desactivada por defecto** *(tráfico)* | Los errores `5xx`/runtime de la API **sí** se registran en Logs de Errores API | Toggle individual en **📈 5. Analítica** |

> [!NOTE]
> El estado de `analyticsEnabled` de cada app se conserva automáticamente cuando despliegas una actualización **Blue/Green**.

### Base de datos `_cps_analytics` y Backups `.ZIP`
- Todas las tablas (`cps_pageviews`, `cps_events`, `cps_api_errors`) viven en la base interna reservada `_cps_analytics`.
- Para evitar borrados accidentales y mantener los respaldos rápidos y livianos, `_cps_analytics` se **excluye automáticamente** de la pestaña de bases de usuario y del **Backup Completo `.ZIP`**.
- El worker ejecuta una limpieza diaria automática según la retención configurada (`30`, `90`, `180` o `365` días para tráfico; tope máximo de `30` días para logs de errores API).

---

## 3. Cómo medir clics en botones y formularios

### Opción A: Atributos HTML declarativos (sin escribir JavaScript)
Agrega `data-cps-event` (también es compatible `data-umami-event`) a cualquier botón, enlace o elemento interactivo. Si quieres adjuntar metadatos, usa atributos `data-cps-event-*`:

```html
<button
  type="button"
  data-cps-event="clic-comprar"
  data-cps-event-plan="pro"
  data-cps-event-origen="hero"
>
  Comprar ahora
</button>
```

### Opción B: Evento manual desde JavaScript (recomendado para formularios)
Para formularios de contacto o *checkouts*, dispara el evento únicamente cuando el servidor confirme el envío exitoso:

```javascript
const res = await fetch('/api/contacto', { method: 'POST', body: JSON.stringify(payload) });
if (res.ok && window.CPS_TRACK) {
  window.CPS_TRACK('contacto-enviado', { origen: 'landing' });
}
```

### Nota para aplicaciones Fullstack (`.NET MVC/Razor`, `Node.js SSR`, `Go`)
Como el HTML de un backend Fullstack se genera dinámicamente en tu proceso, las visitas ya se registran automáticamente en el Gateway, pero para medir **clics** y **navegación SPA** añade una sola línea dentro del `<head>` de tu plantilla o layout principal:

```html
<script defer src="/_cps_m.js"></script>
```

---

## 4. Uso de la pestaña `📈 5. Analítica` en el Panel Web

Puedes abrirla directamente desde la barra superior (**📈 5. Analítica**) o tocando el botón **📈 Analítica** en la tarjeta de cualquier app de la pestaña 1:

- **Filtros globales:** elige **Todas las apps** o una app específica, y el rango temporal (**Últimas 24 h**, **Últimos 7 días**, **Últimos 30 días**).
- **Control por app y retención:** activa o pausa la analítica de la app seleccionada, ajusta los días de retención o vacía el historial de tráfico (**🧹 Limpiar datos**).
- **Métricas visuales (100 % offline en LAN):** KPIs de visitas, visitantes únicos, clics totales y tasa de clics; gráfico SVG diario/horario; rankings de páginas, eventos, referrers, dispositivos y países.
- **🚨 Logs de Errores de APIs:**
  - Filtra por **Todos**, **Solo HTTP 5xx**, **Solo HTTP 4xx** o **Solo Runtime / Crash**.
  - Activa o desactiva manualmente **Capturar 4xx (400–499)**.
  - Limpia únicamente el historial de errores con **🧹 Limpiar errores** sin perder las métricas de visitas.

---

## 5. Referencia de endpoints (Control Plane vs. Gateway)

| Ruta | Puerto / Ámbito | Auth | Descripción |
| :--- | :--- | :--- | :--- |
| `GET /_cps_m.js` | Gateway `:8080` / Túnel | Público | Script ligero *first-party* de eventos y rutas SPA. |
| `POST /_cps_c` | Gateway `:8080` / Túnel | Público *(rate-limit 120 req/min, máx. 2 KB)* | Colector asíncrono de eventos y navegación SPA. |
| `GET /api/v1/analytics/summary` | Control Plane `:4000` | Bearer Token *(aislado del túnel)* | Devuelve KPIs, serie temporal, rankings y metadata por app. |
| `GET /api/v1/analytics/errors` | Control Plane `:4000` | Bearer Token *(aislado del túnel)* | Devuelve contadores (`5xx`, `4xx`, `runtime`) y últimos 60 errores. |
| `POST /api/v1/analytics/settings` | Control Plane `:4000` | Bearer Token *(aislado del túnel)* | Actualiza `analyticsEnabled` por app, `retentionDays` y `log4xxEnabled`. |
| `POST /api/v1/analytics/purge` | Control Plane `:4000` | Bearer Token *(aislado del túnel)* | Purga registros (`target`: `"all"`, `"traffic"` o `"errors"`). |
