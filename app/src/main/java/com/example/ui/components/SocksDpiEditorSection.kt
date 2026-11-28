package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.core.model.ProxyProfile
import com.example.core.model.SocksDpiDesync
import com.example.core.model.SocksDpiPresets
import com.example.core.network.NetworkTester
import com.example.core.network.Socks5ProbeResult
import com.example.core.vpn.SocksDpiConfig
import com.example.ui.i18n.AppStrings
import com.example.ui.i18n.LocalAppStrings
import com.example.ui.theme.SignalCrimson
import com.example.ui.theme.SignalEmerald
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SocksDpiEditorSection(
    profile: ProxyProfile,
    onProfileChange: (ProxyProfile) -> Unit,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(profile.dpiBypassEnabled) }
    var isTesting by remember { mutableStateOf(false) }
    var probeResult by remember { mutableStateOf<Socks5ProbeResult?>(null) }

    val normalizedPreset = SocksDpiPresets.normalize(profile.dpiPreset)

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("socks_dpi_section_card"),
        colors = CardDefaults.cardColors(
            containerColor = if (profile.dpiBypassEnabled) {
                MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
            },
        ),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .testTag("socks_dpi_section_header"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.Shield,
                    contentDescription = strings.socksDpiSectionTitle,
                    tint = if (profile.dpiBypassEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.socksDpiSectionTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (profile.dpiBypassEnabled) {
                        Text(
                            text = "${strings.socksDpiBadge} · ${presetLabel(normalizedPreset, strings)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) strings.close else strings.edit,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = strings.socksDpiEnableTitle,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = strings.socksDpiLocalOnlyHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = profile.dpiBypassEnabled,
                            onCheckedChange = { enabled ->
                                val next = if (enabled && profile.dpiPreset.isBlank()) {
                                    profile.applySocksDpiPreset(SocksDpiPresets.LIGHT).copy(dpiBypassEnabled = true)
                                } else {
                                    profile.copy(dpiBypassEnabled = enabled)
                                }
                                onProfileChange(next)
                            },
                            modifier = Modifier.testTag("socks_dpi_enable_switch"),
                        )
                    }

                    AnimatedVisibility(visible = profile.dpiBypassEnabled) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = strings.socksDpiPresetLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                SocksDpiPresets.all.forEach { preset ->
                                    FilterChip(
                                        selected = normalizedPreset == preset,
                                        onClick = {
                                            onProfileChange(profile.applySocksDpiPreset(preset))
                                        },
                                        label = { Text(presetLabel(preset, strings)) },
                                        modifier = Modifier.testTag("socks_dpi_preset_$preset"),
                                    )
                                }
                            }

                            AnimatedVisibility(visible = normalizedPreset == SocksDpiPresets.CUSTOM) {
                                CustomSocksDpiFields(
                                    profile = profile,
                                    strings = strings,
                                    onProfileChange = onProfileChange,
                                )
                            }
                        }
                    }

                    // Quick SOCKS5 + DPI reachability & auth check
                    OutlinedButton(
                        onClick = {
                            isTesting = true
                            probeResult = null
                            scope.launch {
                                val dpiCfg = if (profile.dpiBypassEnabled) {
                                    SocksDpiConfig.fromProfile(profile)
                                } else {
                                    null
                                }
                                probeResult = NetworkTester.probeSocks5Proxy(
                                    host = profile.serverAddress,
                                    port = profile.serverPort,
                                    username = profile.username,
                                    password = profile.password,
                                    dpiConfig = dpiCfg,
                                )
                                isTesting = false
                            }
                        },
                        enabled = !isTesting && profile.serverAddress.isNotBlank() && profile.serverPort in 1..65535,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("socks_dpi_test_button"),
                    ) {
                        if (isTesting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(strings.socksDpiTestingLabel)
                        } else {
                            Icon(
                                imageVector = Icons.Filled.Speed,
                                contentDescription = strings.socksDpiTestBtn,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(strings.socksDpiTestBtn)
                        }
                    }

                    probeResult?.let { res ->
                        val ok = res.reachable && res.authOk && (res.ipv4Exit || res.ipv6Exit)
                        val accent = if (ok) SignalEmerald else SignalCrimson
                        Surface(
                            color = accent.copy(alpha = 0.14f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("socks_dpi_test_result"),
                        ) {
                            val latencySuffix = res.latencyMs?.let { " · ${it}ms" }.orEmpty()
                            Text(
                                text = "${res.summaryLabel()}$latencySuffix",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = accent,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CustomSocksDpiFields(
    profile: ProxyProfile,
    strings: AppStrings,
    onProfileChange: (ProxyProfile) -> Unit,
) {
    var delayText by remember(profile.id, profile.dpiPreset) {
        mutableStateOf(profile.splitDelayMs.toString())
    }
    var chunkText by remember(profile.id, profile.dpiPreset) {
        mutableStateOf(profile.sniChunkSize.toString())
    }
    var ttlText by remember(profile.id, profile.dpiPreset) {
        mutableStateOf(profile.desyncTtl.toString())
    }
    var desyncMenuExpanded by remember { mutableStateOf(false) }

    val normalizedDesync = SocksDpiDesync.normalize(profile.desyncMethod)

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Split SOCKS5 handshake toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(strings.socksDpiSplitHandshakeTitle, style = MaterialTheme.typography.bodyMedium)
                Text(
                    strings.socksDpiSplitHandshakeSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = profile.splitHandshake,
                onCheckedChange = { onProfileChange(profile.copy(splitHandshake = it)) },
                modifier = Modifier.testTag("socks_dpi_split_handshake_switch"),
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = profile.handshakeSplitPos,
                onValueChange = { raw ->
                    val filtered = raw.filter { it.isDigit() || it == ',' || it == ' ' }
                    onProfileChange(profile.copy(handshakeSplitPos = filtered))
                },
                label = { Text(strings.socksDpiHandshakePosLabel) },
                singleLine = true,
                enabled = profile.splitHandshake,
                modifier = Modifier
                    .weight(1f)
                    .testTag("socks_dpi_handshake_pos_input"),
            )
            OutlinedTextField(
                value = delayText,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(2)
                    delayText = digits
                    val parsed = digits.toIntOrNull()?.coerceIn(0, 50) ?: 0
                    onProfileChange(profile.copy(splitDelayMs = parsed))
                },
                label = { Text(strings.socksDpiSplitDelayLabel) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = delayText.toIntOrNull()?.let { it !in 0..50 } ?: false,
                modifier = Modifier
                    .weight(1f)
                    .testTag("socks_dpi_delay_input"),
            )
        }

        // Split inner TLS SNI toggle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(strings.socksDpiSplitSniTitle, style = MaterialTheme.typography.bodyMedium)
                Text(
                    strings.socksDpiSplitSniSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = profile.splitInnerSni,
                onCheckedChange = { onProfileChange(profile.copy(splitInnerSni = it)) },
                modifier = Modifier.testTag("socks_dpi_split_sni_switch"),
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = chunkText,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(2)
                    chunkText = digits
                    digits.toIntOrNull()?.let { v ->
                        onProfileChange(profile.copy(sniChunkSize = v.coerceIn(1, 32)))
                    }
                },
                label = { Text(strings.socksDpiSniChunkLabel) },
                singleLine = true,
                enabled = profile.splitInnerSni,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = chunkText.toIntOrNull()?.let { it !in 1..32 } ?: false,
                modifier = Modifier
                    .weight(1f)
                    .testTag("socks_dpi_sni_chunk_input"),
            )

            ExposedDropdownMenuBox(
                expanded = desyncMenuExpanded,
                onExpandedChange = { desyncMenuExpanded = it },
                modifier = Modifier.weight(1f),
            ) {
                OutlinedTextField(
                    value = desyncLabel(normalizedDesync, strings),
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(strings.socksDpiDesyncMethodLabel) },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = desyncMenuExpanded) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        .testTag("socks_dpi_desync_dropdown"),
                )
                ExposedDropdownMenu(
                    expanded = desyncMenuExpanded,
                    onDismissRequest = { desyncMenuExpanded = false },
                ) {
                    SocksDpiDesync.all.forEach { method ->
                        DropdownMenuItem(
                            text = { Text(desyncLabel(method, strings)) },
                            onClick = {
                                val nextTtl = if (method == SocksDpiDesync.LOW_TTL && profile.desyncTtl == 0) {
                                    5
                                } else {
                                    profile.desyncTtl
                                }
                                ttlText = nextTtl.toString()
                                onProfileChange(
                                    profile.copy(
                                        desyncMethod = method,
                                        desyncTtl = nextTtl,
                                    ),
                                )
                                desyncMenuExpanded = false
                            },
                        )
                    }
                }
            }
        }

        AnimatedVisibility(visible = normalizedDesync == SocksDpiDesync.LOW_TTL) {
            OutlinedTextField(
                value = ttlText,
                onValueChange = { raw ->
                    val digits = raw.filter { it.isDigit() }.take(2)
                    ttlText = digits
                    val parsed = digits.toIntOrNull()?.coerceIn(0, 64) ?: 0
                    onProfileChange(profile.copy(desyncTtl = parsed))
                },
                label = { Text(strings.socksDpiTtlLabel) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                isError = ttlText.toIntOrNull()?.let { it !in 0..64 } ?: false,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("socks_dpi_ttl_input"),
            )
        }
    }
}

private fun presetLabel(preset: String, strings: AppStrings): String = when (preset) {
    SocksDpiPresets.LIGHT -> strings.socksDpiPresetLight
    SocksDpiPresets.SNI_SPLIT -> strings.socksDpiPresetSniSplit
    SocksDpiPresets.OOB -> strings.socksDpiPresetOob
    SocksDpiPresets.LOW_TTL -> strings.socksDpiPresetLowTtl
    else -> strings.socksDpiPresetCustom
}

private fun desyncLabel(method: String, strings: AppStrings): String = when (method) {
    SocksDpiDesync.OOB -> strings.socksDpiDesyncOob
    SocksDpiDesync.LOW_TTL -> strings.socksDpiDesyncLowTtl
    else -> strings.socksDpiDesyncSplit
}
