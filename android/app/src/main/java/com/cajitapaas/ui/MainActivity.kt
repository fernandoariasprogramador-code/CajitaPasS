package com.cajitapaas.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.cajitapaas.core.AppSelfUpdater
import com.cajitapaas.core.PaaSRuntimeService
import kotlin.concurrent.thread

/**
 * Actividad principal de CPS (CajitaPaaS):
 * Inicia el ForegroundService con WakeLock/WifiLock + servidor en puerto 4000,
 * solicita exclusión de optimización de batería (Doze) para que no se caiga al apagar la pantalla,
 * muestra un banner nativo cuando existe una actualización OTA verificada por SHA-256
 * y abre el Panel Administrativo Web dentro de la APK.
 */
class MainActivity : Activity() {

    companion object {
        private const val FILE_CHOOSER_RESULT_CODE = 2001
        private const val NOTIFICATION_PERM_CODE = 2002
    }

    private var webView: WebView? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private lateinit var updater: AppSelfUpdater
    private var otaBannerLayout: LinearLayout? = null
    private var otaBannerText: TextView? = null
    private var otaInstallButton: Button? = null

    @SuppressLint("SetJavaScriptEnabled", "BatteryLife")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updater = AppSelfUpdater(applicationContext)

        requestNotificationAndBatteryExemption()
        startPaaSService()

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D131A"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val banner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#112C26"))
            setPadding(28, 18, 28, 18)
            visibility = View.GONE
        }

        val bannerMsg = TextView(this).apply {
            setTextColor(Color.parseColor("#F5F9FC"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnUpdate = Button(this).apply {
            text = "Actualizar OTA"
            setBackgroundColor(Color.parseColor("#00E5A3"))
            setTextColor(Color.parseColor("#062117"))
            textSize = 12f
            setPadding(24, 10, 24, 10)
            setOnClickListener { triggerNativeOtaInstall() }
        }

        val btnDismiss = Button(this).apply {
            text = "✕"
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.parseColor("#8DA2B5"))
            textSize = 14f
            setOnClickListener { banner.visibility = View.GONE }
        }

        banner.addView(bannerMsg)
        banner.addView(btnUpdate)
        banner.addView(btnDismiss)
        otaBannerLayout = banner
        otaBannerText = bannerMsg
        otaInstallButton = btnUpdate

        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0D131A"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback
                    return try {
                        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                        startActivityForResult(Intent.createChooser(intent, "Seleccionar archivo"), FILE_CHOOSER_RESULT_CODE)
                        true
                    } catch (_: Exception) {
                        this@MainActivity.filePathCallback = null
                        false
                    }
                }
            }
        }

        rootLayout.addView(banner)
        rootLayout.addView(wv)
        setContentView(rootLayout)
        webView = wv

        // Pequeña espera de 600ms para que el servidor del ForegroundService abra el puerto 4000
        wv.postDelayed({
            wv.loadUrl("http://127.0.0.1:4000")
        }, 600)

        checkOtaSilentlyOnStartup()
    }

    private fun checkOtaSilentlyOnStartup() {
        thread(name = "CPS-Native-OTA-Check", isDaemon = true) {
            runCatching {
                val info = updater.checkForUpdate()
                if (info.optBoolean("updateAvailable", false)) {
                    val verName = info.optString("remoteVersionName", "nueva")
                    runOnUiThread {
                        otaBannerText?.text = "Nueva versión disponible: v$verName (datos y apps preservados)"
                        otaBannerLayout?.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun triggerNativeOtaInstall() {
        otaInstallButton?.isEnabled = false
        otaInstallButton?.text = "Descargando..."
        thread(name = "CPS-Native-OTA-Install", isDaemon = true) {
            val result = runCatching { updater.downloadAndInstallUpdate() }
            runOnUiThread {
                otaInstallButton?.isEnabled = true
                otaInstallButton?.text = "Actualizar OTA"
                result.onSuccess { json ->
                    val status = json.optString("status", "")
                    val msg = json.optString("message", "Instalador iniciado.")
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    if (status == "installer_launched") {
                        otaBannerLayout?.visibility = View.GONE
                    }
                }.onFailure { err ->
                    Toast.makeText(this, "Error OTA: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestNotificationAndBatteryExemption() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATION_PERM_CODE)
            } else {
                promptBatteryAndXosExemptionIfNeeded()
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATION_PERM_CODE) {
            startPaaSService()
            promptBatteryAndXosExemptionIfNeeded()
        }
    }

    @SuppressLint("BatteryLife")
    private fun promptBatteryAndXosExemptionIfNeeded() {
        if (isFinishing || isDestroyed) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val isIgnoringDoze = pm.isIgnoringBatteryOptimizations(packageName)
        val prefs = getSharedPreferences("cps_battery_guard", Context.MODE_PRIVATE)
        val xosGuideShown = prefs.getBoolean("xos_bg_guide_shown", false)

        if (!isIgnoringDoze) {
            runCatching {
                AlertDialog.Builder(this)
                    .setTitle("Mantener activo con pantalla apagada")
                    .setMessage(
                        "Para evitar que Android/XOS suspenda la app al apagar la pantalla, " +
                        "permití la ejecución sin restricciones de batería."
                    )
                    .setPositiveButton("Permitir") { _, _ ->
                        runCatching {
                            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:$packageName")
                            })
                        }
                    }
                    .setNegativeButton("Luego", null)
                    .show()
            }
            return
        }

        val isTranssionXos = Build.MANUFACTURER.equals("INFINIX", ignoreCase = true) ||
            Build.MANUFACTURER.equals("TECNO", ignoreCase = true) ||
            Build.MANUFACTURER.equals("ITEL", ignoreCase = true)

        if (isTranssionXos && !xosGuideShown) {
            prefs.edit().putBoolean("xos_bg_guide_shown", true).apply()
            runCatching {
                AlertDialog.Builder(this)
                    .setTitle("Ajuste requerido en XOS 15")
                    .setMessage(
                        "XOS puede congelar procesos en pantalla apagada aunque Doze esté desactivado. " +
                        "En la pantalla siguiente entrá a Batería y elegí \"Sin restricciones\"."
                    )
                    .setPositiveButton("Abrir ajustes") { _, _ ->
                        runCatching {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.parse("package:$packageName")
                            })
                        }
                    }
                    .setNegativeButton("Omitir", null)
                    .show()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == FILE_CHOOSER_RESULT_CODE) {
            val callback = filePathCallback ?: return
            val results = if (resultCode == RESULT_OK && data?.data != null) {
                arrayOf(data.data!!)
            } else null
            callback.onReceiveValue(results)
            filePathCallback = null
        }
    }

    private fun startPaaSService() {
        val serviceIntent = Intent(this, PaaSRuntimeService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

    override fun onBackPressed() {
        val wv = webView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            super.onBackPressed()
        }
    }
}
