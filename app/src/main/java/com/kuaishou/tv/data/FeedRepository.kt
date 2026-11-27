package com.kuaishou.tv.data

import com.kuaishou.tv.data.history.WatchHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 视频流数据仓库（快手）。
 *
 * 职责：
 *  1. 分页拉取快手 GraphQL 推荐流（page 游标递增），按 id 去重累积
 *  2. 维护已加载视频列表，供沉浸式流上下切换
 *  3. 影视横屏优先（可开关）：服务端不支持过滤，端上多轮拉候选池 + 加权评分，
 *     把稀疏的横屏长视频捞到前面
 *  4. 历史/收藏回源：快手详情接口需验证码，用本地缓存的 playUrl 构造 VideoInfo
 */
class FeedRepository(private val api: FeedApi = FeedApi()) {

    private val videos = mutableListOf<VideoInfo>()
    private val seenIds = mutableSetOf<String>()
    private var isLoading = false
    private var pageCursor = 1

    /**
     * 影视横屏优先模式（TV 大屏优化）。
     *
     * 快手推荐流以竖屏为主（实测 20 条约 0 横屏），服务端无过滤参数。
     * 开启后采用「候选池 + tvScore 加权排序」：多轮拉候选，按评分降序投放，
     * 横屏/长视频/影视解说优先入流，竖屏短视频沉底兜底。
     */
    var landscapeOnly: Boolean = false

    /** 当前已加载的视频列表（只读快照） */
    fun currentList(): List<VideoInfo> = videos.toList()

    /** 是否正在加载 */
    fun isLoading(): Boolean = isLoading

    /**
     * 加载更多视频（追加到列表尾部）。
     * 开启 landscapeOnly 时多轮拉候选池按 tvScore 降序投放；
     * 关闭时按推荐流原顺序仅去重。
     * @return 本次新增的视频数量
     */
    suspend fun loadMore(targetCount: Int = 5): Result<Int> = withContext(Dispatchers.IO) {
        if (isLoading) return@withContext Result.success(0)
        isLoading = true
        // 记录最后一次网络错误：全部拉取失败时透传给 UI，避免只显示笼统的"没有加载到视频"
        var lastError: Throwable? = null
        try {
            if (!landscapeOnly) {
                var added = 0
                var round = 0
                while (added < targetCount && round < 3) {
                    round++
                    val result = api.getFeed(page = pageCursor++)
                    val batch = result.getOrNull()
                    if (batch == null) {
                        lastError = result.exceptionOrNull()
                        continue
                    }
                    for (video in batch) {
                        if (video.awemeId.isBlank() || !seenIds.add(video.awemeId)) continue
                        videos.add(video)
                        added++
                        if (added >= targetCount) break
                    }
                }
                // 一条都没加到且确有网络错误 → 把真实原因抛给 UI
                if (added == 0 && lastError != null) {
                    return@withContext Result.failure(lastError!!)
                }
                return@withContext Result.success(added)
            }

            // 开启模式：多轮拉候选池 + 加权排序
            val candidates = mutableSetOf<VideoInfo>()
            val rounds = 6
            repeat(rounds) {
                val result = api.getFeed(page = pageCursor++)
                val batch = result.getOrNull()
                if (batch == null) {
                    lastError = result.exceptionOrNull()
                    return@repeat
                }
                for (video in batch) {
                    if (video.awemeId.isBlank() || video.awemeId in seenIds) continue
                    candidates.add(video)
                }
            }

            if (candidates.isEmpty()) {
                if (lastError != null) return@withContext Result.failure(lastError!!)
                return@withContext Result.success(0)
            }

            val sorted = candidates.sortedWith(
                compareByDescending<VideoInfo> { it.tvScore() }
                    .thenBy { kotlin.random.Random.nextInt() }
            )

            var added = 0
            for (video in sorted) {
                if (added >= targetCount) break
                if (!seenIds.add(video.awemeId)) continue
                videos.add(video)
                added++
            }
            Result.success(added)
        } finally {
            isLoading = false
        }
    }

    /** 首次加载：清空后拉一批 */
    suspend fun loadInitial(): Result<Int> = withContext(Dispatchers.IO) {
        videos.clear()
        seenIds.clear()
        pageCursor = 1
        loadMore(8)
    }

    /** 按 ID 查找已加载的视频 */
    fun findById(id: String): VideoInfo? = videos.firstOrNull { it.awemeId == id }

    /**
     * 从本地观看历史缓存构造 VideoInfo（历史/收藏页播放用）。
     * 快手详情接口触发验证码，因此回源只能靠缓存的 playUrl。
     */
    fun resolveFromCache(history: WatchHistory): VideoInfo = VideoInfo(
        awemeId = history.awemeId,
        title = history.title,
        author = history.author,
        durationMs = history.durationMs,
        cover = history.cover,
        playUrl = history.playUrl,
        source = "local_cache",
    )

    /** 按 ID 从网络解析：快手不可用，保留接口兼容 */
    suspend fun resolveById(id: String): Result<VideoInfo> = api.resolveVideo(id)

    /** 把指定视频放到流首位（已存在则不动，避免重复） */
    fun prepend(video: VideoInfo) {
        if (seenIds.contains(video.awemeId)) {
            val idx = videos.indexOfFirst { it.awemeId == video.awemeId }
            if (idx > 0) {
                val item = videos.removeAt(idx)
                videos.add(0, item)
            }
        } else {
            seenIds.add(video.awemeId)
            videos.add(0, video)
        }
    }
}
