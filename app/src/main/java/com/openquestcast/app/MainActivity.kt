package com.openquestcast.app

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.openquestcast.app.casting.*
import com.openquestcast.app.ui.CaptureProfile
import com.openquestcast.app.ui.CastScreen
import com.openquestcast.app.ui.OpenQuestCastTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private lateinit var discoveryManager: DeviceDiscoveryManager
    private var captureService: ScreenCaptureService? = null
    private var pendingTarget: CastTarget? = null
    private var activeSender: CastSender? = null
    private var activeTargetState = mutableStateOf<CastTarget?>(null)
    private var statusMessageState = mutableStateOf("Select a screen to start casting")
    private var selectedProfileState = mutableStateOf(CaptureProfile.HD_30)
    private var pinPromptTargetState = mutableStateOf<CastTarget?>(null)
    private var pinDeferred: CompletableDeferred<String?>? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as ScreenCaptureService.LocalBinder
            captureService = binder.getService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            captureService = null
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Launch MediaProjection regardless of whether audio permission was granted
        launchMediaProjectionPrompt()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            captureService?.storePermissionResult(result.resultCode, result.data!!)
            val target = pendingTarget ?: return@registerForActivityResult
            startCastSession(target, result.data!!)
        } else {
            activeTargetState.value = null
            statusMessageState.value = "Screen capture permission denied"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        discoveryManager = DeviceDiscoveryManager(this)
        discoveryManager.startDiscovery()

        val serviceIntent = Intent(this, ScreenCaptureService::class.java)
        startForegroundService(serviceIntent)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        setContent {
            OpenQuestCastTheme {
                val targets by discoveryManager.targets.collectAsState()
                val activeTarget by activeTargetState
                val statusMsg by statusMessageState
                val pinTarget by pinPromptTargetState
                var pinInput by remember(pinTarget) { mutableStateOf("") }
                val scope = rememberCoroutineScope()
                val questIp = remember { discoveryManager.getLocalIpAddress() ?: "unknown" }

                if (pinTarget != null) {
                    AlertDialog(
                        onDismissRequest = {
                            pinDeferred?.complete(null)
                            pinDeferred = null
                            pinPromptTargetState.value = null
                        },
                        title = { Text("Enter TV Code") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Enter the 4-digit AirPlay/Roku PIN shown on ${pinTarget?.name}:")
                                OutlinedTextField(
                                    value = pinInput,
                                    onValueChange = { if (it.length <= 4) pinInput = it.filter(Char::isDigit) },
                                    singleLine = true,
                                    label = { Text("4-digit PIN") },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)
                                )
                            }
                        },
                        confirmButton = {
                            Button(
                                enabled = pinInput.length == 4,
                                onClick = {
                                    pinDeferred?.complete(pinInput)
                                    pinDeferred = null
                                    pinPromptTargetState.value = null
                                }
                            ) {
                                Text("Pair & Cast")
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                pinDeferred?.complete(null)
                                pinDeferred = null
                                pinPromptTargetState.value = null
                            }) {
                                Text("Cancel")
                            }
                        }
                    )
                }

                CastScreen(
                    questIp = questIp,
                    targets = targets,
                    activeTarget = activeTarget,
                    statusMessage = statusMsg,
                    selectedProfile = selectedProfileState.value,
                    onProfileChange = { selectedProfileState.value = it },
                    onRefresh = { discoveryManager.refresh() },
                    onCastClick = { target ->
                        scope.launch {
                            activeSender?.stop()
                            captureService?.releaseMediaProjection()
                            pendingTarget = target
                            requestCastWithAudioPermission()
                        }
                    },
                    onStopClick = {
                        scope.launch {
                            activeSender?.stop()
                            captureService?.releaseMediaProjection()
                            activeSender = null
                            activeTargetState.value = null
                            statusMessageState.value = "Casting stopped"
                        }
                    },
                    onManualConnect = { name, host, port, protocol ->
                        val manualTarget = CastTarget(
                            id = "manual-$protocol-$host-$port",
                            name = name,
                            host = host,
                            port = port,
                            protocol = protocol
                        )
                        scope.launch {
                            activeSender?.stop()
                            captureService?.releaseMediaProjection()
                            pendingTarget = manualTarget
                            requestCastWithAudioPermission()
                        }
                    }
                )
            }
        }
    }

    private fun requestCastWithAudioPermission() {
        val hasAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasAudio) {
            launchMediaProjectionPrompt()
        } else {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun launchMediaProjectionPrompt() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mgr.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mgr.createScreenCaptureIntent()
        }
        projectionLauncher.launch(captureIntent)
    }

    private suspend fun promptForPin(target: CastTarget): String? {
        return withContext(Dispatchers.Main) {
            val deferred = CompletableDeferred<String?>()
            pinDeferred = deferred
            pinPromptTargetState.value = target
            statusMessageState.value = "Enter the 4-digit code shown on ${target.name}"
            deferred.await()
        }
    }

    private fun startCastSession(target: CastTarget, permissionData: Intent) {
        val sender: CastSender = when (target.protocol) {
            CastProtocol.WEBRTC -> WebRtcSender(this, permissionData)
            CastProtocol.CHROMECAST -> ChromecastSender { discoveryManager.getLocalIpAddress() }
            CastProtocol.ROKU -> RokuDlnaSender(
                this,
                CastProtocol.ROKU,
                { discoveryManager.getLocalIpAddress() },
                { promptForPin(it) }
            )
            CastProtocol.DLNA -> RokuDlnaSender(
                this,
                CastProtocol.DLNA,
                { discoveryManager.getLocalIpAddress() },
                { promptForPin(it) }
            )
            CastProtocol.AIRPLAY -> AirPlaySender(
                this,
                { discoveryManager.getLocalIpAddress() },
                { promptForPin(it) }
            )
        }
        activeSender = sender
        activeTargetState.value = target
        val questIp = discoveryManager.getLocalIpAddress() ?: target.host

        val metrics = resources.displayMetrics
        val profile = selectedProfileState.value
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            try {
                // WebRtcSender uses ScreenCapturerAndroid with permissionData directly;
                // other senders use MediaProjection via HttpMjpegServer / HttpHlsServer.
                val projection = if (target.protocol == CastProtocol.WEBRTC) {
                    null
                } else {
                    captureService?.obtainMediaProjection()
                }
                if (target.protocol == CastProtocol.WEBRTC || projection != null) {
                    statusMessageState.value = "Connecting to ${target.name}..."
                    sender.start(target, projection, profile.width, profile.height, metrics.densityDpi)
                    statusMessageState.value = when (target.protocol) {
                        CastProtocol.WEBRTC -> "Live! Open http://$questIp:${target.port} in your Mac browser"
                        CastProtocol.ROKU, CastProtocol.AIRPLAY -> "Mirroring live to ${target.name} (${profile.label} AirPlay 2)"
                        CastProtocol.DLNA -> "Casting to ${target.name} (stream: http://$questIp:8081/stream.mjpeg)"
                        CastProtocol.CHROMECAST -> "Casting to ${target.name}"
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("OpenQuestCast", "Cast failed for ${target.name}", e)
                statusMessageState.value = "Cast failed: ${e.message}"
                activeTargetState.value = null
            }
        }
    }

    override fun onDestroy() {
        discoveryManager.stopDiscovery()
        unbindService(serviceConnection)
        super.onDestroy()
    }
}
