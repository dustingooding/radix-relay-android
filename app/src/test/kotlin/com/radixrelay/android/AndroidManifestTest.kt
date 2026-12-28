package com.radixrelay.android

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AndroidManifestTest {
    private val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml"))

    private fun elements(tag: String): List<Element> =
        manifest.getElementsByTagName(tag).let { nodes -> List(nodes.length) { nodes.item(it) as Element } }

    private fun exists(className: String) = File("src/main/java", className.replace('.', '/') + ".kt").exists()

    @Test
    fun `every declared app component exists`() {
        val declared = listOf("activity", "service", "receiver").flatMap(::elements)
            .map { it.getAttribute("android:name") }
            .filter { it.startsWith(".") }

        assertEquals(emptyList<String>(), declared.filterNot { exists("com.radixrelay.android$it") })
    }

    @Test
    fun `mesh service declares only the types it uses`() {
        val service = elements("service").single { it.getAttribute("android:name").endsWith("MeshForegroundService") }

        assertEquals("connectedDevice|location", service.getAttribute("android:foregroundServiceType"))
        assertEquals(
            setOf("FOREGROUND_SERVICE", "FOREGROUND_SERVICE_CONNECTED_DEVICE", "FOREGROUND_SERVICE_LOCATION"),
            elements("uses-permission").map { it.getAttribute("android:name").substringAfterLast('.') }
                .filter { it.startsWith("FOREGROUND_SERVICE") }.toSet()
        )
    }
}
