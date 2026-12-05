package app.orangedrop.android

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import app.orangedrop.ui.AppNav
import app.orangedrop.ui.OrangeApp
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : ComponentActivity() {
    private val nav = AppNav()
    private lateinit var controller: AndroidHostController

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        controller.onFilesPicked(uris)
    }

    // The scanner screen asks for the camera permission itself the first time it opens.
    private val scanQr = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text != null) controller.onQrScanned(text)
    }

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // The service works without the permission; the notification just stays out of the shade.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        controller = (application as OrangeApplication).controller
        controller.attach(
            pickFiles = { pickFiles.launch(arrayOf("*/*")) },
            scanQr = {
                scanQr.launch(
                    ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                        .setPrompt("Zeskanuj kod QR z drugiego urządzenia")
                        .setBeepEnabled(false)
                        .setOrientationLocked(false),
                )
            },
        )

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!nav.back()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        setContent { OrangeApp(controller, nav) }
    }

    override fun onDestroy() {
        controller.detach()
        super.onDestroy()
    }
}
