package com.dzynova.netfusion.ui

/**
 * Explicit state machine for the add-download submission flow.
 *
 * Three states, one transition function — an idle form, a submit in flight, or a
 * surfaced error. Modelling it as a sealed hierarchy (rather than two independent
 * `isSubmitting` / `submitError` fields) makes the meaningless combinations —
 * submitting *and* errored, or an error with no message — unrepresentable, so the UI
 * never has to defensively re-derive which of the two it is looking at.
 */
sealed class SubmissionState {
    /** No submission in flight and nothing to surface. */
    data object Idle : SubmissionState()

    /** A submit is in flight; the UI shows progress and disables the submit control. */
    data object Submitting : SubmissionState()

    /** The last submit failed; [message] is the user-facing reason. */
    data class Error(val message: String) : SubmissionState()
}

/** Inputs the submission machine responds to. */
sealed class SubmissionAction {
    /**
     * The user asked to submit [url]. Carries the outcome of pre-flight validation so
     * the machine — not scattered `when` branches — owns every way a submit can fail.
     */
    data class Submit(val url: String, val valid: Boolean, val validationMessage: String? = null) :
        SubmissionAction()

    /** The background submit completed successfully. */
    data object Succeeded : SubmissionAction()

    /** The background submit threw; [message] is the user-facing reason. */
    data class Failed(val message: String) : SubmissionAction()

    /** The user dismissed an error without re-submitting. */
    data object Dismissed : SubmissionAction()
}

/**
 * Pure transition table for [SubmissionState]. Total over every (state, action) pair,
 * so no caller can drive the flow into an undefined combination.
 */
object SubmissionMachine {

    /** Pre-flight validation for a pasted/shared URL. Returns the user-facing error or null. */
    fun validate(url: String): String? {
        val value = url.trim()
        return when {
            value.isBlank() -> "Paste a link first."
            !value.startsWith("http://") && !value.startsWith("https://") ->
                "Only http and https links are supported."
            else -> null
        }
    }

    fun transition(state: SubmissionState, action: SubmissionAction): SubmissionState =
        when (action) {
            is SubmissionAction.Submit -> when {
                !action.valid -> SubmissionState.Error(
                    action.validationMessage ?: validate(action.url) ?: "That link is not supported.",
                )
                state is SubmissionState.Submitting -> state
                else -> SubmissionState.Submitting
            }
            // Success always resolves to idle, whichever state we were in — a late
            // success after a transient error must not leave a stale error on screen.
            SubmissionAction.Succeeded -> SubmissionState.Idle
            is SubmissionAction.Failed -> SubmissionState.Error(action.message)
            SubmissionAction.Dismissed -> SubmissionState.Idle
        }
}
