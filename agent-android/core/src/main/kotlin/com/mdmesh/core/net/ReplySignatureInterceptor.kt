package com.mdmesh.core.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * IT Inventory addition: only answers signed by this device's own server are used.
 *
 * The server signs every enroll / check-in answer: header `X-Reply-Sig` = hex HMAC-SHA256 of the body, keyed with the
 * device secret (a check-in) or the enrolment code (an enroll answer). Only the real server knows them, so a server
 * that is not it - a domain that lapsed and was bought by someone else, a copy of the site, a captive portal - can't
 * send this device commands (lock, wipe, app installs) or enrol it. An answer without a valid signature fails the
 * request like a network error ([UnsignedReplyException]): the agent tries a fallback server, then again later.
 *
 * A signed check-in may name the server's other addresses (`data.servers`); [onServers] keeps them for when the main
 * address stops answering ([BaseUrlInterceptor]).
 */
class ReplySignatureInterceptor(private val onServers: (List<String>) -> Unit = {}) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val path = req.url.encodedPath
        val checkIn = path.endsWith(CHECKIN)
        val enroll = path.endsWith(ENROLL)
        if (!checkIn && !enroll) return chain.proceed(req)

        val key = if (checkIn) bearer(req) else enrollCode(req)
        val resp = chain.proceed(req)
        if (key.isNullOrEmpty()) return resp
        if (resp.code != HTTP_OK) {
            resp.close()
            throw UnsignedReplyException("server answered HTTP ${resp.code}")
        }
        val body = resp.body
        val bytes = body?.bytes() ?: ByteArray(0)
        val given = resp.header(HEADER)?.trim()?.lowercase().orEmpty()
        if (!MessageDigest.isEqual(given.toByteArray(), hmacHex(key, bytes).toByteArray())) {
            throw UnsignedReplyException("the answer is not signed by this device's server")
        }
        if (checkIn) servers(bytes)?.let { runCatching { onServers(it) } }
        return resp.newBuilder().body(bytes.toResponseBody(body?.contentType())).build()
    }

    private fun bearer(req: Request): String? =
        req.header("Authorization")?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ")?.trim()

    private fun enrollCode(req: Request): String? {
        val buf = Buffer()
        runCatching { req.body?.writeTo(buf) }.getOrNull() ?: return null
        return TOKEN.find(buf.readUtf8())?.groupValues?.get(1)
    }

    private fun servers(bytes: ByteArray): List<String>? = runCatching {
        val root = Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
        val data = root?.get("data") as? JsonObject
        (data?.get("servers") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }
    }.getOrNull()

    companion object {
        const val HEADER = "X-Reply-Sig"
        private const val CHECKIN = "/rest/public/agent/v1/checkin"
        private const val ENROLL = "/rest/public/agent/v1/enroll"
        private const val HTTP_OK = 200
        private val TOKEN = Regex("\"enrollToken\"\\s*:\\s*\"([^\"\\\\]*)\"")

        fun hmacHex(key: String, data: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(), "HmacSHA256"))
            return mac.doFinal(data).joinToString("") { "%02x".format(it) }
        }
    }
}

/** An answer that is not from this device's server (unsigned, badly signed, or not HTTP 200). */
class UnsignedReplyException(message: String) : IOException(message)
