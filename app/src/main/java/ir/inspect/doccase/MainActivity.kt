package ir.inspect.doccase

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.webkit.*
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import android.content.Context
import androidx.webkit.WebViewAssetLoader
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var chooserCb: ValueCallback<Array<Uri>>? = null
    private var camUri: Uri? = null
    private var pendingPerm: PermissionRequest? = null
    private var pdf: PdfDocument? = null
    private var pdfN = 0
    private var tree: Uri? = null
    private val dirCache = HashMap<String, DocumentFile>()
    private val prefs by lazy { getSharedPreferences("dc", Context.MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        prefs.getString("tree", null)?.let { s ->
            val u = Uri.parse(s)
            if (contentResolver.persistedUriPermissions.any { it.uri == u && it.isWritePermission }) tree = u
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        web = WebView(this)
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false; allowFileAccess = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest) = loader.shouldInterceptRequest(r.url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(r: PermissionRequest) {
                runOnUiThread {
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) r.grant(r.resources)
                    else { pendingPerm = r; requestPermissions(arrayOf(Manifest.permission.CAMERA), 2) }
                }
            }
            override fun onShowFileChooser(w: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                chooserCb?.onReceiveValue(null); chooserCb = cb
                return try {
                    if (p.isCaptureEnabled) {
                        val f = File(File(cacheDir, "cap").apply { mkdirs() }, "c${System.nanoTime()}.jpg")
                        val u = FileProvider.getUriForFile(this@MainActivity, "$packageName.fp", f); camUri = u
                        val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, u)
                            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        i.clipData = ClipData.newRawUri("", u)
                        startActivityForResult(i, 10)
                    } else startActivityForResult(p.createIntent(), 11)
                    true
                } catch (e: Exception) { chooserCb = null; false }
            }
            override fun onJsAlert(v: WebView, url: String, msg: String, r: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(msg)
                    .setPositiveButton("باشه") { _, _ -> r.confirm() }.setOnCancelListener { r.cancel() }.show()
                return true
            }
            override fun onJsConfirm(v: WebView, url: String, msg: String, r: JsResult): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(msg)
                    .setPositiveButton("بله") { _, _ -> r.confirm() }.setNegativeButton("خیر") { _, _ -> r.cancel() }
                    .setOnCancelListener { r.cancel() }.show()
                return true
            }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onActivityResult(rq: Int, rs: Int, d: Intent?) {
        super.onActivityResult(rq, rs, d)
        if (rq == 20) {
            val u = d?.data
            if (rs == RESULT_OK && u != null) {
                contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                tree = u; dirCache.clear(); prefs.edit().putString("tree", u.toString()).apply()
                web.evaluateJavascript("window.onFolder&&onFolder(true)", null)
            } else web.evaluateJavascript("window.onFolder&&onFolder(false)", null)
        }
        if (rq == 21 && rs == RESULT_OK) {
            val zu = d?.data
            if (zu != null) {
                web.evaluateJavascript("window.onBackupStart&&onBackupStart()", null)
                unzipTo(zu)
            }
        }
        if (rq == 10 || rq == 11) {
            val cb = chooserCb; chooserCb = null
            val res: Array<Uri>? = when {
                rs != RESULT_OK -> null
                rq == 10 -> camUri?.let { arrayOf(it) }
                else -> WebChromeClient.FileChooserParams.parseResult(rs, d)
            }
            cb?.onReceiveValue(res)
        }
    }

    override fun onRequestPermissionsResult(rq: Int, p: Array<out String>, g: IntArray) {
        super.onRequestPermissionsResult(rq, p, g)
        if (rq == 2) {
            pendingPerm?.let { if (g.firstOrNull() == PackageManager.PERMISSION_GRANTED) it.grant(it.resources) else it.deny() }
            pendingPerm = null
        }
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) web.evaluateJavascript("window.onResumeApp&&onResumeApp()", null)
    }

    private fun root(): DocumentFile? = tree?.let { DocumentFile.fromTreeUri(this, it) }
    private fun dirOf(parts: List<String>, create: Boolean): DocumentFile? {
        var d = root() ?: return null
        var key = ""
        for (p in parts) {
            key += "/$p"
            val cached = dirCache[key]
            if (cached != null && cached.exists()) { d = cached; continue }
            val f = d.findFile(p)?.takeIf { it.isDirectory } ?: (if (create) d.createDirectory(p) else null) ?: return null
            dirCache[key] = f; d = f
        }
        return d
    }
    private fun mime(n: String) = when {
        n.endsWith(".json") -> "application/json"; n.endsWith(".jpg") -> "image/jpeg"
        n.endsWith(".pdf") -> "application/pdf"; else -> "application/octet-stream"
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.appBack?appBack():false") { if (it != "true") finish() }
    }

    private fun zipDir(z: ZipOutputStream, d: DocumentFile, prefix: String) {
        for (c in d.listFiles()) {
            val n = c.name ?: continue
            if (c.isDirectory) {
                zipDir(z, c, "$prefix$n/")
            } else {
                z.putNextEntry(ZipEntry("$prefix$n"))
                contentResolver.openInputStream(c.uri)?.use { it.copyTo(z) }
                z.closeEntry()
            }
        }
    }

    private fun unzipTo(u: Uri) {
        Thread {
            var ok = false
            try {
                contentResolver.openInputStream(u)?.use { ins ->
                    ZipInputStream(ins.buffered()).use { z ->
                        var e = z.nextEntry
                        while (e != null) {
                            if (!e.isDirectory) {
                                val parts = e.name.split("/").filter { it.isNotEmpty() && it != ".." && it != "." }
                                if (parts.isNotEmpty()) {
                                    val dir = dirOf(parts.dropLast(1), true)
                                    if (dir != null) {
                                        val name = parts.last()
                                        dir.findFile(name)?.delete()
                                        val t = dir.createFile(mime(name), name)
                                        if (t != null) contentResolver.openOutputStream(t.uri, "wt")?.use { o -> z.copyTo(o) }
                                    }
                                }
                            }
                            z.closeEntry()
                            e = z.nextEntry
                        }
                    }
                }
                ok = true
            } catch (ex: Exception) { }
            runOnUiThread { web.evaluateJavascript("window.onBackupDone&&onBackupDone($ok,'import')", null) }
        }.start()
    }

    inner class Bridge {
        @JavascriptInterface fun pdfBegin() { pdf?.close(); pdf = PdfDocument(); pdfN = 0 }
        @JavascriptInterface fun pdfPage(data: String) {
            val d = pdf ?: return
            val bytes = Base64.decode(data.substringAfter(","), Base64.DEFAULT)
            var bm = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
            val sc = minOf(555f / bm.width, 802f / bm.height); val w = bm.width * sc; val h = bm.height * sc
            if (bm.width > w * 3) bm = Bitmap.createScaledBitmap(bm, (w * 3).toInt(), (h * 3).toInt(), true)
            val pg = d.startPage(PdfDocument.PageInfo.Builder(595, 842, ++pdfN).create())
            pg.canvas.drawBitmap(bm, null, RectF((595 - w) / 2, (842 - h) / 2, (595 + w) / 2, (842 + h) / 2), Paint(Paint.FILTER_BITMAP_FLAG))
            d.finishPage(pg); bm.recycle()
        }
        @JavascriptInterface fun pdfEnd(name: String) {
            val d = pdf ?: return; pdf = null
            val f = File(File(cacheDir, "pdf").apply { mkdirs() }, "${name.ifBlank { "document" }}.pdf")
            f.outputStream().use { d.writeTo(it) }; d.close()
            val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fp", f)
            runOnUiThread {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/pdf")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "ارسال PDF"))
            }
        }
        @JavascriptInterface fun fsReady(): Boolean = true
        @JavascriptInterface fun fsHas(): Boolean = root()?.canWrite() == true
        @JavascriptInterface fun fsName(): String = root()?.name ?: ""
        @JavascriptInterface fun fsPick() {
            runOnUiThread {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), 20)
            }
        }
        @JavascriptInterface fun fsPut(path: String, data: String, b64: Boolean): Boolean {
            try {
                val parts = path.split("/")
                val dir = dirOf(parts.dropLast(1), true) ?: return false
                val name = parts.last()
                val bytes = if (b64) Base64.decode(data, Base64.DEFAULT) else data.toByteArray(Charsets.UTF_8)
                val target = dir.findFile(name) ?: dir.createFile(mime(name), name) ?: return false
                contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(bytes) }
                return true
            } catch (e: Exception) { return false }
        }
        @JavascriptInterface fun fsGet(path: String): String {
            try {
                val parts = path.split("/")
                val dir = dirOf(parts.dropLast(1), false) ?: return ""
                val f = dir.findFile(parts.last()) ?: return ""
                return contentResolver.openInputStream(f.uri)?.use { Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) } ?: ""
            } catch (e: Exception) { return "" }
        }
        @JavascriptInterface fun fsDelete(path: String): Boolean {
            try {
                val parts = path.split("/")
                val dir = dirOf(parts.dropLast(1), false) ?: return false
                return dir.findFile(parts.last())?.delete() ?: false
            } catch (e: Exception) { return false }
        }
        @JavascriptInterface fun fsExportZip() {
            Thread {
                var ok = false
                try {
                    val r = root()
                    if (r != null) {
                        val dirOut = File(cacheDir, "backup").apply { mkdirs() }
                        val out = File(dirOut, "PST-backup.zip")
                        ZipOutputStream(out.outputStream().buffered()).use { z -> z.setLevel(1); zipDir(z, r, "") }
                        val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fp", out)
                        runOnUiThread {
                            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/zip")
                                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "ارسال فایل پشتیبان"))
                        }
                        ok = true
                    }
                } catch (e: Exception) { }
                runOnUiThread { web.evaluateJavascript("window.onBackupDone&&onBackupDone($ok,'export')", null) }
            }.start()
        }
        @JavascriptInterface fun fsImportZip() {
            runOnUiThread {
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 21)
            }
        }
        @JavascriptInterface fun pdfFileC(name: String, b64: String, caption: String) {
            val f = File(File(cacheDir, "pdf").apply { mkdirs() }, "${name.ifBlank { "document" }}.pdf")
            f.writeBytes(Base64.decode(b64, Base64.DEFAULT))
            val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fp", f)
            runOnUiThread {
                val i = Intent(Intent.ACTION_SEND).setType("application/pdf")
                    .putExtra(Intent.EXTRA_STREAM, uri).putExtra(Intent.EXTRA_TEXT, caption).putExtra(Intent.EXTRA_SUBJECT, caption)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(i, "ارسال PDF"))
            }
        }
        @JavascriptInterface fun pdfFile(name: String, b64: String) {
            val f = File(File(cacheDir, "pdf").apply { mkdirs() }, "${name.ifBlank { "document" }}.pdf")
            f.writeBytes(Base64.decode(b64, Base64.DEFAULT))
            val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fp", f)
            runOnUiThread {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/pdf")
                    .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "ارسال PDF"))
            }
        }
        @Suppress("DEPRECATION")
        @JavascriptInterface fun vibrate(ms: Long) {
            try {
                val v = getSystemService(android.content.Context.VIBRATOR_SERVICE) as android.os.Vibrator
                val pattern = longArrayOf(0, ms, 120, ms)
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(android.os.VibrationEffect.createWaveform(pattern, -1))
                } else {
                    v.vibrate(pattern, -1)
                }
            } catch (e: Exception) { }
        }
        @JavascriptInterface fun shareText(t: String) {
            runOnUiThread { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), "ارسال")) }
        }
    }
}
