package com.kuaishou.tv.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 快手 Web GraphQL 接口封装 —— 2026 实测可用的主链路。
 *
 * 端点：https://www.kuaishou.com/graphql
 * 查询：visionNewRecoFeed（推荐流，page 分页有效）
 * 免签名 / 免 Cookie / 免登录，返回 photoUrl 直链（video/mp4，支持 Range）。
 *
 * 注意：快手 videoRatio = 宽/高（0.5625=9:16 竖屏，>1 为横屏）。
 * 视频详情接口 visionVideoDetail 触发验证码，故本类不提供网络单视频解析，
 * 历史/收藏回源由 FeedRepository 用本地缓存的 playUrl 兜底。
 */
class FeedApi {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        private const val GRAPHQL_URL = "https://www.kuaishou.com/graphql"
        private const val PC_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** 推荐流查询：覆盖 id/标题/时长/封面/直链/宽高比/作者 */
        private val FEED_QUERY = """
            query visionNewRecoFeed(${'$'}page: String) {
              visionNewRecoFeed(page: ${'$'}page) {
                result
                feeds {
                  photo {
                    __typename
                    ... on PhotoEntity {
                      id
                      caption
                      duration
                      coverUrl
                      photoUrl
                      videoRatio
                      likeCount
                      viewCount
                    }
                  }
                  author { id name }
                }
              }
            }
        """.trimIndent()
    }

    /**
     * 获取推荐信息流。
     * @param page 分页游标（字符串页码），不同页返回不同批次
     */
    suspend fun getFeed(page: Int = 1): Result<List<VideoInfo>> = withContext(Dispatchers.IO) {
        try {
            // 必须用 JsonObject 构造：Map<String, Any> 会把嵌套的 variables
            // 序列化成字符串 "{page=1}"，快手将返回 400 "Variables are invalid JSON."
            val payload = buildJsonObject {
                put("query", FEED_QUERY)
                put("variables", buildJsonObject {
                    put("page", page.toString())
                })
            }.toString()
            val request = Request.Builder()
                .url(GRAPHQL_URL)
                .header("User-Agent", PC_UA)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("Referer", "https://www.kuaishou.com/")
                .post(payload.toRequestBody(JSON_MEDIA))
                .build()

            val responseBody = client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val hint = resp.body?.string()?.take(80)?.replace('\n', ' ')
                    return@withContext Result.failure(
                        Exception("GraphQL HTTP ${resp.code}: ${hint ?: "无响应体"}")
                    )
                }
                resp.body?.string()
            } ?: return@withContext Result.failure(Exception("GraphQL 无响应"))

            val root = json.parseToJsonElement(responseBody).jsonObject
            // GraphQL errors 里若含 Need captcha 直接失败
            if (root["errors"]?.jsonArray?.isNotEmpty() == true) {
                val msg = root["errors"]?.jsonArray?.firstOrNull()?.jsonObject
                    ?.get("message")?.jsonPrimitive?.content ?: "未知错误"
                return@withContext Result.failure(Exception("GraphQL: $msg"))
            }

            val feeds = root["data"]?.jsonObject
                ?.get("visionNewRecoFeed")?.jsonObject
                ?.get("feeds")?.jsonArray
                ?: return@withContext Result.failure(Exception("推荐流为空"))

            val videos = feeds.mapNotNull { el ->
                val feed = el.jsonObject
                val photo = feed["photo"]?.jsonObject ?: return@mapNotNull null
                parsePhoto(photo, feed["author"]?.jsonObject)
            }.filter { !it.playUrl.isNullOrBlank() }

            Result.success(videos)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * 网络单视频解析 —— 快手详情接口触发验证码，不可用，直接返回失败。
     * 历史/收藏回源请用 FeedRepository.resolveFromCache()。
     */
    suspend fun resolveVideo(itemId: String): Result<VideoInfo> = withContext(Dispatchers.IO) {
        Result.failure(Exception("快手详情接口需验证码，请使用本地缓存回源"))
    }

    /** 把 GraphQL PhotoEntity 解析为 VideoInfo */
    private fun parsePhoto(photo: JsonObject, author: JsonObject?): VideoInfo {
        val id = str(photo, "id")
        val durationMs = photo["duration"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
        val ratio = photo["videoRatio"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0

        // videoRatio = 宽/高。换算为具体像素（以 1080 为基准边）
        val (width, height) = when {
            ratio <= 0 -> 0 to 0
            ratio >= 1 -> 1080 to (1080 / ratio).toInt()   // 横屏：宽 1080
            else -> (1080 * ratio).toInt() to 1080          // 竖屏：高 1080
        }

        return VideoInfo(
            awemeId = id,
            title = str(photo, "caption"),
            author = author?.let { str(it, "name") } ?: "",
            durationMs = durationMs,
            width = width,
            height = height,
            cover = photo["coverUrl"]?.jsonPrimitive?.content,
            playUrl = photo["photoUrl"]?.jsonPrimitive?.content,
            source = "kuaishou_graphql",
        )
    }

    /** 安全取字符串字段 */
    private fun str(obj: JsonObject, key: String): String =
        obj[key]?.jsonPrimitive?.content ?: ""
}
