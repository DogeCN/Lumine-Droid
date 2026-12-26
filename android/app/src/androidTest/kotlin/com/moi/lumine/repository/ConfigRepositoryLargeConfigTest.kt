package com.moi.lumine.repository

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import com.moi.lumine.model.DnsConfig
import com.moi.lumine.model.LumineConfig
import com.moi.lumine.model.Policy
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ConfigRepositoryLargeConfigTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val repository = ConfigRepository(context)
    private val name = "test_large_config_repository"

    @After fun cleanup() {
        File(context.filesDir, "$name.json").delete()
        context.getSharedPreferences("lumine_prefs", Context.MODE_PRIVATE)
            .edit().remove("disabled_rules_$name").commit()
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
        assertEquals(config.dns, repository.loadDnsConfig(name))
        assertEquals(config.domainPolicies, repository.loadConfig(name)?.domainPolicies)
        assertNull(repository.loadDnsConfig("missing_test_config"))
        File(context.filesDir, "$name.json").writeText("{\"domain_policies\":{}}")
        assertEquals(DnsConfig(), repository.loadDnsConfig(name))
    }

    @Test fun disabledRulesRemainEditableButAreExcludedFromDisk() = runBlocking {
        val domain = (0 until 2000).associate { "host$it.example" to Policy(mode = "direct") }
        val config = LumineConfig(domainPolicies = domain, ipPolicies = mapOf("192.0.2.0/24" to Policy(mode = "block")))
        repository.saveConfig(name, config)
        repository.setRuleEnabled(name, config, "host10.example", false)
        repository.setRuleEnabled(name, config, "192.0.2.0/24", false)
        assertEquals(setOf("host10.example", "192.0.2.0/24"), repository.disabledRuleKeys(name))
        assertEquals(config, repository.loadConfig(name))
        val disk = File(context.filesDir, "$name.json").readText()
        assertEquals(false, disk.contains("host10.example"))
        assertEquals(false, disk.contains("192.0.2.0/24"))
        repository.setRuleEnabled(name, config, "host10.example", true)
        assertEquals(setOf("192.0.2.0/24"), repository.disabledRuleKeys(name))
        assertEquals(config, repository.loadConfig(name))
    }

    @Test fun policyPortSurvivesSaveAndDisabledRuleRoundTrip() = runBlocking {
        val config = LumineConfig(
            defaultPolicy = Policy(port = 443),
            domainPolicies = mapOf("port.example" to Policy(port = 5228))
        )
        repository.saveConfig(name, config)
        repository.setRuleEnabled(name, config, "port.example", false)
        assertEquals(config, repository.loadConfig(name))
        repository.setRuleEnabled(name, config, "port.example", true)
        assertEquals(config, repository.loadConfig(name))
    }

    @Test fun failedWriteReportsErrorAndRollsBackDisabledSnapshot() = runBlocking {
        // AtomicFile may create missing directories, so use a regular file as
        // the parent to guarantee that opening the temporary file fails.
        val blocker = File(context.filesDir, "${name}_not_a_directory")
        blocker.writeText("block")
        val invalidName = "${blocker.name}/config"
        val config = LumineConfig(domainPolicies = mapOf("host.example" to Policy(port = 443)))
        try {
            try {
                repository.setRuleEnabled(invalidName, config, "host.example", false)
                org.junit.Assert.fail("save should have failed")
            } catch (expected: java.io.IOException) {
                assertEquals(emptySet<String>(), repository.disabledRuleKeys(invalidName))
            }
        } finally {
            blocker.delete()
            context.getSharedPreferences("lumine_prefs", Context.MODE_PRIVATE)
                .edit().remove("disabled_rules_$invalidName").commit()
        }
    }


    @Test fun unknownFieldsArePreservedWhenKnownConfigIsSaved() = runBlocking {
        val file = File(context.filesDir, "$name.json")
        file.writeText("""{"domain_policies":{"host.example":{"future_option":true}}}""")
        val loaded = requireNotNull(repository.loadConfig(name))
        repository.saveConfig(name, loaded)
        val saved = org.json.JSONObject(file.readText())
        assertEquals(
            true,
            saved.getJSONObject("domain_policies")
                .getJSONObject("host.example")
                .getBoolean("future_option")
        )
    }

}
