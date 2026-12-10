package com.cajitapaas.core

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * Servidor HTTP del Control Plane (puerto 4000) + Gateway de Aplicaciones (puerto 8080)
 * + Servidores dedicados por puerto de cada App desplegada (3001, 3003, etc.).
 *
 * Al subir un archivo .ZIP, extrae su contenido real en `filesDir/deployed_apps/<appName>`,
 * detecta si es un Backend Node.js (ejecutándolo con `libnode.so` de Alpine ARM64) o un Frontend Web,
 * y expone el servicio en `0.0.0.0:<activePort>` y en el Gateway `:8080`.
 */
class EmbeddedControlPlaneServer(
    private val context: Context,
    private val port: Int = 4000,
    var failoverManager: NetworkFailoverManager? = null,
    var onTunnelRestartRequested: ((mode: String, token: String, customDomain: String) -> String?)? = null
) {
    companion object {
        private const val TAG = "CPSHttpServer"
        private const val PREF_PROJECTS_KEY = "deployed_projects_v2_json"
        private const val PREF_REMOTE_CONTROL_OPT_IN = "tunnel_control_plane_opt_in"
        const val GATEWAY_PORT = 8080
        private const val MAX_LOG_LINES_PER_APP = 300
        private const val MAX_ZIP_ENTRIES = 5_000
        private const val MAX_ZIP_UNCOMPRESSED_BYTES = 250L * 1024L * 1024L
        private const val MAX_ZIP_COMPRESSION_RATIO = 100L
        private const val AUTH_WINDOW_MS = 10L * 60L * 1000L
        private const val AUTH_MAX_FREE_ATTEMPTS = 5
        private const val PREF_ANALYTICS_RETENTION_DAYS = "analytics_retention_days"
        private const val DEFAULT_ANALYTICS_RETENTION_DAYS = 90
        private const val ANALYTICS_SCRIPT_PATH = "/_cps_m.js"
        private const val ANALYTICS_COLLECT_PATH = "/_cps_c"
        private const val MAX_ANALYTICS_QUEUE_SIZE = 2000
        private const val ANALYTICS_FLUSH_INTERVAL_MS = 10_000L
        private const val ANALYTICS_MAX_COLLECT_BODY_BYTES = 2048
        private const val COLLECT_RATE_WINDOW_MS = 60_000L
        private const val COLLECT_RATE_MAX_PER_MIN = 120
        private const val PREF_ANALYTICS_LOG_4XX = "analytics_log_4xx"
        private const val MAX_API_ERRORS_QUEUE_SIZE = 1000
        private const val API_ERROR_RATE_WINDOW_MS = 60_000L
        private const val API_ERROR_MAX_PER_BUCKET_PER_MIN = 30
        private val DEFAULT_PERSIST_NAMES = setOf(
            "data", "storage", "uploads", "logs", ".env", ".env.production", ".env.local",
            "appsettings.json", "appsettings.production.json"
        )
        private val DEFAULT_PERSIST_EXTENSIONS = setOf(".db", ".sqlite", ".sqlite3", ".db-wal", ".db-shm")
        private val BUILTIN_NODE_MODULES = setOf(
            "assert", "async_hooks", "buffer", "child_process", "cluster", "console",
            "constants", "crypto", "dgram", "diagnostics_channel", "dns", "domain",
            "events", "fs", "http", "http2", "https", "inspector", "module", "net",
            "os", "path", "perf_hooks", "process", "punycode", "querystring", "readline",
            "repl", "stream", "string_decoder", "sys", "timers", "tls", "trace_events",
            "tty", "url", "util", "v8", "vm", "wasi", "worker_threads", "zlib"
        )
    }

    @Volatile
    private var isRunning = false
    private var serverSocket: ServerSocket? = null
    private var gatewaySocket: ServerSocket? = null
    private val appServerSockets = ConcurrentHashMap<String, ServerSocket>()
    private val appProcesses = ConcurrentHashMap<String, Process>()
    private val appNodeLogs = ConcurrentHashMap<String, String>()
    private val appLogLines = ConcurrentHashMap<String, ArrayDeque<String>>()
    private val intentionallyStoppedApps = ConcurrentHashMap.newKeySet<String>()
    private val appRestartCounts = ConcurrentHashMap<String, Int>()
    private val appWatchdogState = ConcurrentHashMap<String, String>()
    private val appStartTimes = ConcurrentHashMap<String, Long>()
    private val appStartGenerations = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
    private val deployLocks = ConcurrentHashMap<String, Any>()
    private val appCpuSamples = ConcurrentHashMap<String, Pair<Long, Long>>()
    @Volatile
    private var mariadbCpuSample: Pair<Long, Long>? = null
    private val executor = Executors.newCachedThreadPool()

    private fun getDefaultMaxRamMb(): Int {
        return prefs.getInt("expert_default_max_ram_mb", 256).coerceIn(64, 2048)
    }

    private fun isWatchdogEnabled(): Boolean {
        return prefs.getBoolean("expert_watchdog_enabled", true)
    }

    private fun getWatchdogMaxRestarts(): Int {
        return prefs.getInt("expert_watchdog_max_restarts", 5).coerceIn(1, 20)
    }

    private fun appendAppLog(appName: String, rawLine: String) {
        val clean = rawLine.trimEnd()
        if (clean.isEmpty()) return
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val formatted = if (clean.startsWith("[")) clean else "[$ts] $clean"
        val deque = appLogLines.getOrPut(appName) { ArrayDeque(MAX_LOG_LINES_PER_APP) }
        synchronized(deque) {
            if (deque.size >= MAX_LOG_LINES_PER_APP) deque.removeFirst()
            deque.addLast(formatted)
            val tail = if (deque.size <= 25) deque.toList() else deque.toList().takeLast(25)
            appNodeLogs[appName] = tail.joinToString("\n")
        }
        maybeEnqueueRuntimeErrorFromLog(appName, clean)
    }

    private data class AuthRateBucket(
        var failures: Int = 0,
        var windowStartMs: Long = 0L,
        var blockedUntilMs: Long = 0L
    )

    private val authRateBuckets = ConcurrentHashMap<String, AuthRateBucket>()
    private val pendingPageviews = ConcurrentLinkedQueue<EmbeddedDatabaseEngine.AnalyticsPageviewRow>()
    private val pendingEvents = ConcurrentLinkedQueue<EmbeddedDatabaseEngine.AnalyticsEventRow>()
    private val pendingApiErrors = ConcurrentLinkedQueue<EmbeddedDatabaseEngine.AnalyticsApiErrorRow>()
    private val analyticsWorkerStarted = AtomicBoolean(false)
    private val collectRateBuckets = ConcurrentHashMap<String, Pair<Long, Int>>()
    private val apiErrorRateBuckets = ConcurrentHashMap<String, Pair<Long, Int>>()

    @Volatile
    private var analyticsSaltDate: String = ""

    @Volatile
    private var analyticsDailySalt: String = ""

    @Volatile
    private var lastAnalyticsPruneDay: String = ""

    private val prefs by lazy {
        SecurePrefsManager.getPrefs(context)
    }

    private val dbEngine by lazy {
        EmbeddedDatabaseEngine(context.applicationContext)
    }

    private val appSelfUpdater by lazy {
        AppSelfUpdater(context.applicationContext)
    }

    private val deployedAppsBaseDir by lazy {
        File(context.filesDir, "deployed_apps").apply { mkdirs() }
    }

    @Volatile
    var publicTunnelUrl: String? = null

    @Volatile
    var tunnelStatus: String = "connecting"

    @Volatile
    var tunnelLastError: String? = null

    private val tunnelLogLines = ArrayDeque<String>(45)

    fun appendTunnelLog(rawLine: String) {
        val clean = rawLine.trimEnd()
        if (clean.isEmpty()) return
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val formatted = if (clean.startsWith("[")) clean else "[$ts] $clean"
        synchronized(tunnelLogLines) {
            if (tunnelLogLines.size >= 40) tunnelLogLines.removeFirst()
            tunnelLogLines.addLast(formatted)
        }
    }

    fun clearTunnelLogs() {
        synchronized(tunnelLogLines) {
            tunnelLogLines.clear()
        }
    }

    @Synchronized
    fun start() {
        val controlAlive = serverSocket != null && !serverSocket!!.isClosed
        val gatewayAlive = gatewaySocket != null && !gatewaySocket!!.isClosed
        if (isRunning && controlAlive && gatewayAlive) return
        isRunning = true

        // 1. Iniciar servidor principal del Panel de Configuración (0.0.0.0:4000)
        if (!controlAlive) {
            thread(name = "CPS-Embedded-HTTP-$port") {
                try {
                    val srv = ServerSocket()
                    srv.reuseAddress = true
                    srv.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port), 50)
                    serverSocket = srv
                    Log.i(TAG, "Control Plane escuchando en red interna 0.0.0.0:$port (LAN IP: ${getDeviceLanIp()}:$port)")
                    while (isRunning && !srv.isClosed) {
                        val client = srv.accept() ?: break
                        executor.execute { handleClient(client) }
                    }
                } catch (e: Exception) {
                    if (isRunning) Log.e(TAG, "Error en servidor HTTP embebido (:$port)", e)
                }
            }
        }

        // 2. Iniciar Gateway reverso en 0.0.0.0:8080 (para el túnel Cloudflare y acceso general)
        if (!gatewayAlive) {
            thread(name = "CPS-Gateway-$GATEWAY_PORT") {
                try {
                    val gw = ServerSocket()
                    gw.reuseAddress = true
                    gw.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), GATEWAY_PORT), 50)
                    gatewaySocket = gw
                    Log.i(TAG, "Gateway de Apps escuchando en 0.0.0.0:$GATEWAY_PORT")
                    while (isRunning && !gw.isClosed) {
                        val client = gw.accept() ?: break
                        executor.execute { handleGatewayClient(client) }
                    }
                } catch (e: Exception) {
                    if (isRunning) Log.e(TAG, "Error en Gateway HTTP (:$GATEWAY_PORT)", e)
                }
            }
        }

        // 3. Levantar los servidores dedicados (ej. :3001, :3003) de las apps que ya estaban guardadas
        if (appServerSockets.isEmpty()) {
            restoreRunningAppServers()
        }

        // 4. Inicializar MariaDB en segundo plano desde el arranque (evita espera lazy al abrir pestañas)
        executor.execute { runCatching { dbEngine.isDaemonHealthy() } }

        // 5. Iniciar recolector asíncrono por lotes para analítica nativa en MariaDB
        startAnalyticsWorker()
    }

    fun stop() {
        isRunning = false
        runCatching { flushAnalyticsQueueNow() }
        dbEngine.shutdownEngine()
        runCatching { serverSocket?.close() }
        runCatching { gatewaySocket?.close() }
        for ((_, sock) in appServerSockets) {
            runCatching { sock.close() }
        }
        appServerSockets.clear()
        for ((_, proc) in appProcesses) {
            runCatching { proc.destroyForcibly() }
        }
        appProcesses.clear()
    }

    private fun restoreRunningAppServers() {
        val projects = loadSavedProjects()
        val keys = projects.keys()
        while (keys.hasNext()) {
            val appName = keys.next()
            val info = projects.optJSONObject(appName) ?: continue
            val appPort = info.optInt("activePort", 3001)
            startDedicatedAppServer(appName, appPort)
        }
    }

    /**
     * Abre un ServerSocket real en `0.0.0.0:<appPort>` (ej. 3001) y, si el proyecto contiene
     * un Backend Node.js, .NET 10 o Go ARM64, levanta su proceso real supervisado por Watchdog.
     */
    private fun nextAppGeneration(appName: String): Long {
        return appStartGenerations.getOrPut(appName) { java.util.concurrent.atomic.AtomicLong(0L) }.incrementAndGet()
    }

    private fun currentAppGeneration(appName: String): Long {
        return appStartGenerations[appName]?.get() ?: 0L
    }

    private fun startDedicatedAppServer(appName: String, appPort: Int) {
        stopDedicatedAppServer(appName)
        val gen = nextAppGeneration(appName)
        intentionallyStoppedApps.remove(appName)
        appRestartCounts[appName] = 0
        appWatchdogState[appName] = "starting"
        executor.execute {
            if (currentAppGeneration(appName) != gen || intentionallyStoppedApps.contains(appName)) return@execute
            runCatching { startAppNodeProcessIfPresent(appName, appPort) }
                .onFailure { err ->
                    if (currentAppGeneration(appName) == gen) {
                        appWatchdogState[appName] = "error_start"
                        appendAppLog(appName, "[CPS-Runtime] ❌ Error iniciando '$appName': ${err.javaClass.simpleName}: ${err.message}")
                        Log.e(TAG, "Error iniciando '$appName'", err)
                    }
                }
        }
        thread(name = "CPS-App-$appName-$appPort") {
            var boundSocket: ServerSocket? = null
            for (attempt in 1..15) {
                if (!isRunning || currentAppGeneration(appName) != gen || intentionallyStoppedApps.contains(appName)) {
                    return@thread
                }
                try {
                    val sock = ServerSocket()
                    sock.reuseAddress = true
                    sock.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), appPort), 50)
                    boundSocket = sock
                    break
                } catch (bindErr: Exception) {
                    if (attempt == 15) {
                        Log.w(TAG, "No se pudo enlazar puerto $appPort para '$appName' tras 15 intentos: ${bindErr.message}")
                        return@thread
                    }
                    runCatching { Thread.sleep(150) }
                }
            }
            val sock = boundSocket ?: return@thread
            if (currentAppGeneration(appName) != gen || intentionallyStoppedApps.contains(appName)) {
                runCatching { sock.close() }
                return@thread
            }
            try {
                appServerSockets[appName] = sock
                Log.i(TAG, "App '$appName' sirviendo en http://${getDeviceLanIp()}:$appPort")
                while (isRunning && !sock.isClosed && currentAppGeneration(appName) == gen) {
                    val client = sock.accept() ?: break
                    executor.execute { handleDedicatedAppClient(appName, appPort, client) }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Servidor de app '$appName' en puerto $appPort finalizado: ${e.message}")
            } finally {
                runCatching { sock.close() }
            }
        }
    }

    private fun stopDedicatedAppServer(appName: String, waitPortReleasePort: Int? = null) {
        nextAppGeneration(appName)
        intentionallyStoppedApps.add(appName)
        appWatchdogState[appName] = "stopped"
        appServerSockets.remove(appName)?.let { sock ->
            runCatching { sock.close() }
        }
        appProcesses.remove(appName)?.let { proc ->
            runCatching { proc.destroy() }
            runCatching {
                if (!proc.waitFor(1200, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                    proc.waitFor(1000, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            }
        }
        if (waitPortReleasePort != null) {
            val internalPort = waitPortReleasePort + 10000
            for (i in 0 until 25) {
                if (!isLocalPortOpen(internalPort, 60) && !isLocalPortOpen(waitPortReleasePort, 60)) {
                    break
                }
                runCatching { Thread.sleep(100) }
            }
        }
    }

    /**
     * Detecta si el directorio desplegado de `appName` contiene una aplicación Node.js
     * y la ejecuta en segundo plano redirigiendo su puerto interno a `appPort + 10000` (ej. 13001),
     * aplicando límite de RAM (`--max-old-space-size`), almacén compartido de dependencias y Watchdog.
     */
    @Synchronized
    private fun startAppNodeProcessIfPresent(appName: String, appPort: Int) {
        val baseDir = File(deployedAppsBaseDir, appName)
        if (!baseDir.exists()) return
        val appRoot = resolveEffectiveAppRoot(baseDir)
        val entryScript = findNodeEntryScript(appRoot)
        if (entryScript == null) {
            val dotnetEntry = findDotnetEntryAssembly(appRoot)
            if (dotnetEntry != null) {
                startAppDotnetProcessIfPresent(appName, appPort, appRoot, dotnetEntry.first, dotnetEntry.second)
                return
            }
            val goBinary = findGoBinaryEntry(appRoot, appName)
            if (goBinary != null) {
                startAppGoProcessIfPresent(appName, appPort, appRoot, goBinary)
                return
            }
            if (hasUnpublishedDotnetSource(appRoot)) {
                appWatchdogState[appName] = "missing_publish"
                appendAppLog(
                    appName,
                    "[CPS-DotNet] ⚠️ Proyecto .NET detectado (*.csproj) sin compilar. Ejecutá 'dotnet publish -c Release -o ./publish' en tu PC y subí el contenido de la carpeta 'publish/' en el .ZIP."
                )
                return
            }
            val appRole = loadSavedProjects().optJSONObject(appName)?.optString("appRole", "frontend") ?: "frontend"
            diagnoseIncompatibleAppPackage(appName, appRoot, appRole)
            return
        }

        val existingProc = appProcesses[appName]
        val internalNodePort = appPort + 10000
        if (existingProc != null && existingProc.isAlive && isLocalPortOpen(internalNodePort, 150)) {
            return
        }

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val muslLinker = File(nativeLibDir, "libalpine_musl.so")
        val nodeBin = File(nativeLibDir, "libnode.so")
        if (!muslLinker.exists() || !nodeBin.exists()) {
            Log.w(TAG, "Binario libnode.so no disponible para iniciar '$appName'")
            return
        }

        runCatching { Os.chmod(muslLinker.absolutePath, 493) }
        runCatching { Os.chmod(nodeBin.absolutePath, 493) }

        val libSearchPath = dbEngine.getLibSearchPath()
        val globalNodeModules = dbEngine.getNodeGlobalModulesPath()
        val sharedNodeModules = dbEngine.getSharedNodeModulesPath()
        ensureNodeModulesLinked(appRoot, globalNodeModules, sharedNodeModules)

        val preloadFile = File(context.filesDir, "cps_node_preload.cjs")
        preloadFile.writeText(
            """
            const net = require('net');
            const dns = require('dns');
            const Module = require('module');
            const path = require('path');
            const fs = require('fs');

            if (dns.setDefaultResultOrder) {
              dns.setDefaultResultOrder('ipv4first');
            }

            if (typeof BigInt !== 'undefined' && !BigInt.prototype.toJSON) {
              BigInt.prototype.toJSON = function() { return Number(this); };
            }

            process.on('unhandledRejection', (reason) => {
              console.error('[CPS-UnhandledRejection]', reason);
            });
            process.on('uncaughtException', (err) => {
              console.error('[CPS-UncaughtException]', err);
            });

            const extraModPaths = [
              process.env.CPS_SHARED_NODE_MODULES || '',
              process.env.CPS_GLOBAL_NODE_MODULES || ''
            ].filter(Boolean);

            for (const modDir of extraModPaths) {
              if (Array.isArray(Module.globalPaths) && !Module.globalPaths.includes(modDir)) {
                Module.globalPaths.push(modDir);
              }
              const parentDir = path.dirname(modDir);
              if (Array.isArray(Module.globalPaths) && !Module.globalPaths.includes(parentDir)) {
                Module.globalPaths.push(parentDir);
              }
            }

            const origNodeModulePaths = Module._nodeModulePaths;
            Module._nodeModulePaths = function(from) {
              const paths = origNodeModulePaths.call(this, from) || [];
              for (const modDir of extraModPaths) {
                if (!paths.includes(modDir)) paths.push(modDir);
              }
              return paths;
            };

            const origResolveLookupPaths = Module._resolveLookupPaths;
            Module._resolveLookupPaths = function(request, parent) {
              const paths = origResolveLookupPaths.call(this, request, parent) || [];
              for (const modDir of extraModPaths) {
                if (!paths.includes(modDir)) paths.push(modDir);
              }
              return paths;
            };

            const origResolveFilename = Module._resolveFilename;
            Module._resolveFilename = function(request, parent, isMain, options) {
              try {
                return origResolveFilename.call(this, request, parent, isMain, options);
              } catch (err) {
                if (!request.startsWith('.') && !request.startsWith('/')) {
                  for (const modDir of extraModPaths) {
                    const candidateDir = path.join(modDir, request);
                    if (fs.existsSync(candidateDir)) {
                      const candidatePkg = path.join(candidateDir, 'package.json');
                      if (fs.existsSync(candidatePkg)) {
                        try {
                          const pkg = JSON.parse(fs.readFileSync(candidatePkg, 'utf8'));
                          const mainFile = pkg.main || 'index.js';
                          const resolvedMain = path.resolve(candidateDir, mainFile);
                          if (fs.existsSync(resolvedMain)) {
                            return resolvedMain;
                          }
                        } catch (_pe) {}
                      }
                      const candidateIndex = path.join(candidateDir, 'index.js');
                      if (fs.existsSync(candidateIndex)) {
                        return candidateIndex;
                      }
                    }
                    const candidateJs = candidateDir + '.js';
                    if (fs.existsSync(candidateJs)) {
                      return candidateJs;
                    }
                  }
                }
                throw err;
              }
            };

            const origLoad = Module._load;
            Module._load = function(request, parent, isMain) {
              if (request === 'bcrypt') {
                try {
                  return origLoad.apply(this, arguments);
                } catch (_e) {
                  return origLoad.call(this, 'bcryptjs', parent, isMain);
                }
              }
              const mod = origLoad.apply(this, arguments);
              if ((request === 'mariadb' || request === 'mysql2' || request === 'mysql2/promise' || request === 'mysql') && mod) {
                const patchCfg = (cfg) => {
                  if (typeof cfg === 'string') {
                    return cfg.replace('localhost', '127.0.0.1');
                  }
                  if (!cfg || typeof cfg !== 'object') return cfg;
                  const copy = Object.assign({}, cfg);
                  if (!copy.host || copy.host === 'localhost') copy.host = '127.0.0.1';
                  if (!copy.port) copy.port = 3306;
                  if (request === 'mariadb') {
                    if (copy.allowPublicKeyRetrieval === undefined) copy.allowPublicKeyRetrieval = true;
                    if (copy.insertIdAsNumber === undefined) copy.insertIdAsNumber = true;
                    if (copy.bigIntAsNumber === undefined) copy.bigIntAsNumber = true;
                  }
                  if (!copy.password && process.env.DB_PASSWORD) {
                    copy.password = process.env.DB_PASSWORD;
                  }
                  if (!copy.database && process.env.DB_NAME) {
                    copy.database = process.env.DB_NAME;
                  }
                  return copy;
                };
                if (typeof mod.createPool === 'function' && !mod.__cpsPatched) {
                  const origPool = mod.createPool;
                  mod.createPool = function(cfg) { return origPool.call(this, patchCfg(cfg)); };
                  const origConn = mod.createConnection;
                  if (typeof origConn === 'function') {
                    mod.createConnection = function(cfg) { return origConn.call(this, patchCfg(cfg)); };
                  }
                  mod.__cpsPatched = true;
                }
              }
              return mod;
            };

            const origListen = net.Server.prototype.listen;
            const targetPort = parseInt(process.env.CPS_INTERNAL_PORT || '$internalNodePort', 10);
            net.Server.prototype.listen = function(...args) {
              if (args.length > 0 && typeof args[0] === 'number' && args[0] !== targetPort) {
                args[0] = targetPort;
              } else if (args.length > 0 && typeof args[0] === 'string' && /^\d+$/.test(args[0])) {
                args[0] = targetPort;
              } else if (args.length > 0 && typeof args[0] === 'object' && args[0] !== null && args[0].port) {
                args[0] = Object.assign({}, args[0], { port: targetPort, host: '127.0.0.1' });
              }
              return origListen.apply(this, args);
            };
            """.trimIndent()
        )

        val projects = loadSavedProjects()
        val appConfig = projects.optJSONObject(appName)
        val appMaxRamMb = (appConfig?.optInt("maxRamMb", 0)?.takeIf { it >= 64 } ?: getDefaultMaxRamMb()).coerceIn(64, 2048)
        val cpuPriorityNice = (appConfig?.optInt("cpuPriorityNice", 0) ?: 0).coerceIn(0, 19)
        val workerThreads = (appConfig?.optInt("workerThreads", 4) ?: 4).coerceIn(1, 16)

        val localNodeModules = File(appRoot, "node_modules").absolutePath
        val baseArgs = mutableListOf(
            muslLinker.absolutePath,
            "--library-path",
            libSearchPath,
            nodeBin.absolutePath,
            "--max-old-space-size=$appMaxRamMb",
            "--dns-result-order=ipv4first",
            "--require",
            preloadFile.absolutePath,
            entryScript.absolutePath
        )
        val args = if (cpuPriorityNice > 0 && File("/system/bin/nice").exists()) {
            listOf("/system/bin/nice", "-n", cpuPriorityNice.toString()) + baseArgs
        } else {
            baseArgs
        }

        val pb = ProcessBuilder(args)
            .directory(entryScript.parentFile ?: appRoot)
            .redirectErrorStream(true)

        val env = pb.environment()
        // Cargar variables del archivo .env si existe en appRoot o junto al script (validando claves seguras)
        for (candidateEnv in listOf(File(appRoot, ".env"), File(entryScript.parentFile ?: appRoot, ".env"))) {
            if (candidateEnv.exists() && candidateEnv.isFile) {
                runCatching {
                    candidateEnv.readLines(Charsets.UTF_8).forEach { rawLine ->
                        val trimmed = rawLine.trim()
                        if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                            val k = trimmed.substringBefore("=").trim()
                            val v = SecurityUtils.sanitizeEnvValue(trimmed.substringAfter("=")).trim('"', '\'')
                            if (SecurityUtils.isSafeEnvKey(k)) env[k] = v
                        }
                    }
                }
            }
        }

        env["PORT"] = internalNodePort.toString()
        env["CPS_INTERNAL_PORT"] = internalNodePort.toString()
        env["CPS_APP_NAME"] = appName
        env["CPS_MAX_RAM_MB"] = appMaxRamMb.toString()
        env["CPS_GLOBAL_NODE_MODULES"] = globalNodeModules
        env["CPS_SHARED_NODE_MODULES"] = sharedNodeModules
        env["HOST"] = "127.0.0.1"
        env["NODE_ENV"] = env["NODE_ENV"]?.takeIf { it.isNotBlank() } ?: "production"
        env["NODE_PATH"] = "$localNodeModules:$sharedNodeModules:$globalNodeModules"
        env["LD_LIBRARY_PATH"] = libSearchPath
        env["UV_THREADPOOL_SIZE"] = workerThreads.toString()
        env["HOME"] = appRoot.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath
        val icuDataPath = dbEngine.getIcuDataPath()
        if (icuDataPath != null) {
            env["ICU_DATA"] = icuDataPath
            env["NODE_ICU_DATA"] = icuDataPath
        }

        val projectDb = appConfig?.optString("dbName")?.takeIf { it.isNotBlank() }
            ?: appConfig?.optString("database")?.takeIf { it.isNotBlank() }

        // Si el usuario especificó una BD en su .env, respetarla siempre con máxima prioridad
        val envDb = env["DB_NAME"]?.takeIf { it.isNotBlank() }
            ?: env["DB_DATABASE"]?.takeIf { it.isNotBlank() }
            ?: env["DATABASE"]?.takeIf { it.isNotBlank() }
            ?: env["MYSQL_DATABASE"]?.takeIf { it.isNotBlank() }
            ?: env["DATABASE_NAME"]?.takeIf { it.isNotBlank() }

        val effectiveDb = envDb ?: projectDb ?: EmbeddedDatabaseEngine.DEFAULT_DB_NAME
        if (effectiveDb != EmbeddedDatabaseEngine.DEFAULT_DB_NAME) {
            runCatching { dbEngine.createDatabase(effectiveDb, null, null) }
        }

        if (env["DB_HOST"].isNullOrBlank() || env["DB_HOST"] == "localhost") env["DB_HOST"] = "127.0.0.1"
        if (env["DB_PORT"].isNullOrBlank()) env["DB_PORT"] = "3306"
        if (env["DB_USER"].isNullOrBlank() || env["DB_USER"] == "root") env["DB_USER"] = dbEngine.getDbUser()
        if (env["DB_PASS"].isNullOrBlank()) env["DB_PASS"] = dbEngine.getDbPassword()
        if (env["DB_PASSWORD"].isNullOrBlank()) env["DB_PASSWORD"] = dbEngine.getDbPassword()

        env["DB_NAME"] = effectiveDb
        env["DB_DATABASE"] = effectiveDb
        env["DATABASE"] = effectiveDb
        env["MYSQL_DATABASE"] = effectiveDb
        env["DATABASE_NAME"] = effectiveDb

        appProcesses.remove(appName)?.let { runCatching { it.destroyForcibly() } }
        appCpuSamples.remove(appName)
        val startTimestamp = System.currentTimeMillis()
        appStartTimes[appName] = startTimestamp
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            appWatchdogState[appName] = "error_start"
            appendAppLog(appName, "[CPS-Runtime] ❌ Error iniciando proceso Node.js: ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "Error ejecutando pb.start() para Node '$appName'", e)
            return
        }
        appProcesses[appName] = proc
        appWatchdogState[appName] = "running"
        appendAppLog(appName, "[CPS-Runtime] 🚀 Iniciando '${entryScript.name}' (Puerto :$appPort -> Interno :$internalNodePort · RAM máx: ${appMaxRamMb}MB · BD: '$effectiveDb')")
        Log.i(TAG, "Proceso Node.js iniciado para '$appName' (${entryScript.absolutePath}) en puerto interno $internalNodePort")

        thread(name = "CPS-NodeLog-$appName", isDaemon = true) {
            runCatching {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isNotBlank()) {
                            appendAppLog(appName, line)
                        }
                        Log.i(TAG, "[Node:$appName] $line")
                    }
                }
            }
            val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (isRunning && !intentionallyStoppedApps.contains(appName) && appProcesses[appName] === proc) {
                val uptimeMs = System.currentTimeMillis() - startTimestamp
                if (uptimeMs > 60_000L) {
                    appRestartCounts[appName] = 0
                }
                if (isWatchdogEnabled()) {
                    val crashes = (appRestartCounts[appName] ?: 0) + 1
                    appRestartCounts[appName] = crashes
                    val maxRestarts = getWatchdogMaxRestarts()
                    if (crashes <= maxRestarts) {
                        val backoffSec = minOf(25, crashes * 3)
                        appWatchdogState[appName] = "restarting ($crashes/$maxRestarts)"
                        appendAppLog(appName, "[CPS-Watchdog] ⚠️ Proceso terminado inesperadamente (código $exitCode). Auto-reiniciando en ${backoffSec}s (intento $crashes/$maxRestarts)...")
                        runCatching { Thread.sleep(backoffSec * 1000L) }
                        if (isRunning && !intentionallyStoppedApps.contains(appName)) {
                            runCatching { startAppNodeProcessIfPresent(appName, appPort) }
                        }
                    } else {
                        appWatchdogState[appName] = "crash_loop"
                        appendAppLog(appName, "[CPS-Watchdog] 🛑 Auto-reinicio pausado tras $maxRestarts fallos consecutivos. Revisá la consola o instalá las dependencias faltantes.")
                    }
                } else {
                    appWatchdogState[appName] = "exited ($exitCode)"
                    appendAppLog(appName, "[CPS-Runtime] Proceso finalizado (código $exitCode). Watchdog desactivado.")
                }
            }
        }
    }

    /**
     * Unifica en el almacén compartido (`sharedNodeModulesPath`) los enlaces simbólicos de los
     * paquetes incluidos de fábrica (`globalNodeModulesPath`) junto con los paquetes instalados
     * bajo demanda por el usuario, y enlaza `appRoot/node_modules` hacia este almacén común.
     */
    private fun ensureNodeModulesLinked(appRoot: File, globalNodeModulesPath: String, sharedNodeModulesPath: String) {
        val globalDir = File(globalNodeModulesPath)
        val sharedDir = File(sharedNodeModulesPath).apply { mkdirs() }
        if (!globalDir.exists()) return

        // 1. Asegurar que todos los paquetes de fábrica estén enlazados dentro del almacén compartido
        runCatching {
            val globalPkgs = globalDir.listFiles() ?: emptyArray()
            for (pkg in globalPkgs) {
                if (pkg.name.startsWith("@") && pkg.isDirectory) {
                    val scopeDir = File(sharedDir, pkg.name).apply { mkdirs() }
                    val scopedChildren = pkg.listFiles() ?: emptyArray()
                    for (sub in scopedChildren) {
                        val destSub = File(scopeDir, sub.name)
                        if (!destSub.exists()) {
                            runCatching { Os.symlink(sub.absolutePath, destSub.absolutePath) }
                        }
                    }
                } else {
                    val destPkg = File(sharedDir, pkg.name)
                    if (!destPkg.exists()) {
                        runCatching { Os.symlink(pkg.absolutePath, destPkg.absolutePath) }
                    }
                }
            }
        }

        // 2. Enlazar node_modules en los directorios padre hacia sharedDir
        for (parentDir in listOf(context.filesDir, deployedAppsBaseDir)) {
            val link = File(parentDir, "node_modules")
            runCatching {
                if (java.nio.file.Files.isSymbolicLink(link.toPath())) {
                    java.nio.file.Files.deleteIfExists(link.toPath())
                }
                if (!link.exists()) {
                    Os.symlink(sharedDir.absolutePath, link.absolutePath)
                }
            }
        }

        // 3. Enlazar appRoot/node_modules hacia sharedDir (o completar paquetes faltantes si tiene carpeta propia)
        val appNodeModules = File(appRoot, "node_modules")
        runCatching {
            if (java.nio.file.Files.isSymbolicLink(appNodeModules.toPath())) {
                val target = runCatching { java.nio.file.Files.readSymbolicLink(appNodeModules.toPath()) }.getOrNull()
                if (target == null || target.toString() != sharedDir.absolutePath || !appNodeModules.exists()) {
                    java.nio.file.Files.deleteIfExists(appNodeModules.toPath())
                    Os.symlink(sharedDir.absolutePath, appNodeModules.absolutePath)
                }
            } else if (!appNodeModules.exists()) {
                Os.symlink(sharedDir.absolutePath, appNodeModules.absolutePath)
            } else if (appNodeModules.isDirectory) {
                val sharedPkgs = sharedDir.listFiles() ?: emptyArray()
                for (pkg in sharedPkgs) {
                    val targetPkg = File(appNodeModules, pkg.name)
                    if (!targetPkg.exists()) {
                        runCatching { Os.symlink(pkg.absolutePath, targetPkg.absolutePath) }
                    }
                }
            }
        }
    }

    private fun ensureAppNodeServerReady(appName: String, appPort: Int): Boolean {
        val internalNodePort = appPort + 10000
        if (isLocalPortOpen(internalNodePort, 150)) return true

        val baseDir = File(deployedAppsBaseDir, appName)
        if (!baseDir.exists()) return false
        val appRoot = resolveEffectiveAppRoot(baseDir)
        val isNode = findNodeEntryScript(appRoot) != null
        val isDotnet = !isNode && findDotnetEntryAssembly(appRoot) != null
        val isGo = !isNode && !isDotnet && findGoBinaryEntry(appRoot, appName) != null
        if (!isNode && !isDotnet && !isGo) return false

        val proc = appProcesses[appName]
        if (proc == null || !proc.isAlive) {
            runCatching { startAppNodeProcessIfPresent(appName, appPort) }
                .onFailure { err ->
                    appWatchdogState[appName] = "error_start"
                    appendAppLog(appName, "[CPS-Runtime] ❌ Error iniciando '$appName': ${err.javaClass.simpleName}: ${err.message}")
                    Log.e(TAG, "Error en ensureAppNodeServerReady('$appName')", err)
                }
        }

        val maxWaitSteps = when {
            isDotnet -> 45
            isGo -> 30
            else -> 20
        }
        repeat(maxWaitSteps) {
            if (isLocalPortOpen(internalNodePort, 150)) return true
            if (appProcesses[appName]?.isAlive == false) return false
            Thread.sleep(150)
        }
        return isLocalPortOpen(internalNodePort, 150)
    }

    /**
     * Busca un ensamblado .NET compilado/publicado (`<AppName>.runtimeconfig.json` + `<AppName>.dll`).
     * Prioriza carpetas `publish/`, luego `bin/Release/`, luego la raíz, y por último `bin/Debug/`.
     */
    private fun findDotnetEntryAssembly(appRoot: File): Pair<File, File>? {
        if (!appRoot.exists()) return null
        val configs = appRoot.walkTopDown()
            .maxDepth(5)
            .onEnter {
                val n = it.name.lowercase()
                n != "node_modules" && n != "__macosx" && n != ".git" && n != "obj" && n != "wwwroot"
            }
            .filter { it.isFile && it.name.endsWith(".runtimeconfig.json", ignoreCase = true) }
            .toList()

        if (configs.isEmpty()) return null

        val ranked = configs.mapNotNull { cfg ->
            val dir = cfg.parentFile ?: return@mapNotNull null
            val baseName = cfg.name.removeSuffix(".runtimeconfig.json")
            val dll = File(dir, "$baseName.dll")
            if (!dll.exists() || !dll.isFile) return@mapNotNull null

            val pathLower = cfg.absolutePath.lowercase()
            val score = when {
                pathLower.contains("/publish/") || pathLower.contains("\\publish\\") -> 100
                dir.canonicalPath == appRoot.canonicalPath -> 90
                pathLower.contains("/release/") || pathLower.contains("\\release\\") -> 80
                pathLower.contains("/debug/") || pathLower.contains("\\debug\\") -> 60
                else -> 50
            }
            Triple(score, dll, dir)
        }.sortedByDescending { it.first }

        val best = ranked.firstOrNull() ?: return null
        val contentRoot = if (File(best.third, "wwwroot").exists() || File(best.third, "appsettings.json").exists()) {
            best.third
        } else if (File(appRoot, "wwwroot").exists() || File(appRoot, "Views").exists()) {
            appRoot
        } else {
            best.third
        }
        return best.second to contentRoot
    }

    private fun hasUnpublishedDotnetSource(appRoot: File): Boolean {
        if (!appRoot.exists()) return false
        return appRoot.walkTopDown()
            .maxDepth(3)
            .onEnter { it.name != "node_modules" && !it.name.startsWith(".") && it.name != "__MACOSX" }
            .any { it.isFile && (it.name.endsWith(".csproj", ignoreCase = true) || it.name.endsWith(".sln", ignoreCase = true)) }
    }

    /**
     * Inicia una aplicación .NET / ASP.NET Core usando `libdotnet.so` (ARM64 Alpine)
     * escuchando en `http://127.0.0.1:<appPort + 10000>`, con límite de RAM, .env, MariaDB y Watchdog.
     */
    @Synchronized
    private fun startAppDotnetProcessIfPresent(
        appName: String,
        appPort: Int,
        appRoot: File,
        dllFile: File,
        contentRoot: File
    ) {
        val internalPort = appPort + 10000
        val existingProc = appProcesses[appName]
        if (existingProc != null && existingProc.isAlive && isLocalPortOpen(internalPort, 150)) {
            return
        }

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val muslLinker = File(nativeLibDir, "libalpine_musl.so")
        val customHostBin = File(nativeLibDir, "libcps_dotnet_host.so")
        val dotnetBin = File(nativeLibDir, "libdotnet.so")
        val launcherBin = if (customHostBin.exists()) customHostBin else dotnetBin
        if (!muslLinker.exists() || !launcherBin.exists()) {
            appendAppLog(appName, "[CPS-DotNet] ❌ El runtime .NET 10 no está empaquetado en esta APK.")
            Log.w(TAG, "Binario .NET no disponible para iniciar '$appName'")
            return
        }

        val dotnetRootPath = dbEngine.ensureDotnetRuntimeExtracted()
        if (dotnetRootPath == null) {
            appendAppLog(appName, "[CPS-DotNet] ❌ No se pudo inicializar el entorno .NET 10 ARM64.")
            return
        }

        val hostfxrSo = File(dotnetRootPath, "host/fxr")
            .listFiles()
            ?.firstOrNull { File(it, "libhostfxr.so").exists() }
            ?.let { File(it, "libhostfxr.so") }

        runCatching { Os.chmod(muslLinker.absolutePath, 493) }
        runCatching { Os.chmod(launcherBin.absolutePath, 493) }

        val libSearchPath = dbEngine.getLibSearchPath()
        val projects = loadSavedProjects()
        val appConfig = projects.optJSONObject(appName)
        val appMaxRamMb = (appConfig?.optInt("maxRamMb", 0)?.takeIf { it >= 64 } ?: getDefaultMaxRamMb()).coerceIn(64, 2048)
        val cpuCoresLimit = (appConfig?.optInt("cpuCoresLimit", 0) ?: 0).coerceIn(0, Runtime.getRuntime().availableProcessors())
        val cpuPriorityNice = (appConfig?.optInt("cpuPriorityNice", 0) ?: 0).coerceIn(0, 19)
        val gcHeapHex = (appMaxRamMb.toLong() * 1024L * 1024L).toString(16)

        val baseArgs = if (customHostBin.exists()) {
            listOf(
                muslLinker.absolutePath,
                "--argv0",
                "$dotnetRootPath/dotnet",
                "--library-path",
                libSearchPath,
                launcherBin.absolutePath,
                "--urls",
                "http://127.0.0.1:$internalPort",
                "--contentRoot",
                contentRoot.absolutePath
            )
        } else {
            listOf(
                muslLinker.absolutePath,
                "--argv0",
                "$dotnetRootPath/dotnet",
                "--library-path",
                libSearchPath,
                launcherBin.absolutePath,
                "--roll-forward",
                "Major",
                dllFile.absolutePath,
                "--urls",
                "http://127.0.0.1:$internalPort",
                "--contentRoot",
                contentRoot.absolutePath
            )
        }

        val args = if (cpuPriorityNice > 0 && File("/system/bin/nice").exists()) {
            listOf("/system/bin/nice", "-n", cpuPriorityNice.toString()) + baseArgs
        } else {
            baseArgs
        }

        val pb = ProcessBuilder(args)
            .directory(contentRoot)
            .redirectErrorStream(true)

        val env = pb.environment()
        for (candidateEnv in listOf(File(appRoot, ".env"), File(contentRoot, ".env"))) {
            if (candidateEnv.exists() && candidateEnv.isFile) {
                runCatching {
                    candidateEnv.readLines(Charsets.UTF_8).forEach { rawLine ->
                        val trimmed = rawLine.trim()
                        if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                            val k = trimmed.substringBefore("=").trim()
                            val v = SecurityUtils.sanitizeEnvValue(trimmed.substringAfter("=")).trim('"', '\'')
                            if (SecurityUtils.isSafeEnvKey(k)) env[k] = v
                        }
                    }
                }
            }
        }

        val projectDb = appConfig?.optString("dbName")?.takeIf { it.isNotBlank() }
            ?: appConfig?.optString("database")?.takeIf { it.isNotBlank() }
        val envDb = env["DB_NAME"]?.takeIf { it.isNotBlank() }
            ?: env["DB_DATABASE"]?.takeIf { it.isNotBlank() }
            ?: env["DATABASE"]?.takeIf { it.isNotBlank() }
        val effectiveDb = envDb ?: projectDb ?: EmbeddedDatabaseEngine.DEFAULT_DB_NAME
        if (effectiveDb != EmbeddedDatabaseEngine.DEFAULT_DB_NAME) {
            runCatching { dbEngine.createDatabase(effectiveDb, null, null) }
        }

        val dbUser = dbEngine.getDbUser()
        val dbPass = dbEngine.getDbPassword()

        env["CPS_DOTNET_ROOT"] = dotnetRootPath
        env["CPS_DOTNET_HOST_PATH"] = "$dotnetRootPath/dotnet"
        env["CPS_DOTNET_APP_PATH"] = dllFile.absolutePath
        if (hostfxrSo != null && hostfxrSo.exists()) {
            env["CPS_DOTNET_HOSTFXR_PATH"] = hostfxrSo.absolutePath
        }
        env["DOTNET_ROOT"] = dotnetRootPath
        env["DOTNET_ROLL_FORWARD"] = "Major"
        env["DOTNET_EnableWriteXorExecute"] = "0"
        env["COMPlus_EnableWriteXorExecute"] = "0"
        env["DOTNET_EnableDiagnostics"] = env["DOTNET_EnableDiagnostics"] ?: "0"
        env["COMPlus_EnableDiagnostics"] = env["COMPlus_EnableDiagnostics"] ?: "0"
        env["DOTNET_GCServer"] = env["DOTNET_GCServer"] ?: "0"
        env["COMPlus_gcServer"] = env["COMPlus_gcServer"] ?: "0"
        env["DOTNET_CLI_TELEMETRY_OPTOUT"] = "1"
        env["DOTNET_NOLOGO"] = "1"
        env["DOTNET_GCHeapHardLimit"] = gcHeapHex
        if (cpuCoresLimit > 0) {
            env["DOTNET_PROCESSOR_COUNT"] = cpuCoresLimit.toString()
        }
        val icuDataPath = dbEngine.getIcuDataPath()
        if (icuDataPath != null) {
            env["ICU_DATA"] = icuDataPath
            env["DOTNET_SYSTEM_GLOBALIZATION_INVARIANT"] = env["DOTNET_SYSTEM_GLOBALIZATION_INVARIANT"] ?: "0"
        } else {
            env["DOTNET_SYSTEM_GLOBALIZATION_INVARIANT"] = env["DOTNET_SYSTEM_GLOBALIZATION_INVARIANT"] ?: "1"
        }
        env["ASPNETCORE_URLS"] = "http://127.0.0.1:$internalPort"
        env["URLS"] = "http://127.0.0.1:$internalPort"
        env["PORT"] = internalPort.toString()
        env["ASPNETCORE_ENVIRONMENT"] = env["ASPNETCORE_ENVIRONMENT"]?.takeIf { it.isNotBlank() } ?: "Production"
        env["DOTNET_ENVIRONMENT"] = env["ASPNETCORE_ENVIRONMENT"]
        env["LD_LIBRARY_PATH"] = libSearchPath
        env["HOME"] = contentRoot.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath

        if (env["DB_HOST"].isNullOrBlank() || env["DB_HOST"] == "localhost") env["DB_HOST"] = "127.0.0.1"
        if (env["DB_PORT"].isNullOrBlank()) env["DB_PORT"] = "3306"
        if (env["DB_USER"].isNullOrBlank() || env["DB_USER"] == "root") env["DB_USER"] = dbUser
        if (env["DB_PASS"].isNullOrBlank()) env["DB_PASS"] = dbPass
        if (env["DB_PASSWORD"].isNullOrBlank()) env["DB_PASSWORD"] = dbPass
        env["DB_NAME"] = effectiveDb
        if (env["ConnectionStrings__DefaultConnection"].isNullOrBlank()) {
            env["ConnectionStrings__DefaultConnection"] =
                "Server=127.0.0.1;Port=3306;Database=$effectiveDb;Uid=$dbUser;Pwd=$dbPass;"
        }

        appProcesses.remove(appName)?.let { runCatching { it.destroyForcibly() } }
        appCpuSamples.remove(appName)
        val startTimestamp = System.currentTimeMillis()
        appStartTimes[appName] = startTimestamp
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            appWatchdogState[appName] = "error_start"
            appendAppLog(appName, "[CPS-DotNet] ❌ Error iniciando proceso .NET: ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "Error ejecutando pb.start() para .NET '$appName'", e)
            return
        }
        appProcesses[appName] = proc
        appWatchdogState[appName] = "running"
        appendAppLog(appName, "[CPS-DotNet] 🚀 Iniciando '${dllFile.name}' (.NET 10 · Puerto :$appPort -> Interno :$internalPort · RAM máx: ${appMaxRamMb}MB · BD: '$effectiveDb')")
        Log.i(TAG, "Proceso .NET iniciado para '$appName' (${dllFile.absolutePath}) en puerto interno $internalPort")

        thread(name = "CPS-DotnetLog-$appName", isDaemon = true) {
            runCatching {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isNotBlank()) {
                            appendAppLog(appName, line)
                        }
                        Log.i(TAG, "[DotNet:$appName] $line")
                    }
                }
            }
            val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (isRunning && !intentionallyStoppedApps.contains(appName) && appProcesses[appName] === proc) {
                val uptimeMs = System.currentTimeMillis() - startTimestamp
                if (uptimeMs > 60_000L) {
                    appRestartCounts[appName] = 0
                }
                if (isWatchdogEnabled()) {
                    val crashes = (appRestartCounts[appName] ?: 0) + 1
                    appRestartCounts[appName] = crashes
                    val maxRestarts = getWatchdogMaxRestarts()
                    if (crashes <= maxRestarts) {
                        val backoffSec = minOf(25, crashes * 3)
                        appWatchdogState[appName] = "restarting ($crashes/$maxRestarts)"
                        appendAppLog(appName, "[CPS-Watchdog] ⚠️ Proceso .NET terminado inesperadamente (código $exitCode). Auto-reiniciando en ${backoffSec}s (intento $crashes/$maxRestarts)...")
                        runCatching { Thread.sleep(backoffSec * 1000L) }
                        if (isRunning && !intentionallyStoppedApps.contains(appName)) {
                            runCatching { startAppDotnetProcessIfPresent(appName, appPort, appRoot, dllFile, contentRoot) }
                        }
                    } else {
                        appWatchdogState[appName] = "crash_loop"
                        appendAppLog(appName, "[CPS-Watchdog] 🛑 Auto-reinicio .NET pausado tras $maxRestarts fallos consecutivos. Revisá la consola.")
                    }
                } else {
                    appWatchdogState[appName] = "exited ($exitCode)"
                    appendAppLog(appName, "[CPS-DotNet] Proceso finalizado (código $exitCode). Watchdog desactivado.")
                }
            }
        }
    }

    /**
     * Lee cabecera mínima (24 bytes) de un archivo para determinar si es ELF ARM64, ELF x86_64 o Windows PE (.exe).
     * Devuelve `Pair(eiClass, eMachine)`:
     * - `(2, 183)` -> ELF 64-bit ARM64 (`aarch64`)
     * - `(2, 62)`  -> ELF 64-bit x86_64 (`amd64`)
     * - `(-1, 0x4D5A)` -> Windows PE (`.exe` / `.dll`)
     */
    private fun readElfHeaderInfo(file: File): Pair<Int, Int>? {
        if (!file.isFile || file.length() < 64L) return null
        return runCatching {
            val buf = ByteArray(24)
            FileInputStream(file).use { fis ->
                var read = 0
                while (read < buf.size) {
                    val r = fis.read(buf, read, buf.size - read)
                    if (r <= 0) break
                    read += r
                }
                if (read < 20) return null
            }
            if (buf[0] == 0x4D.toByte() && buf[1] == 0x5A.toByte()) {
                return -1 to 0x4D5A
            }
            if (buf[0] == 0x7F.toByte() && buf[1] == 'E'.code.toByte() && buf[2] == 'L'.code.toByte() && buf[3] == 'F'.code.toByte()) {
                val eiClass = buf[4].toInt() and 0xFF
                val eType = (buf[16].toInt() and 0xFF) or ((buf[17].toInt() and 0xFF) shl 8)
                val eMachine = (buf[18].toInt() and 0xFF) or ((buf[19].toInt() and 0xFF) shl 8)
                if (eType == 2 || eType == 3) {
                    return eiClass to eMachine
                }
            }
            null
        }.getOrNull()
    }

    private fun isLikelyExecutableBinaryCandidate(file: File): Boolean {
        if (!file.isFile || file.length() < 4096L) return false
        val nameLower = file.name.lowercase()
        if (nameLower.endsWith(".so") || nameLower.contains(".so.")) return false
        val ext = file.extension.lowercase()
        val nonExecExts = setOf(
            "dll", "exe", "js", "cjs", "mjs", "ts", "json", "html", "htm", "css", "map",
            "png", "jpg", "jpeg", "webp", "gif", "svg", "ico", "txt", "md", "sh", "ps1",
            "yml", "yaml", "sql", "db", "db-wal", "db-shm", "zip", "gz", "tar", "pem",
            "crt", "key", "mod", "sum", "go", "csproj", "sln", "runtimeconfig"
        )
        return ext !in nonExecExts
    }

    private fun findGoBinaryEntry(appRoot: File, appName: String): File? {
        if (!appRoot.exists()) return null
        val slug = sanitizeSlug(appName)
        val candidates = mutableListOf<Pair<Int, File>>()

        appRoot.walkTopDown()
            .maxDepth(4)
            .onEnter { dir ->
                val n = dir.name.lowercase()
                n != "node_modules" && n != ".git" && n != "__macosx" &&
                    n != "obj" && n != "wwwroot" && n != "data" && n != "logs" &&
                    n != "uploads" && n != "windows-amd64" && !n.contains("amd64")
            }
            .forEach { file ->
                if (!isLikelyExecutableBinaryCandidate(file)) return@forEach
                val info = readElfHeaderInfo(file) ?: return@forEach
                if (info.first == 2 && info.second == 183) {
                    var score = 20
                    val nameLower = file.name.lowercase()
                    val pathLower = file.absolutePath.lowercase().replace('\\', '/')
                    if (nameLower == slug || nameLower == appName.lowercase()) score += 100
                    if (file.parentFile?.canonicalPath == appRoot.canonicalPath) score += 50
                    if (pathLower.contains("arm64") || pathLower.contains("aarch64")) score += 45
                    if (pathLower.contains("/publish/") || pathLower.contains("/bin/") || pathLower.contains("/dist/")) score += 20
                    if (nameLower in setOf("server", "app", "main", "api", "media-engine")) score += 15
                    candidates.add(score to file)
                }
            }

        return candidates.maxByOrNull { it.first }?.second
    }

    private fun diagnoseIncompatibleAppPackage(appName: String, appRoot: File, role: String) {
        if (!appRoot.exists()) {
            appWatchdogState[appName] = "idle"
            return
        }

        var hasGoMod = false
        var hasGoSource = false
        val incompatibleBins = mutableListOf<String>()

        appRoot.walkTopDown()
            .maxDepth(4)
            .onEnter { dir ->
                val n = dir.name.lowercase()
                n != "node_modules" && n != ".git" && n != "__macosx" && n != "data"
            }
            .forEach { f ->
                if (!f.isFile) return@forEach
                val nameLower = f.name.lowercase()
                if (nameLower == "go.mod") hasGoMod = true
                if (f.extension.equals("go", ignoreCase = true)) hasGoSource = true
                if (f.length() >= 4096L && !nameLower.endsWith(".dll") && !nameLower.endsWith(".so")) {
                    val hdr = readElfHeaderInfo(f)
                    if (hdr != null) {
                        val rel = f.relativeToOrSelf(appRoot).path.replace('\\', '/')
                        when {
                            hdr.first == -1 && hdr.second == 0x4D5A -> incompatibleBins.add("$rel (Windows PE .exe)")
                            hdr.first == 2 && hdr.second == 62 -> incompatibleBins.add("$rel (Linux x86_64 / amd64)")
                            hdr.second == 3 -> incompatibleBins.add("$rel (Linux x86 32-bit)")
                            hdr.second != 183 -> incompatibleBins.add("$rel (arch e_machine=${hdr.second})")
                        }
                    }
                }
            }

        if (incompatibleBins.isNotEmpty() || hasGoMod || hasGoSource) {
            appWatchdogState[appName] = "incompatible_arch"
            val summary = if (incompatibleBins.isNotEmpty()) {
                "Binarios detectados incompatibles con ARM64: ${incompatibleBins.take(4).joinToString(", ")}"
            } else {
                "Código fuente Go sin compilar (go.mod / *.go)"
            }
            appendAppLog(appName, "[CPS-Go] ❌ $summary.")
            appendAppLog(
                appName,
                "[CPS-Go] 🛠️ Este celular usa CPU ARM64. Compilá de forma estática en tu PC con:\n" +
                    "  GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build -tags \"purego,nodynamic\" -trimpath -ldflags=\"-s -w\" -o ${sanitizeSlug(appName)} ./cmd/server"
            )
            appendAppLog(appName, "[CPS-Go] 📦 Luego comprimí el binario ARM64 (junto a .env si usás uno) en un .ZIP y volvé a subirlo.")
            return
        }

        if (role == "backend") {
            appWatchdogState[appName] = "no_runtime"
            appendAppLog(
                appName,
                "[CPS-Runtime] ⚠️ No se encontró punto de entrada ejecutable para '$appName' (Node.js: server.js/package.json · .NET: *.runtimeconfig.json+*.dll · Go: binario ELF linux/arm64)."
            )
        } else {
            appWatchdogState[appName] = "static"
        }
    }

    private fun ensureCaBundleFile(): File? {
        val bundleFile = File(context.filesDir, "cacerts.pem")
        if (bundleFile.exists() && bundleFile.length() > 10_000L) {
            return bundleFile
        }
        return runCatching {
            val certDirs = listOf(
                File("/apex/com.android.conscrypt/cacerts"),
                File("/system/etc/security/cacerts")
            )
            bundleFile.bufferedWriter().use { writer ->
                for (dir in certDirs) {
                    if (dir.exists() && dir.isDirectory) {
                        val files = dir.listFiles() ?: emptyArray()
                        if (files.isNotEmpty()) {
                            for (f in files) {
                                if (f.isFile && f.canRead()) {
                                    writer.write(f.readText())
                                    writer.write("\n")
                                }
                            }
                            break
                        }
                    }
                }
            }
            if (bundleFile.length() > 0L) bundleFile else null
        }.getOrNull()
    }

    private fun adaptAndroidCompatiblePath(rawValue: String, workDir: File): String? {
        val trimmed = rawValue.trim()
        val linuxContainerPrefixes = listOf("/var/lib/", "/opt/", "/srv/")
        if (linuxContainerPrefixes.none { trimmed.startsWith(it) }) return null
        val dataDir = File(workDir, "data").apply { mkdirs() }
        val fileName = trimmed.substringAfterLast('/')
        return if (fileName.contains('.')) {
            File(dataDir, fileName).absolutePath
        } else {
            dataDir.absolutePath
        }
    }

    /**
     * Inicia un binario nativo Go (`GOOS=linux GOARCH=arm64 CGO_ENABLED=0`) mediante `libcps_elf_host.so`,
     * cargando sus segmentos ELF de forma compatible con SELinux W^X en Android 10–15 e inyectando
     * puerto interno, `GOMEMLIMIT`, `GOMAXPROCS`, `.env`/`.env.production`, certificados TLS y Watchdog.
     */
    @Synchronized
    private fun startAppGoProcessIfPresent(
        appName: String,
        appPort: Int,
        appRoot: File,
        binaryFile: File
    ) {
        val internalPort = appPort + 10000
        val existingProc = appProcesses[appName]
        if (existingProc != null && existingProc.isAlive && isLocalPortOpen(internalPort, 150)) {
            return
        }

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val muslLinker = File(nativeLibDir, "libalpine_musl.so")
        val elfHostBin = File(nativeLibDir, "libcps_elf_host.so")
        if (!muslLinker.exists() || !elfHostBin.exists()) {
            appWatchdogState[appName] = "error_runtime"
            appendAppLog(appName, "[CPS-Go] ❌ El cargador nativo ARM64 (libcps_elf_host.so / libalpine_musl.so) no está empaquetado en esta APK.")
            Log.w(TAG, "Binario libcps_elf_host.so o libalpine_musl.so no disponible para iniciar '$appName'")
            return
        }

        runCatching { Os.chmod(muslLinker.absolutePath, 493) }
        runCatching { Os.chmod(elfHostBin.absolutePath, 493) }
        val libSearchPath = dbEngine.getLibSearchPath()
        val workDir = binaryFile.parentFile ?: appRoot

        val projects = loadSavedProjects()
        val appConfig = projects.optJSONObject(appName)
        val appMaxRamMb = (appConfig?.optInt("maxRamMb", 0)?.takeIf { it >= 64 } ?: getDefaultMaxRamMb()).coerceIn(64, 2048)
        val cpuCoresLimit = (appConfig?.optInt("cpuCoresLimit", 0) ?: 0).coerceIn(0, Runtime.getRuntime().availableProcessors())
        val cpuPriorityNice = (appConfig?.optInt("cpuPriorityNice", 0) ?: 0).coerceIn(0, 19)

        val baseArgs = listOf(
            muslLinker.absolutePath,
            "--argv0",
            elfHostBin.absolutePath,
            "--library-path",
            libSearchPath,
            elfHostBin.absolutePath
        )
        val args = if (cpuPriorityNice > 0 && File("/system/bin/nice").exists()) {
            listOf("/system/bin/nice", "-n", cpuPriorityNice.toString()) + baseArgs
        } else {
            baseArgs
        }

        val pb = ProcessBuilder(args)
            .directory(workDir)
            .redirectErrorStream(true)

        val env = pb.environment()
        // Cargar primero .env.production y luego .env (para que .env tenga prioridad)
        val envCandidates = listOf(
            File(appRoot, ".env.production"),
            File(workDir, ".env.production"),
            File(appRoot, ".env"),
            File(workDir, ".env")
        ).distinctBy { it.canonicalPath }
        for (candidateEnv in envCandidates) {
            if (candidateEnv.exists() && candidateEnv.isFile) {
                runCatching {
                    candidateEnv.readLines(Charsets.UTF_8).forEach { rawLine ->
                        val trimmed = rawLine.trim()
                        if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                            val k = trimmed.substringBefore("=").trim()
                            val v = SecurityUtils.sanitizeEnvValue(trimmed.substringAfter("=")).trim('"', '\'')
                            if (SecurityUtils.isSafeEnvKey(k)) env[k] = v
                        }
                    }
                }
            }
        }

        // Adaptar rutas Linux tipo /var/lib/... hacia la carpeta escribible ./data del proyecto en Android
        for (pathKey in listOf("STORAGE_LOCAL_PATH", "DB_SQLITE_PATH", "DATA_DIR", "UPLOAD_DIR", "SQLITE_PATH", "LOG_DIR")) {
            val rawPathVal = env[pathKey] ?: continue
            val adapted = adaptAndroidCompatiblePath(rawPathVal, workDir)
            if (adapted != null) {
                env[pathKey] = adapted
                appendAppLog(appName, "[CPS-Go] 📁 Ruta '$pathKey' ('$rawPathVal') adaptada automáticamente a almacenamiento Android: '$adapted'")
            }
        }

        val projectDb = appConfig?.optString("dbName")?.takeIf { it.isNotBlank() }
            ?: appConfig?.optString("database")?.takeIf { it.isNotBlank() }
        val envDb = env["DB_NAME"]?.takeIf { it.isNotBlank() }
            ?: env["DB_DATABASE"]?.takeIf { it.isNotBlank() }
            ?: env["DATABASE"]?.takeIf { it.isNotBlank() }
        val effectiveDb = envDb ?: projectDb ?: EmbeddedDatabaseEngine.DEFAULT_DB_NAME
        if (effectiveDb != EmbeddedDatabaseEngine.DEFAULT_DB_NAME) {
            runCatching { dbEngine.createDatabase(effectiveDb, null, null) }
        }

        val dbUser = dbEngine.getDbUser()
        val dbPass = dbEngine.getDbPassword()

        env["CPS_ELF_APP_PATH"] = binaryFile.absolutePath
        env["CPS_GO_PATCH_DNS"] = "1"
        env["CPS_APP_NAME"] = appName
        env["CPS_INTERNAL_PORT"] = internalPort.toString()
        env["PORT"] = internalPort.toString()
        env["APP_PORT"] = internalPort.toString()
        env["SERVER_PORT"] = internalPort.toString()
        env["HTTP_PORT"] = internalPort.toString()
        env["GOMEMLIMIT"] = "${appMaxRamMb}MiB"
        if (cpuCoresLimit > 0) {
            env["GOMAXPROCS"] = cpuCoresLimit.toString()
        }
        env["HOME"] = workDir.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath
        ensureCaBundleFile()?.let { ca ->
            env["SSL_CERT_FILE"] = ca.absolutePath
        }

        if (env["DB_HOST"].isNullOrBlank() || env["DB_HOST"] == "localhost") env["DB_HOST"] = "127.0.0.1"
        if (env["DB_PORT"].isNullOrBlank()) env["DB_PORT"] = "3306"
        if (env["DB_USER"].isNullOrBlank() || env["DB_USER"] == "root") env["DB_USER"] = dbUser
        if (env["DB_PASS"].isNullOrBlank()) env["DB_PASS"] = dbPass
        if (env["DB_PASSWORD"].isNullOrBlank()) env["DB_PASSWORD"] = dbPass
        env["DB_NAME"] = effectiveDb
        if (env["DATABASE_URL"].isNullOrBlank()) {
            env["DATABASE_URL"] = "mysql://$dbUser:$dbPass@127.0.0.1:3306/$effectiveDb"
        }

        appProcesses.remove(appName)?.let { runCatching { it.destroyForcibly() } }
        appCpuSamples.remove(appName)
        val startTimestamp = System.currentTimeMillis()
        appStartTimes[appName] = startTimestamp
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            appWatchdogState[appName] = "error_start"
            appendAppLog(appName, "[CPS-Go] ❌ Error iniciando proceso Go: ${e.javaClass.simpleName}: ${e.message}")
            Log.e(TAG, "Error ejecutando pb.start() para Go '$appName'", e)
            return
        }
        appProcesses[appName] = proc
        appWatchdogState[appName] = "running"
        appendAppLog(
            appName,
            "[CPS-Go] 🚀 Iniciando '${binaryFile.name}' (Go ARM64 · Puerto :$appPort -> Interno :$internalPort · GOMEMLIMIT=${appMaxRamMb}MiB)"
        )
        Log.i(TAG, "Proceso Go iniciado para '$appName' (${binaryFile.absolutePath}) en puerto interno $internalPort")

        thread(name = "CPS-GoLog-$appName", isDaemon = true) {
            runCatching {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.isNotBlank()) {
                            appendAppLog(appName, line)
                        }
                        Log.i(TAG, "[Go:$appName] $line")
                    }
                }
            }
            val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (isRunning && !intentionallyStoppedApps.contains(appName) && appProcesses[appName] === proc) {
                if (exitCode == 126) {
                    appWatchdogState[appName] = "incompatible_binary"
                    appendAppLog(appName, "[CPS-Go] 🛑 El binario no pudo ejecutarse (código 126). Revisá las instrucciones arriba en esta consola.")
                    return@thread
                }
                val uptimeMs = System.currentTimeMillis() - startTimestamp
                if (uptimeMs > 60_000L) {
                    appRestartCounts[appName] = 0
                }
                if (isWatchdogEnabled()) {
                    val crashes = (appRestartCounts[appName] ?: 0) + 1
                    appRestartCounts[appName] = crashes
                    val maxRestarts = getWatchdogMaxRestarts()
                    if (crashes <= maxRestarts) {
                        val backoffSec = minOf(25, crashes * 3)
                        appWatchdogState[appName] = "restarting ($crashes/$maxRestarts)"
                        appendAppLog(appName, "[CPS-Watchdog] ⚠️ Proceso Go terminado inesperadamente (código $exitCode). Auto-reiniciando en ${backoffSec}s (intento $crashes/$maxRestarts)...")
                        runCatching { Thread.sleep(backoffSec * 1000L) }
                        if (isRunning && !intentionallyStoppedApps.contains(appName)) {
                            runCatching { startAppGoProcessIfPresent(appName, appPort, appRoot, binaryFile) }
                        }
                    } else {
                        appWatchdogState[appName] = "crash_loop"
                        appendAppLog(appName, "[CPS-Watchdog] 🛑 Auto-reinicio Go pausado tras $maxRestarts fallos consecutivos. Revisá la consola y Variables .env.")
                    }
                } else {
                    appWatchdogState[appName] = "exited ($exitCode)"
                    appendAppLog(appName, "[CPS-Go] Proceso finalizado (código $exitCode). Watchdog desactivado.")
                }
            }
        }
    }

    private fun findNodeEntryScript(appRoot: File): File? {
        val pkgFile = File(appRoot, "package.json")
        if (pkgFile.exists() && pkgFile.isFile) {
            runCatching {
                val pkg = JSONObject(pkgFile.readText(Charsets.UTF_8))
                val startCmd = pkg.optJSONObject("scripts")?.optString("start", "") ?: ""
                if (startCmd.contains(".js") || startCmd.contains(".mjs") || startCmd.contains(".cjs")) {
                    val scriptToken = startCmd.split(Regex("\\s+")).firstOrNull { tok ->
                        (tok.endsWith(".js") || tok.endsWith(".mjs") || tok.endsWith(".cjs")) &&
                            !tok.contains(";") && !tok.contains("&") && !tok.contains("|") &&
                            !tok.contains("$") && !tok.contains("`")
                    }
                    if (!scriptToken.isNullOrBlank()) {
                        val f = SecurityUtils.safeResolveWithin(appRoot, scriptToken.removePrefix("./"))
                        if (f != null && f.exists() && f.isFile) return f
                    }
                }
                val mainField = pkg.optString("main", "").trim()
                if (mainField.isNotEmpty()) {
                    val f = SecurityUtils.safeResolveWithin(appRoot, mainField.removePrefix("./"))
                    if (f != null && f.exists() && f.isFile) return f
                }
            }
        }

        val candidates = listOf(
            "server.js", "index.js", "app.js", "main.js",
            "src/server.js", "src/index.js", "src/app.js", "src/main.js",
            "dist/server.js", "dist/index.js", "dist/main.js",
            "build/server.js", "build/index.js"
        )
        for (rel in candidates) {
            val f = File(appRoot, rel)
            if (f.exists() && f.isFile && !File(appRoot, "index.html").exists()) {
                return f
            }
        }

        return appRoot.walkTopDown()
            .maxDepth(3)
            .onEnter { it.name != "node_modules" && !it.name.startsWith(".") && it.name != "__MACOSX" }
            .firstOrNull {
                it.isFile && it.name in listOf("server.js", "index.js", "app.js", "main.js") &&
                    !File(it.parentFile, "index.html").exists()
            }
    }

    private fun resolveEffectiveAppRoot(baseDir: File): File {
        if (!baseDir.exists()) return baseDir
        val directFiles = baseDir.listFiles() ?: emptyArray()
        if (File(baseDir, "package.json").exists() ||
            File(baseDir, "server.js").exists() ||
            File(baseDir, "index.js").exists() ||
            File(baseDir, "index.html").exists() ||
            File(baseDir, "go.mod").exists() ||
            File(baseDir, "appsettings.json").exists() ||
            directFiles.any { it.isFile && it.name.endsWith(".runtimeconfig.json", ignoreCase = true) } ||
            directFiles.any { isLikelyExecutableBinaryCandidate(it) && readElfHeaderInfo(it) != null }
        ) {
            return baseDir
        }
        val children = directFiles.filter {
            !it.name.startsWith(".") && it.name != "__MACOSX" && it.name != "logs"
        }
        if (children.size == 1 && children[0].isDirectory) {
            return resolveEffectiveAppRoot(children[0])
        }
        val pkg = baseDir.walkTopDown()
            .maxDepth(3)
            .onEnter {
                it.name != "node_modules" && !it.name.startsWith(".") &&
                    it.name != "__MACOSX" && it.name != "wwwroot"
            }
            .firstOrNull {
                it.isFile && (
                    it.name == "package.json" ||
                        it.name == "server.js" ||
                        it.name == "index.js" ||
                        it.name.endsWith(".runtimeconfig.json", ignoreCase = true) ||
                        (isLikelyExecutableBinaryCandidate(it) && readElfHeaderInfo(it) != null)
                    )
            }
        if (pkg?.parentFile != null) {
            return pkg.parentFile!!
        }
        return baseDir
    }

    private fun isLocalPortOpen(port: Int, timeoutMs: Int = 250): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun handleDedicatedAppClient(appName: String, appPort: Int, socket: Socket) {
        try {
            socket.use { client ->
                client.soTimeout = 60_000
                val input = BufferedInputStream(client.getInputStream(), 16 * 1024)
                val out = client.getOutputStream()

                val requestLine = readHeaderLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val fullUri = parts[1]
                val rawPath = fullUri.substringBefore("?")

                val headers = mutableMapOf<String, String>()
                val headerLines = mutableListOf<String>()
                var contentLength = 0L
                while (true) {
                    val line = readHeaderLine(input) ?: break
                    if (line.isEmpty()) break
                    headerLines.add(line)
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val key = line.substring(0, idx).trim().lowercase()
                        val value = line.substring(idx + 1).trim()
                        headers[key] = value
                        if (key == "content-length") {
                            contentLength = value.toLongOrNull() ?: 0L
                        }
                    }
                }

                val remoteIp = client.inetAddress?.hostAddress?.removePrefix("::ffff:") ?: ""
                val isExternal = isPublicTunnelRequest(remoteIp, headers)
                val isLanOnly = loadSavedProjects().optJSONObject(appName)?.optBoolean("lanOnly", false) == true
                if (isLanOnly && isExternal) {
                    sendLanOnlyForbiddenResponse(out, headers, appName, rawPath)
                    runCatching { out.flush() }
                    runCatching { client.shutdownOutput() }
                    return
                }

                if (method.equals("OPTIONS", ignoreCase = true)) {
                    sendDeployedAppCorsPreflightResponse(out)
                    runCatching { out.flush() }
                    return
                }

                val bodyBytes = if (contentLength > 0L) {
                    readFixedBytes(input, contentLength.coerceAtMost(30L * 1024L * 1024L).toInt())
                } else ByteArray(0)

                val internalNodePort = appPort + 10000
                if (ensureAppNodeServerReady(appName, appPort)) {
                    val proxied = proxyToLocalNodeServer(internalNodePort, method, fullUri, rawPath, headerLines, bodyBytes, appName, appPort, out)
                    if (proxied) {
                        runCatching { out.flush() }
                        runCatching { client.shutdownOutput() }
                        return
                    }
                }

                serveDeployedAppFile(appName, appPort, rawPath, out)
                runCatching { out.flush() }
                runCatching { client.shutdownOutput() }
            }
        } catch (e: IOException) {
            Log.d(TAG, "Conexión cerrada por cliente en app '$appName' (:$appPort): ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Error inesperado atendiendo petición en app '$appName' (:$appPort)", e)
        }
    }

    private fun sendLanOnlyForbiddenResponse(
        out: OutputStream,
        headers: Map<String, String>,
        appName: String,
        rawPath: String
    ) {
        val accept = headers["accept"]?.lowercase() ?: ""
        if (rawPath.startsWith("/api/") || accept.contains("application/json")) {
            sendJson(
                out,
                403,
                JSONObject()
                    .put("error", "El servicio '$appName' está restringido exclusivamente a la red privada LAN.")
                    .put("code", "LAN_ONLY_ACCESS")
                    .toString(),
                headers = headers,
                isControlPlane = false
            )
            return
        }
        val html = """
            <!DOCTYPE html><html lang="es"><head><meta charset="UTF-8"><title>Acceso restringido a LAN privada</title></head>
            <body style="background:#0d131a;color:#f5f9fc;font-family:system-ui,sans-serif;text-align:center;padding:3rem;">
              <h1 style="color:#ffb300;">🔒 Servicio solo disponible en red privada</h1>
              <p>La solución <strong>${appName.replace("<", "&lt;")}</strong> tiene deshabilitada la exposición hacia afuera de la red LAN.</p>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 403 Forbidden\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${html.size}\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(html)
    }

    private fun isRemoteControlPlaneAllowed(): Boolean {
        return prefs.getBoolean(PREF_REMOTE_CONTROL_OPT_IN, false)
    }

    private fun isPublicTunnelRequest(remoteIp: String, headers: Map<String, String>): Boolean {
        if (headers.containsKey("cf-connecting-ip") ||
            headers.containsKey("cf-ray") ||
            headers.containsKey("cf-visitor") ||
            headers.containsKey("x-forwarded-for") ||
            headers["x-forwarded-proto"]?.equals("https", ignoreCase = true) == true
        ) {
            return true
        }
        val rawHost = headers["host"]?.trim().orEmpty()
        if (rawHost.isNotEmpty()) {
            val hostOnly = if (rawHost.startsWith("[")) {
                rawHost.substringBefore("]") + "]"
            } else {
                rawHost.substringBefore(":")
            }
            if (!SecurityUtils.isPrivateOrLanIp(hostOnly)) {
                return true
            }
        }
        return !SecurityUtils.isPrivateOrLanIp(remoteIp)
    }

    private fun resolveEffectiveClientIp(
        socketRemoteIp: String,
        headers: Map<String, String>,
        isGatewayPort: Boolean
    ): String {
        val cleanSocketIp = socketRemoteIp.removePrefix("::ffff:").trim()
        if (isGatewayPort && (cleanSocketIp == "127.0.0.1" || cleanSocketIp == "::1")) {
            val cfIp = headers["cf-connecting-ip"]?.trim()?.takeIf { it.isNotEmpty() }
            if (cfIp != null) return cfIp
            val xff = headers["x-forwarded-for"]?.substringBefore(",")?.trim()?.takeIf { it.isNotEmpty() }
            if (xff != null) return xff
        }
        return cleanSocketIp.ifEmpty { "unknown" }
    }

    private fun resolveAllowedControlPlaneOrigin(originHeader: String?, requestHost: String?): String? {
        val raw = originHeader?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return null
        val uri = runCatching { URL(raw) }.getOrNull() ?: return null
        val scheme = uri.protocol.lowercase()
        if (scheme != "http" && scheme != "https") return null
        if (!uri.userInfo.isNullOrEmpty()) return null

        val originHost = uri.host?.lowercase()?.trim().orEmpty()
        if (originHost.isEmpty()) return null
        val originPort = if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80
        val canonicalOrigin = buildString {
            append(scheme).append("://").append(originHost)
            val isDefaultPort = (scheme == "http" && originPort == 80) || (scheme == "https" && originPort == 443)
            if (!isDefaultPort) append(":").append(originPort)
        }

        val lanIp = getDeviceLanIp().lowercase()
        val reqHostOnly = requestHost?.trim()?.let {
            if (it.startsWith("[")) it.substringBefore("]") + "]" else it.substringBefore(":")
        }?.lowercase().orEmpty()

        // Permitir orígenes LAN locales en :4000 o :8080 (http)
        if (scheme == "http" && (originPort == port || originPort == GATEWAY_PORT)) {
            if (originHost == "localhost" ||
                originHost == "127.0.0.1" ||
                originHost == "::1" ||
                originHost == "[::1]" ||
                originHost == lanIp ||
                SecurityUtils.isPrivateOrLanIp(originHost) ||
                (reqHostOnly.isNotEmpty() && originHost == reqHostOnly && SecurityUtils.isPrivateOrLanIp(reqHostOnly))
            ) {
                return canonicalOrigin
            }
        }

        // Permitir dominio del túnel configurado únicamente si coincide con el túnel activo o customDomain y el acceso remoto está habilitado
        if (scheme == "https" && isRemoteControlPlaneAllowed()) {
            val savedDomain = prefs.getString("tunnel_custom_domain", "")
                ?.trim()
                ?.replace(Regex("^https?://", RegexOption.IGNORE_CASE), "")
                ?.trimEnd('/')
                ?.lowercase()
                .orEmpty()
            val activeTunnelHost = publicTunnelUrl?.let { runCatching { URL(it).host.lowercase() }.getOrNull() }.orEmpty()
            if ((savedDomain.isNotEmpty() && originHost == savedDomain) ||
                (activeTunnelHost.isNotEmpty() && originHost == activeTunnelHost)
            ) {
                return canonicalOrigin
            }
        }

        return null
    }

    private fun sendControlPlaneCorsPreflightResponse(out: OutputStream, headers: Map<String, String>) {
        val origin = headers["origin"]
        if (!origin.isNullOrBlank()) {
            val allowed = resolveAllowedControlPlaneOrigin(origin, headers["host"])
            if (allowed == null) {
                val resp = buildString {
                    append("HTTP/1.1 403 Forbidden\r\n")
                    append("Vary: Origin\r\n")
                    append("X-Content-Type-Options: nosniff\r\n")
                    append("X-Frame-Options: DENY\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Content-Length: 0\r\n")
                    append("Connection: close\r\n\r\n")
                }
                out.write(resp.toByteArray(Charsets.UTF_8))
                return
            }
            val resp = buildString {
                append("HTTP/1.1 204 No Content\r\n")
                append("Access-Control-Allow-Origin: $allowed\r\n")
                append("Vary: Origin\r\n")
                append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n")
                append("Access-Control-Allow-Headers: Content-Type, Authorization, X-API-Key\r\n")
                append("Access-Control-Max-Age: 600\r\n")
                append("X-Content-Type-Options: nosniff\r\n")
                append("Cache-Control: no-store\r\n")
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(resp.toByteArray(Charsets.UTF_8))
            return
        }

        val resp = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            append("Vary: Origin\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Cache-Control: no-store\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(resp.toByteArray(Charsets.UTF_8))
    }

    private fun sendDeployedAppCorsPreflightResponse(out: OutputStream) {
        val resp = buildString {
            append("HTTP/1.1 204 No Content\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, PUT, PATCH, DELETE, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: *\r\n")
            append("Access-Control-Max-Age: 86400\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(resp.toByteArray(Charsets.UTF_8))
    }

    private fun readFixedBytes(input: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var total = 0
        while (total < len) {
            val r = input.read(buf, total, len - total)
            if (r <= 0) break
            total += r
        }
        return if (total == len) buf else buf.copyOf(total)
    }

    private fun proxyToLocalNodeServer(
        internalNodePort: Int,
        method: String,
        fullUri: String,
        rawPath: String,
        headerLines: List<String>,
        bodyBytes: ByteArray,
        appName: String,
        appPort: Int,
        clientOut: OutputStream,
        allowPrefixRetry: Boolean = true,
        onHtmlServed: (() -> Unit)? = null
    ): Boolean {
        val startMs = System.currentTimeMillis()
        var clientResponseStarted = false
        return try {
            Socket().use { backend ->
                backend.soTimeout = 60_000
                backend.connect(InetSocketAddress("127.0.0.1", internalNodePort), 1000)
                val bOut = backend.getOutputStream()
                val bIn = BufferedInputStream(backend.getInputStream(), 16 * 1024)

                val reqHeader = buildString {
                    append("$method $fullUri HTTP/1.1\r\n")
                    for (h in headerLines) {
                        val lower = h.lowercase()
                        if (!lower.startsWith("connection:")) {
                            append(h).append("\r\n")
                        }
                    }
                    append("Connection: close\r\n\r\n")
                }
                bOut.write(reqHeader.toByteArray(Charsets.ISO_8859_1))
                if (bodyBytes.isNotEmpty()) {
                    bOut.write(bodyBytes)
                }
                bOut.flush()

                val statusLine = readHeaderLine(bIn) ?: run {
                    if (allowPrefixRetry) {
                        enqueueApiHttpError(appName, method, rawPath, 502, (System.currentTimeMillis() - startMs).toInt(), "Respuesta vacía del backend (puerto :$appPort)")
                    }
                    return false
                }
                val respHeaders = mutableListOf<String>()
                var hasCors = false
                while (true) {
                    val line = readHeaderLine(bIn) ?: break
                    if (line.isEmpty()) break
                    if (line.lowercase().startsWith("access-control-allow-origin:")) {
                        hasCors = true
                    }
                    respHeaders.add(line)
                }

                if (statusLine.contains(" 404 ")) {
                    if (!allowPrefixRetry) {
                        return false
                    }

                    val bodyCap = 256 * 1024
                    val buffered404 = ByteArrayOutputStream()
                    val drainBuf = ByteArray(8 * 1024)
                    while (true) {
                        val r = bIn.read(drainBuf)
                        if (r == -1) break
                        if (buffered404.size() < bodyCap) {
                            buffered404.write(drainBuf, 0, minOf(r, bodyCap - buffered404.size()))
                        }
                    }

                    val altUri = if (fullUri.startsWith("/api/")) {
                        fullUri.removePrefix("/api").ifEmpty { "/" }
                    } else if (fullUri == "/api") {
                        "/"
                    } else {
                        "/api$fullUri"
                    }
                    val altRawPath = altUri.substringBefore("?")
                    val retried = proxyToLocalNodeServer(
                        internalNodePort, method, altUri, altRawPath, headerLines, bodyBytes, appName, appPort, clientOut, allowPrefixRetry = false, onHtmlServed = onHtmlServed
                    )
                    if (retried) return true

                    if (rawPath == "/api/status" || rawPath == "/status" || rawPath == "/health" || rawPath == "/api/health") {
                        sendAppStatusJson(appName, appPort, clientOut)
                        return true
                    }

                    val role = loadSavedProjects().optJSONObject(appName)?.optString("appRole", "frontend") ?: "frontend"
                    if (role != "backend" && !rawPath.startsWith("/api/")) {
                        return false
                    }

                    val outHeader = buildString {
                        append(statusLine).append("\r\n")
                        for (h in respHeaders) {
                            append(h).append("\r\n")
                        }
                        if (!hasCors) {
                            append("Access-Control-Allow-Origin: *\r\n")
                            append("Access-Control-Allow-Methods: GET, POST, PUT, PATCH, DELETE, OPTIONS\r\n")
                            append("Access-Control-Allow-Headers: *\r\n")
                        }
                        append("\r\n")
                    }
                    clientResponseStarted = true
                    clientOut.write(outHeader.toByteArray(Charsets.ISO_8859_1))
                    val raw404Bytes = buffered404.toByteArray()
                    if (raw404Bytes.isNotEmpty()) {
                        clientOut.write(raw404Bytes)
                    }
                    clientOut.flush()
                    if (isApi4xxLoggingEnabled()) {
                        val excerpt = String(raw404Bytes, 0, minOf(raw404Bytes.size, 360), Charsets.UTF_8)
                        enqueueApiHttpError(appName, method, rawPath, 404, (System.currentTimeMillis() - startMs).toInt(), excerpt.ifBlank { "HTTP 404 Not Found" })
                    }
                    return true
                }

                val statusCode = parseHttpStatusCode(statusLine)
                val shouldCaptureError = statusCode >= 500 || (statusCode in 400..499 && isApi4xxLoggingEnabled())
                val errorExcerptBuf = if (shouldCaptureError) ByteArrayOutputStream(400) else null

                val outHeader = buildString {
                    append(statusLine).append("\r\n")
                    for (h in respHeaders) {
                        append(h).append("\r\n")
                    }
                    if (!hasCors) {
                        append("Access-Control-Allow-Origin: *\r\n")
                        append("Access-Control-Allow-Methods: GET, POST, PUT, PATCH, DELETE, OPTIONS\r\n")
                        append("Access-Control-Allow-Headers: *\r\n")
                    }
                    append("\r\n")
                }
                clientResponseStarted = true
                clientOut.write(outHeader.toByteArray(Charsets.ISO_8859_1))
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val r = bIn.read(buf)
                    if (r == -1) break
                    if (errorExcerptBuf != null && errorExcerptBuf.size() < 400) {
                        errorExcerptBuf.write(buf, 0, minOf(r, 400 - errorExcerptBuf.size()))
                    }
                    clientOut.write(buf, 0, r)
                }
                clientOut.flush()

                if (shouldCaptureError) {
                    val excerpt = errorExcerptBuf?.toByteArray()?.let { String(it, Charsets.UTF_8) }.orEmpty()
                    enqueueApiHttpError(
                        appName,
                        method,
                        rawPath,
                        statusCode,
                        (System.currentTimeMillis() - startMs).toInt(),
                        excerpt.ifBlank { statusLine }
                    )
                }

                val isHtmlOk = method.equals("GET", ignoreCase = true) &&
                    statusCode == 200 &&
                    respHeaders.any {
                        val l = it.lowercase()
                        l.startsWith("content-type:") && l.contains("text/html")
                    }
                if (isHtmlOk) {
                    runCatching { onHtmlServed?.invoke() }
                }
                true
            }
        } catch (e: Exception) {
            if (clientResponseStarted) {
                Log.d(TAG, "Cliente cerró la conexión durante la respuesta de '$appName' ($rawPath): ${e.message}")
                return true
            }
            if (allowPrefixRetry) {
                val dur = (System.currentTimeMillis() - startMs).toInt()
                enqueueApiHttpError(
                    appName,
                    method,
                    rawPath,
                    503,
                    dur,
                    "Fallo de conexión/timeout hacia backend (:$appPort): ${e.message ?: e.javaClass.simpleName}"
                )
            }
            false
        }
    }

    private fun isControlPlaneApiPath(path: String): Boolean {
        return path == "/health" ||
            path == "/api/status" ||
            path == "/api/v1/status" ||
            path == "/api/auth/setup-status" ||
            path == "/api/auth/setup" ||
            path == "/api/auth/login" ||
            path == "/api/auth/change-password" ||
            path == "/api/auth/rotate-token" ||
            path == "/api/v1/auth/token" ||
            path == "/api/deploy/zip" ||
            path == "/api/v1/deploy/zip" ||
            path == "/api/v1/deploy/git" ||
            path == "/api/v1/projects" ||
            path.startsWith("/api/v1/projects/") ||
            path.startsWith("/api/v1/db/") ||
            path.startsWith("/api/v1/tunnel/") ||
            path.startsWith("/api/v1/network/") ||
            path.startsWith("/api/v1/runtime/") ||
            path.startsWith("/api/v1/system/") ||
            path.startsWith("/api/v1/security/") ||
            path.startsWith("/api/v1/analytics/") ||
            path == "/api/v1/resources" ||
            path.startsWith("/api/v1/resources/")
    }

    private fun detectRuntimeLabel(appRoot: File, appName: String): String {
        return when {
            findDotnetEntryAssembly(appRoot) != null -> ".NET 10 ARM64"
            findNodeEntryScript(appRoot) != null -> "Node.js v20 ARM64"
            findGoBinaryEntry(appRoot, appName) != null -> "Go Native ARM64"
            else -> "Estático / HTML"
        }
    }

    private fun sendAppStatusJson(appName: String, appPort: Int, out: OutputStream) {
        val internalNodePort = appPort + 10000
        val procAlive = appProcesses[appName]?.isAlive == true
        val portOpen = isLocalPortOpen(internalNodePort, 150)
        val runtimeActive = procAlive || portOpen

        val appConfig = loadSavedProjects().optJSONObject(appName)
        val role = appConfig?.optString("appRole", "frontend") ?: "frontend"
        val appRoot = resolveEffectiveAppRoot(File(deployedAppsBaseDir, appName))
        val runtimeLabel = detectRuntimeLabel(appRoot, appName)
        val isStaticOnly = (role == "frontend" && runtimeLabel == "Estático / HTML")
        val healthy = runtimeActive || isStaticOnly
        val statusCode = if (healthy) 200 else 503

        val maxRamMb = (appConfig?.optInt("maxRamMb", 0)?.takeIf { it >= 64 } ?: getDefaultMaxRamMb())
        val wdState = appWatchdogState[appName] ?: if (runtimeActive) "running" else if (isStaticOnly) "static" else "offline"
        val lastLog = appNodeLogs[appName] ?: if (isStaticOnly) "Sitio estático listo" else "Sin salida de consola todavía"
        val msg = if (healthy) {
            "API '$appName' ($runtimeLabel) activa en CajitaPaaS (Puerto :$appPort)"
        } else {
            "El servicio backend '$appName' ($runtimeLabel) no está corriendo en :$appPort (estado: $wdState). Revisá la Consola en Vivo en el Panel Web."
        }

        val json = JSONObject()
            .put("status", if (healthy) "online" else "offline")
            .put("healthy", healthy)
            .put("app", appName)
            .put("port", appPort)
            .put("runtime", runtimeLabel)
            .put("mariadbConnected", dbEngine.isDaemonHealthy())
            .put("dbEngine", "MariaDB Alpine ARM64 (InnoDB)")
            .put("dbHost", "127.0.0.1")
            .put("dbPort", EmbeddedDatabaseEngine.STANDARD_PORT)
            .put("nodeRuntimeActive", runtimeActive)
            .put("runtimeActive", runtimeActive)
            .put("maxRamMb", maxRamMb)
            .put("restartCount", appRestartCounts[appName] ?: 0)
            .put("watchdogState", wdState)
            .put("lastLog", lastLog)
            .put("message", msg)
        sendJson(out, statusCode, json.toString(), isControlPlane = false)
    }

    // Atiende peticiones en el puerto 8080 (Gateway local y destino del Túnel Cloudflare).
    // Aisla /_control/* y APIs administrativas del tráfico público por túnel salvo opt-in explícito.
    private fun handleGatewayClient(socket: Socket) {
        try {
            socket.use { client ->
            client.soTimeout = 180_000
            val remoteIp = client.inetAddress?.hostAddress?.removePrefix("::ffff:") ?: ""
            val input = BufferedInputStream(client.getInputStream(), 32 * 1024)
            val out = client.getOutputStream()

            val requestLine = readHeaderLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val fullUri = parts[1]
            val rawPath = fullUri.substringBefore("?")
            val rawQuery = if (fullUri.contains("?")) fullUri.substringAfter("?") else ""
            val queryParams = parseQueryParams(rawQuery)

            val headers = mutableMapOf<String, String>()
            val headerLines = mutableListOf<String>()
            var contentLength = 0L
            while (true) {
                val line = readHeaderLine(input) ?: break
                if (line.isEmpty()) break
                headerLines.add(line)
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    headers[key] = value
                    if (key == "content-length") {
                        contentLength = value.toLongOrNull() ?: 0L
                    }
                }
            }

            val isPublicTunnel = isPublicTunnelRequest(remoteIp, headers)
            val isControlRequest = rawPath == "/_control" || rawPath.startsWith("/_control/") || isControlPlaneApiPath(rawPath)

            if (method.equals("OPTIONS", ignoreCase = true)) {
                if (isControlRequest) {
                    if (isPublicTunnel && !isRemoteControlPlaneAllowed()) {
                        sendJson(
                            out,
                            403,
                            JSONObject().put("error", "Acceso al Control Plane bloqueado desde el túnel público.").toString(),
                            headers = headers,
                            isControlPlane = true
                        )
                    } else {
                        sendControlPlaneCorsPreflightResponse(out, headers)
                    }
                } else {
                    sendDeployedAppCorsPreflightResponse(out)
                }
                runCatching { out.flush() }
                return
            }

            if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }

            // Bloqueo estricto del Control Plane frente a tráfico entrante por Túnel Cloudflare por defecto
            if (isControlRequest && isPublicTunnel && !isRemoteControlPlaneAllowed()) {
                sendJson(
                    out,
                    403,
                    JSONObject()
                        .put("error", "Control Plane aislado: el acceso a /_control y /api/v1/* está deshabilitado por el túnel público. Administrá desde la red LAN (:4000) o habilitá el opt-in remoto.")
                        .toString(),
                    headers = headers,
                    isControlPlane = true
                )
                runCatching { out.flush() }
                runCatching { client.shutdownOutput() }
                return
            }

            // Endpoints públicos First-Party de analítica integrada (sin cookies, anti ad-blocker)
            if (rawPath == ANALYTICS_SCRIPT_PATH && method.equals("GET", ignoreCase = true)) {
                serveAnalyticsTrackerScript(out)
                runCatching { out.flush() }
                runCatching { client.shutdownOutput() }
                return
            }

            if (rawPath == ANALYTICS_COLLECT_PATH && method.equals("POST", ignoreCase = true)) {
                val effectiveIp = resolveEffectiveClientIp(remoteIp, headers, isGatewayPort = true)
                val bodyBytes = if (contentLength > 0L) {
                    readFixedBytes(input, contentLength.coerceAtMost(ANALYTICS_MAX_COLLECT_BODY_BYTES.toLong()).toInt())
                } else ByteArray(0)
                handleAnalyticsCollect(headers, effectiveIp, bodyBytes, out)
                runCatching { out.flush() }
                runCatching { client.shutdownOutput() }
                return
            }

            // Redirigir /_control sin barra final a /_control/ para que las rutas relativas ./api/* funcionen siempre
            if (rawPath == "/_control") {
                val redir = "HTTP/1.1 302 Found\r\nLocation: /_control/\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(redir.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }

            // Si acceden a /_control/* o a un endpoint propio del Control Plane (como /api/deploy/zip)
            if (rawPath.startsWith("/_control/") || isControlPlaneApiPath(rawPath)) {
                val stripped = if (rawPath.startsWith("/_control/")) {
                    rawPath.removePrefix("/_control").ifEmpty { "/" }
                } else rawPath

                if (stripped.startsWith("/api/") || stripped == "/health") {
                    val (body, uploadedFile) = readBodyAndMultipartIfPresent(input, contentLength, headers)
                    val effectiveIp = resolveEffectiveClientIp(remoteIp, headers, isGatewayPort = true)
                    try {
                        handleApiRequest(
                            method = method,
                            path = stripped,
                            queryParams = queryParams,
                            headers = headers,
                            body = body,
                            uploadedMultipartFile = uploadedFile,
                            remoteIp = effectiveIp,
                            isGatewayPort = true,
                            isPublicTunnel = isPublicTunnel,
                            out = out
                        )
                    } finally {
                        uploadedFile?.delete()
                    }
                } else {
                    serveStaticAsset(stripped, out)
                }
                runCatching { out.flush() }
                runCatching { client.shutdownOutput() }
                return
            }

            // Buscar qué app desplegada coincide con la ruta solicitada
            val projects = loadSavedProjects()
            val matchedApp = findMatchingAppForPath(projects, rawPath)

            if (matchedApp != null) {
                val (appName, routePrefix) = matchedApp
                val appInfo = projects.optJSONObject(appName)
                if (isPublicTunnel && appInfo?.optBoolean("lanOnly", false) == true) {
                    sendLanOnlyForbiddenResponse(out, headers, appName, rawPath)
                    runCatching { out.flush() }
                    runCatching { client.shutdownOutput() }
                    return
                }
                val appPort = appInfo?.optInt("activePort", 3001) ?: 3001
                val internalNodePort = appPort + 10000
                val effectiveClientIp = resolveEffectiveClientIp(remoteIp, headers, isGatewayPort = true)

                val bodyBytes = if (contentLength > 0L) {
                    readFixedBytes(input, contentLength.coerceAtMost(30L * 1024L * 1024L).toInt())
                } else ByteArray(0)

                if (ensureAppNodeServerReady(appName, appPort)) {
                    val proxied = proxyToLocalNodeServer(
                        internalNodePort,
                        method,
                        fullUri,
                        rawPath,
                        headerLines,
                        bodyBytes,
                        appName,
                        appPort,
                        out,
                        onHtmlServed = {
                            maybeEnqueueGatewayPageview(appName, appInfo, rawPath, headers, effectiveClientIp)
                        }
                    )
                    if (proxied) {
                        runCatching { out.flush() }
                        runCatching { client.shutdownOutput() }
                        return
                    }
                }

                val subPath = if (routePrefix != "/" && rawPath.startsWith(routePrefix)) {
                    rawPath.removePrefix(routePrefix).let { if (it.startsWith("/")) it else "/$it" }
                } else {
                    rawPath
                }
                serveDeployedAppFile(appName, appPort, subPath, out, trackHeaders = headers, trackFullPath = rawPath, trackClientIp = effectiveClientIp)
            } else {
                // Nunca exponer el panel de Control Plane en la raíz / del Gateway cuando no hay app desplegada
                val notConfiguredHtml = """
                    <!DOCTYPE html><html lang="es"><head><meta charset="UTF-8"><title>CajitaPaaS Gateway</title></head>
                    <body style="background:#0d131a;color:#f5f9fc;font-family:system-ui,sans-serif;text-align:center;padding:3rem;">
                      <h1 style="color:#00e5a3;">CajitaPaaS Gateway (:8080)</h1>
                      <p>No hay ninguna aplicación pública configurada en <code>${rawPath.replace("<", "&lt;")}</code>.</p>
                    </body></html>
                """.trimIndent().toByteArray(Charsets.UTF_8)
                val hdr = "HTTP/1.1 404 Not Found\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${notConfiguredHtml.size}\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.UTF_8))
                out.write(notConfiguredHtml)
            }

            runCatching { out.flush() }
            runCatching { client.shutdownOutput() }
            }
        } catch (e: IOException) {
            Log.d(TAG, "Conexión cerrada por cliente en Gateway (:8080): ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Error inesperado atendiendo petición en Gateway (:8080)", e)
        }
    }

    private fun findMatchingAppForPath(projects: JSONObject, requestPath: String): Pair<String, String>? {
        val entries = mutableListOf<Pair<String, String>>()
        val keys = projects.keys()
        while (keys.hasNext()) {
            val appName = keys.next()
            val info = projects.optJSONObject(appName) ?: continue
            val rawRouteField = info.optString("routePath", "/").trim()
            val patterns = rawRouteField.split(",")
                .map { it.trim().removeSuffix("*").removeSuffix("/").ifEmpty { "/" } }
                .distinct()
            for (prefix in patterns) {
                entries.add(appName to prefix)
            }
        }
        if (entries.isEmpty()) return null

        // Priorizar rutas más específicas (ej. /api/v1/imagenes antes que /api o /)
        entries.sortByDescending { if (it.second == "/") 0 else it.second.length }
        for ((appName, prefix) in entries) {
            if (prefix == "/" || requestPath == prefix || requestPath.startsWith("$prefix/")) {
                return appName to prefix
            }
        }
        return null
    }

    // Normaliza una o varias rutas públicas separadas por comas (ej. /api/*, /media/*, /docs/*).
    // Rechaza la ruta reservada /_control o segmentos inválidos.
    private fun normalizeRoutePathList(rawRouteField: String, defaultRoute: String = "/"): String {
        val tokens = rawRouteField.split(",")
            .map { it.trim().replace(Regex("/+"), "/") }
            .filter { it.isNotEmpty() }
            .map { if (it.startsWith("/")) it else "/$it" }

        if (tokens.isEmpty()) return defaultRoute

        val cleanList = mutableListOf<String>()
        for (seg in tokens) {
            if (seg == "/_control" || seg.startsWith("/_control/")) {
                throw IllegalArgumentException("La ruta /_control/* está reservada para el Panel de Control CPS.")
            }
            if (!Regex("^/[a-zA-Z0-9/_*.-]*$").matches(seg)) {
                throw IllegalArgumentException("Ruta web inválida ('$seg'). Usá prefijos como /, /api/* o /media/*.")
            }
            if (!cleanList.contains(seg)) {
                cleanList.add(seg)
            }
        }
        return cleanList.joinToString(",")
    }

    /**
     * Extrae el prefijo principal utilizable como URL o ruta base de Gateway cuando hay múltiples rutas separadas por comas.
     */
    private fun extractPrimaryRoutePrefix(
        rawRouteField: String,
        defaultPrefix: String = "/",
        preferApiPrefix: Boolean = false
    ): String {
        val tokens = rawRouteField.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return defaultPrefix

        val chosen = if (preferApiPrefix) {
            tokens.firstOrNull { it.startsWith("/api", ignoreCase = true) }
                ?: tokens.firstOrNull { it != "/" && it != "/*" }
                ?: tokens.first()
        } else {
            tokens.first()
        }

        val cleaned = chosen.removeSuffix("*").removeSuffix("/")
        return if (cleaned.isEmpty()) "/" else if (cleaned.startsWith("/")) cleaned else "/$cleaned"
    }

    /**
     * Sirve los archivos reales extraídos del `.ZIP` de la aplicación `appName`
     * o responde a las rutas de estado (`/api/status`, `/status`, `/health`, `/api/health`).
     */
    private fun serveDeployedAppFile(
        appName: String,
        appPort: Int,
        rawPath: String,
        out: OutputStream,
        trackHeaders: Map<String, String>? = null,
        trackFullPath: String = rawPath,
        trackClientIp: String = ""
    ) {
        if (rawPath == "/health" || rawPath == "/api/health" || rawPath == "/status" || rawPath == "/api/status" || rawPath == "/api/v1/status") {
            return sendAppStatusJson(appName, appPort, out)
        }

        val appRootDir = resolveEffectiveWebRoot(File(deployedAppsBaseDir, appName))
        if (!appRootDir.exists()) {
            return sendAppStatusJson(appName, appPort, out)
        }

        val cleanRel = runCatching { URLDecoder.decode(rawPath, "UTF-8") }.getOrDefault(rawPath)
            .trimStart('/').ifEmpty { "index.html" }
        var targetFile = SecurityUtils.safeResolveWithin(appRootDir, cleanRel, allowBaseDirSelf = true)

        // Prevención estricta de Path Traversal (+ File.separator y symlinks)
        if (targetFile == null) {
            val forbidden = "403 Forbidden".toByteArray()
            out.write("HTTP/1.1 403 Forbidden\r\nX-Content-Type-Options: nosniff\r\nContent-Length: ${forbidden.size}\r\n\r\n".toByteArray())
            out.write(forbidden)
            return
        }

        if (targetFile.isDirectory) {
            targetFile = File(targetFile, "index.html")
        }

        // Soporte SPA (React / Vue / Angular / Vite): si no existe la ruta y no tiene extensión estática, servir index.html
        if (!targetFile.exists() && !cleanRel.substringAfterLast('/').contains('.')) {
            val spaIndex = File(appRootDir, "index.html")
            if (spaIndex.exists()) {
                targetFile = spaIndex
            }
        }

        // Si aún no existe index.html en la raíz, buscar el primer archivo .html o .htm (nunca .json de librerías)
        if (!targetFile.exists() && cleanRel == "index.html") {
            val effectiveRoot = resolveEffectiveAppRoot(File(deployedAppsBaseDir, appName))
            if (findDotnetEntryAssembly(effectiveRoot) == null && hasUnpublishedDotnetSource(effectiveRoot)) {
                val guideHtml = """
                    <!DOCTYPE html>
                    <html lang="es">
                    <head><meta charset="UTF-8"><title>$appName · Proyecto .NET sin publicar</title></head>
                    <body style="background:#0d131a;color:#f5f9fc;font-family:system-ui,sans-serif;padding:2.5rem;max-width:720px;margin:0 auto;line-height:1.6;">
                      <h1 style="color:#ffb300;">⚠️ Proyecto .NET detectado sin compilar</h1>
                      <p>Subiste el código fuente (<code>*.csproj</code>) de <strong>$appName</strong>, pero CajitaPaaS necesita los archivos compilados para ejecutarlo en Android con .NET 10.</p>
                      <div style="background:#131c27;border:1px solid #223244;border-radius:12px;padding:1.2rem;margin:1rem 0;">
                        <strong>📦 Cómo publicarlo en 1 paso desde tu PC:</strong><br/>
                        <code style="display:block;margin-top:0.5rem;color:#00e5a3;font-size:1rem;">dotnet publish -c Release -o ./publish</code>
                      </div>
                      <p>Luego comprime el contenido de la carpeta <code>publish/</code> (donde están <code>*.dll</code>, <code>*.runtimeconfig.json</code> y <code>wwwroot/</code>) en un archivo <code>.zip</code> y súbelo en CajitaPaaS.</p>
                    </body>
                    </html>
                """.trimIndent().toByteArray(Charsets.UTF_8)
                val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${guideHtml.size}\r\nConnection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.UTF_8))
                out.write(guideHtml)
                return
            }
            if (findGoBinaryEntry(effectiveRoot, appName) == null && appWatchdogState[appName] in setOf("incompatible_arch", "incompatible_binary")) {
                val guideHtml = """
                    <!DOCTYPE html>
                    <html lang="es">
                    <head><meta charset="UTF-8"><title>$appName · Binario Go incompatible</title></head>
                    <body style="background:#0d131a;color:#f5f9fc;font-family:system-ui,sans-serif;padding:2.5rem;max-width:740px;margin:0 auto;line-height:1.6;">
                      <h1 style="color:#ffb300;">⚠️ Binario Go incompatible con Android ARM64</h1>
                      <p>El paquete de <strong>$appName</strong> no contiene un ejecutable estático para <code>linux/arm64</code> (se encontró código fuente o binarios <code>amd64</code>/<code>.exe</code>).</p>
                      <div style="background:#131c27;border:1px solid #223244;border-radius:12px;padding:1.2rem;margin:1rem 0;">
                        <strong>⚙️ Cómo compilarlo en 1 paso desde tu PC:</strong><br/>
                        <code style="display:block;margin-top:0.5rem;color:#00e5a3;font-size:0.95rem;word-break:break-all;">GOOS=linux GOARCH=arm64 CGO_ENABLED=0 go build -tags &quot;purego,nodynamic&quot; -trimpath -ldflags=&quot;-s -w&quot; -o $appName ./cmd/server</code>
                      </div>
                      <p>Revisá la <strong>📜 Consola en Vivo</strong> en CajitaPaaS para ver el detalle exacto detectado.</p>
                    </body>
                    </html>
                """.trimIndent().toByteArray(Charsets.UTF_8)
                val header = "HTTP/1.1 503 Service Unavailable\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${guideHtml.size}\r\nConnection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.UTF_8))
                out.write(guideHtml)
                return
            }
            val fallbackHtml = appRootDir.walkTopDown()
                .onEnter { it.name != "node_modules" && it.name != "lib" && !it.name.startsWith(".") }
                .firstOrNull {
                    it.isFile && it.extension.lowercase() in listOf("html", "htm")
                }
            if (fallbackHtml != null) {
                targetFile = fallbackHtml
            }
        }

        if (targetFile.exists() && targetFile.isFile) {
            val mime = resolveMimeType(targetFile.name)
            val isHtml = mime.startsWith("text/html")
            val htmlBytes = if (isHtml) {
                injectCpsApiBridgeIntoHtml(targetFile.readText(Charsets.UTF_8), appName).toByteArray(Charsets.UTF_8)
            } else null
            val contentLen = htmlBytes?.size?.toLong() ?: targetFile.length()
            if (isHtml && trackHeaders != null) {
                val appInfo = loadSavedProjects().optJSONObject(appName)
                maybeEnqueueGatewayPageview(appName, appInfo, trackFullPath, trackHeaders, trackClientIp)
            }
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: $mime\r\n")
                append("Content-Length: $contentLen\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Access-Control-Allow-Methods: GET, POST, PUT, PATCH, DELETE, OPTIONS\r\n")
                append("Access-Control-Allow-Headers: *\r\n")
                append("Cache-Control: no-cache\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(header.toByteArray(Charsets.UTF_8))
            if (htmlBytes != null) {
                out.write(htmlBytes)
            } else {
                targetFile.inputStream().use { input ->
                    input.copyTo(out, 16 * 1024)
                }
            }
        } else {
            // Si es un servicio Backend sin archivo estático coincidente, devolver JSON estructurado
            val projects = loadSavedProjects()
            val role = projects.optJSONObject(appName)?.optString("appRole", "frontend") ?: "frontend"
            if (role == "backend") {
                return sendAppStatusJson(appName, appPort, out)
            }
            val notFoundMsg = "Archivo no encontrado en '$appName': /$cleanRel".toByteArray(Charsets.UTF_8)
            out.write("HTTP/1.1 404 Not Found\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${notFoundMsg.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(notFoundMsg)
        }
    }

    /**
     * Inyecta automáticamente en el HTML del Frontend el puente de descubrimiento de API (`window.CPS_API_URL`).
     * Si el Frontend tenía hardcodeado `http://localhost:3000` o `http://127.0.0.1:3001`,
     * redirige de forma transparente esas peticiones `fetch` / `XMLHttpRequest` hacia la IP real del celular
     * (en Wi-Fi) o hacia la ruta `/api` del Gateway `:8080` (en el Túnel HTTPS de Cloudflare).
     */
    private fun injectCpsApiBridgeIntoHtml(rawHtml: String, appName: String? = null): String {
        val projects = loadSavedProjects()
        val appInfo = appName?.let { projects.optJSONObject(it) }
        val analyticsOn = appName != null && isAnalyticsEnabledForApp(appInfo)
        var backendPort = 3001
        var backendRoute = "/api"
        val keys = projects.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val info = projects.optJSONObject(k) ?: continue
            if (info.optString("appRole") == "backend") {
                backendPort = info.optInt("activePort", 3001)
                backendRoute = extractPrimaryRoutePrefix(
                    info.optString("routePath", "/api/*"),
                    defaultPrefix = "/api",
                    preferApiPrefix = true
                )
                break
            }
        }

        val bridgeScript = """
            <script>
            (function(){
              var isHttpsTunnel = window.location.protocol === 'https:';
              var host = window.location.hostname;
              window.CPS_API_PORT = $backendPort;
              window.CPS_API_URL = isHttpsTunnel ? (window.location.origin + '$backendRoute') : ('http://' + host + ':$backendPort');
              window.CPS_GATEWAY_API_URL = window.location.origin + '$backendRoute';
              function rewriteLocalUrl(u) {
                if (typeof u !== 'string') return u;
                var m = u.match(/^https?:\/\/(localhost|127\.0\.0\.1)(:\d+)?(\/.*)?$/i);
                if (!m) return u;
                var path = m[3] || '/';
                if (isHttpsTunnel) {
                  return path.indexOf('$backendRoute') === 0 ? path : ('$backendRoute' + path);
                }
                return 'http://' + host + ':$backendPort' + path;
              }
              if (window.fetch) {
                var origFetch = window.fetch;
                window.fetch = function(input, init) {
                  if (typeof input === 'string') input = rewriteLocalUrl(input);
                  return origFetch.call(this, input, init);
                };
              }
              if (window.XMLHttpRequest) {
                var origOpen = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(method, url) {
                  arguments[1] = rewriteLocalUrl(url);
                  return origOpen.apply(this, arguments);
                };
              }
            })();
            </script>
        """.trimIndent() + if (analyticsOn && appName != null) {
            "\n<script defer src=\"$ANALYTICS_SCRIPT_PATH\" data-cps-app=\"$appName\"></script>"
        } else {
            ""
        }

        return if (rawHtml.contains("<head>", ignoreCase = true)) {
            rawHtml.replaceFirst("<head>", "<head>\n$bridgeScript", ignoreCase = true)
        } else {
            "$bridgeScript\n$rawHtml"
        }
    }

    /**
     * Si el usuario comprimió una carpeta completa (ej. `mi-web/index.html` o `dist/index.html`),
     * detecta automáticamente la subcarpeta donde se encuentra `index.html`.
     */
    private fun resolveEffectiveWebRoot(baseDir: File): File {
        if (!baseDir.exists()) return baseDir
        if (File(baseDir, "index.html").exists()) return baseDir

        for (candidate in listOf("dist", "build", "public", "www", "out")) {
            val sub = File(baseDir, candidate)
            if (File(sub, "index.html").exists()) return sub
        }

        val children = baseDir.listFiles()?.filter { !it.name.startsWith(".") && it.name != "__MACOSX" } ?: emptyList()
        if (children.size == 1 && children[0].isDirectory) {
            return resolveEffectiveWebRoot(children[0])
        }
        return baseDir
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { client ->
            client.soTimeout = 180_000
            val remoteIp = client.inetAddress?.hostAddress?.removePrefix("::ffff:") ?: ""
            val input = BufferedInputStream(client.getInputStream(), 32 * 1024)
            val out = client.getOutputStream()

            val requestLine = readHeaderLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val fullUri = parts[1]
            val rawPath = fullUri.substringBefore("?")
            val rawQuery = if (fullUri.contains("?")) fullUri.substringAfter("?") else ""
            val queryParams = parseQueryParams(rawQuery)

            val headers = mutableMapOf<String, String>()
            var contentLength = 0L
            while (true) {
                val line = readHeaderLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    headers[key] = value
                    if (key == "content-length") {
                        contentLength = value.toLongOrNull() ?: 0L
                    }
                }
            }

            if (method.equals("OPTIONS", ignoreCase = true)) {
                sendControlPlaneCorsPreflightResponse(out, headers)
                runCatching { out.flush() }
                return
            }

            if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }

            val (body, uploadedMultipartFile) = readBodyAndMultipartIfPresent(input, contentLength, headers)
            val effectiveIp = resolveEffectiveClientIp(remoteIp, headers, isGatewayPort = false)

            try {
                if (rawPath.startsWith("/api/") || rawPath == "/health") {
                    handleApiRequest(
                        method = method,
                        path = rawPath,
                        queryParams = queryParams,
                        headers = headers,
                        body = body,
                        uploadedMultipartFile = uploadedMultipartFile,
                        remoteIp = effectiveIp,
                        isGatewayPort = false,
                        isPublicTunnel = false,
                        out = out
                    )
                } else if (rawPath.startsWith("/app/")) {
                    val afterApp = rawPath.removePrefix("/app/")
                    val appName = afterApp.substringBefore("/")
                    if (!SecurityUtils.isValidAppName(appName)) {
                        sendJson(out, 400, JSONObject().put("error", "Nombre de aplicación inválido.").toString(), headers = headers)
                    } else {
                        val subPath = "/" + afterApp.substringAfter("/", "")
                        val appPort = loadSavedProjects().optJSONObject(appName)?.optInt("activePort", 3001) ?: 3001
                        serveDeployedAppFile(appName, appPort, subPath, out)
                    }
                } else {
                    serveStaticAsset(rawPath, out)
                }
            } finally {
                uploadedMultipartFile?.delete()
            }

            runCatching { out.flush() }
            runCatching { client.shutdownOutput() }
            runCatching {
                client.soTimeout = 400
                val drain = ByteArray(1024)
                while (input.read(drain) != -1) {
                    // Esperar FIN del cliente
                }
            }
            }
        } catch (e: IOException) {
            Log.d(TAG, "Conexión cerrada por cliente en Control Plane (:4000): ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Error inesperado atendiendo petición en Control Plane (:4000)", e)
        }
    }

    private fun readBodyAndMultipartIfPresent(
        input: InputStream,
        contentLength: Long,
        headers: Map<String, String>
    ): Pair<String, File?> {
        val contentType = headers["content-type"]?.lowercase() ?: ""
        val isChunked = headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true
        var uploadedMultipartFile: File? = null

        val body = try {
            if (contentLength > 0L && !contentType.startsWith("multipart/form-data")) {
                readRequestBodyAsString(input, contentLength)
            } else if (contentLength > 0L && contentType.startsWith("multipart/form-data")) {
                val tempFile = File(context.cacheDir, "upload_${System.currentTimeMillis()}_${System.nanoTime()}.bin")
                uploadedMultipartFile = tempFile
                val maxPreview = 64 * 1024
                val previewOut = ByteArrayOutputStream(minOf(contentLength.toInt().coerceAtLeast(0), maxPreview))
                val chunk = ByteArray(32 * 1024)
                var remaining = contentLength

                FileOutputStream(tempFile).use { fos ->
                    while (remaining > 0L) {
                        val toRead = minOf(chunk.size.toLong(), remaining).toInt()
                        val r = input.read(chunk, 0, toRead)
                        if (r <= 0) break
                        fos.write(chunk, 0, r)
                        if (previewOut.size() < maxPreview) {
                            val copyLen = minOf(r, maxPreview - previewOut.size())
                            previewOut.write(chunk, 0, copyLen)
                        }
                        remaining -= r
                    }
                    fos.flush()
                }
                String(previewOut.toByteArray(), Charsets.ISO_8859_1)
            } else if (isChunked) {
                drainChunkedBody(input)
            } else ""
        } catch (e: Exception) {
            Log.e(TAG, "Error leyendo cuerpo HTTP", e)
            ""
        }
        return body to uploadedMultipartFile
    }

    private fun readRequestBodyAsString(input: InputStream, contentLength: Long): String {
        val safeLen = contentLength.coerceAtMost(15L * 1024L * 1024L).toInt()
        val buf = ByteArray(safeLen)
        var readTotal = 0
        while (readTotal < safeLen) {
            val r = input.read(buf, readTotal, safeLen - readTotal)
            if (r == -1) break
            readTotal += r
        }
        var remaining = contentLength - readTotal
        val discard = ByteArray(16 * 1024)
        while (remaining > 0L) {
            val r = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
            if (r <= 0) break
            remaining -= r
        }
        return String(buf, 0, readTotal, Charsets.UTF_8)
    }

    /**
     * Extrae de forma segura un archivo `.ZIP` (desde un cuerpo `multipart/form-data` o un `.zip` directo)
     * dentro de `targetDir` (que debe ser un directorio de staging limpio; NO borra datos existentes).
     *
     * Aplica validación estricta contra ZipSlip (`+ File.separator`), caracteres de control, symlinks
     * y Zip Bombs (límite de entradas, tamaño total descomprimido y ratio de compresión).
     */
    private fun extractZipFromMultipartFile(multipartFile: File, targetDir: File): Int {
        if (!multipartFile.exists() || multipartFile.length() < 4) return 0

        val zipStartOffset = findZipMagicOffset(multipartFile)
        if (zipStartOffset < 0L) {
            Log.w(TAG, "No se encontró firma PK\\x03\\x04 en el paquete subido.")
            return 0
        }

        val zipEndOffset = findZipEndOffset(multipartFile, zipStartOffset)
        val cleanZipFile = File(context.cacheDir, "clean_pkg_${System.nanoTime()}.zip")

        try {
            FileInputStream(multipartFile).use { fis ->
                var skipped = 0L
                while (skipped < zipStartOffset) {
                    val s = fis.skip(zipStartOffset - skipped)
                    if (s <= 0) break
                    skipped += s
                }
                var remaining = (zipEndOffset - zipStartOffset).coerceAtLeast(0L)
                val buf = ByteArray(32 * 1024)
                FileOutputStream(cleanZipFile).use { fos ->
                    while (remaining > 0L) {
                        val toRead = minOf(buf.size.toLong(), remaining).toInt()
                        val r = fis.read(buf, 0, toRead)
                        if (r <= 0) break
                        fos.write(buf, 0, r)
                        remaining -= r
                    }
                    fos.flush()
                }
            }

            targetDir.mkdirs()

            var extractedCount = 0
            var totalUncompressedBytes = 0L

            val extractedViaZipFile = runCatching {
                ZipFile(cleanZipFile).use { zf ->
                    val buffer = ByteArray(16 * 1024)
                    val entries = zf.entries()
                    var entryCounter = 0
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        entryCounter++
                        if (entryCounter > MAX_ZIP_ENTRIES) {
                            throw SecurityException("ZIP rechazado: supera el máximo de $MAX_ZIP_ENTRIES entradas.")
                        }
                        var entryName = entry.name.replace('\\', '/').trimStart('/')
                        while (entryName.startsWith("./")) {
                            entryName = entryName.removePrefix("./")
                        }
                        if (entryName.isEmpty() || entryName == "." || entryName.startsWith("__MACOSX")) continue

                        val outFile = SecurityUtils.safeResolveWithin(targetDir, entryName)
                            ?: throw SecurityException("Entrada inválida o intento de ZipSlip bloqueado: ${entry.name}")

                        val declaredCompressed = entry.compressedSize
                        if (entry.size > MAX_ZIP_UNCOMPRESSED_BYTES) {
                            throw SecurityException("ZIP rechazado (posible Zip Bomb): entrada supera tamaño máximo.")
                        }

                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            var entryBytes = 0L
                            zf.getInputStream(entry).use { zis ->
                                FileOutputStream(outFile).use { outStream ->
                                    while (true) {
                                        val len = zis.read(buffer)
                                        if (len <= 0) break
                                        entryBytes += len
                                        totalUncompressedBytes += len
                                        if (totalUncompressedBytes > MAX_ZIP_UNCOMPRESSED_BYTES) {
                                            throw SecurityException("ZIP rechazado (Zip Bomb): tamaño total descomprimido excede ${MAX_ZIP_UNCOMPRESSED_BYTES / (1024 * 1024)} MB.")
                                        }
                                        if (declaredCompressed > 0L && entryBytes > 1024L * 1024L &&
                                            (entryBytes / declaredCompressed) > MAX_ZIP_COMPRESSION_RATIO
                                        ) {
                                            throw SecurityException("ZIP rechazado (Zip Bomb): ratio de compresión sospechoso en ${entry.name}.")
                                        }
                                        outStream.write(buffer, 0, len)
                                    }
                                }
                            }
                            extractedCount++
                        }
                    }
                }
                true
            }.getOrElse { err ->
                if (err is SecurityException) throw err
                false
            }

            if (!extractedViaZipFile || extractedCount == 0) {
                extractedCount = 0
                totalUncompressedBytes = 0L
                FileInputStream(cleanZipFile).use { fis ->
                    ZipInputStream(BufferedInputStream(fis)).use { zis ->
                        val buffer = ByteArray(16 * 1024)
                        var guard = 0
                        while (guard++ < MAX_ZIP_ENTRIES) {
                            val entry = zis.nextEntry ?: break
                            var entryName = entry.name.replace('\\', '/').trimStart('/')
                            while (entryName.startsWith("./")) {
                                entryName = entryName.removePrefix("./")
                            }
                            if (entryName.isNotEmpty() && entryName != "." && !entryName.startsWith("__MACOSX")) {
                                val outFile = SecurityUtils.safeResolveWithin(targetDir, entryName)
                                    ?: throw SecurityException("Entrada inválida o intento de ZipSlip bloqueado: ${entry.name}")
                                if (entry.isDirectory) {
                                    outFile.mkdirs()
                                } else {
                                    outFile.parentFile?.mkdirs()
                                    var entryBytes = 0L
                                    val declaredCompressed = entry.compressedSize
                                    FileOutputStream(outFile).use { outStream ->
                                        while (true) {
                                            val len = zis.read(buffer)
                                            if (len <= 0) break
                                            entryBytes += len
                                            totalUncompressedBytes += len
                                            if (totalUncompressedBytes > MAX_ZIP_UNCOMPRESSED_BYTES) {
                                                throw SecurityException("ZIP rechazado (Zip Bomb): tamaño total excede límite.")
                                            }
                                            if (declaredCompressed > 0L && entryBytes > 1024L * 1024L &&
                                                (entryBytes / declaredCompressed) > MAX_ZIP_COMPRESSION_RATIO
                                            ) {
                                                throw SecurityException("ZIP rechazado (Zip Bomb): ratio de compresión sospechoso.")
                                            }
                                            outStream.write(buffer, 0, len)
                                        }
                                    }
                                    extractedCount++
                                }
                            }
                            zis.closeEntry()
                        }
                    }
                }
            }

            Log.i(TAG, "Archivo .ZIP descomprimido de forma segura en ${targetDir.absolutePath} ($extractedCount archivos, ${totalUncompressedBytes / 1024} KB)")
            return extractedCount
        } finally {
            runCatching { cleanZipFile.delete() }
        }
    }

    /**
     * Busca la posición exacta donde comienza el binario `.ZIP` (`PK\x03\x04` = `0x50 0x4B 0x03 0x04`)
     * dentro del archivo temporal multipart.
     */
    private fun findZipMagicOffset(file: File): Long {
        FileInputStream(file).use { fis ->
            val searchLimit = minOf(file.length(), 128L * 1024L).toInt()
            val buf = ByteArray(searchLimit)
            var total = 0
            while (total < searchLimit) {
                val r = fis.read(buf, total, searchLimit - total)
                if (r <= 0) break
                total += r
            }
            for (i in 0..(total - 4)) {
                if (buf[i] == 0x50.toByte() &&
                    buf[i + 1] == 0x4B.toByte() &&
                    buf[i + 2] == 0x03.toByte() &&
                    buf[i + 3] == 0x04.toByte()
                ) {
                    return i.toLong()
                }
            }
        }
        return -1L
    }

    /**
     * Localiza el final del archivo `.ZIP` buscando la firma End of Central Directory (`PK\x05\x06`)
     * en los últimos 66KB del archivo multipart.
     */
    private fun findZipEndOffset(file: File, startOffset: Long): Long {
        return runCatching {
            val len = file.length()
            val tailSize = minOf(len - startOffset, 66_000L).toInt()
            if (tailSize < 22) return len
            val tailStart = len - tailSize
            val buf = ByteArray(tailSize)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(tailStart)
                raf.readFully(buf)
            }
            for (i in (tailSize - 22) downTo 0) {
                if (buf[i] == 0x50.toByte() &&
                    buf[i + 1] == 0x4B.toByte() &&
                    buf[i + 2] == 0x05.toByte() &&
                    buf[i + 3] == 0x06.toByte()
                ) {
                    val commentLen = ((buf[i + 20].toInt() and 0xFF)) or ((buf[i + 21].toInt() and 0xFF) shl 8)
                    val endPos = tailStart + i + 22 + commentLen
                    return endPos.coerceAtMost(len)
                }
            }
            len
        }.getOrDefault(file.length())
    }

    private fun drainChunkedBody(input: InputStream): String {
        val previewOut = ByteArrayOutputStream(4096)
        val discard = ByteArray(16 * 1024)
        while (true) {
            val sizeLine = readHeaderLine(input)?.trim() ?: break
            val chunkSize = sizeLine.substringBefore(";").trim().toLongOrNull(16) ?: break
            if (chunkSize == 0L) {
                readHeaderLine(input)
                break
            }
            var remaining = chunkSize
            while (remaining > 0L) {
                val r = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (r <= 0) return String(previewOut.toByteArray(), Charsets.ISO_8859_1)
                if (previewOut.size() < 64 * 1024) {
                    previewOut.write(discard, 0, minOf(r, 64 * 1024 - previewOut.size()))
                }
                remaining -= r
            }
            readHeaderLine(input)
        }
        return String(previewOut.toByteArray(), Charsets.ISO_8859_1)
    }

    private fun readHeaderLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else String(out.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
            }
            if (b == '\n'.code) {
                break
            }
            if (out.size() < 8192) {
                out.write(b)
            }
        }
        return String(out.toByteArray(), Charsets.ISO_8859_1).trimEnd('\r')
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in rawQuery.split("&")) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
                map[k] = v
            }
        }
        return map
    }

    private fun checkAuthRateLimit(clientIp: String): Long {
        val now = System.currentTimeMillis()
        val bucket = authRateBuckets[clientIp] ?: return 0L
        synchronized(bucket) {
            if (bucket.blockedUntilMs > now) {
                return ((bucket.blockedUntilMs - now + 999L) / 1000L).coerceAtLeast(1L)
            }
            if (now - bucket.windowStartMs > AUTH_WINDOW_MS) {
                bucket.failures = 0
                bucket.windowStartMs = now
                bucket.blockedUntilMs = 0L
            }
            return 0L
        }
    }

    private fun recordAuthFailure(clientIp: String): Long {
        val now = System.currentTimeMillis()
        val bucket = authRateBuckets.getOrPut(clientIp) { AuthRateBucket(windowStartMs = now) }
        synchronized(bucket) {
            if (now - bucket.windowStartMs > AUTH_WINDOW_MS) {
                bucket.failures = 0
                bucket.windowStartMs = now
                bucket.blockedUntilMs = 0L
            }
            bucket.failures++
            if (bucket.failures >= AUTH_MAX_FREE_ATTEMPTS) {
                val shift = (bucket.failures - AUTH_MAX_FREE_ATTEMPTS).coerceAtMost(5)
                val lockoutSec = minOf(900L, 30L * (1L shl shift))
                bucket.blockedUntilMs = now + lockoutSec * 1000L
                return lockoutSec
            }
            return 0L
        }
    }

    private fun resetAuthRateLimit(clientIp: String) {
        authRateBuckets.remove(clientIp)
    }

    private fun handleApiRequest(
        method: String,
        path: String,
        queryParams: Map<String, String>,
        headers: Map<String, String>,
        body: String,
        uploadedMultipartFile: File?,
        remoteIp: String,
        isGatewayPort: Boolean,
        isPublicTunnel: Boolean,
        out: OutputStream
    ) {
        fun replyJson(status: Int, jsonStr: String, extraHeaders: Map<String, String> = emptyMap()) {
            sendJson(out, status, jsonStr, headers = headers, isControlPlane = true, extraHeaders = extraHeaders)
        }

        val isInitialized = prefs.getBoolean("initialized", false)

        // ====================================================================
        // ENDPOINTS PÚBLICOS (ÚNICAMENTE STATUS MÍNIMO, SETUP, LOGIN Y /health)
        // ====================================================================
        if (path == "/health" && method == "GET") {
            return replyJson(200, JSONObject().put("status", "ok").toString())
        }

        if (path == "/api/auth/setup-status" && method == "GET") {
            return replyJson(200, JSONObject().put("initialized", isInitialized).toString())
        }

        if (path == "/api/auth/setup" && method == "POST") {
            if (isPublicTunnel) {
                return replyJson(403, JSONObject().put("error", "El onboarding inicial solo está permitido desde la red local (LAN).").toString())
            }
            val retryAfter = checkAuthRateLimit(remoteIp)
            if (retryAfter > 0L) {
                return replyJson(
                    429,
                    JSONObject().put("error", "Demasiados intentos. Reintentá en ${retryAfter}s.").toString(),
                    extraHeaders = mapOf("Retry-After" to retryAfter.toString())
                )
            }
            if (isInitialized) {
                recordAuthFailure(remoteIp)
                return replyJson(400, JSONObject().put("error", "La contraseña ya fue configurada.").toString())
            }
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val pass = json.optString("password", "").trim()
            if (pass.length < 6) {
                recordAuthFailure(remoteIp)
                return replyJson(400, JSONObject().put("error", "Mínimo 6 caracteres.").toString())
            }

            val pbkdf2Hash = SecurityUtils.hashPasswordPbkdf2(pass)
            SecurityUtils.rotateTokenEpoch(prefs, rotateSecret = true)
            val (signedToken, expiresIn) = SecurityUtils.issueSignedToken(prefs)

            prefs.edit()
                .putBoolean("initialized", true)
                .remove("salt")
                .remove("token")
                .putString("hash", pbkdf2Hash)
                .putString("db_custom_pass", pass)
                .commit()

            resetAuthRateLimit(remoteIp)
            executor.execute {
                runCatching { dbEngine.syncAdminUserCredentials() }
            }

            return replyJson(
                201,
                JSONObject()
                    .put("token", signedToken)
                    .put("expiresIn", expiresIn)
                    .toString()
            )
        }

        if ((path == "/api/auth/login" || path == "/api/v1/auth/token") && method == "POST") {
            val retryAfter = checkAuthRateLimit(remoteIp)
            if (retryAfter > 0L) {
                return replyJson(
                    429,
                    JSONObject().put("error", "Demasiados intentos fallidos. Bloqueo temporal activo por ${retryAfter}s.").toString(),
                    extraHeaders = mapOf("Retry-After" to retryAfter.toString())
                )
            }
            if (!isInitialized) {
                return replyJson(400, JSONObject().put("error", "Primero configurá la contraseña inicial.").toString())
            }

            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val headerApiKey = headers["x-api-key"]?.trim().orEmpty()
            val pass = json.optString("password", json.optString("apiKey", headerApiKey)).trim()
            val legacySalt = prefs.getString("salt", "") ?: ""
            val expectedHash = prefs.getString("hash", "") ?: ""

            val (valid, needsUpgrade) = SecurityUtils.verifyPassword(pass, expectedHash, legacySalt)
            if (valid) {
                resetAuthRateLimit(remoteIp)
                if (needsUpgrade) {
                    val upgradedHash = SecurityUtils.hashPasswordPbkdf2(pass)
                    prefs.edit()
                        .putString("hash", upgradedHash)
                        .remove("salt")
                        .remove("token")
                        .commit()
                }
                val (signedToken, expiresIn) = SecurityUtils.issueSignedToken(prefs)
                return replyJson(
                    200,
                    JSONObject()
                        .put("token", signedToken)
                        .put("expiresIn", expiresIn)
                        .toString()
                )
            }

            val lockoutSec = recordAuthFailure(remoteIp)
            if (lockoutSec > 0L) {
                return replyJson(
                    429,
                    JSONObject().put("error", "Demasiados intentos fallidos. Bloqueo temporal activo por ${lockoutSec}s.").toString(),
                    extraHeaders = mapOf("Retry-After" to lockoutSec.toString())
                )
            }
            return replyJson(401, JSONObject().put("error", "Contraseña incorrecta.").toString())
        }

        // ====================================================================
        // BARRERA OBLIGATORIA DE AUTENTICACIÓN BEARER (TIEMPO CONSTANTE + HMAC)
        // ====================================================================
        val authHeader = headers["authorization"]?.trim().orEmpty()
        val bearerToken = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
            authHeader.substring(7).trim()
        } else ""
        val verifiedClaims = SecurityUtils.verifySignedToken(bearerToken, prefs)
        if (verifiedClaims == null) {
            return replyJson(
                401,
                JSONObject().put("error", "No autorizado. Se requiere token Bearer válido.").toString()
            )
        }

        // ====================================================================
        // SEGURIDAD DE SESIÓN, ROTACIÓN DE TOKENS Y AISLAMIENTO DEL TÚNEL
        // ====================================================================
        if (path == "/api/auth/change-password" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val currentPass = json.optString("currentPassword", "").trim()
            val newPass = json.optString("newPassword", "").trim()
            if (newPass.length < 6) {
                return replyJson(400, JSONObject().put("error", "La nueva contraseña debe tener al menos 6 caracteres.").toString())
            }
            val expectedHash = prefs.getString("hash", "") ?: ""
            val legacySalt = prefs.getString("salt", "") ?: ""
            val (valid, _) = SecurityUtils.verifyPassword(currentPass, expectedHash, legacySalt)
            if (!valid) {
                return replyJson(401, JSONObject().put("error", "La contraseña actual es incorrecta.").toString())
            }
            val newHash = SecurityUtils.hashPasswordPbkdf2(newPass)
            SecurityUtils.rotateTokenEpoch(prefs, rotateSecret = true)
            prefs.edit()
                .putString("hash", newHash)
                .remove("salt")
                .remove("token")
                .apply()
            val (newToken, expiresIn) = SecurityUtils.issueSignedToken(prefs)
            return replyJson(
                200,
                JSONObject()
                    .put("message", "Contraseña actualizada y sesiones anteriores invalidadas.")
                    .put("token", newToken)
                    .put("expiresIn", expiresIn)
                    .toString()
            )
        }

        if (path == "/api/auth/rotate-token" && method == "POST") {
            SecurityUtils.rotateTokenEpoch(prefs, rotateSecret = true)
            val (newToken, expiresIn) = SecurityUtils.issueSignedToken(prefs)
            return replyJson(
                200,
                JSONObject()
                    .put("message", "Sesiones anteriores revocadas. Nuevo token emitido.")
                    .put("token", newToken)
                    .put("expiresIn", expiresIn)
                    .toString()
            )
        }

        if (path == "/api/v1/security/remote-access" && method == "GET") {
            return replyJson(
                200,
                JSONObject()
                    .put("allowRemoteControlPlane", isRemoteControlPlaneAllowed())
                    .toString()
            )
        }

        if (path == "/api/v1/security/remote-access" && method == "POST") {
            if (isPublicTunnel) {
                return replyJson(403, JSONObject().put("error", "Solo podés cambiar el acceso remoto desde la red local LAN (:4000).").toString())
            }
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val allow = json.optBoolean("allowRemoteControlPlane", false)
            prefs.edit().putBoolean(PREF_REMOTE_CONTROL_OPT_IN, allow).commit()
            return replyJson(
                200,
                JSONObject()
                    .put("allowRemoteControlPlane", allow)
                    .put(
                        "message",
                        if (allow) "Acceso remoto a /_control/ por túnel Cloudflare HABILITADO (protegido con Bearer + rate-limit)."
                        else "Control Plane aislado únicamente en LAN (:4000)."
                    )
                    .toString()
            )
        }

        // ====================================================================
        // SISTEMA OTA (ACTUALIZACIÓN APK IN-APP) Y BACKUP/RESTORE COMPLETO
        // ====================================================================
        if (path == "/api/v1/system/info" && method == "GET") {
            return replyJson(200, appSelfUpdater.getCurrentSystemInfo().toString())
        }

        if (path == "/api/v1/system/update/check" && method == "GET") {
            return try {
                val manifestUrl = queryParams["manifestUrl"]
                val result = appSelfUpdater.checkForUpdate(manifestUrl)
                replyJson(200, result.toString())
            } catch (e: Exception) {
                replyJson(400, JSONObject().put("error", e.message ?: "Error consultando actualizaciones OTA.").toString())
            }
        }

        if (path == "/api/v1/system/update/download-install" && method == "POST") {
            return try {
                val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
                val manifestUrl = json.optString("manifestUrl", "").trim().ifEmpty { null }
                val result = appSelfUpdater.downloadAndInstallUpdate(manifestUrl)
                replyJson(200, result.toString())
            } catch (e: SecurityException) {
                replyJson(422, JSONObject().put("error", e.message ?: "Fallo de verificación de integridad SHA-256.").toString())
            } catch (e: Exception) {
                replyJson(400, JSONObject().put("error", e.message ?: "Error descargando o instalando actualización OTA.").toString())
            }
        }

        if (path == "/api/v1/system/backup/export" && method == "GET") {
            return try {
                val backupFile = exportSystemBackupZip()
                try {
                    sendBinaryFileDownload(out, backupFile, backupFile.name, "application/zip", headers)
                } finally {
                    runCatching { backupFile.delete() }
                }
            } catch (e: Exception) {
                replyJson(500, JSONObject().put("error", e.message ?: "Error generando backup completo.").toString())
            }
        }

        if (path == "/api/v1/system/backup/import" && method == "POST") {
            if (uploadedMultipartFile == null || !uploadedMultipartFile.exists()) {
                return replyJson(400, JSONObject().put("error", "Archivo .ZIP de backup requerido.").toString())
            }
            return try {
                val result = importSystemBackupZip(uploadedMultipartFile)
                replyJson(200, result.toString())
            } catch (e: SecurityException) {
                replyJson(400, JSONObject().put("error", e.message ?: "Archivo de backup rechazado por seguridad.").toString())
            } catch (e: Exception) {
                replyJson(400, JSONObject().put("error", e.message ?: "Error restaurando backup.").toString())
            }
        }

        if (path == "/api/status" || path == "/api/v1/status") {
            val lanIp = getDeviceLanIp()
            return replyJson(
                200,
                JSONObject()
                    .put("system", "CPS (CajitaPaaS Android APK)")
                    .put("status", "online")
                    .put("mariadbConnected", dbEngine.isDaemonHealthy())
                    .put("dbEngine", "MariaDB Alpine ARM64 (InnoDB)")
                    .put("lanIp", lanIp)
                    .put("lanPort", port)
                    .put("lanUrl", "http://$lanIp:$port")
                    .toString()
            )
        }

        // ====================================================================
        // GESTIÓN REAL DE PROYECTOS / SERVIDORES Y EXTRACCIÓN DE .ZIP
        // ====================================================================
        if (path == "/api/v1/projects" && method == "GET") {
            val projectsObj = loadSavedProjects()
            val activeSlots = JSONObject()
            val pm2 = JSONArray()
            val lanIp = getDeviceLanIp()

            val keys = projectsObj.keys()
            while (keys.hasNext()) {
                val appName = keys.next()
                val info = projectsObj.optJSONObject(appName) ?: continue
                val appRole = info.optString("appRole", "frontend")
                val appPort = info.optInt("activePort", 3001)
                val cleanRoute = extractPrimaryRoutePrefix(info.optString("routePath", "/"), "/")

                val primaryUrl = if (appRole == "frontend" || appRole == "fullstack") {
                    "http://$lanIp:$GATEWAY_PORT$cleanRoute"
                } else {
                    "http://$lanIp:$appPort"
                }
                val appMaxRamMb = (info.optInt("maxRamMb", 0).takeIf { it >= 64 } ?: getDefaultMaxRamMb())
                val internalNodePort = appPort + 10000
                val nodeAlive = isLocalPortOpen(internalNodePort, 100) || (appProcesses[appName]?.isAlive == true)

                // Si la app tiene un .env con DB_NAME y info no lo tenía aún, reflejarlo
                val envMap = readEnvMapFromAppName(appName)
                val envDb = envMap["DB_NAME"]?.takeIf { it.isNotBlank() }
                    ?: envMap["DB_DATABASE"]?.takeIf { it.isNotBlank() }
                    ?: envMap["DATABASE"]?.takeIf { it.isNotBlank() }
                if (!envDb.isNullOrBlank() && info.optString("dbName").isNullOrBlank()) {
                    info.put("dbName", envDb)
                }

                val depReport = if (appRole != "frontend") inspectAppDependencies(appName) else null
                val missingArr = depReport?.optJSONArray("missing") ?: JSONArray()

                info.put("appUrl", primaryUrl)
                info.put("directPortUrl", "http://$lanIp:$appPort")
                info.put("gatewayUrl", "http://$lanIp:$GATEWAY_PORT$cleanRoute")
                info.put("maxRamMb", appMaxRamMb)
                info.put("restartCount", appRestartCounts[appName] ?: 0)
                info.put("watchdogState", appWatchdogState[appName] ?: if (nodeAlive) "running" else "idle")
                info.put("nodeRuntimeActive", nodeAlive)
                info.put("missingDependencies", missingArr)
                info.put("analyticsEnabled", isAnalyticsEnabledForApp(info))
                info.put("lanOnly", info.optBoolean("lanOnly", false))
                activeSlots.put(appName, info)

                val color = info.optString("activeColor", "blue")
                pm2.put(
                    JSONObject()
                        .put("name", "$appName-$color")
                        .put("pid", info.optInt("pid", 4100))
                        .put("status", "online")
                        .put("memoryMb", info.optInt("memoryMb", 42))
                        .put("maxRamMb", appMaxRamMb)
                )
            }

            return replyJson(
                200,
                JSONObject()
                    .put("activeSlots", activeSlots)
                    .put("pm2Processes", pm2)
                    .put("lanIp", lanIp)
                    .put("gatewayPort", GATEWAY_PORT)
                    .put("defaultMaxRamMb", getDefaultMaxRamMb())
                    .toString()
            )
        }

        // Consola de Logs en Vivo por App
        if (path.startsWith("/api/v1/projects/") && path.endsWith("/logs") && method == "GET") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/logs").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val projectsObj = loadSavedProjects()
            val appInfo = projectsObj.optJSONObject(appName)
            val appPort = appInfo?.optInt("activePort", 3001) ?: 3001
            val internalNodePort = appPort + 10000
            val nodeActive = isLocalPortOpen(internalNodePort, 120) || (appProcesses[appName]?.isAlive == true)
            val maxRamMb = (appInfo?.optInt("maxRamMb", 0)?.takeIf { it >= 64 } ?: getDefaultMaxRamMb())

            val linesArr = JSONArray()
            val deque = appLogLines[appName]
            if (deque != null) {
                synchronized(deque) {
                    for (line in deque) {
                        linesArr.put(line)
                    }
                }
            }
            return replyJson(
                200,
                JSONObject()
                    .put("appName", appName)
                    .put("port", appPort)
                    .put("nodeRuntimeActive", nodeActive)
                    .put("maxRamMb", maxRamMb)
                    .put("restartCount", appRestartCounts[appName] ?: 0)
                    .put("watchdogState", appWatchdogState[appName] ?: if (nodeActive) "running" else "idle")
                    .put("lines", linesArr)
                    .toString()
            )
        }

        if (path.startsWith("/api/v1/projects/") && path.endsWith("/logs/clear") && method == "POST") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/logs/clear").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            appLogLines[appName]?.let { deque ->
                synchronized(deque) { deque.clear() }
            }
            appNodeLogs.remove(appName)
            appendAppLog(appName, "[CPS-Console] 🧹 Consola limpiada por el usuario.")
            return replyJson(200, JSONObject().put("status", "success").toString())
        }

        if (path.startsWith("/api/v1/projects/") && path.endsWith("/restart") && method == "POST") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/restart").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val projectsObj = loadSavedProjects()
            val appInfo = projectsObj.optJSONObject(appName)
                ?: return replyJson(404, JSONObject().put("error", "Proyecto no encontrado").toString())
            val appPort = appInfo.optInt("activePort", 3001)
            appRestartCounts[appName] = 0
            appendAppLog(appName, "[CPS-Control] 🔄 Reinicio manual solicitado por el usuario...")
            startDedicatedAppServer(appName, appPort)
            return replyJson(
                200,
                JSONObject()
                    .put("status", "success")
                    .put("message", "Servicio '$appName' reiniciado correctamente.")
                    .toString()
            )
        }

        // Editor Visual de Variables de Entorno (.env) por App
        if (path.startsWith("/api/v1/projects/") && path.endsWith("/env") && method == "GET") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/env").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            return replyJson(200, getAppEnvJson(appName).toString())
        }

        if (path.startsWith("/api/v1/projects/") && path.endsWith("/env") && method == "POST") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/env").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            return try {
                val res = saveAppEnvJson(appName, json)
                replyJson(200, res.toString())
            } catch (e: Exception) {
                replyJson(400, JSONObject().put("error", e.message ?: "Error guardando variables .env").toString())
            }
        }

        // Escaneo e Instalación Autorizada de Dependencias NPM
        if (path.startsWith("/api/v1/projects/") && path.endsWith("/dependencies") && method == "GET") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/dependencies").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            return replyJson(200, inspectAppDependencies(appName).toString())
        }

        if (path.startsWith("/api/v1/projects/") && path.endsWith("/dependencies/install") && method == "POST") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/dependencies/install").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val customPkgs = mutableListOf<String>()
            val arr = json.optJSONArray("packages")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val p = arr.optString(i, "").trim()
                    if (p.isNotEmpty()) customPkgs.add(p)
                }
            }
            return try {
                val result = installNpmPackagesToSharedStore(appName, customPkgs.takeIf { it.isNotEmpty() })
                replyJson(200, result.toString())
            } catch (e: Exception) {
                replyJson(400, JSONObject().put("error", e.message ?: "Error instalando dependencias").toString())
            }
        }

        if (path.startsWith("/api/v1/projects/") && path.endsWith("/database") && method == "POST") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/database").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val rawDb = json.optString("database", json.optString("dbName", "")).trim()
            val newDb = runCatching { SecurityUtils.requireValidSqlIdentifier(rawDb, "base de datos") }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de base de datos inválido.").toString())
            val projectsObj = loadSavedProjects()
            val appInfo = projectsObj.optJSONObject(appName)
            if (appInfo != null) {
                runCatching { dbEngine.createDatabase(newDb, null, null) }
                appInfo.put("dbName", newDb)
                projectsObj.put(appName, appInfo)
                saveProjects(projectsObj)
                syncDbNameToAppEnvFile(appName, newDb)
                val port = appInfo.optInt("activePort", 3001)
                appendAppLog(appName, "[CPS-DB] 🗄️ Base de datos cambiada en caliente a '$newDb'. Reiniciando proceso...")
                startDedicatedAppServer(appName, port)
                return replyJson(
                    200,
                    JSONObject()
                        .put("status", "success")
                        .put("message", "Base de datos de '$appName' cambiada a '$newDb'")
                        .put("dbName", newDb)
                        .toString()
                )
            }
            return replyJson(400, JSONObject().put("error", "No se encontró el servicio").toString())
        }

        if (path.startsWith("/api/v1/projects/") && path.endsWith("/lan-only") && method == "POST") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/lan-only").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val projectsObj = loadSavedProjects()
            val appInfo = projectsObj.optJSONObject(appName)
                ?: return replyJson(404, JSONObject().put("error", "No se encontró el servicio '$appName'.").toString())
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val newLanOnly = if (json.has("lanOnly")) {
                json.optBoolean("lanOnly", false)
            } else {
                !appInfo.optBoolean("lanOnly", false)
            }
            appInfo.put("lanOnly", newLanOnly)
            projectsObj.put(appName, appInfo)
            saveProjects(projectsObj)
            appendAppLog(
                appName,
                if (newLanOnly) "[CPS-Security] 🔒 Acceso externo deshabilitado: '$appName' solo visible y accesible en red LAN privada."
                else "[CPS-Security] 🌐 Acceso externo habilitado nuevamente para '$appName' (Gateway / Túnel)."
            )
            return replyJson(
                200,
                JSONObject()
                    .put("status", "success")
                    .put("appName", appName)
                    .put("lanOnly", newLanOnly)
                    .put(
                        "message",
                        if (newLanOnly) "'$appName' ahora es accesible únicamente en la red privada LAN."
                        else "'$appName' volvió a quedar accesible desde el túnel público."
                    )
                    .toString()
            )
        }

        if (path.startsWith("/api/v1/projects/") && path.endsWith("/route") && method == "POST") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/route").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val projectsObj = loadSavedProjects()
            val appInfo = projectsObj.optJSONObject(appName)
                ?: return replyJson(404, JSONObject().put("error", "Aplicación '$appName' no encontrada.").toString())

            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val rawRoute = json.optString("routePath", "").trim()
            val appRole = appInfo.optString("appRole", "frontend")
            val defaultRoute = if (appRole == "backend") "/api/*" else "/"
            val normalizedRoute = try {
                normalizeRoutePathList(rawRoute, defaultRoute)
            } catch (e: IllegalArgumentException) {
                return replyJson(400, JSONObject().put("error", e.message ?: "Ruta web pública inválida.").toString())
            }

            val lanIp = getDeviceLanIp()
            val candidatePort = appInfo.optInt("activePort", 3001)
            val cleanRoute = extractPrimaryRoutePrefix(normalizedRoute, "/")
            val primaryUrl = if (appRole == "frontend" || appRole == "fullstack") {
                "http://$lanIp:$GATEWAY_PORT$cleanRoute"
            } else {
                "http://$lanIp:$candidatePort"
            }

            appInfo.put("routePath", normalizedRoute)
            appInfo.put("appUrl", primaryUrl)
            appInfo.put("gatewayUrl", "http://$lanIp:$GATEWAY_PORT$cleanRoute")
            projectsObj.put(appName, appInfo)
            saveProjects(projectsObj)

            appendAppLog(appName, "[CPS-Route] 🛣️ Ruta Web Pública actualizada a '$normalizedRoute' (Gateway :$GATEWAY_PORT).")
            return replyJson(
                200,
                JSONObject()
                    .put("status", "success")
                    .put("message", "Ruta Web Pública de '$appName' actualizada a '$normalizedRoute'.")
                    .put("routePath", normalizedRoute)
                    .put("appUrl", primaryUrl)
                    .put("gatewayUrl", "http://$lanIp:$GATEWAY_PORT$cleanRoute")
                    .toString()
            )
        }

        if (path.startsWith("/api/v1/projects/") && method == "DELETE") {
            val rawName = path.removePrefix("/api/v1/projects/").trim()
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val appInfoToStop = loadSavedProjects().optJSONObject(appName)
            stopDedicatedAppServer(appName, appInfoToStop?.optInt("activePort"))
            SecurityUtils.safeResolveWithin(deployedAppsBaseDir, appName)?.let { deleteDirectorySafely(it) }
            appLogLines.remove(appName)
            appNodeLogs.remove(appName)
            appRestartCounts.remove(appName)
            appWatchdogState.remove(appName)

            val projectsObj = loadSavedProjects()
            projectsObj.remove(appName)
            saveProjects(projectsObj)
            return replyJson(
                200,
                JSONObject().put("message", "Proyecto '$appName' eliminado correctamente.").toString()
            )
        }

        // Configuración de Modo Experto (Límite de RAM por App, Watchdog, Buffer InnoDB)
        if (path == "/api/v1/runtime/expert-config" && method == "GET") {
            return replyJson(200, buildExpertConfigJson().toString())
        }

        if (path == "/api/v1/runtime/expert-config" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val defaultMaxRamMb = json.optInt("defaultMaxRamMb", getDefaultMaxRamMb()).coerceIn(64, 2048)
            val watchdogEnabled = json.optBoolean("watchdogEnabled", isWatchdogEnabled())
            val watchdogMaxRestarts = json.optInt("watchdogMaxRestarts", getWatchdogMaxRestarts()).coerceIn(1, 20)
            val innoDbBufferMb = json.optInt("innoDbBufferMb", dbEngine.getInnoDbBufferPoolMb()).coerceIn(16, 512)

            prefs.edit()
                .putInt("expert_default_max_ram_mb", defaultMaxRamMb)
                .putBoolean("expert_watchdog_enabled", watchdogEnabled)
                .putInt("expert_watchdog_max_restarts", watchdogMaxRestarts)
                .apply()

            // Actualizar overrides de RAM por app si fueron enviados
            val overridesObj = json.optJSONObject("appRamOverrides")
            val projectsObj = loadSavedProjects()
            if (overridesObj != null) {
                val k = overridesObj.keys()
                while (k.hasNext()) {
                    val appName = k.next()
                    val ramVal = overridesObj.optInt(appName, 0)
                    val appInfo = projectsObj.optJSONObject(appName) ?: continue
                    if (ramVal >= 64) {
                        appInfo.put("maxRamMb", ramVal.coerceIn(64, 2048))
                    } else {
                        appInfo.remove("maxRamMb")
                    }
                    projectsObj.put(appName, appInfo)
                }
                saveProjects(projectsObj)
            }

            executor.execute {
                runCatching {
                    dbEngine.applyInnoDbBufferPoolSize(innoDbBufferMb)
                    val keys = projectsObj.keys()
                    while (keys.hasNext()) {
                        val appName = keys.next()
                        val info = projectsObj.optJSONObject(appName) ?: continue
                        val p = info.optInt("activePort", 3001)
                        if (appProcesses.containsKey(appName)) {
                            appRestartCounts[appName] = 0
                            appProcesses.remove(appName)?.let { runCatching { it.destroyForcibly() } }
                            startAppNodeProcessIfPresent(appName, p)
                        }
                    }
                }.onFailure { err ->
                    Log.e(TAG, "Error aplicando configuración de Modo Experto en segundo plano", err)
                }
            }

            return replyJson(
                200,
                JSONObject()
                    .put("status", "success")
                    .put("message", "Configuración de Modo Experto guardada y aplicada a los servicios.")
                    .put("expertConfig", buildExpertConfigJson())
                    .toString()
            )
        }

        // Monitor y Gestor de Recursos del Sistema y por Aplicación
        if (path == "/api/v1/resources" && method == "GET") {
            return replyJson(200, buildResourcesSnapshotJson().toString())
        }

        if (path.startsWith("/api/v1/projects/") && path.endsWith("/resources") && method == "POST") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/resources").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val projectsObj = loadSavedProjects()
            val appInfo = projectsObj.optJSONObject(appName)
                ?: return replyJson(404, JSONObject().put("error", "Aplicación '$appName' no encontrada.").toString())

            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val cpuCoresMax = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

            if (json.has("maxRamMb")) {
                val ram = json.optInt("maxRamMb", getDefaultMaxRamMb())
                if (ram >= 64) {
                    appInfo.put("maxRamMb", ram.coerceIn(64, 2048))
                } else {
                    appInfo.remove("maxRamMb")
                }
            }
            if (json.has("cpuCoresLimit")) {
                val cores = json.optInt("cpuCoresLimit", 0).coerceIn(0, cpuCoresMax)
                appInfo.put("cpuCoresLimit", cores)
            }
            if (json.has("cpuPriorityNice")) {
                val nice = json.optInt("cpuPriorityNice", 0).coerceIn(0, 19)
                appInfo.put("cpuPriorityNice", nice)
            }
            if (json.has("workerThreads")) {
                val workers = json.optInt("workerThreads", 4).coerceIn(1, 16)
                appInfo.put("workerThreads", workers)
            }
            if (json.has("maxDiskMb")) {
                val diskLimit = json.optInt("maxDiskMb", 0).coerceIn(0, 10240)
                appInfo.put("maxDiskMb", diskLimit)
            }

            projectsObj.put(appName, appInfo)
            saveProjects(projectsObj)

            val shouldRestart = json.optBoolean("restartToApply", true)
            val appPort = appInfo.optInt("activePort", 3001)
            val role = appInfo.optString("appRole", "frontend")

            if (shouldRestart && role != "frontend") {
                appRestartCounts[appName] = 0
                appendAppLog(
                    appName,
                    "[CPS-Resources] 🎛️ Recursos actualizados (RAM máx: ${appInfo.optInt("maxRamMb", getDefaultMaxRamMb())}MB · Núcleos: ${if (appInfo.optInt("cpuCoresLimit", 0) == 0) "Todos" else appInfo.optInt("cpuCoresLimit")} · Prioridad nice: ${appInfo.optInt("cpuPriorityNice", 0)}). Reiniciando..."
                )
                intentionallyStoppedApps.remove(appName)
                appProcesses.remove(appName)?.let { runCatching { it.destroyForcibly() } }
                startDedicatedAppServer(appName, appPort)
            }

            return replyJson(
                200,
                JSONObject()
                    .put("status", "success")
                    .put("message", "Recursos de '$appName' actualizados correctamente.")
                    .put("resources", buildResourcesSnapshotJson())
                    .toString()
            )
        }

        if (path.startsWith("/api/v1/projects/") && path.endsWith("/resources/toggle") && method == "POST") {
            val rawName = path.removePrefix("/api/v1/projects/").removeSuffix("/resources/toggle").trim('/')
            val decoded = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
            val appName = runCatching { SecurityUtils.requireValidAppName(decoded) }.getOrNull()
                ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
            val projectsObj = loadSavedProjects()
            val appInfo = projectsObj.optJSONObject(appName)
                ?: return replyJson(404, JSONObject().put("error", "Aplicación '$appName' no encontrada.").toString())
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val active = json.optBoolean("active", true)
            val appPort = appInfo.optInt("activePort", 3001)

            if (active) {
                intentionallyStoppedApps.remove(appName)
                appRestartCounts[appName] = 0
                appWatchdogState[appName] = "running"
                appendAppLog(appName, "[CPS-Resources] ▶️ Proceso reanudado por el usuario para usar recursos.")
                startAppNodeProcessIfPresent(appName, appPort)
            } else {
                intentionallyStoppedApps.add(appName)
                appWatchdogState[appName] = "paused"
                appProcesses.remove(appName)?.let { runCatching { it.destroyForcibly() } }
                appCpuSamples.remove(appName)
                appendAppLog(appName, "[CPS-Resources] ⏸️ Proceso pausado por el usuario para liberar RAM y CPU.")
            }

            return replyJson(
                200,
                JSONObject()
                    .put("status", "success")
                    .put("message", if (active) "Proceso de '$appName' iniciado." else "Proceso de '$appName' pausado (RAM liberada).")
                    .put("resources", buildResourcesSnapshotJson())
                    .toString()
            )
        }

        if ((path == "/api/deploy/zip" || path == "/api/v1/deploy/zip" || path == "/api/v1/deploy/git") && method == "POST") {
            val isGitDeploy = path.endsWith("/git")
            val rawAppName: String
            val appRole: String
            val rawRoutePath: String
            val dbName: String
            val deployMode: String
            val preservePathsRaw: String
            val gitRepoUrl: String
            val gitBranch: String

            if (isGitDeploy) {
                val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
                rawAppName = json.optString("appName", queryParams["appName"] ?: "mi-app")
                appRole = json.optString("appRole", queryParams["appRole"] ?: "backend")
                rawRoutePath = json.optString("routePath", queryParams["routePath"] ?: if (appRole == "frontend") "/" else "/api/*")
                dbName = json.optString("dbName", json.optString("database", queryParams["dbName"] ?: "")).trim()
                deployMode = json.optString("deployMode", queryParams["deployMode"] ?: "update").trim().lowercase()
                preservePathsRaw = json.optString("preservePaths", queryParams["preservePaths"] ?: "").trim()
                gitRepoUrl = json.optString("repoUrl", "").trim()
                gitBranch = json.optString("branch", "main").trim().ifEmpty { "main" }
            } else {
                rawAppName = queryParams["appName"] ?: extractMultipartField(body, "appName") ?: "mi-app"
                appRole = queryParams["appRole"] ?: extractMultipartField(body, "appRole") ?: "frontend"
                rawRoutePath = queryParams["routePath"] ?: extractMultipartField(body, "routePath") ?: "/"
                dbName = (queryParams["dbName"] ?: queryParams["database"] ?: extractMultipartField(body, "dbName") ?: extractMultipartField(body, "database") ?: "").trim()
                deployMode = (queryParams["deployMode"] ?: extractMultipartField(body, "deployMode") ?: "update").trim().lowercase()
                preservePathsRaw = (queryParams["preservePaths"] ?: extractMultipartField(body, "preservePaths") ?: "").trim()
                gitRepoUrl = ""
                gitBranch = "main"
            }

            val appName = sanitizeSlug(rawAppName)
            if (!SecurityUtils.isValidAppName(appName)) {
                return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido. Usá [a-z0-9-] (2 a 32 caracteres).").toString())
            }

            val defaultRoleRoute = if (appRole == "backend") "/api/*" else "/"
            val routePath = try {
                normalizeRoutePathList(rawRoutePath, defaultRoleRoute)
            } catch (e: IllegalArgumentException) {
                return replyJson(400, JSONObject().put("error", e.message ?: "Ruta web pública inválida.").toString())
            }

            val safeDeployMode = if (deployMode == "clean") "clean" else "update"
            val (statusCode, responseObj) = deployAppAtomically(
                appName = appName,
                appRole = appRole,
                routePath = routePath,
                dbName = dbName,
                deployMode = safeDeployMode,
                preservePathsRaw = preservePathsRaw,
                uploadedMultipartFile = uploadedMultipartFile,
                isGitDeploy = isGitDeploy,
                gitRepoUrl = gitRepoUrl,
                gitBranch = gitBranch
            )
            return replyJson(statusCode, responseObj.toString())
        }

        // ====================================================================
        // ESTADO Y CONFIGURACIÓN DEL TÚNEL CLOUDFLARE + RED INTERNA (IP:PUERTO)
        // ====================================================================
        if (path == "/api/v1/tunnel/status" && method == "GET") {
            return replyJson(200, buildTunnelStatusJson().toString())
        }

        if (path == "/api/v1/tunnel/toggle" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val enabled = json.optBoolean("enabled", true)
            prefs.edit().putBoolean("tunnel_enabled", enabled).apply()

            val mode = prefs.getString("tunnel_mode", "quick") ?: "quick"
            val token = prefs.getString("tunnel_token", "") ?: ""
            val customDomain = prefs.getString("tunnel_custom_domain", "") ?: ""

            onTunnelRestartRequested?.invoke(mode, token, customDomain)

            val tunnelObj = buildTunnelStatusJson()
            return replyJson(
                200,
                JSONObject()
                    .put(
                        "message",
                        if (enabled) "Túnel Cloudflare activado."
                        else "Túnel público apagado (Modo Solo Red Local Wi-Fi)."
                    )
                    .put("tunnel", tunnelObj)
                    .toString()
            )
        }

        if (path == "/api/v1/tunnel/config" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val mode = json.optString("mode", "quick")
            val rawToken = json.optString("token", "").trim()
            val existingToken = prefs.getString("tunnel_token", "")?.trim().orEmpty()
            val effectiveToken = if (rawToken.isNotEmpty()) rawToken else existingToken
            val cleanDomain = json.optString("customDomain", "")
                .trim()
                .replace(Regex("^https?://", RegexOption.IGNORE_CASE), "")
                .trimEnd('/')
            val protocol = json.optString("protocol", prefs.getString("tunnel_protocol", "http2") ?: "http2")
                .trim()
                .lowercase()
                .let { if (it == "quic") "quic" else "http2" }

            if (mode == "token" && effectiveToken.isEmpty()) {
                return replyJson(400, JSONObject().put("error", "Debes pegar el Token del túnel de Cloudflare.").toString())
            }

            prefs.edit()
                .putBoolean("tunnel_enabled", true)
                .putString("tunnel_mode", mode)
                .putString("tunnel_token", if (mode == "token") effectiveToken else existingToken)
                .putString("tunnel_custom_domain", cleanDomain)
                .putString("tunnel_protocol", protocol)
                .apply()

            clearTunnelLogs()
            onTunnelRestartRequested?.invoke(mode, effectiveToken, cleanDomain)

            val tunnelObj = buildTunnelStatusJson()
            return replyJson(
                200,
                JSONObject()
                    .put("message", "Configuración de túnel actualizada.")
                    .put("tunnel", tunnelObj)
                    .toString()
            )
        }

        // ====================================================================
        // MARIADB / PUENTE DBEAVER (PUERTO 13306 + CREDENCIALES VISIBLES)
        // ====================================================================
        if (path == "/api/v1/db/bridge/status" || path == "/api/v1/db/bridge/heartbeat") {
            val bridgeJson = buildBridgeJson()
            bridgeJson.put("bridge", buildBridgeJson())
            return replyJson(200, bridgeJson.toString())
        }

        if (path == "/api/v1/db/bridge/toggle" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val enabled = json.optBoolean("enabled", false)
            val mode = json.optString("mode", "session")
            val restrictIp = json.optBoolean("restrictToMyIp", false)
            val allowedClientIp = if (restrictIp && remoteIp.isNotBlank()) remoteIp else null

            dbEngine.setBridgeState(enabled, mode, allowedClientIp)

            val bridgeJson = buildBridgeJson()
            val response = JSONObject(bridgeJson.toString())
                .put("bridge", bridgeJson)
                .put(
                    "message",
                    if (enabled) "Modo PC (DBeaver) activado en ${getDeviceLanIp()}:${EmbeddedDatabaseEngine.STANDARD_PORT}"
                    else "Modo PC (DBeaver) desactivado."
                )
            return replyJson(200, response.toString())
        }

        if (path == "/api/v1/db/databases" && method == "GET") {
            return replyJson(200, JSONObject().put("databases", dbEngine.listDatabasesJson()).toString())
        }

        if (path == "/api/v1/db/restart" && method == "POST") {
            val res = dbEngine.restartDaemon()
            val healthy = res.optBoolean("healthy", false)
            return replyJson(
                if (healthy) 200 else 500,
                res.put(
                    "message",
                    if (healthy) "Motor MariaDB Alpine reiniciado correctamente."
                    else "MariaDB no pudo iniciar: ${res.optString("lastLog", "revisar logs")}"
                ).toString()
            )
        }

        if (path == "/api/v1/db/databases" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val dbName = json.optString("dbName", "").trim()
            if (dbName.isEmpty()) {
                return replyJson(400, JSONObject().put("error", "El nombre de la base de datos es obligatorio.").toString())
            }
            val appUser = json.optString("appUser", "").trim().ifEmpty { null }
            val appPass = json.optString("appPassword", "").ifEmpty { null }
            return try {
                val result = dbEngine.createDatabase(dbName, appUser, appPass)
                replyJson(201, result.toString())
            } catch (e: Exception) {
                replyJson(400, JSONObject().put("error", e.message ?: "Error creando base de datos").toString())
            }
        }

        if (path == "/api/v1/db/query" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val database = json.optString("database", EmbeddedDatabaseEngine.DEFAULT_DB_NAME)
            val sql = json.optString("sql", "").trim()
            if (sql.isEmpty()) {
                return replyJson(400, JSONObject().put("error", "La consulta SQL no puede estar vacía.").toString())
            }
            return try {
                val res = dbEngine.executeSqlJson(database, sql)
                replyJson(200, res.toString())
            } catch (e: Exception) {
                replyJson(400, JSONObject().put("error", e.message ?: "Error en consulta SQL").toString())
            }
        }

        if (path == "/api/v1/db/export" && method == "GET") {
            val database = queryParams["database"]?.takeIf { it.isNotBlank() }
                ?: queryParams["db"]?.takeIf { it.isNotBlank() }
                ?: EmbeddedDatabaseEngine.DEFAULT_DB_NAME
            return try {
                val res = dbEngine.exportDatabaseSql(database)
                replyJson(200, res.toString())
            } catch (e: Exception) {
                replyJson(400, JSONObject().put("error", e.message ?: "Error exportando base de datos").toString())
            }
        }

        if (path == "/api/v1/db/import" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val database = json.optString("database", queryParams["database"] ?: EmbeddedDatabaseEngine.DEFAULT_DB_NAME).trim()
            val sql = json.optString("sql", "").trim()
            if (sql.isEmpty()) {
                return replyJson(400, JSONObject().put("error", "El contenido del archivo .SQL está vacío.").toString())
            }
            return try {
                val res = dbEngine.importDatabaseSql(database, sql)
                replyJson(200, res.toString())
            } catch (e: Exception) {
                replyJson(400, JSONObject().put("error", e.message ?: "Error importando archivo SQL").toString())
            }
        }

        // ====================================================================
        // SUPERVIVENCIA DE RED WI-FI (FAILOVER / FAILBACK)
        // ====================================================================
        if (path == "/api/v1/network/failover/status" && method == "GET") {
            return replyJson(200, JSONObject().put("failover", buildFailoverJson()).toString())
        }

        if (path == "/api/v1/network/failover/toggle" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val currentEnabled = failoverManager?.isEnabled() ?: prefs.getBoolean("network_failover_enabled", false)
            val currentMinutes = failoverManager?.getPollIntervalMinutes() ?: prefs.getInt("network_failover_poll_minutes", 10)
            val enabled = json.optBoolean("enabled", currentEnabled)
            val pollMinutes = json.optInt("pollIntervalMinutes", currentMinutes).coerceIn(1, 120)

            failoverManager?.setConfig(enabled, pollMinutes) ?: run {
                prefs.edit()
                    .putBoolean("network_failover_enabled", enabled)
                    .putInt("network_failover_poll_minutes", pollMinutes)
                    .apply()
            }

            return replyJson(
                200,
                JSONObject()
                    .put(
                        "message",
                        if (enabled) "Supervivencia Wi-Fi (Failover/Failback) ACTIVADA."
                        else "Supervivencia Wi-Fi (Failover/Failback) DESACTIVADA."
                    )
                    .put("failover", buildFailoverJson())
                    .toString()
            )
        }

        // ====================================================================
        // ANALÍTICA WEB NATIVA (CONSULTA, CONFIGURACIÓN Y PURGA)
        // ====================================================================
        if (path == "/api/v1/analytics/summary" && method == "GET") {
            return try {
                flushAnalyticsQueueNow()
                val reqApp = queryParams["app"]?.trim()?.takeIf { it.isNotEmpty() } ?: "all"
                val reqRange = queryParams["range"]?.trim()?.takeIf { it.isNotEmpty() } ?: "7d"
                val summary = dbEngine.queryAnalyticsSummary(reqApp, reqRange)
                summary.put("retentionDays", getAnalyticsRetentionDays())
                summary.put("log4xxEnabled", isApi4xxLoggingEnabled())

                val projectsObj = loadSavedProjects()
                val appsMeta = JSONArray()
                val keys = projectsObj.keys()
                while (keys.hasNext()) {
                    val name = keys.next()
                    val info = projectsObj.optJSONObject(name) ?: continue
                    appsMeta.put(
                        JSONObject()
                            .put("appName", name)
                            .put("appRole", info.optString("appRole", "frontend"))
                            .put("routePath", info.optString("routePath", "/"))
                            .put("analyticsEnabled", isAnalyticsEnabledForApp(info))
                    )
                }
                summary.put("apps", appsMeta)
                replyJson(200, summary.toString())
            } catch (e: IllegalArgumentException) {
                replyJson(400, JSONObject().put("error", e.message ?: "Parámetros inválidos.").toString())
            } catch (e: Exception) {
                replyJson(500, JSONObject().put("error", e.message ?: "Error consultando analítica en MariaDB.").toString())
            }
        }

        if (path == "/api/v1/analytics/settings" && method == "POST") {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
            val rawAppName = json.optString("appName", "").trim()
            if (rawAppName.isNotEmpty()) {
                val appName = runCatching { SecurityUtils.requireValidAppName(rawAppName) }.getOrNull()
                    ?: return replyJson(400, JSONObject().put("error", "Nombre de aplicación inválido.").toString())
                val projectsObj = loadSavedProjects()
                val appInfo = projectsObj.optJSONObject(appName)
                    ?: return replyJson(404, JSONObject().put("error", "Aplicación '$appName' no encontrada.").toString())
                val enabled = json.optBoolean("analyticsEnabled", true)
                appInfo.put("analyticsEnabled", enabled)
                projectsObj.put(appName, appInfo)
                saveProjects(projectsObj)
            }

            if (json.has("retentionDays")) {
                val days = json.optInt("retentionDays", DEFAULT_ANALYTICS_RETENTION_DAYS).coerceIn(7, 365)
                prefs.edit().putInt(PREF_ANALYTICS_RETENTION_DAYS, days).apply()
            }

            if (json.has("log4xxEnabled")) {
                val log4xx = json.optBoolean("log4xxEnabled", false)
                prefs.edit().putBoolean(PREF_ANALYTICS_LOG_4XX, log4xx).apply()
            }

            return replyJson(
                200,
                JSONObject()
                    .put("status", "success")
                    .put("retentionDays", getAnalyticsRetentionDays())
                    .put("log4xxEnabled", isApi4xxLoggingEnabled())
                    .put("message", "Configuración de analítica guardada.")
                    .toString()
            )
        }

        if (path == "/api/v1/analytics/errors" && method == "GET") {
            return try {
                flushAnalyticsQueueNow()
                val reqApp = queryParams["app"]?.trim()?.takeIf { it.isNotEmpty() } ?: "all"
                val reqRange = queryParams["range"]?.trim()?.takeIf { it.isNotEmpty() } ?: "7d"
                val reqLevel = queryParams["level"]?.trim()?.takeIf { it.isNotEmpty() } ?: "all"
                val result = dbEngine.queryApiErrors(reqApp, reqRange, reqLevel)
                result.put("log4xxEnabled", isApi4xxLoggingEnabled())
                replyJson(200, result.toString())
            } catch (e: IllegalArgumentException) {
                replyJson(400, JSONObject().put("error", e.message ?: "Parámetros inválidos.").toString())
            } catch (e: Exception) {
                replyJson(500, JSONObject().put("error", e.message ?: "Error consultando logs de errores API.").toString())
            }
        }

        if (path == "/api/v1/analytics/purge" && method == "POST") {
            return try {
                val json = runCatching { JSONObject(body) }.getOrNull() ?: JSONObject()
                val rawApp = json.optString("appName", "").trim().takeIf { it.isNotEmpty() && it != "all" }
                val olderThanDays = json.optInt("olderThanDays", 0).coerceAtLeast(0)
                val target = json.optString("target", "all").trim().lowercase().let {
                    if (it in setOf("all", "traffic", "errors")) it else "all"
                }
                if (olderThanDays == 0) {
                    if (target == "all" || target == "traffic") {
                        if (rawApp == null) {
                            pendingPageviews.clear()
                            pendingEvents.clear()
                        } else {
                            pendingPageviews.removeIf { it.appName == rawApp }
                            pendingEvents.removeIf { it.appName == rawApp }
                        }
                    }
                    if (target == "all" || target == "errors") {
                        if (rawApp == null) {
                            pendingApiErrors.clear()
                        } else {
                            pendingApiErrors.removeIf { it.appName == rawApp }
                        }
                    }
                }
                val result = dbEngine.purgeAnalyticsData(rawApp, olderThanDays, target)
                replyJson(200, result.toString())
            } catch (e: IllegalArgumentException) {
                replyJson(400, JSONObject().put("error", e.message ?: "Parámetros inválidos.").toString())
            } catch (e: Exception) {
                replyJson(500, JSONObject().put("error", e.message ?: "Error limpiando analítica.").toString())
            }
        }

        return replyJson(404, JSONObject().put("error", "Endpoint no encontrado: $path").toString())
    }

    // ========================================================================
    // DESPLIEGUE ATÓMICO IN-PLACE, PRESERVACIÓN DE ESTADO Y ROLLBACK AUTOMÁTICO
    // ========================================================================

    private fun readSimpleEnvMap(envFile: File): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (!envFile.exists() || !envFile.isFile) return map
        runCatching {
            envFile.readLines(Charsets.UTF_8).forEach { rawLine ->
                val trimmed = rawLine.trim()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                    val k = trimmed.substringBefore("=").trim()
                    val v = SecurityUtils.sanitizeEnvValue(trimmed.substringAfter("=")).trim('"', '\'')
                    if (SecurityUtils.isSafeEnvKey(k)) {
                        map[k] = v
                    }
                }
            }
        }
        return map
    }

    private fun copyDirOrFilePreserving(src: File, dst: File) {
        if (!src.exists() || Files.isSymbolicLink(src.toPath())) return
        if (src.isFile) {
            dst.parentFile?.mkdirs()
            src.inputStream().use { input ->
                FileOutputStream(dst).use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
            }
            return
        }
        if (src.isDirectory) {
            dst.mkdirs()
            val children = src.listFiles() ?: return
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.name == "node_modules" || child.name == ".git") continue
                copyDirOrFilePreserving(child, File(dst, child.name))
            }
        }
    }

    private fun deleteDirectorySafely(target: File): Boolean {
        if (!target.exists() && !Files.isSymbolicLink(target.toPath())) return true
        if (Files.isSymbolicLink(target.toPath()) || !target.isDirectory) {
            return runCatching { Files.deleteIfExists(target.toPath()) }.getOrDefault(false)
        }
        target.listFiles()?.forEach { child ->
            deleteDirectorySafely(child)
        }
        return runCatching { Files.deleteIfExists(target.toPath()) }.getOrDefault(false)
    }

    private fun mergeJsonPreservingExisting(newDefaults: JSONObject, existingUser: JSONObject): JSONObject {
        val merged = JSONObject(newDefaults.toString())
        val keys = existingUser.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val userVal = existingUser.opt(k)
            val defVal = merged.opt(k)
            if (userVal is JSONObject && defVal is JSONObject) {
                merged.put(k, mergeJsonPreservingExisting(defVal, userVal))
            } else {
                merged.put(k, userVal)
            }
        }
        return merged
    }

    private fun copyOrMergeJsonConfigPreservingUser(oldCfg: File, dstCfg: File) {
        if (dstCfg.exists() && dstCfg.isFile && oldCfg.name.endsWith(".json", ignoreCase = true)) {
            val mergedText = runCatching {
                val oldObj = JSONObject(stripJsonCommentsAndTrailingCommas(oldCfg.readText(Charsets.UTF_8)))
                val newObj = JSONObject(stripJsonCommentsAndTrailingCommas(dstCfg.readText(Charsets.UTF_8)))
                mergeJsonPreservingExisting(newObj, oldObj).toString(2).replace("\\/", "/") + "\n"
            }.getOrNull()
            if (mergedText != null) {
                dstCfg.parentFile?.mkdirs()
                dstCfg.writeText(mergedText, Charsets.UTF_8)
                return
            }
        }
        copyDirOrFilePreserving(oldCfg, dstCfg)
    }

    private fun resolveEntryWorkingDir(containerDir: File, effectiveRoot: File, appName: String): File {
        return findNodeEntryScript(effectiveRoot)?.parentFile
            ?: findDotnetEntryAssembly(containerDir)?.second
            ?: findDotnetEntryAssembly(effectiveRoot)?.second
            ?: findGoBinaryEntry(effectiveRoot, appName)?.parentFile
            ?: effectiveRoot
    }

    private fun preserveAppStateOnUpdate(
        oldTargetDir: File,
        stagingDir: File,
        appName: String,
        customPreservePaths: List<String>
    ) {
        if (!oldTargetDir.exists()) return
        val oldRoot = resolveEffectiveAppRoot(oldTargetDir)
        val newRoot = resolveEffectiveAppRoot(stagingDir)
        val oldEntryDir = resolveEntryWorkingDir(oldTargetDir, oldRoot, appName)
        val newEntryDir = resolveEntryWorkingDir(stagingDir, newRoot, appName)
        val oldSearchRoots = listOf(oldEntryDir, oldRoot, oldTargetDir).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        val newDestRoots = listOf(newEntryDir, newRoot).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }

        // 1. Preservar y hacer merge de archivos .env (los secretos existentes del usuario tienen prioridad)
        for (envName in listOf(".env", ".env.production", ".env.local")) {
            val chosenOldEnv = oldSearchRoots
                .map { File(it, envName) }
                .firstOrNull { it.exists() && it.isFile && !Files.isSymbolicLink(it.toPath()) }
                ?: continue

            val baseNewEnv = newDestRoots
                .map { File(it, envName) }
                .firstOrNull { it.exists() && it.isFile }

            val merged = LinkedHashMap<String, String>()
            if (baseNewEnv != null) {
                merged.putAll(readSimpleEnvMap(baseNewEnv))
            }
            merged.putAll(readSimpleEnvMap(chosenOldEnv))

            for (destDir in newDestRoots) {
                val targetEnv = File(destDir, envName)
                if (merged.isNotEmpty()) {
                    val content = merged.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n"
                    targetEnv.parentFile?.mkdirs()
                    targetEnv.writeText(content, Charsets.UTF_8)
                } else {
                    copyDirOrFilePreserving(chosenOldEnv, targetEnv)
                }
            }
        }

        // 2. Preservar appsettings*.json (.NET) y archivos de configuración comunes (config.json/yaml/toml)
        val configFileNames = linkedSetOf(
            "appsettings.json",
            "appsettings.Production.json",
            "config.json",
            "config.yaml",
            "config.yml",
            "config.toml"
        )
        for (searchDir in oldSearchRoots) {
            searchDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("appsettings.", ignoreCase = true) && f.name.endsWith(".json", ignoreCase = true)) {
                    configFileNames.add(f.name)
                }
            }
        }
        for (cfgName in configFileNames) {
            val oldCfg = oldSearchRoots
                .map { File(it, cfgName) }
                .firstOrNull { it.exists() && it.isFile && !Files.isSymbolicLink(it.toPath()) }
                ?: continue
            copyOrMergeJsonConfigPreservingUser(oldCfg, File(newEntryDir, cfgName))
            if (newRoot.canonicalPath != newEntryDir.canonicalPath && File(newRoot, cfgName).exists()) {
                copyOrMergeJsonConfigPreservingUser(oldCfg, File(newRoot, cfgName))
            }
        }

        // 3. Preservar carpetas persistentes estándar + personalizadas (data, storage, uploads, media, etc.)
        val dirTargets = linkedSetOf(
            "data",
            "storage",
            "uploads",
            "public/uploads",
            "wwwroot/uploads",
            "media",
            "cache",
            "logs",
            "config"
        )
        for (rawCustom in customPreservePaths) {
            val clean = rawCustom.replace('\\', '/').trim().trimStart('/').trimEnd('/')
            if (clean.isNotEmpty() && !clean.contains("..") && !clean.contains("*")) {
                dirTargets.add(clean)
            }
        }

        for (rel in dirTargets) {
            var copied = false
            for (srcBase in oldSearchRoots) {
                val src = SecurityUtils.safeResolveWithin(srcBase, rel)?.takeIf { it.exists() } ?: continue
                val dstBase = if (srcBase.canonicalPath == oldEntryDir.canonicalPath) newEntryDir else newRoot
                val dst = SecurityUtils.safeResolveWithin(dstBase, rel) ?: continue
                copyDirOrFilePreserving(src, dst)
                copied = true
                break
            }
            if (!copied) {
                val fallbackSrc = SecurityUtils.safeResolveWithin(oldTargetDir, rel)?.takeIf { it.exists() }
                val fallbackDst = SecurityUtils.safeResolveWithin(newEntryDir, rel)
                if (fallbackSrc != null && fallbackDst != null) {
                    copyDirOrFilePreserving(fallbackSrc, fallbackDst)
                }
            }
        }

        // 4. Preservar bases de datos SQLite (*.db, *.sqlite, *.sqlite3, *.db-wal, *.db-shm)
        for (scanBase in listOf(oldEntryDir, oldRoot, oldTargetDir).distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }) {
            val targetBase = if (scanBase.canonicalPath == oldEntryDir.canonicalPath) newEntryDir else newRoot
            runCatching {
                scanBase.walkTopDown()
                    .maxDepth(5)
                    .onEnter { dir ->
                        !Files.isSymbolicLink(dir.toPath()) &&
                            dir.name != "node_modules" && dir.name != ".git" && dir.name != "__MACOSX"
                    }
                    .filter { f ->
                        !Files.isSymbolicLink(f.toPath()) && f.isFile &&
                            DEFAULT_PERSIST_EXTENSIONS.any { ext -> f.name.lowercase().endsWith(ext) }
                    }
                    .forEach { dbFile ->
                        val rel = dbFile.relativeTo(scanBase).path.replace('\\', '/')
                        val dst = SecurityUtils.safeResolveWithin(targetBase, rel)
                        if (dst != null && !dst.exists()) {
                            copyDirOrFilePreserving(dbFile, dst)
                        }
                    }
            }
        }

        appendAppLog(appName, "[CPS-Deploy] 🛡️ Estado persistente (.env, appsettings/config, data/, uploads/, media/, SQLite) preservado en staging.")
    }

    private fun downloadGithubArchiveZip(repoUrl: String, branch: String, destFile: File): Boolean {
        val m = Regex("^https://github\\.com/([a-zA-Z0-9._-]+)/([a-zA-Z0-9._-]+?)(?:\\.git)?/?$").find(repoUrl)
            ?: return false
        val owner = m.groupValues[1]
        val repo = m.groupValues[2]
        val archiveUrl = "https://github.com/$owner/$repo/archive/refs/heads/$branch.zip"
        val conn = (URL(archiveUrl).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 45_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "CajitaPaaS-Deploy/1.0")
        }
        return try {
            if (conn.responseCode !in 200..299) return false
            BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                FileOutputStream(destFile).use { output ->
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        total += r
                        if (total > 120L * 1024L * 1024L) {
                            throw SecurityException("Repositorio supera el tamaño máximo permitido (120 MB).")
                        }
                        output.write(buf, 0, r)
                    }
                    output.flush()
                }
            }
            true
        } finally {
            conn.disconnect()
        }
    }

    private fun moveDirectoryReplacing(src: File, dst: File): Boolean {
        if (dst.exists() || Files.isSymbolicLink(dst.toPath())) deleteDirectorySafely(dst)
        if (src.renameTo(dst)) return true
        return runCatching {
            copyDirOrFilePreserving(src, dst)
            deleteDirectorySafely(src)
            true
        }.getOrDefault(false)
    }

    private fun deployAppAtomically(
        appName: String,
        appRole: String,
        routePath: String,
        dbName: String,
        deployMode: String,
        preservePathsRaw: String,
        uploadedMultipartFile: File?,
        isGitDeploy: Boolean,
        gitRepoUrl: String,
        gitBranch: String
    ): Pair<Int, JSONObject> {
        synchronized(deployLocks.getOrPut(appName) { Any() }) {
        val projectsObj = loadSavedProjects()
        val existing = projectsObj.optJSONObject(appName)
        val previousConfigSnapshot = existing?.let { JSONObject(it.toString()) }

        // Asignar un puerto libre exclusivo para esta app (3001, 3003, 3005...)
        val usedPorts = mutableSetOf<Int>()
        val k = projectsObj.keys()
        while (k.hasNext()) {
            val key = k.next()
            if (key != appName) {
                usedPorts.add(projectsObj.optJSONObject(key)?.optInt("activePort", 0) ?: 0)
            }
        }
        var candidatePort = existing?.optInt("activePort", 3001) ?: 3001
        while (usedPorts.contains(candidatePort)) {
            candidatePort += 2
        }

        val nextColor = if (existing?.optString("activeColor") == "blue") "green" else "blue"
        val appTargetDir = File(deployedAppsBaseDir, appName)
        val ts = System.currentTimeMillis()
        val stagingDir = File(deployedAppsBaseDir, ".staging_${appName}_$ts")
        val backupDir = File(deployedAppsBaseDir, ".backup_${appName}_$ts")

        var filesExtracted = 0
        try {
            if (isGitDeploy) {
                if (!Regex("^https://[a-zA-Z0-9._/-]+\\.git$").matches(gitRepoUrl)) {
                    return 400 to JSONObject().put("error", "URL de repositorio Git HTTPS inválida (debe terminar en .git).")
                }
                val tempGitZip = File(context.cacheDir, "git_dl_${appName}_$ts.zip")
                try {
                    val downloaded = runCatching {
                        downloadGithubArchiveZip(gitRepoUrl, gitBranch, tempGitZip)
                    }.getOrElse { err ->
                        return 422 to JSONObject()
                            .put("status", "rollback")
                            .put("rolledBack", existing != null)
                            .put("error", err.message ?: "Error descargando repositorio Git.")
                    }
                    if (downloaded && tempGitZip.exists() && tempGitZip.length() > 4L) {
                        filesExtracted = extractZipFromMultipartFile(tempGitZip, stagingDir)
                    } else if (existing != null) {
                        return 422 to JSONObject()
                            .put("status", "rollback")
                            .put("rolledBack", true)
                            .put("error", "No se pudo descargar la rama '$gitBranch' de $gitRepoUrl. Tu versión anterior sigue online.")
                    }
                } finally {
                    runCatching { tempGitZip.delete() }
                }
            } else if (uploadedMultipartFile != null && uploadedMultipartFile.exists()) {
                filesExtracted = try {
                    extractZipFromMultipartFile(uploadedMultipartFile, stagingDir)
                } catch (sec: SecurityException) {
                    deleteDirectorySafely(stagingDir)
                    val msg = sec.message ?: "Paquete .ZIP rechazado por validación de seguridad."
                    return 400 to JSONObject()
                        .put("status", "rejected")
                        .put("rolledBack", existing != null)
                        .put("error", msg)
                        .put("logs", "[CPS-Security] ❌ $msg")
                } catch (e: Exception) {
                    deleteDirectorySafely(stagingDir)
                    val msg = "Error descomprimiendo paquete .ZIP: ${e.message}"
                    return 400 to JSONObject()
                        .put("status", "error")
                        .put("rolledBack", existing != null)
                        .put("error", msg)
                        .put("logs", "[CPS-Zip] ❌ $msg\n${e.javaClass.name}: ${e.message}")
                }

                if (filesExtracted == 0) {
                    deleteDirectorySafely(stagingDir)
                    val msg = "El archivo .ZIP no contiene archivos válidos o está dañado. La app actual sigue intacta."
                    return 400 to JSONObject()
                        .put("status", "error")
                        .put("rolledBack", existing != null)
                        .put("error", msg)
                        .put("logs", "[CPS-Zip] ❌ $msg (0 archivos extraídos)")
                }
            }

            if (!stagingDir.exists() || (stagingDir.listFiles()?.size ?: 0) == 0) {
                if (existing != null) {
                    deleteDirectorySafely(stagingDir)
                    return 400 to JSONObject()
                        .put("status", "error")
                        .put("rolledBack", true)
                        .put("error", "No se recibió código nuevo para actualizar '$appName'.")
                }
                stagingDir.mkdirs()
                File(stagingDir, "index.html").writeText(
                    """
                    <!DOCTYPE html>
                    <html lang="es">
                    <head><meta charset="UTF-8"><title>$appName · CajitaPaaS</title></head>
                    <body style="background:#0d131a;color:#f5f9fc;font-family:sans-serif;text-align:center;padding:3rem;">
                      <h1 style="color:#00e5a3;">🚀 $appName está Online</h1>
                      <p>Desplegado con éxito en CajitaPaaS (Puerto :$candidatePort · Ruta: $routePath)</p>
                    </body>
                    </html>
                    """.trimIndent()
                )
            }

            val savedPreserveRaw = existing?.optString("preservePaths", "") ?: ""
            val combinedPreserveRaw = if (preservePathsRaw.isNotEmpty()) preservePathsRaw else savedPreserveRaw
            val preserveList = combinedPreserveRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }

            // Preservar .env, appsettings y carpetas persistentes antes de hacer el swap atómico
            if (deployMode == "update" && appTargetDir.exists()) {
                preserveAppStateOnUpdate(appTargetDir, stagingDir, appName, preserveList)
            }

            // Validar entrypoint en staging ANTES de detener la app en producción si ya existía una versión previa
            val stagedEffectiveRoot = resolveEffectiveAppRoot(stagingDir)
            val stagedIsNode = findNodeEntryScript(stagedEffectiveRoot) != null
            val stagedIsDotnet = !stagedIsNode && (findDotnetEntryAssembly(stagingDir) != null || findDotnetEntryAssembly(stagedEffectiveRoot) != null)
            val stagedIsGo = !stagedIsNode && !stagedIsDotnet && findGoBinaryEntry(stagedEffectiveRoot, appName) != null
            val stagedIsBackendRuntime = stagedIsNode || stagedIsDotnet || stagedIsGo

            val prevRole = existing?.optString("appRole", "") ?: ""
            val effectiveAppRole = if (
                deployMode == "update" &&
                existing != null &&
                appRole == "frontend" &&
                prevRole in setOf("backend", "fullstack") &&
                stagedIsBackendRuntime
            ) {
                prevRole
            } else {
                appRole
            }

            if (effectiveAppRole == "backend" && !stagedIsBackendRuntime && existing != null) {
                val foundFiles = stagedEffectiveRoot.listFiles()?.take(15)?.joinToString(", ") { it.name } ?: "(vacío)"
                val extraHint = when {
                    hasUnpublishedDotnetSource(stagedEffectiveRoot) ->
                        "Se detectó código fuente .NET (*.csproj/*.sln) sin publicar. Ejecutá 'dotnet publish -c Release -o ./publish' antes de comprimir."
                    File(stagedEffectiveRoot, "go.mod").exists() ->
                        "Se detectó código fuente Go sin binario compilado linux/arm64."
                    else ->
                        "No se encontró entrypoint válido (server.js/index.js/package.json, *.runtimeconfig.json+*.dll o binario ELF linux/arm64)."
                }
                deleteDirectorySafely(stagingDir)
                val errMsg = "El nuevo paquete para '$appName' no contiene un entrypoint ejecutable válido (Node/Go/.NET). Rollback preventivo: versión anterior intacta."
                val detailLog = "[CPS-Rollback] 🛡️ $errMsg\n[CPS-Diagnóstico] $extraHint\n[CPS-Archivos en raíz] $foundFiles"
                appendAppLog(appName, detailLog)
                return 422 to JSONObject()
                    .put("status", "rollback")
                    .put("rolledBack", true)
                    .put("error", errMsg)
                    .put("logs", detailLog)
            }

            // Detener ordenadamente el servicio anterior esperando liberación real de puertos sin tocar symlinks compartidos
            if (appTargetDir.exists()) {
                stopDedicatedAppServer(appName, waitPortReleasePort = candidatePort)
                if (!moveDirectoryReplacing(appTargetDir, backupDir)) {
                    deleteDirectorySafely(stagingDir)
                    startDedicatedAppServer(appName, candidatePort)
                    return 500 to JSONObject().put("error", "No se pudo respaldar la versión anterior en disco.")
                }
            }

            if (!moveDirectoryReplacing(stagingDir, appTargetDir)) {
                if (backupDir.exists()) {
                    moveDirectoryReplacing(backupDir, appTargetDir)
                    startDedicatedAppServer(appName, candidatePort)
                }
                return 500 to JSONObject().put("error", "Error moviendo staging a producción.")
            }

            if (dbName.isNotEmpty()) {
                syncDbNameToAppEnvFile(appName, dbName)
            }
            val envVarsFromZip = readEnvMapFromAppName(appName)
            val envDetectedDb = envVarsFromZip["DB_NAME"]?.takeIf { it.isNotBlank() }
                ?: envVarsFromZip["DB_DATABASE"]?.takeIf { it.isNotBlank() }
                ?: envVarsFromZip["DATABASE"]?.takeIf { it.isNotBlank() }

            val lanIp = getDeviceLanIp()
            val cleanRoute = extractPrimaryRoutePrefix(routePath, "/")
            val primaryUrl = if (effectiveAppRole == "frontend" || effectiveAppRole == "fullstack") {
                "http://$lanIp:$GATEWAY_PORT$cleanRoute"
            } else {
                "http://$lanIp:$candidatePort"
            }

            val slotInfo = JSONObject()
                .put("appRole", effectiveAppRole)
                .put("routePath", routePath)
                .put("activeColor", nextColor)
                .put("activePort", candidatePort)
                .put("filesExtracted", filesExtracted)
                .put("appUrl", primaryUrl)
                .put("directPortUrl", "http://$lanIp:$candidatePort")
                .put("gatewayUrl", "http://$lanIp:$GATEWAY_PORT$cleanRoute")
                .put("pid", 4200 + (projectsObj.length() * 17))
                .put("memoryMb", if (effectiveAppRole == "frontend") 38 else 54)
                .put("preservePaths", combinedPreserveRaw)

            for (resKey in listOf("maxRamMb", "cpuCoresLimit", "cpuPriorityNice", "workerThreads", "maxDiskMb")) {
                if (existing?.has(resKey) == true) {
                    slotInfo.put(resKey, existing.optInt(resKey))
                }
            }
            if (existing?.has("analyticsEnabled") == true) {
                slotInfo.put("analyticsEnabled", existing.optBoolean("analyticsEnabled"))
            } else {
                slotInfo.put("analyticsEnabled", effectiveAppRole == "frontend" || effectiveAppRole == "fullstack")
            }
            if (existing?.has("lanOnly") == true) {
                slotInfo.put("lanOnly", existing.optBoolean("lanOnly", false))
            }

            val prevSavedDb = existing?.optString("dbName")?.takeIf { it.isNotBlank() }
            val effectiveAppDb = when {
                dbName.isNotEmpty() -> dbName
                deployMode == "update" && !prevSavedDb.isNullOrBlank() -> prevSavedDb
                !envDetectedDb.isNullOrBlank() -> envDetectedDb
                else -> prevSavedDb ?: ""
            }
            if (effectiveAppDb.isNotEmpty()) {
                slotInfo.put("dbName", effectiveAppDb)
            }

            projectsObj.put(appName, slotInfo)
            saveProjects(projectsObj)

            val depReport = inspectAppDependencies(appName)
            val missingArr = depReport.optJSONArray("missing") ?: JSONArray()
            if (missingArr.length() > 0) {
                val missingNames = (0 until missingArr.length()).mapNotNull {
                    missingArr.optJSONObject(it)?.optString("name")
                }
                appendAppLog(
                    appName,
                    "[CPS-Dependencies] ⚠️ Se detectaron ${missingNames.size} dependencias pendientes de autorización: ${missingNames.joinToString(", ")}"
                )
            }

            val deployStartMarker = "[CPS-Deploy] 🚀 Iniciando prueba de arranque para '$appName' (:$candidatePort -> interno :${candidatePort + 10000})..."
            appendAppLog(appName, deployStartMarker)
            startDedicatedAppServer(appName, candidatePort)

            // Healthcheck de arranque y Rollback automático si la nueva versión falla al iniciar
            if (stagedIsBackendRuntime && missingArr.length() == 0 && backupDir.exists()) {
                val internalPort = candidatePort + 10000
                var healthy = false
                var failedEarly = false
                val maxSteps = if (stagedIsDotnet) 100 else 64 // 25s para JIT .NET 10 ARM64, 16s para Node/Go
                for (step in 0 until maxSteps) {
                    if (isLocalPortOpen(internalPort, 150)) {
                        healthy = true
                        failedEarly = false
                        break
                    }
                    val wd = appWatchdogState[appName] ?: ""
                    if (wd in setOf("error_start", "crash_loop", "incompatible_arch", "missing_publish", "no_runtime")) {
                        failedEarly = true
                        break
                    }
                    val proc = appProcesses[appName]
                    if (!isWatchdogEnabled() && step > 12 && proc != null && !proc.isAlive && !isLocalPortOpen(internalPort, 80)) {
                        failedEarly = true
                        break
                    }
                    Thread.sleep(250)
                }

                if (!healthy || failedEarly) {
                    val failureLog = run {
                        val deque = appLogLines[appName]
                        val allLines = if (deque != null) synchronized(deque) { deque.toList() } else emptyList()
                        val markerIdx = allLines.indexOfLast { it.contains("Iniciando prueba de arranque para '$appName'") }
                        val relevant = if (markerIdx >= 0) allLines.drop(markerIdx) else allLines.takeLast(40)
                        relevant.joinToString("\n").ifBlank {
                            appNodeLogs[appName] ?: "El proceso no abrió el puerto interno :$internalPort dentro del tiempo límite."
                        }
                    }
                    val shortReason = failureLog.lines().lastOrNull {
                        it.contains("Error", ignoreCase = true) ||
                            it.contains("Exception", ignoreCase = true) ||
                            it.contains("❌") ||
                            it.contains("Cannot find module", ignoreCase = true) ||
                            it.contains("código", ignoreCase = true)
                    } ?: "El proceso no abrió el puerto interno :$internalPort dentro del tiempo límite."

                    appendAppLog(appName, "[CPS-Rollback] ❌ La nueva versión falló al iniciar. Ejecutando rollback automático...")
                    stopDedicatedAppServer(appName, waitPortReleasePort = candidatePort)
                    deleteDirectorySafely(appTargetDir)
                    moveDirectoryReplacing(backupDir, appTargetDir)

                    if (previousConfigSnapshot != null) {
                        val restoredProjects = loadSavedProjects()
                        restoredProjects.put(appName, previousConfigSnapshot)
                        saveProjects(restoredProjects)
                        startDedicatedAppServer(appName, previousConfigSnapshot.optInt("activePort", candidatePort))
                    } else {
                        startDedicatedAppServer(appName, candidatePort)
                    }
                    appendAppLog(appName, "[CPS-Rollback] 🛡️ Rollback completado. Versión anterior restaurada y online.")
                    return 422 to JSONObject()
                        .put("status", "rollback")
                        .put("rolledBack", true)
                        .put("code", "HEALTHCHECK_ROLLBACK")
                        .put("error", "Fallo al iniciar '$appName': $shortReason")
                        .put("logs", failureLog)
                        .put("message", "La nueva versión falló al arrancar; se restauró la versión anterior automáticamente.")
                }
            }

            runCatching { deleteDirectorySafely(backupDir) }

            val deployPayload = JSONObject(slotInfo.toString())
                .put("appName", appName)
                .put("deployMode", deployMode)
                .put("preservedData", deployMode == "update" && previousConfigSnapshot != null)
                .put("missingDependencies", missingArr)
                .put("dependencyReport", depReport)

            return 200 to JSONObject()
                .put("status", "success")
                .put(
                    "message",
                    if (deployMode == "update" && previousConfigSnapshot != null)
                        "¡App actualizada in-place conservando datos y .env!"
                    else "¡Sistema desplegado con éxito!"
                )
                .put("deployment", deployPayload)
        } finally {
            runCatching { if (stagingDir.exists()) deleteDirectorySafely(stagingDir) }
        }
        }
    }

    private fun exportSystemBackupZip(): File {
        val backupsDir = File(context.cacheDir, "backups").apply { mkdirs() }
        val backupFile = File(backupsDir, "cajitapaas-backup-${System.currentTimeMillis()}.zip")
        val projectsObj = loadSavedProjects()

        ZipOutputStream(FileOutputStream(backupFile)).use { zos ->
            val manifest = JSONObject()
                .put("format", "cajitapaas-backup-v1")
                .put("exportedAt", System.currentTimeMillis())
                .put("versionCode", com.cajitapaas.BuildConfig.VERSION_CODE)
                .put("versionName", com.cajitapaas.BuildConfig.VERSION_NAME)
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("projects.json"))
            zos.write(projectsObj.toString(2).toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            // Exportar código + datos de todas las apps desplegadas (omitiendo symlinks / node_modules / staging)
            val appDirs = deployedAppsBaseDir.listFiles() ?: emptyArray()
            for (appDir in appDirs) {
                if (!appDir.isDirectory || appDir.name.startsWith(".")) continue
                if (!SecurityUtils.isValidAppName(appDir.name)) continue
                appDir.walkTopDown()
                    .onEnter { sub ->
                        !Files.isSymbolicLink(sub.toPath()) &&
                            sub.name != "node_modules" && sub.name != ".git"
                    }
                    .filter { f -> !Files.isSymbolicLink(f.toPath()) && f.isFile }
                    .forEach { file ->
                        val rel = file.relativeTo(deployedAppsBaseDir).path.replace('\\', '/')
                        zos.putNextEntry(ZipEntry("apps/$rel"))
                        FileInputStream(file).use { fis -> fis.copyTo(zos, 32 * 1024) }
                        zos.closeEntry()
                    }
            }

            // Exportar dumps SQL de todas las bases de datos de usuario en MariaDB
            val userDbs = dbEngine.listUserDatabases()
            for (dbName in userDbs) {
                runCatching {
                    val dump = dbEngine.exportDatabaseSql(dbName)
                    val sqlText = dump.optString("sql", "")
                    if (sqlText.isNotBlank()) {
                        zos.putNextEntry(ZipEntry("databases/$dbName.sql"))
                        zos.write(sqlText.toByteArray(Charsets.UTF_8))
                        zos.closeEntry()
                    }
                }
            }
        }
        return backupFile
    }

    private fun importSystemBackupZip(multipartFile: File): JSONObject {
        val tempExtractDir = File(context.cacheDir, "restore_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val count = extractZipFromMultipartFile(multipartFile, tempExtractDir)
            if (count == 0) {
                throw IllegalArgumentException("El archivo de backup está vacío o no es un .ZIP válido.")
            }

            var restoredApps = 0
            var restoredDbs = 0

            val projectsFile = File(tempExtractDir, "projects.json")
            if (projectsFile.exists() && projectsFile.isFile) {
                val restoredProjects = JSONObject(projectsFile.readText(Charsets.UTF_8))
                val merged = loadSavedProjects()
                val keys = restoredProjects.keys()
                while (keys.hasNext()) {
                    val appName = keys.next()
                    if (!SecurityUtils.isValidAppName(appName)) continue
                    val info = restoredProjects.optJSONObject(appName) ?: continue
                    merged.put(appName, info)
                }
                saveProjects(merged)
            }

            val appsBackupDir = File(tempExtractDir, "apps")
            if (appsBackupDir.exists() && appsBackupDir.isDirectory) {
                val appFolders = appsBackupDir.listFiles() ?: emptyArray()
                for (srcAppDir in appFolders) {
                    if (!srcAppDir.isDirectory || !SecurityUtils.isValidAppName(srcAppDir.name)) continue
                    val appName = srcAppDir.name
                    stopDedicatedAppServer(appName)
                    val destAppDir = File(deployedAppsBaseDir, appName)
                    copyDirOrFilePreserving(srcAppDir, destAppDir)
                    restoredApps++
                }
            }

            val dbsBackupDir = File(tempExtractDir, "databases")
            if (dbsBackupDir.exists() && dbsBackupDir.isDirectory) {
                val sqlFiles = dbsBackupDir.listFiles() ?: emptyArray()
                for (sqlFile in sqlFiles) {
                    if (!sqlFile.isFile || !sqlFile.name.endsWith(".sql", ignoreCase = true)) continue
                    val dbName = sqlFile.name.removeSuffix(".sql")
                    if (runCatching { SecurityUtils.requireValidSqlIdentifier(dbName) }.isFailure) continue
                    val sqlContent = sqlFile.readText(Charsets.UTF_8)
                    if (sqlContent.isNotBlank()) {
                        dbEngine.importDatabaseSql(dbName, sqlContent)
                        restoredDbs++
                    }
                }
            }

            restoreRunningAppServers()
            return JSONObject()
                .put("status", "success")
                .put("restoredApps", restoredApps)
                .put("restoredDatabases", restoredDbs)
                .put("message", "Backup restaurado: $restoredApps app(s) y $restoredDbs base(s) de datos.")
        } finally {
            runCatching { tempExtractDir.deleteRecursively() }
        }
    }

    private fun sendBinaryFileDownload(
        out: OutputStream,
        file: File,
        downloadName: String,
        mimeType: String,
        headers: Map<String, String>
    ) {
        val safeFilename = downloadName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $mimeType\r\n")
            append("Content-Length: ${file.length()}\r\n")
            append("Content-Disposition: attachment; filename=\"$safeFilename\"\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Cache-Control: no-store\r\n")
            append("Vary: Origin\r\n")
            val allowedOrigin = resolveAllowedControlPlaneOrigin(headers["origin"], headers["host"])
            if (allowedOrigin != null) {
                append("Access-Control-Allow-Origin: $allowedOrigin\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))
        FileInputStream(file).use { fis ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val r = fis.read(buf)
                if (r <= 0) break
                out.write(buf, 0, r)
            }
        }
        out.flush()
    }

    private fun buildTunnelStatusJson(): JSONObject {
        val lanIp = getDeviceLanIp()
        val lanAdminAddress = "http://$lanIp:$port"
        val lanGatewayAddress = "http://$lanIp:$GATEWAY_PORT"
        val enabled = prefs.getBoolean("tunnel_enabled", true)
        val mode = prefs.getString("tunnel_mode", "quick") ?: "quick"
        val savedToken = prefs.getString("tunnel_token", "")?.trim().orEmpty()
        val savedDomain = prefs.getString("tunnel_custom_domain", "")?.trim().orEmpty()
        val protocol = prefs.getString("tunnel_protocol", "http2") ?: "http2"
        val pub = publicTunnelUrl

        val effectiveStatus = if (!enabled) "disabled" else tunnelStatus
        val displayPublicUrl = when {
            !enabled -> "Túnel apagado (Modo Solo Red Local Wi-Fi)"
            pub != null -> pub
            mode == "token" && savedDomain.isNotEmpty() -> "https://$savedDomain"
            mode == "token" -> "Túnel Token activo (configurado en Cloudflare Zero Trust)"
            else -> "Conectando túnel Cloudflare... (Usá $lanGatewayAddress en tu Wi-Fi)"
        }

        val logsText = synchronized(tunnelLogLines) {
            tunnelLogLines.joinToString("\n")
        }

        val tokenPreview = if (savedToken.length > 8) "••••${savedToken.takeLast(6)}" else if (savedToken.isNotEmpty()) "••••••" else ""

        return JSONObject()
            .put("enabled", enabled)
            .put("mode", mode)
            .put("protocol", protocol)
            .put("status", effectiveStatus)
            .put("publicUrl", displayPublicUrl)
            .put("adminUrl", if (enabled && pub != null) "$pub/_control/" else lanAdminAddress)
            .put("customDomain", savedDomain)
            .put("hasToken", savedToken.isNotEmpty())
            .put("tokenPreview", tokenPreview)
            .put("lanIp", lanIp)
            .put("lanPort", port)
            .put("gatewayPort", GATEWAY_PORT)
            .put("lanUrl", lanGatewayAddress)
            .put("lanAdminUrl", lanAdminAddress)
            .put("lastError", tunnelLastError ?: JSONObject.NULL)
            .put("logs", logsText)
    }

    private fun loadSavedProjects(): JSONObject {
        val raw = prefs.getString(PREF_PROJECTS_KEY, null) ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject()
    }

    private fun saveProjects(projects: JSONObject) {
        prefs.edit().putString(PREF_PROJECTS_KEY, projects.toString()).apply()
    }

    private fun sanitizeSlug(raw: String): String {
        return raw.trim().lowercase().replace(Regex("[^a-z0-9-]"), "-").trim('-').ifEmpty { "mi-app" }
    }

    private fun extractMultipartField(rawMultipart: String, fieldName: String): String? {
        val marker = "name=\"$fieldName\""
        val idx = rawMultipart.indexOf(marker)
        if (idx == -1) return null
        val afterHeader = rawMultipart.indexOf("\r\n\r\n", idx)
        if (afterHeader == -1) return null
        val start = afterHeader + 4
        val end = rawMultipart.indexOf("\r\n--", start)
        if (end == -1) return null
        return rawMultipart.substring(start, end).trim()
    }

    private fun buildBridgeJson(): JSONObject {
        return JSONObject()
            .put("enabled", dbEngine.isBridgeEnabled)
            .put("mode", dbEngine.bridgeMode)
            .put("engine", "MariaDB Alpine ARM64 (InnoDB)")
            .put("daemonHealthy", dbEngine.isDaemonHealthy())
            .put("host", getDeviceLanIp())
            .put("port", EmbeddedDatabaseEngine.STANDARD_PORT)
            .put("altPort", EmbeddedDatabaseEngine.BRIDGE_PORT)
            .put("database", EmbeddedDatabaseEngine.DEFAULT_DB_NAME)
            .put("user", dbEngine.getDbUser())
            .put("password", dbEngine.getDbPassword())
            .put("allowedIp", dbEngine.allowedIp ?: "Cualquier PC de tu red Wi-Fi")
            .put("remainingSeconds", 900)
            .put("activeConnections", dbEngine.getActiveConnectionsCount())
    }

    private fun buildFailoverJson(): JSONObject {
        val mgr = failoverManager
        val enabled = mgr?.isEnabled() ?: prefs.getBoolean("network_failover_enabled", false)
        val pollMinutes = mgr?.getPollIntervalMinutes() ?: prefs.getInt("network_failover_poll_minutes", 10)
        val stateName = mgr?.currentState?.name ?: if (enabled) "NORMAL_WIFI_STA" else "DISABLED"
        val wifiConnected = mgr?.isWifiCurrentlyConnected() ?: true

        return JSONObject()
            .put("enabled", enabled)
            .put("pollIntervalMinutes", pollMinutes)
            .put("reconnectWindowSeconds", 30)
            .put("state", stateName)
            .put("wifiConnected", wifiConnected)
    }

    private fun resolveMimeType(fileName: String): String {
        val lower = fileName.lowercase()
        return when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html; charset=utf-8"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript; charset=utf-8"
            lower.endsWith(".css") -> "text/css; charset=utf-8"
            lower.endsWith(".json") -> "application/json; charset=utf-8"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".ico") -> "image/x-icon"
            lower.endsWith(".woff2") -> "font/woff2"
            lower.endsWith(".woff") -> "font/woff"
            lower.endsWith(".ttf") -> "font/ttf"
            else -> "application/octet-stream"
        }
    }

    private fun serveStaticAsset(rawPath: String, out: OutputStream) {
        val normalized = rawPath.replace('\\', '/').trimStart('/')
        if (normalized.contains("..") || normalized.any { it.code < 32 }) {
            val forbidden = "403 Forbidden".toByteArray()
            out.write("HTTP/1.1 403 Forbidden\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nContent-Length: ${forbidden.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(forbidden)
            out.flush()
            return
        }
        val cleanPath = if (normalized.isEmpty()) "public/index.html" else "public/$normalized"
        try {
            val bytes = context.assets.open(cleanPath).use { it.readBytes() }
            val mime = resolveMimeType(cleanPath)
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: $mime\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("X-Content-Type-Options: nosniff\r\n")
                append("X-Frame-Options: DENY\r\n")
                append("Referrer-Policy: no-referrer\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(header.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        } catch (e: Exception) {
            val notFound = "404 Not Found".toByteArray()
            out.write("HTTP/1.1 404 Not Found\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\nContent-Length: ${notFound.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(notFound)
            out.flush()
        }
    }

    private fun sendJson(
        out: OutputStream,
        status: Int,
        json: String,
        headers: Map<String, String> = emptyMap(),
        isControlPlane: Boolean = true,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val statusText = when (status) {
            200 -> "OK"
            201 -> "Created"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            422 -> "Unprocessable Entity"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val header = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Cache-Control: no-store\r\n")
            append("Pragma: no-cache\r\n")
            if (isControlPlane) {
                append("X-Frame-Options: DENY\r\n")
                append("Referrer-Policy: no-referrer\r\n")
                append("Vary: Origin\r\n")
                val allowedOrigin = resolveAllowedControlPlaneOrigin(headers["origin"], headers["host"])
                if (allowedOrigin != null) {
                    append("Access-Control-Allow-Origin: $allowedOrigin\r\n")
                }
                if (status == 401) {
                    append("WWW-Authenticate: Bearer realm=\"CajitaPaaS\"\r\n")
                }
            } else {
                append("Access-Control-Allow-Origin: *\r\n")
            }
            for ((k, v) in extraHeaders) {
                append("$k: $v\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun sha256(input: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun getDeviceLanIp(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()

            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("dummy") || name.startsWith("tun") || name.startsWith("p2p")) {
                    continue
                }

                for (addr in nif.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val priority = when {
                            (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) && ip.startsWith("192.168.") -> 100
                            name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan") -> 90
                            ip.startsWith("192.168.") -> 80
                            addr.isSiteLocalAddress -> 70
                            else -> 50
                        }
                        candidates.add(priority to ip)
                    }
                }
            }

            candidates.maxByOrNull { it.first }?.second ?: "127.0.0.1"
        } catch (e: Exception) {
            "127.0.0.1"
        }
    }

    // ========================================================================
    // GESTIÓN DE ARCHIVOS .ENV Y APPSETTINGS.JSON (.NET) EN CALIENTE POR APP
    // ========================================================================

    private fun findExistingEnvFile(appRoot: File, appName: String = ""): File? {
        val entryDir = findNodeEntryScript(appRoot)?.parentFile
            ?: findDotnetEntryAssembly(appRoot)?.second
            ?: findGoBinaryEntry(appRoot, appName.ifEmpty { appRoot.name })?.parentFile
            ?: appRoot
        val candidates = listOf(
            File(appRoot, ".env"),
            File(entryDir, ".env"),
            File(appRoot, ".env.production"),
            File(entryDir, ".env.production"),
            File(appRoot, ".env.local"),
            File(appRoot, ".env.example")
        )
        return candidates.firstOrNull { it.exists() && it.isFile }
    }

    private fun findAppSettingsFile(appRoot: File): File? {
        val dotnetContentRoot = findDotnetEntryAssembly(appRoot)?.second
        val candidates = listOfNotNull(
            dotnetContentRoot?.let { File(it, "appsettings.json") },
            File(appRoot, "appsettings.json"),
            dotnetContentRoot?.let { File(it, "appsettings.Production.json") },
            File(appRoot, "appsettings.Production.json")
        )
        return candidates.firstOrNull { it.exists() && it.isFile }
    }

    /**
     * Elimina comentarios `//` y `/* ... */` y comas finales sobrantes fuera de comillas (formato JSONC usado por Visual Studio en `appsettings.json`),
     * preservando intactas las URLs como `"https://..."` dentro de cadenas.
     */
    private fun stripJsonCommentsAndTrailingCommas(raw: String): String {
        val noComments = StringBuilder(raw.length)
        var i = 0
        var inString = false
        var escaped = false
        while (i < raw.length) {
            val c = raw[i]
            val next = if (i + 1 < raw.length) raw[i + 1] else '\u0000'
            if (inString) {
                noComments.append(c)
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                i++
                continue
            }
            if (c == '"') {
                inString = true
                noComments.append(c)
                i++
                continue
            }
            if (c == '/' && next == '/') {
                i += 2
                while (i < raw.length && raw[i] != '\n') i++
                continue
            }
            if (c == '/' && next == '*') {
                i += 2
                while (i + 1 < raw.length && !(raw[i] == '*' && raw[i + 1] == '/')) i++
                i += 2
                continue
            }
            noComments.append(c)
            i++
        }

        // Segunda pasada: quitar comas finales antes de '}' o ']' fuera de cadenas
        val cleaned = noComments.toString()
        val result = StringBuilder(cleaned.length)
        i = 0
        inString = false
        escaped = false
        while (i < cleaned.length) {
            val c = cleaned[i]
            if (inString) {
                result.append(c)
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                i++
                continue
            }
            if (c == '"') {
                inString = true
                result.append(c)
                i++
                continue
            }
            if (c == ',') {
                var j = i + 1
                while (j < cleaned.length && cleaned[j].isWhitespace()) j++
                if (j < cleaned.length && (cleaned[j] == '}' || cleaned[j] == ']')) {
                    i++
                    continue
                }
            }
            result.append(c)
            i++
        }
        return result.toString()
    }

    private fun flattenJsonToEnvMap(
        json: JSONObject,
        prefix: String,
        outMap: LinkedHashMap<String, String>
    ) {
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val fullKey = if (prefix.isEmpty()) k else "${prefix}__${k}"
            val v = json.opt(k)
            when (v) {
                is JSONObject -> flattenJsonToEnvMap(v, fullKey, outMap)
                is JSONArray -> outMap[fullKey] = v.toString()
                JSONObject.NULL, null -> {}
                else -> outMap[fullKey] = v.toString()
            }
        }
    }

    private fun parseAppSettingsMap(file: File): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        runCatching {
            val cleanJson = stripJsonCommentsAndTrailingCommas(file.readText(Charsets.UTF_8))
            val obj = JSONObject(cleanJson)
            flattenJsonToEnvMap(obj, "", map)
        }
        return map
    }

    private fun applyFlattenedVarToJson(root: JSONObject, flatKey: String, rawValue: String) {
        val segments = flatKey.split("__", ":").filter { it.isNotEmpty() }
        if (segments.isEmpty()) return
        var cur = root
        for (idx in 0 until segments.size - 1) {
            val seg = segments[idx]
            val existingChild = cur.opt(seg)
            cur = if (existingChild is JSONObject) {
                existingChild
            } else {
                val created = JSONObject()
                cur.put(seg, created)
                created
            }
        }
        val leafKey = segments.last()
        val existingLeaf = cur.opt(leafKey)
        val typedVal: Any = when {
            existingLeaf is Boolean && (rawValue.equals("true", true) || rawValue.equals("false", true)) ->
                rawValue.equals("true", true)
            existingLeaf is Number && rawValue.toLongOrNull() != null ->
                rawValue.toLong()
            existingLeaf is Number && rawValue.toDoubleOrNull() != null ->
                rawValue.toDouble()
            rawValue.startsWith("[") && rawValue.endsWith("]") ->
                runCatching { JSONArray(rawValue) }.getOrDefault(rawValue)
            else -> rawValue
        }
        cur.put(leafKey, typedVal)
    }

    private fun readEnvMapFromAppName(appName: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        val baseDir = File(deployedAppsBaseDir, appName)
        if (!baseDir.exists()) return map
        val appRoot = resolveEffectiveAppRoot(baseDir)
        val envFile = findExistingEnvFile(appRoot, appName) ?: return map
        runCatching {
            envFile.readLines(Charsets.UTF_8).forEach { rawLine ->
                val trimmed = rawLine.trim()
                if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                    val k = trimmed.substringBefore("=").trim()
                    val v = trimmed.substringAfter("=").trim().trim('"', '\'')
                    if (k.isNotEmpty()) map[k] = v
                }
            }
        }
        return map
    }

    private fun syncDbNameToAppEnvFile(appName: String, newDbName: String) {
        val baseDir = File(deployedAppsBaseDir, appName)
        if (!baseDir.exists()) return
        val appRoot = resolveEffectiveAppRoot(baseDir)
        val entryDir = findNodeEntryScript(appRoot)?.parentFile
            ?: findDotnetEntryAssembly(appRoot)?.second
            ?: findGoBinaryEntry(appRoot, appName)?.parentFile
            ?: appRoot
        val primaryEnv = File(appRoot, ".env")
        val existingFile = findExistingEnvFile(appRoot, appName)

        val currentMap = readEnvMapFromAppName(appName)
        if (currentMap.isEmpty() && existingFile == null) {
            return
        }
        currentMap["DB_NAME"] = newDbName
        if (currentMap.containsKey("DB_DATABASE")) currentMap["DB_DATABASE"] = newDbName
        if (currentMap.containsKey("DATABASE")) currentMap["DATABASE"] = newDbName
        if (currentMap.containsKey("MYSQL_DATABASE")) currentMap["MYSQL_DATABASE"] = newDbName

        val content = currentMap.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n"
        runCatching { primaryEnv.writeText(content, Charsets.UTF_8) }
        if (entryDir.canonicalPath != appRoot.canonicalPath) {
            runCatching { File(entryDir, ".env").writeText(content, Charsets.UTF_8) }
        }
    }

    private fun getAppEnvJson(appName: String): JSONObject {
        val baseDir = File(deployedAppsBaseDir, appName)
        val appRoot = resolveEffectiveAppRoot(baseDir)
        val projects = loadSavedProjects()
        val appInfo = projects.optJSONObject(appName)
        val appPort = appInfo?.optInt("activePort", 3001) ?: 3001
        val savedDb = appInfo?.optString("dbName")?.takeIf { it.isNotBlank() } ?: EmbeddedDatabaseEngine.DEFAULT_DB_NAME

        val isDotnet = findDotnetEntryAssembly(appRoot) != null
        val appSettingsFile = findAppSettingsFile(appRoot)
        val envFile = findExistingEnvFile(appRoot, appName)
        val hasEnvFile = envFile != null && envFile.exists()

        val rawEnvMap = readEnvMapFromAppName(appName)
        val appSettingsMap = if (appSettingsFile != null) parseAppSettingsMap(appSettingsFile) else LinkedHashMap()

        val mergedMap = LinkedHashMap<String, String>()
        if (appSettingsMap.isNotEmpty()) {
            mergedMap.putAll(appSettingsMap)
        }
        if (rawEnvMap.isNotEmpty()) {
            for ((k, v) in rawEnvMap) {
                mergedMap[k] = v
            }
        }

        val effectiveDb = mergedMap["DB_NAME"]?.takeIf { it.isNotBlank() }
            ?: mergedMap["DB_DATABASE"]?.takeIf { it.isNotBlank() }
            ?: mergedMap["DATABASE"]?.takeIf { it.isNotBlank() }
            ?: savedDb

        val defaultsObj = JSONObject()
            .put("PORT", appPort.toString())
            .put("DB_HOST", "127.0.0.1")
            .put("DB_PORT", "3306")
            .put("DB_USER", dbEngine.getDbUser())
            .put("DB_PASSWORD", dbEngine.getDbPassword())
            .put("DB_NAME", effectiveDb)
            .put("NODE_ENV", "production")

        val variablesArr = JSONArray()
        if (mergedMap.isNotEmpty()) {
            for ((k, v) in mergedMap) {
                variablesArr.put(JSONObject().put("key", k).put("value", v))
            }
        } else {
            val defaultKeys = listOf("PORT", "DB_HOST", "DB_PORT", "DB_USER", "DB_PASSWORD", "DB_NAME", "NODE_ENV")
            for (k in defaultKeys) {
                variablesArr.put(JSONObject().put("key", k).put("value", defaultsObj.optString(k, "")))
            }
        }

        val configType = if (isDotnet || appSettingsFile != null) "appsettings" else "env"
        val rawText = when {
            configType == "appsettings" && appSettingsFile != null ->
                runCatching { appSettingsFile.readText(Charsets.UTF_8) }.getOrDefault("")
            hasEnvFile ->
                runCatching { envFile!!.readText(Charsets.UTF_8) }.getOrDefault("")
            else ->
                (0 until variablesArr.length()).joinToString("\n") { idx ->
                    val item = variablesArr.getJSONObject(idx)
                    "${item.optString("key")}=${item.optString("value")}"
                }
        }

        return JSONObject()
            .put("appName", appName)
            .put("configType", configType)
            .put("isDotnet", isDotnet)
            .put("hasAppsettings", appSettingsFile != null)
            .put("hasEnvFile", hasEnvFile || appSettingsFile != null)
            .put("envFileName", if (configType == "appsettings" && appSettingsFile != null) appSettingsFile.name else (envFile?.name ?: ".env"))
            .put("variables", variablesArr)
            .put("rawContent", rawText)
            .put("injectedDefaults", defaultsObj)
    }

    private fun saveAppEnvJson(appName: String, payload: JSONObject): JSONObject {
        val baseDir = File(deployedAppsBaseDir, appName)
        if (!baseDir.exists()) {
            throw IllegalStateException("El directorio del proyecto '$appName' no existe.")
        }
        val appRoot = resolveEffectiveAppRoot(baseDir)
        val dotnetContentRoot = findDotnetEntryAssembly(appRoot)?.second
        val goWorkDir = findGoBinaryEntry(appRoot, appName)?.parentFile
        val entryDir = findNodeEntryScript(appRoot)?.parentFile ?: dotnetContentRoot ?: goWorkDir ?: appRoot
        val appSettingsFile = findAppSettingsFile(appRoot)
        val isDotnet = findDotnetEntryAssembly(appRoot) != null || appSettingsFile != null

        val finalMap = LinkedHashMap<String, String>()
        val rawContentPayload = payload.optString("rawContent", "").trim()
        val varsArr = payload.optJSONArray("variables")

        // Caso A: Edición directa en formato JSON (appsettings.json)
        if (payload.has("rawContent") && rawContentPayload.startsWith("{")) {
            val cleanJson = stripJsonCommentsAndTrailingCommas(rawContentPayload)
            val parsedObj = try {
                JSONObject(cleanJson)
            } catch (e: Exception) {
                throw IllegalArgumentException("El contenido JSON de appsettings.json tiene un error de sintaxis: ${e.message}")
            }
            val targetAppSettings = appSettingsFile ?: File(dotnetContentRoot ?: appRoot, "appsettings.json")
            targetAppSettings.writeText(rawContentPayload + "\n", Charsets.UTF_8)
            if (dotnetContentRoot != null && dotnetContentRoot.canonicalPath != appRoot.canonicalPath && File(appRoot, "appsettings.json").exists()) {
                runCatching { File(appRoot, "appsettings.json").writeText(rawContentPayload + "\n", Charsets.UTF_8) }
            }
            flattenJsonToEnvMap(parsedObj, "", finalMap)
            // Eliminar posibles sobrescrituras viejas en .env si el usuario editó directamente appsettings.json
            val envInRoot = File(appRoot, ".env")
            val envInEntry = File(entryDir, ".env")
            if (envInRoot.exists()) runCatching { envInRoot.delete() }
            if (envInEntry.exists()) runCatching { envInEntry.delete() }
        } else {
            // Caso B: Filas clave = valor o texto .env (con validación estricta de claves y sanitización)
            if (varsArr != null) {
                for (i in 0 until varsArr.length()) {
                    val obj = varsArr.optJSONObject(i) ?: continue
                    val k = obj.optString("key", "").trim()
                    val v = SecurityUtils.sanitizeEnvValue(obj.optString("value", ""))
                    if (SecurityUtils.isSafeEnvKey(k)) {
                        finalMap[k] = v
                    }
                }
            } else if (payload.has("rawContent")) {
                rawContentPayload.lines().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.contains("=")) {
                        val k = trimmed.substringBefore("=").trim()
                        val v = SecurityUtils.sanitizeEnvValue(trimmed.substringAfter("=")).trim('"', '\'')
                        if (SecurityUtils.isSafeEnvKey(k)) finalMap[k] = v
                    }
                }
            }

            if (isDotnet && appSettingsFile != null) {
                // Actualizar las claves correspondientes dentro de appsettings.json manteniendo su estructura anidada
                val existingObj = runCatching {
                    JSONObject(stripJsonCommentsAndTrailingCommas(appSettingsFile.readText(Charsets.UTF_8)))
                }.getOrDefault(JSONObject())
                val appSettingsKeys = parseAppSettingsMap(appSettingsFile).keys

                val updatedJsonObj = JSONObject(existingObj.toString())
                for ((k, v) in finalMap) {
                    if (appSettingsKeys.contains(k) || k.contains("__") || k.contains(":")) {
                        applyFlattenedVarToJson(updatedJsonObj, k, v)
                    }
                }
                val formattedJson = updatedJsonObj.toString(2).replace("\\/", "/") + "\n"
                appSettingsFile.writeText(formattedJson, Charsets.UTF_8)
                if (dotnetContentRoot != null && dotnetContentRoot.canonicalPath != appRoot.canonicalPath && File(appRoot, "appsettings.json").exists()) {
                    runCatching { File(appRoot, "appsettings.json").writeText(formattedJson, Charsets.UTF_8) }
                }
            }

            val envContent = finalMap.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n"
            File(appRoot, ".env").writeText(envContent, Charsets.UTF_8)
            if (entryDir.canonicalPath != appRoot.canonicalPath) {
                runCatching { File(entryDir, ".env").writeText(envContent, Charsets.UTF_8) }
            }
        }

        // Sincronizar DB_NAME con la configuración del proyecto y crear la BD si no existía
        val newDb = finalMap["DB_NAME"]?.takeIf { it.isNotBlank() }
            ?: finalMap["DB_DATABASE"]?.takeIf { it.isNotBlank() }
            ?: finalMap["DATABASE"]?.takeIf { it.isNotBlank() }

        val projectsObj = loadSavedProjects()
        val appInfo = projectsObj.optJSONObject(appName)
        val appPort = appInfo?.optInt("activePort", 3001) ?: 3001
        if (appInfo != null && !newDb.isNullOrBlank()) {
            runCatching { dbEngine.createDatabase(newDb, null, null) }
            appInfo.put("dbName", newDb)
            projectsObj.put(appName, appInfo)
            saveProjects(projectsObj)
        }

        appRestartCounts[appName] = 0
        appendAppLog(appName, "[CPS-Env] ⚙️ Configuración (${if (isDotnet) "appsettings.json / .env" else ".env"}) actualizada (${finalMap.size} variables). Reiniciando servicio...")
        startDedicatedAppServer(appName, appPort)

        return JSONObject()
            .put("status", "success")
            .put("message", "Configuración guardada y servicio '$appName' reiniciado.")
            .put("env", getAppEnvJson(appName))
    }

    private fun buildExpertConfigJson(): JSONObject {
        val projectsObj = loadSavedProjects()
        val overrides = JSONObject()
        val keys = projectsObj.keys()
        while (keys.hasNext()) {
            val appName = keys.next()
            val info = projectsObj.optJSONObject(appName) ?: continue
            val customRam = info.optInt("maxRamMb", 0)
            overrides.put(appName, if (customRam >= 64) customRam else getDefaultMaxRamMb())
        }

        val sharedDir = File(dbEngine.getSharedNodeModulesPath())
        val sharedPkgs = sharedDir.listFiles()?.count { it.isDirectory && !it.name.startsWith(".") } ?: 0

        return JSONObject()
            .put("defaultMaxRamMb", getDefaultMaxRamMb())
            .put("watchdogEnabled", isWatchdogEnabled())
            .put("watchdogMaxRestarts", getWatchdogMaxRestarts())
            .put("innoDbBufferMb", dbEngine.getInnoDbBufferPoolMb())
            .put("sharedPackagesCount", sharedPkgs)
            .put("appRamOverrides", overrides)
    }

    // ========================================================================
    // ESCÁNER E INSTALADOR DE DEPENDENCIAS NPM CON AUTORIZACIÓN DEL USUARIO
    // ========================================================================

    private fun isModuleInstalledInDir(dir: File, pkgName: String): Boolean {
        val target = File(dir, pkgName)
        return target.exists() && target.isDirectory && File(target, "package.json").exists()
    }

    private fun inspectAppDependencies(appName: String): JSONObject {
        val baseDir = File(deployedAppsBaseDir, appName)
        val appRoot = resolveEffectiveAppRoot(baseDir)
        val pkgFile = File(appRoot, "package.json")

        val globalDir = File(dbEngine.getNodeGlobalModulesPath())
        val sharedDir = File(dbEngine.getSharedNodeModulesPath())
        val localDir = File(appRoot, "node_modules")

        val allDepsArr = JSONArray()
        val missingArr = JSONArray()

        if (pkgFile.exists() && pkgFile.isFile) {
            runCatching {
                val pkgJson = JSONObject(pkgFile.readText(Charsets.UTF_8))
                val depsObj = pkgJson.optJSONObject("dependencies") ?: JSONObject()
                val depKeys = depsObj.keys()
                while (depKeys.hasNext()) {
                    val rawName = depKeys.next().trim()
                    val verSpec = depsObj.optString(rawName, "latest").trim()
                    if (rawName.isEmpty()) continue

                    val cleanCore = rawName.removePrefix("node:")
                    val status = when {
                        BUILTIN_NODE_MODULES.contains(cleanCore) -> "builtin"
                        rawName == "bcrypt" && isModuleInstalledInDir(globalDir, "bcryptjs") -> "preinstalled"
                        isModuleInstalledInDir(globalDir, rawName) -> "preinstalled"
                        isModuleInstalledInDir(sharedDir, rawName) -> "shared"
                        !java.nio.file.Files.isSymbolicLink(localDir.toPath()) && isModuleInstalledInDir(localDir, rawName) -> "local"
                        else -> "missing"
                    }

                    val item = JSONObject()
                        .put("name", rawName)
                        .put("version", verSpec)
                        .put("status", status)
                    allDepsArr.put(item)

                    if (status == "missing") {
                        missingArr.put(item)
                    }
                }
            }
        }

        return JSONObject()
            .put("appName", appName)
            .put("hasPackageJson", pkgFile.exists())
            .put("dependencies", allDepsArr)
            .put("missing", missingArr)
    }

    private fun installNpmPackagesToSharedStore(appName: String, requestedPackages: List<String>?): JSONObject {
        val baseDir = File(deployedAppsBaseDir, appName)
        val appRoot = resolveEffectiveAppRoot(baseDir)
        val globalDir = File(dbEngine.getNodeGlobalModulesPath())
        val sharedDir = File(dbEngine.getSharedNodeModulesPath()).apply { mkdirs() }

        val queue = ArrayDeque<Pair<String, String>>()

        if (!requestedPackages.isNullOrEmpty()) {
            val pkgFile = File(appRoot, "package.json")
            val pkgDeps = if (pkgFile.exists()) {
                runCatching { JSONObject(pkgFile.readText(Charsets.UTF_8)).optJSONObject("dependencies") }.getOrNull()
            } else null

            for (rawSpec in requestedPackages) {
                val trimmed = rawSpec.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("@") && trimmed.substring(1).contains("@")) {
                    val namePart = "@" + trimmed.substring(1).substringBefore("@")
                    val verPart = trimmed.substring(1).substringAfter("@", "latest")
                    queue.addLast(namePart to verPart)
                } else if (!trimmed.startsWith("@") && trimmed.contains("@")) {
                    val namePart = trimmed.substringBefore("@")
                    val verPart = trimmed.substringAfter("@", "latest")
                    queue.addLast(namePart to verPart)
                } else {
                    val verFromPkg = pkgDeps?.optString(trimmed, "latest") ?: "latest"
                    queue.addLast(trimmed to verFromPkg)
                }
            }
        } else {
            val report = inspectAppDependencies(appName)
            val missing = report.optJSONArray("missing") ?: JSONArray()
            for (i in 0 until missing.length()) {
                val item = missing.optJSONObject(i) ?: continue
                val n = item.optString("name", "").trim()
                val v = item.optString("version", "latest").trim()
                if (n.isNotEmpty()) queue.addLast(n to v)
            }
        }

        if (queue.isEmpty()) {
            return JSONObject()
                .put("status", "success")
                .put("installed", JSONArray())
                .put("message", "Todas las dependencias de '$appName' ya están instaladas.")
                .put("dependencyReport", inspectAppDependencies(appName))
        }

        val visited = mutableSetOf<String>()
        val installedList = JSONArray()
        val failedList = JSONArray()

        appendAppLog(appName, "[CPS-NPM] 📦 Iniciando instalación autorizada de dependencias en almacén compartido...")

        while (queue.isNotEmpty() && visited.size < 100) {
            val (pkgName, verSpec) = queue.removeFirst()
            val cleanCore = pkgName.removePrefix("node:").trim()
            if (cleanCore.isEmpty() || visited.contains(pkgName) || BUILTIN_NODE_MODULES.contains(cleanCore)) {
                continue
            }
            if (pkgName == "bcrypt" && isModuleInstalledInDir(globalDir, "bcryptjs")) {
                visited.add(pkgName)
                continue
            }
            if (isModuleInstalledInDir(globalDir, pkgName) || isModuleInstalledInDir(sharedDir, pkgName)) {
                visited.add(pkgName)
                // Si ya estaba en sharedDir, revisar igualmente sus sub-dependencias por si faltaba alguna
                val existingPkgJson = File(sharedDir, "$pkgName/package.json")
                if (existingPkgJson.exists()) {
                    runCatching {
                        val subDeps = JSONObject(existingPkgJson.readText(Charsets.UTF_8)).optJSONObject("dependencies")
                        if (subDeps != null) {
                            val k = subDeps.keys()
                            while (k.hasNext()) {
                                val depName = k.next()
                                if (!visited.contains(depName) && !isModuleInstalledInDir(globalDir, depName) && !isModuleInstalledInDir(sharedDir, depName)) {
                                    queue.addLast(depName to subDeps.optString(depName, "latest"))
                                }
                            }
                        }
                    }
                }
                continue
            }

            visited.add(pkgName)

            try {
                appendAppLog(appName, "[CPS-NPM] ⬇️ Descargando '$pkgName' ($verSpec) desde registry.npmjs.org...")
                val encodedPkg = if (pkgName.startsWith("@")) {
                    "@" + java.net.URLEncoder.encode(pkgName.substring(1), "UTF-8").replace("+", "%20")
                } else {
                    java.net.URLEncoder.encode(pkgName, "UTF-8").replace("+", "%20")
                }
                val metaUrl = "https://registry.npmjs.org/$encodedPkg"
                val conn = (java.net.URL(metaUrl).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 12_000
                    readTimeout = 20_000
                    instanceFollowRedirects = true
                    setRequestProperty("Accept", "application/vnd.npm.install-v1+json, application/json")
                    setRequestProperty("User-Agent", "CajitaPaaS-NPM-Installer/1.0 (Android ARM64)")
                }

                val metaText = try {
                    if (conn.responseCode !in 200..299) {
                        throw IllegalStateException("HTTP ${conn.responseCode} al consultar paquete '$pkgName'")
                    }
                    conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                } finally {
                    conn.disconnect()
                }

                val metaJson = JSONObject(metaText)
                val versionsObj = metaJson.optJSONObject("versions")
                    ?: throw IllegalStateException("Metadatos sin versiones para '$pkgName'")
                val latestVer = metaJson.optJSONObject("dist-tags")?.optString("latest", "") ?: ""
                val resolvedVer = resolveBestNpmVersion(versionsObj, latestVer, verSpec)
                val verObj = versionsObj.optJSONObject(resolvedVer)
                    ?: throw IllegalStateException("No se pudo resolver versión '$verSpec' para '$pkgName'")

                val tarballUrl = verObj.optJSONObject("dist")?.optString("tarball", "") ?: ""
                if (tarballUrl.isEmpty()) {
                    throw IllegalStateException("Sin URL tarball para '$pkgName@$resolvedVer'")
                }

                val destDir = File(sharedDir, pkgName)
                extractNpmTarballTgz(tarballUrl, destDir)

                installedList.put("$pkgName@$resolvedVer")
                appendAppLog(appName, "[CPS-NPM] ✅ Instalado: $pkgName@$resolvedVer")

                val subDeps = verObj.optJSONObject("dependencies")
                if (subDeps != null) {
                    val k = subDeps.keys()
                    while (k.hasNext()) {
                        val depName = k.next()
                        val depVer = subDeps.optString(depName, "latest")
                        if (!visited.contains(depName) &&
                            !isModuleInstalledInDir(globalDir, depName) &&
                            !isModuleInstalledInDir(sharedDir, depName)
                        ) {
                            queue.addLast(depName to depVer)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error instalando paquete NPM '$pkgName': ${e.message}")
                failedList.put("$pkgName (${e.message ?: "error"})")
                appendAppLog(appName, "[CPS-NPM] ❌ No se pudo instalar '$pkgName': ${e.message}")
            }
        }

        ensureNodeModulesLinked(appRoot, globalDir.absolutePath, sharedDir.absolutePath)

        val projectsObj = loadSavedProjects()
        val appPort = projectsObj.optJSONObject(appName)?.optInt("activePort", 3001) ?: 3001
        appRestartCounts[appName] = 0
        appendAppLog(appName, "[CPS-NPM] 🔄 Instalación finalizada (${installedList.length()} paquetes). Reiniciando '$appName'...")
        startDedicatedAppServer(appName, appPort)

        return JSONObject()
            .put("status", if (failedList.length() == 0) "success" else "partial")
            .put("installed", installedList)
            .put("failed", failedList)
            .put("message", "Se instalaron ${installedList.length()} paquetes en el almacén compartido y se reinició '$appName'.")
            .put("dependencyReport", inspectAppDependencies(appName))
    }

    private fun resolveBestNpmVersion(versionsObj: JSONObject, latestVer: String, verSpec: String): String {
        val raw = verSpec.trim()
        if (raw.isEmpty() || raw == "*" || raw.equals("latest", ignoreCase = true)) {
            if (latestVer.isNotEmpty() && versionsObj.has(latestVer)) return latestVer
        }
        val cleaned = raw.replace(Regex("^[~^>=<v\\s]+"), "").substringBefore(" ").trim()
        if (cleaned.isNotEmpty() && versionsObj.has(cleaned)) {
            return cleaned
        }

        val majorPrefix = cleaned.substringBefore(".")
        val minorPrefix = cleaned.split(".").take(2).joinToString(".")
        val allVersions = mutableListOf<String>()
        val k = versionsObj.keys()
        while (k.hasNext()) {
            val v = k.next()
            if (!v.contains("-")) allVersions.add(v)
        }

        if (raw.startsWith("~") && minorPrefix.contains(".")) {
            val matchingMinor = allVersions.filter { it.startsWith("$minorPrefix.") }
            if (matchingMinor.isNotEmpty()) {
                return matchingMinor.maxWithOrNull(::compareSemver) ?: matchingMinor.last()
            }
        }

        if (majorPrefix.isNotEmpty() && majorPrefix.all { it.isDigit() }) {
            val matchingMajor = allVersions.filter { it == majorPrefix || it.startsWith("$majorPrefix.") }
            if (matchingMajor.isNotEmpty()) {
                return matchingMajor.maxWithOrNull(::compareSemver) ?: matchingMajor.last()
            }
        }

        if (latestVer.isNotEmpty() && versionsObj.has(latestVer)) return latestVer
        return allVersions.lastOrNull() ?: versionsObj.keys().next()
    }

    private fun compareSemver(a: String, b: String): Int {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun extractNpmTarballTgz(tarballUrl: String, destPkgDir: File) {
        val conn = (java.net.URL(tarballUrl).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "CajitaPaaS-NPM-Installer/1.0 (Android ARM64)")
        }
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode} descargando tarball")
            }
            if (destPkgDir.exists()) destPkgDir.deleteRecursively()
            destPkgDir.mkdirs()

            java.util.zip.GZIPInputStream(BufferedInputStream(conn.inputStream, 32 * 1024)).use { gis ->
                val header = ByteArray(512)
                var pendingLongName: String? = null
                val copyBuf = ByteArray(16 * 1024)

                while (true) {
                    var readHeader = 0
                    while (readHeader < 512) {
                        val r = gis.read(header, readHeader, 512 - readHeader)
                        if (r <= 0) break
                        readHeader += r
                    }
                    if (readHeader < 512) break
                    if (header.all { it == 0.toByte() }) break

                    val rawName = readTarString(header, 0, 100)
                    val prefix = readTarString(header, 345, 155)
                    val sizeOctal = readTarString(header, 124, 12).trim()
                    val fileSize = sizeOctal.toLongOrNull(8) ?: 0L
                    val typeFlag = header[156].toInt().toChar()

                    val fullEntryName = when {
                        !pendingLongName.isNullOrBlank() -> {
                            val n = pendingLongName!!
                            pendingLongName = null
                            n
                        }
                        prefix.isNotEmpty() -> "$prefix/$rawName"
                        else -> rawName
                    }.replace('\\', '/').trimStart('/')

                    if (typeFlag == 'L') {
                        val nameBytes = readExactTarPayload(gis, fileSize)
                        pendingLongName = String(nameBytes, Charsets.UTF_8).trimEnd('\u0000', '\r', '\n')
                        continue
                    } else if (typeFlag == 'x' || typeFlag == 'g') {
                        val paxBytes = readExactTarPayload(gis, fileSize)
                        val paxStr = String(paxBytes, Charsets.UTF_8)
                        for (line in paxStr.lines()) {
                            val idx = line.indexOf(" path=")
                            if (idx > 0) {
                                pendingLongName = line.substring(idx + 6).trim()
                            }
                        }
                        continue
                    }

                    val relPath = if (fullEntryName.contains('/')) {
                        fullEntryName.substringAfter('/')
                    } else {
                        ""
                    }

                    if (typeFlag == '5' || fullEntryName.endsWith("/")) {
                        if (relPath.isNotEmpty()) {
                            val dir = SecurityUtils.safeResolveWithin(destPkgDir, relPath)
                            dir?.mkdirs()
                        }
                        val pad = ((512L - (fileSize % 512L)) % 512L)
                        skipExactBytes(gis, fileSize + pad)
                    } else if (typeFlag == '0' || typeFlag == '\u0000') {
                        val outFile = if (relPath.isNotEmpty()) SecurityUtils.safeResolveWithin(destPkgDir, relPath) else null
                        if (outFile != null) {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos ->
                                var remaining = fileSize
                                while (remaining > 0L) {
                                    val toRead = minOf(copyBuf.size.toLong(), remaining).toInt()
                                    val r = gis.read(copyBuf, 0, toRead)
                                    if (r <= 0) break
                                    fos.write(copyBuf, 0, r)
                                    remaining -= r
                                }
                            }
                        } else {
                            skipExactBytes(gis, fileSize)
                        }
                        val pad = ((512L - (fileSize % 512L)) % 512L)
                        skipExactBytes(gis, pad)
                    } else {
                        val pad = ((512L - (fileSize % 512L)) % 512L)
                        skipExactBytes(gis, fileSize + pad)
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun readTarString(buf: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = (offset + length).coerceAtMost(buf.size)
        while (end < limit && buf[end] != 0.toByte()) {
            end++
        }
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun readExactTarPayload(input: InputStream, fileSize: Long): ByteArray {
        val safeLen = fileSize.coerceIn(0L, 2L * 1024L * 1024L).toInt()
        val data = readFixedBytes(input, safeLen)
        val pad = ((512L - (fileSize % 512L)) % 512L)
        skipExactBytes(input, pad)
        return data
    }

    private fun skipExactBytes(input: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(4096)
        while (remaining > 0L) {
            val r = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
            if (r <= 0) break
            remaining -= r
        }
    }

    // ========================================================================
    // TELEMETRÍA Y GESTIÓN DE RECURSOS (RAM / CPU / DISCO POR APP Y HOST)
    // ========================================================================

    private data class ProcTelemetry(
        val rssMb: Double = 0.0,
        val peakRssMb: Double = 0.0,
        val threads: Int = 0,
        val cpuTicks: Long = -1L
    )

    private fun extractProcessPid(proc: Process?): Int {
        if (proc == null || !proc.isAlive) return -1
        runCatching {
            val f = proc.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            val p = f.getInt(proc)
            if (p > 0) return p
        }
        val m = Regex("pid=(\\d+)").find(proc.toString())
        return m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }

    private fun readProcTelemetry(pid: Int): ProcTelemetry {
        if (pid <= 0) return ProcTelemetry()
        var rssKb = 0L
        var peakKb = 0L
        var threads = 0
        runCatching {
            val statusFile = File("/proc/$pid/status")
            if (statusFile.exists() && statusFile.canRead()) {
                statusFile.forEachLine { line ->
                    when {
                        line.startsWith("VmRSS:") -> {
                            rssKb = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: 0L
                        }
                        line.startsWith("VmHWM:") -> {
                            peakKb = line.substringAfter(":").trim().substringBefore(" ").toLongOrNull() ?: 0L
                        }
                        line.startsWith("Threads:") -> {
                            threads = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                }
            }
        }

        var cpuTicks = -1L
        runCatching {
            val statFile = File("/proc/$pid/stat")
            if (statFile.exists() && statFile.canRead()) {
                val content = statFile.readText()
                val rparen = content.lastIndexOf(')')
                if (rparen > 0 && rparen + 2 < content.length) {
                    val fields = content.substring(rparen + 2).trim().split(Regex("\\s+"))
                    // Después de ')' index 11 = utime, index 12 = stime
                    val utime = fields.getOrNull(11)?.toLongOrNull() ?: 0L
                    val stime = fields.getOrNull(12)?.toLongOrNull() ?: 0L
                    cpuTicks = utime + stime
                }
            }
        }

        val rssMb = Math.round((rssKb / 1024.0) * 10.0) / 10.0
        val peakMb = Math.round((peakKb / 1024.0) * 10.0) / 10.0
        return ProcTelemetry(rssMb = rssMb, peakRssMb = peakMb, threads = threads, cpuTicks = cpuTicks)
    }

    private fun computeCpuPercentFromSamples(
        prevSample: Pair<Long, Long>?,
        currentTicks: Long,
        cpuCores: Int
    ): Pair<Double, Pair<Long, Long>?> {
        val nowMs = System.currentTimeMillis()
        if (currentTicks < 0L) return 0.0 to null
        val newSample = nowMs to currentTicks
        if (prevSample == null) return 0.0 to newSample

        val deltaMs = (nowMs - prevSample.first).coerceAtLeast(1L)
        val deltaTicks = (currentTicks - prevSample.second).coerceAtLeast(0L)
        val hz = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK).toDouble() }.getOrDefault(100.0).coerceAtLeast(1.0)
        val deltaSeconds = deltaMs / 1000.0
        val rawPct = (deltaTicks.toDouble() / hz) / (deltaSeconds * cpuCores.coerceAtLeast(1)) * 100.0
        val rounded = Math.round(rawPct.coerceIn(0.0, 100.0) * 10.0) / 10.0
        return rounded to newSample
    }

    private fun computeDirSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        runCatching {
            dir.walkTopDown()
                .onEnter { sub -> !java.nio.file.Files.isSymbolicLink(sub.toPath()) }
                .filter { f -> !java.nio.file.Files.isSymbolicLink(f.toPath()) && f.isFile }
                .forEach { total += it.length() }
        }
        return total
    }

    private fun buildResourcesSnapshotJson(): JSONObject {
        val nowMs = System.currentTimeMillis()
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)

        // 1. Memoria RAM real del teléfono Android
        var totalRamMb = 0.0
        var freeRamMb = 0.0
        var lowMemory = false
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                totalRamMb = Math.round((mi.totalMem / (1024.0 * 1024.0)) * 10.0) / 10.0
                freeRamMb = Math.round((mi.availMem / (1024.0 * 1024.0)) * 10.0) / 10.0
                lowMemory = mi.lowMemory
            }
        }
        val usedRamMb = Math.round((totalRamMb - freeRamMb).coerceAtLeast(0.0) * 10.0) / 10.0
        val ramUsagePct = if (totalRamMb > 0.0) Math.round((usedRamMb / totalRamMb) * 1000.0) / 10.0 else 0.0

        // 2. Almacenamiento real de la partición interna
        var totalDiskMb = 0.0
        var freeDiskMb = 0.0
        runCatching {
            val statFs = StatFs(context.filesDir.absolutePath)
            totalDiskMb = Math.round((statFs.totalBytes / (1024.0 * 1024.0)) * 10.0) / 10.0
            freeDiskMb = Math.round((statFs.availableBytes / (1024.0 * 1024.0)) * 10.0) / 10.0
        }
        val usedDiskMb = Math.round((totalDiskMb - freeDiskMb).coerceAtLeast(0.0) * 10.0) / 10.0
        val diskUsagePct = if (totalDiskMb > 0.0) Math.round((usedDiskMb / totalDiskMb) * 1000.0) / 10.0 else 0.0

        // 3. Consumo del proceso padre (CajitaPaaS Control Plane Android)
        val selfTelemetry = readProcTelemetry(android.os.Process.myPid())

        // 4. Consumo del demonio MariaDB Alpine
        val mdbPid = dbEngine.getMariaDbProcessPid()
        val mdbTelemetry = readProcTelemetry(mdbPid)
        val (mdbCpuPct, newMdbSample) = computeCpuPercentFromSamples(mariadbCpuSample, mdbTelemetry.cpuTicks, cpuCores)
        if (newMdbSample != null) mariadbCpuSample = newMdbSample
        val mdbDiskMb = Math.round((dbEngine.getMariaDbDataSizeBytes() / (1024.0 * 1024.0)) * 10.0) / 10.0

        // 5. Telemetría detallada de cada aplicación desplegada
        val projectsObj = loadSavedProjects()
        val appsArr = JSONArray()
        var allocatedRamSum = 0.0
        var appsRamUsedSum = 0.0
        var appsDiskUsedSum = 0.0

        val keys = projectsObj.keys()
        while (keys.hasNext()) {
            val appName = keys.next()
            val info = projectsObj.optJSONObject(appName) ?: continue
            val role = info.optString("appRole", "frontend")
            val appPort = info.optInt("activePort", 3001)
            val maxRamMb = (info.optInt("maxRamMb", 0).takeIf { it >= 64 } ?: getDefaultMaxRamMb())
            val cpuCoresLimit = info.optInt("cpuCoresLimit", 0).coerceIn(0, cpuCores)
            val cpuPriorityNice = info.optInt("cpuPriorityNice", 0).coerceIn(0, 19)
            val workerThreads = info.optInt("workerThreads", 4).coerceIn(1, 16)
            val maxDiskMb = info.optInt("maxDiskMb", 0).coerceIn(0, 10240)

            val appDir = File(deployedAppsBaseDir, appName)
            val appRoot = resolveEffectiveAppRoot(appDir)
            val isNode = findNodeEntryScript(appRoot) != null
            val isDotnet = !isNode && findDotnetEntryAssembly(appRoot) != null
            val isGo = !isNode && !isDotnet && findGoBinaryEntry(appRoot, appName) != null
            val runtimeName = when {
                isDotnet -> ".NET 10 ARM64"
                isNode -> "Node.js v20 ARM64"
                isGo -> "Go Native ARM64"
                else -> "Estático / HTML"
            }

            val proc = appProcesses[appName]
            val alive = proc?.isAlive == true || isLocalPortOpen(appPort + 10000, 60)
            val pid = extractProcessPid(proc)
            val procTel = readProcTelemetry(pid)
            val (cpuPct, newSample) = computeCpuPercentFromSamples(appCpuSamples[appName], procTel.cpuTicks, cpuCores)
            if (newSample != null) {
                appCpuSamples[appName] = newSample
            } else {
                appCpuSamples.remove(appName)
            }

            val diskUsedMb = Math.round((computeDirSizeBytes(appDir) / (1024.0 * 1024.0)) * 10.0) / 10.0
            appsDiskUsedSum += diskUsedMb

            val ramUsedMb = if (role == "frontend" && !isNode && !isDotnet && !isGo) 0.0 else procTel.rssMb
            appsRamUsedSum += ramUsedMb
            if (role != "frontend" || isNode || isDotnet || isGo) {
                allocatedRamSum += maxRamMb
            }

            val ramFreeInQuotaMb = Math.round((maxRamMb - ramUsedMb).coerceAtLeast(0.0) * 10.0) / 10.0
            val ramQuotaPct = if (maxRamMb > 0) Math.round(((ramUsedMb / maxRamMb) * 100.0).coerceIn(0.0, 100.0) * 10.0) / 10.0 else 0.0
            val diskFreeInQuotaMb = if (maxDiskMb > 0) Math.round((maxDiskMb - diskUsedMb).coerceAtLeast(0.0) * 10.0) / 10.0 else -1.0

            val startedAt = appStartTimes[appName] ?: 0L
            val uptimeSeconds = if (alive && startedAt > 0L) ((nowMs - startedAt) / 1000L).coerceAtLeast(0L) else 0L

            appsArr.put(
                JSONObject()
                    .put("appName", appName)
                    .put("role", role)
                    .put("runtime", runtimeName)
                    .put("port", appPort)
                    .put("pid", pid)
                    .put("alive", alive)
                    .put("paused", intentionallyStoppedApps.contains(appName))
                    .put("watchdogState", appWatchdogState[appName] ?: if (alive) "running" else "idle")
                    .put("restartCount", appRestartCounts[appName] ?: 0)
                    .put("uptimeSeconds", uptimeSeconds)
                    .put("ramUsedMb", ramUsedMb)
                    .put("ramPeakMb", procTel.peakRssMb)
                    .put("ramLimitMb", maxRamMb)
                    .put("ramFreeInQuotaMb", ramFreeInQuotaMb)
                    .put("ramQuotaPct", ramQuotaPct)
                    .put("cpuPercent", cpuPct)
                    .put("threads", procTel.threads)
                    .put("cpuCoresLimit", cpuCoresLimit)
                    .put("cpuPriorityNice", cpuPriorityNice)
                    .put("workerThreads", workerThreads)
                    .put("diskUsedMb", diskUsedMb)
                    .put("diskLimitMb", maxDiskMb)
                    .put("diskFreeInQuotaMb", diskFreeInQuotaMb)
            )
        }

        val unassignedRamMb = Math.round((freeRamMb - (allocatedRamSum - appsRamUsedSum).coerceAtLeast(0.0)).coerceAtLeast(0.0) * 10.0) / 10.0
        val sharedStoreMb = Math.round((computeDirSizeBytes(File(dbEngine.getSharedNodeModulesPath())) / (1024.0 * 1024.0)) * 10.0) / 10.0

        val hostObj = JSONObject()
            .put("totalRamMb", totalRamMb)
            .put("usedRamMb", usedRamMb)
            .put("freeRamMb", freeRamMb)
            .put("ramUsagePct", ramUsagePct)
            .put("lowMemory", lowMemory)
            .put("allocatedRamMb", Math.round(allocatedRamSum * 10.0) / 10.0)
            .put("appsRamUsedMb", Math.round(appsRamUsedSum * 10.0) / 10.0)
            .put("availableToAllocateMb", unassignedRamMb)
            .put("cpuCores", cpuCores)
            .put("controlPlaneRamMb", selfTelemetry.rssMb)
            .put("controlPlaneThreads", selfTelemetry.threads)
            .put("totalDiskMb", totalDiskMb)
            .put("usedDiskMb", usedDiskMb)
            .put("freeDiskMb", freeDiskMb)
            .put("diskUsagePct", diskUsagePct)
            .put("appsDiskUsedMb", Math.round(appsDiskUsedSum * 10.0) / 10.0)
            .put("sharedStoreDiskMb", sharedStoreMb)

        val mariadbObj = JSONObject()
            .put("healthy", dbEngine.isDaemonHealthy())
            .put("pid", mdbPid)
            .put("ramUsedMb", mdbTelemetry.rssMb)
            .put("ramPeakMb", mdbTelemetry.peakRssMb)
            .put("innoDbBufferMb", dbEngine.getInnoDbBufferPoolMb())
            .put("cpuPercent", mdbCpuPct)
            .put("threads", mdbTelemetry.threads)
            .put("diskUsedMb", mdbDiskMb)
            .put("activeConnections", dbEngine.getActiveConnectionsCount())
            .put("lastLog", dbEngine.lastDaemonLog)

        return JSONObject()
            .put("host", hostObj)
            .put("mariadb", mariadbObj)
            .put("apps", appsArr)
    }

    // ========================================================================
    // ANALÍTICA WEB INTEGRADA (COLA ASÍNCRONA, COLLECTOR Y PRIVACIDAD)
    // ========================================================================

    private fun getAnalyticsRetentionDays(): Int {
        return prefs.getInt(PREF_ANALYTICS_RETENTION_DAYS, DEFAULT_ANALYTICS_RETENTION_DAYS).coerceIn(7, 365)
    }

    private fun isAnalyticsEnabledForApp(info: JSONObject?): Boolean {
        if (info == null) return false
        if (info.has("analyticsEnabled")) {
            return info.optBoolean("analyticsEnabled", true)
        }
        val role = info.optString("appRole", "frontend")
        return role == "frontend" || role == "fullstack"
    }

    private fun startAnalyticsWorker() {
        if (!analyticsWorkerStarted.compareAndSet(false, true)) return
        thread(name = "CPS-Analytics-Flusher", isDaemon = true) {
            while (isRunning) {
                try {
                    Thread.sleep(ANALYTICS_FLUSH_INTERVAL_MS)
                    flushAnalyticsQueueNow()
                    pruneAnalyticsIfNewDay()
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Error en worker de analítica: ${e.message}")
                }
            }
            analyticsWorkerStarted.set(false)
        }
    }

    @Synchronized
    private fun flushAnalyticsQueueNow() {
        if (pendingPageviews.isEmpty() && pendingEvents.isEmpty() && pendingApiErrors.isEmpty()) return
        val pvBatch = mutableListOf<EmbeddedDatabaseEngine.AnalyticsPageviewRow>()
        val evBatch = mutableListOf<EmbeddedDatabaseEngine.AnalyticsEventRow>()
        val errBatch = mutableListOf<EmbeddedDatabaseEngine.AnalyticsApiErrorRow>()
        while (pvBatch.size < 100) {
            val item = pendingPageviews.poll() ?: break
            pvBatch.add(item)
        }
        while (evBatch.size < 100) {
            val item = pendingEvents.poll() ?: break
            evBatch.add(item)
        }
        while (errBatch.size < 100) {
            val item = pendingApiErrors.poll() ?: break
            errBatch.add(item)
        }
        if (pvBatch.isEmpty() && evBatch.isEmpty() && errBatch.isEmpty()) return
        if (dbEngine.isDaemonHealthy()) {
            dbEngine.insertAnalyticsBatch(pvBatch, evBatch, errBatch)
        }
    }

    private fun pruneAnalyticsIfNewDay() {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (today == lastAnalyticsPruneDay) return
        lastAnalyticsPruneDay = today
        val days = getAnalyticsRetentionDays()
        val errorDays = days.coerceAtMost(30)
        runCatching {
            if (dbEngine.isDaemonHealthy()) {
                dbEngine.purgeAnalyticsData(null, days, target = "traffic")
                dbEngine.purgeAnalyticsData(null, errorDays, target = "errors")
            }
        }
    }

    private fun isApi4xxLoggingEnabled(): Boolean {
        return prefs.getBoolean(PREF_ANALYTICS_LOG_4XX, false)
    }

    private fun parseHttpStatusCode(statusLine: String): Int {
        val parts = statusLine.trim().split(" ")
        return parts.getOrNull(1)?.toIntOrNull() ?: 200
    }

    private fun checkApiErrorRateBucket(bucketKey: String): Boolean {
        val now = System.currentTimeMillis()
        val current = apiErrorRateBuckets[bucketKey]
        if (current == null || (now - current.first) > API_ERROR_RATE_WINDOW_MS) {
            if (apiErrorRateBuckets.size > 500) apiErrorRateBuckets.clear()
            apiErrorRateBuckets[bucketKey] = now to 1
            return true
        }
        val next = current.second + 1
        apiErrorRateBuckets[bucketKey] = current.first to next
        return next <= API_ERROR_MAX_PER_BUCKET_PER_MIN
    }

    private fun enqueueApiHttpError(
        appName: String,
        method: String,
        rawPath: String,
        statusCode: Int,
        durationMs: Int,
        message: String
    ) {
        if (pendingApiErrors.size >= MAX_API_ERRORS_QUEUE_SIZE) return
        val cleanPath = rawPath.substringBefore("?").ifBlank { "/" }.take(255)
        val bucketKey = "http|$appName|$statusCode|$cleanPath"
        if (!checkApiErrorRateBucket(bucketKey)) return
        pendingApiErrors.offer(
            EmbeddedDatabaseEngine.AnalyticsApiErrorRow(
                appName = appName,
                source = "http",
                method = method.uppercase().take(12),
                path = cleanPath,
                statusCode = statusCode,
                durationMs = durationMs.coerceAtLeast(0),
                message = message.replace(Regex("[\\u0000-\\u001F\\u007F]"), " ").trim().take(400),
                createdAtSec = System.currentTimeMillis() / 1000L
            )
        )
    }

    private fun maybeEnqueueRuntimeErrorFromLog(appName: String, cleanLine: String) {
        if (pendingApiErrors.size >= MAX_API_ERRORS_QUEUE_SIZE) return
        val lower = cleanLine.lowercase()
        val isWatchdogCrash = cleanLine.contains("[CPS-Watchdog]") &&
            (lower.contains("cayó") || lower.contains("reiniciando") || lower.contains("agotó") || lower.contains("error"))
        val isRuntimeErr = cleanLine.contains("❌") ||
            isWatchdogCrash ||
            lower.contains("unhandled") ||
            lower.contains("fatal error") ||
            lower.contains("panic:") ||
            lower.contains("segmentation fault") ||
            lower.contains("sigsys") ||
            lower.contains("eaddrinuse") ||
            lower.contains("econnrefused") ||
            lower.contains("cannot find module") ||
            lower.contains("typeerror:") ||
            lower.contains("referenceerror:") ||
            lower.contains("syntaxerror:") ||
            lower.contains("exception:")
        if (!isRuntimeErr) return

        val msg = cleanLine.replace(Regex("^\\[\\d{2}:\\d{2}:\\d{2}\\]\\s*"), "").trim()
        val bucketKey = "rt|$appName|${msg.take(64)}"
        if (!checkApiErrorRateBucket(bucketKey)) return

        pendingApiErrors.offer(
            EmbeddedDatabaseEngine.AnalyticsApiErrorRow(
                appName = appName,
                source = "runtime",
                method = "PROC",
                path = "/runtime",
                statusCode = 500,
                durationMs = 0,
                message = msg.take(400),
                createdAtSec = System.currentTimeMillis() / 1000L
            )
        )
    }

    private fun computeDailyVisitorHash(ip: String, userAgent: String): String {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (today != analyticsSaltDate || analyticsDailySalt.isEmpty()) {
            analyticsSaltDate = today
            analyticsDailySalt = SecurityUtils.toHex(SecurityUtils.randomBytes(16))
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$analyticsDailySalt|$ip|$userAgent".toByteArray(Charsets.UTF_8))
        return SecurityUtils.toHex(digest)
    }

    private fun isLikelyBot(ua: String): Boolean {
        if (ua.isBlank()) return false
        val l = ua.lowercase()
        return l.contains("bot") || l.contains("crawler") || l.contains("spider") ||
            l.contains("curl/") || l.contains("wget/") || l.contains("python-requests") ||
            l.contains("headless") || l.contains("lighthouse") || l.contains("uptime")
    }

    private fun isTrackablePagePath(rawPath: String): Boolean {
        val lower = rawPath.lowercase()
        if (lower == ANALYTICS_SCRIPT_PATH || lower == ANALYTICS_COLLECT_PATH) return false
        if (lower == "/health" || lower == "/api/status" || lower == "/api/health" || lower == "/favicon.ico") return false
        val lastSeg = lower.substringAfterLast('/')
        if (lastSeg.contains('.')) {
            val ext = lastSeg.substringAfterLast('.')
            if (ext !in setOf("html", "htm", "php", "aspx")) return false
        }
        return true
    }

    private fun parseDeviceAndBrowser(ua: String): Pair<String, String> {
        val l = ua.lowercase()
        val device = when {
            l.contains("ipad") || l.contains("tablet") -> "tablet"
            l.contains("mobile") || l.contains("android") || l.contains("iphone") -> "mobile"
            else -> "desktop"
        }
        val browser = when {
            l.contains("edg/") -> "Edge"
            l.contains("opr/") || l.contains("opera") -> "Opera"
            l.contains("chrome") || l.contains("crios") -> "Chrome"
            l.contains("firefox") || l.contains("fxios") -> "Firefox"
            l.contains("safari") -> "Safari"
            else -> "Otro"
        }
        return device to browser
    }

    private fun extractReferrerHost(referer: String?, currentHost: String?): String {
        if (referer.isNullOrBlank()) return ""
        return runCatching {
            val refHost = URL(referer.trim()).host.lowercase()
            val curHost = currentHost?.substringBefore(':')?.lowercase().orEmpty()
            if (refHost.isEmpty() || refHost == curHost) "" else refHost
        }.getOrDefault("")
    }

    private fun maybeEnqueueGatewayPageview(
        appName: String,
        appInfo: JSONObject?,
        rawPath: String,
        headers: Map<String, String>,
        effectiveIp: String
    ) {
        if (!isAnalyticsEnabledForApp(appInfo)) return
        if (!isTrackablePagePath(rawPath)) return
        val ua = headers["user-agent"] ?: ""
        if (isLikelyBot(ua)) return
        if (pendingPageviews.size >= MAX_ANALYTICS_QUEUE_SIZE) return

        val (device, browser) = parseDeviceAndBrowser(ua)
        val country = headers["cf-ipcountry"]?.trim()?.uppercase()?.take(8).orEmpty()
        val refHost = extractReferrerHost(headers["referer"], headers["host"])
        val vHash = computeDailyVisitorHash(effectiveIp, ua)

        pendingPageviews.offer(
            EmbeddedDatabaseEngine.AnalyticsPageviewRow(
                appName = appName,
                path = rawPath.ifBlank { "/" }.take(255),
                referrer = refHost,
                country = country,
                device = device,
                browser = browser,
                visitorHash = vHash,
                createdAtSec = System.currentTimeMillis() / 1000L
            )
        )
    }

    private fun checkCollectRateLimit(ip: String): Boolean {
        val now = System.currentTimeMillis()
        val key = ip.ifBlank { "unknown" }
        val current = collectRateBuckets[key]
        if (current == null || (now - current.first) > COLLECT_RATE_WINDOW_MS) {
            if (collectRateBuckets.size > 1000) collectRateBuckets.clear()
            collectRateBuckets[key] = now to 1
            return true
        }
        val nextCount = current.second + 1
        collectRateBuckets[key] = current.first to nextCount
        return nextCount <= COLLECT_RATE_MAX_PER_MIN
    }

    private fun serveAnalyticsTrackerScript(out: OutputStream) {
        val script = """
            (function(){
              if(window.__CPS_TRACKER_INIT__)return;
              window.__CPS_TRACKER_INIT__=true;
              var cur=document.currentScript;
              var appName=(cur&&cur.getAttribute('data-cps-app'))||window.__CPS_APP_NAME__||'';
              var lastPath=window.location.pathname;
              function send(payload){
                try{
                  if(appName&&!payload.app)payload.app=appName;
                  var body=JSON.stringify(payload);
                  if(navigator.sendBeacon){
                    var blob=new Blob([body],{type:'application/json'});
                    if(navigator.sendBeacon('$ANALYTICS_COLLECT_PATH',blob))return;
                  }
                  if(window.fetch){
                    fetch('$ANALYTICS_COLLECT_PATH',{method:'POST',headers:{'Content-Type':'application/json'},body:body,keepalive:true}).catch(function(){});
                  }
                }catch(_e){}
              }
              window.CPS_TRACK=function(name,meta){
                if(!name)return;
                send({type:'event',name:String(name).slice(0,80),path:window.location.pathname,meta:meta||{}});
              };
              function onRoute(){
                var p=window.location.pathname;
                if(p===lastPath)return;
                lastPath=p;
                send({type:'pageview',path:p,referrer:document.referrer||''});
              }
              if(window.history&&window.history.pushState){
                var origPush=window.history.pushState;
                window.history.pushState=function(){
                  var r=origPush.apply(this,arguments);
                  onRoute();
                  return r;
                };
              }
              window.addEventListener('popstate',onRoute);
              document.addEventListener('click',function(ev){
                var el=ev.target&&ev.target.closest?ev.target.closest('[data-cps-event],[data-umami-event]'):null;
                if(!el)return;
                var evName=el.getAttribute('data-cps-event')||el.getAttribute('data-umami-event');
                if(!evName)return;
                var meta={};
                var attrs=el.attributes;
                for(var i=0;i<attrs.length;i++){
                  var a=attrs[i];
                  if(a.name.indexOf('data-cps-event-')===0){
                    meta[a.name.slice(15)]=a.value;
                  }else if(a.name.indexOf('data-umami-event-')===0){
                    meta[a.name.slice(17)]=a.value;
                  }
                }
                window.CPS_TRACK(evName,meta);
              },true);
            })();
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val hdr = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/javascript; charset=utf-8\r\n")
            append("Content-Length: ${script.size}\r\n")
            append("Cache-Control: public, max-age=3600\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(script)
    }

    private fun handleAnalyticsCollect(
        headers: Map<String, String>,
        effectiveIp: String,
        bodyBytes: ByteArray,
        out: OutputStream
    ) {
        if (!checkCollectRateLimit(effectiveIp)) {
            out.write("HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
            return
        }
        val ua = headers["user-agent"] ?: ""
        if (!isLikelyBot(ua) && bodyBytes.isNotEmpty()) {
            runCatching {
                val json = JSONObject(String(bodyBytes, Charsets.UTF_8))
                val type = json.optString("type", "event").lowercase()
                val reqPath = json.optString("path", "/").trim().ifEmpty { "/" }.take(255)
                val projects = loadSavedProjects()

                val explicitApp = json.optString("app", "").trim()
                val resolvedApp = when {
                    explicitApp.isNotEmpty() && SecurityUtils.isValidAppName(explicitApp) && projects.has(explicitApp) -> explicitApp
                    else -> {
                        val refPath = runCatching {
                            val ref = headers["referer"]
                            if (!ref.isNullOrBlank()) URL(ref).path.ifEmpty { "/" } else reqPath
                        }.getOrDefault(reqPath)
                        findMatchingAppForPath(projects, refPath)?.first
                            ?: findMatchingAppForPath(projects, "/")?.first
                    }
                }

                if (resolvedApp != null) {
                    val appInfo = projects.optJSONObject(resolvedApp)
                    if (isAnalyticsEnabledForApp(appInfo)) {
                        val vHash = computeDailyVisitorHash(effectiveIp, ua)
                        val nowSec = System.currentTimeMillis() / 1000L
                        if (type == "pageview") {
                            if (isTrackablePagePath(reqPath) && pendingPageviews.size < MAX_ANALYTICS_QUEUE_SIZE) {
                                val (device, browser) = parseDeviceAndBrowser(ua)
                                val country = headers["cf-ipcountry"]?.trim()?.uppercase()?.take(8).orEmpty()
                                val refHost = extractReferrerHost(
                                    json.optString("referrer", "").ifBlank { headers["referer"] },
                                    headers["host"]
                                )
                                pendingPageviews.offer(
                                    EmbeddedDatabaseEngine.AnalyticsPageviewRow(
                                        appName = resolvedApp,
                                        path = reqPath,
                                        referrer = refHost,
                                        country = country,
                                        device = device,
                                        browser = browser,
                                        visitorHash = vHash,
                                        createdAtSec = nowSec
                                    )
                                )
                            }
                        } else if (type == "event") {
                            val evName = json.optString("name", "").trim().take(80)
                            if (evName.isNotEmpty() && pendingEvents.size < MAX_ANALYTICS_QUEUE_SIZE) {
                                val metaObj = json.optJSONObject("meta") ?: JSONObject()
                                pendingEvents.offer(
                                    EmbeddedDatabaseEngine.AnalyticsEventRow(
                                        appName = resolvedApp,
                                        eventName = evName,
                                        path = reqPath,
                                        metaJson = metaObj.toString().take(512),
                                        visitorHash = vHash,
                                        createdAtSec = nowSec
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        out.write("HTTP/1.1 204 No Content\r\nAccess-Control-Allow-Origin: *\r\nCache-Control: no-store\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
    }
}
