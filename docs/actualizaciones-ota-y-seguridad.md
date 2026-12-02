# Seguridad, Firma Persistente y Actualizaciones OTA sin Reinstalar (CajitaPaaS)

## 1. Configuración única del Keystore Release en GitHub Actions

Para que Android permita actualizar `com.cajitapaas` **in-place** (conservando `filesDir/deployed_apps`, `mariadb_alpine`, y `EncryptedSharedPreferences`), **todas** las versiones Release deben firmarse con la misma clave persistente:

1. Generá el Keystore una única vez en tu máquina:
   ```bash
   keytool -genkeypair -v -keystore cajitapaas-release.jks \
     -alias cajitapaas-release -keyalg RSA -keysize 2048 -validity 10000
   ```
2. Convertilo a Base64 sin saltos de línea:
   - Linux/macOS: `base64 -w 0 cajitapaas-release.jks`
   - PowerShell: `[Convert]::ToBase64String([IO.File]::ReadAllBytes("cajitapaas-release.jks"))`
3. Cargá estos 4 secretos en **GitHub → Settings → Secrets and variables → Actions**:
   - `ANDROID_KEYSTORE_BASE64`: salida base64 del `.jks`
   - `ANDROID_KEYSTORE_PASSWORD`: contraseña del keystore
   - `ANDROID_KEY_ALIAS`: `cajitapaas-release`
   - `ANDROID_KEY_PASSWORD`: contraseña de la clave

Guardá una copia offline segura de `cajitapaas-release.jks`. Si perdés ese archivo, Android impedirá actualizar sin desinstalar.

---

## 2. Migración única desde una APK Debug previa hacia la primera APK Release

Si el teléfono tenía instalada una versión anterior compilada con `assembleDebug` (debug keystore efímero), Android rechazará instalar encima una APK firmada con el Release Keystore (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`).

**Paso único de migración (solo la primera vez):**
1. En la versión actual (o antes de desinstalar la Debug), abrí el Panel Web → **Backup y Actualizaciones** y descargá **Exportar Backup Completo (.ZIP)** (incluye apps desplegadas, `.env`, datos persistentes y dumps `.sql` de MariaDB).
2. Desinstalá la versión Debug previa del teléfono.
3. Instalá la nueva APK **Release firmada** (`CajitaPaaS-CPS-ARM64.apk`).
4. Entrá al Panel Web, creá tu contraseña admin y usá **Restaurar Backup (.ZIP)** para recuperar todas tus apps y bases de datos.

A partir de ese momento, **todas las futuras actualizaciones de CajitaPaaS serán 100 % automáticas vía OTA in-app sin desinstalar ni perder datos**.

---

## 3. Aislamiento del Túnel Cloudflare y Seguridad

- El Panel de Control (`/_control/*` y `/api/v1/*`) queda **bloqueado por defecto** cuando el tráfico llega por el túnel público (`CF-Connecting-IP` / `X-Forwarded-For` / host externo en `:8080`), para exponer únicamente tus aplicaciones públicas y proteger la administración en la red local LAN (`:4000`).
- Si necesitás administrar de forma remota por túnel, podés habilitar el opt-in explícito desde el panel LAN (`:4000`) usando tokens Bearer firmados (`HMAC-SHA256`) y rate limiting progresivo (`429`).
