package com.pokec.overlay.updater

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/** 更新器的单次请求结果（包含重试后的最终结果）。 */
class UpdateHttpResult(
    val bytes: ByteArray,
    val error: String,
    val status: Int,
    val attempts: Int,
    val elapsedMs: Long,
) {
    val ok: Boolean get() = status == 200 && error.isEmpty()
}

/**
 * 阻塞式 HTTP 客户端，移植自 Windows `src/updater/update_http_client.cpp`：
 * - 不同站点之间最多 4 个并发，同一站点串行；
 * - 每个站点请求间隔至少 1.5 秒，429 时自动退避并翻倍间隔；
 * - 408/429/5xx/连接失败自动重试，支持 Retry-After；
 * - 缓存连接，更新线程内复用。
 *
 * 构造后只应在一个后台线程中调用；[log]/[progress] 会在工作线程回调。
 */
class UpdateHttpClient(
    private val concurrency: Int = 4,
    private val minIntervalMs: Long = 1500L,
    private val maxIntervalMs: Long = 12000L,
    private val rateLimitCooldownMs: Long = 30000L,
    private val maxRateLimitCooldownMs: Long = 300000L,
    private val maxConsecutiveRateLimits: Int = 3,
    private val retries: Int = 3,
    private val timeoutMs: Int = 20000,
    private val retryDelayMs: Long = 500L,
    private val log: (String) -> Unit = {},
    initialProgress: ((done: Int, total: Int) -> Unit)? = null,
) {
    /** 批量请求进度；由调用方在需要时设置（单条请求不必刷新 UI 进度）。 */
    @Volatile
    var progress: ((done: Int, total: Int) -> Unit)? = initialProgress

    private class HostState(minIntervalMs: Long) {
        var intervalMs: Long = minIntervalMs
        var rateLimits = 0
        var consecutiveRateLimits = 0
        var nextStartMs = 0L
        var cooldownUntilMs = 0L
        var stopped = false
    }

    private class RawResponse(
        val status: Int,
        val bytes: ByteArray,
        val retryAfter: String?,
        val error: String?,
    )

    private val hosts = ConcurrentHashMap<String, HostState>()
    private val startedAtNanos = System.nanoTime()
    private val requests = AtomicInteger()
    private val retriesDone = AtomicInteger()

    @Volatile
    private var cancelled = false

    fun requestCount(): Int = requests.get()

    fun retryCount(): Int = retriesDone.get()

    fun cancel() {
        cancelled = true
    }

    /** 单次 GET（内部仍会按站点限速与重试）。 */
    fun get(url: String, referer: String = ""): UpdateHttpResult =
        getMany(listOf(url), referer)[url]
            ?: UpdateHttpResult(ByteArray(0), "请求未执行", 0, 0, 0)

    /**
     * 批量 GET。返回每个 URL 的最终结果；同一站点严格串行，不同站点可并行。
     */
    fun getMany(urls: List<String>, referer: String = ""): Map<String, UpdateHttpResult> {
        val unique = LinkedHashSet(urls.filter { it.isNotBlank() })
        if (unique.isEmpty()) return emptyMap()

        val total = unique.size
        val results = ConcurrentHashMap<String, UpdateHttpResult>()
        val finished = AtomicInteger()

        val groups = LinkedHashMap<String, MutableList<String>>()
        for (url in unique) {
            val host = runCatching { URL(url).host.lowercase() }.getOrDefault("")
            groups.getOrPut(host) { mutableListOf() }.add(url)
        }

        val pool = Executors.newFixedThreadPool(
            min(concurrency, groups.size).coerceAtLeast(1),
        )
        val latch = CountDownLatch(groups.size)
        for ((host, hostUrls) in groups) {
            pool.execute {
                try {
                    val state = hosts.getOrPut(host) { HostState(minIntervalMs) }
                    for (url in hostUrls) {
                        val result = if (cancelled) {
                            UpdateHttpResult(ByteArray(0), "更新已取消", 0, 0, 0)
                        } else if (state.stopped) {
                            UpdateHttpResult(
                                ByteArray(0),
                                "站点持续限流，本轮停止请求并保留旧数据",
                                429,
                                0,
                                0,
                            )
                        } else {
                            fetch(host, state, url, referer)
                        }
                        results[url] = result
                        progress?.invoke(finished.incrementAndGet(), total)
                    }
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        pool.shutdown()

        val ordered = LinkedHashMap<String, UpdateHttpResult>(unique.size)
        for (url in unique) {
            ordered[url] = results[url]
                ?: UpdateHttpResult(ByteArray(0), "请求未执行", 0, 0, 0)
        }
        return ordered
    }

    private fun fetch(
        host: String,
        state: HostState,
        url: String,
        referer: String,
    ): UpdateHttpResult {
        var attempt = 0
        var lastStatus = 0
        var lastError = ""
        val jobStarted = elapsedMs()

        while (true) {
            if (cancelled) {
                return UpdateHttpResult(ByteArray(0), "更新已取消", 0, attempt, elapsedMs() - jobStarted)
            }
            if (state.stopped) {
                return UpdateHttpResult(
                    ByteArray(0),
                    "站点持续限流，本轮停止请求并保留旧数据",
                    429,
                    attempt,
                    elapsedMs() - jobStarted,
                )
            }

            val now = elapsedMs()
            val readyAt = max(state.nextStartMs, state.cooldownUntilMs)
            if (readyAt > now) sleepMs(readyAt - now)
            if (cancelled) {
                return UpdateHttpResult(ByteArray(0), "更新已取消", 0, attempt, elapsedMs() - jobStarted)
            }

            state.nextStartMs = elapsedMs() + state.intervalMs
            ++attempt
            requests.incrementAndGet()
            if (attempt > 1) retriesDone.incrementAndGet()

            val requestStarted = elapsedMs()
            val raw = try {
                doGet(url, referer)
            } catch (t: Throwable) {
                val message = if (t is SocketTimeoutException) {
                    "超时"
                } else {
                    t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                }
                RawResponse(0, ByteArray(0), null, "HTTP 0 $message")
            }

            val status = raw.status
            if (status == 200 && raw.error == null) {
                state.consecutiveRateLimits = 0
                return UpdateHttpResult(
                    raw.bytes,
                    "",
                    200,
                    attempt,
                    elapsedMs() - requestStarted,
                )
            }

            lastStatus = status
            lastError = raw.error ?: "HTTP $status"
            val transient = status == 0 || status == 408 || status == 429 || status >= 500
            var delayMs = retryDelayMs * attempt
            val serverDelay = retryAfterMs(raw.retryAfter)
            if (serverDelay > delayMs) delayMs = serverDelay

            if (status == 429) {
                ++state.consecutiveRateLimits
                ++state.rateLimits
                state.intervalMs = min(
                    maxIntervalMs,
                    max(minIntervalMs, state.intervalMs * 2),
                )
                val cooldown = min(
                    maxRateLimitCooldownMs,
                    rateLimitCooldownMs * (1L shl min(state.rateLimits - 1, 10)),
                )
                if (cooldown > delayMs) delayMs = cooldown
                // 429 会暂停该站点的所有端点（包括后续批次）。
                state.cooldownUntilMs = max(state.cooldownUntilMs, elapsedMs() + delayMs)
                state.stopped = state.consecutiveRateLimits >= maxConsecutiveRateLimits
                log(
                    if (state.stopped) {
                        "  [限流] $host 连续限流，本轮停止该站点请求，保留旧数据"
                    } else {
                        "  [限流] $host：全站暂停 ${delayMs / 1000.0} 秒，" +
                            "恢复后请求间隔 ${state.intervalMs / 1000.0} 秒"
                    },
                )
            } else if (serverDelay > 0) {
                state.cooldownUntilMs = max(state.cooldownUntilMs, elapsedMs() + serverDelay)
            }

            if (transient && !state.stopped && attempt < retries) {
                if (status != 429) {
                    log("  [NET] $url：$lastError，$delayMs 毫秒后重试")
                }
                sleepMs(delayMs)
                continue
            }

            return UpdateHttpResult(
                ByteArray(0),
                lastError,
                lastStatus,
                attempt,
                elapsedMs() - requestStarted,
            )
        }
    }

    private fun doGet(url: String, referer: String): RawResponse {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", USER_AGENT)
            if (referer.isNotBlank()) {
                connection.setRequestProperty("Referer", referer)
            }

            val status = connection.responseCode
            val stream: InputStream? = if (status == 200) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val bytes = stream?.use { readAll(it) } ?: ByteArray(0)
            val error = if (status == 200) {
                null
            } else {
                "HTTP $status ${connection.responseMessage.orEmpty()}".trim()
            }
            return RawResponse(
                status = status,
                bytes = bytes,
                retryAfter = connection.getHeaderField("Retry-After"),
                error = error,
            )
        } finally {
            connection.disconnect()
        }
    }

    private fun readAll(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream(BUFFER_SIZE)
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun retryAfterMs(value: String?): Long {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        text.toLongOrNull()?.let { seconds ->
            return max(0L, seconds) * 1000L
        }
        return runCatching {
            val instant = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
            max(0L, instant.toEpochMilli() - System.currentTimeMillis())
        }.getOrDefault(0L)
    }

    private fun elapsedMs(): Long = (System.nanoTime() - startedAtNanos) / 1_000_000L

    private fun sleepMs(ms: Long) {
        if (ms <= 0L) return
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            cancelled = true
        }
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}
