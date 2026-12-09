package com.android.systemui.axdynamicbar.data.source

import org.json.JSONException
import org.json.JSONObject

/** Reads the display data in HyperOS focus notifications for the existing island renderer. */
internal object HyperOsFocusNotificationParser {
    const val EXTRA_PARAMS = "miui.focus.param"
    const val EXTRA_CUSTOM_PARAMS = "miui.focus.param.custom"
    const val EXTRA_TICKER = "miui.focus.ticker"
    const val EXTRA_PICTURES = "miui.focus.pics"
    const val EXTRA_CUSTOM_VIEW = "miui.focus.rv"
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
        val priority: Int? = null,
        val timer: Timer? = null,
        val aodTitle: String? = null,
        val tickerPicture: String? = null,
        val tickerPictureDark: String? = null,
    )

    data class Timer(
        val whenMillis: Long,
        val systemCurrentMillis: Long?,
        val countsDown: Boolean,
        val running: Boolean,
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
        val smallIsland = island?.optJSONObject("smallIslandArea")
        val digits = bigIsland?.optJSONObject("sameWidthDigitInfo")
            ?: smallIsland?.optJSONObject("sameWidthDigitInfo")
        val highlightInfo = params.optJSONObject("highlightInfo")
        val animTextInfo = params.optJSONObject("animTextInfo")
        val timerInfo = digits?.optJSONObject("timerInfo")
            ?: highlightInfo?.optJSONObject("timerInfo")
            ?: animTextInfo?.optJSONObject("timerInfo")
            ?: params
        val timerWhen = timerInfo.optLong("timerWhen", 0).takeIf { it > 0 }
        val timer = if (timerWhen != null && timerInfo.has("timerType")) {
            val type = timerInfo.optInt("timerType")
            Timer(
                whenMillis = timerWhen,
                systemCurrentMillis = timerInfo.optLong("timerSystemCurrent", 0).takeIf { it > 0 },
                countsDown = type < 0,
                running = type == -3 || type == -1 || type == 1 || type == 3,
            )
        } else null
        val left = bigIsland?.optJSONObject("imageTextInfoLeft")?.optJSONObject("textInfo")
        val right = bigIsland?.optJSONObject("imageTextInfoRight")?.optJSONObject("textInfo")
        val centralText = bigIsland?.optJSONObject("textInfo")
        val progressText = bigIsland?.optJSONObject("progressTextInfo")
        val progressLabel = progressText?.optJSONObject("textInfo")
        val legacyTicker = params.readText("ticker") ?: ticker?.trim()?.takeIf { it.isNotEmpty() }
        val scene = params.readText("scene")
        val businessScene = scene == "foodDelivery" || scene == "carHailing"
        val smallText = smallIsland?.optJSONObject("textInfo")
        val islandText = listOfNotNull(centralText, right, progressLabel, left, smallText, digits).flatMap {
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
        // The stock clock puts the running or paused strings alongside its timer data.
        val timerText = timer?.let {
            highlightInfo.readText("subContent") ?: root.readText("content")
        }
        val timerCaption = timer?.let {
            animTextInfo.readText("content") ?: root.readText("ticker")
        }
        val text = textBlocks.firstNotNullOfOrNull { it.readText("content") }
            ?: timerText
            ?: listOfNotNull(params.readText("desc1"), params.readText("desc2")).joinToString("丨")
        val compact =
            (centralText.readText("title")
                    ?: right.readText("title")
                    ?: progressLabel.readText("title")
                    ?: smallText.readText("title")
                    ?: timerCaption
                    ?: legacyTicker
                    ?: left.readText("title")
                    ?: title.takeIf { businessScene })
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
        // HyperOS supplies a default island for the legacy delivery and ride templates.
        val businessActivity = businessScene &&
            (title.isNotEmpty() || text.isNotEmpty() || compact.isNotEmpty() || progress != null ||
                timer != null)
        val requestsIsland = property in 0..2 || (bigIsland?.length() ?: 0) > 0 ||
            (smallIsland?.length() ?: 0) > 0 || legacyActivity || businessActivity || timer != null
        if (
            title.isEmpty() && text.isEmpty() && compact.isEmpty() && islandText.isEmpty() && progress == null &&
                !requestsIsland
        ) {
            return null
        }
        val islandTimeout =
            island?.optInt("islandTimeout", 0)?.takeIf { it > 0 }
                ?: if (property == 0) 5 else null
        val timeoutMinutes = params.optInt("timeout", 0)
        val cardTimeout = when {
            timeoutMinutes < 0 -> 5
            timeoutMinutes > 0 -> (timeoutMinutes * 60L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            else -> null
        }
        val timeout = listOfNotNull(islandTimeout, cardTimeout).minOrNull()
        return Update(
            sequence, false, title, text, compact, progress, timeout, islandText, requestsIsland,
            priority = island?.optInt("islandPriority", -1)?.takeIf { it in 0..2 },
            timer = timer,
            aodTitle = params.readText("aodTitle"),
            tickerPicture = params.readPictureKey("tickerPic"),
            tickerPictureDark = params.readPictureKey("tickerPicDark"),
        )
    }

    private fun JSONObject.readPictureKey(key: String): String? =
        readText(key)?.takeIf { it.length <= 128 && it.startsWith("miui.focus.pic_") }

    private fun JSONObject?.readText(key: String): String? =
        (this?.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
}
