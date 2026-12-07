package com.android.systemui.axdynamicbar.data.source

import org.json.JSONException
import org.json.JSONObject

/** Reads the display data in HyperOS focus notifications for the existing island renderer. */
internal object HyperOsFocusNotificationParser {
    const val EXTRA_PARAMS = "miui.focus.param"
    const val EXTRA_CUSTOM_PARAMS = "miui.focus.param.custom"
    const val EXTRA_TICKER = "miui.focus.ticker"
    private const val MAX_PAYLOAD_LENGTH = 32 * 1024

    data class Update(
        val sequence: Long?,
        val dismiss: Boolean,
        val title: String = "",
        val text: String = "",
        val compactText: String = "",
        val progress: Float? = null,
        val timeoutSeconds: Int? = null,
        val islandText: List<String> = emptyList(),
        val requestsIsland: Boolean = false,
    )

    fun parse(params: String?, customParams: String?, ticker: String? = null): Update? {
        val standard = parsePayload(params, ticker)
        if (standard?.dismiss == true || standard?.requestsIsland == true) return standard
        val custom = parsePayload(customParams, ticker)
        return if (custom?.dismiss == true || custom?.requestsIsland == true) custom else standard ?: custom
    }

    private fun parsePayload(encoded: String?, ticker: String?): Update? {
        if (encoded.isNullOrBlank() || encoded.length > MAX_PAYLOAD_LENGTH) return null
        val root =
            try {
                JSONObject(encoded)
            } catch (_: JSONException) {
                return null
            } catch (_: StackOverflowError) {
                // Android's JSON parser uses recursion for objects and arrays.
                return null
            }
        val params =
            if (root.has("param_v2")) root.optJSONObject("param_v2") ?: return null else root
        val island = params.optJSONObject("param_island")
        val sequence = params.optLong("sequence", -1L).takeIf { it >= 0L }
        if (params.optBoolean("cancel") || island?.optBoolean("dismissIsland") == true) {
            return Update(sequence = sequence, dismiss = true)
        }

        val bigIsland = island?.optJSONObject("bigIslandArea")
        val left = bigIsland?.optJSONObject("imageTextInfoLeft")?.optJSONObject("textInfo")
        val right = bigIsland?.optJSONObject("imageTextInfoRight")?.optJSONObject("textInfo")
        val centralText = bigIsland?.optJSONObject("textInfo")
        val progressText = bigIsland?.optJSONObject("progressTextInfo")
        val progressLabel = progressText?.optJSONObject("textInfo")
        val legacyTicker = params.readText("ticker") ?: ticker?.trim()?.takeIf { it.isNotEmpty() }
        val islandText = listOfNotNull(centralText, right, progressLabel, left).flatMap {
            listOfNotNull(it.readText("title"), it.readText("content"))
        }
        val textBlocks =
            listOfNotNull(
                params.optJSONObject("iconTextInfo"),
                params.optJSONObject("baseInfo"),
                params.optJSONObject("hintInfo"),
                params.optJSONObject("multiProgressInfo"),
                params,
                left,
                centralText,
                right,
            )
        val title = textBlocks.firstNotNullOfOrNull { it.readText("title") }.orEmpty()
        val text = textBlocks.firstNotNullOfOrNull { it.readText("content") }.orEmpty()
        val compact =
            (centralText.readText("title")
                    ?: right.readText("title")
                    ?: progressLabel.readText("title")
                    ?: legacyTicker
                    ?: left.readText("title"))
                .orEmpty()

        val legacyProgress = params.optInt("progress", -1)
        val legacyMax = params.optInt("progressCount", 0)
        val percent =
            sequenceOf(
                    progressText?.optJSONObject("progressInfo"),
                    params.optJSONObject("progressInfo"),
                    params.optJSONObject("multiProgressInfo"),
                )
                .firstNotNullOfOrNull { it?.optInt("progress", -1)?.takeIf { it in 0..100 } }
        val progress =
            when {
                percent != null -> percent / 100f
                legacyProgress >= 0 && legacyMax > 0 ->
                    (legacyProgress.toFloat() / legacyMax).coerceAtMost(1f)
                else -> null
            }
        val property = island?.optInt("islandProperty", -1) ?: -1
        val legacyActivity = legacyTicker != null &&
            (progress != null || params.optBoolean("updatable") || params.readText("orderId") != null)
        val requestsIsland = property in 0..2 || (bigIsland?.length() ?: 0) > 0 ||
            (island?.optJSONObject("smallIslandArea")?.length() ?: 0) > 0 || legacyActivity
        if (
            title.isEmpty() && text.isEmpty() && compact.isEmpty() && islandText.isEmpty() && progress == null &&
                !requestsIsland
        ) {
            return null
        }
        val timeout =
            island?.optInt("islandTimeout", 0)?.takeIf { it > 0 }
                ?: if (property == 0) 5 else null
        return Update(sequence, false, title, text, compact, progress, timeout, islandText, requestsIsland)
    }

    private fun JSONObject?.readText(key: String): String? =
        (this?.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
}
