package de.buendel.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import de.buendel.core.Node
import java.io.File
import java.lang.ref.WeakReference
import kotlin.concurrent.thread

/** Zeigt die Oberfläche. Die Arbeit macht [BundleService]. */
class MainActivity : AppCompatActivity() {
    private lateinit var root: FrameLayout
    private var web: WebView? = null
    private var lastBack = -10_000L
    private val main = Handler(Looper.getMainLooper())

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** Wartet auf das Foto, das die Oberfläche als Vorlage haben will. */
    private var waiting: ValueCallback<Array<Uri>>? = null
    private val pickPhoto = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { hand(it) }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { done -> hand(if (done) shot() else null) }

    private fun hand(photo: Uri?) {
        val callback = waiting ?: return
        waiting = null
        if (photo == null) return callback.onReceiveValue(null)
        thread {
            val small = runCatching { Photos.shrink(this, photo, shared("vorlage.png")) }
            runOnUiThread {
                callback.onReceiveValue(small.getOrNull()?.let { arrayOf(address(it)) })
                if (small.isFailure) Toast.makeText(this, R.string.bad_photo, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Die Kamera legt ihr Foto hier ab. Das nächste überschreibt es. */
    private fun shot(): Uri = address(shared("foto.jpg"))

    private fun shared(name: String) = File(cacheDir, "aufnahme/$name").apply { parentFile!!.mkdirs() }
    private fun address(file: File): Uri = FileProvider.getUriForFile(this, "$packageName.update", file)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = WeakReference(this)
        root = FrameLayout(this)
        root.setBackgroundColor(getColor(R.color.background))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        ContextCompat.startForegroundService(this, Intent(this, BundleService::class.java))
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val view = web
                // Die Oberfläche schließt erst offene Fenster. Gibt es keine, geht es um die App selbst.
                if (view == null) quit()
                else view.evaluateJavascript("window.buendelBack?.() === true") { if (it != "true") askToQuit() }
            }
        })
        waitForNode()
    }

    /** Mit der App endet auch das Rechnen. Ein versehentliches Zurück soll das nicht auslösen. */
    private fun askToQuit() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBack < 2500) return quit()
        lastBack = now
        Toast.makeText(this, R.string.back_again, Toast.LENGTH_SHORT).show()
    }

    private fun quit() {
        startService(BundleService.quitIntent(this))
    }

    /** Der Dienst braucht nach dem Start einen Moment. */
    private fun waitForNode() {
        val node = BundleService.node
        val failure = BundleService.failure
        when {
            node != null -> show(node)
            failure != null -> showFailure(failure)
            else -> main.postDelayed(::waitForNode, 50)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun show(node: Node) {
        val home = "http://127.0.0.1:${Node.PORT}/"
        web = WebView(this).apply {
            setBackgroundColor(getColor(R.color.background))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            addJavascriptInterface(Bridge(), "BuendelAndroid")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.url.toString().startsWith(home)) return false
                    // Links aus Antworten gehören in den Browser, nicht in die App.
                    if (request.url.scheme == "https" || request.url.scheme == "http") {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, request.url)) }
                    }
                    return true
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, wanted: FileChooserParams): Boolean {
                    waiting?.onReceiveValue(null)
                    waiting = callback
                    runCatching {
                        if (wanted.isCaptureEnabled) takePhoto.launch(shot())
                        else pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }.onFailure {
                        hand(null)
                        Toast.makeText(this@MainActivity, R.string.no_camera, Toast.LENGTH_LONG).show()
                    }
                    return true
                }
            }
            loadUrl("$home#t=${node.localToken}")
        }
        root.addView(web)
        main.post(keepAwake)
    }

    /** Mit dunklem Bildschirm bremst Android die schnellen Kerne. Solange gerechnet wird, bleibt er deshalb an. */
    private val keepAwake = object : Runnable {
        override fun run() {
            if (BundleService.node?.active == true) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            main.postDelayed(this, 2000)
        }
    }

    private fun showFailure(message: String) {
        root.addView(TextView(this).apply {
            text = getString(R.string.start_failed, message)
            setTextColor(getColor(R.color.text))
            textSize = 16f
            setPadding(64, 64, 64, 64)
        })
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        web?.destroy()
        web = null
        super.onDestroy()
    }

    /** Was nur die App kann, nicht die Webseite. */
    private inner class Bridge {
        @JavascriptInterface
        fun unrestricted(): Boolean = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

        @SuppressLint("BatteryLife")
        @JavascriptInterface
        fun askUnrestricted() = runOnUiThread {
            val app = Uri.parse("package:$packageName")
            runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)) }
                .onFailure { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)) }
        }

        /** Ob Modelle bleiben, wenn die App gelöscht wird: "yes", "no" oder "never" auf Android 10 und älter. */
        @JavascriptInterface
        fun keepsModels(): String = when {
            Build.VERSION.SDK_INT < 30 -> "never"
            Environment.isExternalStorageManager() -> "yes"
            else -> "no"
        }

        /** Legt ein Bild zu den Fotos. Falsch, wenn es nicht ging. */
        @JavascriptInterface
        fun savePicture(id: String, name: String): Boolean {
            val file = BundleService.node?.picture(id) ?: return false
            return runCatching { Photos.add(this@MainActivity, file, name) }.isSuccess
        }

        @JavascriptInterface
        fun askKeepModels() = runOnUiThread {
            if (Build.VERSION.SDK_INT < 30) return@runOnUiThread
            val app = Uri.parse("package:$packageName")
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, app)) }
                .onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }

    companion object {
        private var current = WeakReference<MainActivity>(null)

        fun close() {
            current.get()?.finishAndRemoveTask()
        }
    }
}
