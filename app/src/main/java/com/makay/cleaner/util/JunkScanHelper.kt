package com.makay.cleaner.util

import android.content.Context
import android.os.Environment
import com.makay.cleaner.data.AppCacheRepository
import com.makay.cleaner.data.CleaningRecorder
import com.makay.cleaner.data.RecycleBinRepository
import com.makay.cleaner.scanner.ApkRemnantScanner
import com.makay.cleaner.scanner.CorpseFinder
import com.makay.cleaner.scanner.SystemCleanerScanner
import java.io.File

/**
 * Skor yalnızca silinebilen dosya junk’ıdır. RAM tahmini skora girmez;
 * kilitli sistem önbelleği ayrı tutulur.
 *
 * Optimizasyon kazancı: yalnızca kaynak dosyası gerçekten yok olan
 * kalıcı silmeler + (mümkünse) sistem önbelleği geri kazanımı.
 * Çöp kutusuna taşıma “alan kazandık” sayılmaz.
 */
object JunkScanHelper {

    /** Öncelikli güvenli varsayılanlar (önbellek + geçici). */
    val SAFE_CATEGORY_IDS: Set<String> = setOf("cache", "tmp")

    /** Kullanıcı onayı önerilen kategoriler (APK / indirme / artık). */
    val REVIEW_CATEGORY_IDS: Set<String> = setOf("apk", "unused", "residue")

    fun isSafeCategory(id: String): Boolean = id in SAFE_CATEGORY_IDS

    data class JunkCategory(
        val id: String,
        val title: String,
        val sizeBytes: Long,
        val fileCount: Int
    )

    data class JunkReport(
        val categories: List<JunkCategory>,
        val totalBytes: Long,
        val cleanableBytes: Long = totalBytes,
        val lockedBytes: Long = 0L
    )

    data class CleanResult(
        val filesDeleted: Int,
        /** Gerçekten boşalan / kalıcı silinen bayt (çöp taşıması hariç). */
        val spaceSaved: Long,
        val categoriesCleaned: Int,
        /** Çöp kutusuna taşınan (diskte hâlâ yer kaplar). */
        val movedToTrashBytes: Long = 0L,
        /** StatFs ile ölçülen boş alan artışı. */
        val freeSpaceGained: Long = 0L,
        val lockedRemaining: Long = 0L,
        /** Silinemeyen / hata veren öğe sayısı. */
        val failedCount: Int = 0,
        /** SystemFileGuard ile atlanan korumalı öğe. */
        val skippedProtected: Int = 0
    )

    /** Varsayılan tarama zaman aşımı (ms). */
    const val DEFAULT_SCAN_TIMEOUT_MS = 90_000L
    const val DEEP_SCAN_TIMEOUT_MS = 180_000L

    enum class ScanDepth {
        /** Ana ekran / widget: daha düşük limit, kısa süre. */
        QUICK,
        /** Cleaner hub: daha geniş kapsam, yüksek limit. */
        DEEP
    }

    fun scan(
        context: Context,
        timeoutMs: Long = DEFAULT_SCAN_TIMEOUT_MS,
        cancelled: () -> Boolean = { false }
    ): JunkReport =
        scanInternal(
            context,
            deadlineMs = System.currentTimeMillis() + timeoutMs,
            depth = ScanDepth.QUICK,
            cancelled = cancelled
        )

    /** Cleaner hub için geniş kapsamlı tarama (daha yüksek limit / uzun timeout). */
    fun deepScan(
        context: Context,
        timeoutMs: Long = DEEP_SCAN_TIMEOUT_MS,
        cancelled: () -> Boolean = { false }
    ): JunkReport =
        scanInternal(
            context,
            deadlineMs = System.currentTimeMillis() + timeoutMs,
            depth = ScanDepth.DEEP,
            cancelled = cancelled
        )

    private fun scanInternal(
        context: Context,
        deadlineMs: Long,
        depth: ScanDepth,
        cancelled: () -> Boolean
    ): JunkReport {
        fun timedOut(): Boolean = System.currentTimeMillis() > deadlineMs || cancelled()
        if (timedOut()) {
            return JunkReport(categories = emptyList(), totalBytes = 0L)
        }
        val cache = cacheEntries(context)
        if (timedOut()) {
            return JunkReport(categories = emptyList(), totalBytes = 0L)
        }
        val thumbs = thumbnailFiles(context)
        val extra = extraCacheFiles(context, deep = depth == ScanDepth.DEEP)
        val seen = mutableSetOf<String>()
        fun File.takeUnique(): Boolean = seen.add(absolutePath)

        val cacheFiles = (cache.map { it.file } + thumbs + extra).filter { it.takeUnique() }
        val systemLimit = if (depth == ScanDepth.DEEP) 8000 else 2500
        val unusedAgeDays = if (depth == ScanDepth.DEEP) 3 else 7
        val system = if (timedOut()) emptyList() else systemItems(context, systemLimit)
            .filter { FilePurger.canRemove(context, it.file) && it.file.takeUnique() }
        val corpses = if (timedOut()) emptyList() else corpseItems(context)
            .filter { FilePurger.canRemove(context, File(it.path)) && File(it.path).takeUnique() }
        val apks = if (timedOut()) emptyList() else apkItems(if (depth == ScanDepth.DEEP) 0 else 1)
            .filter { FilePurger.canRemove(context, it.file) && it.file.takeUnique() }
        val unused = if (timedOut()) emptyList() else unusedDownloadFiles(context, unusedAgeDays).filter {
            FilePurger.canRemove(context, it) && it.takeUnique()
        }

        val walkedCache = cacheFiles.sumOf { it.length() }
        val statsCache = SystemCacheReclaimer.queryCacheBytes(context)
        val lockedCache = (statsCache - walkedCache).coerceAtLeast(0L)

        val cats = listOf(
            JunkCategory("cache", "Önbellek dosyaları", walkedCache, cacheFiles.size),
            JunkCategory("unused", "Kullanılmayan dosyalar", unused.sumOf { it.length() }, unused.size),
            JunkCategory("apk", "Paketler", apks.sumOf { it.sizeBytes }, apks.size),
            JunkCategory("residue", "Artık dosyalar", corpses.sumOf { it.sizeBytes }, corpses.size),
            JunkCategory("tmp", "Geçici dosyalar", system.sumOf { it.sizeBytes }, system.size)
        )
        val cleanable = cats.sumOf { it.sizeBytes }
        return JunkReport(
            categories = cats,
            totalBytes = cleanable,
            cleanableBytes = cleanable,
            lockedBytes = lockedCache
        )
    }

    /** Tek dokunuş Optimizasyon: önbellek/geçici kalıcı, APK/artık çöpe. */
    fun cleanAll(context: Context): CleanResult =
        cleanSelected(
            context,
            // "unused" (eski indirmeler) tek dokunuşta SİLİNMEZ: kullanıcının
            // PDF/fotoğraf/arşiv gibi gerçek dosyaları yanlışlıkla gitmesin.
            setOf("cache", "apk", "residue", "tmp"),
            recordAs = "Optimizasyon",
            useTrash = true,
            reclaimSystemCache = true
        )

    /**
     * @param useTrash true ise kullanıcıya görünen tüm dosya silmeleri (önbellek, geçici,
     *                 APK, indirme, artık) çöp kutusuna taşınır; 30 gün içinde geri alınabilir.
     *                 false ise kalıcı silinir. Yalnızca uygulamanın kendi önbelleği kalıcı silinir.
     * @param reclaimSystemCache StorageStats / freeStorage ile OEM benzeri deneme.
     */
    fun cleanSelected(
        context: Context,
        categoryIds: Set<String>,
        recordAs: String? = "Optimizasyon",
        useTrash: Boolean = true,
        reclaimSystemCache: Boolean = categoryIds.contains("cache")
    ): CleanResult {
        if (categoryIds.isEmpty()) return CleanResult(0, 0, 0)

        val freeBefore = StorageFreeSpace.snapshot()
        val lockedBefore = SystemCacheReclaimer.queryCacheBytes(context)
        val trash = if (useTrash) RecycleBinRepository(context) else null

        var deleted = 0
        var hardSaved = 0L
        var trashedBytes = 0L
        var cats = 0
        var failed = 0
        val deadlineMs = System.currentTimeMillis() + DEFAULT_SCAN_TIMEOUT_MS
        fun timedOut(): Boolean = System.currentTimeMillis() > deadlineMs

        fun fileSize(file: File): Long = when {
            file.isFile -> file.length()
            file.isDirectory -> FilePurger.dirSizePublic(file)
            else -> 0L
        }

        /** Kalıcı silme — yalnızca kaynak yoksa say. */
        fun purgeHard(file: File, category: String): Boolean {
            if (timedOut()) return false
            if (!file.exists()) return false
            if (!FilePurger.canRemove(context, file)) {
                SystemFileGuard.recordSkipped()
                return false
            }
            val size = fileSize(file)
            val ok = FilePurger.remove(context, file, trash = null, category = category)
            if (ok && !file.exists() && size > 0L) {
                deleted++
                hardSaved += size
                return true
            }
            failed++
            return false
        }

        /** Çöp: orijinal yok ama alan hemen açılmaz. */
        fun purgeTrash(file: File, category: String): Boolean {
            if (trash == null) return purgeHard(file, category)
            if (timedOut()) return false
            if (!file.exists()) return false
            if (!FilePurger.canRemove(context, file)) {
                SystemFileGuard.recordSkipped()
                return false
            }
            val size = fileSize(file)
            val ok = FilePurger.remove(context, file, trash, category)
            if (ok && !file.exists() && size > 0L) {
                deleted++
                trashedBytes += size
                return true
            }
            failed++
            return false
        }

        if ("cache" in categoryIds) {
            cats++
            // Kendi + erişilebilir önbellek: her zaman kalıcı
            FilePurger.wipeOwnCaches(context).also {
                deleted += it.filesDeleted
                hardSaved += it.spaceSaved
            }
            cacheEntries(context).forEach { purgeTrash(it.file, "Önbellek") }
            thumbnailFiles(context).forEach { purgeTrash(it, "Küçük resim") }
            extraCacheFiles(context).forEach { purgeTrash(it, "Uygulama önbelleği") }
        }

        if ("unused" in categoryIds) {
            cats++
            unusedDownloadFiles(context, 7).forEach { f ->
                if (useTrash) purgeTrash(f, "Eski indirme") else purgeHard(f, "Eski indirme")
            }
        }

        if ("apk" in categoryIds) {
            cats++
            apkItems(0).forEach { item ->
                if (useTrash) purgeTrash(item.file, "APK") else purgeHard(item.file, "APK")
            }
        }

        if ("residue" in categoryIds) {
            cats++
            val finder = CorpseFinder(context)
            corpseItems(context).forEach { corpse ->
                val target = File(corpse.path)
                if (!target.exists()) return@forEach
                if (useTrash) {
                    purgeTrash(target, "Artık")
                } else {
                    val (s, c) = finder.deleteCorpse(corpse)
                    if (!target.exists() && (c > 0 || s > 0)) {
                        hardSaved += s
                        deleted += c.coerceAtLeast(1)
                    } else {
                        purgeHard(target, "Artık")
                    }
                }
            }
        }

        if ("tmp" in categoryIds) {
            cats++
            systemItems(context, 4000).forEach { item ->
                // Silinen dosya çöp kutusunda toplanır; kullanıcı geri alabilir.
                purgeTrash(item.file, item.reason)
            }
        }

        if (reclaimSystemCache && "cache" in categoryIds) {
            val sys = SystemCacheReclaimer.reclaim(context)
            // Dış önbellek silmeleri hardSaved’a eklenmiş olabilir; yalnızca ek paket dokunuşu say
            if (sys.packagesTouched > 0) deleted += sys.packagesTouched
            // reclaim içindeki dosya silmeleri — yalnızca henüz sayılmayan artış
            if (sys.bytesFreed > hardSaved) {
                hardSaved = sys.bytesFreed
            }
        }

        // StatFs doğrulaması (kısa gecikme — IO iş parçacığında)
        Thread.sleep(120)
        val freeAfter = StorageFreeSpace.snapshot()
        val freeGained = StorageFreeSpace.gained(freeBefore, freeAfter)
        val lockedAfter = SystemCacheReclaimer.queryCacheBytes(context)
        val lockedDrop = (lockedBefore - lockedAfter).coerceAtLeast(0L)

        // Alternatif uygulamalar boş alan / sistem önbelleğine bakar.
        // Öncelik: ölçülen boş alan artışı; yoksa doğrulanmış kalıcı silme; sonra kilitli önbellek düşüşü.
        // Tarama farkı (beforeScan-afterScan) ASLA kullanılmaz — sahte başarı üretir.
        val spaceSaved = when {
            freeGained > 0L -> freeGained
            hardSaved > 0L -> hardSaved
            lockedDrop > 0L -> lockedDrop
            else -> 0L
        }

        val skipped = SystemFileGuard.consumeSkippedCount()
        if (spaceSaved > 0L && recordAs != null) {
            CleaningRecorder.record(
                context,
                recordAs,
                spaceSaved,
                deleted.coerceAtLeast(1)
            )
        }

        return CleanResult(
            filesDeleted = deleted,
            spaceSaved = spaceSaved,
            categoriesCleaned = cats,
            movedToTrashBytes = trashedBytes,
            freeSpaceGained = freeGained,
            lockedRemaining = lockedAfter,
            failedCount = failed,
            skippedProtected = skipped
        )
    }

    /**
     * Temizlik skoru: yalnızca silinebilir junk.
     * Hariç tutulanlar, kilitli sistem önbelleği, kullanılmayan uygulamalar
     * ve depolama doluluğu skora girmez — bunlar ayrı ekranlarda gösterilir.
     * Silinebilir junk ≤ 1 MB ise skor %100’dür.
     */
    @Suppress("UNUSED_PARAMETER")
    fun optimizationScore(
        junkBytes: Long,
        storageUsagePercent: Float = 0f,
        unusedApps: Int = 0
    ): Int {
        val junkMb = junkBytes / (1024.0 * 1024.0)
        val junkPenalty = when {
            junkMb <= 1.0 -> 0
            junkMb < 50 -> 5
            junkMb < 200 -> 8
            junkMb < 500 -> 10
            junkMb < 1024 -> 12
            junkMb < 4096 -> 15
            else -> 20
        }
        return (100 - junkPenalty).coerceIn(35, 100)
    }

    private fun cacheEntries(context: Context): List<AppCacheRepository.CacheFileEntry> = try {
        AppCacheRepository(context).scanAccessibleCacheFiles()
            .filter { FilePurger.canRemove(context, it.file) }
    } catch (e: Exception) {
        SoftErrorLogger.warn("JunkScan", "cacheEntries başarısız", e)
        emptyList()
    }

    private fun thumbnailFiles(context: Context): List<File> {
        val ext = Environment.getExternalStorageDirectory() ?: return emptyList()
        val roots = listOf(
            File(ext, "DCIM/.thumbnails"),
            File(ext, "Pictures/.thumbnails"),
            File(ext, ".thumbnails")
        )
        val out = mutableListOf<File>()
        roots.forEach { dir ->
            if (!dir.exists()) return@forEach
            try {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && FilePurger.canRemove(context, f)) out.add(f)
                    else if (f.isDirectory) {
                        f.listFiles()?.forEach { child ->
                            if (child.isFile && FilePurger.canRemove(context, child)) out.add(child)
                        }
                    }
                }
            } catch (e: Exception) {
                SoftErrorLogger.warn("JunkScan", "thumbnailFiles: ${dir.name}", e)
            }
        }
        return out
    }

    private fun systemItems(context: Context, maxItems: Int = 500) = try {
        SystemCleanerScanner(context).scan(maxItems = maxItems)
    } catch (e: Exception) {
        SoftErrorLogger.warn("JunkScan", "systemItems başarısız", e)
        emptyList()
    }

    private fun corpseItems(context: Context) = try {
        CorpseFinder(context).scan()
    } catch (e: Exception) {
        SoftErrorLogger.warn("JunkScan", "corpseItems başarısız", e)
        emptyList()
    }

    private fun apkItems(minAgeDays: Int = 1) = try {
        ApkRemnantScanner().scan(minAgeDays = minAgeDays, limit = if (minAgeDays <= 0) 400 else 200)
    } catch (e: Exception) {
        SoftErrorLogger.warn("JunkScan", "apkItems başarısız", e)
        emptyList()
    }

    private fun unusedDownloadFiles(context: Context, minAgeDays: Int = 30): List<File> {
        val roots = listOfNotNull(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            File(Environment.getExternalStorageDirectory(), "Download")
        ).distinctBy { it.absolutePath }
        // Güvenlik: yalnızca gerçek indirme artıkları. Kullanıcının PDF/fotoğraf/
        // belge gibi dosyaları yaşlarına bakılmaksızın bu kategoriye girmez.
        val junkExt = setOf("apk", "tmp", "temp", "crdownload", "part", "partial", "log", "bak")
        val threshold = System.currentTimeMillis() - minAgeDays.coerceAtLeast(1) * 24L * 3600_000
        val out = mutableListOf<File>()
        roots.forEach { dir ->
            if (!dir.exists()) return@forEach
            try {
                dir.listFiles()?.forEach { f ->
                    if (out.size >= 400) return@forEach
                    if (!f.isFile) return@forEach
                    if (!FilePurger.canRemove(context, f)) return@forEach
                    val ext = f.extension.lowercase()
                    // Artık uzantıları her zaman; diğer dosyalar hiçbir zaman.
                    if (ext !in junkExt) return@forEach
                    if (f.lastModified() >= threshold) return@forEach
                    if (f.length() > 20 * 1024) out.add(f)
                }
            } catch (e: Exception) {
                SoftErrorLogger.warn("JunkScan", "unusedDownloadFiles: ${dir.name}", e)
            }
        }
        return out
    }

    private fun extraCacheFiles(context: Context, deep: Boolean = false): List<File> {
        val ext = Environment.getExternalStorageDirectory() ?: return emptyList()
        val roots = mutableListOf(
            File(ext, "Android/data/com.whatsapp/cache"),
            File(ext, "Android/data/org.telegram.messenger/cache"),
            File(ext, "Android/data/com.instagram.android/cache"),
            File(ext, "Android/data/com.twitter.android/cache"),
            File(ext, "Android/data/com.facebook.katana/cache"),
            File(ext, "Android/data/com.google.android.youtube/cache"),
            File(ext, "Android/data/com.google.android.youtube.tv/cache"),
            File(ext, "Android/data/com.netflix.ninja/cache"),
            File(ext, "Android/data/org.videolan.vlc/cache")
        )
        roots.addAll(TvHelper.getTvStreamingCachePaths(context))
        val out = mutableListOf<File>()
        val maxFiles = if (deep) 4000 else 1500
        val maxDepth = if (deep) 6 else 4
        fun walk(dir: File, depth: Int) {
            if (depth > maxDepth || out.size >= maxFiles) return
            if (!dir.exists()) return
            try {
                dir.listFiles()?.forEach { child ->
                    if (out.size >= maxFiles) return
                    if (child.isDirectory) walk(child, depth + 1)
                    else if (child.isFile && FilePurger.canRemove(context, child) && child.length() > 0) {
                        out.add(child)
                    }
                }
            } catch (e: Exception) {
                SoftErrorLogger.warn("JunkScan", "extraCacheFiles walk", e)
            }
        }
        roots.distinctBy { it.absolutePath }.forEach { walk(it, 0) }
        return out
    }
}
