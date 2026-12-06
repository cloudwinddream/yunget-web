package com.yunget.app.data.network

import com.yunget.app.data.network.model.QuotaInfo
import com.yunget.app.data.network.model.ShareFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 百度网盘分享解析数据（xpan/share list 响应）。
 */
data class BaiduShareList(
    val title: String,
    val shareId: String,
    val uk: String,
    val files: List<ShareFile>
)

/**
 * 百度转存结果：转存后的新 fs_id + 新路径（locatedownload 用路径）。
 */
data class BaiduTransferResult(
    val fsId: String,
    val path: String
)

/** locatedownload 返回的一条 CDN/HTTP 候选。 */
data class BaiduCdnUrl(
    val url: String,
    val rank: Int,
    val encrypt: Int
)

/**
 * 明文 CDN 候选：HTTP Range 可以直接写盘，不需要在下载器里再做一层 AES 解密。
 * 只接受 encrypt=0 且 https；无明文候选时返回 null（宁可报错，也不给引擎喂密文链）。
 */
fun List<BaiduCdnUrl>.bestPlainCdnUrl(): String? {
    return asSequence()
        .filter { it.encrypt == 0 && it.url.startsWith("https://", ignoreCase = true) }
        .sortedBy { it.rank }
        .firstOrNull()
        ?.url
}

/**
 * 百度网盘 API 封装（OkHttp + Cookie 认证）：
 * 登录态 BDUSS 经 Cookie 携带；分享解析链路 share/verify → xpan/share → share/transfer → filemetas。
 * 全部基于抓包字段，错误码用 errno（0 表示成功）判定。
 */
class BaiduApi(
    private val clientProvider: () -> OkHttpClient = { HttpClients.apiClient() }
) {
    /** 每次请求动态获取全局客户端（忽略 SSL 开关切换即时生效） */
    private val client get() = clientProvider()

    private val formMediaType = "application/x-www-form-urlencoded".toMediaType()

    /** bdstoken 缓存（登录态内长期有效） */
    @Volatile
    private var cachedBdstoken: String? = null

    private data class BaiduIdentity(
        val uid: String,
        val uinfo: String,
        val sk: ByteArray
    )

    /** Cookie -> UID/uinfo/sk；uinfo 只在内存里缓存，不落库、不打印。 */
    private val identityCache = ConcurrentHashMap<String, BaiduIdentity>()

    /** locatedownload 的签名材料：sk 可能为空（uinfo 取不到时的降级形态）。 */
    private data class BaiduSigningMaterial(val uid: String, val sk: ByteArray)

    /** Cookie -> uid；CDN 模式只需要 uid 就能签名，不必依赖 `/api/report/user`。 */
    private val signingUidCache = ConcurrentHashMap<String, String>()

    // ---------- 账号 ----------

    /** 获取昵称（gettemplatevariable 的 username 字段）；失败返回 null */
    suspend fun fetchNickname(cookie: String): String? = withContext(Dispatchers.IO) {
        val result = templateVariable(cookie, """["username"]""") ?: return@withContext null
        result.optString("username").takeIf { it.isNotBlank() }
    }

    /** 获取 bdstoken（gettemplatevariable，带缓存） */
    suspend fun getBdstoken(cookie: String): String? = withContext(Dispatchers.IO) {
        cachedBdstoken?.takeIf { it.isNotBlank() }?.let { return@withContext it }
        val result = templateVariable(cookie, """["bdstoken"]""") ?: return@withContext null
        val token = result.optString("bdstoken").takeIf { it.isNotBlank() } ?: return@withContext null
        cachedBdstoken = token
        token
    }

    private suspend fun templateVariable(cookie: String, fields: String): JSONObject? =
        withContext(Dispatchers.IO) {
            val url = "https://pan.baidu.com/api/gettemplatevariable" +
                "?clienttype=0&app_id=${BaiduConstants.APP_ID}&web=1&fields=" +
                URLEncoder.encode(fields, "UTF-8")
            val request = Request.Builder()
                .url(url)
                .header("Cookie", cookie)
                .header("User-Agent", BaiduConstants.UA_WEB)
                .get()
                .build()
            runCatching {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val json = JSONObject(response.body?.string() ?: "{}")
                    if (json.optInt("errno") != 0) return@use null
                    json.optJSONObject("result")
                }
            }.getOrNull()
        }

    /** 获取当前账号 UID（gettemplatevariable 的 uk）。 */
    suspend fun fetchUid(cookie: String): String? = withContext(Dispatchers.IO) {
        val result = templateVariable(cookie, """["uk"]""") ?: return@withContext null
        result.optString("uk").trim().takeIf { it.isNotBlank() && it != "null" }
    }

    /**
     * 获取登录上报接口的 uinfo。
     *
     * 这是 BrowserEngine 的 sign_key，也是内核 encode_sk 的原文；
     * 不能把它当成 psign_sk，也不能把它直接当文本拼进 rand。
     */
    suspend fun fetchUinfo(cookie: String): String? = withContext(Dispatchers.IO) {
        val body = buildString {
            append("action=pc_uniyunguanjia_login&timestamp=")
            append(System.currentTimeMillis() / 1000)
        }
        val request = Request.Builder()
            .url("https://pan.baidu.com/api/report/user")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_WEB)
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .header("X-Requested-With", "XMLHttpRequest")
            .post(body.toRequestBody(formMediaType))
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val json = JSONObject(response.body?.string() ?: "{}")
                if (json.optInt("errno") != 0) return@use null
                json.optString("uinfo").takeIf { it.isNotBlank() }
            }
        }.getOrNull()
    }

    private suspend fun identity(cookie: String): BaiduIdentity? {
        identityCache[cookie]?.let { return it }
        // uid 命中即缓存：即便 uinfo 失败，locatedownload 的降级签名也能直接复用，不再重复请求。
        val uid = signingUidCache[cookie]
            ?: fetchUid(cookie)?.also { signingUidCache[cookie] = it }
            ?: return null
        val uinfo = fetchUinfo(cookie) ?: return null
        val sk = BaiduDownloadCrypto.decodeUinfo(uinfo, uid) ?: return null
        return BaiduIdentity(uid, uinfo, sk).also { identityCache[cookie] = it }
    }

    /**
     * locatedownload 的签名材料（允许降级）。
     *
     * ★ CDN 模式不能因为 `/api/report/user` 被风控或改版就整条下载失败：完整 identity 需要
     *   uid + uinfo，而 uinfo 只影响 rand 里的 sk；取不到时用空 sk 继续按当前账号/时间/devuid
     *   动态派发 rand，CDN 链路仍然可用。
     * ★ 连 uid 都取不到（`gettemplatevariable` 也失败）时返回 null，由
     *   [fetchLocatedownload] 使用抓包常量兜底，绝不把「身份接口失败」升级成「无法下载」。
     */
    private suspend fun signingMaterial(cookie: String): BaiduSigningMaterial? {
        identity(cookie)?.let { return BaiduSigningMaterial(it.uid, it.sk) }
        val uid = signingUidCache[cookie]
            ?: fetchUid(cookie)?.takeIf { it.isNotBlank() }?.also { signingUidCache[cookie] = it }
            ?: return null
        return BaiduSigningMaterial(uid, ByteArray(0))
    }

    /**
     * 账号稳定设备标识。不采集硬件标识，只从 BDUSS 派生：
     * devuid 为 32 位大写十六进制，deviceid 为十进制数值。
     */
    private fun deviceIdentity(cookie: String): Pair<String, String> {
        val bduss = cookieValue(cookie, "BDUSS").orEmpty()
        val digest = BaiduDownloadCrypto.sha256("yunx|download|$bduss".toByteArray())
        val devuid = BaiduDownloadCrypto.hex(digest).take(32).uppercase()
        var numeric = 0L
        for (i in 0 until 8) {
            numeric = (numeric shl 8) or (digest[i].toLong() and 0xFF)
        }
        numeric = (numeric and Long.MAX_VALUE).coerceAtLeast(1L)
        return devuid to numeric.toString()
    }

    /** 从 Cookie 串取单个键（形如 `BDUSS=...; STOKEN=...`），缺失返回 null */
    private fun cookieValue(cookie: String, name: String): String? =
        Regex("(?:^|;\\s*)" + Regex.escape(name) + "=([^;]+)")
            .find(cookie)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()

    // ---------- 分享解析 ----------

    /**
     * 验证提取码：POST /share/verify，返回 randsk（URL 编码形式，直接作为 sekey 使用）。
     * @return sekey；失败抛异常（携带服务端 errmsg）
     */
    suspend fun verifyShare(surl: String, pwd: String, cookie: String): String =
        withContext(Dispatchers.IO) {
            val body = "pwd=${urlEncode(pwd)}&vcode_str=&vcode="
            val request = Request.Builder()
                .url("https://pan.baidu.com/share/verify?surl=$surl")
                .header("Cookie", cookie)
                .header("User-Agent", BaiduConstants.UA_WEB)
                .header("Referer", "https://pan.baidu.com/s/$surl")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .post(body.toRequestBody(formMediaType))
                .build()
            val json = executeJson(request)
            checkErrno(json, "验证提取码失败")
            json.optString("randsk").takeIf { it.isNotBlank() }
                ?: throw BaiduApiException("未返回分享密钥")
        }

    /**
 * 列出分享文件：GET xpan/share?method=list。
 * 修复（文档《百度网盘解析问题修复》）：
 *  - 顶层 root=1，子目录 root=0（root=1 下百度忽略 dir → 子文件夹进不去）；
 *  - 子目录（root=0）必须携带 BDCLND cookie（= verify 返回的 randsk），否则 errno=2；
 *  - sekey 为空（公共分享）时省略 &sekey= 参数；
 *  - 无 sekey 却 errno!=0 → 实为加密分享，抛"该分享需要提取码"。
 * @param dir 分享内目录路径，根目录传 "/"（子目录传 "/folder"）
 * @return 文件列表 + share_id/uk（转存需要）
 */
suspend fun listShare(surl: String, sekey: String, dir: String, cookie: String, page: Int = 1): BaiduShareList =
    withContext(Dispatchers.IO) {
        val isRoot = dir.isBlank() || dir == "/"
        val root = if (isRoot) "1" else "0"
        val sekeyPart = if (sekey.isNotBlank()) "&sekey=$sekey" else ""
        val url = "https://pan.baidu.com/rest/2.0/xpan/share?method=list" +
            "&shorturl=$surl&page=$page&num=100&root=$root&dir=" +
            URLEncoder.encode(if (dir.isBlank()) "/" else dir, "UTF-8") +
            sekeyPart
        // 子目录(root=0)必须携带 BDCLND（= verify 的 randsk），否则 errno=2；顶层(root=1)无需
        val authCookie = if (sekey.isNotBlank() && !cookie.contains("BDCLND="))
            "$cookie; BDCLND=$sekey" else cookie
        val request = Request.Builder()
            .url(url)
            .header("Cookie", authCookie)
            .header("User-Agent", BaiduConstants.UA_WEB)
            .header("Referer", "https://pan.baidu.com/s/$surl")
            .get()
            .build()
        val json = executeJson(request)
        val errno = json.optInt("errno")
        if (errno != 0) {
            // 无 sekey 却失败 → 实为加密分享，提示用户索取提取码
            if (sekey.isBlank()) throw BaiduApiException("该分享需要提取码")
            checkErrno(json, "获取分享文件列表失败")
        }
        val array = json.optJSONArray("list") ?: org.json.JSONArray()
        val files = buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val isdir = item.optString("isdir") == "1"
                val path = item.optString("path")
                    add(
                        ShareFile(
                            // 目录用 path 作 fid（导航传参），文件用 fs_id（转存传参）
                            fid = if (isdir) path else item.optString("fs_id"),
                            fname = item.optString("server_filename"),
                            fsize = item.optLong("size"),
                            isdir = isdir,
                            pdirFid = path,
                            fidToken = "",
                            modifyTime = item.optString("server_mtime")
                        )
                    )
                }
            }
            BaiduShareList(
                title = json.optString("title"),
                shareId = json.optString("share_id"),
                uk = json.optString("uk"),
                files = files
            )
        }

    // ---------- 个人网盘 / 转存 ----------

    /** 创建目录（个人网盘根目录下），返回是否成功 */
    suspend fun createDir(path: String, cookie: String): Boolean = withContext(Dispatchers.IO) {
        val bdstoken = getBdstoken(cookie) ?: return@withContext false
        // 官方新建文件夹用的是 api/create?a=commit（对齐抓包）：
        // filemanager?opera=mkdir 在纯 Cookie 认证下恒 errno=2（接口校验路径不同）。
        // UA 用 netdisk 客户端 + Referer yun.baidu.com/disk/main + body 完整参数
        val body = "path=${urlEncode(path)}&isdir=1&size&block_list=%5B%5D&method=post&dataType=json"
        val request = Request.Builder()
            .url("https://pan.baidu.com/api/create?a=commit&channel=chunlei&web=1" +
                "&app_id=${BaiduConstants.APP_ID}&clienttype=0&bdstoken=$bdstoken")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_NETDISK)
            .header("Referer", "https://yun.baidu.com/disk/main")
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .post(body.toRequestBody(formMediaType))
            .build()
        runCatching {
            val json = executeJson(request)
            json.optInt("errno") == 0
        }.getOrDefault(false)
    }

    /** 列出个人网盘目录（检查临时转存目录是否存在），返回子项 path 集合 */
    suspend fun listDir(dir: String, cookie: String): List<String> = withContext(Dispatchers.IO) {
        val url = "https://yun.baidu.com/api/list?clienttype=0&app_id=${BaiduConstants.APP_ID}" +
            "&web=1&order=time&desc=1&dir=" + URLEncoder.encode(dir, "UTF-8") + "&num=100&page=1"
        val request = Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_NETDISK)
            .get()
            .build()
        runCatching {
            val json = executeJson(request)
            if (json.optInt("errno") != 0) return@runCatching emptyList()
            val array = json.optJSONArray("list") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { add(it.optString("path")) }
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 转存分享文件到指定目录（同步返回结果）。
     * @return 转存后的新 fs_id + 新路径
     */
    suspend fun transfer(
        shareId: String,
        uk: String,
        sekey: String,
        fsId: String,
        toDir: String,
        cookie: String
    ): BaiduTransferResult = withContext(Dispatchers.IO) {
        val bdstoken = getBdstoken(cookie)
            ?: throw BaiduApiException("获取 bdstoken 失败，请重新登录")
        val url = "https://pan.baidu.com/share/transfer?shareid=$shareId&from=$uk" +
            "&channel=chunlei&sekey=$sekey&ondup=newcopy&web=1&app_id=${BaiduConstants.APP_ID}" +
            "&bdstoken=$bdstoken&clienttype=0"
        val body = "fsidlist=%5B%22$fsId%22%5D&path=${urlEncode(toDir)}"
        // verify 响应会 Set-Cookie: BDCLND=<randsk>，transfer 必须携带（分享验证标识），
        // 缺失会 errno=2；BDCLND 值即 sekey（randsk），手动补齐
        val authCookie = if (cookie.contains("BDCLND=")) cookie else "$cookie; BDCLND=$sekey"
        val request = Request.Builder()
            .url(url)
            .header("Cookie", authCookie)
            .header("User-Agent", BaiduConstants.UA_WEB)
            .header("Origin", "https://pan.baidu.com")
            .header("Referer", "https://pan.baidu.com/s/")
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .post(body.toRequestBody(formMediaType))
            .build()
        val json = executeJson(request)
        checkErrno(json, "转存失败")
        val extra = json.optJSONObject("extra")
        val list = extra?.optJSONArray("list")
        val first = list?.optJSONObject(0)
        val fsIdNew = first?.optString("to_fs_id")?.takeIf { it.isNotBlank() }
            ?: throw BaiduApiException("转存失败：未返回新文件")
        val pathNew = first?.optString("to")?.takeIf { it.isNotBlank() }
            ?: "$toDir/"
        BaiduTransferResult(fsId = fsIdNew, path = pathNew)
    }

    // ---------- 下载直链 ----------

    /**
     * 获取高速下载直链（官方 locatedownload 接口，动态签名版，移植自 YunX e54a88a5）：
     * POST d.pcs.baidu.com/rest/2.0/pcs/file?method=locatedownload&path=<转存后完整路径>。
     *
     * `rand`/`time`/`devuid`/`deviceid`/`psign` 全部按当前登录态动态生成，
     * 不再使用任何固定抓包常量（固定值正是触发风控的根因）；签名允许逐级降级
     * （完整 identity → 空 sk → 抓包常量兜底），身份接口失败绝不让取链整体不可用。
     *
     * 响应 urls[] 按 rank 返回多个候选 CDN 直链（自带 sign/expires，无需计算）；
     * 只选 encrypt=0 且 https 的明文候选，无明文候选时明确报错（不给引擎喂密文链）。
     *
     * @param fsId 转存后的 fs_id（上游签名形态的一部分；P2P 未移植，CDN 路径暂不消费）
     * @param fileSize 列表已知的文件大小（同上，CDN 路径暂不消费）
     * @return 选中的明文 CDN 直链；无明文候选时抛异常
     */
    suspend fun locateDownload(
        path: String,
        fsId: String,
        cookie: String,
        fileSize: Long = -1L
    ): String = withContext(Dispatchers.IO) {
        fetchLocatedownload(path, cookie)
    }

    /**
     * 动态签名 locatedownload 并选出明文 CDN 直链。
     *
     * 签名顺序严格遵循内核：
     * 1. 所有值先做 URL 编码；
     * 2. 按 query key 字典序排序，只拼 value，两级 MD5 生成 psign；
     * 3. 重建 query，并把 psign 放最后。
     */
    private suspend fun fetchLocatedownload(
        path: String,
        cookie: String
    ): String {
        val bduss = cookieValue(cookie, "BDUSS")
            ?: throw BaiduApiException("登录态缺少 BDUSS，请重新登录")
        val time = System.currentTimeMillis() / 1000
        // ★ 签名允许逐级降级，CDN 模式绝不因身份接口失败而整体不可用：
        //   完整 identity（uid + uinfo -> sk）→ 空 sk（仅缺 uinfo）→ 抓包常量（连 uid 都没有）。
        val signing = signingMaterial(cookie)
        val (devuid, deviceId) = if (signing != null) {
            deviceIdentity(cookie)
        } else {
            LEGACY_DEVUID to LEGACY_DEVICE_ID
        }
        val rand = if (signing != null) {
            BaiduDownloadCrypto.makeRand(
                bduss = bduss,
                uid = signing.uid,
                sk = signing.sk,
                time = time,
                devuid = devuid
            )
        } else {
            LEGACY_LOCATEDOWNLOAD_RAND
        }
        val params = linkedMapOf(
            "ant" to "1",
            "app_id" to BaiduConstants.APP_ID,
            "channel" to "00000000000000000000000040000001",
            "check_blue" to "1",
            "clienttype" to "9",
            "deviceid" to deviceId,
            "devuid" to devuid,
            "dpkg" to "1",
            "dsize" to "4194304",
            "dtype" to "1",
            "eck" to "1",
            "ehps" to "1",
            "err_ver" to "1.0",
            "es" to "1",
            "esl" to "1",
            "method" to "locatedownload",
            "open_pflag" to "0",
            "path" to urlEncode(path),
            "rand" to rand,
            "sd" to "0",
            "time" to time.toString(),
            "ver" to "4.0",
            "version" to BaiduConstants.P2P_SDK_VERSION,
            "version_app" to "8.9.7.101",
            "vip" to "0"
        ).toSortedMap()
        val psign = BaiduDownloadCrypto.makePsign(params)
        val query = params.entries.joinToString("&") { "${it.key}=${it.value}" } +
            "&psign=$psign"
        val request = Request.Builder()
            .url("https://d.pcs.baidu.com/rest/2.0/pcs/file?$query")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_P2SP)
            .header("Accept", "*/*")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .post("0".toRequestBody(formMediaType))
            .build()
        val json = executeJson(request)
        checkErrno(json, "获取高速下载链接失败")
        val urls = buildList {
            val array = json.optJSONArray("urls")
            for (i in 0 until (array?.length() ?: 0)) {
                val item = array?.optJSONObject(i) ?: continue
                val url = item.optString("url").takeIf { it.isNotBlank() } ?: continue
                add(
                    BaiduCdnUrl(
                        url = url,
                        rank = item.optInt("rank", Int.MAX_VALUE),
                        encrypt = item.optInt("encrypt", 1)
                    )
                )
            }
        }
        return urls.bestPlainCdnUrl()
            ?: throw BaiduApiException("未返回明文下载链接（候选均为加密通道或非 https）")
    }

    /**
     * 获取下载直链：filemetas（按 fs_id 取链，个人网盘文件无 path 时使用）。
     * 注意：该 dlink（d.pcs.baidu.com）在文件被删除后立即失效，仅限文件仍存在时下载。
     * @return dlink；失败抛异常
     */
    suspend fun fileMetasDlink(fsId: String, cookie: String): String = withContext(Dispatchers.IO) {
        val bdstoken = getBdstoken(cookie)
            ?: throw BaiduApiException("获取 bdstoken 失败，请重新登录")
        val fsids = URLEncoder.encode("""["$fsId"]""", "UTF-8")
        val url = "https://pan.baidu.com/api/filemetas?dlink=1&fsids=$fsids&bdstoken=$bdstoken" +
            "&clienttype=0&app_id=${BaiduConstants.APP_ID}&web=1"
        val request = Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_WEB)
            .get()
            .build()
        val json = executeJson(request)
        checkErrno(json, "获取下载链接失败")
        val info = json.optJSONArray("info")
        val dlink = info?.optJSONObject(0)?.optString("dlink")?.takeIf { it.isNotBlank() }
            ?: throw BaiduApiException("未返回下载链接")
        dlink
    }

    /** 删除个人网盘文件（转存后清理），按完整路径删除 */
    suspend fun deleteFile(path: String, cookie: String): Boolean = withContext(Dispatchers.IO) {
        val bdstoken = getBdstoken(cookie) ?: return@withContext false
        val body = "filelist=${URLEncoder.encode("""["$path"]""", "UTF-8")}"
        val request = Request.Builder()
            .url("https://pan.baidu.com/api/filemanager?async=2&onnest=fail&opera=delete" +
                "&bdstoken=$bdstoken&newVerify=1&clienttype=0&app_id=${BaiduConstants.APP_ID}&web=1")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_NETDISK)
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .post(body.toRequestBody(formMediaType))
            .build()
        runCatching {
            val json = executeJson(request)
            json.optInt("errno") == 0
        }.getOrDefault(false)
    }

    // ---------- 云盘文件管理（百度网盘功能） ----------

    /** 列出个人网盘目录，返回 ShareFile（fid=fs_id，fidToken=绝对路径 path） */
    suspend fun listCloudFiles(dir: String, cookie: String): List<ShareFile> = withContext(Dispatchers.IO) {
        val url = "https://yun.baidu.com/api/list?clienttype=0&app_id=${BaiduConstants.APP_ID}" +
            "&web=1&order=time&desc=1&dir=" + URLEncoder.encode(dir, "UTF-8") + "&num=100&page=1"
        val request = Request.Builder()
            .url(url)
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_NETDISK)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Referer", "https://yun.baidu.com/disk/main")
            .get()
            .build()
        runCatching {
            val json = executeJson(request)
            if (json.optInt("errno") != 0) return@runCatching emptyList()
            val array = json.optJSONArray("list") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    add(
                        ShareFile(
                            fid = item.optString("fs_id"),
                            fname = item.optString("server_filename"),
                            fsize = item.optLong("size"),
                            isdir = item.optInt("isdir") == 1,
                            pdirFid = dir,
                            fidToken = item.optString("path"),
                            modifyTime = item.optString("server_mtime")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    /** 重命名（filemanager opera=rename，按完整路径） */
    suspend fun renameFile(path: String, newName: String, cookie: String): Boolean = withContext(Dispatchers.IO) {
        val bdstoken = getBdstoken(cookie) ?: return@withContext false
        val filelist = """[{"path":"$path","newname":"$newName"}]"""
        val body = "filelist=${URLEncoder.encode(filelist, "UTF-8")}"
        val request = Request.Builder()
            .url("https://yun.baidu.com/api/filemanager?async=0&onnest=fail&opera=rename" +
                "&bdstoken=$bdstoken&clienttype=0&app_id=${BaiduConstants.APP_ID}&web=1")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_NETDISK)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Referer", "https://yun.baidu.com/disk/main")
            .post(body.toRequestBody(formMediaType))
            .build()
        runCatching {
            val json = executeJson(request)
            json.optInt("errno") == 0
        }.getOrDefault(false)
    }

    /** 移动单个/多个文件（filemanager opera=move，path→dest，newname 保持原名） */
    suspend fun moveFiles(
        paths: List<String>,
        dest: String,
        cookie: String
    ): Boolean = withContext(Dispatchers.IO) {
        val bdstoken = getBdstoken(cookie) ?: return@withContext false
        val items = paths.joinToString(",") { p ->
            val name = p.substringAfterLast('/')
            """{"path":"$p","dest":"$dest","newname":"$name"}"""
        }
        val body = "filelist=${URLEncoder.encode("[$items]", "UTF-8")}"
        val request = Request.Builder()
            .url("https://pan.baidu.com/api/filemanager?async=2&onnest=fail&opera=move" +
                "&bdstoken=$bdstoken&clienttype=0&app_id=${BaiduConstants.APP_ID}&web=1")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_NETDISK)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Referer", "https://yun.baidu.com/disk/main")
            .post(body.toRequestBody(formMediaType))
            .build()
        runCatching {
            val json = executeJson(request)
            json.optInt("errno") == 0
        }.getOrDefault(false)
    }

    /** 批量删除（filemanager opera=delete，按完整路径） */
    suspend fun deleteFiles(paths: List<String>, cookie: String): Boolean = withContext(Dispatchers.IO) {
        val bdstoken = getBdstoken(cookie) ?: return@withContext false
        val body = "filelist=${URLEncoder.encode(paths.joinToString(",", "[", "]") { "\"$it\"" }, "UTF-8")}"
        val request = Request.Builder()
            .url("https://pan.baidu.com/api/filemanager?async=2&onnest=fail&opera=delete" +
                "&bdstoken=$bdstoken&newVerify=1&clienttype=0&app_id=${BaiduConstants.APP_ID}&web=1")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_NETDISK)
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .header("Referer", "https://yun.baidu.com/disk/main")
            .post(body.toRequestBody(formMediaType))
            .build()
        runCatching {
            val json = executeJson(request)
            json.optInt("errno") == 0
        }.getOrDefault(false)
    }

    /** 百度创建分享结果 */
    data class BaiduShareResult(
        val link: String,
        val pwd: String,
        val shareId: String
    )

    /** 创建分享（share/set，按 fs_id 列表 + 有效期 period + 4 位提取码） */
    suspend fun createShare(
        fsIds: List<String>,
        period: Int,
        pwd: String,
        cookie: String
    ): BaiduShareResult = withContext(Dispatchers.IO) {
        val bdstoken = getBdstoken(cookie)
            ?: throw BaiduApiException("获取 bdstoken 失败，请重新登录")
        val fidList = fsIds.joinToString(",", "[", "]")
        val body = "fid_list=${URLEncoder.encode(fidList, "UTF-8")}" +
            "&schannel=4&channel_list=%5B%5D&period=$period&pwd=${urlEncode(pwd)}"
        val request = Request.Builder()
            .url("https://pan.baidu.com/share/set?channel=chunlei&web=1" +
                "&app_id=${BaiduConstants.APP_ID}&bdstoken=$bdstoken&clienttype=0")
            .header("Cookie", cookie)
            .header("User-Agent", BaiduConstants.UA_NETDISK)
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .header("Referer", "https://yun.baidu.com/disk/main")
            .post(body.toRequestBody(formMediaType))
            .build()
        val json = executeJson(request)
        checkErrno(json, "创建分享失败")
        val link = json.optString("shorturl").ifBlank { json.optString("link") }
            .takeIf { it.isNotBlank() } ?: throw BaiduApiException("未返回分享链接")
        BaiduShareResult(
            link = link,
            pwd = pwd,
            shareId = json.optString("shareid")
        )
    }

    // ---------- 网盘空间详情 ----------

    /** 网盘空间详情（GET yun.baidu.com/api/quota：total / used） */
    suspend fun getQuota(cookie: String): QuotaInfo? = withContext(Dispatchers.IO) {
        val url = "https://yun.baidu.com/api/quota?clienttype=0&app_id=${BaiduConstants.APP_ID}" +
            "&web=1&channel=chunlei&version=${System.currentTimeMillis()}"
        runCatching {
            val request = Request.Builder()
                .url(url)
                .header("Cookie", cookie)
                .header("User-Agent", BaiduConstants.UA_NETDISK)
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", "https://yun.baidu.com/disk/main")
                .get()
                .build()
            val response = client.newCall(request).execute()
            val body = response.use { it.body?.string() ?: return@runCatching null }
            val json = JSONObject(body)
            if (json.optInt("errno") != 0) return@runCatching null
            QuotaInfo(
                used = json.optLong("used"),
                total = json.optLong("total")
            )
        }.getOrNull()
    }

    // ---------- 公共 ----------

    private fun executeJson(request: Request): JSONObject {
        val response = client.newCall(request).execute()
        val body = response.use { it.body?.string() ?: throw BaiduApiException("请求失败：响应为空") }
        return runCatching { JSONObject(body) }.getOrElse {
            throw BaiduApiException("响应解析失败")
        }
    }

    private fun checkErrno(json: JSONObject, fallback: String) {
        val errno = json.optInt("errno")
        if (errno != 0) {
            // 常见：errno=-12 提取码错误 / 403 分享已失效 / 31066 文件不存在
            val msg = json.optString("err_msg").ifBlank { json.optString("show_msg") }.ifBlank { fallback }
            throw BaiduApiException("$msg（errno=$errno）")
        }
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private companion object {
        /**
         * locatedownload 的抓包常量兜底。
         *
         * ★ 仅在连 uid 都取不到（`gettemplatevariable` 也失败）时使用：这是旧版
         *   一直沿用的固定值，服务端接受，但长期使用会提高风控概率，因此只作为最后一道兜底，
         *   正常路径的 rand/devuid/deviceid 全部按当前登录态动态生成。
         */
        const val LEGACY_LOCATEDOWNLOAD_RAND = "5ed606e9da222cde0474cdf70eda884b"
        const val LEGACY_DEVUID = "0F1E9FC2E084472DA5A61C4CF4C759AF"
        const val LEGACY_DEVICE_ID = "348642637967375013"
    }
}
