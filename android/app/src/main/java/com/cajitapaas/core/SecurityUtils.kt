package com.cajitapaas.core

import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Utilidades criptográficas, validación estricta de rutas/identificadores y
 * emisión/verificación de tokens Bearer firmados con HMAC-SHA256.
 */
object SecurityUtils {
    const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
    const val PBKDF2_MIN_ITERATIONS = 120_000
    const val PBKDF2_KEY_BITS = 256
    const val TOKEN_TTL_SECONDS = 43_200L // 12 horas

    private const val PREF_HMAC_SECRET = "auth_hmac_secret_b64"
    private const val PREF_TOKEN_VERSION = "auth_token_version"

    private val APP_NAME_REGEX = Regex("^[a-z0-9-]{2,32}$")
    private val SQL_IDENT_REGEX = Regex("^[a-zA-Z0-9_]{1,64}$")
    private val ENV_KEY_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_.:-]{0,127}$")
    private val CONTROL_CHAR_REGEX = Regex("[\\u0000-\\u001F\\u007F]")

    val BLOCKED_ENV_KEYS = setOf(
        "LD_PRELOAD",
        "LD_LIBRARY_PATH",
        "LD_AUDIT",
        "LD_DEBUG",
        "NODE_OPTIONS",
        "PATH",
        "HOME",
        "TMPDIR",
        "IFS",
        "ENV",
        "BASH_ENV",
        "CPS_ELF_APP_PATH",
        "CPS_DOTNET_ROOT",
        "CPS_DOTNET_HOST_PATH",
        "CPS_DOTNET_APP_PATH",
        "CPS_DOTNET_HOSTFXR_PATH",
        "CPS_INTERNAL_PORT",
        "CPS_APP_NAME",
        "CPS_GO_PATCH_DNS",
        "CPS_GLOBAL_NODE_MODULES",
        "CPS_SHARED_NODE_MODULES"
    )

    private val secureRandom = SecureRandom()

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { secureRandom.nextBytes(it) }

    fun toHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun fromHex(hex: String): ByteArray? {
        if (hex.length % 2 != 0 || hex.isEmpty()) return null
        return runCatching {
            ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }

    /**
     * Comparación en tiempo constante sobre arreglos de bytes UTF-8.
     */
    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        val bytesA = a.toByteArray(Charsets.UTF_8)
        val bytesB = b.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(bytesA, bytesB)
    }

    /**
     * Deriva un hash seguro con PBKDF2WithHmacSHA256 (>= 120.000 iteraciones y salt >= 16 bytes).
     * Formato: `pbkdf2_sha256$<iterations>$<saltHex>$<hashHex>`
     */
    fun hashPasswordPbkdf2(password: String, iterations: Int = PBKDF2_MIN_ITERATIONS): String {
        val safeIter = iterations.coerceAtLeast(PBKDF2_MIN_ITERATIONS)
        val salt = randomBytes(16)
        val derived = derivePbkdf2(password, salt, safeIter, PBKDF2_KEY_BITS)
        return "pbkdf2_sha256\$$safeIter\$${toHex(salt)}\$${toHex(derived)}"
    }

    private fun derivePbkdf2(password: String, salt: ByteArray, iterations: Int, keyBits: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, keyBits)
        return try {
            val skf = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM)
            skf.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * Verifica una contraseña contra el formato PBKDF2 actual o contra el formato legado SHA-256.
     * Retorna Pair(esValida, requiereRehashAPbkdf2).
     */
    fun verifyPassword(password: String, storedHash: String, legacySalt: String = ""): Pair<Boolean, Boolean> {
        if (storedHash.isBlank() || password.isEmpty()) return false to false

        if (storedHash.startsWith("pbkdf2_sha256\$")) {
            val parts = storedHash.split('$')
            if (parts.size != 4) return false to false
            val iterations = parts[1].toIntOrNull() ?: return false to false
            val saltBytes = fromHex(parts[2]) ?: return false to false
            val expectedBytes = fromHex(parts[3]) ?: return false to false
            if (saltBytes.size < 16 || iterations < 10_000) return false to false

            val candidate = derivePbkdf2(password, saltBytes, iterations, expectedBytes.size * 8)
            val valid = MessageDigest.isEqual(candidate, expectedBytes)
            val needsUpgrade = valid && iterations < PBKDF2_MIN_ITERATIONS
            return valid to needsUpgrade
        }

        // Compatibilidad temporal con cuentas legadas sha256("$salt:$pass") para migración automática al primer login
        if (legacySalt.isNotBlank() && storedHash.length == 64) {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$legacySalt:$password".toByteArray(Charsets.UTF_8))
            val expectedBytes = fromHex(storedHash) ?: return false to false
            val valid = MessageDigest.isEqual(digest, expectedBytes)
            return valid to valid
        }

        return false to false
    }

    @Synchronized
    fun getOrCreateHmacSecret(prefs: SharedPreferences): String {
        val existing = prefs.getString(PREF_HMAC_SECRET, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = Base64.encodeToString(randomBytes(32), Base64.NO_WRAP)
        prefs.edit().putString(PREF_HMAC_SECRET, generated).apply()
        return generated
    }

    fun getTokenVersion(prefs: SharedPreferences): Int {
        return prefs.getInt(PREF_TOKEN_VERSION, 1).coerceAtLeast(1)
    }

    @Synchronized
    fun rotateTokenEpoch(prefs: SharedPreferences, rotateSecret: Boolean = true): Int {
        val nextVersion = getTokenVersion(prefs) + 1
        val editor = prefs.edit().putInt(PREF_TOKEN_VERSION, nextVersion)
        if (rotateSecret) {
            editor.putString(PREF_HMAC_SECRET, Base64.encodeToString(randomBytes(32), Base64.NO_WRAP))
        }
        editor.commit()
        return nextVersion
    }

    /**
     * Emite un token Bearer stateless firmado con HMAC-SHA256 y expiración.
     */
    fun issueSignedToken(
        prefs: SharedPreferences,
        subject: String = "paas-admin",
        role: String = "cluster-admin",
        ttlSeconds: Long = TOKEN_TTL_SECONDS
    ): Pair<String, Long> {
        val secretB64 = getOrCreateHmacSecret(prefs)
        val tokenVersion = getTokenVersion(prefs)
        val nowSec = System.currentTimeMillis() / 1000L
        val expSec = nowSec + ttlSeconds

        val payloadJson = JSONObject()
            .put("sub", subject)
            .put("role", role)
            .put("iat", nowSec)
            .put("exp", expSec)
            .put("ver", tokenVersion)
            .put("jti", toHex(randomBytes(8)))
            .toString()

        val payloadB64 = Base64.encodeToString(
            payloadJson.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        val sigBytes = computeHmacSha256(payloadB64.toByteArray(Charsets.UTF_8), Base64.decode(secretB64, Base64.NO_WRAP))
        val sigB64 = Base64.encodeToString(sigBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return "cps1.$payloadB64.$sigB64" to ttlSeconds
    }

    /**
     * Verifica firma HMAC-SHA256 en tiempo constante, expiración y versión de token.
     */
    fun verifySignedToken(token: String?, prefs: SharedPreferences): JSONObject? {
        if (token.isNullOrBlank()) return null
        val trimmed = token.trim()
        if (!trimmed.startsWith("cps1.")) return null
        val parts = trimmed.split('.')
        if (parts.size != 3) return null

        val payloadB64 = parts[1]
        val sigB64 = parts[2]
        if (payloadB64.isEmpty() || sigB64.isEmpty()) return null

        val secretB64 = prefs.getString(PREF_HMAC_SECRET, null) ?: return null
        val secretBytes = runCatching { Base64.decode(secretB64, Base64.NO_WRAP) }.getOrNull() ?: return null
        val providedSig = runCatching { Base64.decode(sigB64, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }.getOrNull()
            ?: return null

        val expectedSig = computeHmacSha256(payloadB64.toByteArray(Charsets.UTF_8), secretBytes)
        if (!MessageDigest.isEqual(providedSig, expectedSig)) return null

        val payloadJsonStr = runCatching {
            String(Base64.decode(payloadB64, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
        }.getOrNull() ?: return null

        val payload = runCatching { JSONObject(payloadJsonStr) }.getOrNull() ?: return null
        val nowSec = System.currentTimeMillis() / 1000L
        val expSec = payload.optLong("exp", 0L)
        if (expSec <= nowSec) return null

        val ver = payload.optInt("ver", -1)
        if (ver != getTokenVersion(prefs)) return null

        return payload
    }

    private fun computeHmacSha256(data: ByteArray, secret: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /**
     * Resuelve de forma segura una ruta relativa dentro de `baseDir`, protegiendo contra
     * ZipSlip (con `File.separator`), caracteres de control, segmentos `..` y symlinks.
     */
    fun safeResolveWithin(baseDir: File, rawRelativePath: String, allowBaseDirSelf: Boolean = false): File? {
        if (rawRelativePath.isEmpty() && !allowBaseDirSelf) return null
        if (CONTROL_CHAR_REGEX.containsMatchIn(rawRelativePath)) return null

        val normalized = rawRelativePath.replace('\\', '/').trimStart('/').trimEnd('/')
        if (normalized.isEmpty()) {
            return if (allowBaseDirSelf) baseDir else null
        }

        val segments = normalized.split('/')
        for (seg in segments) {
            if (seg == ".." || seg == "." || seg.isEmpty()) return null
        }

        val baseCanonical = runCatching { baseDir.canonicalPath }.getOrNull() ?: return null
        val target = File(baseDir, normalized)
        val targetCanonical = runCatching { target.canonicalPath }.getOrNull() ?: return null

        val insideBase = targetCanonical.startsWith(baseCanonical + File.separator) ||
            (allowBaseDirSelf && targetCanonical == baseCanonical)
        if (!insideBase) return null

        // Verificar que ningún componente existente dentro de baseDir sea symlink
        var cursor = baseDir
        for (seg in segments) {
            cursor = File(cursor, seg)
            if (Files.isSymbolicLink(cursor.toPath())) {
                return null
            }
        }
        return target
    }

    fun isValidAppName(raw: String?): Boolean {
        return !raw.isNullOrBlank() && APP_NAME_REGEX.matches(raw.trim())
    }

    fun requireValidAppName(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (!APP_NAME_REGEX.matches(trimmed)) {
            throw IllegalArgumentException("Nombre de aplicación inválido. Solo se permite [a-z0-9-] (2 a 32 caracteres).")
        }
        return trimmed
    }

    fun requireValidSqlIdentifier(raw: String?, fieldName: String = "identificador"): String {
        val trimmed = raw?.trim().orEmpty()
        if (!SQL_IDENT_REGEX.matches(trimmed)) {
            throw IllegalArgumentException("El $fieldName SQL es inválido. Solo se permite [a-zA-Z0-9_] (1 a 64 caracteres).")
        }
        return trimmed
    }

    fun isSafeEnvKey(rawKey: String?): Boolean {
        val key = rawKey?.trim().orEmpty()
        if (!ENV_KEY_REGEX.matches(key)) return false
        return !BLOCKED_ENV_KEYS.contains(key.uppercase())
    }

    fun sanitizeEnvValue(rawVal: String?): String {
        return (rawVal ?: "").replace("\r", "").replace("\n", "").replace("\u0000", "").trim()
    }

    fun isPrivateOrLanIp(ip: String): Boolean {
        val clean = ip.removePrefix("::ffff:").trim()
        if (clean == "127.0.0.1" || clean == "::1" || clean == "localhost") return true
        if (clean.startsWith("10.") || clean.startsWith("192.168.")) return true
        if (clean.startsWith("172.")) {
            val second = clean.removePrefix("172.").substringBefore('.').toIntOrNull() ?: -1
            if (second in 16..31) return true
        }
        return false
    }
}
