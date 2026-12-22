package ru.family.control.child

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.content.Intent
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import dagger.hilt.android.AndroidEntryPoint
import ru.family.control.child.service.ControlForegroundService
import ru.family.control.core.pairing.PairingState
import ru.family.control.child.location.LocationForegroundService
import ru.family.control.child.location.LocationViewModel
import ru.family.control.child.policy.AppControlForegroundService
import ru.family.control.child.communications.CommunicationForegroundService
import android.net.VpnService
import ru.family.control.child.network.FamilyVpnService
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import ru.family.control.child.device.FamilyDeviceAdminReceiver
import ru.family.control.child.commands.RemoteCommandRepository
import ru.family.control.core.ui.AccentButton
import ru.family.control.core.ui.FamilyColors
import ru.family.control.core.ui.FamilyTheme
import ru.family.control.core.ui.GlassCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var remoteCommandRepository: RemoteCommandRepository
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        startControlService()
        requestLocationPermissions()
        AppControlForegroundService.start(this)
    }

    private val locationPermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            granted[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        ) {
            LocationForegroundService.start(this)
            if (Build.VERSION.SDK_INT >= 29) {
                backgroundLocationPermission.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        }
    }

    private val backgroundLocationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Fine or denied is handled by the service and Android settings. */ }

    private val communicationPermissions = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val required = listOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CONTACTS
        )
        if (required.all { grants[it] == true ||
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }
        ) {
            CommunicationForegroundService.start(this)
        }
    }

    private val vpnPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startVpn()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mainScope.launch { runCatching { remoteCommandRepository.registerFcmToken() } }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startControlService()
            requestLocationPermissions()
            AppControlForegroundService.start(this)
        }

        setContent {
            FamilyTheme {
                val viewModel: PairingViewModel = hiltViewModel()
                val state by viewModel.uiState.collectAsState()
                val locationViewModel: LocationViewModel = hiltViewModel()
                val locationStatus by locationViewModel.status.collectAsState()
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = FamilyColors.Background
                ) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color(0xFF11131B), FamilyColors.Background)
                                )
                            )
                            .padding(horizontal = 20.dp, vertical = 28.dp)
                            .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.Top)
                    ) {
                        Text("FAMILY / SAFETY", color = FamilyColors.AccentMint, style = MaterialTheme.typography.labelMedium)
                        GlassCard {
                            Text(
                                "Телефон под\nродительским контролем",
                                style = MaterialTheme.typography.headlineSmall
                            )
                            Text(
                                "Контроль активен и виден. Здесь можно посмотреть статус и обратиться за помощью.",
                                color = FamilyColors.TextSecondary
                            )
                        }
                        GlassCard {
                            Text("Привязка устройства", style = MaterialTheme.typography.titleMedium)
                            state.payload?.let { payload ->
                                val qr = makeQr(payload.encode(), 560)
                                Image(
                                    qr.asImageBitmap(),
                                    contentDescription = "QR-код привязки",
                                    modifier = Modifier.size(210.dp)
                                )
                                Text("Код ${payload.pairingCode}", color = FamilyColors.Accent)
                            } ?: CircularProgressIndicator(color = FamilyColors.Accent)
                            when (val pairing = state.pairingState) {
                                PairingState.Paired -> Text("Устройство привязано", color = FamilyColors.AccentMint)
                                is PairingState.Error -> Text("Ошибка: ${pairing.message}", color = MaterialTheme.colorScheme.error)
                                else -> Text("Отсканируйте QR-код в приложении родителя", color = FamilyColors.TextSecondary)
                            }
                        }
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        GlassCard {
                            Text("Безопасность", style = MaterialTheme.typography.titleMedium)
                            Text(locationStatus, color = FamilyColors.TextSecondary)
                            AccentButton(
                                "Отправить SOS",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val fine = ContextCompat.checkSelfPermission(
                                        this@MainActivity,
                                        Manifest.permission.ACCESS_FINE_LOCATION
                                    ) == PackageManager.PERMISSION_GRANTED
                                    val coarse = ContextCompat.checkSelfPermission(
                                        this@MainActivity,
                                        Manifest.permission.ACCESS_COARSE_LOCATION
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (fine || coarse) locationViewModel.sendSos()
                                    else requestLocationPermissions()
                                }
                            )
                        }
                        GlassCard {
                            Text("Настройка функций", style = MaterialTheme.typography.titleMedium)
                            SetupButton("Экранное время") {
                                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                            }
                            SetupButton("Оверлей блокировки") {
                                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                            }
                            SetupButton("Блокировка приложений") {
                                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            }
                            SetupButton("Доступ к уведомлениям") {
                                startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
                            }
                            SetupButton("Журнал звонков и SMS") { requestCommunicationPermissions() }
                            SetupButton("Включить DNS-фильтр") { prepareVpn() }
                            SetupButton("Остановить DNS-фильтр") { stopVpn() }
                            SetupButton("Разрешить блокировку экрана") { enableDeviceAdmin() }
                        }
                        if (!BuildConfig.FIREBASE_CONFIGURED) {
                            Text(
                                "Firebase не настроен. Синхронизация появится после добавления google-services.json.",
                                color = FamilyColors.Accent
                            )
                        }
                    }
                }
            }
        }
    }

    private fun requestLocationPermissions() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED ||
            coarse != PackageManager.PERMISSION_GRANTED
        ) {
            locationPermission.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        } else {
            LocationForegroundService.start(this)
            if (Build.VERSION.SDK_INT >= 29) {
                backgroundLocationPermission.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        }
    }

    private fun startControlService() = ControlForegroundService.start(this)

    private fun requestCommunicationPermissions() {
        val needed = arrayOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CONTACTS
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
        if (needed.isNotEmpty()) {
            communicationPermissions.launch(needed)
        } else {
            CommunicationForegroundService.start(this)
        }
    }

    private fun prepareVpn() {
        val permissionIntent = VpnService.prepare(this)
        if (permissionIntent == null) {
            startVpn()
        } else {
            vpnPermission.launch(permissionIntent)
        }
    }

    private fun startVpn() {
        val intent = Intent(this, FamilyVpnService::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopVpn() {
        val intent = Intent(this, FamilyVpnService::class.java)
            .setAction(FamilyVpnService.ACTION_STOP)
        startService(intent)
    }

    private fun enableDeviceAdmin() {
        val component = ComponentName(this, FamilyDeviceAdminReceiver::class.java)
        val intent = Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, component)
            .putExtra(
                android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Разрешить родительскому приложению блокировать экран по явной команде"
            )
        startActivity(intent)
    }

    @Composable
    private fun SetupButton(label: String, onClick: () -> Unit) {
        TextButton(
            onClick = onClick,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(label, modifier = Modifier.fillMaxWidth(), color = FamilyColors.TextPrimary)
        }
    }

    private fun makeQr(text: String, size: Int): Bitmap {
        val matrix = MultiFormatWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
        val pixels = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) {
            pixels[y * size + x] = if (matrix[x, y]) AndroidColor.BLACK else AndroidColor.WHITE
        }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }
}
