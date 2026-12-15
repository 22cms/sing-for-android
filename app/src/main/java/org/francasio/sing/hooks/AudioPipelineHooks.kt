package org.francasio.sing.hooks

import io.github.libxposed.api.XposedInterface
import org.francasio.sing.audio.AudioFormatPolicy
import org.francasio.sing.audio.SingAudioProcessor
import org.francasio.sing.util.ReflectionUtils
import java.lang.reflect.Executable
import java.nio.ByteBuffer
import java.util.Collections
import java.util.WeakHashMap

/** Registers Apple Music eligibility and ExoPlayer audio-pipeline hooks. */
class AudioPipelineHooks(
    private val audioProcessorProvider: () -> SingAudioProcessor?,
    private val onSingModeChanged: (Boolean) -> Unit,
    private val registerHook: (Executable, (XposedInterface.Chain) -> Any?) -> Unit,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    private val audioProcessor: SingAudioProcessor?
        get() = audioProcessorProvider()

    private val sinkSingState = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    fun install(classLoader: ClassLoader) {
        hookVocalAttenuationState(classLoader)
        hookTrackEligibility(classLoader)
        hookAudioProcessorScaffolding(classLoader)
    }

    private fun hookMethod(
        executable: Executable,
        hooker: (XposedInterface.Chain) -> Any?
    ) = registerHook(executable, hooker)

    private fun isAllowedAudioFormat(mimeType: String?): Boolean =
        AudioFormatPolicy.isAllowedMime(mimeType)

    private fun hookVocalAttenuationState(cl: ClassLoader) {
        try {
            val companionClass = ReflectionUtils.findClass(
                "com.apple.android.music.playback.player.VocalAttenuationStateProvider\$Companion",
                cl
            )
            if (companionClass != null) {
                ReflectionUtils.findMethod(companionClass, "isDeviceSupported")?.let { m ->
                    hookMethod(m) { true }
                }
                ReflectionUtils.findMethod(companionClass, "isCodecInputSupported", String::class.java)?.let { m ->
                    hookMethod(m) { chain ->
                        val mime = chain.getArg(0) as? String
                        val allowed = isAllowedAudioFormat(mime)
                        logInfo("isCodecInputSupported(mime=$mime) -> $allowed")
                        allowed
                    }
                }
                logInfo("Hooked VocalAttenuationStateProvider.Companion (device=true, codec allowed on AAC/ALAC/AAC-HE only)")
            }
        } catch (e: Throwable) {
            logError("Failed to hook VocalAttenuationStateProvider.Companion", e)
        }
    }

    /**
     * 2. Hook playback/queue items to report isVocalAttenuationAllowed based on forceSongEligibility setting
     */
    private fun hookTrackEligibility(cl: ClassLoader) {
        val mediaItemClasses = listOf(
            "com.apple.android.music.model.BasePlaybackItem",
            "com.apple.android.music.playback.model.StoreMediaItem",
            "com.apple.android.music.playback.model.LibraryMediaItem",
            "com.apple.android.music.playback.model.RadioMediaItem"
        )
        for (clsName in mediaItemClasses) {
            try {
                val cls = ReflectionUtils.findClass(clsName, cl)
                if (cls != null) {
                    val eligibilityMethod = ReflectionUtils.findMethod(cls, "isVocalAttenuationAllowed")
                    ?: ReflectionUtils.findMethodBySignature(cls, java.lang.Boolean.TYPE)
                eligibilityMethod?.let { m ->
                        hookMethod(m) { chain ->
                            val isReady = audioProcessor?.isEngineReady == true
                            if (isReady && org.francasio.sing.provider.SingSettings.forceSongEligibility) {
                                true
                            } else {
                                chain.proceed()
                            }
                        }
                        logInfo("Hooked isVocalAttenuationAllowed on $clsName (forceSongEligibility togglable, guarded by isEngineReady)")
                    }
                }
            } catch (e: Throwable) {
                logError("Could not hook isVocalAttenuationAllowed on $clsName", e)
            }
        }
    }

    private fun hasPendingProcessorOutput(sinkObj: Any): Boolean {
        val outputs = ReflectionUtils.getObjectField(sinkObj, "outputBuffers") as? Array<*> ?: return false
        return outputs.any { (it as? ByteBuffer)?.hasRemaining() == true }
    }

    /**
     * Rebuilds DefaultAudioSink.activeAudioProcessors on the playback thread when Sing is
     * toggled. Returns true only when the switch was applied. Pending input/output buffers
     * belong to the old processor chain, so the switch is deferred until the sink is at a
     * safe buffer boundary; the caller must still run chain.proceed() so host state advances.
     */
    private fun tryRebuildAudioProcessors(sinkObj: Any, singEnabled: Boolean, ts: Long): Boolean {
        return try {
            val pendingInput = ReflectionUtils.getObjectField(sinkObj, "inputBuffer") as? ByteBuffer
            if (pendingInput?.hasRemaining() == true) return false

            var outputBuffer = ReflectionUtils.getObjectField(sinkObj, "outputBuffer") as? ByteBuffer
            if (outputBuffer?.hasRemaining() == true) {
                ReflectionUtils.callMethod(sinkObj, "writeBuffer", outputBuffer, ts)
                outputBuffer = ReflectionUtils.getObjectField(sinkObj, "outputBuffer") as? ByteBuffer
                if (outputBuffer?.hasRemaining() == true) return false
            }
            if (hasPendingProcessorOutput(sinkObj)) return false

            ReflectionUtils.callMethod(sinkObj, "setupAudioProcessors")
            // setupAudioProcessors is hooked too, but record the applied state here as
            // well so a failed/reflection-invoked setup cannot leave the state stale.
            sinkSingState[sinkObj] = singEnabled
            logInfo("Rebuilt activeAudioProcessors on playback thread (singEnabled=$singEnabled)")
            true
        } catch (t: Throwable) {
            logError("Error rebuilding audio processors in handleBuffer", t)
            false
        }
    }

    /**
     * 3. Hook VocalsAudioProcessor:
     *    - Force FORCE_DISABLE to false
     *    - Route audio frames through SingAudioProcessor (ONNX + STFT)
     *    - Neutralize PremResampleAudioProcessor so 24-bit Lossless never throws UnhandledAudioFormatException
     *    - Filter SVAudioRendererV2.createAudioProcessors to return [VocalsAudioProcessor] only
     */
    private fun hookAudioProcessorScaffolding(cl: ClassLoader) {
        try {
            val resampleClass = ReflectionUtils.findClass(
                "com.apple.android.music.playback.processors.PremResampleAudioProcessor",
                cl
            )
            val audioFormatClass = ReflectionUtils.findClass(
                "com.google.android.exoplayer2.audio.AudioProcessor\$AudioFormat",
                cl
            )
            if (resampleClass != null && audioFormatClass != null) {
                val notSetFormat = ReflectionUtils.getStaticObjectField(audioFormatClass, "NOT_SET")
                val configureMethod = ReflectionUtils.findMethod(resampleClass, "configure", audioFormatClass)
                if (configureMethod != null) {
                    hookMethod(configureMethod) { notSetFormat }
                    logInfo("Successfully neutralized PremResampleAudioProcessor.configure")
                }
            }
        } catch (e: Throwable) {
            logError("Failed to neutralize PremResampleAudioProcessor", e)
        }

        try {
            val rendererClass = ReflectionUtils.findClass(
                "com.apple.android.music.playback.renderer.SVAudioRendererV2",
                cl
            )
            if (rendererClass != null) {
                ReflectionUtils.findMethod(rendererClass, "createAudioProcessors")?.let { m ->
                    hookMethod(m) { chain ->
                        val array = chain.proceed() as? Array<*>
                        val vocalsProcessor = array?.firstOrNull { it != null && it.javaClass.name.contains("VocalsAudioProcessor") }
                        if (vocalsProcessor != null) {
                            val audioProcessorClass = ReflectionUtils.findClass(
                                "com.google.android.exoplayer2.audio.AudioProcessor",
                                cl
                            )
                            if (audioProcessorClass != null) {
                                @Suppress("UNCHECKED_CAST")
                                val newArray = java.lang.reflect.Array.newInstance(audioProcessorClass, 1) as Array<Any>
                                newArray[0] = vocalsProcessor
                                logInfo("SVAudioRendererV2.createAudioProcessors filtered to [VocalsAudioProcessor] only")
                                return@hookMethod newArray
                            }
                        }
                        array
                    }
                    logInfo("Successfully hooked SVAudioRendererV2.createAudioProcessors()")
                }

                ReflectionUtils.findMethod(rendererClass, "onPositionReset", java.lang.Long.TYPE, java.lang.Boolean.TYPE)?.let { m ->
                    hookMethod(m) { chain ->
                        val res = chain.proceed()
                        val processor = audioProcessor
                        if (processor?.isEnabled == true) {
                            logInfo("SVAudioRendererV2.onPositionReset triggered reset")
                            processor.reset()
                        }
                        res
                    }
                    logInfo("Successfully hooked SVAudioRendererV2.onPositionReset")
                }

                ReflectionUtils.findMethod(rendererClass, "render", java.lang.Long.TYPE, java.lang.Long.TYPE)?.let { m ->
                    hookMethod(m) { chain ->
                        val res = chain.proceed()
                        val processor = audioProcessor
                        if (processor?.needsBurst == true) {
                            processor.maybeBurstDecode(chain.thisObject)
                        }
                        res
                    }
                    logInfo("Successfully hooked SVAudioRendererV2.render for burst decoding")
                }
            }
        } catch (e: Throwable) {
            logError("Failed to hook SVAudioRendererV2", e)
        }

        try {
            val sinkClass = ReflectionUtils.findClass(
                "com.google.android.exoplayer2.audio.DefaultAudioSink",
                cl
            )
            if (sinkClass != null) {
                sinkClass.declaredConstructors.forEach { ctor ->
                    ctor.isAccessible = true
                    hookMethod(ctor) { chain ->
                        val res = chain.proceed()
                        try {
                            val sinkObj = chain.thisObject
                            val toIntProcessors = ReflectionUtils.getObjectField(sinkObj, "toIntPcmAvailableAudioProcessors") as? Array<*>
                            val vocalsProcessor = toIntProcessors?.firstOrNull { it != null && it.javaClass.name.contains("VocalsAudioProcessor") }
                            if (vocalsProcessor != null) {
                                val toFloatProcessors = ReflectionUtils.getObjectField(sinkObj, "toFloatPcmAvailableAudioProcessors") as? Array<*>
                                val floatResampler = toFloatProcessors?.firstOrNull { it != null && it.javaClass.name.contains("FloatResamplingAudioProcessor") }
                                val audioProcessorClass = ReflectionUtils.findClass("com.google.android.exoplayer2.audio.AudioProcessor", cl)
                                if (audioProcessorClass != null) {
                                    @Suppress("UNCHECKED_CAST")
                                    // ExoPlayer's packed high-resolution integer encoding IDs
                                    // are not Android AudioTrack encoding IDs. Retain its
                                    // converter until the sink itself supports integer output.
                                    val newToFloat = java.lang.reflect.Array.newInstance(audioProcessorClass, if (floatResampler != null) 2 else 1) as Array<Any>
                                    if (floatResampler != null) newToFloat[0] = floatResampler
                                    newToFloat[newToFloat.lastIndex] = vocalsProcessor
                                    ReflectionUtils.setObjectField(sinkObj, "toFloatPcmAvailableAudioProcessors", newToFloat)
                                    logInfo("Patched float PCM chain with format-preserving VocalsAudioProcessor")
                                }
                            }
                        } catch (t: Throwable) {
                            logError("Error patching DefaultAudioSink toFloat processors", t)
                        }
                        res
                    }
                }
                logInfo("Successfully hooked DefaultAudioSink constructors")

                ReflectionUtils.findMethod(sinkClass, "setupAudioProcessors")?.let { m ->
                    hookMethod(m) { chain ->
                        val res = chain.proceed()
                        val sinkObj = chain.thisObject
                        val singEnabled = audioProcessor?.isEnabled == true
                        var stateApplied = true
                        if (!singEnabled) {
                            try {
                                val active = ReflectionUtils.getObjectField(sinkObj, "activeAudioProcessors") as? Array<*>
                                if (active != null && active.any { it != null && it.javaClass.name.contains("VocalsAudioProcessor") }) {
                                    val audioProcessorClass = ReflectionUtils.findClass("com.google.android.exoplayer2.audio.AudioProcessor", cl)
                                    if (audioProcessorClass == null) {
                                        stateApplied = false
                                    } else {
                                        val kept = active.filter { it != null && !it.javaClass.name.contains("VocalsAudioProcessor") }
                                        active.filter { it != null && it.javaClass.name.contains("VocalsAudioProcessor") }
                                            .forEach { ReflectionUtils.callMethod(it!!, "flush") }
                                        @Suppress("UNCHECKED_CAST")
                                        val newActive = java.lang.reflect.Array.newInstance(audioProcessorClass, kept.size) as Array<Any>
                                        kept.forEachIndexed { idx, p -> newActive[idx] = p!! }
                                        ReflectionUtils.setObjectField(sinkObj, "activeAudioProcessors", newActive)
                                        ReflectionUtils.setObjectField(sinkObj, "outputBuffers", arrayOfNulls<ByteBuffer>(kept.size))
                                        ReflectionUtils.callMethod(sinkObj, "flushAudioProcessors")
                                    }
                                }
                            } catch (t: Throwable) {
                                stateApplied = false
                                logError("Error filtering VocalsAudioProcessor in setupAudioProcessors", t)
                            }
                        }
                        if (stateApplied) {
                            sinkSingState[sinkObj] = singEnabled
                        } else {
                            // Force a retry on the next handleBuffer boundary.
                            sinkSingState.remove(sinkObj)
                        }
                        res
                    }
                    logInfo("Successfully hooked DefaultAudioSink.setupAudioProcessors")
                }

                ReflectionUtils.findMethod(sinkClass, "handleBuffer", ByteBuffer::class.java, java.lang.Long.TYPE)?.let { m ->
                    hookMethod(m) { chain ->
                        val sinkObj = chain.thisObject
                        val singEnabled = audioProcessor?.isEnabled == true
                        // sinkSingState tracks the processor configuration actually installed
                        // in activeAudioProcessors. If the host has a partial input buffer or
                        // staged output, defer the rebuild and still proceed so ExoPlayer's
                        // own handleBuffer bookkeeping/timestamps stay in sync.
                        val ts = chain.getArg(1) as Long
                        if (sinkSingState[sinkObj] != singEnabled) {
                            tryRebuildAudioProcessors(sinkObj, singEnabled, ts)
                        }
                        val result = chain.proceed()
                        // If the host consumed a previously pending input buffer during
                        // this call, apply the deferred switch at the now-safe boundary.
                        if (result == true && sinkSingState[sinkObj] != singEnabled) {
                            tryRebuildAudioProcessors(sinkObj, singEnabled, ts)
                        }
                        result
                    }
                    logInfo("Successfully hooked DefaultAudioSink.handleBuffer for dynamic processor switching")
                }
            }
        } catch (e: Throwable) {
            logError("Failed to hook DefaultAudioSink constructors", e)
        }

        val processorClass = ReflectionUtils.findClass(
            "com.apple.android.music.playback.processors.VocalsAudioProcessor",
            cl
        )
        if (processorClass == null) {
            logInfo("Could not find VocalsAudioProcessor")
            return
        }

        val formatClass = ReflectionUtils.findClass(
            "com.google.android.exoplayer2.audio.AudioProcessor\$AudioFormat", cl
        )
        if (formatClass != null) {
            ReflectionUtils.findMethod(processorClass, "onConfigure", formatClass)?.let { method ->
                hookMethod(method) { chain ->
                    // Intentional: call the host onConfigure first so its own state
                    // (playerVocalAttenuationState/mode) is initialized exactly as before,
                    // then ignore the host's float output format and return the original
                    // input format. Returning the input format keeps the negotiated PCM
                    // encoding stable across Sing on/off processor-chain rebuilds; our
                    // queueInput/getOutput hooks handle both modes. Any UnhandledAudioFormatException
                    // from the host still propagates through proceed().
                    chain.proceed()
                    logInfo("VocalsAudioProcessor preserving PCM format: ${chain.getArg(0)}")
                    chain.getArg(0)
                }
            }
        }

        try {
            processorClass.declaredConstructors.forEach { ctor ->
                ctor.isAccessible = true
                hookMethod(ctor) { chain ->
                    val res = chain.proceed()
                    try {
                        ReflectionUtils.setBooleanField(chain.thisObject, "FORCE_DISABLE", false)
                        logInfo("Set VocalsAudioProcessor.FORCE_DISABLE = false")
                    } catch (e: Throwable) {
                        logError("Could not set FORCE_DISABLE", e)
                    }
                    res
                }
            }
        } catch (t: Throwable) {
            logError("Failed to hook VocalsAudioProcessor constructors", t)
        }

        try {
            ReflectionUtils.findMethod(processorClass, "queueInput", ByteBuffer::class.java)?.let { m ->
                hookMethod(m) { chain ->
                    val processorObj = chain.thisObject
                    val inputBuffer = chain.getArg(0) as ByteBuffer
                    val processor = audioProcessor
                    if (processor != null) {
                        processor.processQueueInput(processorObj, inputBuffer)
                    } else {
                        SingAudioProcessor.passThrough(processorObj, inputBuffer)
                    }
                    null
                }
            }
        } catch (t: Throwable) {
            logError("Failed to hook queueInput", t)
        }

        try {
            ReflectionUtils.findMethod(processorClass, "onFlush")?.let { m ->
                hookMethod(m) { chain ->
                    val res = chain.proceed()
                    val processor = audioProcessor
                    if (processor?.isEnabled == true) {
                        processor.reset()
                    }
                    res
                }
            }
        } catch (t: Throwable) {
            logError("Failed to hook onFlush", t)
        }

        try {
            ReflectionUtils.findMethod(processorClass, "onQueueEndOfStream")?.let { m ->
                hookMethod(m) { chain ->
                    val res = chain.proceed()
                    val processor = audioProcessor
                    if (processor?.isEnabled == true) {
                        processor.onEndOfStream()
                    }
                    res
                }
            }
        } catch (t: Throwable) {
            logError("Failed to hook onQueueEndOfStream", t)
        }

        try {
            ReflectionUtils.findMethod(processorClass, "getOutput")?.let { m ->
                hookMethod(m) { chain ->
                    val processor = audioProcessor
                    if (processor != null && processor.isEnabled && chain.thisObject.javaClass.name.contains("VocalsAudioProcessor")) {
                        val currentOutput = ReflectionUtils.getObjectField(chain.thisObject, "outputBuffer") as? ByteBuffer
                        if (currentOutput == null || !currentOutput.hasRemaining()) {
                            // drainPendingOutput writes into the processor's outputBuffer via
                            // replaceOutputBuffer. Always delegate to the host getOutput below:
                            // BaseAudioProcessor.getOutput() returns that buffer AND resets its
                            // outputBuffer field to EMPTY_BUFFER, which is required for isEnded().
                            processor.drainPendingOutput(chain.thisObject)
                        }
                    }
                    chain.proceed()
                }
            }
            logInfo("Successfully hooked VocalsAudioProcessor.getOutput for stream draining")
        } catch (t: Throwable) {
            logError("Failed to hook getOutput", t)
        }

        try {
            ReflectionUtils.findMethod(processorClass, "isEnded")?.let { m ->
                hookMethod(m) { chain ->
                    val processor = audioProcessor
                    if (processor != null && processor.isEnabled) {
                        chain.proceed() == true && processor.isEnded()
                    } else {
                        chain.proceed()
                    }
                }
            }
        } catch (t: Throwable) {
            logError("Failed to hook isEnded", t)
        }

        try {
            ReflectionUtils.findMethod(processorClass, "setLevel", java.lang.Float.TYPE)?.let { m ->
                hookMethod(m) { chain ->
                    val rawLevel = chain.getArg(0) as Float
                    audioProcessor?.vocalLevel = rawLevel
                    logInfo("VocalsAudioProcessor.setLevel: $rawLevel")
                    chain.proceed()
                }
            }
        } catch (t: Throwable) {
            logError("Failed to hook setLevel", t)
        }

        try {
            ReflectionUtils.findMethod(processorClass, "setMode", java.lang.Integer.TYPE)?.let { m ->
                hookMethod(m) { chain ->
                    val mode = chain.getArg(0) as Int
                    val enabled = (mode == 1)
                    val processor = audioProcessor
                    if (processor != null) {
                        processor.isEnabled = enabled
                    }
                    onSingModeChanged(enabled)
                    logInfo("VocalsAudioProcessor.setMode: mode=$mode (enabled=$enabled)")
                    return@hookMethod chain.proceed()
                }
            }
        } catch (t: Throwable) {
            logError("Failed to hook setMode", t)
        }

        logInfo("Hooked VocalsAudioProcessor successfully")
    }

}
