// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WebResourcesTest {
    @Test
    fun everyResource() {
        for (name in RESOURCES) assertNotNull(javaClass.classLoader.getResource(name), name)
        for (route in Route.entries) route.resource?.let { assertTrue(it in RESOURCES, it) }
    }

    @Test
    fun theLibraryAsPackaged() {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes("web/vendor/cytoscape.min.js"))
        // sha256 of package/dist/cytoscape.min.js of cytoscape-3.35.0.tgz, as in NOTICE.
        assertEquals(CYTOSCAPE_SHA256, HexFormat.of().formatHex(digest))
    }

    @Test
    fun thePageLoadsOnlyItsOwnFiles() {
        val html = text("web/index.html")
        val links = Regex("""\s(?:src|href)="([^"]*)"""").findAll(html).map { it.groupValues[1] }.toList()
        assertTrue(links.isNotEmpty())
        val allowed = setOf("/style.css", "/app.js", "/vendor/cytoscape.min.js", "data:,", QNX_DOCUMENTATION)
        assertEquals(emptyList(), links.filter { it !in allowed })
        // No script in line, no style attribute or element, no handler attribute.
        val scripts = Regex("<script\\b[^>]*>([^<]*)</script>").findAll(html).toList()
        assertEquals(Regex("<script\\b").findAll(html).count(), scripts.size)
        assertTrue(scripts.all { it.groupValues[1].isEmpty() && "src=" in it.value })
        val attributes = Regex("<[a-zA-Z][^>]*>").findAll(html).flatMap { tag ->
            Regex("""\s([a-zA-Z-]+)(?==)""").findAll(tag.value).map { it.groupValues[1].lowercase() }
        }.toList()
        assertTrue(attributes.isNotEmpty())
        assertEquals(emptyList(), attributes.filter { it == "style" || it.startsWith("on") })
        assertFalse(Regex("<style\\b").containsMatchIn(html))
    }

    @Test
    fun noStyleInLine() {
        // The library adds its own style element unless the page has an element with this id.
        val id = "__________cytoscape_stylesheet"
        assertTrue("""<link rel="stylesheet" href="/style.css" id="$id">""" in text("web/index.html"))
        assertTrue(id in text("web/vendor/cytoscape.min.js"))
        val rule = Regex("""\.__________cytoscape_container\s*\{\s*position:\s*relative;\s*}""")
        assertTrue(rule.containsMatchIn(text("web/style.css")))
    }

    @Test
    fun theScriptWritesTextOnly() {
        val script = text("web/app.js")
        val banned = listOf(
            "innerHTML", "outerHTML", "insertAdjacentHTML", "document.write", "eval(", "new Function",
            "Date", "toLocale", "performance", "console.",
        )
        assertEquals(emptyList(), banned.filter { it in script })
        assertTrue(script.contains("'use strict';"))
    }

    @Test
    fun everyIdOfTheScriptIsInThePage() {
        val ids = Regex("""getElementById\('([^']+)'\)""").findAll(text("web/app.js"))
            .map { it.groupValues[1] }.toList()
        assertTrue(ids.isNotEmpty())
        val html = text("web/index.html")
        assertEquals(emptyList(), ids.filter { "id=\"$it\"" !in html })
    }

    @Test
    fun theLegend() {
        val legend = Regex("<ul class=\"legend\"[^>]*>(.*?)</ul>", RegexOption.DOT_MATCHES_ALL)
            .find(text("web/index.html"))?.groupValues?.get(1)
        assertNotNull(legend)
        val swatches = Regex("""<li><span class="swatch ([a-z-]+)"></span>[^<]+</li>""").findAll(legend)
            .map { it.groupValues[1] }.toList()
        assertEquals(LEGEND_ENTRIES, Regex("<li>").findAll(legend).count())
        assertEquals(LEGEND_ENTRIES, swatches.size)
        val css = text("web/style.css")
        assertEquals(emptyList(), swatches.filter { !Regex("""\.swatch\.$it(?![\w-])""").containsMatchIn(css) })
    }

    @Test
    fun everyFitHasTheCap() {
        // The only call is in fitTo, which keeps the zoom under FIT_MAX_ZOOM.
        assertEquals(1, Regex("""\bcy\.fit\(""").findAll(text("web/app.js")).count())
    }

    private fun bytes(name: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { name }.use { it.readAllBytes() }

    private fun text(name: String): String = String(bytes(name), Charsets.UTF_8)

    private companion object {
        val RESOURCES = listOf(
            "web/index.html",
            "web/app.js",
            "web/style.css",
            "web/vendor/cytoscape.min.js",
            "web/vendor/cytoscape.LICENSE",
        )
        const val LEGEND_ENTRIES = 7
        const val CYTOSCAPE_SHA256 = "71fa9ebec21a7ca2c40cff6aacc30d1f6464e363662ad4b2c197e1adc770cd94"
        const val QNX_DOCUMENTATION = "https://www.qnx.com/developers/docs/8.0/" +
            "com.qnx.doc.neutrino.getting_started/topic/s1_msg_sendhierarchy.html"
    }
}
