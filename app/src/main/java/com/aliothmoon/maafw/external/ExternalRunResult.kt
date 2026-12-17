package com.aliothmoon.maafw.external

/** Business result and capture handoff proof are deliberately independent. */
data class ExternalRunResult(val success: Boolean, val drained: Boolean, val error: String = "")
