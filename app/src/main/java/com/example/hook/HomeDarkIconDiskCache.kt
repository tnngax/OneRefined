package com.example.hook

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight app-private disk cache stored inside the launcher's `cacheDir` so dark icons
 * and visual sample indices survive launcher restarts with zero extra permissions.
 *
 * All writes and pruning run asynchronously on a single daemon thread; all I/O is wrapped
 * safely so failures gracefully fall back to live rendering.
 */
internal class HomeDarkIconDiskCache {

    class PersistedComponentEntry(
        val bitmap: Bitmap?,
        val isAdaptive: Boolean,
        val sample16: IntArray?,
    )

    class PersistedVisualSample(
        val componentName: ComponentName,
        val userHandle: UserHandle?,
        val sample16: IntArray,
    )

    private val packageUpdateTimeCache = ConcurrentHashMap<String, Long>()
    private val writesSincePrune = AtomicInteger(0)
    private val pruneInFlight = AtomicBoolean(false)
    private val writerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OneRefined-IconCache").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }

    @Volatile
    private var resolvedCacheDir: File? = null

    fun getCacheDir(context: Context): File? {
        resolvedCacheDir?.let { if (it.exists() || it.mkdirs()) return it }
        return runCatching {
            val base = context.cacheDir ?: return null
            val dir = File(base, CACHE_DIR_NAME)
            if (dir.exists() || dir.mkdirs()) {
                resolvedCacheDir = dir
                dir
            } else {
                null
            }
        }.getOrNull()
    }

    fun getPackageLastUpdateTime(context: Context, packageName: String): Long {
        if (packageName.isEmpty()) return 0L
        packageUpdateTimeCache[packageName]?.let { return it }
        val timestamp = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        }.getOrDefault(0L)
        packageUpdateTimeCache[packageName] = timestamp
        return timestamp
    }

    fun invalidatePackage(context: Context?, packageName: String) {
        if (packageName.isEmpty()) return
        packageUpdateTimeCache.remove(packageName)
        if (context == null) return
        val dir = getCacheDir(context) ?: return
        writerExecutor.execute {
            runCatching {
                File(dir, VISUAL_SAMPLES_FILE).takeIf { it.exists() }?.delete()
            }
        }
    }

    fun readComponent(
        context: Context,
        componentKey: String,
        expectedUpdateTime: Long,
    ): PersistedComponentEntry? {
        val dir = getCacheDir(context) ?: return null
        val file = File(dir, componentFileName(componentKey))
        if (!file.isFile || file.length() < COMPONENT_HEADER_MIN_BYTES) return null
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file), 8192)).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                if (magic != COMPONENT_MAGIC || version != CACHE_VERSION) {
                    file.delete()
                    return null
                }
                val savedUpdateTime = input.readLong()
                if (savedUpdateTime != expectedUpdateTime) {
                    file.delete()
                    return null
                }
                val isAdaptive = input.readByte().toInt() != 0
                val hasSample16 = input.readByte().toInt() != 0
                val sample16 = if (hasSample16) {
                    IntArray(SAMPLE_16_LEN) { input.readInt() }
                } else {
                    null
                }
                val pngLength = input.readInt()
                if (!isAdaptive) {
                    return PersistedComponentEntry(
                        bitmap = null,
                        isAdaptive = false,
                        sample16 = sample16,
                    )
                }
                if (pngLength <= 0 || pngLength > MAX_PNG_BYTES) {
                    file.delete()
                    return null
                }
                val pngBytes = ByteArray(pngLength)
                input.readFully(pngBytes)
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bmp = BitmapFactory.decodeByteArray(pngBytes, 0, pngLength, opts)
                if (bmp == null || bmp.isRecycled) {
                    file.delete()
                    return null
                }
                PersistedComponentEntry(
                    bitmap = bmp,
                    isAdaptive = true,
                    sample16 = sample16,
                )
            }
        }.getOrNull()
    }

    fun writeComponentAsync(
        context: Context,
        componentKey: String,
        lastUpdateTime: Long,
        bitmap: Bitmap?,
        isAdaptive: Boolean,
        sample16: IntArray?,
    ) {
        val dir = getCacheDir(context) ?: return
        val safeBitmap = if (isAdaptive && bitmap != null && !bitmap.isRecycled) {
            runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        } else {
            null
        }
        val sampleCopy = sample16?.takeIf { it.size == SAMPLE_16_LEN }?.copyOf()
        val fileName = componentFileName(componentKey)
        writerExecutor.execute {
            try {
                writeComponentFile(
                    dir = dir,
                    fileName = fileName,
                    lastUpdateTime = lastUpdateTime,
                    bitmap = safeBitmap,
                    isAdaptive = isAdaptive && safeBitmap != null,
                    sample16 = sampleCopy,
                )
                maybePrune(dir)
            } finally {
                safeBitmap?.recycle()
            }
        }
    }

    fun readBitmap(context: Context, hashKey: Int): Bitmap? {
        val dir = getCacheDir(context) ?: return null
        val file = File(dir, bitmapFileName(hashKey))
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_PNG_BYTES) return null
        return runCatching {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)?.takeIf { !it.isRecycled }
        }.getOrNull()
    }

    fun writeBitmapAsync(context: Context, hashKey: Int, bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        val dir = getCacheDir(context) ?: return
        val safeBitmap = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return
        val fileName = bitmapFileName(hashKey)
        writerExecutor.execute {
            try {
                val target = File(dir, fileName)
                val tmp = File(dir, "$fileName.tmp")
                val ok = runCatching {
                    FileOutputStream(tmp).use { out ->
                        BufferedOutputStream(out, 8192).use { buffered ->
                            safeBitmap.compress(Bitmap.CompressFormat.PNG, 100, buffered)
                        }
                    }
                }.getOrDefault(false)
                if (ok && tmp.length() in 1L..MAX_PNG_BYTES.toLong()) {
                    if (target.exists()) target.delete()
                    tmp.renameTo(target)
                } else {
                    tmp.delete()
                }
                maybePrune(dir)
            } finally {
                safeBitmap.recycle()
            }
        }
    }

    fun readVisualSamples(context: Context): List<PersistedVisualSample>? {
        val dir = getCacheDir(context) ?: return null
        val file = File(dir, VISUAL_SAMPLES_FILE)
        if (!file.isFile || file.length() < 12L) return null
        val userMap = resolveProfileHandles(context)
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file), 16384)).use { input ->
                val magic = input.readInt()
                val version = input.readInt()
                if (magic != VISUAL_SAMPLES_MAGIC || version != CACHE_VERSION) {
                    file.delete()
                    return null
                }
                val count = input.readInt()
                if (count < 0 || count > MAX_VISUAL_SAMPLES) {
                    file.delete()
                    return null
                }
                val list = ArrayList<PersistedVisualSample>(count)
                for (i in 0 until count) {
                    val flattened = input.readUTF()
                    val userId = input.readInt()
                    val sample16 = IntArray(SAMPLE_16_LEN) { input.readInt() }
                    val cn = ComponentName.unflattenFromString(flattened) ?: continue
                    val handle = if (userId == 0) null else (userMap[userId] ?: Process.myUserHandle())
                    list.add(PersistedVisualSample(cn, handle, sample16))
                }
                list
            }
        }.getOrNull()
    }

    fun writeVisualSamplesAsync(
        context: Context,
        samples: List<PersistedVisualSample>,
    ) {
        val dir = getCacheDir(context) ?: return
        val snapshot = samples.take(MAX_VISUAL_SAMPLES).map {
            PersistedVisualSample(
                componentName = it.componentName,
                userHandle = it.userHandle,
                sample16 = it.sample16.copyOf(),
            )
        }
        writerExecutor.execute {
            runCatching {
                val target = File(dir, VISUAL_SAMPLES_FILE)
                val tmp = File(dir, "$VISUAL_SAMPLES_FILE.tmp")
                DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 16384)).use { out ->
                    out.writeInt(VISUAL_SAMPLES_MAGIC)
                    out.writeInt(CACHE_VERSION)
                    out.writeInt(snapshot.size)
                    for (entry in snapshot) {
                        out.writeUTF(entry.componentName.flattenToShortString())
                        out.writeInt(entry.userHandle?.hashCode() ?: 0)
                        for (px in entry.sample16) {
                            out.writeInt(px)
                        }
                    }
                    out.flush()
                }
                if (target.exists()) target.delete()
                tmp.renameTo(target)
            }
        }
    }

    fun clearAll(context: Context) {
        packageUpdateTimeCache.clear()
        val dir = getCacheDir(context) ?: return
        runCatching {
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    internal fun flushForTests() {
        runCatching {
            writerExecutor.submit {}.get()
        }
    }

    private fun writeComponentFile(
        dir: File,
        fileName: String,
        lastUpdateTime: Long,
        bitmap: Bitmap?,
        isAdaptive: Boolean,
        sample16: IntArray?,
    ) {
        val pngBytes = if (isAdaptive && bitmap != null) {
            runCatching {
                val baos = ByteArrayOutputStream(8192)
                if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)) {
                    baos.toByteArray()
                } else {
                    null
                }
            }.getOrNull()
        } else {
            null
        }
        if (isAdaptive && (pngBytes == null || pngBytes.isEmpty() || pngBytes.size > MAX_PNG_BYTES)) {
            return
        }
        val target = File(dir, fileName)
        val tmp = File(dir, "$fileName.tmp")
        val ok = runCatching {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 8192)).use { out ->
                out.writeInt(COMPONENT_MAGIC)
                out.writeInt(CACHE_VERSION)
                out.writeLong(lastUpdateTime)
                out.writeByte(if (isAdaptive && pngBytes != null) 1 else 0)
                val validSample = sample16 != null && sample16.size == SAMPLE_16_LEN
                out.writeByte(if (validSample) 1 else 0)
                if (validSample) {
                    for (px in sample16) {
                        out.writeInt(px)
                    }
                }
                out.writeInt(pngBytes?.size ?: 0)
                if (pngBytes != null) {
                    out.write(pngBytes)
                }
                out.flush()
            }
            true
        }.getOrDefault(false)
        if (ok) {
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } else {
            tmp.delete()
        }
    }

    private fun maybePrune(dir: File) {
        if (writesSincePrune.incrementAndGet() < PRUNE_INTERVAL_WRITES) return
        if (!pruneInFlight.compareAndSet(false, true)) return
        writesSincePrune.set(0)
        try {
            val files = dir.listFiles()?.filter {
                it.isFile && it.name != VISUAL_SAMPLES_FILE && !it.name.endsWith(".tmp")
            } ?: return
            if (files.size <= MAX_DISK_FILES) return
            val sorted = files.sortedBy { it.lastModified() }
            val toDelete = sorted.size - TARGET_DISK_FILES_AFTER_PRUNE
            for (i in 0 until toDelete.coerceAtLeast(0)) {
                runCatching { sorted[i].delete() }
            }
        } finally {
            pruneInFlight.set(false)
        }
    }

    private fun resolveProfileHandles(context: Context): Map<Int, UserHandle> {
        val map = HashMap<Int, UserHandle>(2)
        val userManager = runCatching {
            context.getSystemService(Context.USER_SERVICE) as? UserManager
        }.getOrNull() ?: return map
        val profiles = runCatching { userManager.userProfiles }.getOrNull() ?: return map
        for (profile in profiles) {
            map[profile.hashCode()] = profile
        }
        return map
    }

    private fun componentFileName(componentKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(componentKey.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(38)
        sb.append("c_")
        for (i in 0 until 16) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX_CHARS[b ushr 4])
            sb.append(HEX_CHARS[b and 0x0F])
        }
        sb.append(".dico")
        return sb.toString()
    }

    private fun bitmapFileName(hashKey: Int): String {
        return "b_${Integer.toHexString(hashKey)}.png"
    }

    companion object {
        private const val CACHE_DIR_NAME = "onerefined_dark_icons_v1"
        private const val VISUAL_SAMPLES_FILE = "visual_samples.bin"
        private const val CACHE_VERSION = 1
        private const val COMPONENT_MAGIC = 0x4F524449 // "ORDI"
        private const val VISUAL_SAMPLES_MAGIC = 0x4F525653 // "ORVS"
        private const val COMPONENT_HEADER_MIN_BYTES = 22L
        private const val SAMPLE_16_LEN = 256
        private const val MAX_PNG_BYTES = 512 * 1024
        private const val MAX_VISUAL_SAMPLES = 1500
        private const val MAX_DISK_FILES = 500
        private const val TARGET_DISK_FILES_AFTER_PRUNE = 400
        private const val PRUNE_INTERVAL_WRITES = 32
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
