package com.mdmesh.core.net

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class ReplySignatureInterceptorTest {

    private val json = "application/json".toMediaType()

    /** Runs a call through the interceptors against a fake server that answers [body] with [sig]. */
    private fun call(
        path: String,
        body: String,
        sig: String?,
        auth: String? = null,
        reqBody: String = "{}",
        servers: MutableList<String> = mutableListOf(),
        fallbacks: List<String> = emptyList(),
        sigFor: (String) -> String? = { sig },
    ): String {
        val client = OkHttpClient.Builder()
            .addInterceptor(BaseUrlInterceptor({ "https://main.test/inv" }, { fallbacks }))
            .addInterceptor(ReplySignatureInterceptor { servers.addAll(it) })
            .addInterceptor { chain ->
                val b = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody(json))
                sigFor(chain.request().url.host)?.let { b.header("X-Reply-Sig", it) }
                b.build()
            }
            .build()
        val rb = Request.Builder().url("https://placeholder.test$path").post(reqBody.toRequestBody(json))
        auth?.let { rb.header("Authorization", it) }
        client.newCall(rb.build()).execute().use { return it.body!!.string() }
    }

    @Test
    fun `a check-in answer signed with the device secret is used, and its servers kept`() {
        val body = """{"status":"OK","message":null,"data":{"commands":[],"servers":["https://b.test/inv"]}}"""
        val servers = mutableListOf<String>()
        val got = call("/rest/public/agent/v1/checkin", body, ReplySignatureInterceptor.hmacHex("s3cret", body.toByteArray()),
            auth = "Bearer s3cret", servers = servers)
        assertEquals(body, got)
        assertEquals(listOf("https://b.test/inv"), servers)
    }

    @Test
    fun `an unsigned or wrongly signed check-in answer fails like a network error`() {
        val body = """{"status":"OK","data":{"commands":[{"type":"device.wipe"}]}}"""
        for (sig in listOf(null, "00", ReplySignatureInterceptor.hmacHex("other", body.toByteArray()))) {
            try {
                call("/rest/public/agent/v1/checkin", body, sig, auth = "Bearer s3cret")
                fail("expected UnsignedReplyException for $sig")
            } catch (e: UnsignedReplyException) {
                // expected
            }
        }
    }

    @Test
    fun `an enroll answer is signed with the enrolment code`() {
        val body = """{"status":"OK","data":{"deviceId":"d","deviceSecret":"x"}}"""
        val req = """{"protocolVersion":"1.12","enrollToken":"Code_123-x"}"""
        assertEquals(body, call("/rest/public/agent/v1/enroll", body, ReplySignatureInterceptor.hmacHex("Code_123-x", body.toByteArray()), reqBody = req))
        try {
            call("/rest/public/agent/v1/enroll", body, ReplySignatureInterceptor.hmacHex("wrong", body.toByteArray()), reqBody = req)
            fail("expected UnsignedReplyException")
        } catch (e: UnsignedReplyException) {
            // expected
        }
    }

    @Test
    fun `when the main server's answer is not signed, a fallback server is tried`() {
        val body = """{"status":"OK","data":{"commands":[]}}"""
        val good = ReplySignatureInterceptor.hmacHex("s3cret", body.toByteArray())
        val got = call("/rest/public/agent/v1/checkin", body, null, auth = "Bearer s3cret",
            fallbacks = listOf("http://plain.test", "https://backup.test/inv"),
            sigFor = { host -> if (host == "backup.test") good else null })
        assertEquals(body, got)
    }
}
