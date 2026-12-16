package org.francasio.sing.util

import android.content.Context
import android.os.Build
import android.util.Log

object DeviceHelper {
    private const val TAG = "AppleSing_Device"

    /**
     * Matches part numbers with dedicated Hexagon Tensor Processors (HTP):
     * - SM8350 .. SM8975 (888 through 8 Elite Gen 5/6 and Extreme)
     * - SM7325 .. SM7675 (778G up to 7+ Gen 3)
     * - SM6450 .. SM6475 (6 Gen 1, 6 Gen 3; excludes SM6375 6s Gen 3!)
     * - SC8380XP .. SC8480XP (Snapdragon X Elite / X2 Elite)
     */
    private val HTP_SOC_REGEX = Regex(
        """\b(?:S[MC]8[3-9]\d{2}|SM7[3-9]\d{2}|SM6[4-9]\d{2}|SC8[3-9]\d{2}|QC[SM][68]\d{3})""",
        RegexOption.IGNORE_CASE
    )

    fun getSystemProperty(key: String): String {
        return try {
            val c = Class.forName("android.os.SystemProperties")
            val get = c.getMethod("get", String::class.java)
            (get.invoke(null, key) as? String)?.trim() ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    internal fun getVersionName(context: Context, packageName: String): String? {
        val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(
                packageName,
                android.content.pm.PackageManager.PackageInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, 0)
        }
        return packageInfo.versionName
    }

    /** Raw version name for [packageName], or null when unavailable. */
    internal fun getRawVersionName(context: Context, packageName: String = context.packageName): String? =
        try {
            getVersionName(context, packageName)
        } catch (_: Throwable) {
            null
        }

    /**
     * Raw module version name: the module package first, falling back to the
     * context package only when the module package lookup fails.
     */
    internal fun getModuleRawVersionName(context: Context): String? =
        try {
            getVersionName(context, "org.francasio.sing")
        } catch (_: Throwable) {
            getRawVersionName(context)
        }

    /** Display form with the legacy leading `v`, e.g. `v1.3`. */
    fun getAppVersion(context: Context): String {
        return "v${getRawVersionName(context) ?: "1.0"}"
    }

    fun getSocCandidates(): List<String> = listOfNotNull(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null,
        getSystemProperty("ro.soc.model"),
        getSystemProperty("ro.vendor.qti.soc_model"),
        getSystemProperty("ro.board.platform"),
        getSystemProperty("ro.hardware.chipname"),
        getSystemProperty("ro.chipname"),
        Build.BOARD,
        Build.HARDWARE
    ).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private val rawIsQualcommWithHexagonHtp: Boolean by lazy {
        val hardware = Build.HARDWARE.lowercase()
        val board = Build.BOARD.lowercase()
        val socManufacturer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MANUFACTURER.lowercase()
        } else {
            getSystemProperty("ro.soc.manufacturer").lowercase()
        }

        val isQualcomm = hardware.contains("qcom") ||
                board.contains("qcom") ||
                socManufacturer.contains("qti") ||
                socManufacturer.contains("qualcomm") ||
                getSystemProperty("ro.hardware").lowercase().contains("qcom")

        if (!isQualcomm) return@lazy false

        val detected = getSocCandidates().any { candidate ->
            HTP_SOC_REGEX.containsMatchIn(candidate)
        }

        Log.i(TAG, "Hardware check: isQualcomm=$isQualcomm -> isHexagonHtp=$detected")
        detected
    }

    enum class HtpFp16Support {
        SUPPORTED,
        UNSUPPORTED,
        UNKNOWN
    }

    // Extracted from QNN libQnnHtp.so (2.52.0) DspInfo capability table (+45 = FP16).
    private val FP16_SUPPORTED_SOC_IDS = setOf(
        519, 536, 600, 601,           // SM8550 (8 Gen 2, V73)
        603, 604, 668, 688,           // QCS8550 (V73)
        538, 555, 709, 710,           // SC8380XP (X Elite, V73)
        532, 533, 534, 535,           // SA8255 (V73)
        557, 577, 696,                // SM8650 (8 Gen 3, V75)
        605, 606, 607, 695,           // SA8620P (V75)
        702,                          // V75 variant
        753,                          // SM8750 (8 Elite, V79)
        705, 706,                     // V79 variants
        693, 704, 730, 764, 770       // V81 / V85 variants
    )

    private val FP16_UNSUPPORTED_SOC_IDS = setOf(
        435, 450, 475, 497, 498, 501, 515, 575, 576,            // V68 mobile/IoT
        525, 554, 579, 608, 613, 638, 644, 687, 711, 739, 740,  // Cut-down V73 (SM6450/SM4450/SM7635/etc.)
        659, 686, 721,                                          // SM7750 (7 Gen 4, V73)
        619, 681,                                               // Cut-down V73 variants
        736, 737                                                // Cut-down V81 variants
    )

    private val FP16_SUPPORTED_SOC_PREFIXES = listOf(
        "SM8550", "QCS8550", "SC8380XP", "SA8255", "QCS9100",
        "SM8650", "SA8620P", "QCS8300",
        "SM8750", "SXR2330P",
        "SM8850", "SM8975"
    )

    private val FP16_UNSUPPORTED_SOC_PREFIXES = listOf(
        // V68
        "SM8350", "SM7325", "SM7350", "SM7315", "SM8295", "QCM6490", "QCS6490", "SA8540", "SC8280X",
        // Cut-down V73 (no HTP FP16 in libQnnHtp.so)
        "SM8635", "SM8735", "SM7675", "SM7635", "SM6650", "QCM6690",
        "SM7750", "SM6450", "SM4450", "SM7435", "SM7550"
    )

    fun getSocId(): Int? {
        for (path in listOf("/sys/devices/soc0/soc_id", "/sys/devices/system/soc/soc0/id")) {
            try {
                val raw = java.io.File(path).readText().trim()
                val id = raw.toIntOrNull()
                if (id != null && id > 0) return id
            } catch (_: Throwable) {
            }
        }
        return null
    }

    internal fun classifyHtpFp16Support(
        socId: Int?,
        socCandidates: List<String>,
        hexagonArch: String?,
        hmxSupport: Int
    ): HtpFp16Support {
        if (socId != null) {
            if (socId in FP16_UNSUPPORTED_SOC_IDS) return HtpFp16Support.UNSUPPORTED
            if (socId in FP16_SUPPORTED_SOC_IDS) return HtpFp16Support.SUPPORTED
        }

        for (candidate in socCandidates) {
            val upper = candidate.trim().uppercase()
            if (FP16_UNSUPPORTED_SOC_PREFIXES.any { upper.startsWith(it) }) {
                return HtpFp16Support.UNSUPPORTED
            }
            if (FP16_SUPPORTED_SOC_PREFIXES.any { upper.startsWith(it) }) {
                return HtpFp16Support.SUPPORTED
            }
        }

        if (hmxSupport == 0) return HtpFp16Support.UNSUPPORTED

        val archNum = hexagonArch?.trim()
            ?.removePrefix("V")
            ?.removePrefix("v")
            ?.toIntOrNull(16)
        if (archNum != null) {
            return when {
                archNum < 0x69 -> HtpFp16Support.UNSUPPORTED
                archNum >= 0x75 -> HtpFp16Support.SUPPORTED
                else -> HtpFp16Support.UNKNOWN
            }
        }

        return HtpFp16Support.UNKNOWN
    }

    private val rawHtpFp16Support: HtpFp16Support by lazy {
        val arch = try { NativeEnv.detectHexagonArch() } catch (_: Throwable) { null }
        val hmx = try { NativeEnv.detectHexagonHmxSupport() } catch (_: Throwable) { -1 }
        classifyHtpFp16Support(getSocId(), getSocCandidates(), arch, hmx)
    }

    /**
     * True when the best ONNX precision for this device's Hexagon HTP is
     * integer QDQ16: the device has an HTP, it is not pinned to the plain CPU
     * ORT path, and FP16 is either known-unsupported or not confirmed.
     *
     * This is deliberately the same rule the model picker uses to highlight
     * QDQ16, so the upgrade suggestion and the picker never disagree.
     */
    fun prefersQdq16Models(context: Context?): Boolean {
        if (!isQualcommWithHexagonHtp) return false
        if (context != null &&
            org.francasio.sing.provider.SingSettings.getQnnUnmappedSocMode(context) ==
            org.francasio.sing.provider.SingSettings.QNN_UNMAPPED_STANDARD_ORT
        ) {
            return false
        }
        return getHtpFp16Support(context) != HtpFp16Support.SUPPORTED
    }

    fun getHtpFp16Support(context: Context?): HtpFp16Support {
        if (!isQualcommWithHexagonHtp) return HtpFp16Support.UNSUPPORTED

        if (org.francasio.sing.provider.SingSettings.getForceHtpFp16SupportedState(context)) {
            return HtpFp16Support.SUPPORTED
        }
        if (org.francasio.sing.provider.SingSettings.getForceUnknownQcomSocState(context)) {
            return HtpFp16Support.UNSUPPORTED
        }

        org.francasio.sing.provider.SingSettings.getHtpFp16RuntimeSupported(context)?.let { supported ->
            return if (supported) HtpFp16Support.SUPPORTED else HtpFp16Support.UNSUPPORTED
        }

        return rawHtpFp16Support
    }

    val isQualcommWithHexagonHtp: Boolean
        get() {
            if (org.francasio.sing.provider.SingSettings.forceNoQnnSocState) {
                Log.d(TAG, "FORCE_NO_HTP_SOC_STATE active -> isQualcommWithHexagonHtp = false")
                return false
            }
            return rawIsQualcommWithHexagonHtp
        }
}