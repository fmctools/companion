package tools.fmc.companion

import kotlinx.coroutines.launch
import androidx.lifecycle.lifecycleScope
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels

class MainActivity : ComponentActivity() {
    private val model: AppModel by viewModels()
    private val nav = Nav()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) Analytics.start(this)
        if (savedInstanceState == null) handle(intent)
        if (model.services) RpcService.start(this)
        setContent { FmcTheme { App(model, nav) } }
    }

    /** Back from the browser without an answer: the user closed the sign-in. AuthActivity comes first with one. */
    override fun onResume() {
        super.onResume()
        Logins.back(null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** A link to a face opens it. */
    private fun handle(intent: Intent) {
        intent.dataString?.let(FaceLink::watchface)?.let {
            nav.tab = 0
            if (model.runsFigos) {
                nav.root()
                nav.figosLink = true
                return@let
            }
            nav.signingIn = false
            nav.face = it
        }
        // the ask notification (with the package) and the service's (without); in DEBUG also for screenshots:
        // adb shell am start -n … --ez apps true [--es app <package>]
        if (intent.getBooleanExtra("apps", false)) {
            nav.root()
            nav.tab = 2
            nav.app = intent.getStringExtra("app")
        }
        // Screenshots and manual checks: adb shell am start -n … --ei tab 1 --ez check true
        if (BuildConfig.DEBUG) {
            if (intent.hasExtra("tab")) nav.tab = intent.getIntExtra("tab", 0)
            if (intent.getBooleanExtra("signin", false)) nav.signingIn = true
            if (intent.getBooleanExtra("check", false)) model.check()
            intent.getStringExtra("widgets")?.let { device ->
                nav.root()
                nav.tab = 1
                nav.widgets = true
                WidgetsModel.demo(device)
            }
            intent.getStringExtra("demo")?.let { state ->
                if (!intent.hasExtra("widgets")) nav.root()
                // firmware-<state>: the Firmware page on a made-up stock watch
                if (state.startsWith("firmware-")) {
                    nav.tab = 1
                    nav.firmware = true
                    FirmwareModel.demo(state.removePrefix("firmware-"))
                    lifecycleScope.launch { AppsDemo.start(this@MainActivity, model, "stock") }
                    return@let
                }
                if (!nav.widgets) nav.tab = 2
                lifecycleScope.launch { AppsDemo.start(this@MainActivity, model, state) }
            }
        }
    }
}
