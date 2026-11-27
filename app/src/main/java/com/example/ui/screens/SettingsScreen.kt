package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.core.model.AppLanguage
import com.example.core.model.IPv6Mode
import com.example.core.model.ServiceMode
import com.example.core.model.XRAY_CORE_VERSION
import com.example.core.model.XraySettings
import com.example.core.vpn.AutoProfileSelector
import com.example.core.vpn.TunnelStatus
import com.example.core.widget.NekoWidgetManager
import com.example.ui.components.TagPill
import com.example.ui.i18n.LocalAppStrings
import com.example.ui.theme.SignalAmber
import com.example.ui.theme.SignalEmerald
import com.example.ui.viewmodel.NekoUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: NekoUiState,
    onUpdateSettings: ((XraySettings) -> XraySettings) -> Unit,
    onOpenAppManager: () -> Unit,
    modifier: Modifier = Modifier,
    onTriggerAutoSelectScan: () -> Unit = {},
    onNotice: (String) -> Unit = {},
) {
    val s = state.settings
    val strings = LocalAppStrings.current
    val context = LocalContext.current

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            onUpdateSettings { it.copy(trayWidgetEnabled = true) }
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 96.dp),
    ) {
        item {
            Text(strings.settingsTitle, style = MaterialTheme.typography.titleLarge)
        }

        // Interface Language Selector
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Translate, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(strings.languageTitle, style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        text = strings.languageSubtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        AppLanguage.entries.forEach { lang ->
                            FilterChip(
                                selected = s.appLanguage == lang,
                                onClick = { onUpdateSettings { it.copy(appLanguage = lang) } },
                                label = { Text(strings.languageOptionName(lang), maxLines = 1, softWrap = false) },
                                modifier = Modifier.testTag("language_chip_${lang.name}"),
                            )
                        }
                    }
                }
            }
        }

        // Service Mode & Appearance
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(strings.serviceModeTitle, style = MaterialTheme.typography.titleMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        ServiceMode.entries.forEach { mode ->
                            FilterChip(
                                selected = s.serviceMode == mode,
                                onClick = { onUpdateSettings { it.copy(serviceMode = mode) } },
                                label = { Text(strings.serviceModeName(mode), maxLines = 1, softWrap = false) },
                            )
                        }
                    }

                    if (state.engineState.isAlwaysOn || state.engineState.isLockdown) {
                        Text(
                            text = if (state.engineState.isLockdown) {
                                "System Always-On VPN + Lockdown active (TUN mode enforced)"
                            } else {
                                "System Always-On VPN active"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            runCatching {
                                val intent = android.content.Intent(android.provider.Settings.ACTION_VPN_SETTINGS).apply {
                                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            }.onFailure {
                                onNotice("VPN settings unavailable on this device")
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("open_system_vpn_settings_button"),
                    ) {
                        Text("Always-On VPN & Lockdown (System Settings)")
                    }

                    SettingToggle(
                        title = strings.darkThemeTitle,
                        subtitle = strings.darkThemeSubtitle,
                        checked = s.darkTheme,
                        onCheckedChange = { c -> onUpdateSettings { it.copy(darkTheme = c) } },
                    )
                }
            }
        }

        // Real-Time Auto-Select & Fast Failover
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_auto_select_card"),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Bolt, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(strings.autoSelectTitle, style = MaterialTheme.typography.titleMedium)
                    }
                    SettingToggle(
                        title = strings.autoSelectTitle,
                        subtitle = strings.autoSelectSubtitle,
                        checked = s.autoSelectEnabled,
                        onCheckedChange = { enabled -> onUpdateSettings { it.copy(autoSelectEnabled = enabled) } },
                        toggleTestTag = "settings_auto_select_toggle",
                    )
                    if (s.autoSelectEnabled) {
                        val engine = state.engineState
                        val isConnected = engine.status == TunnelStatus.CONNECTED
                        val isBusy = engine.autoSelectChecking || state.isTestingAll
                        val rangeLabel = AutoProfileSelector.formatIntervalRange(s.autoSelectIntervalSec)
                        val statusTint = if (isConnected) SignalEmerald else MaterialTheme.colorScheme.primary

                        Surface(
                            color = statusTint.copy(alpha = 0.09f),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, statusTint.copy(alpha = 0.35f), MaterialTheme.shapes.medium)
                                .testTag("settings_auto_select_status_box"),
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        if (isBusy) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp,
                                                color = statusTint,
                                            )
                                        }
                                        Text(
                                            text = when {
                                                isBusy -> strings.autoSelectCheckingLabel
                                                isConnected && engine.activeProfileName.isNotBlank() ->
                                                    "${strings.statusConnected} · ${engine.activeProfileName}"
                                                else -> strings.autoSelectIdleHint
                                            },
                                            style = MaterialTheme.typography.labelLarge,
                                            color = statusTint,
                                        )
                                    }
                                    if (isConnected && engine.autoSelectCurrentLatencyMs != null) {
                                        val ms = engine.autoSelectCurrentLatencyMs
                                        val pingColor = if (ms < 220) SignalEmerald else SignalAmber
                                        TagPill(
                                            text = "${strings.autoSelectLivePrefix} ${ms}ms",
                                            containerColor = pingColor.copy(alpha = 0.16f),
                                            contentColor = pingColor,
                                        )
                                    }
                                }
                                Text(
                                    text = "${strings.autoSelectEverySuffix} $rangeLabel · ${strings.autoSelectSwitchedCountPrefix}: ${engine.autoSelectSwitchCount}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (engine.autoSelectLastAction.isNotBlank()) {
                                    Text(
                                        text = engine.autoSelectLastAction,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }

                        Text(strings.autoSelectIntervalLabel, style = MaterialTheme.typography.labelLarge)
                        Text(
                            text = strings.autoSelectRandomIntervalHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val intervalPresets = listOf(
                            30 to "~30s (20–40s)",
                            60 to "~1m (40–80s)",
                            180 to "~3m (2–4m)",
                            300 to "~5m (3–7m)",
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            intervalPresets.forEach { (sec, label) ->
                                FilterChip(
                                    selected = s.autoSelectIntervalSec == sec,
                                    onClick = { onUpdateSettings { it.copy(autoSelectIntervalSec = sec) } },
                                    label = { Text(label, maxLines = 1, softWrap = false) },
                                    modifier = Modifier.testTag("auto_select_interval_$sec"),
                                )
                            }
                        }

                        Text(strings.autoSelectThresholdLabel, style = MaterialTheme.typography.labelLarge)
                        val thresholdPresets = listOf(30, 60, 120)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            thresholdPresets.forEach { ms ->
                                FilterChip(
                                    selected = s.autoSelectSwitchThresholdMs == ms,
                                    onClick = { onUpdateSettings { it.copy(autoSelectSwitchThresholdMs = ms) } },
                                    label = { Text("$ms ms", maxLines = 1, softWrap = false) },
                                    modifier = Modifier.testTag("auto_select_threshold_$ms"),
                                )
                            }
                        }

                        SettingToggle(
                            title = strings.autoSelectFailoverTitle,
                            subtitle = strings.autoSelectFailoverSubtitle,
                            checked = s.autoSelectFailoverEnabled,
                            onCheckedChange = { c -> onUpdateSettings { it.copy(autoSelectFailoverEnabled = c) } },
                            toggleTestTag = "settings_auto_select_failover_toggle",
                        )
                        SettingToggle(
                            title = strings.autoSelectCurrentGroupTitle,
                            subtitle = strings.autoSelectCurrentGroupSubtitle,
                            checked = s.autoSelectScopeCurrentGroup,
                            onCheckedChange = { c -> onUpdateSettings { it.copy(autoSelectScopeCurrentGroup = c) } },
                            toggleTestTag = "settings_auto_select_group_toggle",
                        )
                        FilledTonalButton(
                            onClick = onTriggerAutoSelectScan,
                            enabled = !state.engineState.autoSelectChecking && !state.isTestingAll && state.profiles.isNotEmpty(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_auto_select_scan_now"),
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (state.engineState.autoSelectChecking || state.isTestingAll) {
                                    strings.autoSelectCheckingLabel
                                } else {
                                    strings.autoSelectScanNow
                                }
                            )
                        }
                    }
                }
            }
        }

        // Per-App Proxy
        item {
            Card(
                onClick = onOpenAppManager,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_open_app_manager"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Apps, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(strings.perAppSettingsTitle, style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "${strings.perAppModeName(s.perAppMode)} · ${s.perAppPackages.size}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                }
            }
        }

        // Home Screen Widgets & Quick Tray Widget
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Widgets, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(strings.widgetsSectionTitle, style = MaterialTheme.typography.titleMedium)
                    }

                    SettingToggle(
                        title = strings.trayWidgetTitle,
                        subtitle = strings.trayWidgetSubtitle,
                        checked = s.trayWidgetEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                val hasPerm = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS,
                                ) == PackageManager.PERMISSION_GRANTED
                                if (!hasPerm) {
                                    notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    onUpdateSettings { it.copy(trayWidgetEnabled = true) }
                                }
                            } else {
                                onUpdateSettings { it.copy(trayWidgetEnabled = enabled) }
                            }
                        },
                        toggleTestTag = "tray_widget_toggle",
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilledTonalButton(
                            onClick = {
                                val ok = NekoWidgetManager.requestPinStatusWidget(context)
                                onNotice(if (ok) strings.pinWidgetSentNotice else strings.pinWidgetUnsupportedNotice)
                            },
                            modifier = Modifier.testTag("pin_status_widget_btn"),
                        ) {
                            Text(strings.pinStatusWidgetBtn)
                        }
                        OutlinedButton(
                            onClick = {
                                val ok = NekoWidgetManager.requestPinCompactWidget(context)
                                onNotice(if (ok) strings.pinWidgetSentNotice else strings.pinWidgetUnsupportedNotice)
                            },
                            modifier = Modifier.testTag("pin_compact_widget_btn"),
                        ) {
                            Text(strings.pinCompactWidgetBtn)
                        }
                        OutlinedButton(
                            onClick = {
                                val ok = NekoWidgetManager.requestPinMiniWidget(context)
                                onNotice(if (ok) strings.pinWidgetSentNotice else strings.pinWidgetUnsupportedNotice)
                            },
                            modifier = Modifier.testTag("pin_mini_widget_btn"),
                        ) {
                            Text(strings.pinMiniWidgetBtn)
                        }
                    }

                    Text(
                        text = strings.quickSettingsTileHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Inbound Ports & TUN
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(strings.inboundsTunTitle, style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = s.socksPort.toString(),
                            onValueChange = { v -> v.toIntOrNull()?.let { p -> onUpdateSettings { it.copy(socksPort = p) } } },
                            label = { Text(strings.socks5Port) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = s.httpPort.toString(),
                            onValueChange = { v -> v.toIntOrNull()?.let { p -> onUpdateSettings { it.copy(httpPort = p) } } },
                            label = { Text(strings.httpPort) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = s.mtu.toString(),
                            onValueChange = { v -> v.toIntOrNull()?.let { m -> onUpdateSettings { it.copy(mtu = m) } } },
                            label = { Text("MTU") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Text(strings.ipv6StrategyTitle, style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        IPv6Mode.entries.forEach { mode ->
                            FilterChip(
                                selected = s.ipv6Mode == mode,
                                onClick = { onUpdateSettings { it.copy(ipv6Mode = mode) } },
                                label = { Text(strings.ipv6ModeName(mode), maxLines = 1, softWrap = false) },
                            )
                        }
                    }
                }
            }
        }

        // DNS & Sniffing
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(strings.dnsSniffingTitle, style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = s.remoteDns,
                        onValueChange = { v -> onUpdateSettings { it.copy(remoteDns = v) } },
                        label = { Text(strings.remoteDnsLabel) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("remote_dns_input"),
                    )
                    SettingToggle(
                        title = strings.directDnsEnabledTitle,
                        subtitle = strings.directDnsEnabledSubtitle,
                        checked = s.directDnsEnabled,
                        onCheckedChange = { c -> onUpdateSettings { it.copy(directDnsEnabled = c) } },
                        toggleTestTag = "direct_dns_enabled_toggle",
                    )
                    if (s.directDnsEnabled) {
                        OutlinedTextField(
                            value = s.directDns,
                            onValueChange = { v -> onUpdateSettings { it.copy(directDns = v) } },
                            label = { Text(strings.directDnsLabel) },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("direct_dns_input"),
                        )
                        val directPresets = listOf(
                            "8.8.8.8" to "Google (8.8.8.8)",
                            "77.88.8.8" to "Yandex (77.88.8.8)",
                            "1.1.1.1" to "Cloudflare (1.1.1.1)",
                            "9.9.9.9" to "Quad9 (9.9.9.9)",
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            directPresets.forEach { (presetValue, presetLabel) ->
                                FilterChip(
                                    selected = s.directDns.trim() == presetValue,
                                    onClick = { onUpdateSettings { it.copy(directDns = presetValue) } },
                                    label = { Text(presetLabel, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                        SettingToggle(
                            title = strings.protectDirectDnsTitle,
                            subtitle = strings.protectDirectDnsSubtitle,
                            checked = s.protectDirectDns,
                            onCheckedChange = { c -> onUpdateSettings { it.copy(protectDirectDns = c) } },
                            toggleTestTag = "protect_direct_dns_toggle",
                        )
                    }
                    SettingToggle(
                        title = strings.bypassLanTitle,
                        subtitle = strings.bypassLanSubtitle,
                        checked = s.bypassLan,
                        onCheckedChange = { c -> onUpdateSettings { it.copy(bypassLan = c) } },
                    )
                    SettingToggle(
                        title = strings.sniffingTitle,
                        subtitle = strings.sniffingSubtitle,
                        checked = s.sniffingEnabled,
                        onCheckedChange = { c -> onUpdateSettings { it.copy(sniffingEnabled = c) } },
                    )
                    SettingToggle(
                        title = strings.routeOnlyTitle,
                        subtitle = strings.routeOnlySubtitle,
                        checked = s.routeOnly,
                        onCheckedChange = { c -> onUpdateSettings { it.copy(routeOnly = c) } },
                    )
                }
            }
        }

        // Anti-DPI TLS Fragment & Security
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(strings.fragmentSectionTitle, style = MaterialTheme.typography.titleMedium)
                    SettingToggle(
                        title = strings.enableFragmentTitle,
                        subtitle = strings.enableFragmentSubtitle,
                        checked = s.fragmentEnabled,
                        onCheckedChange = { c -> onUpdateSettings { it.copy(fragmentEnabled = c) } },
                    )
                    if (s.fragmentEnabled) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedTextField(
                                value = s.fragmentLength,
                                onValueChange = { v -> onUpdateSettings { it.copy(fragmentLength = v) } },
                                label = { Text(strings.lengthLabel) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = s.fragmentInterval,
                                onValueChange = { v -> onUpdateSettings { it.copy(fragmentInterval = v) } },
                                label = { Text(strings.intervalLabel) },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    SettingToggle(
                        title = strings.allowInsecureGlobalTitle,
                        subtitle = strings.allowInsecureGlobalSubtitle,
                        checked = s.globalAllowInsecure,
                        onCheckedChange = { c -> onUpdateSettings { it.copy(globalAllowInsecure = c) } },
                    )
                }
            }
        }

        // About Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_launcher_lain),
                        contentDescription = "NekoXray icon",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape),
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("NekoXray · Xray-core $XRAY_CORE_VERSION", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = strings.aboutDesc,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "License: MIT OR LGPL-3.0-or-later · AndroidLibXrayLite (LGPL-3.0) · Xray-core (MPL-2.0)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    toggleTestTag: String? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = if (toggleTestTag != null) Modifier.testTag(toggleTestTag) else Modifier,
        )
    }
}
