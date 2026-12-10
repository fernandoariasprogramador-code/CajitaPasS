package com.cajitapaas.core

import android.content.Context
import android.system.Os
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * Motor de Base de Datos Real basado en `mariadb:alpine` (ARM64 / aarch64) para CajitaPaaS (CPS):
 *
 * - Ejecuta el binario oficial `/usr/bin/mariadbd` de Alpine Linux (`libmariadbd.so`) mediante
 *   el linker `musl` (`libalpine_musl.so`) desde `nativeLibraryDir` (cumpliendo políticas SELinux W^X de Android 10+).
 * - Mantiene el demonio real `mariadbd` (InnoDB + catálogos `information_schema` reales) en `127.0.0.1:13307`
 *   y socket Unix local.
 * - Expone los puertos TCP `0.0.0.0:3306` (estándar) y `0.0.0.0:13306` hacia DBeaver / MySQL Workbench / Apps
 *   mediante un puente TCP binario directo hacia `127.0.0.1:13307`, sin emulación ni SQLite.
 */
class EmbeddedDatabaseEngine(private val context: Context) {

    companion object {
        private const val TAG = "CPSMariaDbAlpine"
        const val STANDARD_PORT = 3306
        const val BRIDGE_PORT = 13306
        const val INTERNAL_MARIADB_PORT = 13307
        const val DEFAULT_DB_USER = "cajita_admin"
        const val DEFAULT_DB_PASS = "cajitapaas2026"
        const val DEFAULT_DB_NAME = "cajitapaas"
        const val ANALYTICS_DB_NAME = "_cps_analytics"
        private const val BUNDLE_ASSET_NAME = "mariadb_alpine_bundle.zip"
        private const val BUNDLE_VERSION_MARKER = ".alpine_mariadb_v7_icu_ready"
        private const val DOTNET_BUNDLE_ASSET_NAME = "dotnet_alpine_bundle.zip"
        private const val DOTNET_VERSION_MARKER = ".alpine_dotnet10_v2_ready"
    }

    private val prefs by lazy {
        SecurePrefsManager.getPrefs(context)
    }

    private val mariadbRootDir by lazy {
        File(context.filesDir, "mariadb_alpine").apply { mkdirs() }
    }

    private val dotnetRootDir by lazy {
        File(context.filesDir, "dotnet_alpine").apply { mkdirs() }
    }

    private val dataDir by lazy {
        File(mariadbRootDir, "data")
    }

    private val shareDir by lazy {
        File(mariadbRootDir, "share")
    }

    private val libSymlinkDir by lazy {
        File(mariadbRootDir, "lib").apply { mkdirs() }
    }

    private val icuDataDir by lazy {
        File(mariadbRootDir, "icu_data")
    }

    private val tmpDir by lazy {
        File(mariadbRootDir, "tmp").apply { mkdirs() }
    }

    private val socketFile by lazy {
        File(tmpDir, "mysql.sock")
    }

    private val pidFile by lazy {
        File(tmpDir, "mariadbd.pid")
    }

    private val myCnfFile by lazy {
        File(mariadbRootDir, "my.cnf")
    }

    private val executor = Executors.newCachedThreadPool()
    private val watchdogStarted = AtomicBoolean(false)

    @Volatile
    private var analyticsSchemaReady = false

    @Volatile
    private var mariadbProcess: Process? = null

    @Volatile
    var lastDaemonLog: String = "Inicializando motor MariaDB Alpine..."
        private set

    private var bridgeServerSocket: ServerSocket? = null
    private var standardServerSocket: ServerSocket? = null

    @Volatile
    var isBridgeEnabled: Boolean = false
        private set

    @Volatile
    var bridgeMode: String = "session"
        private set

    @Volatile
    var allowedIp: String? = null
        private set

    private val activeConnections = AtomicInteger(0)
    private val openSockets = ConcurrentHashMap.newKeySet<Socket>()

    init {
        executor.execute {
            runCatching {
                cleanupLegacySqliteFiles()
                ensureMariaDbDaemonRunning()
                // Activar el puente en 3306 y 13306 por defecto para evitar rechazos de conexión en DBeaver
                setBridgeState(enabled = true, mode = "session", allowedClientIp = null)
            }.onFailure { e ->
                lastDaemonLog = "Error inicializando MariaDB: ${e.message ?: e.javaClass.simpleName}"
                Log.e(TAG, "Error inicializando motor MariaDB Alpine", e)
            }
            startDaemonWatchdog()
        }
    }

    fun getDbUser(): String {
        return prefs.getString("db_custom_user", DEFAULT_DB_USER)?.takeIf { it.isNotBlank() } ?: DEFAULT_DB_USER
    }

    fun getDbPassword(): String {
        return prefs.getString("db_custom_pass", DEFAULT_DB_PASS)?.takeIf { it.isNotBlank() } ?: DEFAULT_DB_PASS
    }

    fun getActiveConnectionsCount(): Int = activeConnections.get()

    fun isDaemonHealthy(): Boolean {
        return isLocalPortOpen(INTERNAL_MARIADB_PORT, timeoutMs = 400)
    }

    fun getMariaDbProcessPid(): Int {
        val proc = mariadbProcess ?: return -1
        if (!proc.isAlive) return -1
        runCatching {
            val f = proc.javaClass.getDeclaredField("pid")
            f.isAccessible = true
            val p = f.getInt(proc)
            if (p > 0) return p
        }
        val m = Regex("pid=(\\d+)").find(proc.toString())
        return m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }

    fun getMariaDbDataSizeBytes(): Long {
        var total = 0L
        if (!dataDir.exists()) return 0L
        runCatching {
            dataDir.walkTopDown()
                .filter { !java.nio.file.Files.isSymbolicLink(it.toPath()) && it.isFile }
                .forEach { total += it.length() }
        }
        return total
    }

    fun getLibSearchPath(): String {
        ensureBundleExtracted()
        ensureLibrarySymlinks()
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        return "${libSymlinkDir.absolutePath}:$nativeLibDir"
    }

    fun getNodeGlobalModulesPath(): String {
        ensureBundleExtracted()
        return File(mariadbRootDir, "node_global/lib/node_modules").let {
            if (it.exists()) it.absolutePath else File(mariadbRootDir, "node_global/node_modules").absolutePath
        }
    }

    /**
     * Almacén compartido de dependencias NPM instaladas por el usuario (estilo store global).
     * Evita duplicar carpetas `node_modules` entre proyectos.
     */
    fun getSharedNodeModulesPath(): String {
        return File(context.filesDir, "cps_shared_node_modules/node_modules").apply { mkdirs() }.absolutePath
    }

    /**
     * Extrae bajo demanda el runtime de .NET 8 + ASP.NET Core 8 (ARM64 Alpine) y crea los
     * enlaces simbólicos de sus bibliotecas nativas (`*.so`) hacia `nativeLibraryDir`.
     */
    @Synchronized
    fun ensureDotnetRuntimeExtracted(): String? {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val dotnetBin = File(nativeLibDir, "libdotnet.so")
        if (!dotnetBin.exists()) {
            Log.w(TAG, "Binario libdotnet.so no disponible en $nativeLibDir")
            return null
        }

        val marker = File(dotnetRootDir, DOTNET_VERSION_MARKER)
        val sharedDir = File(dotnetRootDir, "shared/Microsoft.AspNetCore.App")
        val mapFile = File(dotnetRootDir, "dotnet_so_map.txt")

        if (!marker.exists() || !sharedDir.exists() || !mapFile.exists()) {
            Log.i(TAG, "Extrayendo entorno .NET 8 + ASP.NET Core 8 ARM64...")
            if (dotnetRootDir.exists()) dotnetRootDir.deleteRecursively()
            dotnetRootDir.mkdirs()

            val tempZip = File(context.cacheDir, "dotnet_bundle_${System.currentTimeMillis()}.zip")
            try {
                context.assets.open(DOTNET_BUNDLE_ASSET_NAME).use { input ->
                    FileOutputStream(tempZip).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                ZipFile(tempZip).use { zf ->
                    val buffer = ByteArray(32 * 1024)
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val cleanName = entry.name.replace('\\', '/').trimStart('/')
                        if (cleanName.isEmpty()) continue
                        val outFile = SecurityUtils.safeResolveWithin(dotnetRootDir, cleanName) ?: continue
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            zf.getInputStream(entry).use { inStream ->
                                FileOutputStream(outFile).use { fos ->
                                    while (true) {
                                        val len = inStream.read(buffer)
                                        if (len <= 0) break
                                        fos.write(buffer, 0, len)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error extrayendo bundle .NET 8: ${e.message}", e)
                return null
            } finally {
                runCatching { tempZip.delete() }
            }
            marker.writeText("alpine-dotnet8-arm64-ready")
        }

        // Enlazar `dotnet_alpine/dotnet` -> `nativeLibraryDir/libdotnet.so`
        runCatching {
            val linkBin = File(dotnetRootDir, "dotnet")
            if (java.nio.file.Files.isSymbolicLink(linkBin.toPath()) || linkBin.exists()) {
                linkBin.delete()
            }
            Os.symlink(dotnetBin.absolutePath, linkBin.absolutePath)
        }

        // Enlazar todas las librerías nativas .so de host/fxr y shared/* -> nativeLibraryDir/libdotnet_*.so
        if (mapFile.exists()) {
            runCatching {
                mapFile.readLines().forEach { line ->
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty() && trimmed.contains("=")) {
                        val relPath = trimmed.substringBefore("=").trim()
                        val apkSoName = trimmed.substringAfter("=").trim()
                        val targetSo = File(nativeLibDir, apkSoName)
                        val linkFile = File(dotnetRootDir, relPath)
                        if (targetSo.exists()) {
                            linkFile.parentFile?.mkdirs()
                            if (java.nio.file.Files.isSymbolicLink(linkFile.toPath()) || linkFile.exists()) {
                                linkFile.delete()
                            }
                            Os.symlink(targetSo.absolutePath, linkFile.absolutePath)
                        }
                    }
                }
            }
        }

        return dotnetRootDir.absolutePath
    }

    fun getInnoDbBufferPoolMb(): Int {
        return prefs.getInt("expert_innodb_buffer_mb", 32).coerceIn(16, 512)
    }

    @Synchronized
    fun applyInnoDbBufferPoolSize(bufferMb: Int) {
        val safeMb = bufferMb.coerceIn(16, 512)
        val oldMb = getInnoDbBufferPoolMb()
        prefs.edit().putInt("expert_innodb_buffer_mb", safeMb).apply()
        writeMyCnfConfiguration()
        if (oldMb != safeMb && mariadbProcess?.isAlive == true) {
            runCatching { mariadbProcess?.destroy() }
            mariadbProcess = null
            ensureMariaDbDaemonRunning()
        }
    }

    /**
     * Elimina cualquier resto antiguo de bases SQLite para evitar conflictos de almacenamiento.
     */
    private fun cleanupLegacySqliteFiles() {
        runCatching {
            val legacyDir = File(context.filesDir, "cps_databases")
            if (legacyDir.exists()) {
                legacyDir.deleteRecursively()
                Log.i(TAG, "Directorio legado SQLite eliminado correctamente.")
            }
        }
    }

    /**
     * Descomprime el datadir pre-inicializado y los archivos de sistema (`errmsg.sys`, `charsets`, `node_global`)
     * de `mariadb:alpine` desde los assets de la APK durante el primer arranque, preservando `data/` si ya existía.
     */
    @Synchronized
    private fun ensureBundleExtracted() {
        val marker = File(mariadbRootDir, BUNDLE_VERSION_MARKER)
        val mysqlSystemDir = File(dataDir, "mysql")
        val errmsgFile = File(shareDir, "english/errmsg.sys")
        val nodeGlobalDir = File(mariadbRootDir, "node_global/node_modules")
        val expressCheck = File(nodeGlobalDir, "express")
        val mariadbCheck = File(nodeGlobalDir, "mariadb")
        val icuCheck = icuDataDir.isDirectory && (icuDataDir.listFiles()?.any { it.name.endsWith(".dat") } == true)

        if (marker.exists() && mysqlSystemDir.exists() && errmsgFile.exists() && expressCheck.exists() && mariadbCheck.exists() && icuCheck) {
            tmpDir.mkdirs()
            ensureLibrarySymlinks()
            writeMyCnfConfiguration()
            return
        }

        val preserveExistingData = mysqlSystemDir.exists()
        Log.i(TAG, "Extrayendo entorno base MariaDB Alpine + Node.js ARM64 (preserveData=$preserveExistingData)...")
        runCatching { mariadbProcess?.destroyForcibly() }
        mariadbProcess = null

        if (!preserveExistingData && dataDir.exists()) dataDir.deleteRecursively()
        if (shareDir.exists()) shareDir.deleteRecursively()
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        if (icuDataDir.exists()) icuDataDir.deleteRecursively()
        File(mariadbRootDir, "node_global").let { if (it.exists()) it.deleteRecursively() }

        dataDir.mkdirs()
        shareDir.mkdirs()
        tmpDir.mkdirs()
        icuDataDir.mkdirs()

        // Descomprimir bundle desde assets usando ZipFile temporal (nativo C++, sin truncamiento y ultra rápido)
        val tempZip = File(context.cacheDir, "mariadb_bundle_${System.currentTimeMillis()}.zip")
        try {
            context.assets.open(BUNDLE_ASSET_NAME).use { input ->
                FileOutputStream(tempZip).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            ZipFile(tempZip).use { zf ->
                val buffer = ByteArray(32 * 1024)
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val cleanName = entry.name.replace('\\', '/').trimStart('/')
                    if (cleanName.isEmpty() || (preserveExistingData && cleanName.startsWith("data/"))) {
                        continue
                    }
                    val outFile = SecurityUtils.safeResolveWithin(mariadbRootDir, cleanName) ?: continue
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { inStream ->
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val len = inStream.read(buffer)
                                    if (len <= 0) break
                                    fos.write(buffer, 0, len)
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { tempZip.delete() }
        }

        ensureLibrarySymlinks()
        writeMyCnfConfiguration()
        marker.writeText("alpine-mariadb-arm64-v7-icu-ready")
        Log.i(TAG, "Entorno MariaDB Alpine + Node.js extraído con éxito en ${mariadbRootDir.absolutePath}")
    }

    fun getIcuDataPath(): String? {
        ensureBundleExtracted()
        val hasDat = icuDataDir.isDirectory && (icuDataDir.listFiles()?.any { it.name.endsWith(".dat") } == true)
        return if (hasDat) icuDataDir.absolutePath else null
    }

    /**
     * Crea enlaces simbólicos en `filesDir/mariadb_alpine/lib/<SONAME>` apuntando a los archivos
     * `libalpine_*.so` extraídos en `nativeLibraryDir` (contexto SELinux `apk_data_file`),
     * permitiendo que `ld-musl` cargue las librerías oficiales sin modificar las cabeceras ELF.
     */
    private fun ensureLibrarySymlinks() {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        libSymlinkDir.mkdirs()

        val mapFile = File(mariadbRootDir, "libs_map.txt")
        val assetLines = runCatching {
            context.assets.open("mariadb_libs_map.txt").bufferedReader().use { it.readLines() }
        }.getOrDefault(emptyList())
        val lines = if (assetLines.isNotEmpty()) {
            assetLines
        } else if (mapFile.exists()) {
            runCatching { mapFile.readLines() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || !trimmed.contains("=")) continue
            val soname = trimmed.substringBefore("=").trim()
            val apkSoName = trimmed.substringAfter("=").trim()
            val targetFile = File(nativeLibDir, apkSoName)
            val linkFile = File(libSymlinkDir, soname)
            runCatching {
                // deleteIfExists elimina también symlinks rotos tras una actualización OTA/reinstalación de APK
                // (cuando File.exists() devuelve false porque cambió nativeLibraryDir).
                java.nio.file.Files.deleteIfExists(linkFile.toPath())
                Os.symlink(targetFile.absolutePath, linkFile.absolutePath)
            }.onFailure { err ->
                Log.w(TAG, "No se pudo enlazar $soname -> ${targetFile.absolutePath}: ${err.message}")
            }
        }
    }

    private fun writeMyCnfConfiguration() {
        val bufferPoolMb = getInnoDbBufferPoolMb()
        val cnfContent = """
            [mysqld]
            datadir=${dataDir.absolutePath}
            lc-messages-dir=${shareDir.absolutePath}
            character-sets-dir=${File(shareDir, "charsets").absolutePath}
            tmpdir=${tmpDir.absolutePath}
            socket=${socketFile.absolutePath}
            pid-file=${pidFile.absolutePath}
            port=$INTERNAL_MARIADB_PORT
            bind-address=127.0.0.1
            skip-networking=0
            skip-name-resolve
            innodb-data-file-path=ibdata1:12M:autoextend
            innodb-log-file-size=8M
            innodb-buffer-pool-size=${bufferPoolMb}M
            loose-innodb-use-native-aio=0
            innodb-flush-method=fsync
            max-connections=60
            max-allowed-packet=64M
            character-set-server=utf8mb4
            collation-server=utf8mb4_general_ci
            default-storage-engine=InnoDB

            [client]
            port=$INTERNAL_MARIADB_PORT
            host=127.0.0.1
            socket=${socketFile.absolutePath}
            default-character-set=utf8mb4
        """.trimIndent()
        myCnfFile.writeText(cnfContent)
    }

    /**
     * Inicia el demonio real `mariadbd` de Alpine Linux si no está corriendo y espera hasta que acepte conexiones.
     */
    @Synchronized
    fun ensureMariaDbDaemonRunning(): Boolean {
        if (mariadbProcess?.isAlive == true && isLocalPortOpen(INTERNAL_MARIADB_PORT, timeoutMs = 300)) {
            return true
        }

        ensureBundleExtracted()

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val muslLinker = File(nativeLibDir, "libalpine_musl.so")
        val mariadbdBin = File(nativeLibDir, "libmariadbd.so")

        if (!muslLinker.exists() || !mariadbdBin.exists()) {
            val msg = "Binarios de MariaDB Alpine no encontrados en $nativeLibDir"
            lastDaemonLog = msg
            Log.e(TAG, msg)
            return false
        }

        runCatching { Os.chmod(muslLinker.absolutePath, 493) }
        runCatching { Os.chmod(mariadbdBin.absolutePath, 493) }

        // Limpiar sockets o locks huérfanos de cierres previos
        runCatching { if (socketFile.exists()) socketFile.delete() }
        runCatching { if (pidFile.exists()) pidFile.delete() }
        runCatching {
            val tcLog = File(dataDir, "tc.log")
            if (tcLog.exists() && tcLog.length() == 0L) tcLog.delete()
        }

        runCatching { mariadbProcess?.destroyForcibly() }

        val libSearchPath = "${libSymlinkDir.absolutePath}:$nativeLibDir"
        val args = listOf(
            muslLinker.absolutePath,
            "--library-path",
            libSearchPath,
            mariadbdBin.absolutePath,
            "--defaults-file=${myCnfFile.absolutePath}"
        )

        Log.i(TAG, "Iniciando demonio real MariaDB Alpine en 127.0.0.1:$INTERNAL_MARIADB_PORT...")
        val pb = ProcessBuilder(args)
            .directory(mariadbRootDir)
            .redirectErrorStream(true)

        val env = pb.environment()
        env["HOME"] = mariadbRootDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["LD_LIBRARY_PATH"] = libSearchPath

        val proc = pb.start()
        mariadbProcess = proc

        thread(name = "CPS-MariaDB-Logger", isDaemon = true) {
            runCatching {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        lastDaemonLog = line
                        Log.i(TAG, "[mariadbd] $line")
                    }
                }
            }
        }

        // Esperar hasta 15 segundos a que mariadbd abra el puerto 13307
        repeat(60) {
            if (isLocalPortOpen(INTERNAL_MARIADB_PORT, timeoutMs = 250)) {
                Log.i(TAG, "Demonio MariaDB Alpine listo y escuchando en 127.0.0.1:$INTERNAL_MARIADB_PORT")
                syncAdminUserCredentials()
                return true
            }
            if (!proc.isAlive) {
                Log.e(TAG, "El proceso mariadbd terminó prematuramente. Último log: $lastDaemonLog")
                return false
            }
            Thread.sleep(250)
        }

        Log.w(TAG, "Tiempo de espera agotado aguardando a mariadbd. Último log: $lastDaemonLog")
        return isLocalPortOpen(INTERNAL_MARIADB_PORT, timeoutMs = 300)
    }

    private fun startDaemonWatchdog() {
        if (!watchdogStarted.compareAndSet(false, true)) return
        thread(name = "CPS-MariaDB-Watchdog", isDaemon = true) {
            while (watchdogStarted.get()) {
                try {
                    Thread.sleep(5000L)
                    if (!isLocalPortOpen(INTERNAL_MARIADB_PORT, timeoutMs = 400)) {
                        Log.w(TAG, "Watchdog detectó MariaDB inactivo. Reiniciando demonio...")
                        ensureMariaDbDaemonRunning()
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "Error en Watchdog de MariaDB", e)
                }
            }
        }
    }

    private fun isLocalPortOpen(port: Int, timeoutMs: Int = 300): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private data class CliResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

    /**
     * Ejecuta una sentencia SQL contra el servidor real `mariadbd` utilizando el cliente oficial
     * `/usr/bin/mariadb` de Alpine (`libmariadb_cli.so`).
     */
    private fun runMariaDbCli(database: String?, sql: String): CliResult {
        if (!ensureMariaDbDaemonRunning()) {
            return CliResult(
                exitCode = 1,
                stdout = "",
                stderr = "El motor MariaDB Alpine no está disponible ($lastDaemonLog)"
            )
        }

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val muslLinker = File(nativeLibDir, "libalpine_musl.so")
        val mariadbCliBin = File(nativeLibDir, "libmariadb_cli.so")

        if (!mariadbCliBin.exists()) {
            return CliResult(1, "", "Cliente libmariadb_cli.so no encontrado en $nativeLibDir")
        }

        runCatching { Os.chmod(mariadbCliBin.absolutePath, 493) }

        val libSearchPath = "${libSymlinkDir.absolutePath}:$nativeLibDir"
        val args = mutableListOf(
            muslLinker.absolutePath,
            "--library-path",
            libSearchPath,
            mariadbCliBin.absolutePath,
            "--no-defaults",
            "--protocol=TCP",
            "-h",
            "127.0.0.1",
            "-P",
            INTERNAL_MARIADB_PORT.toString(),
            "-u",
            "root",
            "--default-character-set=utf8mb4",
            "--batch",
            "--raw"
        )

        if (!database.isNullOrBlank()) {
            val safeDb = SecurityUtils.requireValidSqlIdentifier(database, "base de datos")
            args.add("-D")
            args.add(safeDb)
        }

        args.add("-e")
        args.add(sql)

        val pb = ProcessBuilder(args).directory(mariadbRootDir)
        val env = pb.environment()
        env["HOME"] = mariadbRootDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["LD_LIBRARY_PATH"] = libSearchPath
        env["MYSQL_PWD"] = DEFAULT_DB_PASS

        val proc = pb.start()
        val stdoutFuture = executor.submit<String> {
            proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
        }
        val stderrFuture = executor.submit<String> {
            proc.errorStream.bufferedReader(Charsets.UTF_8).readText()
        }

        val finished = proc.waitFor(20, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return CliResult(1, "", "Tiempo de espera agotado ejecutando consulta en MariaDB.")
        }

        val outText = runCatching { stdoutFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("")
        val errText = runCatching { stderrFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("")
        return CliResult(proc.exitValue(), outText, errText)
    }

    private fun escapeSqlLiteral(value: String): String {
        return value
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\u0000", "")
            .replace("\r", "")
            .replace("\n", "")
    }

    /**
     * Sincroniza el usuario administrador (`cajita_admin`) y su contraseña con el servidor real MariaDB,
     * otorgándole el 100% de privilegios DBA (`GRANT ALL PRIVILEGES ON *.* WITH GRANT OPTION`).
     */
    fun syncAdminUserCredentials() {
        val rawUser = getDbUser()
        val user = runCatching { SecurityUtils.requireValidSqlIdentifier(rawUser, "usuario") }
            .getOrDefault(DEFAULT_DB_USER)
        val pass = escapeSqlLiteral(getDbPassword())
        val sql = """
            CREATE DATABASE IF NOT EXISTS `$DEFAULT_DB_NAME` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
            CREATE USER IF NOT EXISTS '$user'@'%' IDENTIFIED VIA mysql_native_password USING PASSWORD('$pass');
            ALTER USER '$user'@'%' IDENTIFIED VIA mysql_native_password USING PASSWORD('$pass');
            GRANT ALL PRIVILEGES ON *.* TO '$user'@'%' WITH GRANT OPTION;
            CREATE USER IF NOT EXISTS '$user'@'127.0.0.1' IDENTIFIED VIA mysql_native_password USING PASSWORD('$pass');
            ALTER USER '$user'@'127.0.0.1' IDENTIFIED VIA mysql_native_password USING PASSWORD('$pass');
            GRANT ALL PRIVILEGES ON *.* TO '$user'@'127.0.0.1' WITH GRANT OPTION;
            CREATE USER IF NOT EXISTS '$user'@'localhost' IDENTIFIED VIA mysql_native_password USING PASSWORD('$pass');
            ALTER USER '$user'@'localhost' IDENTIFIED VIA mysql_native_password USING PASSWORD('$pass');
            GRANT ALL PRIVILEGES ON *.* TO '$user'@'localhost' WITH GRANT OPTION;
            FLUSH PRIVILEGES;
        """.trimIndent()
        val res = runMariaDbCli(null, sql)
        if (res.exitCode != 0) {
            Log.w(TAG, "Advertencia sincronizando credenciales DBA en MariaDB: ${res.stderr}")
        }
    }

    private fun sanitizeDbName(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return DEFAULT_DB_NAME
        return SecurityUtils.requireValidSqlIdentifier(trimmed, "nombre de base de datos")
    }

    fun listUserDatabases(): List<String> {
        val dbListRes = runMariaDbCli(null, "SHOW DATABASES;")
        if (dbListRes.exitCode != 0) return emptyList()
        val systemSchemas = setOf("information_schema", "performance_schema", "mysql", "sys", ANALYTICS_DB_NAME)
        val lines = dbListRes.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val dbNames = if (lines.size > 1) lines.drop(1) else emptyList()
        return dbNames.filter { !systemSchemas.contains(it.lowercase()) }
    }

    fun listDatabasesJson(): JSONArray {
        val arr = JSONArray()
        val dbListRes = runMariaDbCli(null, "SHOW DATABASES;")
        if (dbListRes.exitCode != 0) {
            Log.w(TAG, "Error listando bases de datos en MariaDB: ${dbListRes.stderr}")
            return arr
        }

        val systemSchemas = setOf("information_schema", "performance_schema", "mysql", "sys", ANALYTICS_DB_NAME)
        val lines = dbListRes.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val dbNames = if (lines.size > 1) lines.drop(1) else emptyList()

        for (dbName in dbNames) {
            if (systemSchemas.contains(dbName.lowercase())) continue
            val tablesArr = JSONArray()
            val tblRes = runMariaDbCli(dbName, "SHOW TABLES;")
            if (tblRes.exitCode == 0) {
                val tblLines = tblRes.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
                for (tbl in tblLines.drop(1)) {
                    tablesArr.put(tbl)
                }
            }
            arr.put(
                JSONObject()
                    .put("name", dbName)
                    .put("isSystem", false)
                    .put("tables", tablesArr)
            )
        }
        return arr
    }

    fun createDatabase(dbName: String, appUser: String?, appPassword: String?): JSONObject {
        val safeName = sanitizeDbName(dbName)

        if (!appUser.isNullOrBlank() && !appPassword.isNullOrBlank()) {
            val safeUser = SecurityUtils.requireValidSqlIdentifier(appUser, "usuario de base de datos")
            if (safeUser.lowercase() in setOf("root", "mysql", "mariadb.sys", "mysql.sys")) {
                throw IllegalArgumentException("Usuario de base de datos reservado: $safeUser")
            }
            if (appPassword.length < 8) {
                throw IllegalArgumentException("La contraseña del usuario de BD debe tener al menos 8 caracteres.")
            }
            prefs.edit()
                .putString("db_custom_user", safeUser)
                .putString("db_custom_pass", appPassword)
                .apply()
        }

        val activeUser = runCatching {
            SecurityUtils.requireValidSqlIdentifier(getDbUser(), "usuario")
        }.getOrDefault(DEFAULT_DB_USER)
        val activePass = escapeSqlLiteral(getDbPassword())
        val safeValueLiteral = escapeSqlLiteral(safeName)

        val sql = """
            CREATE DATABASE IF NOT EXISTS `$safeName` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
            CREATE TABLE IF NOT EXISTS `$safeName`.`info_sistema` (
                `id` INT AUTO_INCREMENT PRIMARY KEY,
                `clave` VARCHAR(128) NOT NULL,
                `valor` TEXT NOT NULL,
                `creado_en` TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
            INSERT INTO `$safeName`.`info_sistema` (`clave`, `valor`) VALUES ('base_creada', '$safeValueLiteral');
            CREATE USER IF NOT EXISTS '$activeUser'@'%' IDENTIFIED VIA mysql_native_password USING PASSWORD('$activePass');
            ALTER USER '$activeUser'@'%' IDENTIFIED VIA mysql_native_password USING PASSWORD('$activePass');
            GRANT ALL PRIVILEGES ON *.* TO '$activeUser'@'%' WITH GRANT OPTION;
            CREATE USER IF NOT EXISTS '$activeUser'@'127.0.0.1' IDENTIFIED VIA mysql_native_password USING PASSWORD('$activePass');
            ALTER USER '$activeUser'@'127.0.0.1' IDENTIFIED VIA mysql_native_password USING PASSWORD('$activePass');
            GRANT ALL PRIVILEGES ON *.* TO '$activeUser'@'127.0.0.1' WITH GRANT OPTION;
            CREATE USER IF NOT EXISTS '$activeUser'@'localhost' IDENTIFIED VIA mysql_native_password USING PASSWORD('$activePass');
            ALTER USER '$activeUser'@'localhost' IDENTIFIED VIA mysql_native_password USING PASSWORD('$activePass');
            GRANT ALL PRIVILEGES ON *.* TO '$activeUser'@'localhost' WITH GRANT OPTION;
            FLUSH PRIVILEGES;
        """.trimIndent()

        val res = runMariaDbCli(null, sql)
        if (res.exitCode != 0) {
            throw IllegalStateException(res.stderr.trim().ifEmpty { "Error creando base de datos en MariaDB" })
        }

        return JSONObject()
            .put("message", "Base de datos '$safeName' creada con éxito en MariaDB Alpine.")
            .put("database", safeName)
            .put("user", getDbUser())
    }

    fun executeSqlJson(database: String, sql: String): JSONObject {
        val safeDb = sanitizeDbName(database)
        val trimmedSql = sql.trim()
        val cols = JSONArray()
        val rows = JSONArray()

        val res = runMariaDbCli(safeDb, trimmedSql)
        if (res.exitCode != 0) {
            val cleanErr = res.stderr.lines()
                .filterNot { it.contains("Warning:", ignoreCase = true) }
                .joinToString("\n")
                .trim()
            throw IllegalStateException(cleanErr.ifEmpty { "Error ejecutando sentencia SQL en MariaDB" })
        }

        val rawLines = res.stdout.lines().filter { it.isNotEmpty() }
        if (rawLines.isNotEmpty()) {
            val headers = rawLines.first().split('\t')
            for (h in headers) {
                cols.put(h)
            }
            val dataLines = rawLines.drop(1).take(500)
            for (line in dataLines) {
                val values = line.split('\t')
                val rowObj = JSONObject()
                for (i in headers.indices) {
                    val v = values.getOrNull(i)
                    if (v == null || v == "NULL") {
                        rowObj.put(headers[i], JSONObject.NULL)
                    } else {
                        rowObj.put(headers[i], v)
                    }
                }
                rows.put(rowObj)
            }
        } else {
            cols.put("resultado")
            rows.put(JSONObject().put("resultado", "Sentencia ejecutada correctamente en '$safeDb' (MariaDB Alpine)"))
        }

        return JSONObject()
            .put("database", safeDb)
            .put("columns", cols)
            .put("rows", rows)
    }

    /**
     * Genera un volcado completo `.sql` (estructura DDL + datos INSERT) de la base de datos indicada.
     */
    fun exportDatabaseSql(database: String): JSONObject {
        val safeDb = sanitizeDbName(database)
        val tblRes = runMariaDbCli(safeDb, "SHOW TABLES;")
        if (tblRes.exitCode != 0) {
            throw IllegalStateException(tblRes.stderr.trim().ifEmpty { "No se pudo acceder a la base '$safeDb'" })
        }

        val tblLines = tblRes.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val tables = if (tblLines.size > 1) tblLines.drop(1) else emptyList()

        val sb = StringBuilder()
        sb.append("-- ============================================================================\n")
        sb.append("-- CajitaPaaS (CPS) SQL Backup Dump\n")
        sb.append("-- Base de Datos: `$safeDb`\n")
        sb.append("-- Motor: MariaDB Alpine ARM64 (InnoDB)\n")
        sb.append("-- Fecha: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}\n")
        sb.append("-- ============================================================================\n\n")
        sb.append("SET FOREIGN_KEY_CHECKS=0;\n")
        sb.append("SET SQL_MODE=\"NO_AUTO_VALUE_ON_ZERO\";\n")
        sb.append("CREATE DATABASE IF NOT EXISTS `$safeDb` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;\n")
        sb.append("USE `$safeDb`;\n\n")

        var totalRowsExported = 0

        for (tbl in tables) {
            val cleanTbl = tbl.replace("`", "")
            val createRes = runMariaDbCli(safeDb, "SHOW CREATE TABLE `$cleanTbl`;")
            if (createRes.exitCode == 0 && createRes.stdout.isNotBlank()) {
                val afterHeader = createRes.stdout.substringAfter('\n', "")
                val ddl = afterHeader.substringAfter('\t', "").trim()
                if (ddl.isNotEmpty()) {
                    sb.append("-- --------------------------------------------------------\n")
                    sb.append("-- Estructura de tabla para `$cleanTbl`\n")
                    sb.append("-- --------------------------------------------------------\n")
                    sb.append("DROP TABLE IF EXISTS `$cleanTbl`;\n")
                    sb.append(ddl).append(";\n\n")
                }
            }

            val colsRes = runMariaDbCli(safeDb, "SHOW COLUMNS FROM `$cleanTbl`;")
            if (colsRes.exitCode == 0) {
                val colLines = colsRes.stdout.lines().filter { it.isNotBlank() }
                val colNames = colLines.drop(1).map { it.substringBefore('\t').trim() }.filter { it.isNotEmpty() }
                if (colNames.isNotEmpty()) {
                    val quoteExpr = colNames.joinToString(", ', ', ") { col ->
                        "COALESCE(QUOTE(`" + col.replace("`", "") + "`), 'NULL')"
                    }
                    val dataSql = "SELECT CONCAT('(', $quoteExpr, ')') AS row_tuple FROM `$cleanTbl`;"
                    val dataRes = runMariaDbCli(safeDb, dataSql)
                    if (dataRes.exitCode == 0) {
                        val tupleLines = dataRes.stdout.lines().filter { it.isNotBlank() }.drop(1)
                        if (tupleLines.isNotEmpty()) {
                            totalRowsExported += tupleLines.size
                            val colHeader = colNames.joinToString(", ") { "`${it.replace("`", "")}`" }
                            sb.append("-- Volcado de datos para la tabla `$cleanTbl` (${tupleLines.size} filas)\n")
                            for (chunk in tupleLines.chunked(100)) {
                                sb.append("INSERT INTO `$cleanTbl` ($colHeader) VALUES\n")
                                sb.append(chunk.joinToString(",\n"))
                                sb.append(";\n")
                            }
                            sb.append("\n")
                        }
                    }
                }
            }
        }

        sb.append("SET FOREIGN_KEY_CHECKS=1;\n")

        return JSONObject()
            .put("status", "success")
            .put("database", safeDb)
            .put("filename", "${safeDb}_backup.sql")
            .put("tablesCount", tables.size)
            .put("rowsCount", totalRowsExported)
            .put("sql", sb.toString())
    }

    /**
     * Importa y ejecuta un script o volcado `.sql` completo dentro de la base de datos seleccionada
     * (creándola primero si no existía).
     */
    fun importDatabaseSql(database: String, sqlScript: String): JSONObject {
        val safeDb = sanitizeDbName(database)
        val trimmedScript = sqlScript.trim()
        if (trimmedScript.isEmpty()) {
            throw IllegalArgumentException("El contenido del archivo .SQL está vacío.")
        }

        if (!ensureMariaDbDaemonRunning()) {
            throw IllegalStateException("El motor MariaDB Alpine no está activo ($lastDaemonLog)")
        }

        // Asegurar que la base de datos destino exista antes de importar
        createDatabase(safeDb, null, null)

        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val muslLinker = File(nativeLibDir, "libalpine_musl.so")
        val mariadbCliBin = File(nativeLibDir, "libmariadb_cli.so")
        if (!mariadbCliBin.exists()) {
            throw IllegalStateException("Cliente libmariadb_cli.so no encontrado")
        }
        runCatching { Os.chmod(mariadbCliBin.absolutePath, 493) }

        val tempSqlFile = File(tmpDir, "import_${System.currentTimeMillis()}_${System.nanoTime()}.sql")
        try {
            tempSqlFile.writeText(trimmedScript, Charsets.UTF_8)

            val libSearchPath = "${libSymlinkDir.absolutePath}:$nativeLibDir"
            val args = listOf(
                muslLinker.absolutePath,
                "--library-path",
                libSearchPath,
                mariadbCliBin.absolutePath,
                "--no-defaults",
                "--protocol=TCP",
                "-h",
                "127.0.0.1",
                "-P",
                INTERNAL_MARIADB_PORT.toString(),
                "-u",
                "root",
                "--default-character-set=utf8mb4",
                "-D",
                safeDb
            )

            val pb = ProcessBuilder(args)
                .directory(mariadbRootDir)
                .redirectInput(tempSqlFile)
            val env = pb.environment()
            env["HOME"] = mariadbRootDir.absolutePath
            env["TMPDIR"] = tmpDir.absolutePath
            env["LD_LIBRARY_PATH"] = libSearchPath
            env["MYSQL_PWD"] = DEFAULT_DB_PASS

            val proc = pb.start()
            val stdoutFuture = executor.submit<String> {
                proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            }
            val stderrFuture = executor.submit<String> {
                proc.errorStream.bufferedReader(Charsets.UTF_8).readText()
            }

            val finished = proc.waitFor(60, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                throw IllegalStateException("Tiempo de espera agotado (60s) importando el archivo SQL.")
            }

            val errText = runCatching { stderrFuture.get(2, TimeUnit.SECONDS) }.getOrDefault("")
            if (proc.exitValue() != 0) {
                val cleanErr = errText.lines()
                    .filterNot { it.contains("Warning:", ignoreCase = true) }
                    .joinToString("\n")
                    .trim()
                throw IllegalStateException(cleanErr.ifEmpty { "Error al importar el script SQL (código ${proc.exitValue()})" })
            }

            return JSONObject()
                .put("status", "success")
                .put("database", safeDb)
                .put("message", "Archivo SQL importado correctamente en la base de datos '$safeDb'.")
        } finally {
            runCatching { tempSqlFile.delete() }
        }
    }

    /**
     * Inicia o detiene el puente TCP en `0.0.0.0:3306` y `0.0.0.0:13306` hacia el demonio real
     * `mariadbd` (`127.0.0.1:13307`).
     */
    @Synchronized
    fun setBridgeState(enabled: Boolean, mode: String = "session", allowedClientIp: String? = null) {
        bridgeMode = mode
        allowedIp = allowedClientIp

        if (!enabled) {
            stopBridge()
            return
        }

        ensureMariaDbDaemonRunning()

        if (isBridgeEnabled && standardServerSocket != null && !standardServerSocket!!.isClosed) {
            return
        }

        stopBridge()
        isBridgeEnabled = true

        // 1. Escuchar en el puerto estándar 3306
        thread(name = "CPS-MariaDB-Proxy-$STANDARD_PORT") {
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), STANDARD_PORT), 50)
                standardServerSocket = server
                Log.i(TAG, "Puerto estándar MariaDB activo en 0.0.0.0:$STANDARD_PORT -> 127.0.0.1:$INTERNAL_MARIADB_PORT")

                while (isBridgeEnabled && !server.isClosed) {
                    val client = server.accept() ?: break
                    executor.execute { handleBridgeClient(client) }
                }
            } catch (e: Exception) {
                if (isBridgeEnabled) {
                    Log.w(TAG, "No se pudo enlazar el puerto estándar $STANDARD_PORT: ${e.message}")
                }
            }
        }

        // 2. Escuchar también en el puerto alternativo 13306 por compatibilidad
        thread(name = "CPS-MariaDB-Proxy-$BRIDGE_PORT") {
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), BRIDGE_PORT), 50)
                bridgeServerSocket = server
                Log.i(TAG, "Puente alternativo MariaDB activo en 0.0.0.0:$BRIDGE_PORT -> 127.0.0.1:$INTERNAL_MARIADB_PORT")

                while (isBridgeEnabled && !server.isClosed) {
                    val client = server.accept() ?: break
                    executor.execute { handleBridgeClient(client) }
                }
            } catch (e: Exception) {
                if (isBridgeEnabled) {
                    Log.e(TAG, "Error en servidor puente MariaDB ($BRIDGE_PORT): ${e.message}")
                }
            }
        }
    }

    @Synchronized
    fun stopBridge() {
        isBridgeEnabled = false
        runCatching { standardServerSocket?.close() }
        standardServerSocket = null
        runCatching { bridgeServerSocket?.close() }
        bridgeServerSocket = null
        for (sock in openSockets) {
            runCatching { sock.close() }
        }
        openSockets.clear()
        activeConnections.set(0)
    }

    @Synchronized
    fun restartDaemon(): JSONObject {
        runCatching {
            mariadbProcess?.let { proc ->
                proc.destroy()
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
        mariadbProcess = null
        analyticsSchemaReady = false
        val ok = ensureMariaDbDaemonRunning()
        if (ok) {
            setBridgeState(enabled = true, mode = bridgeMode, allowedClientIp = allowedIp)
        }
        startDaemonWatchdog()
        return JSONObject()
            .put("healthy", ok && isDaemonHealthy())
            .put("pid", getMariaDbProcessPid())
            .put("lastLog", lastDaemonLog)
    }

    fun shutdownEngine() {
        watchdogStarted.set(false)
        stopBridge()
        runCatching {
            mariadbProcess?.let { proc ->
                proc.destroy()
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
        mariadbProcess = null
    }

    /**
     * Conecta de forma transparente y binaria el socket entrante (DBeaver / App en puerto 3306 o 13306)
     * con el servidor real `mariadbd` en `127.0.0.1:13307`.
     */
    private fun handleBridgeClient(clientSocket: Socket) {
        val remoteIp = clientSocket.inetAddress?.hostAddress?.removePrefix("::ffff:") ?: ""
        val filterIp = allowedIp
        if (!filterIp.isNullOrBlank() && remoteIp != filterIp && remoteIp != "127.0.0.1") {
            Log.w(TAG, "Conexión rechazada desde IP no autorizada: $remoteIp (permitida: $filterIp)")
            runCatching { clientSocket.close() }
            return
        }

        if (!ensureMariaDbDaemonRunning()) {
            Log.e(TAG, "No se pudo atender conexión en 3306 porque mariadbd no está activo.")
            runCatching { clientSocket.close() }
            return
        }

        var backendSocket: Socket? = null
        openSockets.add(clientSocket)
        activeConnections.incrementAndGet()

        try {
            clientSocket.tcpNoDelay = true
            clientSocket.soTimeout = 0

            backendSocket = Socket()
            backendSocket.tcpNoDelay = true
            backendSocket.soTimeout = 0
            backendSocket.connect(InetSocketAddress("127.0.0.1", INTERNAL_MARIADB_PORT), 5000)
            openSockets.add(backendSocket)

            val clientIn = clientSocket.getInputStream()
            val clientOut = clientSocket.getOutputStream()
            val backendIn = backendSocket.getInputStream()
            val backendOut = backendSocket.getOutputStream()

            // Hilo para reenviar datos Cliente -> MariaDB
            val upstreamJob = executor.submit {
                pipeStream(clientIn, backendOut)
                runCatching { backendSocket.shutdownOutput() }
            }

            // Hilo actual reenvía datos MariaDB -> Cliente
            pipeStream(backendIn, clientOut)
            runCatching { clientSocket.shutdownOutput() }
            runCatching { upstreamJob.get(2, TimeUnit.SECONDS) }
        } catch (e: Exception) {
            Log.d(TAG, "Sesión TCP MariaDB finalizada ($remoteIp): ${e.message}")
        } finally {
            openSockets.remove(clientSocket)
            backendSocket?.let {
                openSockets.remove(it)
                runCatching { it.close() }
            }
            activeConnections.decrementAndGet()
            runCatching { clientSocket.close() }
        }
    }

    private fun pipeStream(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(32 * 1024)
        try {
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: Exception) {
            // Cierre normal del stream
        }
    }

    // ========================================================================
    // ANALÍTICA WEB NATIVA (_cps_analytics EN MARIADB)
    // ========================================================================

    data class AnalyticsPageviewRow(
        val appName: String,
        val path: String,
        val referrer: String,
        val country: String,
        val device: String,
        val browser: String,
        val visitorHash: String,
        val createdAtSec: Long
    )

    data class AnalyticsEventRow(
        val appName: String,
        val eventName: String,
        val path: String,
        val metaJson: String,
        val visitorHash: String,
        val createdAtSec: Long
    )

    data class AnalyticsApiErrorRow(
        val appName: String,
        val source: String,
        val method: String,
        val path: String,
        val statusCode: Int,
        val durationMs: Int,
        val message: String,
        val createdAtSec: Long
    )

    private fun cleanAnalyticsValue(raw: String?, maxLen: Int): String {
        val cleaned = (raw ?: "")
            .replace('\t', ' ')
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
            .trim()
        val clipped = if (cleaned.length > maxLen) cleaned.substring(0, maxLen) else cleaned
        return escapeSqlLiteral(clipped)
    }

    @Synchronized
    fun ensureAnalyticsSchema(): Boolean {
        if (analyticsSchemaReady && isDaemonHealthy()) return true
        if (!ensureMariaDbDaemonRunning()) return false

        val sql = """
            CREATE DATABASE IF NOT EXISTS `$ANALYTICS_DB_NAME` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
            CREATE TABLE IF NOT EXISTS `$ANALYTICS_DB_NAME`.`cps_pageviews` (
                `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
                `app_name` VARCHAR(64) NOT NULL,
                `path` VARCHAR(255) NOT NULL,
                `referrer` VARCHAR(160) NOT NULL DEFAULT '',
                `country` VARCHAR(16) NOT NULL DEFAULT '',
                `device` VARCHAR(24) NOT NULL DEFAULT 'desktop',
                `browser` VARCHAR(32) NOT NULL DEFAULT 'Otro',
                `visitor_hash` CHAR(64) NOT NULL,
                `created_at` DATETIME NOT NULL,
                KEY `idx_pv_app_time` (`app_name`, `created_at`),
                KEY `idx_pv_time` (`created_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
            CREATE TABLE IF NOT EXISTS `$ANALYTICS_DB_NAME`.`cps_events` (
                `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
                `app_name` VARCHAR(64) NOT NULL,
                `event_name` VARCHAR(80) NOT NULL,
                `path` VARCHAR(255) NOT NULL DEFAULT '/',
                `meta_json` VARCHAR(512) NOT NULL DEFAULT '{}',
                `visitor_hash` CHAR(64) NOT NULL,
                `created_at` DATETIME NOT NULL,
                KEY `idx_ev_app_time` (`app_name`, `created_at`),
                KEY `idx_ev_app_name_time` (`app_name`, `event_name`, `created_at`),
                KEY `idx_ev_time` (`created_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
            CREATE TABLE IF NOT EXISTS `$ANALYTICS_DB_NAME`.`cps_api_errors` (
                `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
                `app_name` VARCHAR(64) NOT NULL,
                `source` VARCHAR(16) NOT NULL DEFAULT 'http',
                `method` VARCHAR(12) NOT NULL DEFAULT '',
                `path` VARCHAR(255) NOT NULL DEFAULT '/',
                `status_code` INT NOT NULL DEFAULT 500,
                `duration_ms` INT NOT NULL DEFAULT 0,
                `message` VARCHAR(512) NOT NULL DEFAULT '',
                `created_at` DATETIME NOT NULL,
                KEY `idx_err_app_time` (`app_name`, `created_at`),
                KEY `idx_err_status_time` (`status_code`, `created_at`),
                KEY `idx_err_time` (`created_at`)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
        """.trimIndent()

        val res = runMariaDbCli(null, sql)
        if (res.exitCode != 0) {
            Log.w(TAG, "No se pudo inicializar el esquema $ANALYTICS_DB_NAME: ${res.stderr}")
            return false
        }
        analyticsSchemaReady = true
        return true
    }

    fun insertAnalyticsBatch(
        pageviews: List<AnalyticsPageviewRow>,
        events: List<AnalyticsEventRow>,
        apiErrors: List<AnalyticsApiErrorRow> = emptyList()
    ): Boolean {
        if (pageviews.isEmpty() && events.isEmpty() && apiErrors.isEmpty()) return true
        if (!ensureAnalyticsSchema()) return false

        val sql = buildString {
            if (pageviews.isNotEmpty()) {
                append("INSERT INTO `cps_pageviews` (`app_name`,`path`,`referrer`,`country`,`device`,`browser`,`visitor_hash`,`created_at`) VALUES ")
                pageviews.forEachIndexed { idx, pv ->
                    if (idx > 0) append(',')
                    val app = cleanAnalyticsValue(pv.appName, 64)
                    val path = cleanAnalyticsValue(pv.path, 255)
                    val ref = cleanAnalyticsValue(pv.referrer, 160)
                    val country = cleanAnalyticsValue(pv.country, 16)
                    val device = cleanAnalyticsValue(pv.device, 24)
                    val browser = cleanAnalyticsValue(pv.browser, 32)
                    val vHash = cleanAnalyticsValue(pv.visitorHash, 64)
                    val ts = pv.createdAtSec.coerceAtLeast(0L)
                    append("('$app','$path','$ref','$country','$device','$browser','$vHash',FROM_UNIXTIME($ts))")
                }
                append(';')
            }
            if (events.isNotEmpty()) {
                append("INSERT INTO `cps_events` (`app_name`,`event_name`,`path`,`meta_json`,`visitor_hash`,`created_at`) VALUES ")
                events.forEachIndexed { idx, ev ->
                    if (idx > 0) append(',')
                    val app = cleanAnalyticsValue(ev.appName, 64)
                    val evName = cleanAnalyticsValue(ev.eventName, 80)
                    val path = cleanAnalyticsValue(ev.path, 255)
                    val meta = cleanAnalyticsValue(ev.metaJson, 512)
                    val vHash = cleanAnalyticsValue(ev.visitorHash, 64)
                    val ts = ev.createdAtSec.coerceAtLeast(0L)
                    append("('$app','$evName','$path','$meta','$vHash',FROM_UNIXTIME($ts))")
                }
                append(';')
            }
            if (apiErrors.isNotEmpty()) {
                append("INSERT INTO `cps_api_errors` (`app_name`,`source`,`method`,`path`,`status_code`,`duration_ms`,`message`,`created_at`) VALUES ")
                apiErrors.forEachIndexed { idx, err ->
                    if (idx > 0) append(',')
                    val app = cleanAnalyticsValue(err.appName, 64)
                    val src = cleanAnalyticsValue(err.source, 16)
                    val method = cleanAnalyticsValue(err.method, 12)
                    val path = cleanAnalyticsValue(err.path, 255)
                    val code = err.statusCode.coerceIn(0, 999)
                    val dur = err.durationMs.coerceAtLeast(0)
                    val msg = cleanAnalyticsValue(err.message, 512)
                    val ts = err.createdAtSec.coerceAtLeast(0L)
                    append("('$app','$src','$method','$path',$code,$dur,'$msg',FROM_UNIXTIME($ts))")
                }
                append(';')
            }
        }

        val res = runMariaDbCli(ANALYTICS_DB_NAME, sql)
        if (res.exitCode != 0) {
            Log.w(TAG, "Error guardando lote de analítica en MariaDB: ${res.stderr}")
            return false
        }
        return true
    }

    private fun queryAnalyticsRows(sql: String): List<List<String>> {
        val res = runMariaDbCli(ANALYTICS_DB_NAME, sql)
        if (res.exitCode != 0) return emptyList()
        val lines = res.stdout.lines().filter { it.isNotEmpty() }
        if (lines.size <= 1) return emptyList()
        return lines.drop(1).map { it.split('\t') }
    }

    fun queryAnalyticsSummary(appName: String?, range: String): JSONObject {
        if (!ensureAnalyticsSchema()) {
            throw IllegalStateException("MariaDB no está disponible para consultar analítica.")
        }

        val cleanRange = when (range.lowercase()) {
            "24h" -> "24h"
            "30d" -> "30d"
            else -> "7d"
        }
        val intervalSql = when (cleanRange) {
            "24h" -> "INTERVAL 24 HOUR"
            "30d" -> "INTERVAL 30 DAY"
            else -> "INTERVAL 7 DAY"
        }
        val bucketExpr = if (cleanRange == "24h") {
            "DATE_FORMAT(created_at, '%Y-%m-%d %H:00')"
        } else {
            "DATE_FORMAT(created_at, '%Y-%m-%d')"
        }

        val safeApp = appName?.trim()?.takeIf { it.isNotEmpty() && it != "all" }?.let {
            SecurityUtils.requireValidAppName(it)
        }
        val appFilter = if (safeApp != null) {
            "app_name = '${escapeSqlLiteral(safeApp)}' AND "
        } else {
            ""
        }

        val pvTotalsRow = queryAnalyticsRows(
            "SELECT COUNT(*), COUNT(DISTINCT visitor_hash) FROM `cps_pageviews` WHERE ${appFilter}created_at >= NOW() - $intervalSql;"
        ).firstOrNull()
        val totalViews = pvTotalsRow?.getOrNull(0)?.toLongOrNull() ?: 0L
        val uniqueVisitors = pvTotalsRow?.getOrNull(1)?.toLongOrNull() ?: 0L

        val evTotalsRow = queryAnalyticsRows(
            "SELECT COUNT(*) FROM `cps_events` WHERE ${appFilter}created_at >= NOW() - $intervalSql;"
        ).firstOrNull()
        val totalEvents = evTotalsRow?.getOrNull(0)?.toLongOrNull() ?: 0L

        val eventRate = if (totalViews > 0L) {
            kotlin.math.round((totalEvents.toDouble() / totalViews.toDouble()) * 1000.0) / 10.0
        } else 0.0

        // Serie temporal combinada (visitas + eventos)
        val seriesMap = linkedMapOf<String, Triple<Long, Long, Long>>()
        val pvSeriesRows = queryAnalyticsRows(
            "SELECT $bucketExpr AS b, COUNT(*), COUNT(DISTINCT visitor_hash) FROM `cps_pageviews` WHERE ${appFilter}created_at >= NOW() - $intervalSql GROUP BY b ORDER BY b ASC;"
        )
        for (r in pvSeriesRows) {
            val b = r.getOrNull(0)?.takeIf { it.isNotBlank() } ?: continue
            val v = r.getOrNull(1)?.toLongOrNull() ?: 0L
            val u = r.getOrNull(2)?.toLongOrNull() ?: 0L
            seriesMap[b] = Triple(v, u, 0L)
        }
        val evSeriesRows = queryAnalyticsRows(
            "SELECT $bucketExpr AS b, COUNT(*) FROM `cps_events` WHERE ${appFilter}created_at >= NOW() - $intervalSql GROUP BY b ORDER BY b ASC;"
        )
        for (r in evSeriesRows) {
            val b = r.getOrNull(0)?.takeIf { it.isNotBlank() } ?: continue
            val e = r.getOrNull(1)?.toLongOrNull() ?: 0L
            val prev = seriesMap[b] ?: Triple(0L, 0L, 0L)
            seriesMap[b] = Triple(prev.first, prev.second, e)
        }
        val seriesArr = JSONArray()
        seriesMap.keys.sorted().forEach { bucket ->
            val t = seriesMap[bucket] ?: Triple(0L, 0L, 0L)
            seriesArr.put(
                JSONObject()
                    .put("bucket", bucket)
                    .put("pageviews", t.first)
                    .put("uniques", t.second)
                    .put("events", t.third)
            )
        }

        val topPagesArr = JSONArray()
        queryAnalyticsRows(
            "SELECT path, COUNT(*) AS views, COUNT(DISTINCT visitor_hash) AS uniq FROM `cps_pageviews` WHERE ${appFilter}created_at >= NOW() - $intervalSql GROUP BY path ORDER BY views DESC LIMIT 10;"
        ).forEach { r ->
            topPagesArr.put(
                JSONObject()
                    .put("path", r.getOrNull(0) ?: "/")
                    .put("views", r.getOrNull(1)?.toLongOrNull() ?: 0L)
                    .put("uniques", r.getOrNull(2)?.toLongOrNull() ?: 0L)
            )
        }

        val topEventsArr = JSONArray()
        queryAnalyticsRows(
            "SELECT event_name, COUNT(*) AS clicks, COUNT(DISTINCT visitor_hash) AS uniq FROM `cps_events` WHERE ${appFilter}created_at >= NOW() - $intervalSql GROUP BY event_name ORDER BY clicks DESC LIMIT 10;"
        ).forEach { r ->
            topEventsArr.put(
                JSONObject()
                    .put("eventName", r.getOrNull(0) ?: "")
                    .put("clicks", r.getOrNull(1)?.toLongOrNull() ?: 0L)
                    .put("uniques", r.getOrNull(2)?.toLongOrNull() ?: 0L)
            )
        }

        val topReferrersArr = JSONArray()
        queryAnalyticsRows(
            "SELECT CASE WHEN referrer = '' THEN 'Directo / Sin referrer' ELSE referrer END AS ref_src, COUNT(*) AS views FROM `cps_pageviews` WHERE ${appFilter}created_at >= NOW() - $intervalSql GROUP BY ref_src ORDER BY views DESC LIMIT 8;"
        ).forEach { r ->
            topReferrersArr.put(
                JSONObject()
                    .put("referrer", r.getOrNull(0) ?: "Directo / Sin referrer")
                    .put("views", r.getOrNull(1)?.toLongOrNull() ?: 0L)
            )
        }

        val devicesArr = JSONArray()
        queryAnalyticsRows(
            "SELECT device, COUNT(*) AS views FROM `cps_pageviews` WHERE ${appFilter}created_at >= NOW() - $intervalSql GROUP BY device ORDER BY views DESC LIMIT 6;"
        ).forEach { r ->
            devicesArr.put(
                JSONObject()
                    .put("label", r.getOrNull(0) ?: "desktop")
                    .put("views", r.getOrNull(1)?.toLongOrNull() ?: 0L)
            )
        }

        val countriesArr = JSONArray()
        queryAnalyticsRows(
            "SELECT CASE WHEN country = '' THEN 'LAN / Local' ELSE country END AS ctry, COUNT(*) AS views FROM `cps_pageviews` WHERE ${appFilter}created_at >= NOW() - $intervalSql GROUP BY ctry ORDER BY views DESC LIMIT 8;"
        ).forEach { r ->
            countriesArr.put(
                JSONObject()
                    .put("label", r.getOrNull(0) ?: "LAN / Local")
                    .put("views", r.getOrNull(1)?.toLongOrNull() ?: 0L)
            )
        }

        val recentEventsArr = JSONArray()
        queryAnalyticsRows(
            "SELECT app_name, event_name, path, meta_json, DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') FROM `cps_events` WHERE ${appFilter}created_at >= NOW() - $intervalSql ORDER BY id DESC LIMIT 12;"
        ).forEach { r ->
            recentEventsArr.put(
                JSONObject()
                    .put("appName", r.getOrNull(0) ?: "")
                    .put("eventName", r.getOrNull(1) ?: "")
                    .put("path", r.getOrNull(2) ?: "/")
                    .put("metaJson", r.getOrNull(3) ?: "{}")
                    .put("createdAt", r.getOrNull(4) ?: "")
            )
        }

        return JSONObject()
            .put("app", safeApp ?: "all")
            .put("range", cleanRange)
            .put(
                "totals",
                JSONObject()
                    .put("pageviews", totalViews)
                    .put("uniqueVisitors", uniqueVisitors)
                    .put("events", totalEvents)
                    .put("eventRate", eventRate)
            )
            .put("series", seriesArr)
            .put("topPages", topPagesArr)
            .put("topEvents", topEventsArr)
            .put("topReferrers", topReferrersArr)
            .put("devices", devicesArr)
            .put("countries", countriesArr)
            .put("recentEvents", recentEventsArr)
    }

    fun queryApiErrors(appName: String?, range: String, level: String): JSONObject {
        if (!ensureAnalyticsSchema()) {
            throw IllegalStateException("MariaDB no está disponible para consultar logs de errores.")
        }

        val cleanRange = when (range.lowercase()) {
            "24h" -> "24h"
            "30d" -> "30d"
            else -> "7d"
        }
        val intervalSql = when (cleanRange) {
            "24h" -> "INTERVAL 24 HOUR"
            "30d" -> "INTERVAL 30 DAY"
            else -> "INTERVAL 7 DAY"
        }
        val cleanLevel = when (level.lowercase()) {
            "5xx" -> "5xx"
            "4xx" -> "4xx"
            "runtime" -> "runtime"
            else -> "all"
        }
        val safeApp = appName?.trim()?.takeIf { it.isNotEmpty() && it != "all" }?.let {
            SecurityUtils.requireValidAppName(it)
        }
        val appFilter = if (safeApp != null) {
            "app_name = '${escapeSqlLiteral(safeApp)}' AND "
        } else {
            ""
        }

        val countsRow = queryAnalyticsRows(
            """
            SELECT
              COUNT(*),
              COALESCE(SUM(CASE WHEN source = 'http' AND status_code >= 500 THEN 1 ELSE 0 END), 0),
              COALESCE(SUM(CASE WHEN source = 'http' AND status_code BETWEEN 400 AND 499 THEN 1 ELSE 0 END), 0),
              COALESCE(SUM(CASE WHEN source = 'runtime' THEN 1 ELSE 0 END), 0)
            FROM `cps_api_errors`
            WHERE ${appFilter}created_at >= NOW() - $intervalSql;
            """.trimIndent()
        ).firstOrNull()

        val levelClause = when (cleanLevel) {
            "5xx" -> "source = 'http' AND status_code >= 500 AND "
            "4xx" -> "source = 'http' AND status_code BETWEEN 400 AND 499 AND "
            "runtime" -> "source = 'runtime' AND "
            else -> ""
        }

        val errorsArr = JSONArray()
        queryAnalyticsRows(
            "SELECT id, app_name, source, method, path, status_code, duration_ms, message, DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') FROM `cps_api_errors` WHERE $appFilter${levelClause}created_at >= NOW() - $intervalSql ORDER BY id DESC LIMIT 60;"
        ).forEach { r ->
            errorsArr.put(
                JSONObject()
                    .put("id", r.getOrNull(0)?.toLongOrNull() ?: 0L)
                    .put("appName", r.getOrNull(1) ?: "")
                    .put("source", r.getOrNull(2) ?: "http")
                    .put("method", r.getOrNull(3) ?: "")
                    .put("path", r.getOrNull(4) ?: "/")
                    .put("statusCode", r.getOrNull(5)?.toIntOrNull() ?: 500)
                    .put("durationMs", r.getOrNull(6)?.toIntOrNull() ?: 0)
                    .put("message", r.getOrNull(7) ?: "")
                    .put("createdAt", r.getOrNull(8) ?: "")
            )
        }

        return JSONObject()
            .put("app", safeApp ?: "all")
            .put("range", cleanRange)
            .put("level", cleanLevel)
            .put(
                "totals",
                JSONObject()
                    .put("total", countsRow?.getOrNull(0)?.toLongOrNull() ?: 0L)
                    .put("count5xx", countsRow?.getOrNull(1)?.toLongOrNull() ?: 0L)
                    .put("count4xx", countsRow?.getOrNull(2)?.toLongOrNull() ?: 0L)
                    .put("countRuntime", countsRow?.getOrNull(3)?.toLongOrNull() ?: 0L)
            )
            .put("errors", errorsArr)
    }

    fun purgeAnalyticsData(appName: String?, olderThanDays: Int, target: String = "all"): JSONObject {
        if (!ensureAnalyticsSchema()) {
            return JSONObject().put("status", "skipped").put("message", "MariaDB no está disponible.")
        }
        val safeApp = appName?.trim()?.takeIf { it.isNotEmpty() && it != "all" }?.let {
            SecurityUtils.requireValidAppName(it)
        }
        val appClause = if (safeApp != null) "app_name = '${escapeSqlLiteral(safeApp)}'" else ""
        val timeClause = if (olderThanDays > 0) "created_at < NOW() - INTERVAL $olderThanDays DAY" else ""
        val whereSql = listOf(appClause, timeClause).filter { it.isNotEmpty() }.joinToString(" AND ")
        val fullWhere = if (whereSql.isNotEmpty()) " WHERE $whereSql" else ""

        val cleanTarget = target.lowercase()
        val sql = buildString {
            if (cleanTarget == "all" || cleanTarget == "traffic") {
                append("DELETE FROM `cps_pageviews`$fullWhere; DELETE FROM `cps_events`$fullWhere;")
            }
            if (cleanTarget == "all" || cleanTarget == "errors") {
                append("DELETE FROM `cps_api_errors`$fullWhere;")
            }
        }
        if (sql.isEmpty()) {
            return JSONObject().put("status", "skipped").put("message", "Objetivo de limpieza no válido.")
        }
        val res = runMariaDbCli(ANALYTICS_DB_NAME, sql)
        if (res.exitCode != 0) {
            throw IllegalStateException(res.stderr.trim().ifEmpty { "Error limpiando datos de analítica." })
        }
        return JSONObject()
            .put("status", "success")
            .put(
                "message",
                when {
                    olderThanDays > 0 -> "Registros anteriores a $olderThanDays días eliminados."
                    cleanTarget == "errors" -> "Logs de errores de API vaciados correctamente."
                    else -> "Historial de analítica vaciado correctamente."
                }
            )
    }
}
