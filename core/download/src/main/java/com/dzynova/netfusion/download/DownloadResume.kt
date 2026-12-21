package com.dzynova.netfusion.download

/** Response length takes precedence when positive; otherwise retain probe size. */
internal fun resolveExpectedBytes(probeTotal: Long, reported: Long): Long =
    if (reported > 0L) reported else probeTotal

/**
 * A saved journal is reusable only with the original output and matching chunk geometry.
 * Fresh MediaStore items start empty; trusting their old completed-chunk list would leave
 * those ranges zero-filled.
 */
internal fun canResumeJournal(
    existing: Boolean,
    outputResumed: Boolean,
    sameGeometry: Boolean,
): Boolean = existing && outputResumed && sameGeometry
