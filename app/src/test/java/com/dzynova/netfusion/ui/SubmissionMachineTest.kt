package com.dzynova.netfusion.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubmissionMachineTest {

    private val idle = SubmissionState.Idle

    @Test
    fun `idle submits to submitting on a valid url`() {
        val next = SubmissionMachine.transition(idle, SubmissionAction.Submit("https://x/f.zip", valid = true))
        assertEquals(SubmissionState.Submitting, next)
    }

    @Test
    fun `invalid url goes straight to error without entering submitting`() {
        val next = SubmissionMachine.transition(idle, SubmissionAction.Submit("ftp://x", valid = false, validationMessage = "Only http and https links are supported."))
        assertEquals(SubmissionState.Error("Only http and https links are supported."), next)
    }

    @Test
    fun `invalid url with no message falls back to a default`() {
        val next = SubmissionMachine.transition(idle, SubmissionAction.Submit("", valid = false, validationMessage = null))
        assertTrue(next is SubmissionState.Error)
    }

    @Test
    fun `submit while already submitting holds rather than stacking`() {
        val next = SubmissionMachine.transition(SubmissionState.Submitting, SubmissionAction.Submit("https://x", valid = true))
        assertEquals(SubmissionState.Submitting, next)
    }

    @Test
    fun `success always resolves to idle even from an error`() {
        assertEquals(SubmissionState.Idle, SubmissionMachine.transition(SubmissionState.Error("boom"), SubmissionAction.Succeeded))
        assertEquals(SubmissionState.Idle, SubmissionMachine.transition(SubmissionState.Submitting, SubmissionAction.Succeeded))
    }

    @Test
    fun `failure surfaces the message from submitting`() {
        assertEquals(SubmissionState.Error("no net"), SubmissionMachine.transition(SubmissionState.Submitting, SubmissionAction.Failed("no net")))
    }

    @Test
    fun `dismiss clears an error back to idle`() {
        assertEquals(SubmissionState.Idle, SubmissionMachine.transition(SubmissionState.Error("boom"), SubmissionAction.Dismissed))
    }

    @Test
    fun `validation rejects blank and non-http`() {
        assertEquals("Paste a link first.", SubmissionMachine.validate("   "))
        assertEquals("Only http and https links are supported.", SubmissionMachine.validate("ftp://x/y"))
        assertEquals(null, SubmissionMachine.validate(" https://ok/file "))
    }
}
