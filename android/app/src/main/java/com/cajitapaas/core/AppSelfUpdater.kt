package com.cajitapaas.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.cajitapaas.BuildConfig
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Actualizador OTA in-app para CajitaPaaS (`com.cajitapaas`).
 *
 * - Consulta `version.json` en GitHub Releases.
 * - Compara `remoteVersionCode > BuildConfig.VERSION_CODE`.
 * - Descarga el APK en `cacheDir/updates/` y verifica obligatoriamente su SHA-256 en tiempo constante.
 * - Instala mediante `PackageInstaller` (con respaldo `FileProvider`) preservando intactos
 *   `filesDir/deployed_apps`, `mariadb_alpine` y `EncryptedSharedPreferences`.
 */
class AppSelfUpdater(private val context: Context) {

    companion object {
        private const val TAG = "CPSAppSelfUpdater"
        private const val ACTION_OTA_INSTALL_STATUS = "com.cajitapaas.ACTION_OTA_INSTALL_STATUS"
        private const val MAX_APK_BYTES = 250L * 1024L * 1024L
        private val SHA256_HEX_REGEX = Regex("^[a-fA-F0-9]{64}$")
        private val ALLOWED_APK_HOSTS = setOf(
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com"
        )
    }

    private val appContext = context.applicationContext
    private val installInProgress = AtomicBoolean(false)

    @Volatile
    var lastStatusMessage: String = "Listo"
        private set

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { appContext.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    fun openInstallUnknownAppsSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${appContext.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        }
    }

    fun getCurrentSystemInfo(): JSONObject {
        return JSONObject()
            .put("packageName", appContext.packageName)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("canInstallPackages", canRequestPackageInstalls())
            .put("manifestUrl", BuildConfig.UPDATE_MANIFEST_URL)
            .put("installInProgress", installInProgress.get())
            .put("lastStatus", lastStatusMessage)
    }

    fun checkForUpdate(customManifestUrl: String? = null): JSONObject {
        val manifestUrl = (customManifestUrl?.trim()?.takeIf { it.isNotEmpty() } ?: BuildConfig.UPDATE_MANIFEST_URL)
        if (!manifestUrl.startsWith("https://", ignoreCase = true)) {
            throw IllegalArgumentException("La URL del manifiesto de actualización debe usar HTTPS.")
        }

        val conn = (URL(manifestUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "CajitaPaaS-Updater/${BuildConfig.VERSION_NAME} (Android ARM64)")
        }

        val bodyText = try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("No se pudo consultar el manifiesto OTA (HTTP ${conn.responseCode}).")
            }
            conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
        } finally {
            conn.disconnect()
        }

        val json = JSONObject(bodyText)
        val remoteCode = json.optInt("versionCode", 0)
        val remoteName = json.optString("versionName", "").trim()
        val apkUrl = json.optString("apkUrl", "").trim()
        val sha256 = json.optString("sha256", "").trim().lowercase()
        val changelog = json.optString("changelog", "").trim()
        val publishedAt = json.optString("publishedAt", "").trim()

        if (remoteCode <= 0 || apkUrl.isEmpty()) {
            throw IllegalStateException("El manifiesto version.json remoto está incompleto.")
        }

        val currentCode = BuildConfig.VERSION_CODE
        val updateAvailable = remoteCode > currentCode

        return JSONObject()
            .put("updateAvailable", updateAvailable)
            .put("currentVersionCode", currentCode)
            .put("currentVersionName", BuildConfig.VERSION_NAME)
            .put("remoteVersionCode", remoteCode)
            .put("remoteVersionName", remoteName.ifEmpty { "1.0.$remoteCode" })
            .put("apkUrl", apkUrl)
            .put("sha256", sha256)
            .put("changelog", changelog)
            .put("publishedAt", publishedAt)
            .put("canInstallPackages", canRequestPackageInstalls())
            .put("manifestUrl", manifestUrl)
    }

    fun downloadAndInstallUpdate(customManifestUrl: String? = null): JSONObject {
        if (!installInProgress.compareAndSet(false, true)) {
            return JSONObject()
                .put("status", "in_progress")
                .put("message", "Ya hay una descarga/instalación OTA en curso.")
        }

        try {
            lastStatusMessage = "Verificando versión remota..."
            val check = checkForUpdate(customManifestUrl)
            if (!check.optBoolean("updateAvailable", false)) {
                lastStatusMessage = "Ya tenés la última versión (${BuildConfig.VERSION_NAME})."
                return JSONObject()
                    .put("status", "up_to_date")
                    .put("message", lastStatusMessage)
                    .put("updateInfo", check)
            }

            if (!canRequestPackageInstalls()) {
                openInstallUnknownAppsSettings()
                lastStatusMessage = "Se abrió Ajustes para autorizar instalación de paquetes."
                return JSONObject()
                    .put("status", "permission_required")
                    .put("message", "Autorizá 'Instalar apps desconocidas' para CajitaPaaS en tu celular y volvé a tocar Actualizar.")
                    .put("updateInfo", check)
            }

            val apkUrl = check.optString("apkUrl", "")
            val expectedSha256 = check.optString("sha256", "").lowercase()
            val remoteVersionName = check.optString("remoteVersionName", "latest")
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")

            if (!SHA256_HEX_REGEX.matches(expectedSha256)) {
                throw SecurityException("El release remoto no incluye un hash SHA-256 válido. Actualización abortada.")
            }

            val parsedApkUrl = URL(apkUrl)
            val manifestHost = URL(check.optString("manifestUrl")).host.lowercase()
            val apkHost = parsedApkUrl.host.lowercase()
            if (!apkUrl.startsWith("https://", ignoreCase = true) ||
                (!ALLOWED_APK_HOSTS.contains(apkHost) && apkHost != manifestHost)
            ) {
                throw SecurityException("Origen del APK no permitido: $apkHost")
            }

            val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            updatesDir.listFiles()?.forEach { old ->
                if (old.isFile && (old.name.endsWith(".apk") || old.name.endsWith(".tmp"))) {
                    runCatching { old.delete() }
                }
            }

            val tmpApk = File(updatesDir, "CajitaPaaS-$remoteVersionName.apk.tmp")
            val finalApk = File(updatesDir, "CajitaPaaS-$remoteVersionName.apk")

            lastStatusMessage = "Descargando CajitaPaaS $remoteVersionName..."
            downloadFileWithLimit(apkUrl, tmpApk, MAX_APK_BYTES)

            lastStatusMessage = "Verificando integridad SHA-256..."
            val actualSha256 = computeFileSha256Hex(tmpApk)
            val expectedBytes = SecurityUtils.fromHex(expectedSha256)
                ?: throw SecurityException("SHA-256 esperado inválido.")
            val actualBytes = SecurityUtils.fromHex(actualSha256)
                ?: throw SecurityException("Error calculando SHA-256 del APK descargado.")

            if (!MessageDigest.isEqual(expectedBytes, actualBytes)) {
                runCatching { tmpApk.delete() }
                throw SecurityException("Verificación SHA-256 fallida (esperado: $expectedSha256, recibido: $actualSha256). Archivo eliminado por seguridad.")
            }

            if (finalApk.exists()) finalApk.delete()
            if (!tmpApk.renameTo(finalApk)) {
                tmpApk.copyTo(finalApk, overwrite = true)
                tmpApk.delete()
            }

            lastStatusMessage = "Iniciando instalador de Android..."
            val launchedViaPackageInstaller = runCatching {
                installWithPackageInstaller(finalApk)
                true
            }.getOrElse { err ->
                Log.w(TAG, "PackageInstaller falló, usando respaldo FileProvider: ${err.message}")
                installWithFileProviderIntent(finalApk)
                false
            }

            lastStatusMessage = "Instalador lanzado (SHA-256 verificado). Confirmá en pantalla del celular."
            return JSONObject()
                .put("status", "installer_launched")
                .put("method", if (launchedViaPackageInstaller) "PackageInstaller" else "FileProvider")
                .put("sha256Verified", true)
                .put("sha256", actualSha256)
                .put("apkFile", finalApk.name)
                .put("message", lastStatusMessage)
                .put("updateInfo", check)
        } finally {
            installInProgress.set(false)
        }
    }

    private fun downloadFileWithLimit(urlStr: String, destFile: File, maxBytes: Long) {
        var currentUrl = urlStr
        var redirects = 0
        var conn: HttpURLConnection? = null
        while (redirects < 6) {
            val u = URL(currentUrl)
            if (!u.protocol.equals("https", ignoreCase = true)) {
                throw SecurityException("Redirección no-HTTPS bloqueada al descargar APK.")
            }
            val c = (u.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "CajitaPaaS-Updater/${BuildConfig.VERSION_NAME} (Android ARM64)")
            }
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Redirección HTTP sin Location.")
                currentUrl = URL(u, loc).toString()
                redirects++
                continue
            }
            conn = c
            break
        }

        val activeConn = conn ?: throw IllegalStateException("Demasiadas redirecciones descargando APK.")
        try {
            if (activeConn.responseCode !in 200..299) {
                throw IllegalStateException("Error descargando APK (HTTP ${activeConn.responseCode}).")
            }
            val contentLength = activeConn.contentLengthLong
            if (contentLength > maxBytes) {
                throw SecurityException("El APK supera el tamaño máximo permitido.")
            }
            var total = 0L
            val buf = ByteArray(32 * 1024)
            BufferedInputStream(activeConn.inputStream, 32 * 1024).use { input ->
                FileOutputStream(destFile).use { out ->
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        total += r
                        if (total > maxBytes) {
                            throw SecurityException("Descarga abortada: APK supera tamaño máximo permitido.")
                        }
                        out.write(buf, 0, r)
                    }
                    out.flush()
                }
            }
        } finally {
            activeConn.disconnect()
        }
    }

    private fun computeFileSha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val r = fis.read(buf)
                if (r <= 0) break
                md.update(buf, 0, r)
            }
        }
        return SecurityUtils.toHex(md.digest())
    }

    private fun installWithPackageInstaller(apkFile: File) {
        val installer = appContext.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(appContext.packageName)
            setSize(apkFile.length())
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)

        try {
            FileInputStream(apkFile).use { fis ->
                session.openWrite("base.apk", 0, apkFile.length()).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val r = fis.read(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                    }
                    session.fsync(out)
                }
            }

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent == null) return
                    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                    if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                        @Suppress("DEPRECATION")
                        val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                        } else {
                            intent.getParcelableExtra(Intent.EXTRA_INTENT)
                        }
                        if (confirmIntent != null) {
                            confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { appContext.startActivity(confirmIntent) }
                        }
                    } else {
                        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
                        Log.i(TAG, "PackageInstaller status=$status msg=$msg")
                        runCatching { appContext.unregisterReceiver(this) }
                    }
                }
            }

            val filter = IntentFilter(ACTION_OTA_INSTALL_STATUS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(receiver, filter)
            }

            val callbackIntent = Intent(ACTION_OTA_INSTALL_STATUS).setPackage(appContext.packageName)
            val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(appContext, sessionId, callbackIntent, piFlags)
            session.commit(pendingIntent.intentSender)
        } catch (e: Exception) {
            runCatching { session.abandon() }
            throw e
        } finally {
            runCatching { session.close() }
        }
    }

    private fun installWithFileProviderIntent(apkFile: File) {
        val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(intent)
    }
}
