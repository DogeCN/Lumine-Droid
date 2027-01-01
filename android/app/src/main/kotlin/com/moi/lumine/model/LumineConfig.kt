package com.moi.lumine.model

import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class LumineConfig(
    @Json(name = "log_level") val logLevel: String = "DEBUG",
    @Json(name = "log_output") val logOutput: String? = null,
    @Json(name = "socks5_address") val socks5Address: String = "127.0.0.1:1080",
    @Json(name = "http_address") val httpAddress: String = "127.0.0.1:1225",
    @Json(name = "outbound_binding") val outboundBinding: OutboundBinding? = null,
    @Json(name = "dns") val dns: DnsConfig = DnsConfig(),
    @Json(name = "ttl_probing") val ttlProbing: TtlProbingConfig = TtlProbingConfig(),
    @Json(name = "fake_ttl_rules") val fakeTtlRules: String? = null,
    @Json(name = "dns_singleflight") val dnsSingleflight: Boolean? = null,
    @Json(name = "dns_cache_ttl") val dnsCacheTtl: Int? = null,
    @Json(name = "dns_cache_cap") val dnsCacheCap: Long? = null,
    @Json(name = "ttl_singleflight") val ttlSingleflight: Boolean? = null,
    @Json(name = "ttl_cache_ttl") val ttlCacheTtl: Int? = null,
    @Json(name = "ttl_cache_cap") val ttlCacheCap: Long? = null,
    @Json(name = "ip_pools") val ipPools: Map<String, IPPool>? = null,
    @Json(name = "hosts") val hosts: Map<String, String>? = null,
    @Json(name = "default_policy") val defaultPolicy: Policy = Policy(),
    @Json(name = "ip_policies") val ipPolicies: Map<String, Policy> = emptyMap(),
    @Json(name = "domain_policies") val domainPolicies: Map<String, Policy> = emptyMap(),
    @Json(name = "nat64_nodes") val nat64Nodes: List<Nat64Node> = emptyList(),
    /** Global switch: silently drop all UDP/443 packets so apps fall back to TCP. Missing = true. */
    @Json(name = "block_udp_443") val blockUdp443: Boolean = true,
    /** Global WARP switch. false stops the tunnel and keeps learning from escalating to it.
        Absent means on, and stays absent until WARP is switched off, so configs of
        older builds keep loading (unknown keys are refused). */
    @Json(name = "warp_enabled") val warpEnabled: Boolean? = null,
    /** Per-package routing, keyed by package name. Direct, NAT64, and
        WARP are resolved by Go after traffic enters the TUN; "manual"
        remembers a hand-added package at default routing. Absent = default. */
    @Json(name = "app_routing") val appRouting: Map<String, String> = emptyMap(),
    // Legacy three-list shapes, parse-only for old files/exports;
    // ConfigRepository folds them into appRouting on load and never
    // writes them back.
    @Json(name = "app_routing_packages") val appRoutingPackages: List<String>? = null,
    @Json(name = "warp_routing_packages") val warpRoutingPackages: List<String>? = null,
    @Json(name = "manual_packages") val manualPackages: List<String>? = null,
    /** Legacy disabled-rule registry, parse-only: ConfigRepository
        folds entries into the rule maps with enabled=false on load
        and never writes this field back. */
    @Json(name = "disabled_rules") val disabledRules: Map<String, DisabledRule>? = null
) {
    /** The WARP switch as the user sees it. */
    val warpOn: Boolean get() = warpEnabled != false
}

/** A disabled rule: "t" is "d" (domain) or "i" (ip); "p" is its full policy. */
@JsonClass(generateAdapter = true)
data class DisabledRule(
    @Json(name = "t") val type: String,
    @Json(name = "p") val policy: Policy
)

@JsonClass(generateAdapter = true)
data class OutboundBinding(
    @Json(name = "enable_for_android") val enableForAndroid: Boolean? = null,
    @Json(name = "method") val method: String? = null,
    @Json(name = "manual_select") val manualSelect: Boolean? = null,
    @Json(name = "zone") val zone: String? = null,
    @Json(name = "preferred_prefix") val preferredPrefix: String? = null,
    @Json(name = "update_interval") val updateInterval: String? = null,
    @Json(name = "dial_tcp") val dialTcp: Boolean? = null,
    @Json(name = "dial_ipv4_target") val dialIpv4Target: String? = null,
    @Json(name = "dial_ipv6_target") val dialIpv6Target: String? = null,
    @Json(name = "dial_timeout") val dialTimeout: String? = null,
    @Json(name = "custom_ipv4") val customIpv4: String? = null,
    @Json(name = "custom_ipv6") val customIpv6: String? = null,
    @Json(name = "custom_zone") val customZone: String? = null
)

@JsonClass(generateAdapter = true)
data class IPPool(
    @Json(name = "ips") val ips: List<String>? = null,
    @Json(name = "port") val port: Int? = null,
    @Json(name = "wait_scan_on_startup") val waitScanOnStartup: Boolean? = null,
    @Json(name = "fallback_ip") val fallbackIp: String? = null,
    @Json(name = "top_ip_count") val topIpCount: Int? = null,
    @Json(name = "max_concurrency") val maxConcurrency: Int? = null,
    @Json(name = "timeout") val timeout: String? = null,
    @Json(name = "update_interval") val updateInterval: String? = null,
    @Json(name = "attempts") val attempts: Int? = null
)

@JsonClass(generateAdapter = true)
data class DnsUpstream(
    @Json(name = "type") val type: String,
    @Json(name = "addr") val addr: String,
    @Json(name = "bootstrap_ip") val bootstrapIp: String? = null,
    /** Route this node's connection through the WARP tunnel. Opt-in; unset = direct/policy. */
    @Json(name = "via_warp") val viaWarp: Boolean? = null
)

@JsonClass(generateAdapter = true)
data class Nat64Node(
    @Json(name = "name") val name: String = "",
    @Json(name = "prefix") val prefix: String
)

@JsonClass(generateAdapter = true)
data class DnsConfig(
    // Legacy single-server shape (pre-upstreams): type/addr named one
    // server, resolvers listed same-type extras. Parse-only compat —
    // ConfigRepository materializes them into upstreams on load and
    // never writes them back.
    @Json(name = "type") val type: String? = null,
    @Json(name = "addr") val addr: String? = null,
    @Json(name = "resolvers") val resolvers: List<String>? = null,
    @Json(name = "upstreams") val upstreams: List<DnsUpstream>? = null,
    @Json(name = "cache_min_ttl") val cacheMinTtl: String = "30s",
    @Json(name = "cache_stale_ttl") val cacheStaleTtl: String = "2m",
    @Json(name = "client_timeout") val clientTimeout: String = "5s",
    @Json(name = "wait_timeout") val waitTimeout: String = "400ms",
    @Json(name = "min_rtt") val minRtt: String = "",
    @Json(name = "udp_size") val udpSize: Int = 4096,
    @Json(name = "singleflight") val singleFlight: Boolean = false,
    @Json(name = "disable_cache") val disableCache: Boolean = false,
    @Json(name = "cache_capacity") val cacheCapacity: Int = 4096,
    @Json(name = "edns0_subnet") val edns0Subnet: String = "",
    @Json(name = "doh_socks5_addr") val dohSocks5Addr: String = "",
    /** When false, NAT64 dials try only the first pool node (no failover). Null/true = failover on. */
    @Json(name = "nat64_enabled") val nat64Enabled: Boolean? = null,
    @Json(name = "nat64_load_balance") val nat64LoadBalance: Boolean? = null
) {
    /** Structured nodes take precedence; legacy type/addr/resolvers
        synthesize the equivalent node list for not-yet-migrated
        in-memory configs. */
    fun effectiveUpstreams(): List<DnsUpstream> {
        upstreams?.takeIf { it.isNotEmpty() }?.let { return it }
        val legacyAddr = addr?.takeIf { it.isNotBlank() } ?: return emptyList()
        val legacyType = type ?: "https"
        return listOf(DnsUpstream(legacyType, legacyAddr)) +
            (resolvers ?: emptyList()).map { DnsUpstream(legacyType, it) }
    }

    fun withUpstreams(nodes: List<DnsUpstream>): DnsConfig {
        val cleaned = nodes.filter { it.addr.isNotBlank() }.map { it.copy(bootstrapIp = null) }
        return copy(type = null, addr = null, resolvers = null, upstreams = cleaned)
    }
}

@JsonClass(generateAdapter = true)
data class TtlProbingConfig(
    @Json(name = "fake_ttl_rules") val fakeTtlRules: String = "0-1;3=3;5-1;8-2;13-3;20=18",
    @Json(name = "singleflight") val singleFlight: Boolean = false,
    @Json(name = "disable_cache") val disableCache: Boolean = false,
    @Json(name = "cache_capacity") val cacheCapacity: Int = 1024
)

@JsonClass(generateAdapter = true)
data class Policy(
    @Json(name = "reply_first") val replyFirst: Boolean? = null,
    @Json(name = "sniff_override") val sniffOverride: String? = null,
    /** prefer_ipv4, ipv4_only, prefer_ipv6, or ipv6_only; NAT64 makes resolution effectively ipv4_only. */
    @Json(name = "dns_mode") val dnsMode: String? = null,
    @Json(name = "dns_cache_ttl") val dnsCacheTtl: String? = null,
    @Json(name = "connect_timeout") val connectTimeout: String? = null,
    @Json(name = "tls13_only") val tls13Only: Boolean? = null,
    @Json(name = "http_status") val httpStatus: Int? = null,
    @Json(name = "mode") val mode: String? = null,
    @Json(name = "minor_ver") val minorVer: Int? = null,
    @Json(name = "num_records") val numRecords: Int? = null,
    @Json(name = "num_segs") val numSegs: Int? = null,
    @Json(name = "wait_for_ack") val waitForAck: Boolean? = null,
    @Json(name = "send_interval") val sendInterval: String? = null,
    @Json(name = "oob") val oob: Boolean? = null,
    @Json(name = "oob_ex") val oobEx: Boolean? = null,
    @Json(name = "fake_ttl") val fakeTtl: Int? = null,
    @Json(name = "fake_sleep") val fakeSleep: String? = null,
    @Json(name = "attempts") val attempts: Int? = null,
    @Json(name = "max_ttl") val maxTtl: Int? = null,
    @Json(name = "single_timeout") val singleTimeout: String? = null,
    @Json(name = "ttl_cache_ttl") val ttlCacheTtl: String? = null,
    @Json(name = "host") val host: String? = null,
    @Json(name = "map_to") val mapTo: String? = null,
    @Json(name = "port") val port: Int? = null,
    /** true = ride the global NAT64 node pool, false = never NAT64, null = follow default_policy. */
    @Json(name = "nat64") val nat64: Boolean? = null,
    /** Per-rule UDP/443 override: true = block (drop), false = allow relay, null = follow the global switch. */
    @Json(name = "block_udp_443") val blockUdp443: Boolean? = null,
    /** The rule's own on/off state: false keeps the rule in the maps
        for editing but out of the engine's matchers. null/true = on. */
    @Json(name = "enabled") val enabled: Boolean? = null
)

/** A rule's routing is two orthogonal dimensions sharing one storage
    pair (mode, nat64):
      egress  -- where traffic leaves: direct / warp / nat64 / block
      desync  -- how the ClientHello is interfered with on the way
                 out: raw (none) / tls-rf / ttl-d
    "" (follow-default) is only meaningful in the rule editor.
    NAT64 is an egress like any other; the nat64 flag carries it
    because it composes with a desync strategy. Encoding:
      warp egress  -> mode="warp",  nat64=null (warp never NAT64s)
      block egress -> mode="block", nat64=null
      nat64 egress -> mode=<desync or null>, nat64=true
      direct       -> mode=<desync, or "direct" when desync is
                      raw/follow>, nat64=false
      follow       -> mode=<desync or null>, nat64=null */
fun egressOf(mode: String?, nat64: Boolean?): String = when {
    mode == "warp" -> "warp"
    mode == "block" -> "block"
    nat64 == true -> "nat64"
    nat64 == false || mode == "direct" -> "direct"
    else -> ""
}

fun desyncOf(mode: String?): String = when (mode) {
    "tls-rf", "ttl-d", "raw" -> mode
    "direct" -> "raw" // direct mode carries no interference strategy
    else -> ""
}

fun encodeEgressDesync(egress: String, desync: String): Pair<String?, Boolean?> =
    when (egress) {
        "warp" -> "warp" to null
        "block" -> "block" to null
        "nat64" -> desync.takeIf { it.isNotEmpty() } to true
        "direct" -> (if (desync.isEmpty() || desync == "raw") "direct" else desync) to false
        else -> desync.takeIf { it.isNotEmpty() } to null
    }
