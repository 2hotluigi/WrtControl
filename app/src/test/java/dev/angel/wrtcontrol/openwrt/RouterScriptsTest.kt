package dev.angel.wrtcontrol.openwrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RouterScriptsTest {

    private fun dir(path: String) = listOf(path, "app/$path").map(::File).first { it.isDirectory }

    @Test
    fun `se encuentran todos los scripts`() {
        val root = dir("src/main/resources/dev/angel/wrtcontrol")
        val scripts = root.walkTopDown().filter { it.extension == "sh" }.map { it.relativeTo(root).invariantSeparatorsPath }.toList()
        assertEquals(setOf("addons/wrtc-relay.sh", "openwrt/wrtc-recover.sh", "openwrt/wrtc-threat-sites.sh"), scripts.toSet())
        for (script in scripts) assertTrue(script, routerScript(script).startsWith("#!/bin/sh"))
    }

    /** Buscarlos junto a una clase va en las pruebas y falla en la release, donde R8 cambia las clases de paquete. */
    @Test
    fun `nadie lee un recurso junto a una clase`() {
        val relative = Regex("""getResource(AsStream)?\((?!"/)""")
        val offenders = dir("src/main/java").walkTopDown().filter { it.extension == "kt" && relative.containsMatchIn(it.readText()) }
        assertEquals(emptyList<String>(), offenders.map { it.name }.toList())
    }
}
