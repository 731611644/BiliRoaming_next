package me.iacn.biliroaming.hook

import android.net.Uri
import kotlinx.coroutines.*
import me.iacn.biliroaming.*
import me.iacn.biliroaming.API.*
import me.iacn.biliroaming.BiliBiliPackage.Companion.instance
import me.iacn.biliroaming.network.BiliRoamingApi.getAreaSearchBangumi
import me.iacn.biliroaming.utils.*
import org.json.JSONObject

/**
 * 9.23 搜索页港澳台/泰/陆 tab。
 *
 * 9.23 把搜索页重写成了 Compose（kntr.app.search.*），旧的
 * BiliMainSearchResultFragment / k1j 适配器 / PagerSlidingTabStrip / PageTypes 枚举
 * 都不再参与渲染，所以「往枚举或适配器里塞 tab」在 9.23 上不会有任何效果。
 *
 * 9.23 的 tab 列表只有一个来源：SearchResultStateMachine 遍历
 * KSearchAllResponse.getNav() 生成 tab，元素类型是
 * com.bapis.bilibili.polymer.app.search.v1.q0
 * 字段：a=name  b=total  c=pages  d=type  e=showMore
 *
 * 点击 tab 时会请求 KSearchMoss.searchByType(type=d)，而各区域的伪 type 服务端
 * 不认识，因此必须在这里接管：挂起原协程 → 自己用 REST 接口取区域数据 →
 * 转成 K 版响应 → resume 回去。
 */
class SearchAreaTabHook(classLoader: ClassLoader) : BaseHook(classLoader) {

    private data class Area(
        val area: String,
        val text: String,
        val type: String,
        val typeStr: String
    )

    companion object {
        // 伪 type 沿用上游旧链路的取值，解析服务器按这套识别区域
        private val AREA_TYPES = mapOf(
            1919 to Area("hk", "港", "7", "bangumi"),
            810 to Area("tw", "台", "7", "bangumi"),
            364364 to Area("hk", "港(影)", "8", "movie"),
            889464 to Area("tw", "台(影)", "8", "movie"),
            // 泰区数据由 getAreaSearchBangumi 内部自动分流到 getThailandSearchBangumi，
            // 请求参数与返回解析均为现成实现，此处只需登记 type 即可。
            // 当前几家解析服务器均无可用泰区数据（返回国际版 id，国内站查不到），
            // 故点开可能为空；待有支持泰区的服务器后，仅需在设置里更换 th_server，无需改代码。
            114 to Area("th", "泰", "7", "bangumi"),
            931 to Area("cn", "陆(影)", "8", "movie"),
            514 to Area("cn", "陆", "7", "bangumi"),
        )
    }

    @Volatile
    private var enabled = false

    override fun startHook() {
        enabled = sPrefs.getBoolean("main_func", false)
    }

    override fun lateInitHook() {
        if (!enabled) return
        runCatching { installTabHook() }.onFailure { Log.e(it) }
    }

    private fun installTabHook() {
        val extras = AREA_TYPES.filter { (_, area) ->
            !sPrefs.getString(area.area + "_server", null).isNullOrBlank() &&
                    sPrefs.getBoolean("search_area_" + area.typeStr, false)
        }.entries.distinctBy { it.value.text }
        if (extras.isEmpty()) return

        val respCls = "com.bapis.bilibili.polymer.app.search.v1.KSearchAllResponse"
            .findClassOrNull(mClassLoader) ?: return
        val navCls = "com.bapis.bilibili.polymer.app.search.v1.q0"
            .findClassOrNull(mClassLoader) ?: return

        val nameField = navCls.getDeclaredField("a").apply { isAccessible = true }
        val totalField = navCls.getDeclaredField("b").apply { isAccessible = true }
        val pagesField = navCls.getDeclaredField("c").apply { isAccessible = true }
        val typeField = navCls.getDeclaredField("d").apply { isAccessible = true }
        val moreField = navCls.getDeclaredField("e").apply { isAccessible = true }
        val navCtor = navCls.getDeclaredConstructor().apply { isAccessible = true }

        respCls.hookAfterMethod("getNav") { param ->
            runCatching {
                @Suppress("UNCHECKED_CAST")
                val base = param.result as? List<Any?> ?: return@hookAfterMethod
                val types = base.mapNotNull {
                    runCatching { typeField.getInt(it) }.getOrNull()
                }
                if (extras.all { types.contains(it.key) }) return@hookAfterMethod
                val list = ArrayList<Any?>(base)
                for ((key, area) in extras) {
                    if (types.contains(key)) continue
                    val nav = navCtor.newInstance()
                    nameField.set(nav, area.text)
                    typeField.setInt(nav, key)
                    totalField.setInt(nav, 0)
                    pagesField.setInt(nav, 0)
                    moreField.setInt(nav, 0)
                    list.add(nav)
                }
                param.result = list
                Log.d("search-area-tab: 已加入 ${extras.size} 个港澳台 tab")
            }.onFailure { Log.e(it) }
        }

        hookSearchByType()
    }

    // 挂起标志在运行时就是 CoroutineSingletons.COROUTINE_SUSPENDED 这个枚举单例，
    // IntrinsicsKt.getCOROUTINE_SUSPENDED() 在 9.23 里已被 R8 内联掉，取不到。
    private fun coroutineSuspended(): Any? = runCatchingOrNull {
        "kotlin.coroutines.intrinsics.CoroutineSingletons".findClassOrNull(mClassLoader)
            ?.getStaticObjectField("COROUTINE_SUSPENDED")
    }

    /**
     * 伪 type（1919/810/364364/889464/114/931/514）服务端不认识，必须由模块自己取区域数据。
     * 命中伪 type 时返回 COROUTINE_SUSPENDED 挂起原请求，取到数据后再 resume。
     */
    private fun hookSearchByType() {
        val mossCls = "com.bapis.bilibili.polymer.app.search.v1.KSearchMoss"
            .findClassOrNull(mClassLoader) ?: return
        val reqCls = "com.bapis.bilibili.polymer.app.search.v1.KSearchByTypeRequest"
            .findClassOrNull(mClassLoader) ?: return
        val respCls = "com.bapis.bilibili.polymer.app.search.v1.KSearchByTypeResponse"
            .findClassOrNull(mClassLoader) ?: return
        val suspended = coroutineSuspended() ?: return

        mossCls.hookAllMethods(
            "searchByType",
            object : de.robv.android.xposed.XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val request = param.args.firstOrNull { reqCls.isInstance(it) } ?: return
                        val type = request.callMethodAs<Int>("getType")
                        val area = AREA_TYPES[type] ?: return
                        if (!sPrefs.getBoolean("search_area_" + area.typeStr, false)) return
                        if (sPrefs.getString(area.area + "_server", null).isNullOrBlank()) return

                        val continuation = param.args.lastOrNull {
                            it != null && it.javaClass.methods.any { m ->
                                m.name == "resumeWith" && m.parameterTypes.size == 1
                            }
                        } ?: return

                        val keyword = request.callMethodAs<String>("getKeyword")
                        val pagination = runCatchingOrNull { request.callMethod("getPagination") }
                        val next = runCatchingOrNull {
                            pagination?.callMethodAs<String>("getNext")
                        }?.takeIf { it.isNotEmpty() } ?: "1"
                        val pageSize = runCatchingOrNull {
                            pagination?.callMethodAs<Int>("getPageSize")
                        } ?: 20
                        val playerArgs = runCatchingOrNull { request.callMethod("getPlayerArgs") }
                        val fnval = runCatchingOrNull {
                            playerArgs?.callMethodAs<Long>("getFnval")
                        } ?: 0L
                        val fnver = runCatchingOrNull {
                            playerArgs?.callMethodAs<Long>("getFnver")
                        } ?: 0L
                        val qn = runCatchingOrNull {
                            playerArgs?.callMethodAs<Long>("getQn")
                        } ?: 0L

                        param.result = suspended
                        Log.d("search-area-tab: type=$type area=${area.area} kw=$keyword pn=$next")
                        MainScope().launch {
                            val result = runCatching {
                                withContext(Dispatchers.IO) {
                                    val old = buildAreaSearchByType(
                                        keyword, next, pageSize, fnval, fnver, qn, area.area, area.type
                                    ) ?: return@withContext null
                                    decodeKResponse(respCls, old.toByteArray())
                                }
                            }.onFailure { Log.e(it) }.getOrNull()
                            // 取不到数据（如泰区服务器未实现该路径）时回一个空响应，不能回 Result.failure。
                            // 客户端切换 tab 时会先用 searchAll 数据作为占位，只有拿到「成功」结果才替换；
                            // 回失败则占位不被替换，表现为该 tab 一直显示与「综合」相同的内容。
                            // 回「成功且 0 条」才会正确显示「暂无搜索结果」。
                            val payload = result ?: emptyResponse(respCls)
                            // 模块与 App 各有一份 Kotlin 标准库，Result/Continuation 类型不能直接混用，
                            // 这里按字节码签名（resumeWith(Object)）反射调用，Result 的打包值就是值本身。
                            runCatching {
                                continuation.javaClass
                                    .getMethod("resumeWith", Any::class.java)
                                    .invoke(
                                        continuation,
                                        payload ?: Result.failure<Any?>(
                                            IllegalStateException("area search failed")
                                        )
                                    )
                            }.onFailure { Log.e(it) }
                        }
                    } catch (t: Throwable) {
                        Log.e(t)
                    }
                }
            })
    }

    /** 用 kotlinx ProtoBuf 把旧版 javalite 响应按 K 版 schema 解出来（同一份 proto，字段号一致）。 */
    private fun decodeKResponse(cls: Class<*>, bytes: ByteArray): Any? {
        val formatCls = "kotlinx.serialization.protobuf.ProtoBuf".findClassOrNull(mClassLoader)
            ?: return null
        val format = formatCls.getStaticObjectField("Default") ?: return null
        val serializer = cls.getStaticObjectField("Companion")?.callMethod("serializer")
            ?: return null
        return format.callMethod("decodeFromByteArray", serializer, bytes)
    }

    /**
     * 构造一个"空结果"的 K 版响应。
     * proto3 的所有字段都有默认值，解码零字节即可得到 items 为空列表的实例。
     * 兜底：若无参构造存在则直接 new，仍失败返回 null（调用方会退回失败结果）。
     */
    private fun emptyResponse(cls: Class<*>): Any? =
        runCatchingOrNull { decodeKResponse(cls, ByteArray(0)) }
            ?: runCatchingOrNull {
                cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            }

    private fun buildAreaSearchByType(
        keyword: String,
        pn: String,
        ps: Int,
        fnval: Long,
        fnver: Long,
        qn: Long,
        area: String,
        type: String
    ): SearchByTypeResponse? {
        val query = mapOf(
            "access_key" to (instance.accessKey ?: ""),
            "fnval" to fnval.toString(),
            "fnver" to fnver.toString(),
            "qn" to qn.toString(),
            "pn" to pn,
            "ps" to ps.toString(),
            "keyword" to keyword,
        )
        val jsonContent = getAreaSearchBangumi(query, area, type)?.toJSONObject()
            ?: return null
        checkErrorToast(jsonContent, true)
        val newData = jsonContent.optJSONObject("data") ?: return null

        fun ReasonStyleKt.Dsl.reconstructFrom(json: JSONObject) = json.run {
            text = optString("text")
            textColor = optString("text_color")
            textColorNight = optString("text_color_night")
            bgColor = optString("bg_color")
            bgColorNight = optString("bg_color_night")
            borderColor = optString("border_color")
            borderColorNight = optString("border_color_night")
            bgStyle = optInt("bg_style")
        }

        fun EpisodeKt.Dsl.reconstructFrom(json: JSONObject) = json.run {
            uri = optString("uri")
            param = optString("param")
            index = optString("index")
            for (badge in optJSONArray("badges").orEmpty())
                badges += reasonStyle { reconstructFrom(badge) }
            position = optInt("position")
        }

        fun EpisodeNewKt.Dsl.reconstructFrom(json: JSONObject) = json.run {
            title = optString("title")
            uri = optString("uri")
            param = optString("param")
            isNew = optInt("is_new")
            for (badge in optJSONArray("badges").orEmpty())
                badges += reasonStyle { reconstructFrom(badge) }
            this@reconstructFrom.type = optInt("type")
            position = optInt("position")
            cover = optString("cover")
            label = optString("label")
        }

        fun WatchButtonKt.Dsl.reconstructFrom(json: JSONObject) = json.run {
            title = optString("title")
            link = optString("link")
        }

        fun CheckMoreKt.Dsl.reconstructFrom(json: JSONObject) = json.run {
            content = optString("content")
            uri = optString("uri")
        }

        fun FollowButtonKt.Dsl.reconstructFrom(json: JSONObject) = json.run {
            icon = optString("icon")
            optJSONObject("texts")?.let { o ->
                o.keys().asSequence().associateWith { o.opt(it)?.toString() ?: "" }
            }?.let { texts.putAll(it) }
            statusReport = optString("status_report")
        }

        fun SearchBangumiCardKt.Dsl.reconstructFrom(json: JSONObject) = json.run {
            title = optString("title")
            cover = optString("cover")
            mediaType = optInt("media_type")
            playState = optInt("play_state")
            this@reconstructFrom.area = optString("area")
            style = optString("style")
            styles = optString("styles")
            cv = optString("cv")
            rating = optDouble("rating")
            vote = optInt("vote")
            target = optString("target")
            staff = optString("staff")
            prompt = optString("prompt")
            ptime = optLong("ptime")
            seasonTypeName = optString("season_type_name")
            for (episode in optJSONArray("episodes").orEmpty())
                episodes += episode { reconstructFrom(episode) }
            isSelection = optInt("is_selection")
            isAtten = optInt("is_atten")
            label = optString("label")
            seasonId = optLong("season_id")
            outName = optString("out_name")
            outIcon = optString("out_icon")
            outUrl = optString("out_url")
            for (badge in optJSONArray("badges").orEmpty())
                badges += reasonStyle { reconstructFrom(badge) }
            isOut = optInt("is_out")
            for (episodeNew in optJSONArray("episodes_new").orEmpty())
                episodesNew += episodeNew { reconstructFrom(episodeNew) }
            optJSONObject("watch_button")?.let {
                watchButton = watchButton { reconstructFrom(it) }
            }
            selectionStyle = optString("selection_style")
            optJSONObject("check_more")?.let {
                checkMore = checkMore { reconstructFrom(it) }
            }
            optJSONObject("follow_button")?.let {
                followButton = followButton { reconstructFrom(it) }
            }
            optJSONObject("style_label")?.let {
                styleLabel = reasonStyle { reconstructFrom(it) }
            }
            for (badgeV2 in optJSONArray("badges_v2").orEmpty())
                badgesV2 += reasonStyle { reconstructFrom(badgeV2) }
            stylesV2 = optString("styles_v2")
        }

        fun SearchItemKt.Dsl.reconstructFrom(json: JSONObject) = json.run {
            uri = optString("uri")
            param = optString("param")
            goto = optString("goto")
            linkType = optString("link_type")
            position = optInt("position")
            trackId = optString("track_id")
            bangumi = searchBangumiCard { reconstructFrom(json) }
        }

        val pages = newData.optInt("pages")
        var page = pn.toIntOrNull() ?: 1
        val response = searchByTypeResponse {
            this.pages = pages
            this.keyword = keyword
            // 解析服务器会在结果首位插一张自制公告卡（atri.ink 用 badge=公告，
            // pre-s 用无 goto + 指向自家门户的链接），它不是搜索结果。
            // 判据取保守双条件，换别的服务器也不会误伤真实条目。
            fun isServerNotice(json: JSONObject): Boolean {
                if (json.optString("badge") == "公告") return true
                if (json.optString("goto").isNotEmpty()) return false
                return listOf("goto_url", "link", "uri", "cover").any { key ->
                    val host = runCatching { Uri.parse(json.optString(key)).host }.getOrNull()
                        ?: return@any false
                    !host.endsWith("bilibili.com") && !host.endsWith("b23.tv") &&
                            !host.endsWith("hdslb.com")
                }
            }

            for (json in newData.optJSONArray("items").orEmpty()) {
                if (json.optInt("Offset", -1) != -1)
                    json.remove("follow_button")
                if (isServerNotice(json)) continue
                items += searchItem { reconstructFrom(json) }
            }
            if (page < pages)
                pagination = paginationReply { next = (++page).toString() }
        }
        return response
    }
}
