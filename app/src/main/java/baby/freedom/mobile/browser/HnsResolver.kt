package baby.freedom.mobile.browser

import baby.freedom.mobile.browser.HnsDnsLink.Answer
import baby.freedom.mobile.browser.HnsDnsLink.Failure
import baby.freedom.mobile.browser.HnsDnsLink.Problem
import baby.freedom.mobile.browser.HnsDnsLink.Reply
import baby.freedom.mobile.chains.RpcUrls
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.ByteString.Companion.toByteString

/** Dedicated transport. Do not attach browser cookies, follow redirects or log the query. */
internal object HnsResolver {
    internal val client by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    /** The rules for any server address a person types ([RpcUrls]: no LAN host), and HTTPS with a path. */
    fun endpoint(raw: String): HttpUrl? {
        if (!raw.startsWith("https://") || raw.length > 512 || raw.any { it.code !in 33..126 || it in "\\@#?" }) return null
        if (RpcUrls.normalize(raw) != raw) return null
        return raw.toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
                it.encodedPath != "/" && !hostMayBeOnion(it.host) && it.host.trimEnd('.') != "onion"
        }
    }

    internal suspend fun resolveWith(
        name: String,
        url: HttpUrl,
        clock: () -> Long,
        calls: Call.Factory,
    ): Answer =
        HnsDnsLink.resolve(name, clock) { owner ->
            val parameter = HnsDnsLink.query(owner).toByteString().base64Url().trimEnd('=')
            val request = Request.Builder()
                .url(url.newBuilder().addQueryParameter("dns", parameter).build())
                .header("Accept", "application/dns-message")
                .header("Accept-Encoding", "identity")
                .header("Cache-Control", "no-cache")
                .build()
            request(owner, calls.newCall(request), clock())
        }

    internal suspend fun request(owner: String, call: Call, startedMs: Long): Reply =
        suspendCancellableCoroutine { pending ->
            pending.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    pending.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    pending.resumeWith(runCatching { response.use { read(owner, it, startedMs) } })
                }
            })
        }

    private fun read(owner: String, response: Response, startMs: Long): Reply {
        when (response.code) {
            200 -> Unit
            401, 403, 429 -> throw Failure(Problem.REFUSED)
            else -> throw Failure(Problem.UNAVAILABLE)
        }
        val type = response.headers("Content-Type").singleOrNull()?.substringBefore(';')?.trim()
        if (!type.equals("application/dns-message", ignoreCase = true) ||
            response.headers("Content-Encoding").any { !it.equals("identity", true) }
        ) throw Failure(Problem.INVALID)
        val age = response.headers("Age").let {
            if (it.isEmpty()) 0L else it.singleOrNull()?.toLongOrNull() ?: throw Failure(Problem.INVALID)
        }
        val source = response.body?.source() ?: throw Failure(Problem.INVALID)
        if (source.request(HnsDnsLink.MAX_BYTES.toLong() + 1)) throw Failure(Problem.INVALID)
        return HnsDnsLink.parse(owner, source.readByteArray(), startMs, age)
    }
}
