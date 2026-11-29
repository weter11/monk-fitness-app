package com.monkfitness.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Exactly one activity may be a way into the app.
 *
 * A second MAIN/LAUNCHER entry does not merely add an icon: the platform, Studio's Run button and
 * `monkey -c LAUNCHER` all resolve a single launcher, so a debug host with the same filter can become
 * what "launch the app" means — which is how a device build booted into the character rig instead of
 * the home screen. The debug host is still reachable, by explicit component.
 */
class LauncherManifestTest {

    private val androidNamespace = "http://schemas.android.com/apk/res/android"

    private fun moduleRoot(): File {
        var dir = File(System.getProperty("user.dir"))
        for (attempt in 0 until 8) {
            if (File(dir, "src/main/AndroidManifest.xml").isFile) return dir
            dir = dir.parentFile ?: break
        }
        error("Could not locate the app module root from ${System.getProperty("user.dir")}")
    }

    private fun manifests(): List<File> =
        File(moduleRoot(), "src").walkTopDown()
            .filter { it.isFile && it.name == "AndroidManifest.xml" }
            .toList()
            .sortedBy { it.path }

    private fun activityElements(manifest: File): List<Element> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val document = factory.newDocumentBuilder().parse(manifest)
        val nodes = document.getElementsByTagName("activity")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun categories(activity: Element): List<String> {
        val filters = activity.getElementsByTagName("category")
        return (0 until filters.length).map {
            (filters.item(it) as Element).getAttributeNS(androidNamespace, "name")
        }
    }

    private fun launcherNames(): List<String> = manifests().flatMap { manifest ->
        activityElements(manifest)
            .filter { "android.intent.category.LAUNCHER" in categories(it) }
            .map { it.getAttributeNS(androidNamespace, "name") }
    }

    @Test
    fun everySourceSetIsChecked() {
        val names = manifests().map { it.path }
        assertTrue("no manifests found", names.isNotEmpty())
        assertTrue(
            "the debug source set declares a manifest, and it is the one that broke launch: $names",
            names.any { it.contains("${File.separator}debug${File.separator}") }
        )
    }

    @Test
    fun onlyMainActivityIsALauncher() {
        assertEquals(
            "exactly one activity may declare LAUNCHER on a cold start",
            listOf(".MainActivity"),
            launcherNames()
        )
    }

    @Test
    fun theDebugCharacterHostCannotStartTheApp() {
        // It must still exist and stay exported: every validation procedure reaches it by explicit
        // component, which is the only way it is meant to be opened.
        val diagnostics = manifests()
            .flatMap { activityElements(it) }
            .firstOrNull {
                it.getAttributeNS(androidNamespace, "name").endsWith("CharacterDiagnosticsActivity")
            }
        assertTrue("CharacterDiagnosticsActivity is missing from the manifests", diagnostics != null)

        val activity = diagnostics!!
        assertEquals(
            "the debug character host must stay reachable by explicit intent",
            "true",
            activity.getAttributeNS(androidNamespace, "exported")
        )
        assertFalse(
            "the debug character host must not be an entry point",
            "android.intent.category.LAUNCHER" in categories(activity)
        )
    }
}
