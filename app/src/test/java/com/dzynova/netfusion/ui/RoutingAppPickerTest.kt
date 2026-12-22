package com.dzynova.netfusion.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingAppPickerTest {
    private val catalog = RoutingCatalog(
        "self", listOf(AppEntry("Browser", "web"), AppEntry("NetFusion", "self")),
        listOf(AppEntry("Duplicate", "web"), AppEntry("Sync", "org.sync"), AppEntry("Self", "self")),
        setOf("gone", "self"),
    )

    @Test fun `extra apps are optional and launcher labels win`() {
        assertEquals(listOf("gone", "web"), catalog.results(false, emptySet(), "").map { it.id })
        assertEquals(listOf("Unavailable", "Browser", "Sync"), catalog.results(true, emptySet(), "").map { it.name })
        assertEquals("org.sync", catalog.results(true, emptySet(), " ORG. ").single().id)
    }

    @Test fun `selected background apps stay visible and count for include only`() {
        val checked = setOf("org.sync")
        assertEquals("org.sync", catalog.results(false, checked, "sync").single().id)
        assertTrue(catalog.hasAvailableSelection(checked))
        assertFalse(catalog.hasAvailableSelection(setOf("gone", "self")))
    }
}
