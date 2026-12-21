package com.dzynova.netfusion.ui

import android.annotation.SuppressLint
import android.webkit.CookieManager
import com.dzynova.netfusion.download.DownloadRequestContext
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.activity.compose.BackHandler
import java.net.URLDecoder
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private data class PendingDownload(
    val url: String,
    val contentDisposition: String?,
    val mimetype: String?,
    val contentLength: Long,
    val userAgent: String? = null,
    val referer: String? = null,
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BrowserScreen(
    vm: AppViewModel,
    onDownloadStarted: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current

    var urlInput by rememberSaveable { mutableStateOf("https://") }
    var currentUrl by remember { mutableStateOf("") }
    var progress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var canGoForward by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<PendingDownload?>(null) }

    val webView = remember {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            // Never load cleartext subresources inside an https page: it degrades the
            // page's origin integrity and contradicts the SECURE indicator below.
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setSupportMultipleWindows(false)
            // Transparent so the unloaded view never paints its own opaque
            // layer over the surrounding Compose chrome (seen as a black
            // screen covering the header and URL bar on some devices).
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progress = newProgress
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    if (url != null) {
                        currentUrl = url
                        urlInput = url
                    }
                    canGoBack = view?.canGoBack() == true
                    canGoForward = view?.canGoForward() == true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    canGoBack = view?.canGoBack() == true
                    canGoForward = view?.canGoForward() == true
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val target = request?.url?.toString() ?: return false
                    if (isDownloadUrl(target)) {
                        pending = PendingDownload(target, null, request.requestHeaders?.get("Accept"), -1L,
                            view?.settings?.userAgentString, view?.url)
                        return true
                    }
                    return false
                }
            }
            setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
                pending = PendingDownload(url, contentDisposition, mimetype, contentLength, userAgent, this.url)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { webView.destroy() }
    }

    BackHandler(enabled = canGoBack) {
        webView.goBack()
    }

    fun navigate() {
        webView.loadUrl(normalizeUrl(urlInput))
        keyboard?.hide()
        focus.clearFocus()
    }

    Column(Modifier.fillMaxSize()) {
        BrandBar(
            "BROWSER / 03",
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
        )
        Spacer(Modifier.height(10.dp))
        Hairline()

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                modifier = Modifier.fillMaxWidth(),
                leadingIcon = { Icon(Icons.Rounded.Language, contentDescription = null, tint = colors.onSurfaceVariant) },
                singleLine = true,
                placeholder = {
                    MonoText("https://example.com/file.zip", size = 11.sp, letterSpacing = 0.2.sp)
                },
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = InstrumentMono,
                    fontSize = 14.sp,
                ),
                shape = MaterialTheme.shapes.medium,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.onSurface,
                    unfocusedBorderColor = colors.outlineVariant,
                    focusedTextColor = colors.onSurface,
                    unfocusedTextColor = colors.onSurface,
                    cursorColor = colors.onSurface,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                ),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(
                    onGo = { navigate() },
                ),
                trailingIcon = {
                    IconButton(onClick = { navigate() }, enabled = urlInput.isNotBlank() && urlInput != "https://") {
                        Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = "Go to address")
                    }
                },
            )
        }

        val animatedProgress by androidx.compose.animation.core.animateFloatAsState(
            targetValue = if (progress in 1..99) progress / 100f else 0f,
            animationSpec = androidx.compose.animation.core.tween(durationMillis = 220),
            label = "browser-progress",
        )
        Box(Modifier.fillMaxWidth().height(2.dp).background(colors.outlineVariant)) {
            if (animatedProgress > 0f) {
                Box(
                    Modifier
                        .fillMaxWidth(animatedProgress)
                        .fillMaxHeight()
                        .background(colors.onSurface),
                )
            }
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .background(colors.surface),
        ) {
            if (currentUrl.isEmpty()) {
                EmptyBrowser()
            } else {
                AndroidView(
                    factory = { webView },
                    modifier = Modifier.fillMaxSize(),
                    update = { },
                )
            }
        }

        Hairline()
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphButton(
                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = "Back",
                enabled = canGoBack,
                onClick = { webView.goBack() },
            )
            GlyphButton(
                icon = Icons.AutoMirrored.Rounded.ArrowForward,
                contentDescription = "Forward",
                enabled = canGoForward,
                onClick = { webView.goForward() },
            )
            Column(Modifier.weight(1f).padding(horizontal = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                MonoText(hostOf(currentUrl), size = 11.sp, letterSpacing = 0.sp)
                MonoText(
                    text = when {
                        currentUrl.isEmpty() -> "NO PAGE OPEN"
                        currentUrl.startsWith("https://") -> "HTTPS"
                        else -> "NOT SECURE"
                    },
                    size = 10.sp,
                    letterSpacing = 0.6.sp,
                    color = if (currentUrl.isNotEmpty() && !currentUrl.startsWith("https://")) colors.error else colors.onSurfaceVariant,
                )
            }
            GlyphButton(
                icon = Icons.Rounded.Refresh,
                contentDescription = "Reload",
                enabled = currentUrl.isNotEmpty(),
                onClick = { webView.reload() },
            )
        }
    }

    pending?.let { info ->
        val fileName = parseFileName(info.contentDisposition, info.url)
        val sizeText = if (info.contentLength > 0L) {
            formatBytes(info.contentLength)
        } else {
            "Unknown size"
        }

        AlertDialog(
            onDismissRequest = { pending = null },
            containerColor = colors.surface,
            shape = MaterialTheme.shapes.large,
            title = {
                Column {
                    MonoText("DOWNLOAD / INTERCEPTED", size = 11.sp, letterSpacing = 1.sp)
                    Spacer(Modifier.height(6.dp))
                    Text("Download this file?", style = MaterialTheme.typography.headlineSmall)
                }
            },
            text = {
                Column {
                    Text(fileName, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                    Spacer(Modifier.height(4.dp))
                    MonoText(sizeText, size = 12.sp)
                    cleartextWarning(info.url)?.let { warning ->
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = warning,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "NetFusion will split it into ranges and fetch over every link you allow.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val requestContext = info.url.toHttpUrlOrNull()?.let {
                        DownloadRequestContext(info.url,
                            cookie = CookieManager.getInstance().getCookie(info.url),
                            userAgent = info.userAgent, referer = info.referer)
                    }
                    vm.add(info.url, requestContext)
                    pending = null
                    onDownloadStarted()
                }) {
                    Text(
                        text = "DOWNLOAD WITH NETFUSION",
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurface,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) {
                    Text("Cancel", style = MaterialTheme.typography.labelLarge)
                }
            },
        )
    }
}

/** Shown until the first page starts loading, in place of a blank black view. */
@Composable
private fun EmptyBrowser() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        FusionMark(size = 32.dp)
        Spacer(Modifier.height(14.dp))
        MonoText(
            text = "BROWSE TO A FILE",
            size = 12.sp,
            weight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            letterSpacing = 2.2.sp,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Type an address above. When you open a direct file link, " +
                "NetFusion offers to intercept the download.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

private fun normalizeUrl(input: String): String {
    val trimmed = input.trim()
    return when {
        trimmed.isBlank() -> "https://"
        trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
        else -> "https://$trimmed"
    }
}

private fun isDownloadUrl(url: String): Boolean {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return path.endsWith(".zip") || path.endsWith(".iso") || path.endsWith(".tar") ||
        path.endsWith(".gz") || path.endsWith(".7z") || path.endsWith(".rar") ||
        path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".mp3") ||
        path.endsWith(".pdf") || path.endsWith(".apk") || path.endsWith(".deb") ||
        path.endsWith(".dmg") || path.endsWith(".img")
}

private fun hostOf(url: String): String =
    runCatching { java.net.URL(url).host }.getOrNull() ?: "—"

private fun parseFileName(disposition: String?, url: String): String {
    if (disposition != null) {
        val match = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?").find(disposition)
        if (match != null) {
            return runCatching { URLDecoder.decode(match.groupValues[1], "UTF-8") }.getOrDefault(match.groupValues[1])
        }
    }
    return runCatching { java.net.URL(url).path.substringAfterLast('/') }.getOrNull()
        ?.takeIf { it.isNotBlank() } ?: "download"
}
