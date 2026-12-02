package com.cajitapaas.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.system.Os
import android.util.Log
import androidx.core.app.NotificationCompat
import com.cajitapaas.R
import com.cajitapaas.ui.MainActivity
import kotlinx.coroutines.*
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

class PaaSRuntimeService : Service() {

    companion object {
        private const val TAG = "PaaSRuntimeService"
        private const val CHANNEL_ID = "cajita_paas_engine_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private val serviceJob = SupervisorJob()
    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Excepción no controlada en serviceScope", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob + coroutineExceptionHandler)

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var runtimeProcess: Process? = null
    private var cloudflaredProcess: Process? = null
    private var tunnelJob: Job? = null
    private var keepAliveJob: Job? = null
    private var embeddedServer: EmbeddedControlPlaneServer? = null
    private var networkFailoverManager: NetworkFailoverManager? = null
    @Volatile
    private var lastNotificationText: String = "Inicializando motor PaaS..."

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                runCatching {
                    wakeLock?.acquire(10 * 60 * 1000L)
                    if (wifiLock?.isHeld != true) wifiLock?.acquire()
                }
            }
        }
    }

    private fun ensureForegroundNotification(statusText: String) {
        lastNotificationText = statusText
        val notif = buildNotification(statusText)
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }.onFailure { err ->
            Log.w(TAG, "No se pudo promover a ForegroundService en este contexto: ${err.message}")
        }
    }

    override fun onCreate() {
        super.onCreate()
        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                File(filesDir, "last_crash.log").writeText(
                    "${java.util.Date()} [${thread.name}]\n${Log.getStackTraceString(throwable)}"
                )
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
        createNotificationChannel()
        ensureForegroundNotification("Inicializando motor PaaS...")
        acquireHardwareLocks()
        networkFailoverManager = NetworkFailoverManager(
            context = applicationContext,
            externalScope = serviceScope,
            onStateChanged = { state ->
                when (state) {
                    NetworkFailoverManager.FailoverState.DISABLED ->
                        updateNotification("Supervivencia Wi-Fi desactivada")
                    NetworkFailoverManager.FailoverState.NORMAL_WIFI_STA ->
                        updateNotification("Conectado al router Wi-Fi local")
                    NetworkFailoverManager.FailoverState.FAILOVER_SOFTAP_ACTIVE ->
                        updateNotification("Modo Emergencia: Zona Wi-Fi activa")
                    NetworkFailoverManager.FailoverState.PROBING_ROUTER_FAILBACK ->
                        updateNotification("Sondeando retorno del router Wi-Fi...")
                }
            }
        ).also {
            it.startMonitoring()
        }
        embeddedServer = EmbeddedControlPlaneServer(
            context = applicationContext,
            port = 4000,
            failoverManager = networkFailoverManager,
            onTunnelRestartRequested = { mode, token, customDomain ->
                restartTunnelBlocking(mode, token, customDomain)
            }
        ).also {
            it.start()
        }
        serviceScope.launch {
            configureRootPort80AndDnsIfAvailable()
        }
        ensureTunnelRunning()
        ensureKeepAliveRunning()
        val screenFilter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOffReceiver, screenFilter)
        }
    }

    private fun ensureKeepAliveRunning() {
        if (keepAliveJob?.isActive == true) return
        keepAliveJob = serviceScope.launch {
            while (isActive) {
                runCatching {
                    wakeLock?.acquire(10 * 60 * 1000L)
                    if (wifiLock?.isHeld != true) wifiLock?.acquire()
                    embeddedServer?.start()

                    // Pulso local y hacia el gateway Wi-Fi para evitar que el chip wlan0 entre en PS-Poll al apagar la pantalla
                    Socket().use { s ->
                        s.connect(InetSocketAddress("127.0.0.1", 4000), 400)
                    }
                    val lanIp = embeddedServer?.getDeviceLanIp() ?: ""
                    if (lanIp.startsWith("192.168.") || lanIp.startsWith("10.")) {
                        val gatewayIp = lanIp.substringBeforeLast(".") + ".1"
                        DatagramSocket().use { ds ->
                            ds.soTimeout = 200
                            val pkt = DatagramPacket(byteArrayOf(0), 1, InetAddress.getByName(gatewayIp), 53)
                            ds.send(pkt)
                        }
                    }
                }
                delay(5000L)
            }
        }
    }

    private fun ensureTunnelRunning() {
        if (tunnelJob?.isActive == true) return
        tunnelJob = serviceScope.launch {
            startBuiltInCloudflaredTunnelLoop()
        }
    }

    /**
     * Si el teléfono cuenta con Root (su), redirige el puerto 80 -> 8080 mediante iptables
     * para que `http://<IP_DEL_CELU>` (sin poner :8080 ni :3001) abra directamente el Frontend subido,
     * y asegura que exista `/etc/resolv.conf` para binarios estáticos Linux.
     */
    private suspend fun configureRootPort80AndDnsIfAvailable() {
        withContext(Dispatchers.IO) {
            runCatching {
                val cmd = buildString {
                    append("dumpsys deviceidle whitelist +com.cajitapaas 2>/dev/null || true; ")
                    append("cmd appops set com.cajitapaas RUN_IN_BACKGROUND allow 2>/dev/null || true; ")
                    append("cmd appops set com.cajitapaas RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true; ")
                    append("settings put global wifi_sleep_policy 2 2>/dev/null || true; ")
                    append("iw dev wlan0 set power_save off 2>/dev/null || true; ")
                    append("iptables -t nat -C PREROUTING -p tcp --dport 80 -j REDIRECT --to-port 8080 2>/dev/null || ")
                    append("iptables -t nat -A PREROUTING -p tcp --dport 80 -j REDIRECT --to-port 8080; ")
                    append("iptables -t nat -C OUTPUT -p tcp -d 127.0.0.1 --dport 80 -j REDIRECT --to-port 8080 2>/dev/null || ")
                    append("iptables -t nat -A OUTPUT -p tcp -d 127.0.0.1 --dport 80 -j REDIRECT --to-port 8080")
                }
                RootShellUtils.executeCommand(cmd, timeoutMs = 4000L)
            }
        }
    }

    /**
     * Genera un bundle PEM unificado (`cacerts.pem`) a partir de los certificados raíz del sistema Android
     * para que el binario estático Go `libcloudflared.so` pueda verificar TLS (`api.trycloudflare.com`).
     */
    private fun prepareAndroidCaBundle(): File? {
        val bundleFile = File(filesDir, "cacerts.pem")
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

    private fun restartTunnelBlocking(mode: String, token: String, customDomain: String): String? {
        val prefs = SecurePrefsManager.getPrefs(applicationContext)
        val enabled = prefs.getBoolean("tunnel_enabled", true)

        embeddedServer?.publicTunnelUrl = null
        embeddedServer?.tunnelLastError = null

        tunnelJob?.cancel()
        runCatching { cloudflaredProcess?.destroyForcibly() }
        cloudflaredProcess = null

        if (!enabled) {
            embeddedServer?.tunnelStatus = "disabled"
            embeddedServer?.appendTunnelLog("[CPS-Tunnel] ⏸️ Túnel público apagado por el usuario (Modo Solo Red Local Wi-Fi).")
            updateNotification("Online (Modo Solo Red Local Wi-Fi)")
            return null
        }

        embeddedServer?.tunnelStatus = "connecting"
        if (mode == "token" && customDomain.isNotBlank()) {
            val cleanDomain = customDomain.replace(Regex("^https?://", RegexOption.IGNORE_CASE), "").trimEnd('/')
            embeddedServer?.publicTunnelUrl = "https://$cleanDomain"
        }

        tunnelJob = serviceScope.launch {
            startBuiltInCloudflaredTunnelLoop()
        }

        // Esperar hasta 8 segundos a que cloudflared confirme la conexión (o publique la URL *.trycloudflare.com)
        repeat(16) {
            if (embeddedServer?.tunnelStatus == "online" || embeddedServer?.tunnelStatus == "error") {
                return embeddedServer?.publicTunnelUrl
            }
            if (mode != "token" && !embeddedServer?.publicTunnelUrl.isNullOrBlank()) {
                return embeddedServer?.publicTunnelUrl
            }
            Thread.sleep(500)
        }
        return embeddedServer?.publicTunnelUrl
    }

    private suspend fun startBuiltInCloudflaredTunnelLoop() {
        withContext(Dispatchers.IO) {
            val cloudflaredBin = File(applicationInfo.nativeLibraryDir, "libcloudflared.so")
            if (!cloudflaredBin.exists()) {
                embeddedServer?.tunnelStatus = "binary_missing"
                embeddedServer?.tunnelLastError = "Binario libcloudflared.so no encontrado en el paquete."
                return@withContext
            }

            val caBundle = prepareAndroidCaBundle()

            while (serviceScope.isActive) {
                val prefs = SecurePrefsManager.getPrefs(applicationContext)
                val enabled = prefs.getBoolean("tunnel_enabled", true)
                if (!enabled) {
                    embeddedServer?.tunnelStatus = "disabled"
                    embeddedServer?.publicTunnelUrl = null
                    delay(2500L)
                    continue
                }

                val mode = prefs.getString("tunnel_mode", "quick") ?: "quick"
                val savedToken = prefs.getString("tunnel_token", "")?.trim().orEmpty()
                val savedDomain = prefs.getString("tunnel_custom_domain", "")?.trim().orEmpty()
                val protocol = prefs.getString("tunnel_protocol", "http2")
                    ?.trim()
                    ?.lowercase()
                    ?.let { if (it == "quic") "quic" else "http2" }
                    ?: "http2"

                try {
                    runCatching { cloudflaredProcess?.destroyForcibly() }
                    embeddedServer?.tunnelStatus = "connecting"

                    val cleanDomain = savedDomain.replace(Regex("^https?://", RegexOption.IGNORE_CASE), "").trimEnd('/')
                    val args = if (mode == "token" && savedToken.isNotEmpty()) {
                        embeddedServer?.publicTunnelUrl = if (cleanDomain.isNotEmpty()) "https://$cleanDomain" else null
                        embeddedServer?.appendTunnelLog("[CPS-Tunnel] 🔐 Iniciando túnel con Token propio (protocolo: $protocol)...")
                        listOf(
                            cloudflaredBin.absolutePath,
                            "tunnel",
                            "--no-autoupdate",
                            "--protocol",
                            protocol,
                            "--edge-ip-version",
                            "4",
                            "run",
                            "--token",
                            savedToken
                        )
                    } else {
                        embeddedServer?.publicTunnelUrl = null
                        embeddedServer?.appendTunnelLog("[CPS-Tunnel] ⚡ Iniciando Quick Tunnel gratuito (*.trycloudflare.com, protocolo: $protocol)...")
                        listOf(
                            cloudflaredBin.absolutePath,
                            "tunnel",
                            "--no-autoupdate",
                            "--protocol",
                            protocol,
                            "--edge-ip-version",
                            "4",
                            "--url",
                            "http://127.0.0.1:${EmbeddedControlPlaneServer.GATEWAY_PORT}"
                        )
                    }

                    val pb = ProcessBuilder(args).redirectErrorStream(true)
                    val env = pb.environment()
                    env["HOME"] = filesDir.absolutePath
                    env["SSL_CERT_DIR"] = "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts"
                    if (caBundle != null) {
                        env["SSL_CERT_FILE"] = caBundle.absolutePath
                    }

                    val proc = pb.start()
                    cloudflaredProcess = proc

                    val regex = Regex("https://[a-zA-Z0-9-]+\\.trycloudflare\\.com")
                    proc.inputStream?.bufferedReader()?.useLines { lines ->
                        lines.forEach { line ->
                            Log.d(TAG, "[cloudflared] $line")
                            embeddedServer?.appendTunnelLog(line)

                            val match = regex.find(line)
                            if (match != null) {
                                val publicUrl = match.value
                                embeddedServer?.publicTunnelUrl = publicUrl
                                embeddedServer?.tunnelStatus = "online"
                                embeddedServer?.tunnelLastError = null
                                updateNotification("Online: $publicUrl")
                                Log.i(TAG, "Túnel Cloudflare activo en: $publicUrl")
                            } else if (line.contains("Registered tunnel connection", ignoreCase = true)) {
                                embeddedServer?.tunnelStatus = "online"
                                embeddedServer?.tunnelLastError = null
                                val activeLabel = if (cleanDomain.isNotEmpty()) "https://$cleanDomain" else "Túnel Token Cloudflare"
                                if (mode == "token" && cleanDomain.isNotEmpty()) {
                                    embeddedServer?.publicTunnelUrl = "https://$cleanDomain"
                                }
                                updateNotification("Online: $activeLabel")
                                Log.i(TAG, "Túnel Cloudflare Token conectado: $activeLabel")
                            } else if (
                                line.contains("Provided Tunnel token is not valid", ignoreCase = true) ||
                                line.contains("Unauthorized", ignoreCase = true) ||
                                line.contains("failed to unmarshal", ignoreCase = true)
                            ) {
                                embeddedServer?.tunnelStatus = "error"
                                embeddedServer?.tunnelLastError = "Token de Cloudflare inválido o rechazado: ${line.take(140)}"
                            } else if (line.contains("ERR", ignoreCase = true) || line.contains("failed to", ignoreCase = true)) {
                                embeddedServer?.tunnelLastError = line.take(180)
                            }
                        }
                    }

                    val exitCode = proc.waitFor()
                    Log.w(TAG, "Proceso Cloudflared terminó con código $exitCode. Reiniciando túnel en 3s...")
                    val stillEnabled = SecurePrefsManager.getPrefs(applicationContext).getBoolean("tunnel_enabled", true)
                    if (!stillEnabled) {
                        embeddedServer?.tunnelStatus = "disabled"
                        embeddedServer?.publicTunnelUrl = null
                    } else {
                        if (embeddedServer?.tunnelStatus != "error") {
                            embeddedServer?.tunnelStatus = "reconnecting"
                        }
                        if (mode != "token") {
                            embeddedServer?.publicTunnelUrl = null
                        }
                    }
                } catch (e: Exception) {
                    embeddedServer?.tunnelStatus = "error"
                    embeddedServer?.tunnelLastError = e.message
                    embeddedServer?.appendTunnelLog("[CPS-Tunnel] ❌ Excepción: ${e.message}")
                    Log.e(TAG, "Error en bucle de túnel Cloudflared", e)
                }

                if (!serviceScope.isActive) break
                delay(3000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForegroundNotification(lastNotificationText)
        serviceScope.launch {
            bootPaaSEngine()
        }
        // START_STICKY garantiza que Android recree el servicio si el LMK intenta matarlo
        return START_STICKY
    }

    private fun acquireHardwareLocks() {
        runCatching {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "CajitaPaaS::CpuEngineWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(10 * 60 * 1000L)
            }

            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val wifiLockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(wifiLockMode, "CajitaPaaS::LowLatencyIngressLock").apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "WakeLock (CPU) y WifiLock (Low Latency) adquiridos.")
        }.onFailure { err ->
            Log.w(TAG, "No se pudieron adquirir hardware locks: ${err.message}")
        }
    }

    private suspend fun bootPaaSEngine() = withContext(Dispatchers.IO) {
        runCatching {
            val tier = RootDetector.detectOptimalTier()
            Log.i(TAG, "Arquitectura detectada: $tier (Motor MariaDB Alpine ARM64 activo)")
            embeddedServer?.start()
            ensureTunnelRunning()
        }.onFailure { err ->
            Log.e(TAG, "Error en bootPaaSEngine", err)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "CajitaPaaS Runtime Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantiene vivo el clúster PaaS, Proxy Caddy y Túnel Seguro"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CPS · CajitaPaaS Engine")
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_cps_notification)
            .setContentIntent(openAppIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(statusText: String) {
        lastNotificationText = statusText
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(statusText))
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // android:stopWithTask="false" + START_STICKY mantienen el servicio sin forzar un
        // startForegroundService() en segundo plano (que en Android 14/15 lanza ForegroundServiceStartNotAllowedException).
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenOffReceiver) }
        tunnelJob?.cancel()
        networkFailoverManager?.stopMonitoring()
        serviceJob.cancel()
        embeddedServer?.stop()
        runCatching { cloudflaredProcess?.destroyForcibly() }
        cloudflaredProcess = null
        runtimeProcess?.destroy()
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

