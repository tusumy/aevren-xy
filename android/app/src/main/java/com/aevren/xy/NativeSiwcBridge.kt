package com.aevren.xy

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Sign in with ChatGPT for the Android app only.
 * No OAuth credentials, token or authorization code is ever returned to JavaScript.
 * Access is guarded with an ephemeral capability injected only into the main WebView frame.
 */
class NativeSiwcBridge(
    private val activity: Activity,
    private val web: WebView,
    private val http: OkHttpClient
) {
    private val prefs = activity.getSharedPreferences("xy_siwc_private_v1", Activity.MODE_PRIVATE)
    private val random = SecureRandom()
    private val capability = UUID.randomUUID().toString() + UUID.randomUUID()
    private val auth = "https://auth.openai.com"
    private val resource = "https://api.openai.com/v1"
    private val scope = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
    private val lock = Any()
    @Volatile private var enabledForPage = false

    private fun authorizedPage() = web.url?.let {
        runCatching {
            val u = Uri.parse(it)
            u.scheme == "https" && u.host == "appassets.androidplatform.net" &&
                (u.path == "/aevren-xy/" || u.path == "/aevren-xy" || u.path?.startsWith("/aevren-xy/") == true)
        }.getOrDefault(false)
    } == true

    /** Invoked after the published page has loaded, never in external pages. */
    fun suspendForNavigation() { enabledForPage = false }

    fun inject() {
        enabledForPage = authorizedPage()
        if (!enabledForPage) return
        web.evaluateJavascript("window.xySiwcNativeReady && window.xySiwcNativeReady(${JSONObject.quote(capability)});", null)
    }

    @JavascriptInterface
    fun request(id: String, secret: String, action: String, raw: String) {
        if (secret != capability || !enabledForPage || id.length !in 1..100) return
        Thread {
            try {
                val params = JSONObject(raw.ifBlank { "{}" })
                val data = when (action) {
                    "status" -> status()
                    "login" -> login()
                    "models" -> models()
                    "chat" -> chat(params)
                    "logout" -> logout()
                    else -> throw IllegalArgumentException("不支持的操作")
                }
                respond(id, data)
            } catch (e: Exception) {
                // Do not forward raw network error bodies: they may contain credentials.
                respond(id, JSONObject().put("error", e.message?.take(160) ?: "ChatGPT 连接失败"))
            }
        }.start()
    }

    private fun respond(id: String, data: JSONObject) {
        activity.runOnUiThread {
            if (enabledForPage && authorizedPage()) web.evaluateJavascript(
                "window.xySiwcNativeResolve && window.xySiwcNativeResolve(${JSONObject.quote(id)},${JSONObject.quote(data.toString())});",
                null
            )
        }
    }

    private fun tokenBytes(n: Int = 32): String {
        val bytes = ByteArray(n)
        random.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun b64url(s: String) = Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    private fun pkce(verifier: String) = Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
    )
    private fun form(vararg pairs: Pair<String, String>): FormBody {
        val builder = FormBody.Builder()
        for ((k, v) in pairs) builder.add(k, v)
        return builder.build()
    }
    private fun fetchJson(req: Request): JSONObject {
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("OpenAI HTTP ${res.code}")
            return JSONObject(res.body?.string() ?: "{}")
        }
    }
    private fun get(url: String, bearer: String? = null): JSONObject {
        val builder = Request.Builder().url(url).get()
        if (bearer != null) builder.header("Authorization", "Bearer $bearer")
        return fetchJson(builder.build())
    }
    private fun postForm(url: String, body: FormBody) =
        fetchJson(Request.Builder().url(url).post(body).build())

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("xy_siwc_aes_v1", null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                "xy_siwc_aes_v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }
    private fun encrypt(text: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val encoded = iv + cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(encoded, Base64.NO_WRAP)
    }
    private fun decrypt(text: String): String {
        val bytes = Base64.decode(text, Base64.DEFAULT)
        require(bytes.size > 28) { "凭据已损坏" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
    }
    private fun saved(): JSONObject? = prefs.getString("credential", null)?.let {
        runCatching { JSONObject(decrypt(it)) }.getOrNull()
    }
    private fun save(data: JSONObject) {
        prefs.edit().putString("credential", encrypt(data.toString())).apply()
        prefs.edit().putString("client_id", data.getString("client_id"))
            .putString("subject", data.getString("sub"))
            .putString("email", data.optString("email")).apply()
    }
    private fun hostId(): String {
        prefs.getString("host_id", null)?.let { return it }
        val host = "urn:uuid:${UUID.randomUUID()}"
        prefs.edit().putString("host_id", host).apply()
        return host
    }
    private fun status(): JSONObject {
        val item = saved()
        return JSONObject().put("connected", item != null)
            .put("email", item?.optString("email") ?: "")
            .put("planAuthorized", item?.optString("scope")?.split(' ')?.contains("chatgpt.tokens.use.direct") == true)
    }

    private fun validateJwt(jwt: String, clientId: String, nonce: String?): JSONObject {
        val parts = jwt.split(".")
        require(parts.size == 3) { "身份令牌不完整" }
        val head = JSONObject(String(b64url(parts[0]), Charsets.UTF_8))
        require(head.optString("alg") == "RS256") { "身份令牌算法无效" }
        val kid = head.getString("kid")
        val keys = get("$auth/.well-known/jwks.json").getJSONArray("keys")
        val jwk = (0 until keys.length()).map { keys.getJSONObject(it) }.firstOrNull {
            it.optString("kid") == kid && it.optString("kty") == "RSA"
        } ?: throw IllegalStateException("签名公钥未找到")
        val modulus = BigInteger(1, b64url(jwk.getString("n")))
        val exponent = BigInteger(1, b64url(jwk.getString("e")))
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent))
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initVerify(publicKey)
        signature.update((parts[0] + "." + parts[1]).toByteArray(Charsets.US_ASCII))
        require(signature.verify(b64url(parts[2]))) { "身份令牌签名验证失败" }
        val claims = JSONObject(String(b64url(parts[1]), Charsets.UTF_8))
        val now = System.currentTimeMillis() / 1000
        val audience = claims.opt("aud")
        val validAudience = when (audience) {
            is String -> audience == clientId
            is JSONArray -> (0 until audience.length()).any { audience.optString(it) == clientId }
            else -> false
        }
        require(claims.optString("iss") == auth && validAudience) { "身份令牌颁发者或受众不匹配" }
        require(claims.optLong("exp") > now && claims.optLong("iat", now) <= now + 60) { "身份令牌已过期" }
        if (nonce != null) require(claims.optString("nonce") == nonce) { "登录随机数不匹配" }
        require(claims.optString("sub").isNotBlank()) { "账号身份缺失" }
        return claims
    }

    private fun login(): JSONObject {
        synchronized(lock) {
            val previous = saved()
            val previousClient = prefs.getString("client_id", null)
            val verifier = tokenBytes(48)
            val state = tokenBytes()
            val nonce = tokenBytes()
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 180000
                val redirect = "http://127.0.0.1:${server.localPort}/auth/callback"
                val params = Uri.parse("$auth/api/accounts/authorize").buildUpon()
                    .appendQueryParameter("client_id", previousClient ?: "dynamic_agent_client")
                    .appendQueryParameter("ext_agent_host_id", hostId())
                    .appendQueryParameter("response_type", "code")
                    .appendQueryParameter("redirect_uri", redirect)
                    .appendQueryParameter("scope", scope)
                    .appendQueryParameter("resource", resource)
                    .appendQueryParameter("state", state)
                    .appendQueryParameter("nonce", nonce)
                    .appendQueryParameter("code_challenge_method", "S256")
                    .appendQueryParameter("code_challenge", pkce(verifier))
                if (previousClient == null) params.appendQueryParameter("agent_name_hint", "砚屿")
                else {
                    previous?.optString("id_token")?.takeIf { it.isNotBlank() }
                        ?.let { params.appendQueryParameter("id_token_hint", it) }
                    prefs.getString("email", null)?.takeIf { it.isNotBlank() }
                        ?.let { params.appendQueryParameter("login_hint", it) }
                }
                activity.runOnUiThread {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, params.build()))
                }
                val callback = try {
                    server.accept().use { socket ->
                        socket.soTimeout = 10000
                        val reader = socket.getInputStream().bufferedReader()
                        val first = reader.readLine() ?: throw IllegalStateException("回调为空")
                        val requestPath = first.split(' ').getOrNull(1) ?: throw IllegalStateException("回调无效")
                        val uri = Uri.parse("http://127.0.0.1$requestPath")
                        while (true) {
                            val header = reader.readLine()
                            if (header.isNullOrEmpty()) break
                        }
                        val html = "<!doctype html><meta charset=utf-8><title>砚屿</title><p>登录已返回砚屿，请切回应用。</p>"
                        val bytes = html.toByteArray(Charsets.UTF_8)
                        val output = socket.getOutputStream()
                        output.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        output.write(bytes)
                        output.flush()
                        uri
                    }
                } catch (_: SocketTimeoutException) {
                    throw IllegalStateException("登录超时，请重新操作")
                }
                require(callback.path == "/auth/callback" && callback.getQueryParameter("state") == state) { "登录回调校验失败" }
                callback.getQueryParameter("error")?.let { throw IllegalStateException("授权未完成：$it") }
                val code = callback.getQueryParameter("code") ?: throw IllegalStateException("未收到授权码")
                val issued = callback.getQueryParameter("client_id") ?: previousClient
                    ?: throw IllegalStateException("未收到客户端注册 ID")
                require(previousClient == null || issued == previousClient) { "返回了不同的客户端 ID" }
                val response = postForm("$auth/api/accounts/oauth/token", form(
                    "grant_type" to "authorization_code", "client_id" to issued,
                    "code" to code, "code_verifier" to verifier,
                    "redirect_uri" to redirect, "resource" to resource
                ))
                val scopes = response.optString("scope")
                require(scopes.split(' ').contains("chatgpt.tokens.use.direct")) { "已登录，但未授权 ChatGPT 订阅额度" }
                val claims = validateJwt(response.getString("id_token"), issued, nonce)
                val oldSubject = prefs.getString("subject", null)
                require(previousClient == null || oldSubject == null || oldSubject == claims.getString("sub")) { "登录的不是此前保存的账号" }
                val record = JSONObject()
                    .put("client_id", issued).put("sub", claims.getString("sub"))
                    .put("email", claims.optString("email"))
                    .put("id_token", response.getString("id_token"))
                    .put("access_token", response.getString("access_token"))
                    .put("refresh_token", response.getString("refresh_token"))
                    .put("scope", scopes)
                    .put("expires_at", System.currentTimeMillis() + response.optLong("expires_in", 3600) * 1000L)
                save(record)
                return status()
            }
        }
    }

    private fun accessToken(): String = synchronized(lock) {
        val item = saved() ?: throw IllegalStateException("请先登录 ChatGPT")
        if (item.getLong("expires_at") > System.currentTimeMillis() + 90000L)
            return@synchronized item.getString("access_token")
        val refreshed = postForm("$auth/api/accounts/oauth/token", form(
            "grant_type" to "refresh_token", "client_id" to item.getString("client_id"),
            "refresh_token" to item.getString("refresh_token"), "resource" to resource
        ))
        val scopeSet = refreshed.optString("scope", item.getString("scope"))
        require(scopeSet.split(' ').contains("chatgpt.tokens.use.direct")) { "ChatGPT 订阅授权已失效" }
        item.put("access_token", refreshed.getString("access_token"))
            .put("refresh_token", refreshed.getString("refresh_token"))
            .put("scope", scopeSet)
            .put("expires_at", System.currentTimeMillis() + refreshed.optLong("expires_in", 3600) * 1000L)
        refreshed.optString("id_token").takeIf { it.isNotBlank() }?.let {
            val claims = validateJwt(it, item.getString("client_id"), null)
            require(claims.getString("sub") == item.getString("sub")) { "账号身份发生变化" }
            item.put("id_token", it)
        }
        save(item)
        item.getString("access_token")
    }

    private fun models(): JSONObject {
        val data = get("$resource/models", accessToken())
        val list = JSONArray()
        val all = data.optJSONArray("models") ?: data.optJSONArray("data") ?: JSONArray()
        for (i in 0 until all.length()) {
            val item = all.optJSONObject(i) ?: continue
            if (item.optString("visibility", "list") != "list") continue
            val slug = item.optString("slug", item.optString("id"))
            if (slug.isBlank()) continue
            list.put(JSONObject().put("id", slug).put("name", item.optString("display_name", slug)))
        }
        return JSONObject().put("models", list)
    }

    private fun textContent(raw: Any?): String = when (raw) {
        is String -> raw
        is JSONArray -> (0 until raw.length()).joinToString("\n") { i ->
            val part = raw.opt(i)
            if (part is JSONObject) part.optString("text") else if (part is String) part else ""
        }.trim()
        else -> ""
    }

    private fun chat(params: JSONObject): JSONObject {
        val model = params.optString("model")
        require(model.isNotBlank()) { "请先选择模型" }
        val messages = params.optJSONArray("messages") ?: JSONArray()
        val input = JSONArray()
        val instructions = StringBuilder()
        for (i in 0 until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val role = msg.optString("role")
            val content = textContent(msg.opt("content"))
            if (content.isBlank()) continue
            if (role == "system" || role == "developer") {
                if (instructions.isNotEmpty()) instructions.append("\n\n")
                instructions.append(content)
            } else if (role == "user" || role == "assistant") {
                input.put(JSONObject().put("role", role).put("content", content))
            }
        }
        require(input.length() > 0) { "聊天内容为空" }
        val payload = JSONObject().put("model", model).put("input", input)
            .put("store", false).put("stream", true)
        if (instructions.isNotEmpty()) payload.put("instructions", instructions.toString())
        val req = Request.Builder().url("$resource/responses")
            .header("Authorization", "Bearer ${accessToken()}")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        http.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IllegalStateException("ChatGPT HTTP ${res.code}")
            val reader = res.body?.charStream()?.buffered() ?: throw IllegalStateException("模型返回空内容")
            val full = StringBuilder()
            var completed = false
            var fallback = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val json = line.removePrefix("data:").trim()
                if (json.isEmpty() || json == "[DONE]") continue
                val event = runCatching { JSONObject(json) }.getOrNull() ?: continue
                when (event.optString("type")) {
                    "response.output_text.delta" -> full.append(event.optString("delta"))
                    "response.completed" -> {
                        completed = true
                        val output = event.optJSONObject("response")?.optJSONArray("output")
                        if (output != null) for (i in 0 until output.length()) {
                            val contents = output.optJSONObject(i)?.optJSONArray("content") ?: continue
                            for (j in 0 until contents.length()) {
                                val p = contents.optJSONObject(j) ?: continue
                                if (p.optString("type") == "output_text") fallback += p.optString("text")
                            }
                        }
                    }
                    "response.failed", "response.incomplete", "error" ->
                        throw IllegalStateException("模型响应未完成：${event.optString("type")}")
                }
            }
            require(completed) { "模型连接中断，未收到完成事件" }
            return JSONObject().put("reply", full.toString().ifBlank { fallback }).put("model", model)
        }
    }

    private fun logout(): JSONObject {
        synchronized(lock) {
            val item = saved()
            var revoked = true
            if (item != null) {
                try {
                    http.newCall(Request.Builder().url("$auth/api/accounts/oauth/revoke")
                        .post(form("token" to item.getString("refresh_token"),
                            "token_type_hint" to "refresh_token",
                            "client_id" to item.getString("client_id"))).build()
                    ).execute().use { revoked = it.isSuccessful }
                } catch (_: Exception) { revoked = false }
            }
            prefs.edit().remove("credential").apply()
            return status().put("revocationConfirmed", revoked)
        }
    }
}
