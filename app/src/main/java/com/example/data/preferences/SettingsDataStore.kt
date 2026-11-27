package com.example.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.model.AppLanguage
import com.example.core.model.IPv6Mode
import com.example.core.model.PerAppProxyMode
import com.example.core.model.ServiceMode
import com.example.core.model.XraySettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.nekoDataStore: DataStore<Preferences> by preferencesDataStore(name = "nekoxray_settings")

class SettingsDataStore(private val context: Context) {

    private object Keys {
        val SERVICE_MODE = stringPreferencesKey("service_mode")
        val SOCKS_PORT = intPreferencesKey("socks_port")
        val HTTP_PORT = intPreferencesKey("http_port")
        val MTU = intPreferencesKey("mtu")
        val IPV6_MODE = stringPreferencesKey("ipv6_mode")
        val REMOTE_DNS = stringPreferencesKey("remote_dns")
        val DIRECT_DNS = stringPreferencesKey("direct_dns")
        val DIRECT_DNS_ENABLED = booleanPreferencesKey("direct_dns_enabled")
        val PROTECT_DIRECT_DNS = booleanPreferencesKey("protect_direct_dns")
        val BYPASS_LAN = booleanPreferencesKey("bypass_lan")
        val SNIFFING_ENABLED = booleanPreferencesKey("sniffing_enabled")
        val ROUTE_ONLY = booleanPreferencesKey("route_only")
        val DOMAIN_STRATEGY = stringPreferencesKey("domain_strategy")
        val FRAGMENT_ENABLED = booleanPreferencesKey("fragment_enabled")
        val FRAGMENT_PACKETS = stringPreferencesKey("fragment_packets")
        val FRAGMENT_LENGTH = stringPreferencesKey("fragment_length")
        val FRAGMENT_INTERVAL = stringPreferencesKey("fragment_interval")
        val GLOBAL_ALLOW_INSECURE = booleanPreferencesKey("global_allow_insecure")
        val LOG_LEVEL = stringPreferencesKey("log_level")
        val DARK_THEME = booleanPreferencesKey("dark_theme")
        val APP_LANGUAGE = stringPreferencesKey("app_language")
        val TRAY_WIDGET_ENABLED = booleanPreferencesKey("tray_widget_enabled")
        val PER_APP_MODE = stringPreferencesKey("per_app_mode")
        val PER_APP_PACKAGES = stringSetPreferencesKey("per_app_packages")
        val SELECTED_PROFILE_ID = longPreferencesKey("selected_profile_id")
        val SELECTED_GROUP_ID = longPreferencesKey("selected_group_id")
        val AUTO_SELECT_ENABLED = booleanPreferencesKey("auto_select_enabled")
        val AUTO_SELECT_INTERVAL_SEC = intPreferencesKey("auto_select_interval_sec")
        val AUTO_SELECT_SWITCH_THRESHOLD_MS = intPreferencesKey("auto_select_switch_threshold_ms")
        val AUTO_SELECT_FAILOVER_ENABLED = booleanPreferencesKey("auto_select_failover_enabled")
        val AUTO_SELECT_SCOPE_CURRENT_GROUP = booleanPreferencesKey("auto_select_scope_current_group")
    }

    private fun readSettings(prefs: Preferences): XraySettings = XraySettings(
        serviceMode = runCatching {
            ServiceMode.valueOf(prefs[Keys.SERVICE_MODE] ?: ServiceMode.VPN.name)
        }.getOrDefault(ServiceMode.VPN),
        socksPort = prefs[Keys.SOCKS_PORT] ?: 10808,
        httpPort = prefs[Keys.HTTP_PORT] ?: 10809,
        mtu = prefs[Keys.MTU] ?: 1500,
        ipv6Mode = runCatching {
            IPv6Mode.valueOf(prefs[Keys.IPV6_MODE] ?: IPv6Mode.ENABLE.name)
        }.getOrDefault(IPv6Mode.ENABLE),
        remoteDns = prefs[Keys.REMOTE_DNS] ?: "https://1.1.1.1/dns-query",
        directDns = prefs[Keys.DIRECT_DNS] ?: "8.8.8.8",
        directDnsEnabled = prefs[Keys.DIRECT_DNS_ENABLED] ?: true,
        protectDirectDns = prefs[Keys.PROTECT_DIRECT_DNS] ?: true,
        bypassLan = prefs[Keys.BYPASS_LAN] ?: true,
        sniffingEnabled = prefs[Keys.SNIFFING_ENABLED] ?: true,
        routeOnly = prefs[Keys.ROUTE_ONLY] ?: false,
        domainStrategy = prefs[Keys.DOMAIN_STRATEGY] ?: "IPIfNonMatch",
        fragmentEnabled = prefs[Keys.FRAGMENT_ENABLED] ?: false,
        fragmentPackets = prefs[Keys.FRAGMENT_PACKETS] ?: "tlshello",
        fragmentLength = prefs[Keys.FRAGMENT_LENGTH] ?: "100-200",
        fragmentInterval = prefs[Keys.FRAGMENT_INTERVAL] ?: "10-20",
        globalAllowInsecure = prefs[Keys.GLOBAL_ALLOW_INSECURE] ?: false,
        logLevel = prefs[Keys.LOG_LEVEL] ?: "warning",
        darkTheme = prefs[Keys.DARK_THEME] ?: true,
        appLanguage = runCatching {
            AppLanguage.valueOf(prefs[Keys.APP_LANGUAGE] ?: AppLanguage.SYSTEM.name)
        }.getOrDefault(AppLanguage.SYSTEM),
        trayWidgetEnabled = prefs[Keys.TRAY_WIDGET_ENABLED] ?: false,
        perAppMode = runCatching {
            PerAppProxyMode.valueOf(prefs[Keys.PER_APP_MODE] ?: PerAppProxyMode.ALL.name)
        }.getOrDefault(PerAppProxyMode.ALL),
        perAppPackages = prefs[Keys.PER_APP_PACKAGES] ?: emptySet(),
        autoSelectEnabled = prefs[Keys.AUTO_SELECT_ENABLED] ?: false,
        autoSelectIntervalSec = (prefs[Keys.AUTO_SELECT_INTERVAL_SEC] ?: 60).coerceIn(15, 1800),
        autoSelectSwitchThresholdMs = (prefs[Keys.AUTO_SELECT_SWITCH_THRESHOLD_MS] ?: 60).coerceIn(10, 500),
        autoSelectFailoverEnabled = prefs[Keys.AUTO_SELECT_FAILOVER_ENABLED] ?: true,
        autoSelectScopeCurrentGroup = prefs[Keys.AUTO_SELECT_SCOPE_CURRENT_GROUP] ?: true,
    )

    val settingsFlow: Flow<XraySettings> = context.nekoDataStore.data.map { prefs ->
        readSettings(prefs)
    }

    val selectedProfileIdFlow: Flow<Long> = context.nekoDataStore.data.map { prefs ->
        prefs[Keys.SELECTED_PROFILE_ID] ?: 0L
    }

    val selectedGroupIdFlow: Flow<Long> = context.nekoDataStore.data.map { prefs ->
        prefs[Keys.SELECTED_GROUP_ID] ?: 0L
    }

    suspend fun setSelectedProfileId(id: Long) {
        context.nekoDataStore.edit { it[Keys.SELECTED_PROFILE_ID] = id }
    }

    suspend fun setSelectedGroupId(id: Long) {
        context.nekoDataStore.edit { it[Keys.SELECTED_GROUP_ID] = id }
    }

    suspend fun updateSettings(transform: (XraySettings) -> XraySettings) {
        context.nekoDataStore.edit { prefs ->
            val current = readSettings(prefs)
            val updated = transform(current)
            prefs[Keys.SERVICE_MODE] = updated.serviceMode.name
            prefs[Keys.SOCKS_PORT] = updated.socksPort
            prefs[Keys.HTTP_PORT] = updated.httpPort
            prefs[Keys.MTU] = updated.mtu
            prefs[Keys.IPV6_MODE] = updated.ipv6Mode.name
            prefs[Keys.REMOTE_DNS] = updated.remoteDns
            prefs[Keys.DIRECT_DNS] = updated.directDns
            prefs[Keys.DIRECT_DNS_ENABLED] = updated.directDnsEnabled
            prefs[Keys.PROTECT_DIRECT_DNS] = updated.protectDirectDns
            prefs[Keys.BYPASS_LAN] = updated.bypassLan
            prefs[Keys.SNIFFING_ENABLED] = updated.sniffingEnabled
            prefs[Keys.ROUTE_ONLY] = updated.routeOnly
            prefs[Keys.DOMAIN_STRATEGY] = updated.domainStrategy
            prefs[Keys.FRAGMENT_ENABLED] = updated.fragmentEnabled
            prefs[Keys.FRAGMENT_PACKETS] = updated.fragmentPackets
            prefs[Keys.FRAGMENT_LENGTH] = updated.fragmentLength
            prefs[Keys.FRAGMENT_INTERVAL] = updated.fragmentInterval
            prefs[Keys.GLOBAL_ALLOW_INSECURE] = updated.globalAllowInsecure
            prefs[Keys.LOG_LEVEL] = updated.logLevel
            prefs[Keys.DARK_THEME] = updated.darkTheme
            prefs[Keys.APP_LANGUAGE] = updated.appLanguage.name
            prefs[Keys.TRAY_WIDGET_ENABLED] = updated.trayWidgetEnabled
            prefs[Keys.PER_APP_MODE] = updated.perAppMode.name
            prefs[Keys.PER_APP_PACKAGES] = updated.perAppPackages
            prefs[Keys.AUTO_SELECT_ENABLED] = updated.autoSelectEnabled
            prefs[Keys.AUTO_SELECT_INTERVAL_SEC] = updated.autoSelectIntervalSec.coerceIn(15, 1800)
            prefs[Keys.AUTO_SELECT_SWITCH_THRESHOLD_MS] = updated.autoSelectSwitchThresholdMs.coerceIn(10, 500)
            prefs[Keys.AUTO_SELECT_FAILOVER_ENABLED] = updated.autoSelectFailoverEnabled
            prefs[Keys.AUTO_SELECT_SCOPE_CURRENT_GROUP] = updated.autoSelectScopeCurrentGroup
        }
    }
}
