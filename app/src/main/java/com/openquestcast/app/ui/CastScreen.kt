package com.openquestcast.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openquestcast.app.casting.CastProtocol
import com.openquestcast.app.casting.CastTarget

enum class CaptureProfile(val label: String, val width: Int, val height: Int, val fps: Int) {
    HD_30("720p 30fps", 1280, 720, 30),
    FHD_30("1080p 30fps", 1920, 1080, 30),
    FHD_60("1080p 60fps", 1920, 1080, 60)
}

@Composable
fun CastScreen(
    questIp: String,
    targets: List<CastTarget>,
    activeTarget: CastTarget?,
    statusMessage: String,
    selectedProfile: CaptureProfile,
    onProfileChange: (CaptureProfile) -> Unit,
    onRefresh: () -> Unit,
    onCastClick: (CastTarget) -> Unit,
    onStopClick: () -> Unit,
    onManualConnect: (name: String, host: String, port: Int, protocol: CastProtocol) -> Unit
) {
    var selectedFilter by remember { mutableStateOf<CastProtocol?>(null) }
    var showManualDialog by remember { mutableStateOf(false) }
    var showQualityMenu by remember { mutableStateOf(false) }

    val filteredTargets = remember(targets, selectedFilter) {
        if (selectedFilter == null) targets else targets.filter { it.protocol == selectedFilter }
    }

    if (showManualDialog) {
        ManualConnectDialog(
            onDismiss = { showManualDialog = false },
            onConnect = { name, host, port, protocol ->
                showManualDialog = false
                onManualConnect(name, host, port, protocol)
            }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(BgDeep, Color(0xFF0E1526), BgDeep)
                )
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) {
            // Compact single-row top toolbar (keeps ~82% of vertical space free for the device picker)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "OpenQuestCast",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                        maxLines = 1
                    )
                    // Inline live status pill
                    Surface(
                        color = if (activeTarget != null) StatusLive.copy(alpha = 0.16f) else BgCard,
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(
                            1.dp,
                            if (activeTarget != null) StatusLive.copy(alpha = 0.5f) else BorderSubtle
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(if (activeTarget != null) StatusLive else AccentCyan)
                            )
                            Text(
                                text = if (activeTarget != null) statusMessage else "$questIp • ${targets.size} found",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (activeTarget != null) StatusLive else TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (activeTarget != null) {
                        Button(
                            onClick = onStopClick,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = StatusError,
                                contentColor = Color.White
                            ),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("Stop Casting", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }

                    // Compact Quality dropdown button
                    Box {
                        OutlinedButton(
                            onClick = { showQualityMenu = true },
                            border = BorderStroke(1.dp, AccentIndigo.copy(alpha = 0.5f)),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = selectedProfile.label,
                                color = AccentIndigo,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp
                            )
                        }
                        DropdownMenu(
                            expanded = showQualityMenu,
                            onDismissRequest = { showQualityMenu = false },
                            containerColor = BgCardElevated
                        ) {
                            CaptureProfile.entries.forEach { profile ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = profile.label,
                                            color = if (profile == selectedProfile) AccentCyan else TextPrimary,
                                            fontWeight = if (profile == selectedProfile) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    onClick = {
                                        onProfileChange(profile)
                                        showQualityMenu = false
                                    }
                                )
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = { showManualDialog = true },
                        border = BorderStroke(1.dp, BorderSubtle),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text("+ IP", color = TextPrimary, fontSize = 12.sp)
                    }

                    Button(
                        onClick = onRefresh,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = BgCardElevated,
                            contentColor = AccentCyan
                        ),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Refresh", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Slim single-row protocol filter strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = selectedFilter == null,
                    onClick = { selectedFilter = null },
                    label = { Text("All (${targets.size})", fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = AccentCyan.copy(alpha = 0.2f),
                        selectedLabelColor = AccentCyan
                    )
                )
                CastProtocol.entries.forEach { protocol ->
                    val count = targets.count { it.protocol == protocol }
                    FilterChip(
                        selected = selectedFilter == protocol,
                        onClick = {
                            selectedFilter = if (selectedFilter == protocol) null else protocol
                        },
                        label = { Text("${protocolLabel(protocol)} ($count)", fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = protocolColor(protocol).copy(alpha = 0.2f),
                            selectedLabelColor = protocolColor(protocol)
                        )
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Main Hero Device Picker Panel — occupies the vast majority of the VR screen
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                color = BgCard.copy(alpha = 0.55f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, BorderSubtle)
            ) {
                if (filteredTargets.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Searching for TVs & Screens...",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = TextPrimary
                            )
                            Text(
                                text = "Make sure your TV is on the same Wi-Fi network, or click + IP to connect directly.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextSecondary
                            )
                        }
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 300.dp),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(filteredTargets, key = { it.id }) { target ->
                            val isActive = activeTarget?.id == target.id
                            DeviceCard(
                                target = target,
                                isActive = isActive,
                                onClick = {
                                    if (isActive) onStopClick() else onCastClick(target)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceCard(
    target: CastTarget,
    isActive: Boolean,
    onClick: () -> Unit
) {
    val badgeColor = protocolColor(target.protocol)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
        color = if (isActive) BgCardElevated else BgCard,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            width = if (isActive) 2.dp else 1.dp,
            color = if (isActive) StatusLive else BorderSubtle
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = target.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (isActive) {
                        Surface(
                            color = StatusLive.copy(alpha = 0.22f),
                            shape = RoundedCornerShape(5.dp)
                        ) {
                            Text(
                                text = "LIVE",
                                color = StatusLive,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        color = badgeColor.copy(alpha = 0.18f),
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = protocolLabel(target.protocol),
                            color = badgeColor,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    Text(
                        text = "${target.host}:${target.port}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Button(
                onClick = onClick,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isActive) StatusError else AccentCyan,
                    contentColor = if (isActive) Color.White else Color(0xFF04131E)
                ),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
            ) {
                Text(
                    text = if (isActive) "Stop" else "Cast",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }
        }
    }
}

@Composable
private fun ManualConnectDialog(
    onDismiss: () -> Unit,
    onConnect: (name: String, host: String, port: Int, protocol: CastProtocol) -> Unit
) {
    var name by remember { mutableStateOf("My TV") }
    var host by remember { mutableStateOf("") }
    var portText by remember { mutableStateOf("7000") }
    var selectedProtocol by remember { mutableStateOf(CastProtocol.AIRPLAY) }

    val defaultPortFor = { p: CastProtocol ->
        when (p) {
            CastProtocol.AIRPLAY -> "7000"
            CastProtocol.CHROMECAST -> "8009"
            CastProtocol.ROKU -> "8060"
            CastProtocol.DLNA -> "1900"
            CastProtocol.WEBRTC -> "8080"
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BgCard,
        title = { Text("Connect to TV by IP", color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Device Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it.trim() },
                    label = { Text("TV IP Address (e.g. 192.168.1.34)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit) },
                    label = { Text("Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Protocol", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        CastProtocol.AIRPLAY,
                        CastProtocol.CHROMECAST,
                        CastProtocol.ROKU,
                        CastProtocol.DLNA
                    ).forEach { proto ->
                        FilterChip(
                            selected = selectedProtocol == proto,
                            onClick = {
                                selectedProtocol = proto
                                portText = defaultPortFor(proto)
                            },
                            label = { Text(protocolLabel(proto)) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            val port = portText.toIntOrNull()
            Button(
                enabled = host.isNotBlank() && port != null && port in 1..65535,
                onClick = {
                    onConnect(
                        name.ifBlank { host },
                        host,
                        port ?: 7000,
                        selectedProtocol
                    )
                }
            ) {
                Text("Cast")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

private fun protocolLabel(protocol: CastProtocol): String = when (protocol) {
    CastProtocol.CHROMECAST -> "Chromecast"
    CastProtocol.AIRPLAY -> "AirPlay"
    CastProtocol.ROKU -> "Roku"
    CastProtocol.DLNA -> "DLNA"
    CastProtocol.WEBRTC -> "Browser"
}

private fun protocolColor(protocol: CastProtocol): Color = when (protocol) {
    CastProtocol.CHROMECAST -> Color(0xFF60A5FA)
    CastProtocol.AIRPLAY -> Color(0xFFA78BFA)
    CastProtocol.ROKU -> Color(0xFFC084FC)
    CastProtocol.DLNA -> Color(0xFF34D399)
    CastProtocol.WEBRTC -> Color(0xFF38BDF8)
}
