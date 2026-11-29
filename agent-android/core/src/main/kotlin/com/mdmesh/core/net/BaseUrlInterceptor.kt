package com.mdmesh.core.net

import com.mdmesh.core.config.ServerConfigStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * Rewrites each request's scheme/host/port to the currently-configured server
 * ([ServerConfigStore.baseUrl]) so the Retrofit base URL can be a static placeholder and the real
 * target is resolved per-request — the server URL is only known after provisioning. The request's
 * path and query are kept, under the configured server's path (a server may live under a folder,
 * e.g. `https://host/inventory` → `https://host/inventory/rest/public/agent/v1/enroll`).
 *
 * Modified for IT Inventory: prefix the configured path (MDMesh used the origin only).
 *
 * An address that can't be parsed fails the request with [InvalidServerAddressException] naming it. It used to fall
 * through to the placeholder, which sent a device provisioned with a broken address to the baked default host.
 */
class BaseUrlInterceptor(
    private val baseUrl: () -> String,
    /** IT Inventory: the server's other addresses, tried in turn when the main one fails (network error, unsigned answer). */
    private val fallbacks: () -> List<String> = { emptyList() },
) : Interceptor {

    constructor(serverConfig: ServerConfigStore) : this({ serverConfig.baseUrl() }, { serverConfig.fallbacks() })

    override fun intercept(chain: Interceptor.Chain): Response {
        val raw = baseUrl()
        val configured = raw.toHttpUrlOrNull() ?: throw InvalidServerAddressException(raw)
        val req = chain.request()
        // A request built from the configured address (the wake socket: <base>/agent/ws/...) already carries its
        // folder; Retrofit's requests (placeholder root) do not. Take the folder off, so each server's own is added once.
        val main = configured.encodedPath.trimEnd('/')
        val path = req.url.encodedPath.let { if (main.isNotEmpty() && it.startsWith("$main/")) it.removePrefix(main) else it }
        try {
            return chain.proceed(rewrite(req, configured, path))
        } catch (e: IOException) {
            var last: IOException = e
            for (alt in fallbacks()) {
                val url = alt.toHttpUrlOrNull() ?: continue
                if (url.scheme != "https" || url == configured) continue
                try {
                    return chain.proceed(rewrite(req, url, path))
                } catch (e2: IOException) {
                    last = e2
                }
            }
            throw last
        }
    }

    private fun rewrite(req: Request, server: HttpUrl, path: String): Request {
        val prefix = server.encodedPath.trimEnd('/')
        val newUrl = req.url.newBuilder()
            .scheme(server.scheme)
            .host(server.host)
            .port(server.port)
            .encodedPath(prefix + path)
            .build()
        return req.newBuilder().url(newUrl).build()
    }
}

/** The configured server address isn't a usable http(s) address. */
class InvalidServerAddressException(val address: String) :
    IOException("server address \"$address\" is not a valid https:// address")
