package com.xiongzhipeng.enchron.designsystem

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

@Composable
fun EnchronArtworkImage(
    url: String?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    fallbackIcon: EnchronIcon = EnchronIcons.MediaPlaceholder,
    contentScale: ContentScale = ContentScale.Crop
) {
    val store = LocalArtworkStore.current
    var bitmap by remember(url, store) {
        mutableStateOf(
            if (url.isNullOrBlank()) null else store?.peekImageBitmap(url)
        )
    }

    LaunchedEffect(url, store) {
        if (url.isNullOrBlank()) {
            bitmap = null
            return@LaunchedEffect
        }
        val immediate = store?.peekImageBitmap(url)
        if (immediate != null) {
            bitmap = immediate
            return@LaunchedEffect
        }
        val decoded = withContext(Dispatchers.IO) {
            runCatching {
                val cached = store?.getBitmap(url)
                if (cached != null) {
                    cached.asImageBitmap()
                } else {
                    val bytes = loadArtworkBytes(url) ?: return@runCatching null
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching null
                    store?.putRaw(url, bytes, bmp.hasAlpha())
                    bmp.asImageBitmap()
                }
            }.getOrNull()
        }
        if (decoded != null) {
            store?.cacheImageBitmap(url, decoded)
        }
        bitmap = decoded
    }

    val current = bitmap
    if (current != null) {
        Image(
            bitmap = current,
            contentDescription = contentDescription,
            modifier = modifier.fillMaxSize(),
            contentScale = contentScale
        )
    } else {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            DesignTokens.Surface.placeholderTop,
                            DesignTokens.Surface.placeholderBottom
                        )
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            EnchronIconView(
                icon = fallbackIcon,
                contentDescription = null,
                tint = DesignTokens.Surface.supportingText,
                modifier = Modifier.size(DesignTokens.Card.placeholderIconSize)
            )
        }
    }
}

private fun loadArtworkBytes(url: String): ByteArray? {
    if (url.startsWith("file://")) {
        val f = File(url.removePrefix("file://").substringBefore('#'))
        return if (f.exists() && f.isFile) f.readBytes() else null
    }
    if (!url.startsWith("http://") && !url.startsWith("https://")) {
        return null
    }
    val conn = (URL(url).openConnection() as? HttpURLConnection) ?: return null
    return try {
        conn.connectTimeout = 5000
        conn.readTimeout = 8000
        conn.instanceFollowRedirects = true
        if (conn.responseCode in 200..299) {
            conn.inputStream.use { it.readBytes() }
        } else {
            null
        }
    } finally {
        conn.disconnect()
    }
}
