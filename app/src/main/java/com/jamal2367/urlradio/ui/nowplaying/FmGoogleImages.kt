/*
 * FmGoogleImages.kt
 * Google Images inside the app, to pick a picture by eye: a long press on a picture takes it, or, with one
 * opened big, the button at the top. It is the normal web page: no key or account is needed.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.ui.nowplaying

import android.annotation.SuppressLint
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jamal2367.urlradio.log.AppLog
import java.net.URLEncoder

// the address of the biggest picture that is on screen now
private const val BIGGEST_JS = """(function(){
  var best='',area=0,W=window.innerWidth,H=window.innerHeight,l=document.images;
  for(var i=0;i<l.length;i++){
    var r=l[i].getBoundingClientRect();
    var w=Math.min(r.right,W)-Math.max(r.left,0),h=Math.min(r.bottom,H)-Math.max(r.top,0);
    if(w<=0||h<=0||l[i].naturalWidth<60)continue;
    if(w*h>area){area=w*h;best=l[i].currentSrc||l[i].src;}
  }
  return best;
})()"""

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun FmGoogleImages(words: String, onPicked: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current

    fun take(address: String?) {
        if (address != null && (address.startsWith("http") || address.startsWith("data:image"))) {
            AppLog.d("FmPicker", "Google: picked ${address.take(90)}")
            onPicked(address)
        } else {
            Toast.makeText(context, "Eso no es una imagen que se pueda guardar", Toast.LENGTH_SHORT).show()
        }
    }

    // a unit without the system's web viewer throws here instead of showing a page
    val web = remember {
        try {
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                webViewClient = WebViewClient()
                setOnLongClickListener {
                    val hit = hitTestResult
                    if (hit.type == WebView.HitTestResult.IMAGE_TYPE || hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                        val a = hit.extra.orEmpty()
                        // the pictures of the results page are small versions: the big one is there once it is opened
                        if (a.startsWith("data:") || a.contains("gstatic.com")) {
                            Toast.makeText(context, "Esa es la miniatura: tócala para abrirla y pulsa \"Usar la imagen grande\"", Toast.LENGTH_LONG).show()
                        } else take(a)
                        true
                    } else false
                }
                loadUrl("https://www.google.com/search?tbm=isch&hl=es&q=" + URLEncoder.encode(words, "UTF-8"))
            }
        } catch (e: Exception) {
            AppLog.e("FmPicker", "no web viewer: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }
    DisposableEffect(web) {
        onDispose {
            web?.stopLoading()
            web?.destroy()
        }
    }

    Dialog(
        onDismissRequest = { if (web?.canGoBack() == true) web.goBack() else onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize()) {
            Column {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Toca una imagen para abrirla y pulsa el botón", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Button(onClick = {
                        // the answer comes as a JSON string: "https:\/\/..."
                        web?.evaluateJavascript(BIGGEST_JS) { v ->
                            take(runCatching { org.json.JSONArray("[$v]").getString(0) }.getOrNull())
                        }
                    }) { Text("Usar la imagen grande", fontSize = 18.sp) }
                    TextButton(onClick = onDismiss) { Text("Volver", fontSize = 18.sp) }
                }
                if (web != null) AndroidView(factory = { web }, modifier = Modifier.fillMaxSize())
                else Text("Esta radio no puede abrir páginas web dentro de la app.", modifier = Modifier.padding(24.dp))
            }
        }
    }
}
