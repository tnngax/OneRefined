package com.example.data

import android.content.Context
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

data class RootManagerInfo(
    val name: String,
    val versionName: String?,
    val versionCode: String?,
) {
    fun format(): String = buildString {
        append(name)
        val version = cleanVersion(versionName)
        val code = versionCode?.trim()?.takeIf { it.isNotEmpty() }
        if (version != null) {
            append(' ').append(version)
            if (code != null) {
                append(" (").append(code).append(')')
            }
        } else if (code != null) {
            append(" (").append(code).append(')')
        }
    }
}

data class XposedManagerInfo(
    val name: String,
    val version: String?,
) {
    fun format(): String {
        val cleaned = cleanVersion(version)
        return if (cleaned != null) "$name $cleaned" else name
    }
}

data class EnvironmentInfo(
    val hasRoot: Boolean,
    val root: RootManagerInfo?,
    val xposed: XposedManagerInfo?,
    val moduleEnabledFromRoot: Boolean? = null,
)

private val LEADING_V_REGEX = Regex("^[vV](?=\\d)")
private val TRAILING_PAREN_CODE_REGEX = Regex("\\s*\\(\\d+\\)\\s*$")
private val XPOSED_PREFIX_REGEX = Regex("^(Zygisk|Riru)\\s*[-–:]\\s*", RegexOption.IGNORE_CASE)

private fun cleanVersion(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val withoutLeadingV = trimmed.replace(LEADING_V_REGEX, "")
    return withoutLeadingV.ifEmpty { null }
}

/**
 * Detects the active root manager and Xposed framework/manager using a single fixed read-only
 * root shell command (so superuser managers prompt at most once), falling back to Android's
 * PackageManager for explicitly declared packages when root is not granted.
 */
object EnvironmentDetector {
    private const val SU_TIMEOUT_MS = 12_000L

    private const val PKG_MAGISK = "top.johnwu.magisk"
    private const val PKG_MAGISK_ALPHA = "io.github.vvb2060.magisk"
    private const val PKG_MAGISK_KITSUNE = "io.github.huskydg.magisk"
    private const val PKG_KERNELSU = "me.weishu.kernelsu"
    private const val PKG_KERNELSU_NEXT = "com.rifsxd.ksunext"
    private const val PKG_SUKISU_ULTRA = "com.sukisu.ultra"
    private const val PKG_SUKISU = "com.shirkneko.sukisu"
    private const val PKG_APATCH = "me.bmax.apatch"
    private const val PKG_LSPOSED = "org.lsposed.manager"
    private const val PKG_LSPOSED_ALT = "io.github.lsposed.manager"
    private const val PKG_LSPOSED_JINGMATRIX = "io.github.jingmatrix.lsposed.manager"
    private const val PKG_VECTOR = "org.matrix.vector.manager"
    private const val PKG_EDXPOSED = "org.meowcat.edxposed.manager"
    private const val PKG_DREAMLAND = "top.canyie.dreamland.manager"
    private const val PKG_XPOSED = "de.robv.android.xposed.installer"

    private val KNOWN_PACKAGES = listOf(
        PKG_MAGISK,
        PKG_MAGISK_ALPHA,
        PKG_MAGISK_KITSUNE,
        PKG_KERNELSU,
        PKG_KERNELSU_NEXT,
        PKG_SUKISU_ULTRA,
        PKG_SUKISU,
        PKG_APATCH,
        PKG_LSPOSED,
        PKG_LSPOSED_ALT,
        PKG_LSPOSED_JINGMATRIX,
        PKG_VECTOR,
        PKG_EDXPOSED,
        PKG_DREAMLAND,
        PKG_XPOSED,
    )

    // Fixed constant probe script (zero dynamic interpolation) executed once via `su -c`.
    private const val ROOT_PROBE_SCRIPT = """
echo "UID=${'$'}(id -u 2>/dev/null)"
echo "MAGISK_V=${'$'}(magisk -v 2>/dev/null)"
echo "MAGISK_C=${'$'}(magisk -V 2>/dev/null)"
echo "SU_V=${'$'}(su -v 2>/dev/null)"
echo "SU_C=${'$'}(su -V 2>/dev/null)"
echo "KSUD_V=${'$'}(/data/adb/ksud -V 2>/dev/null || ksud -V 2>/dev/null)"
echo "APD_V=${'$'}(/data/adb/apd -V 2>/dev/null || apd -V 2>/dev/null)"
[ -d /data/adb/ksu ] && echo "HAS_KSU=1"
[ -d /data/adb/ap ] && echo "HAS_AP=1"
[ -d /data/adb/magisk ] && echo "HAS_MAGISK=1"
[ -d /data/adb/lspd ] && echo "HAS_LSPD_DIR=1"
[ -d /data/adb/vector ] && echo "HAS_VECTOR_DIR=1"
[ -d /data/adb/irena ] && echo "HAS_IRENA_DIR=1"
pkgs=${'$'}(pm list packages 2>/dev/null)
for p in top.johnwu.magisk io.github.vvb2060.magisk io.github.huskydg.magisk me.weishu.kernelsu com.rifsxd.ksunext com.sukisu.ultra com.shirkneko.sukisu me.bmax.apatch org.lsposed.manager io.github.lsposed.manager io.github.jingmatrix.lsposed.manager org.matrix.vector.manager org.meowcat.edxposed.manager top.canyie.dreamland.manager de.robv.android.xposed.installer; do
  if echo "${'$'}pkgs" | grep -qx "package:${'$'}p"; then
    out=${'$'}(dumpsys package "${'$'}p" 2>/dev/null | grep -m2 -E 'versionCode=|versionName=')
    vc=${'$'}(echo "${'$'}out" | sed -n 's/.*versionCode=\([0-9]*\).*/\1/p' | head -n1)
    vn=${'$'}(echo "${'$'}out" | sed -n 's/.*versionName=//p' | head -n1)
    echo "PKG=${'$'}p|${'$'}vn|${'$'}vc"
  fi
done
for proc_name in lspd vectord; do
  for p in ${'$'}(pidof "${'$'}proc_name" 2>/dev/null); do
    echo "HAS_LSPD_PROC=1"
    m=${'$'}(sed -n 's|.*\(/data/adb/modules/[^/]*\)/.*|\1|p' "/proc/${'$'}p/maps" 2>/dev/null | head -n1)
    [ -n "${'$'}m" ] && echo "LSPD_PROC_MOD=${'$'}m"
  done
done
for d in /data/adb/modules/*; do
  [ -d "${'$'}d" ] || continue
  [ -f "${'$'}d/module.prop" ] || continue
  echo "MOD_START"
  echo "MOD_DIR=${'$'}d"
  if [ -f "${'$'}d/disable" ] || [ -f "${'$'}d/remove" ]; then
    echo "MOD_DISABLED=1"
  fi
  if [ -f "${'$'}d/daemon.apk" ] || [ -f "${'$'}d/lspd" ] || [ -f "${'$'}d/bin/lspd" ] || [ -f "${'$'}d/vectord" ] || [ -f "${'$'}d/bin/vectord" ] || [ -f "${'$'}d/lspctl" ] || [ -f "${'$'}d/framework/lspd.dex" ] || [ -f "${'$'}d/framework/lspd.jar" ] || [ -f "${'$'}d/framework/vector.dex" ] || [ -f "${'$'}d/framework/daemon.apk" ] || [ -f "${'$'}d/framework/lspd.apk" ] || { [ -d "${'$'}d/zygisk" ] && [ -f "${'$'}d/manager.apk" ]; }; then
    echo "MOD_HAS_LSPD=1"
  fi
  if [ -f "${'$'}d/system/framework/edxp.jar" ] || [ -f "${'$'}d/framework/edxp.jar" ]; then
    echo "MOD_HAS_EDXP=1"
  fi
  n=0
  while IFS= read -r l || [ -n "${'$'}l" ]; do
    n=${'$'}((n + 1))
    [ "${'$'}n" -gt 25 ] && break
    case "${'$'}l" in
      *=*) printf '%s\n' "${'$'}l" ;;
    esac
  done < "${'$'}d/module.prop"
  echo "MOD_END"
done
db=""
db_ref=""
for cand in /data/adb/lspd/config/modules_config.db /data/adb/vector/config/modules_config.db /data/adb/irena/config/modules_config.db /data/adb/*/config/modules_config.db; do
  [ -f "${'$'}cand" ] || continue
  ref="${'$'}cand"
  if [ -f "${'$'}{cand}-wal" ] && [ "${'$'}{cand}-wal" -nt "${'$'}ref" ]; then
    ref="${'$'}{cand}-wal"
  fi
  if [ -z "${'$'}db" ] || [ "${'$'}ref" -nt "${'$'}db_ref" ]; then
    db="${'$'}cand"
    db_ref="${'$'}ref"
  fi
done
if [ -n "${'$'}db" ]; then
  b64=""
  if command -v base64 >/dev/null 2>&1; then
    b64="base64"
  elif [ -x /data/adb/magisk/busybox ]; then
    b64="/data/adb/magisk/busybox base64"
  elif [ -x /data/adb/ksu/bin/busybox ]; then
    b64="/data/adb/ksu/bin/busybox base64"
  elif [ -x /data/adb/ap/bin/busybox ]; then
    b64="/data/adb/ap/bin/busybox base64"
  fi
  if [ -n "${'$'}b64" ]; then
    sz=${'$'}(wc -c < "${'$'}db" 2>/dev/null | tr -cd '0-9')
    if [ -n "${'$'}sz" ] && [ "${'$'}sz" -gt 0 ] && [ "${'$'}sz" -le 2097152 ]; then
      echo "LSPD_DB_START"
      ${'$'}b64 "${'$'}db" 2>/dev/null
      echo ""
      echo "LSPD_DB_END"
    fi
    if [ -f "${'$'}{db}-wal" ]; then
      wsz=${'$'}(wc -c < "${'$'}{db}-wal" 2>/dev/null | tr -cd '0-9')
      if [ -n "${'$'}wsz" ] && [ "${'$'}wsz" -gt 0 ] && [ "${'$'}wsz" -le 2097152 ]; then
        echo "LSPD_WAL_START"
        ${'$'}b64 "${'$'}{db}-wal" 2>/dev/null
        echo ""
        echo "LSPD_WAL_END"
      fi
    fi
  fi
else
  for lst in /data/adb/*/config/enabled_modules.list /data/adb/*/config/modules.list /data/misc/edxp_*/0/conf/enabled_modules.list; do
    [ -f "${'$'}lst" ] || continue
    echo "ENABLED_LIST_START"
    cat "${'$'}lst" 2>/dev/null
    echo ""
    echo "ENABLED_LIST_END"
  done
fi
echo "PROBE_DONE=1"
"""

    // Fixed constant commands (zero dynamic interpolation) executed via `su -c`.
    private const val RESTART_SYSTEMUI_SCRIPT =
        """pid=${'$'}(pidof com.android.systemui 2>/dev/null); if [ -n "${'$'}pid" ]; then kill ${'$'}pid; else killall com.android.systemui 2>/dev/null || pkill -f '^com\.android\.systemui${'$'}'; fi"""
    private const val FORCE_STOP_HOME_SCRIPT =
        "am force-stop com.sec.android.app.launcher"
    private const val APPLY_BOTH_SCRIPT =
        "$FORCE_STOP_HOME_SCRIPT && $RESTART_SYSTEMUI_SCRIPT"

    private enum class ProbeSection {
        NONE,
        MODULE,
        LSPD_DB,
        LSPD_WAL,
        ENABLED_LIST,
    }

    private data class PkgVersion(
        val versionName: String?,
        val versionCode: String?,
    )

    private data class ModuleProp(
        val dir: String,
        val id: String,
        val name: String,
        val version: String?,
        val author: String,
        val description: String,
        val disabled: Boolean,
        val hasLspdFiles: Boolean,
        val hasEdxpFiles: Boolean,
    )

    suspend fun detect(context: Context): EnvironmentInfo = withContext(Dispatchers.IO) {
        val probeLines = runRootProbe()
        val packages = mutableMapOf<String, PkgVersion>()
        val modules = mutableListOf<ModuleProp>()
        val values = mutableMapOf<String, String>()
        val dbBase64 = StringBuilder()
        val walBase64 = StringBuilder()
        val enabledListPackages = mutableSetOf<String>()
        var sawEnabledList = false

        if (probeLines != null) {
            var section = ProbeSection.NONE
            val currentMod = mutableMapOf<String, String>()
            for (rawLine in probeLines) {
                val line = rawLine.trimStart('\uFEFF').trimEnd('\r')
                when {
                    line == "MOD_START" && section == ProbeSection.NONE -> {
                        section = ProbeSection.MODULE
                        currentMod.clear()
                    }
                    line == "MOD_END" && section == ProbeSection.MODULE -> {
                        val id = currentMod["id"].orEmpty().trim()
                        val name = currentMod["name"].orEmpty().trim()
                        if (id.isNotEmpty() || name.isNotEmpty()) {
                            modules += ModuleProp(
                                dir = currentMod["MOD_DIR"].orEmpty().trim(),
                                id = id,
                                name = name.ifEmpty { id },
                                version = currentMod["version"]?.trim(),
                                author = currentMod["author"].orEmpty().trim(),
                                description = currentMod["description"].orEmpty().trim(),
                                disabled = currentMod["MOD_DISABLED"] == "1",
                                hasLspdFiles = currentMod["MOD_HAS_LSPD"] == "1",
                                hasEdxpFiles = currentMod["MOD_HAS_EDXP"] == "1",
                            )
                        }
                        section = ProbeSection.NONE
                    }
                    line == "LSPD_DB_START" && section == ProbeSection.NONE -> {
                        section = ProbeSection.LSPD_DB
                    }
                    line == "LSPD_DB_END" && section == ProbeSection.LSPD_DB -> {
                        section = ProbeSection.NONE
                    }
                    line == "LSPD_WAL_START" && section == ProbeSection.NONE -> {
                        section = ProbeSection.LSPD_WAL
                    }
                    line == "LSPD_WAL_END" && section == ProbeSection.LSPD_WAL -> {
                        section = ProbeSection.NONE
                    }
                    line == "ENABLED_LIST_START" && section == ProbeSection.NONE -> {
                        section = ProbeSection.ENABLED_LIST
                        sawEnabledList = true
                    }
                    line == "ENABLED_LIST_END" && section == ProbeSection.ENABLED_LIST -> {
                        section = ProbeSection.NONE
                    }
                    section == ProbeSection.MODULE -> {
                        val eq = line.indexOf('=')
                        if (eq > 0) {
                            currentMod[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
                        }
                    }
                    section == ProbeSection.LSPD_DB -> {
                        if (line.isNotEmpty()) dbBase64.append(line).append('\n')
                    }
                    section == ProbeSection.LSPD_WAL -> {
                        if (line.isNotEmpty()) walBase64.append(line).append('\n')
                    }
                    section == ProbeSection.ENABLED_LIST -> {
                        val pkg = line.trim()
                        if (pkg.isNotEmpty() && !pkg.startsWith("#")) {
                            enabledListPackages += pkg
                        }
                    }
                    line.startsWith("PKG=") -> {
                        val parts = line.removePrefix("PKG=").split('|')
                        if (parts.size >= 3) {
                            val pkg = parts[0].trim()
                            val vn = parts[1].trim().ifEmpty { null }
                            val vc = parts[2].trim().ifEmpty { null }
                            if (pkg.isNotEmpty() && (vn != null || vc != null)) {
                                packages[pkg] = PkgVersion(vn, vc)
                            }
                        }
                    }
                    else -> {
                        val eq = line.indexOf('=')
                        if (eq > 0) {
                            values[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
                        }
                    }
                }
            }
        }

        val hasRoot = probeLines != null && values["UID"] == "0"
        if (!hasRoot) {
            modules.clear()
            values.clear()
            packages.clear()
            dbBase64.setLength(0)
            walBase64.setLength(0)
            enabledListPackages.clear()
            sawEnabledList = false
        }

        // Fill in any visible packages via PackageManager (covers root-denied case too).
        readVisiblePackages(context.packageManager, packages)

        val lspdProcMod = values["LSPD_PROC_MOD"]?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        val hasLspdProc = values["HAS_LSPD_PROC"] == "1"
        val hasDisabledXposed = modules.any { it.disabled && isLikelyXposedModule(it) }
        val hasActiveXposedModule = modules.any { !it.disabled && isLikelyXposedModule(it) } ||
            lspdProcMod != null

        val moduleEnabledFromRoot: Boolean? = when {
            !hasRoot -> null
            hasDisabledXposed && !hasActiveXposedModule && !hasLspdProc -> false
            dbBase64.isNotEmpty() -> readModuleEnabledFromDb(
                context = context,
                dbBase64 = dbBase64.toString(),
                walBase64 = walBase64.toString().ifEmpty { null },
            )
            sawEnabledList -> PrefsContract.MODULE_PACKAGE_NAME in enabledListPackages
            else -> null
        }

        val rootInfo = resolveRootManager(values, packages)
        val xposedInfo = resolveXposedManager(modules, packages, values)
        EnvironmentInfo(
            hasRoot = hasRoot,
            root = rootInfo,
            xposed = xposedInfo,
            moduleEnabledFromRoot = moduleEnabledFromRoot,
        )
    }

    suspend fun restartSystemUi(): Boolean = executeFixedRootScript(RESTART_SYSTEMUI_SCRIPT)

    suspend fun applyTargetRestarts(
        restartSystemUi: Boolean,
        forceStopHome: Boolean,
    ): Boolean {
        val script = when {
            restartSystemUi && forceStopHome -> APPLY_BOTH_SCRIPT
            restartSystemUi -> RESTART_SYSTEMUI_SCRIPT
            forceStopHome -> FORCE_STOP_HOME_SCRIPT
            else -> return true
        }
        return executeFixedRootScript(script)
    }

    private suspend fun executeFixedRootScript(script: String): Boolean = withContext(Dispatchers.IO) {
        withTimeoutOrNull(SU_TIMEOUT_MS) {
            var process: Process? = null
            try {
                process = ProcessBuilder("su", "-c", script)
                    .redirectErrorStream(true)
                    .start()
                process.inputStream.use { it.readBytes() }
                process.waitFor() == 0
            } catch (_: Throwable) {
                false
            } finally {
                process?.let { proc ->
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            proc.destroyForcibly()
                        } else {
                            proc.destroy()
                        }
                    }
                }
            }
        } ?: false
    }

    private suspend fun runRootProbe(): List<String>? = withTimeoutOrNull(SU_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            val processRef = AtomicReference<Process?>(null)
            val worker = Thread(
                {
                    try {
                        val started = ProcessBuilder("su", "-c", ROOT_PROBE_SCRIPT.trimIndent())
                            .redirectErrorStream(false)
                            .start()
                        if (!cont.isActive) {
                            runCatching { started.destroyForcibly() }
                            return@Thread
                        }
                        processRef.set(started)
                        val lines = BufferedReader(InputStreamReader(started.inputStream)).use { reader ->
                            reader.readLines()
                        }
                        val exitCode = started.waitFor()
                        val result = if (exitCode == 0 && lines.isNotEmpty()) lines else null
                        if (cont.isActive) cont.resume(result)
                    } catch (_: Throwable) {
                        if (cont.isActive) cont.resume(null)
                    } finally {
                        processRef.getAndSet(null)?.let { proc ->
                            runCatching { proc.destroyForcibly() }
                        }
                    }
                },
                "lockblur-root-probe",
            )
            worker.isDaemon = true
            cont.invokeOnCancellation {
                processRef.getAndSet(null)?.let { proc ->
                    runCatching { proc.destroyForcibly() }
                }
                worker.interrupt()
            }
            worker.start()
        }
    }

    @Suppress("DEPRECATION")
    private fun readVisiblePackages(
        pm: PackageManager,
        target: MutableMap<String, PkgVersion>,
    ) {
        for (pkg in KNOWN_PACKAGES) {
            if (target.containsKey(pkg)) continue
            val info = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
                } else {
                    pm.getPackageInfo(pkg, 0)
                }
            }.getOrNull() ?: continue
            val vn = info.versionName?.trim()?.ifEmpty { null }
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toString()
            } else {
                info.versionCode.toString()
            }
            target[pkg] = PkgVersion(vn, vc)
        }
    }

    private fun resolveRootManager(
        values: Map<String, String>,
        packages: Map<String, PkgVersion>,
    ): RootManagerInfo? {
        val magiskV = values["MAGISK_V"].orEmpty()
        val magiskC = values["MAGISK_C"].orEmpty()
        val suV = values["SU_V"].orEmpty()
        val suC = values["SU_C"].orEmpty()
        val ksudV = values["KSUD_V"].orEmpty()
        val apdV = values["APD_V"].orEmpty()
        val hasKsu = values["HAS_KSU"] == "1"
        val hasAp = values["HAS_AP"] == "1"

        val magiskPkg = packages[PKG_MAGISK_KITSUNE] ?: packages[PKG_MAGISK_ALPHA] ?: packages[PKG_MAGISK]
        if (magiskV.isNotBlank() || suV.contains("MAGISK", ignoreCase = true) || magiskPkg != null) {
            val raw = magiskV.ifBlank { suV }
            val upper = raw.uppercase()
            val name = when {
                "KITSUNE" in upper || packages.containsKey(PKG_MAGISK_KITSUNE) -> "Kitsune Mask"
                "DELTA" in upper -> "Magisk Delta"
                "ALPHA" in upper || packages.containsKey(PKG_MAGISK_ALPHA) -> "Magisk Alpha"
                else -> "Magisk"
            }
            val daemonVersion = raw.substringBefore(':').trim().takeIf { it.isNotEmpty() }
            val daemonCode = magiskC.ifBlank { suC }.takeIf { it.isDigits() }
            return RootManagerInfo(
                name = name,
                versionName = daemonVersion ?: magiskPkg?.versionName,
                versionCode = daemonCode ?: magiskPkg?.versionCode,
            )
        }

        val ksuPkg = packages[PKG_SUKISU_ULTRA]
            ?: packages[PKG_SUKISU]
            ?: packages[PKG_KERNELSU_NEXT]
            ?: packages[PKG_KERNELSU]
        val isKsu = hasKsu ||
            ksudV.isNotBlank() ||
            suV.contains("kernelsu", ignoreCase = true) ||
            suV.contains("sukisu", ignoreCase = true) ||
            suV.contains("ksu", ignoreCase = true) ||
            ksuPkg != null
        if (isKsu) {
            val combined = "$suV $ksudV"
            val name = when {
                combined.contains("sukisu", ignoreCase = true) ||
                    packages.containsKey(PKG_SUKISU_ULTRA) ||
                    packages.containsKey(PKG_SUKISU) -> "SukiSU Ultra"
                combined.contains("next", ignoreCase = true) ||
                    packages.containsKey(PKG_KERNELSU_NEXT) -> "KernelSU Next"
                else -> "KernelSU"
            }
            val daemonVersion = ksudV.removePrefix("ksud").trim().takeIf { it.isNotEmpty() }
            val daemonCode = suC.takeIf { it.isDigits() }
                ?: suV.substringBefore(':').trim().takeIf { it.isDigits() }
            return RootManagerInfo(
                name = name,
                versionName = ksuPkg?.versionName ?: daemonVersion,
                versionCode = daemonCode ?: ksuPkg?.versionCode,
            )
        }

        val apPkg = packages[PKG_APATCH]
        if (hasAp || apdV.isNotBlank() || suV.contains("apatch", ignoreCase = true) || apPkg != null) {
            val daemonVersion = apdV.removePrefix("apd").trim().takeIf { it.isNotEmpty() }
            val daemonCode = suC.takeIf { it.isDigits() }
                ?: suV.substringBefore(':').trim().takeIf { it.isDigits() }
            return RootManagerInfo(
                name = "APatch",
                versionName = apPkg?.versionName ?: daemonVersion,
                versionCode = daemonCode ?: apPkg?.versionCode,
            )
        }

        if (suV.isNotBlank()) {
            val parts = suV.split(':', limit = 2)
            val version = parts.getOrNull(0)?.trim()?.ifEmpty { null }
            val label = parts.getOrNull(1)?.trim()?.ifEmpty { "Root" } ?: "Root"
            return RootManagerInfo(
                name = label,
                versionName = version,
                versionCode = suC.takeIf { it.isDigits() },
            )
        }
        return null
    }

    private fun readModuleEnabledFromDb(
        context: Context,
        dbBase64: String,
        walBase64: String?,
    ): Boolean? {
        val dbBytes = runCatching { Base64.decode(dbBase64, Base64.DEFAULT) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val walBytes = walBase64
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }

        val tempDir = File(context.cacheDir, "lspd_probe_${UUID.randomUUID()}")
        return try {
            if (!tempDir.mkdirs()) return null
            val dbFile = File(tempDir, "modules_config.db")
            dbFile.writeBytes(dbBytes)
            if (walBytes != null) {
                File(tempDir, "modules_config.db-wal").writeBytes(walBytes)
            }
            val db = openTempSqlite(dbFile, hasWal = walBytes != null) ?: return null
            db.use { queryModuleEnabled(it, PrefsContract.MODULE_PACKAGE_NAME) }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { tempDir.deleteRecursively() }
        }
    }

    private fun openTempSqlite(dbFile: File, hasWal: Boolean): SQLiteDatabase? {
        val noLoc = SQLiteDatabase.NO_LOCALIZED_COLLATORS
        // When a WAL file is copied without its live -shm index, SQLite must replay WAL frames into
        // this throwaway cacheDir copy (never copied back to /data/adb), requiring OPEN_READWRITE.
        if (!hasWal) {
            runCatching {
                return SQLiteDatabase.openDatabase(
                    dbFile.path,
                    null,
                    SQLiteDatabase.OPEN_READONLY or noLoc,
                )
            }
        }
        return runCatching {
            SQLiteDatabase.openDatabase(
                dbFile.path,
                null,
                SQLiteDatabase.OPEN_READWRITE or noLoc,
            )
        }.getOrNull()
    }

    private fun queryModuleEnabled(db: SQLiteDatabase, packageName: String): Boolean? {
        val modulesStateCols = readTableColumns(db, "modules_state")
        val modulesCols = readTableColumns(db, "modules")
        val args = arrayOf(packageName)

        if ("enabled" in modulesStateCols && "module_pkg_name" in modulesStateCols) {
            val result = queryMaxEnabled(
                db = db,
                sql = "SELECT MAX(enabled) FROM modules_state WHERE module_pkg_name = ?",
                args = args,
            )
            return result == true
        }

        if ("enabled" in modulesStateCols &&
            "mid" in modulesStateCols &&
            "mid" in modulesCols &&
            "module_pkg_name" in modulesCols
        ) {
            val result = queryMaxEnabled(
                db = db,
                sql = "SELECT MAX(ms.enabled) FROM modules_state ms INNER JOIN modules m ON ms.mid = m.mid WHERE m.module_pkg_name = ?",
                args = args,
            )
            return result == true
        }

        if ("enabled" in modulesCols && "module_pkg_name" in modulesCols) {
            val result = queryMaxEnabled(
                db = db,
                sql = "SELECT MAX(enabled) FROM modules WHERE module_pkg_name = ?",
                args = args,
            )
            return result == true
        }

        return null
    }

    private fun readTableColumns(db: SQLiteDatabase, tableName: String): Set<String> {
        val columns = mutableSetOf<String>()
        val sql = when (tableName) {
            "modules" -> "PRAGMA table_info(modules)"
            "modules_state" -> "PRAGMA table_info(modules_state)"
            else -> return columns
        }
        db.rawQuery(sql, null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            if (nameIdx < 0) return columns
            while (cursor.moveToNext()) {
                cursor.getString(nameIdx)?.lowercase()?.let(columns::add)
            }
        }
        return columns
    }

    private fun queryMaxEnabled(db: SQLiteDatabase, sql: String, args: Array<String>): Boolean? {
        db.rawQuery(sql, args).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) return null
            return cursor.getInt(0) != 0
        }
    }

    private fun isLikelyXposedModule(mod: ModuleProp): Boolean {
        val hay = "${mod.id} ${mod.name}".lowercase()
        if (mod.hasLspdFiles || mod.hasEdxpFiles) return true
        if (hay.contains("lsposed") ||
            hay.contains("relsp") ||
            hay.contains("edxposed") ||
            hay.contains("xposed") ||
            hay.contains("dreamland") ||
            hay.contains("taichi")
        ) {
            return true
        }
        val desc = mod.description.lowercase()
        if ((hay.contains("vector") || hay.contains("irena")) &&
            (desc.contains("xposed") ||
                desc.contains("lsplant") ||
                desc.contains("lsposed") ||
                desc.contains("art hook") ||
                desc.contains("hooking framework") ||
                mod.author.contains("jingmatrix", ignoreCase = true))
        ) {
            return true
        }
        return !isCompanionModule(hay) && matchesXposedDescription(desc)
    }

    private fun isCompanionModule(hay: String): Boolean {
        return hay.contains("shamiko") ||
            hay.contains("hidemyapplist") ||
            hay.contains("hma")
    }

    private fun matchesXposedDescription(desc: String): Boolean {
        return desc.contains("xposed framework") ||
            desc.contains("xposed api") ||
            desc.contains("art hooking framework") ||
            desc.contains("powered by lsplant") ||
            desc.contains("lsplant") ||
            desc.contains("lsposed framework")
    }

    private fun resolveXposedManager(
        modules: List<ModuleProp>,
        packages: Map<String, PkgVersion>,
        values: Map<String, String>,
    ): XposedManagerInfo? {
        val activeModules = modules.filter { !it.disabled }
        val lspdProcMod = values["LSPD_PROC_MOD"]?.trimEnd('/')?.takeIf { it.isNotEmpty() }

        val preferredModule =
            lspdProcMod?.let { dir -> activeModules.firstOrNull { it.dir.trimEnd('/') == dir } }
                ?: activeModules.firstOrNull { mod ->
                    val hay = "${mod.id} ${mod.name}".lowercase()
                    hay.contains("lsposed") || hay.contains("relsp")
                }
                ?: activeModules.firstOrNull { mod ->
                    val hay = "${mod.id} ${mod.name}".lowercase()
                    hay.contains("edxposed") ||
                        hay.contains("xposed") ||
                        hay.contains("dreamland") ||
                        hay.contains("taichi")
                }
                ?: activeModules.firstOrNull { mod ->
                    val hay = "${mod.id} ${mod.name}".lowercase()
                    val desc = mod.description.lowercase()
                    (hay.contains("vector") || hay.contains("irena")) &&
                        (mod.hasLspdFiles ||
                            desc.contains("xposed") ||
                            desc.contains("lsplant") ||
                            desc.contains("lsposed") ||
                            desc.contains("art hook") ||
                            desc.contains("hooking framework") ||
                            mod.author.contains("jingmatrix", ignoreCase = true))
                }
                ?: activeModules.firstOrNull { it.hasLspdFiles || it.hasEdxpFiles }
                ?: activeModules.firstOrNull { mod ->
                    val hay = "${mod.id} ${mod.name}".lowercase()
                    !isCompanionModule(hay) && matchesXposedDescription(mod.description.lowercase())
                }

        if (preferredModule != null) {
            val displayName = preferredModule.name
                .replace(XPOSED_PREFIX_REGEX, "")
                .trim()
                .ifEmpty { preferredModule.name }
            val version = preferredModule.version
                ?.replace(TRAILING_PAREN_CODE_REGEX, "")
                ?.trim()
                ?.ifEmpty { null }
            return XposedManagerInfo(name = displayName, version = version)
        }

        val hasDisabledXposed = modules.any { it.disabled && isLikelyXposedModule(it) }
        val hasLspdProc = values["HAS_LSPD_PROC"] == "1"
        if (hasDisabledXposed && !hasLspdProc) {
            return null
        }

        val apkCandidates = listOf(
            PKG_LSPOSED to "LSPosed",
            PKG_LSPOSED_ALT to "LSPosed",
            PKG_LSPOSED_JINGMATRIX to "LSPosed",
            PKG_VECTOR to "Vector",
            PKG_EDXPOSED to "EdXposed",
            PKG_DREAMLAND to "Dreamland",
            PKG_XPOSED to "Xposed Installer",
        )
        for ((pkg, label) in apkCandidates) {
            val info = packages[pkg] ?: continue
            return XposedManagerInfo(
                name = label,
                version = info.versionName?.replace(TRAILING_PAREN_CODE_REGEX, "")?.trim(),
            )
        }

        return when {
            values["HAS_VECTOR_DIR"] == "1" -> XposedManagerInfo("Vector", null)
            values["HAS_IRENA_DIR"] == "1" -> XposedManagerInfo("Irena", null)
            values["HAS_LSPD_DIR"] == "1" || hasLspdProc -> XposedManagerInfo("LSPosed", null)
            else -> null
        }
    }

    private fun String.isDigits(): Boolean = isNotEmpty() && all(Char::isDigit)
}
