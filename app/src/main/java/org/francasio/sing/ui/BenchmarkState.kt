package org.francasio.sing.ui

/** UI state of the inference benchmark. */
data class BenchmarkUiState(
    val isRunning: Boolean = false,
    val result: BenchmarkResult? = null,
    val error: String? = null
)

data class BenchmarkResult(
    val rtf: Double,
    val totalMs: Double,
    val stftMs: Double,
    val nnMs: Double,
    val istftMs: Double,
    val threadCount: Int,
    val provider: String = "",
    val modelId: String = "",
    val audioFramesPerRun: Int = 0
)
