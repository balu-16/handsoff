// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** RFC 7636 PKCE helpers (S256). Pure JVM so it is unit-testable. */
object Pkce {
    data class PkcePair(val verifier: String, val challenge: String)

    private val rng = SecureRandom()

    fun generate(): PkcePair {
        val verifier = randomToken(32)
        return PkcePair(verifier, challengeFor(verifier))
    }

    fun challengeFor(verifier: String): String =
        b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    fun randomToken(bytes: Int): String {
        val raw = ByteArray(bytes)
        rng.nextBytes(raw)
        return b64url(raw)
    }

    fun b64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * "Sign in with OpenRouter" using OpenRouter's official OAuth PKCE flow:
 * 1. Open `https://openrouter.ai/auth?callback_url=...&code_challenge=...&code_challenge_method=S256`
 * 2. OpenRouter redirects the browser to our one-shot loopback listener (`http://127.0.0.1:<port>/...?code=`)
 * 3. Exchange `code` + `code_verifier` at `POST /api/v1/auth/keys` for a user-owned API key.
 *
 * No client secret and no backend are involved; the key goes straight into [KeyVault].
 */
class OpenRouterOAuth(
    private val client: OkHttpClient = VisionProviderFactory.defaultHttpClient(),
    private val authBase: String = DEFAULT_AUTH_BASE,
) {
    class Session internal constructor(
        val authUrl: String,
        val callbackUrl: String,
        internal val pkce: Pkce.PkcePair,
        internal val server: ServerSocket,
        internal val nonce: String,
    )

    fun begin(): Session {
        val server = ServerSocket(0, 4, InetAddress.getByName(LOOPBACK))
        server.soTimeout = TIMEOUT_MS
        val nonce = Pkce.randomToken(16)
        val callback = "http://$LOOPBACK:${server.localPort}$CALLBACK_PREFIX$nonce"
        val pkce = Pkce.generate()
        return Session(buildAuthUrl(authBase, callback, pkce.challenge), callback, pkce, server, nonce)
    }

    /** Blocks (on IO) until the browser hits our callback, then returns the authorization code. */
    suspend fun awaitCode(session: Session): String = withContext(Dispatchers.IO) {
        try {
            acceptLoop(session)
        } finally {
            runCatching { session.server.close() }
        }
    }

    private fun acceptLoop(session: Session): String {
        for (attempt in 0 until MAX_REQUESTS) {
            val socket = try {
                session.server.accept()
            } catch (_: SocketTimeoutException) {
                throw IOException("Sign-in timed out. Please try again.")
            }
            val code: String? = socket.use { s ->
                s.soTimeout = 5_000
                val requestLine = s.getInputStream().bufferedReader(Charsets.UTF_8).readLine().orEmpty()
                val out = s.getOutputStream()
                when (val result = parseCallback(requestLine, session.nonce)) {
                    is CallbackResult.Code -> {
                        out.write(httpResponse(200, SUCCESS_HTML).toByteArray(Charsets.UTF_8))
                        out.flush()
                        result.code
                    }
                    is CallbackResult.Error -> {
                        out.write(httpResponse(400, errorHtml(result.message)).toByteArray(Charsets.UTF_8))
                        out.flush()
                        throw IOException("OpenRouter sign-in failed: ${result.message}")
                    }
                    CallbackResult.Ignore -> {
                        out.write(httpResponse(404, "").toByteArray(Charsets.UTF_8))
                        out.flush()
                        null
                    }
                }
            }
            if (code != null) return code
        }
        throw IOException("Sign-in callback was not received")
    }

    /** Exchanges the authorization code for a user-controlled OpenRouter API key. */
    suspend fun exchange(code: String, verifier: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("code", code)
            .put("code_verifier", verifier)
            .put("code_challenge_method", "S256")
        val req = Request.Builder()
            .url("$authBase/api/v1/auth/keys")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("OpenRouter key exchange HTTP ${resp.code}: ${sanitizeError(text, code)}")
            }
            val key = runCatching { JSONObject(text).optString("key", "") }.getOrDefault("").trim()
            if (key.isEmpty()) throw IOException("OpenRouter did not return an API key")
            key
        }
    }

    fun cancel(session: Session) {
        runCatching { session.server.close() }
    }

    sealed class CallbackResult {
        data class Code(val code: String) : CallbackResult()
        data class Error(val message: String) : CallbackResult()
        data object Ignore : CallbackResult()
    }

    companion object {
        const val DEFAULT_AUTH_BASE = "https://openrouter.ai"
        const val LOOPBACK = "127.0.0.1"
        const val CALLBACK_PREFIX = "/handsoff/oauth/"
        const val RETURN_DEEP_LINK = "handsoff://oauth/done"
        private const val TIMEOUT_MS = 5 * 60 * 1000
        private const val MAX_REQUESTS = 25

        fun buildAuthUrl(authBase: String, callbackUrl: String, challenge: String): String =
            "$authBase/auth?callback_url=${URLEncoder.encode(callbackUrl, "UTF-8")}" +
                "&code_challenge=$challenge&code_challenge_method=S256"

        /** Parses an HTTP request line like `GET /handsoff/oauth/<nonce>?code=abc HTTP/1.1`. */
        fun parseCallback(requestLine: String, nonce: String): CallbackResult {
            val parts = requestLine.trim().split(' ')
            if (parts.size < 2 || parts[0] != "GET") return CallbackResult.Ignore
            val target = parts[1]
            val path = target.substringBefore('?')
            if (path != "$CALLBACK_PREFIX$nonce") return CallbackResult.Ignore
            val query = target.substringAfter('?', "")
            val params = query.split('&').filter { it.isNotBlank() }.associate { pair ->
                val k = pair.substringBefore('=')
                val v = pair.substringAfter('=', "")
                URLDecoder.decode(k, "UTF-8") to URLDecoder.decode(v, "UTF-8")
            }
            params["error"]?.let { return CallbackResult.Error(it.take(120)) }
            val code = params["code"]?.trim().orEmpty()
            return if (code.isNotEmpty()) CallbackResult.Code(code) else CallbackResult.Error("Missing authorization code")
        }

        private fun httpResponse(status: Int, html: String): String {
            val reason = when (status) {
                200 -> "OK"
                400 -> "Bad Request"
                else -> "Not Found"
            }
            val bytes = html.toByteArray(Charsets.UTF_8).size
            return "HTTP/1.1 $status $reason\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: $bytes\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n$html"
        }

        private val SUCCESS_HTML = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>HandsOff</title></head>
            <body style="background:#000;color:#f2f4f8;font-family:sans-serif;text-align:center;padding:64px 24px">
            <h2 style="font-weight:600">Connected to OpenRouter</h2>
            <p style="color:#9ba3b0">You can return to HandsOff now.</p>
            <p><a href="$RETURN_DEEP_LINK" style="display:inline-block;margin-top:16px;padding:14px 28px;border-radius:999px;background:#fff;color:#0a0d12;text-decoration:none;font-weight:600">Return to HandsOff</a></p>
            <script>setTimeout(function(){location.href='$RETURN_DEEP_LINK'},400)</script>
            </body></html>
        """.trimIndent()

        private fun errorHtml(message: String): String {
            val safe = message.replace("<", "").replace(">", "").replace("&", "")
            return """
                <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"></head>
                <body style="background:#000;color:#f2f4f8;font-family:sans-serif;text-align:center;padding:64px 24px">
                <h2>Sign-in was not completed</h2><p style="color:#9ba3b0">$safe</p>
                <p><a href="$RETURN_DEEP_LINK" style="color:#22d3ee">Return to HandsOff</a></p></body></html>
            """.trimIndent()
        }
    }
}
