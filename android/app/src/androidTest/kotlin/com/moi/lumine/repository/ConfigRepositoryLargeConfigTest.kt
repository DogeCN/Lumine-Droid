package com.moi.lumine.repository

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import com.moi.lumine.model.DnsConfig
import com.moi.lumine.model.DnsUpstream
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.Policy
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.io.File

@RunWith(AndroidJUnit4::class)
class ConfigRepositoryLargeConfigTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val repository = ConfigRepository(context)
    private val name = "test_large_config_repository"

    @Before fun markMigrationsDone() {
        // These tests assert save/load fidelity, not the one-time
        // app-layer migrations in ConfigRepository; preset their
        // flags so a migration never rewrites the fixtures mid-test.
        context.getSharedPreferences("lumine_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("learn_rebuild_v1", true)
            .putBoolean("nat64_refusal_restore_v1", true)
            .apply()
    }

    @After fun cleanup() {
        File(context.filesDir, "$name.json").delete()
    }

    @Test fun bundledDefaultConfigCanBeLoadedAndSavedWithoutLosingPolicies() = runBlocking {
        val file = File(context.filesDir, "$name.json")
        context.assets.open("config_default.json").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
        }
        val loaded = requireNotNull(repository.loadConfig(name)) { "bundled default config must load" }
        org.junit.Assert.assertTrue("bundled domain policies must not be empty", loaded.domainPolicies.isNotEmpty())
        repository.saveConfig(name, loaded)
        assertEquals(loaded, repository.loadConfig(name))
    }

    @Test fun dnsOnlyReadSkipsLargeRuleTableAndRespectsDefaults() = runBlocking {
        val config = LumineConfig(
            dns = DnsConfig(type = "udp", addr = "127.0.0.1:53"),
            domainPolicies = (0 until 5000).associate { "host$it.example" to Policy(mode = "direct") }
        )
        repository.saveConfig(name, config)
        // Legacy dns type/addr materialize into upstreams on save.
        assertEquals(
            DnsConfig(upstreams = listOf(DnsUpstream("udp", "127.0.0.1:53"))),
            repository.loadDnsConfig(name)
        )
        assertEquals(config.domainPolicies, repository.loadConfig(name)?.domainPolicies)
        assertNull(repository.loadDnsConfig("missing_test_config"))
        File(context.filesDir, "$name.json").writeText("{\"domain_policies\":{}}")
        assertEquals(DnsConfig(), repository.loadDnsConfig(name))
    }

    @Test fun disabledStateRidesOnTheRule() = runBlocking {
        val domain = (0 until 2000).associate { "host$it.example" to Policy(mode = "direct") }
        val config = LumineConfig(domainPolicies = domain, ipPolicies = mapOf("192.0.2.0/24" to Policy(mode = "block")))
        val disabled = config.copy(
            domainPolicies = config.domainPolicies +
                ("host10.example" to Policy(mode = "direct", enabled = false)),
            ipPolicies = mapOf("192.0.2.0/24" to Policy(mode = "block", enabled = false))
        )
        repository.saveConfig(name, disabled)
        val loaded = repository.loadConfig(name)
        assertEquals(false, loaded?.domainPolicies?.get("host10.example")?.enabled)
        assertEquals(false, loaded?.ipPolicies?.get("192.0.2.0/24")?.enabled)
        assertEquals(disabled, loaded)
        // The single file carries the state on the rule itself; the
        // legacy registry is gone (the engine skips enabled=false).
        val disk = JSONObject(File(context.filesDir, "$name.json").readText())
        org.junit.Assert.assertFalse(
            disk.getJSONObject("domain_policies").getJSONObject("host10.example").getBoolean("enabled")
        )
        org.junit.Assert.assertFalse(disk.has("disabled_rules"))
        val enabled = disabled.copy(
            domainPolicies = disabled.domainPolicies +
                ("host10.example" to Policy(mode = "direct"))
        )
        repository.saveConfig(name, enabled)
        assertEquals(enabled, repository.loadConfig(name))
    }

    @Test fun legacyDisabledRulesFoldIntoRuleMaps() = runBlocking {
        val legacy = "{\"domain_policies\":{\"a.example\":{\"mode\":\"direct\"}},\"disabled_rules\":{\"b.example\":{\"t\":\"d\",\"p\":{\"mode\":\"block\"}},\"192.0.2.0/24\":{\"t\":\"i\",\"p\":{\"mode\":\"warp\"}}}}"
        File(context.filesDir, "$name.json").writeText(legacy)
        val loaded = requireNotNull(repository.loadConfig(name))
        assertEquals(false, loaded.domainPolicies["b.example"]?.enabled)
        assertEquals("block", loaded.domainPolicies["b.example"]?.mode)
        assertEquals(false, loaded.ipPolicies["192.0.2.0/24"]?.enabled)
        repository.saveConfig(name, loaded)
        val disk = JSONObject(File(context.filesDir, "$name.json").readText())
        org.junit.Assert.assertFalse(disk.has("disabled_rules"))
        org.junit.Assert.assertFalse(
            disk.getJSONObject("domain_policies").getJSONObject("b.example").getBoolean("enabled")
        )
    }

    @Test fun policyPortSurvivesSaveAndDisabledRuleRoundTrip() = runBlocking {
        val config = LumineConfig(
            defaultPolicy = Policy(port = 443),
            domainPolicies = mapOf("port.example" to Policy(port = 5228))
        )
        repository.saveConfig(name, config)
        val disabled = config.copy(
            domainPolicies = mapOf("port.example" to Policy(port = 5228, enabled = false))
        )
        repository.saveConfig(name, disabled)
        assertEquals(disabled, repository.loadConfig(name))
        repository.saveConfig(name, config)
        assertEquals(config, repository.loadConfig(name))
    }

    @Test fun failedWriteReportsErrorAndLeavesNoFile() = runBlocking {
        // AtomicFile may create missing directories, so use a regular file as
        // the parent to guarantee that opening the temporary file fails.
        val blocker = File(context.filesDir, "${name}_not_a_directory")
        blocker.writeText("block")
        val invalidName = "${blocker.name}/config"
        val config = LumineConfig(domainPolicies = mapOf("host.example" to Policy(port = 443)))
        try {
            try {
                repository.saveConfig(invalidName, config)
                org.junit.Assert.fail("save should have failed")
            } catch (expected: java.io.IOException) {
                assertNull(repository.loadConfig(invalidName))
            }
        } finally {
            blocker.delete()
        }
    }


    @Test fun unknownFieldsAreNotSilentlyOverwritten() = runBlocking {
        val file = File(context.filesDir, "$name.json")
        val original = """{"domain_policies":{"host.example":{"future_option":true}}}"""
        file.writeText(original)
        assertNull(repository.loadConfig(name))
        try {
            repository.saveConfig(name, LumineConfig())
            org.junit.Assert.fail("unknown fields must prevent overwrite")
        } catch (expected: Exception) {
            assertEquals(original, file.readText())
        }
    }

}
