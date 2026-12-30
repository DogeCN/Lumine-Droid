package com.moi.lumine.repository

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import com.moi.lumine.model.DisabledRule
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

    @Test fun disabledRulesRoundTripThroughSingleFile() = runBlocking {
        val domain = (0 until 2000).associate { "host$it.example" to Policy(mode = "direct") }
        val config = LumineConfig(domainPolicies = domain, ipPolicies = mapOf("192.0.2.0/24" to Policy(mode = "block")))
        val disabled = config.copy(
            disabledRules = mapOf(
                "host10.example" to DisabledRule("d", Policy(mode = "direct")),
                "192.0.2.0/24" to DisabledRule("i", Policy(mode = "block"))
            )
        )
        repository.saveConfig(name, config)
        repository.saveConfig(name, disabled)
        assertEquals(setOf("host10.example", "192.0.2.0/24"), repository.loadConfig(name)?.disabledRules?.keys)
        assertEquals(config, repository.loadConfig(name)?.copy(disabledRules = emptyMap()))
        // Engine-facing file maps must not contain the disabled keys;
        // they live only under disabled_rules.
        val disk = JSONObject(File(context.filesDir, "$name.json").readText())
        org.junit.Assert.assertFalse(disk.getJSONObject("domain_policies").has("host10.example"))
        org.junit.Assert.assertFalse(disk.getJSONObject("ip_policies").has("192.0.2.0/24"))
        org.junit.Assert.assertTrue(disk.getJSONObject("disabled_rules").has("host10.example"))
        val enabled = disabled.copy(disabledRules = disabled.disabledRules - "host10.example")
        repository.saveConfig(name, enabled)
        assertEquals(setOf("192.0.2.0/24"), repository.loadConfig(name)?.disabledRules?.keys)
        assertEquals(config, repository.loadConfig(name)?.copy(disabledRules = emptyMap()))
    }

    @Test fun policyPortSurvivesSaveAndDisabledRuleRoundTrip() = runBlocking {
        val config = LumineConfig(
            defaultPolicy = Policy(port = 443),
            domainPolicies = mapOf("port.example" to Policy(port = 5228))
        )
        repository.saveConfig(name, config)
        val disabled = config.copy(disabledRules = mapOf("port.example" to DisabledRule("d", Policy(port = 5228))))
        repository.saveConfig(name, disabled)
        assertEquals(config, repository.loadConfig(name)?.copy(disabledRules = emptyMap()))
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
