package com.stash.data.download.perf

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.min
import kotlin.random.Random

/**
 * Optimasi jalur YouTube: cache stream URL antar-lane, klasifikasi retry,
 * dan resolve batch paralel terbatas.
 *
 * Konteks audit (master d66d040): download sudah 8 slot paralel
 * (DownloadSlots.COUNT), fast-client yt-dlp ~8 dtk vs ~30 dtk default
 * (komentar DownloadExecutor), preview InnerTube 8 / yt-dlp cap-1
 * (PreviewUrlExtractor, cap-1 karena crash JNI). Yang belum ada:
 *  1. URL hasil ekstraksi lane streaming/preview dibuang; download lagu
 *     yang sama mengekstrak ulang dari nol.
 *  2. PreviewUrlCache tanpa TTL/kapasitas — URL googlevideo kedaluwarsa
 *     (param `expire`) tapi tetap disajikan sampai proses mati.
 *  3. Retry tidak membedakan 429/bot-check (perlu backoff panjang) dari
 *     video unavailable (jangan retry) dan format gated (ganti client).
 *  4. Resolve playlist (search+match per lagu) sekuensial per lagu di
 *     luar slot download; lagu duplikat dicari berulang.
 */

/** Lane asal URL. Hanya [YTDLP] yang aman untuk download file penuh. */
enum class StreamLane { INNERTUBE, YTDLP }

data class CachedStream(
    val videoId: String,
    val url: String,
    val lane: StreamLane,
    val codec: String?,
    /** Epoch ms kedaluwarsa URL; dari param `expire` googlevideo bila ada. */
    val expiresAtMs: Long,
)

/**
 * Cache videoId -> stream URL, LRU terbatas + TTL dari `expire`.
 *
 * URL InnerTube PO-token-gated hanya melayani ~1 MB pertama (bukti
 * on-device di PreviewUrlExtractor), jadi [getForDownload] hanya
 * mengembalikan lane YTDLP. Lane INNERTUBE tetap berguna untuk preview.
 */
class StreamUrlCache(
    private val maxEntries: Int = 256,
    private val safetyMarginMs: Long = 60_000,
    private val defaultTtlMs: Long = 30 * 60_000,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val map = object : LinkedHashMap<String, CachedStream>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedStream>) =
            size > maxEntries
    }

    @Synchronized
    fun put(videoId: String, url: String, lane: StreamLane, codec: String? = null) {
        val expireSec = EXPIRE_REGEX.find(url)?.groupValues?.get(1)?.toLongOrNull()
        val expiresAt = expireSec?.times(1000) ?: (nowMs() + defaultTtlMs)
        // Jangan simpan URL yang sudah hampir mati.
        if (expiresAt - nowMs() <= safetyMarginMs) return
        map[videoId] = CachedStream(videoId, url, lane, codec, expiresAt)
    }

    @Synchronized
    fun get(videoId: String): CachedStream? {
        val hit = map[videoId] ?: return null
        if (hit.expiresAtMs - nowMs() <= safetyMarginMs) {
            map.remove(videoId)
            return null
        }
        return hit
    }

    /** URL yang boleh dipakai download file penuh, atau null. */
    fun getForDownload(videoId: String): CachedStream? =
        get(videoId)?.takeIf { it.lane == StreamLane.YTDLP }

    @Synchronized
    fun invalidate(videoId: String) { map.remove(videoId) }

    @Synchronized
    fun size(): Int = map.size

    private companion object {
        val EXPIRE_REGEX = Regex("""[?&]expire=(\d{9,})""")
    }
}

/** Klasifikasi kegagalan yt-dlp/InnerTube untuk keputusan retry. */
enum class YtFailure {
    /** 429 / bot-check / PO token: backoff panjang, jangan hantam lagi. */
    RATE_LIMITED,
    /** Jaringan putus/timeout/5xx: retry pendek. */
    TRANSIENT,
    /** Format tidak tersedia di client ini: ganti client, bukan retry sama. */
    FORMAT_GATED,
    /** Video unavailable/private/removed/geo: jangan retry. */
    PERMANENT,
    UNKNOWN,
}

object YtRetryPolicy {
    fun classify(message: String?): YtFailure {
        val m = message?.lowercase().orEmpty()
        return when {
            m.isEmpty() -> YtFailure.UNKNOWN
            "429" in m || "too many requests" in m || "sign in to confirm" in m ||
                "not a bot" in m || "po token" in m || "potoken" in m -> YtFailure.RATE_LIMITED
            "requested format is not available" in m || "no video formats" in m -> YtFailure.FORMAT_GATED
            "video unavailable" in m || "private video" in m || "has been removed" in m ||
                "not available in your country" in m || "age-restricted" in m ||
                "members-only" in m -> YtFailure.PERMANENT
            "timed out" in m || "timeout" in m || "connection" in m || "eof" in m ||
                "503" in m || "502" in m || "500" in m || "temporary" in m -> YtFailure.TRANSIENT
            else -> YtFailure.UNKNOWN
        }
    }

    /** Maks percobaan total (termasuk pertama) per kelas. */
    fun maxAttempts(failure: YtFailure): Int = when (failure) {
        YtFailure.PERMANENT, YtFailure.FORMAT_GATED -> 1
        YtFailure.RATE_LIMITED -> 2
        YtFailure.TRANSIENT -> 3
        YtFailure.UNKNOWN -> 2
    }

    /**
     * Jeda sebelum percobaan ke-[attempt] (1-based untuk retry pertama),
     * eksponensial + jitter penuh, ter-cap. RATE_LIMITED mulai jauh lebih
     * panjang karena retry cepat memperpanjang blokir.
     */
    fun backoffMs(failure: YtFailure, attempt: Int, random: Random = Random.Default): Long {
        val base = when (failure) {
            YtFailure.RATE_LIMITED -> 30_000L
            YtFailure.TRANSIENT -> 1_000L
            else -> 2_000L
        }
        val cap = if (failure == YtFailure.RATE_LIMITED) 300_000L else 30_000L
        val exp = min(cap, base shl min(attempt - 1, 4).coerceAtLeast(0))
        return exp / 2 + random.nextLong(exp / 2 + 1)
    }
}

/** Jalankan [block] dengan retry sesuai [YtRetryPolicy]; null = menyerah. */
suspend fun <T> withYtRetry(
    classify: (Throwable) -> YtFailure = { YtRetryPolicy.classify(it.message) },
    block: suspend (attempt: Int) -> T,
): T {
    var attempt = 1
    while (true) {
        try {
            return block(attempt)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            val failure = classify(e)
            if (attempt >= YtRetryPolicy.maxAttempts(failure)) throw e
            delay(YtRetryPolicy.backoffMs(failure, attempt))
            attempt++
        }
    }
}

/**
 * Resolve batch (search+match) playlist: paralel terbatas, dedup kunci,
 * urutan hasil dipertahankan, kegagalan satu item tidak menjatuhkan batch.
 *
 * [keyOf] menormalisasi identitas lagu (mis. artist|title lowercase) atau
 * videoId yang sudah diketahui; item berkunci sama hanya di-resolve sekali.
 * Paralelisme default 4: InnerTube search murah (~0,3–1 dtk) tapi 8 slot
 * download sudah membebani jaringan/CPU; resolve tidak boleh merebutnya.
 */
suspend fun <T, R> resolveBatch(
    items: List<T>,
    parallelism: Int = 4,
    keyOf: (T) -> String,
    resolve: suspend (T) -> R?,
): List<R?> = coroutineScope {
    val gate = Semaphore(parallelism.coerceAtLeast(1))
    val unique = LinkedHashMap<String, T>()
    for (item in items) unique.putIfAbsent(keyOf(item), item)
    val resolved = unique.entries.map { (key, item) ->
        async { key to gate.withPermit { runCatching { resolve(item) }.getOrNull() } }
    }.awaitAll().toMap()
    items.map { resolved[keyOf(it)] }
}

/**
 * Cache hasil pencarian InnerTube per query ternormalisasi + negative
 * cache singkat, supaya strategi query berulang antar-lagu/antar-sync
 * tidak memukul InnerTube lagi. TTL pendek: katalog berubah.
 */
class SearchResultCache<V>(
    private val maxEntries: Int = 128,
    private val ttlMs: Long = 10 * 60_000,
    private val negativeTtlMs: Long = 2 * 60_000,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class Entry<V>(val value: V?, val expiresAtMs: Long)

    private val map = object : LinkedHashMap<String, Entry<V>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry<V>>) =
            size > maxEntries
    }

    fun normalize(query: String): String =
        query.lowercase().replace(Regex("""\s+"""), " ").trim()

    /** Hasil cache; `found=false` berarti belum ada/entri kedaluwarsa. */
    @Synchronized
    fun get(query: String): Pair<Boolean, V?> {
        val key = normalize(query)
        val hit = map[key] ?: return false to null
        if (nowMs() >= hit.expiresAtMs) {
            map.remove(key)
            return false to null
        }
        return true to hit.value
    }

    @Synchronized
    fun put(query: String, value: V?) {
        val ttl = if (value == null) negativeTtlMs else ttlMs
        map[normalize(query)] = Entry(value, nowMs() + ttl)
    }
}
