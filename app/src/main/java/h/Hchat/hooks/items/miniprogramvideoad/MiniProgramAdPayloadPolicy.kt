package h.Hchat.hooks.items.miniprogramvideoad

import org.json.JSONArray
import org.json.JSONObject

/**
 * 小程序激励广告桥接 JSON 策略：
 * 1. 中和微信 8.0.81 WeHot 自研广告实验分流（use_inner_ad_traffic -> 0），让广告统一走 WAAppAd.js 拦截入口；
 * 2. 兼容模式 / 回退场景下，将 MB 与原始广告下发的 reranking_ext_info.rewarded_time 缩短为 1 秒。
 */
internal object MiniProgramAdPayloadPolicy {
    const val MB_SET_AD_DATA = "mbAd_WeAppRewardAd_SetAdData"
    private const val MAX_PAYLOAD_CHARS = 2 * 1024 * 1024
    private val REWARD_CREATIVE_SIZES = setOf(559, 560, 910, 2407)

    fun rewriteBridgeCallback(payload: String, neutralizeWeHot: Boolean = true): String? {
        if (payload.length > MAX_PAYLOAD_CHARS) return null
        val maybeWeHot = neutralizeWeHot && payload.contains("use_inner_ad_traffic")
        val maybeAdInfo = payload.contains("advertisement_info")
        if (!maybeWeHot && !maybeAdInfo) return null
        return runCatching {
            val root = JSONObject(payload)
            var changed = false
            if (maybeWeHot && rewriteWeHotContainer(root, 0)) {
                changed = true
            }
            if (maybeAdInfo) {
                val status = root.opt("errMsg") as? String
                if (status != null && status.endsWith(":ok") && root.has("clientInfo")) {
                    if (rewriteCallbackData(root, 0)) {
                        changed = true
                    }
                }
            }
            if (changed) root.toString() else null
        }.getOrNull()
    }

    private fun rewriteWeHotContainer(obj: JSONObject, depth: Int): Boolean {
        if (depth >= 5) return false
        var changed = false
        if (neutralizeTrafficFlag(obj, "use_inner_ad_traffic")) {
            changed = true
        }
        val exptInfo = obj.optJSONObject("traffic_expt_info")
        if (exptInfo != null && neutralizeTrafficFlag(exptInfo, "use_inner_ad_traffic")) {
            changed = true
        }
        for (key in listOf("data", "real_resp")) {
            if (!obj.has(key)) continue
            val raw = obj.opt(key)
            val nested = when (raw) {
                is JSONObject -> raw
                is String -> {
                    if (!raw.contains("use_inner_ad_traffic")) continue
                    runCatching { JSONObject(raw) }.getOrNull() ?: continue
                }
                else -> continue
            }
            if (rewriteWeHotContainer(nested, depth + 1)) {
                obj.put(key, if (raw is String) nested.toString() else nested)
                changed = true
            }
        }
        return changed
    }

    private fun neutralizeTrafficFlag(obj: JSONObject, key: String): Boolean {
        if (!obj.has(key) || obj.isNull(key)) return false
        val value = obj.opt(key)
        val shouldZero = when (value) {
            is Number -> value.toInt() != 0
            is Boolean -> value
            is String -> value.trim().let { it == "1" || it.equals("true", ignoreCase = true) }
            else -> false
        }
        if (!shouldZero) return false
        obj.put(key, 0)
        return true
    }

    private fun rewriteCallbackData(parent: JSONObject, depth: Int): Boolean {
        if (depth >= 3) return false
        val raw = parent.opt("data")
        val data = when (raw) {
            is JSONObject -> raw
            is String -> runCatching { JSONObject(raw) }.getOrNull() ?: return false
            else -> return false
        }
        val ads = data.optJSONArray("advertisement_info")
        var changed = false
        if (ads != null) {
            if (ads.length() !in 1..16) return false
            for (index in 0 until ads.length()) {
                val ad = ads.optJSONObject(index) ?: continue
                val material = ad.opt("crt_size")?.toString()?.toIntOrNull()
                val rawRanking = ad.opt("reranking_ext_info")
                val ranking = when (rawRanking) {
                    is JSONObject -> rawRanking
                    is String -> runCatching { JSONObject(rawRanking) }.getOrNull() ?: continue
                    null, JSONObject.NULL -> JSONObject()
                    else -> continue
                }
                if (material !in REWARD_CREATIVE_SIZES && !ranking.has("rewarded_time")) continue
                val packet = JSONObject()
                    .put("mbId", "callback-policy")
                    .put("datas", JSONArray().put(ad))
                val rewritten = rewriteMbSetAdData(packet.toString()) ?: continue
                val adapted = JSONObject(rewritten).getJSONArray("datas").getJSONObject(0)
                ad.put("reranking_ext_info", adapted.get("reranking_ext_info"))
                changed = true
            }
        } else {
            changed = rewriteCallbackData(data, depth + 1)
        }
        if (changed) {
            parent.put("data", if (raw is String) data.toString() else data)
        }
        return changed
    }

    fun rewriteMbSetAdData(payload: String): String? {
        if (payload.length > MAX_PAYLOAD_CHARS) return null
        return runCatching {
            val json = JSONObject(payload)
            val ads = json.optJSONArray("datas") ?: return@runCatching null
            if (ads.length() !in 1..16 || !json.has("mbId") || json.isNull("mbId")) {
                return@runCatching null
            }
            var changed = false
            for (index in 0 until ads.length()) {
                val ad = ads.optJSONObject(index) ?: continue
                val identity = ad.opt("aid")
                if (identity !is String && identity !is Number) continue
                val identityNumber = identity.toString().toLongOrNull() ?: continue
                if (identityNumber <= 0) continue
                val material = when (val rawMaterial = ad.opt("crt_size")) {
                    is Number -> rawMaterial.toDouble()
                    is String -> rawMaterial.toDoubleOrNull()
                    else -> null
                } ?: continue
                if (!material.isFinite() || material <= 0) continue
                val raw = ad.opt("reranking_ext_info")
                val ranking = when (raw) {
                    null, JSONObject.NULL -> JSONObject()
                    is JSONObject -> raw
                    is String -> runCatching { JSONObject(raw) }.getOrNull() ?: continue
                    else -> continue
                }
                val existing = ranking.opt("rewarded_time")
                if (existing != null && existing != JSONObject.NULL) {
                    val seconds = when (existing) {
                        is Number -> existing.toDouble()
                        is String -> existing.toDoubleOrNull()
                        else -> null
                    } ?: continue
                    if (!seconds.isFinite() || seconds < 0 || (seconds > 0 && seconds <= 1)) continue
                }
                ranking.put("rewarded_time", 1)
                ad.put("reranking_ext_info", if (raw is JSONObject) ranking else ranking.toString())
                changed = true
            }
            if (changed) json.toString() else null
        }.getOrNull()
    }
}
