package com.moi.lumine.data.config

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

enum class ApplyMode {
    HotSwap,
    RebuildTunnel
}

/** Atomic JSON storage that keeps fields this Android build does not edit. */
class ConfigStore(context: Context) {
    private val directory = context.applicationContext.filesDir

    fun read(name: String): String? {
        validateName(name)
        val file = File(directory, "$name.json")
        if (!file.exists() && !File(file.path + ".bak").exists()) return null
        return AtomicFile(file).openRead().bufferedReader().use { it.readText() }
    }

    fun write(name: String, editedKnownJson: String): String {
        validateName(name)
        val file = File(directory, "$name.json")
        val merged = read(name)?.let { mergeUnknownJson(it, editedKnownJson) } ?: editedKnownJson
        return writeAtomic(file, merged)
    }

    fun classifyApplyMode(name: String, editedKnownJson: String): ApplyMode {
        validateName(name)
        val original = read(name) ?: return ApplyMode.RebuildTunnel
        val merged = mergeUnknownJson(original, editedKnownJson)
        val beforeRoot = JSONObject(original)
        val afterRoot = JSONObject(merged)
        val beforeRoutes = JSONObject()
        val afterRoutes = JSONObject()
        TUN_ROUTE_FIELDS.forEach { key ->
            if (beforeRoot.has(key)) beforeRoutes.put(key, beforeRoot.get(key))
            if (afterRoot.has(key)) afterRoutes.put(key, afterRoot.get(key))
        }
        return if (canonicalJson(beforeRoutes) == canonicalJson(afterRoutes)) {
            ApplyMode.HotSwap
        } else {
            ApplyMode.RebuildTunnel
        }
    }

    private fun canonicalJson(value: Any?): String = when (value) {
        is JSONObject -> {
            val sorted = JSONObject()
            value.keys().asSequence().toList().sorted().forEach { key ->
                sorted.put(key, canonicalValue(value.get(key)))
            }
            sorted.toString()
        }
        is JSONArray -> {
            val normalized = JSONArray()
            for (index in 0 until value.length()) {
                normalized.put(canonicalValue(value.get(index)))
            }
            normalized.toString()
        }
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        JSONObject.NULL -> "null"
        else -> throw IOException("Unsupported JSON value: ${value?.javaClass?.name}")
    }

    private fun canonicalValue(value: Any?): Any? = when (value) {
        is JSONObject -> {
            val sorted = JSONObject()
            value.keys().asSequence().toList().sorted().forEach { key ->
                sorted.put(key, canonicalValue(value.get(key)))
            }
            sorted
        }
        is JSONArray -> {
            val normalized = JSONArray()
            for (index in 0 until value.length()) {
                normalized.put(canonicalValue(value.get(index)))
            }
            normalized
        }
        else -> value
    }

    fun writeRaw(name: String, rawJson: String): String {
        validateName(name)
        val normalized = try {
            JSONObject(rawJson).toString(2)
        } catch (error: Exception) {
            throw IOException("配置不是有效 JSON", error)
        }
        return writeAtomic(File(directory, "$name.json"), normalized)
    }

    private fun writeAtomic(file: File, content: String): String {
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            output.write(content.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (error: Exception) {
            atomic.failWrite(output)
            throw error
        }
        return content
    }

    fun mergeUnknownJson(original: String, editedKnownJson: String): String {
        val oldRoot = try {
            JSONObject(original)
        } catch (error: Exception) {
            throw IOException("现有配置不是有效 JSON，拒绝覆盖未知内容", error)
        }
        val newRoot = try {
            JSONObject(editedKnownJson)
        } catch (error: Exception) {
            throw IOException("编辑后的配置不是有效 JSON", error)
        }
        return mergeValue(oldRoot, newRoot, "root").toString(2)
    }

    private fun mergeValue(old: Any?, edited: Any?, path: String): Any? {
        if (old is JSONObject && edited is JSONObject) {
            val merged = JSONObject()
            val known = knownFields(path)
            val newKeys = edited.keys().asSequence().toSet()
            val keys = edited.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val childPath = childPath(path, key)
                val next = edited.get(key)
                val previous = if (old.has(key)) old.get(key) else null
                merged.put(key, mergeValue(previous, next, childPath))
            }
            if (path !in DYNAMIC_OBJECT_PATHS) {
                val oldKeys = old.keys()
                while (oldKeys.hasNext()) {
                    val key = oldKeys.next()
                    if (key !in newKeys && key !in known) {
                        merged.put(key, old.get(key))
                    }
                }
            }
            return merged
        }
        if (old is JSONArray && edited is JSONArray) {
            val merged = JSONArray()
            for (index in 0 until edited.length()) {
                val next = edited.get(index)
                val previous = old.opt(index)
                merged.put(mergeValue(previous, next, "$path[]"))
            }
            return merged
        }
        return edited
    }

    private fun childPath(parent: String, key: String): String = when (parent) {
        "root" -> key
        "domain_policies", "ip_policies" -> "policy"
        "ip_pools" -> "ip_pool"
        "dns" -> if (key == "upstreams") "dns.upstreams" else "dns"
        else -> parent
    }

    private fun knownFields(path: String): Set<String> = when (path) {
        "root" -> setOf(
            "log_level", "log_output", "socks5_address", "http_address", "outbound_binding",
            "dns", "ttl_probing", "fake_ttl_rules", "dns_singleflight", "dns_cache_ttl",
            "dns_cache_cap", "ttl_singleflight", "ttl_cache_ttl", "ttl_cache_cap", "ip_pools",
            "hosts", "default_policy", "ip_policies", "domain_policies"
        )
        "outbound_binding" -> setOf(
            "enable_for_android", "method", "manual_select", "zone", "preferred_prefix",
            "update_interval", "dial_tcp", "dial_ipv4_target", "dial_ipv6_target", "dial_timeout",
            "custom_ipv4", "custom_ipv6", "custom_zone"
        )
        "dns" -> setOf(
            "type", "addr", "resolvers", "upstreams", "cache_min_ttl", "cache_stale_ttl",
            "client_timeout", "wait_timeout", "min_rtt", "udp_size", "singleflight", "disable_cache",
            "cache_capacity", "edns0_subnet", "doh_socks5_addr"
        )
        "dns.upstreams[]" -> setOf("type", "addr", "bootstrap_ip")
        "ttl_probing" -> setOf("fake_ttl_rules", "singleflight", "disable_cache", "cache_capacity")
        "default_policy", "policy" -> setOf(
            "reply_first", "sniff_override", "dns_mode", "dns_cache_ttl", "connect_timeout",
            "tls13_only", "http_status", "mode", "minor_ver", "num_records", "num_segs",
            "wait_for_ack", "send_interval", "oob", "oob_ex", "fake_ttl", "fake_sleep",
            "attempts", "max_ttl", "single_timeout", "ttl_cache_ttl", "host", "map_to", "port",
            "nat64_prefix"
        )
        "ip_pool" -> setOf(
            "ips", "port", "wait_scan_on_startup", "fallback_ip", "top_ip_count",
            "max_concurrency", "timeout", "update_interval", "attempts"
        )
        else -> emptySet()
    }

    private fun validateName(name: String) {
        if (!name.matches(Regex("[A-Za-z0-9_-]+"))) {
            throw IOException("Invalid config name")
        }
    }

    private companion object {
        val DYNAMIC_OBJECT_PATHS = setOf("hosts", "ip_pools", "ip_policies", "domain_policies")
        val TUN_ROUTE_FIELDS = setOf(
            "tun", "tun_routes", "routes", "ipv4_routes", "ipv6_routes", "app_routing",
            "included_apps", "excluded_apps", "include_packages", "exclude_packages",
            "included_applications", "excluded_applications", "allowed_apps", "disallowed_apps"
        )
    }
}
