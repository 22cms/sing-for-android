package org.francasio.sing

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.util.Log
import org.junit.runner.JUnitCore

/** Minimal runner: no test-service/UI framework dependency and no real model downloads. */
class AudioRegressionInstrumentation : Instrumentation() {
    private var qnnNumerical = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        qnnNumerical = arguments?.getString("qnn_numerical") == "true"
        start()
    }

    override fun onStart() {
        if (qnnNumerical) {
            val report = Bundle()
            try {
                QnnNumericalComparison.run(targetContext)
                report.putString("stream", "QNN numerical outputs saved in files/qnn_numerical")
                finish(Activity.RESULT_OK, report)
            } catch (error: Throwable) {
                Log.e("SingQnnNumerical", "Comparison failed", error)
                report.putString("stream", error.stackTraceToString())
                finish(Activity.RESULT_CANCELED, report)
            }
            return
        }
        System.setProperty("sing.native.tests", "true")
        ProviderAccessTest.appContext = targetContext
        val result = JUnitCore.runClasses(
            AiStemSeparationEngineTest::class.java,
            NativeResamplerTest::class.java,
            VrChunkingTest::class.java,
            VrStreamingBoundaryTest::class.java,
            SettingsValidationTest::class.java,
            ProviderAccessTest::class.java
        )
        val report = Bundle().apply {
            putInt("tests", result.runCount)
            putInt("failures", result.failureCount)
            putString("stream", result.failures.joinToString("\n") { it.trace }.ifEmpty {
                "Passed ${result.runCount} audio regression tests on ${android.os.Build.SUPPORTED_ABIS.first()}"
            })
        }
        Log.i("SingRegression", report.getString("stream") ?: "")
        finish(if (result.wasSuccessful()) Activity.RESULT_OK else Activity.RESULT_CANCELED, report)
    }
}
