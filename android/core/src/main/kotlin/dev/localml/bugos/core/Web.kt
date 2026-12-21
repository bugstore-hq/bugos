package dev.localml.bugos.core

import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

class WebRequest(val url: String, val method: String = "GET", val headers: Map<String, String> = emptyMap(), val body: String? = null)
class WebResponse(val status: Int, val body: String)

/** How the host reaches the internet on an app's behalf. Blocking; the host calls it off its own thread. */
fun interface WebFetcher {
    fun fetch(request: WebRequest): WebResponse
}

/** A plain request to an address the user chose themselves, such as their search service. It may be on the local network. */
object DirectWeb : WebFetcher {
    override fun fetch(request: WebRequest): WebResponse {
        val c = URI(request.url).toURL().openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8_000
            c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", "Bug/0.1 (BugOS app host)")
            for ((k, v) in request.headers) c.setRequestProperty(k, v)
            val status = c.responseCode
            val stream = (if (status >= 400) c.errorStream else c.inputStream) ?: return WebResponse(status, "")
            return WebResponse(status, String(stream.use { it.readNBytes(PublicWeb.MAX_BODY) }, Charsets.UTF_8))
        } finally {
            c.disconnect()
        }
    }
}

/**
 * Apps reach public websites over https and nothing else: not this phone, not the network it is on.
 * Each redirect is checked the same way as the first address.
 */
object PublicWeb : WebFetcher {
    const val MAX_BODY = 1_000_000
    private const val TIMEOUT_MS = 15_000
    private const val MAX_REDIRECTS = 3
    private val HEADER_NAME = Regex("^[A-Za-z0-9-]{1,40}$")
    /** Set by the host, never by the app. */
    private val RESERVED = setOf("host", "cookie", "content-length", "connection", "user-agent", "transfer-encoding")

    /** The reason an address may not be fetched, or null. Resolves the name, so call it off the main thread. */
    fun problem(url: String): String? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return "That is not a web address"
        if (uri.scheme?.lowercase() != "https") return "Only https:// requests are allowed"
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return "That is not a web address"
        val addresses = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return "$host could not be found"
        return if (addresses.isEmpty() || addresses.any(::private)) "Apps can only reach public websites" else null
    }

    fun private(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isMulticastAddress) return true
        val b = a.address
        if (a is Inet6Address) return (b[0].toInt() and 0xfe) == 0xfc // unique local, fc00::/7
        val first = b[0].toInt() and 0xff
        val second = b[1].toInt() and 0xff
        return first == 0 || (first == 100 && second in 64..127) // "this network", and carrier-grade NAT
    }

    override fun fetch(request: WebRequest): WebResponse {
        var url = request.url
        var method = request.method
        var body = request.body
        repeat(MAX_REDIRECTS + 1) {
            problem(url)?.let { throw BugOSException(ErrorCode.INVALID_REQUEST, it) }
            val c = URI(url).toURL().openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = TIMEOUT_MS
                c.readTimeout = TIMEOUT_MS
                c.requestMethod = method
                c.setRequestProperty("User-Agent", "Bug/0.1 (BugOS app host)")
                for ((k, v) in request.headers) if (HEADER_NAME.matches(k) && k.lowercase() !in RESERVED && v.length <= 2000 && '\n' !in v && '\r' !in v) c.setRequestProperty(k, v)
                if (body != null && method != "GET") { c.doOutput = true; c.outputStream.use { it.write(body!!.toByteArray()) } }
                val status = c.responseCode
                val next = c.getHeaderField("Location")
                if (status in 300..399 && next != null) {
                    url = URI(url).resolve(next).toString()
                    if (status != 307 && status != 308) { method = "GET"; body = null }
                    return@repeat
                }
                val stream = (if (status >= 400) c.errorStream else c.inputStream) ?: return WebResponse(status, "")
                val bytes = stream.use { it.readNBytes(MAX_BODY) }
                return WebResponse(status, String(bytes, Charsets.UTF_8))
            } finally {
                c.disconnect()
            }
        }
        throw BugOSException(ErrorCode.INVALID_REQUEST, "Too many redirects")
    }
}
