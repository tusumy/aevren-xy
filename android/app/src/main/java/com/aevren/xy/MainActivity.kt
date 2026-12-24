package com.aevren.xy

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.media.MediaRecorder
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import android.graphics.Color
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceResponse
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class MainActivity : Activity() {
    companion object {
        private const val HOME = "https://appassets.androidplatform.net/aevren-xy/"
        private const val FILE_CHOOSER = 7001
        const val AUDIO_PERMISSION = 7002
        const val VOICE_RECOGNIZER = 7003
        const val CALL_NOTIFICATION_PERMISSION = 7004
        const val ACTION_NATIVE_CALL_ANSWER = "com.aevren.xy.action.OPEN_NATIVE_CALL"
    }

    private lateinit var webView: WebView
    private var nativeSplash: SeaSplashView? = null
    private val splashStartedAt = SystemClock.uptimeMillis()
    private var splashClosing = false
    private var splashCheckBusy = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingAudioPermission: PermissionRequest? = null
    private var nativeVoiceBridge: NativeVoiceBridge? = null
    private var nativeCallBridge: NativeCallBridge? = null
    private var nativeSiwcBridge: NativeSiwcBridge? = null
    private var pendingNativeCallPayload: String? = null

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val root = FrameLayout(this)
        // Keep the pearl glass aura visible until the interactive homepage has painted.
        root.setBackgroundColor(Color.rgb(238, 247, 234))

        webView = WebView(this)
        webView.setBackgroundColor(0xFFE9EFDD.toInt())
        webView.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        root.addView(webView)
        nativeSplash = SeaSplashView(this).also { root.addView(it, FrameLayout.LayoutParams(-1, -1)) }

        setContentView(root)
        applyImmersiveUi()

        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // Restore pinch-to-zoom for chats and HTML views without visible zoom buttons.
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            userAgentString = "$userAgentString AevrenXY/Android"
        }

        installImeInsetBridge()

        webView.addJavascriptInterface(NativeHttpBridge(webView, http), "AevrenNative")
        nativeSiwcBridge = NativeSiwcBridge(this, webView, http)
        webView.addJavascriptInterface(nativeSiwcBridge!!, "AevrenSiwcNative")
        // WebView runs under a Light Android Activity theme. Read the actual
        // OS night mode, rather than trusting prefers-color-scheme inside it.
        webView.addJavascriptInterface(NativeAppearanceBridge(this), "AevrenAppearanceNative")
        nativeVoiceBridge = NativeVoiceBridge(this, webView)
        webView.addJavascriptInterface(nativeVoiceBridge!!, "AevrenVoiceNative")
        nativeCallBridge = NativeCallBridge(this)
        webView.addJavascriptInterface(nativeCallBridge!!, "AevrenCallNative")
        captureNativeCallIntent(intent)
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (uri.scheme != "https" || uri.host != "appassets.androidplatform.net") return null
                val path = uri.path.orEmpty().removePrefix("/aevren-xy/")
                val name = path.ifBlank { "index.html" }
                if (!uri.path.orEmpty().startsWith("/aevren-xy/") || name.split('/').any { it == ".." || it == "." }) return WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), null)
                val mime = when (name.substringAfterLast('.')) {
                    "html" -> "text/html"
                    "js" -> "application/javascript"
                    "css" -> "text/css"
                    "json" -> "application/json"
                    "svg" -> "image/svg+xml"
                    "woff2" -> "font/woff2"
                    else -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.')) ?: "application/octet-stream"
                }
                return try {
                    WebResourceResponse(mime, if (mime.startsWith("text/") || mime.startsWith("application/")) "UTF-8" else null, assets.open(name))
                } catch (_: Exception) {
                    WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), null)
                }
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                nativeSiwcBridge?.suspendForNavigation()
                super.onPageStarted(view, url, favicon)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                val allowed = uri.scheme == "https" &&
                    uri.host == "appassets.androidplatform.net" &&
                    (uri.path ?: "/").startsWith("/aevren-xy/")
                if (allowed) return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                return true
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                super.onPageCommitVisible(view, url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                nativeSiwcBridge?.inject()
                checkStartupReady()
                applyImmersiveUi()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    view.requestApplyInsets()
                }
                deliverPendingNativeCall()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = filePathCallback
                // Use Android's photo/document picker instead of delegating to
                // WebView's generic chooser, whose MIME handling varies by vendor.
                val types = fileChooserParams?.acceptTypes.orEmpty().filter { it.isNotBlank() }
                val onlyImages = types.isNotEmpty() && types.all { it.startsWith("image/") || it == "image/*" }
                // Android document providers often label TTF/OTF fonts as application/octet-stream.
                // Extension tokens are not valid MIME types. Do not filter out locally stored fonts.
                val isFontRequest = types.any {
                    it.startsWith("font/") ||
                        it.endsWith(".ttf", true) || it.endsWith(".otf", true) ||
                        it.endsWith(".woff", true) || it.endsWith(".woff2", true)
                }
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (onlyImages) "image/*" else "*/*"
                    if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    if (types.isNotEmpty() && !onlyImages && !isFontRequest) {
                        val mimeTypes = types.filter { it.contains('/') && !it.startsWith(".") }
                        if (mimeTypes.isNotEmpty()) putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
                    }
                }
                return try {
                    startActivityForResult(Intent.createChooser(intent, if (onlyImages) "选择图片" else "选择文件"), FILE_CHOOSER)
                    true
                } catch (_: Exception) {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (!wantsAudio) {
                    request.deny()
                    return
                }
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    pendingAudioPermission?.deny()
                    pendingAudioPermission = request
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), AUDIO_PERMISSION)
                }
            }
        }

        if (savedInstanceState == null) {
            webView.loadUrl("${HOME}?app=android&shell=10&t=${System.currentTimeMillis()}")
        } else {
            webView.restoreState(savedInstanceState)
        }
        webView.postDelayed({ checkStartupReady() }, 900L)
    }

    private fun checkStartupReady() {
        if (splashCheckBusy || splashClosing || nativeSplash == null) return
        splashCheckBusy = true
        webView.evaluateJavascript(
            "(document.readyState === 'complete' && !!document.querySelector('#xyIslandHome:not([hidden]) .xy-pearl-shell'))"
        ) { answer ->
            splashCheckBusy = false
            if (splashClosing || nativeSplash == null) return@evaluateJavascript
            if (answer.trim() != "true") {
                webView.postDelayed({ checkStartupReady() }, 350L)
                return@evaluateJavascript
            }
            webView.postVisualStateCallback(
                SystemClock.uptimeMillis(),
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        val minimumMs = 450L
                        val waitMs = (minimumMs - (SystemClock.uptimeMillis() - splashStartedAt)).coerceAtLeast(0L)
                        webView.postDelayed({
                            if (splashClosing) return@postDelayed
                            splashClosing = true
                            nativeSplash?.let { splash ->
                                splash.animate().alpha(0f).setDuration(300L).withEndAction {
                                    (splash.parent as? FrameLayout)?.removeView(splash)
                                    if (nativeSplash === splash) nativeSplash = null
                                }.start()
                            }
                        }, waitMs)
                    }
                }
            )
        }
    }

    private fun installImeInsetBridge() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return

        webView.setOnApplyWindowInsetsListener { _, insets ->
            val imeBottomPx = insets.getInsets(WindowInsets.Type.ime()).bottom
            val navBottomPx = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            val effectivePx = (imeBottomPx - navBottomPx).coerceAtLeast(0)
            val density = resources.displayMetrics.density.coerceAtLeast(1f)
            val cssBottom = (effectivePx / density).roundToInt()

            webView.post {
                webView.evaluateJavascript(
                    "window.__xyNativeImeBottom && window.__xyNativeImeBottom($cssBottom);",
                    null
                )
            }
            insets
        }
    }

    // uiMode changes are handled by this Activity (manifest configChanges),
    // so notify the running WebView without recreating and losing its chat.
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        dispatchAppearanceChanged()
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) dispatchAppearanceChanged()
    }

    private fun dispatchAppearanceChanged() {
        if (!::webView.isInitialized) return
        webView.post {
            webView.evaluateJavascript(
                "window.dispatchEvent(new Event('xy-system-appearance-change'));",
                null
            )
        }
    }

    private fun applyImmersiveUi() {
        @Suppress("DEPRECATION")
        runCatching {
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                    View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveUi()
    }

    override fun onDestroy() {
        nativeVoiceBridge?.shutdown()
        nativeVoiceBridge = null
        nativeCallBridge = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureNativeCallIntent(intent)
        deliverPendingNativeCall()
    }

    private fun captureNativeCallIntent(intent: Intent?) {
        if (intent?.action != ACTION_NATIVE_CALL_ANSWER) return
        val payload = JSONObject()
            .put(
                "id",
                intent.getStringExtra(NativeCallManager.EXTRA_CHARACTER_ID).orEmpty()
            )
            .put(
                "name",
                intent.getStringExtra(NativeCallManager.EXTRA_CHARACTER_NAME).orEmpty()
            )
        pendingNativeCallPayload = payload.toString()
    }

    private fun deliverPendingNativeCall() {
        if (!::webView.isInitialized) return
        val payload = pendingNativeCallPayload ?: return
        webView.post {
            webView.evaluateJavascript(
                "window.AevrenCall && window.AevrenCall.acceptNativeCall && window.AevrenCall.acceptNativeCall($payload);",
                null
            )
            pendingNativeCallPayload = null
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!::webView.isInitialized) {
            super.onBackPressed()
            return
        }
        // Native Back must follow the island's in-page route, not jump to the chat WebView.
        webView.evaluateJavascript(
            "(function(){try{return !!window.xyIslandHome?.nativeBack?.()}catch(e){return false}})();"
        ) { response ->
            if (response.trim() == "true") return@evaluateJavascript
            if (webView.canGoBack()) webView.goBack() else super@MainActivity.onBackPressed()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VOICE_RECOGNIZER) {
            nativeVoiceBridge?.handleRecognitionActivityResult(resultCode, data)
            return
        }
        if (requestCode != FILE_CHOOSER) return
        val result = if (resultCode == RESULT_OK) {
            val selected = mutableListOf<Uri>()
            data?.data?.let { selected.add(it) }
            data?.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { if (!selected.contains(it)) selected.add(it) }
                }
            }
            if (selected.isNotEmpty()) selected.toTypedArray()
            else WebChromeClient.FileChooserParams.parseResult(resultCode, data)
        } else null
        fileCallback?.onReceiveValue(result)
        fileCallback = null
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CALL_NOTIFICATION_PERMISSION) return
        if (requestCode != AUDIO_PERMISSION) return
        val request = pendingAudioPermission ?: return
        pendingAudioPermission = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
        } else request.deny()
    }
}


private class NativeVoiceBridge(
    private val activity: Activity,
    private val webView: WebView
) {
    @Volatile private var ttsReady = false
    @Volatile private var currentTtsEngine = ""
    private var tts: TextToSpeech? = null
    private data class PendingSpeech(val text: String, val voiceName: String, val utteranceId: String)
    private var pendingSpeech: PendingSpeech? = null
    private var recorder: MediaRecorder? = null
    private var recordingFile: File? = null
    private var speechRecognizer: SpeechRecognizer? = null
    @Volatile private var speechListening = false
    private val acousticProbe = NativeAcousticProbe { label -> notifyAcousticEvent(label) }

    init {
        initTts("")
    }

    private fun initTts(enginePackage: String) {
        currentTtsEngine = enginePackage
        ttsReady = false
        activity.runOnUiThread {
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
            tts = null
            val listener = TextToSpeech.OnInitListener { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit
                        override fun onDone(utteranceId: String?) { notifyTtsDone(utteranceId, null) }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) { notifyTtsDone(utteranceId, "tts_error") }
                        override fun onError(utteranceId: String?, errorCode: Int) { notifyTtsDone(utteranceId, "tts_error_" + errorCode) }
                    })
                    notifyTtsEngineReady()
                    val queued = pendingSpeech
                    pendingSpeech = null
                    if (queued != null) speakNow(queued)
                } else {
                    val queued = pendingSpeech
                    pendingSpeech = null
                    if (queued != null) notifyTtsDone(queued.utteranceId, "tts_init_" + status)
                    notifyTtsEngineError("tts_init_" + status)
                }
            }
            tts = if (enginePackage.isBlank()) {
                TextToSpeech(activity.applicationContext, listener)
            } else {
                TextToSpeech(activity.applicationContext, listener, enginePackage)
            }
        }
    }

    private fun speechLocale(text: String): Locale {
        return when {
            text.any { it in '\u3040'..'\u30ff' } -> Locale.forLanguageTag("ja-JP")
            text.any { it in '\uac00'..'\ud7af' } -> Locale.forLanguageTag("ko-KR")
            text.any { it in '\u4e00'..'\u9fff' } -> Locale.forLanguageTag("zh-CN")
            else -> Locale.US
        }
    }

    private fun speakNow(request: PendingSpeech) {
        activity.runOnUiThread {
            val engine = tts
            if (engine == null || !ttsReady) {
                pendingSpeech = request
                return@runOnUiThread
            }
            val chosen = if (request.voiceName.isNotBlank()) {
                engine.voices?.firstOrNull { it.name == request.voiceName }
            } else null

            if (chosen != null) {
                engine.voice = chosen
            } else {
                val locale = speechLocale(request.text)
                runCatching { engine.setLanguage(locale) }
                if (currentTtsEngine.isBlank()) {
                    val matching = engine.voices?.firstOrNull {
                        it.locale?.language == locale.language && !it.isNetworkConnectionRequired
                    } ?: engine.voices?.firstOrNull { it.locale?.language == locale.language }
                    if (matching != null) engine.voice = matching
                }
            }

            val result = engine.speak(request.text, TextToSpeech.QUEUE_FLUSH, null, request.utteranceId)
            if (result != TextToSpeech.SUCCESS) {
                notifyTtsDone(request.utteranceId, "tts_speak_" + result)
            }
        }
    }

    @JavascriptInterface
    fun listEngines(): String = try {
        val arr = JSONArray()
        val engines = tts?.engines.orEmpty()
        for (engine in engines) {
            arr.put(
                JSONObject()
                    .put("packageName", engine.name)
                    .put("label", engine.label ?: engine.name)
                    .put("selected", engine.name == currentTtsEngine)
            )
        }
        arr.toString()
    } catch (_: Exception) { "[]" }

    @JavascriptInterface
    fun switchEngine(packageName: String): String {
        val pkg = packageName.trim()
        initTts(pkg)
        return JSONObject().put("ok", true).put("packageName", pkg).toString()
    }

    @JavascriptInterface
    fun currentEngine(): String = currentTtsEngine

    @JavascriptInterface
    fun listVoices(): String = try {
        val arr = JSONArray()
        val all = tts?.voices.orEmpty()
        val chinese = all.filter { it.locale?.language == Locale.CHINESE.language }
        val voices = (if (chinese.isNotEmpty()) chinese else all)
            .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.locale?.toLanguageTag().orEmpty() }, { it.name.orEmpty() }))
        for (voice in voices) {
            arr.put(
                JSONObject()
                    .put("id", voice.name)
                    .put("name", voice.name)
                    .put("lang", voice.locale?.toLanguageTag().orEmpty())
                    .put("network", voice.isNetworkConnectionRequired)
                    .put("quality", voice.quality)
                    .put("latency", voice.latency)
            )
        }
        arr.toString()
    } catch (_: Exception) { "[]" }

    @JavascriptInterface
    fun speak(text: String, voiceName: String, utteranceId: String): String {
        val value = text.trim()
        if (value.isEmpty()) return JSONObject().put("ok", false).put("error", "empty_text").toString()
        val request = PendingSpeech(value, voiceName.trim(), utteranceId)
        if (!ttsReady || tts == null) {
            pendingSpeech = request
            initTts(currentTtsEngine)
            return JSONObject().put("ok", true).put("queued", true).toString()
        }
        speakNow(request)
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun stopTts() { activity.runOnUiThread { tts?.stop() } }

    @JavascriptInterface
    fun isTtsSpeaking(): Boolean = tts?.isSpeaking == true

    private fun normalizedRecognitionLanguage(value: String): String {
        return when (value.trim().lowercase(Locale.ROOT)) {
            "", "zh", "zh-cn", "cmn" -> "zh-CN"
            "zh-hk", "yue", "yue-hk", "yue-hant-hk" -> "yue-Hant-HK"
            "zh-tw" -> "zh-TW"
            "en" -> "en-US"
            "ja" -> "ja-JP"
            "ko" -> "ko-KR"
            else -> value.trim()
        }
    }

    @JavascriptInterface
    @Synchronized
    fun startRecognition(languageTag: String): String {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            activity.runOnUiThread {
                activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MainActivity.AUDIO_PERMISSION)
            }
            return JSONObject().put("ok", false).put("error", "permission_requested").toString()
        }
        if (speechListening) {
            return JSONObject().put("ok", false).put("error", "already_listening").toString()
        }
        speechListening = true
        acousticProbe.reset()
        activity.runOnUiThread {
            try {
                if (speechRecognizer == null) {
                    // A device may report on-device STT as available while its language pack is missing.
                    // Prefer the default recognizer, which can use the installed system service.
                    if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
                        throw IllegalStateException("speech_recognizer_unavailable")
                    }
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(activity)
                }
                val recognizer = speechRecognizer ?: throw IllegalStateException("speech_recognizer_unavailable")
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { notifySttState("ready") }
                    override fun onBeginningOfSpeech() { notifySttState("speech") }
                    override fun onRmsChanged(rmsdB: Float) { acousticProbe.onRms(rmsdB) }
                    override fun onBufferReceived(buffer: ByteArray?) { acousticProbe.onBuffer(buffer) }
                    override fun onEndOfSpeech() { notifySttState("processing") }
                    override fun onError(error: Int) {
                        speechListening = false
                        notifySttError(error)
                    }
                    override fun onResults(results: Bundle?) {
                        speechListening = false
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        notifySttResult(matches.firstOrNull().orEmpty())
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        notifySttPartial(matches.firstOrNull().orEmpty())
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) = Unit
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, normalizedRecognitionLanguage(languageTag))
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
                }
                recognizer.startListening(intent)
            } catch (error: Exception) {
                speechListening = false
                runCatching { speechRecognizer?.destroy() }
                speechRecognizer = null
                notifySttError(-1, error.message ?: error.javaClass.simpleName)
            }
        }
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    fun canStartRecognitionActivity(languageTag: String): Boolean {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, normalizedRecognitionLanguage(languageTag))
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        return intent.resolveActivity(activity.packageManager) != null
    }

    @JavascriptInterface
    @Synchronized
    fun startRecognitionActivity(languageTag: String): String {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            activity.runOnUiThread {
                activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MainActivity.AUDIO_PERMISSION)
            }
            return JSONObject().put("ok", false).put("error", "permission_requested").toString()
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, normalizedRecognitionLanguage(languageTag))
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "说话")
        }
        if (intent.resolveActivity(activity.packageManager) == null) {
            return JSONObject().put("ok", false).put("error", "speech_activity_unavailable").toString()
        }
        return try {
            speechListening = true
            activity.runOnUiThread {
                activity.startActivityForResult(intent, MainActivity.VOICE_RECOGNIZER)
            }
            JSONObject().put("ok", true).toString()
        } catch (error: Exception) {
            speechListening = false
            JSONObject().put("ok", false).put("error", "speech_activity_unavailable").toString()
        }
    }

    fun handleRecognitionActivityResult(resultCode: Int, data: Intent?) {
        speechListening = false
        if (resultCode != Activity.RESULT_OK) {
            notifySttError(-3, "speech_activity_cancelled")
            return
        }
        val matches = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS).orEmpty()
        val text = matches.firstOrNull().orEmpty().trim()
        if (text.isBlank()) notifySttError(SpeechRecognizer.ERROR_NO_MATCH)
        else notifySttResult(text)
    }

    @JavascriptInterface
    @Synchronized
    fun stopRecognition(): String {
        if (!speechListening) return JSONObject().put("ok", false).put("error", "not_listening").toString()
        activity.runOnUiThread { runCatching { speechRecognizer?.stopListening() } }
        return JSONObject().put("ok", true).toString()
    }

    @JavascriptInterface
    @Synchronized
    fun cancelRecognition() {
        speechListening = false
        activity.runOnUiThread { runCatching { speechRecognizer?.cancel() } }
    }

    @JavascriptInterface
    @Synchronized
    fun startRecording(): String {
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            activity.runOnUiThread {
                activity.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MainActivity.AUDIO_PERMISSION)
            }
            return JSONObject().put("ok", false).put("error", "permission_requested").toString()
        }
        if (recorder != null) return JSONObject().put("ok", false).put("error", "already_recording").toString()
        return try {
            val file = File(activity.cacheDir, "aevren-voice-" + System.currentTimeMillis() + ".m4a")
            val mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(activity)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mediaRecorder.setAudioEncodingBitRate(64_000)
            mediaRecorder.setAudioSamplingRate(44_100)
            mediaRecorder.setOutputFile(file.absolutePath)
            mediaRecorder.prepare()
            mediaRecorder.start()
            recorder = mediaRecorder
            recordingFile = file
            JSONObject().put("ok", true).put("mime", "audio/mp4").toString()
        } catch (error: Exception) {
            runCatching { recorder?.release() }
            recorder = null
            recordingFile?.delete()
            recordingFile = null
            JSONObject().put("ok", false).put("error", error.message ?: error.javaClass.simpleName).toString()
        }
    }

    @JavascriptInterface
    @Synchronized
    fun stopRecording(): String {
        val active = recorder ?: return JSONObject().put("ok", false).put("error", "not_recording").toString()
        val file = recordingFile
        recorder = null
        recordingFile = null
        return try {
            active.stop()
            active.release()
            if (file == null || !file.exists()) {
                JSONObject().put("ok", false).put("error", "missing_recording").toString()
            } else {
                val bytes = file.readBytes()
                file.delete()
                JSONObject()
                    .put("ok", true)
                    .put("mime", "audio/mp4")
                    .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                    .toString()
            }
        } catch (error: Exception) {
            runCatching { active.release() }
            file?.delete()
            JSONObject().put("ok", false).put("error", error.message ?: error.javaClass.simpleName).toString()
        }
    }

    fun shutdown() {
        synchronized(this) {
            runCatching { recorder?.stop() }
            runCatching { recorder?.release() }
            recorder = null
            recordingFile?.delete()
            recordingFile = null
        }
        activity.runOnUiThread {
            runCatching { speechRecognizer?.cancel() }
            runCatching { speechRecognizer?.destroy() }
            speechRecognizer = null
            speechListening = false
            pendingSpeech = null
            tts?.stop()
            tts?.shutdown()
            tts = null
            ttsReady = false
        }
    }

    private fun notifyAcousticEvent(label: String) {
        val js = "window.__xyNativeAcousticEvent && window.__xyNativeAcousticEvent(" + JSONObject.quote(label) + ");"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun notifySttResult(text: String) {
        val js = "window.__xyNativeSttResult && window.__xyNativeSttResult(" + JSONObject.quote(text) + ");"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun notifySttPartial(text: String) {
        val js = "window.__xyNativeSttPartial && window.__xyNativeSttPartial(" + JSONObject.quote(text) + ");"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun notifySttState(state: String) {
        val js = "window.__xyNativeSttState && window.__xyNativeSttState(" + JSONObject.quote(state) + ");"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun notifySttError(code: Int, detail: String? = null) {
        val message = detail ?: "speech_error_" + code
        val js = "window.__xyNativeSttError && window.__xyNativeSttError(" + JSONObject.quote(message) + ");"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun notifyTtsEngineReady() {
        val js = "window.__xyNativeTtsEngineReady && window.__xyNativeTtsEngineReady(" + JSONObject.quote(currentTtsEngine) + ");"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun notifyTtsEngineError(error: String) {
        val js = "window.__xyNativeTtsEngineError && window.__xyNativeTtsEngineError(" + JSONObject.quote(error) + ");"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun notifyTtsDone(utteranceId: String?, error: String?) {
        val id = utteranceId ?: return
        val js = if (error == null) {
            "window.__xyNativeTtsDone && window.__xyNativeTtsDone(" + JSONObject.quote(id) + ");"
        } else {
            "window.__xyNativeTtsError && window.__xyNativeTtsError(" + JSONObject.quote(id) + ", " + JSONObject.quote(error) + ");"
        }
        webView.post { webView.evaluateJavascript(js, null) }
    }
}

private class NativeAppearanceBridge(private val activity: Activity) {
    @JavascriptInterface
    fun isDarkMode(): Boolean =
        (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}

private class NativeHttpBridge(
    private val webView: WebView,
    private val client: OkHttpClient
) {
    @JavascriptInterface
    fun request(id: String, raw: String) {
        try {
            val input = JSONObject(raw)
            val url = input.optString("url")
            if (!url.startsWith("https://") && !url.startsWith("http://")) {
                reject(id, "Only http/https URLs are supported")
                return
            }

            val method = input.optString("method", "GET").uppercase()
            val headerJson = input.optJSONObject("headers") ?: JSONObject()
            val requestBuilder = Request.Builder().url(url)
            val names = headerJson.keys()
            while (names.hasNext()) {
                val name = names.next()
                if (name.equals("host", true) || name.equals("content-length", true)) continue
                requestBuilder.addHeader(name, headerJson.optString(name))
            }
            if (requestBuilder.build().header("User-Agent") == null) {
                requestBuilder.header("User-Agent", "AevrenXY/0.1 Android")
            }

            val body = buildBody(input.optJSONObject("body"), headerJson)
            val requestBody = when {
                method == "GET" || method == "HEAD" -> null
                body != null -> body
                else -> ByteArray(0).toRequestBody(null)
            }
            requestBuilder.method(method, requestBody)

            client.newCall(requestBuilder.build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    reject(id, e.message ?: "Network request failed")
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val bytes = it.body?.bytes() ?: ByteArray(0)
                        val type = it.header("content-type").orEmpty().lowercase()
                        val textual = type.startsWith("text/") ||
                            type.contains("json") || type.contains("xml") ||
                            type.contains("javascript") || type.contains("event-stream") ||
                            type.contains("x-www-form-urlencoded")
                        val headers = JSONObject()
                        for (name in it.headers.names()) headers.put(name, it.headers.values(name).joinToString(", "))
                        val payload = JSONObject()
                            .put("status", it.code)
                            .put("statusText", it.message)
                            .put("headers", headers)
                        if (textual) payload.put("body", bytes.toString(Charsets.UTF_8))
                        else payload.put("bodyBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                        resolve(id, payload.toString())
                    }
                }
            })
        } catch (error: Exception) {
            reject(id, error.message ?: error.javaClass.simpleName)
        }
    }

    private fun buildBody(body: JSONObject?, headers: JSONObject): RequestBody? {
        if (body == null) return null
        return when (body.optString("kind", "none")) {
            "none" -> null
            "text" -> body.optString("data").toRequestBody(
                body.optString("contentType", headers.optString("content-type")).toMediaTypeOrNull()
            )
            "base64" -> Base64.decode(body.optString("base64"), Base64.DEFAULT).toRequestBody(
                body.optString("contentType", "application/octet-stream").toMediaTypeOrNull()
            )
            "multipart" -> {
                val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
                val parts = body.optJSONArray("parts") ?: JSONArray()
                for (i in 0 until parts.length()) {
                    val part = parts.getJSONObject(i)
                    val name = part.optString("name")
                    if (part.optString("type") == "file") {
                        val bytes = Base64.decode(part.optString("base64"), Base64.DEFAULT)
                        val fileBody = bytes.toRequestBody(part.optString("contentType", "application/octet-stream").toMediaTypeOrNull())
                        builder.addFormDataPart(name, part.optString("filename", "blob"), fileBody)
                    } else builder.addFormDataPart(name, part.optString("value"))
                }
                builder.build()
            }
            else -> null
        }
    }

    private fun resolve(id: String, payload: String) {
        val js = "window.__xyNativeResolve && window.__xyNativeResolve(${JSONObject.quote(id)}, ${JSONObject.quote(payload)});"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun reject(id: String, message: String) {
        val js = "window.__xyNativeReject && window.__xyNativeReject(${JSONObject.quote(id)}, ${JSONObject.quote(message)});"
        webView.post { webView.evaluateJavascript(js, null) }
    }
}
