package com.erci.ime.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.erci.engine.AssociativeSuggester
import com.erci.engine.ContextLanguageScorer
import com.erci.engine.ContextNgramModel
import com.erci.engine.Entry
import com.erci.engine.Lexicon
import com.erci.engine.PinyinTypoCorrector
import java.io.File

/**
 * 词库提供者（M1）：从 assets/lexicon.bin 懒加载 Lexicon。
 *
 * 关键约束（ADR-01 §4.5/§6.3）：词库全量解析不得发生在 onCreateInputView 与首帧路径上，
 * 否则首帧 120ms 预算必破。因此这里在后台线程加载，lookup 永不阻塞主线程：
 * 未就绪时返回空候选（候选栏保持 44dp、不显示占位），按键照常进入 composing。
 * 文件缺失或解析失败时捕获异常、返回空候选并记日志（只记异常类名，不记输入内容，C9），键盘不得崩溃。
 */
class LexiconProvider(context: Context) {

    private val appContext = context.applicationContext

    @Volatile
    private var lexicon: Lexicon? = null

    /** M13：英文拼写词库，单独资产、单独只读实例；与中文共享“后台加载、主线程不阻塞”约束。 */
    @Volatile
    private var englishLexicon: Lexicon? = null

    /** 离线联想兜底；与词库在同一后台线程建好，主线程只读。 */
    @Volatile
    private var suggester: AssociativeSuggester? = null

    /** v0.1.69 可选80MB只读上下文模型；缺失/损坏只禁用重排，不影响基础词库。仅在后台加载线程发布一次。 */
    @Volatile
    private var contextNgram: ContextNgramModel? = null

    fun contextScorer(): ContextLanguageScorer? {
        val selected = contextNgram ?: return null
        // 移除此可选文件应立即停用重排；替换新模型需重启输入法进程才会重新mmap。
        return selected.takeIf { File(appContext.filesDir, CONTEXT_MODEL_RELATIVE_PATH).isFile }
    }

    /** M18 词语联想：词前缀→后续候选；与词库一起后台加载。 */
    @Volatile
    private var nextWords: Map<String, List<String>> = emptyMap()

    fun associate(word: String): List<String> {
        val loaded = nextWords[word].orEmpty()
        val curated = CURATED[word].orEmpty()
        if (curated.isEmpty()) return loaded
        // M20：人工校对的自然搭配优先，再补词库派生结果；去重并限制到 12 个，避免生硬搭配占据前位。
        val seen = LinkedHashSet<String>()
        for (w in curated) if (w.isNotEmpty()) seen.add(w)
        for (w in loaded) if (w.isNotEmpty()) seen.add(w)
        return seen.take(12).toList()
    }

    /** 最近一次候选对应的词典真实拼音；仅主线程使用，不持久化输入内容。 */
    @Volatile
    private var candidatePinyin: Map<String, String> = emptyMap()

    fun pinyinOfCurrentSuggestion(word: String): String? = candidatePinyin[word]

    /** 本轮静态候选中、拼音与输入完全相等的词；更长前缀词不在该组。 */
    @Volatile
    private var candidateExactWords: Set<String> = emptySet()

    fun exactSuggestionWords(): Set<String> = candidateExactWords

    /** 当前直接查词命中候选的静态词频（正数），供上下文排序与语言分做有原则的插值；无命中时为empty。 */
    @Volatile
    private var candidateStaticScores: Map<String, Double> = emptyMap()

    fun currentStaticScores(): Map<String, Double> = candidateStaticScores

    fun clearCurrentSuggestions() {
        candidatePinyin = emptyMap()
        candidateExactWords = emptySet()
        candidateStaticScores = emptyMap()
    }

    @Volatile
    private var state = State.IDLE

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 词库就绪回调（主线程）；用于“加载完成后补一次查询”（ADR-01 §6.2）。 */
    @Volatile
    var onReady: (() -> Unit)? = null

    fun lookup(prefix: String, limit: Int = MAX_CANDIDATES): List<Entry> {
        if (prefix.isEmpty()) return emptyList()
        val current = lexicon ?: return emptyList()
        return try {
            current.lookup(prefix, limit)
        } catch (e: Exception) {
            Log.w(TAG, "lexicon lookup failed (${e.javaClass.simpleName})")
            emptyList()
        }
    }

    /**
     * 候选词统一入口：先精确前缀；一个都没有时才使用离线联想（整词拼句/声母骨架/双词组合），
     * 联想最后保留原始输入，保证空词库命中时仍有可上屏选项。词库未就绪时不猜，返回空候选。
     */
    fun suggestWords(prefix: String, limit: Int = MAX_CANDIDATES): List<String> {
        if (prefix.isEmpty()) return emptyList()
        val current = lexicon ?: return emptyList()
        return try {
            candidatePinyin = emptyMap()
            candidateExactWords = emptySet()
            candidateStaticScores = emptyMap()
            val normalized = AssociativeSuggester.normalizeQuery(prefix)
            // M41：单字母只预测常用单字，绝不混入拼音以该字母开头的多字词。
            if (normalized.length == 1) {
                val singles = current.lookupSingleInitial(normalized[0], limit)
                if (singles.isNotEmpty()) {
                    candidatePinyin = singles.associate { it.word to it.pinyin }
                    candidateExactWords = singles.map { it.word }.toSet()
                    candidateStaticScores = singles.associate { it.word to it.freq.toDouble().coerceAtLeast(1.0) }
                    return singles.map { it.word }
                }
            }
            val exact = current.lookup(prefix, limit)
            if (exact.isNotEmpty()) {
                candidatePinyin = exact.associate { it.word to it.pinyin }
                candidateExactWords = exact.filter { it.pinyin == normalized }.map { it.word }.toSet()
                // lookup同词保留最高频记录；上下语言重排仅在有完整静态先验与模型分数的同一组内进行。
                candidateStaticScores = exact.groupBy { it.word }.mapValues { (_, entries) -> entries.maxOf { it.freq }.toDouble().coerceAtLeast(1.0) }
                return exact.map { it.word }
            }
            // M19 错拼纠错：对长度 >=3 的拼音做一次相邻换位/漏键/错键（键盘邻键）纠正，
            // 找到真实词条就返回真实候选，不把猜测词上屏。纠错结果按原始前缀做小型 LRU 缓存。
            val enabledFuzzy = FuzzyPinyinSettings.enabledIds(appContext)
            val cacheKey = prefix + "|" + enabledFuzzy.sorted().joinToString(",")
            typoCache[cacheKey]?.let { cached -> if (cached.isNotEmpty()) return cached }
            val corrected = correctTypo(prefix, limit, enabledFuzzy)
            if (typoCache.size >= 96) typoCache.remove(typoCache.keys.first())
            typoCache[cacheKey] = corrected
            if (corrected.isNotEmpty()) return corrected
            val associative = suggester?.suggest(prefix, limit).orEmpty()
            candidatePinyin = associative.associate { it.word to it.pinyin }
            return associative.map { it.word }
        } catch (e: Exception) {
            Log.w(TAG, "suggest failed (${e.javaClass.simpleName})")
            emptyList()
        }
    }

    /**
     * 英文拼写补全：输入前缀（大小写均可），返回按常见度降序的完整单词。
     * 未就绪/空前缀/资产缺失时返回空列表，调用方仍会保留并上屏用户原样输入。
     */
    fun suggestEnglish(prefix: String, limit: Int = MAX_CANDIDATES): List<String> {
        if (prefix.isEmpty() || limit <= 0) return emptyList()
        val current = englishLexicon ?: return emptyList()
        return try {
            current.lookup(prefix, limit).map { it.word }
        } catch (e: Exception) {
            Log.w(TAG, "english lookup failed (${e.javaClass.simpleName})")
            emptyList()
        }
    }

    /**
     * M31：错误拼音纠正。在精确前缀无命中时才调用；按“模糊音 → 换位 → 邻键 → 漏键 → 多键”
     * 分层探测词典。只采用首个有真实词条的代价层，并在同一层内按词频合并多个纠正结果，
     * 不再被枚举顺序里碰巧先命中的泛泛短词抢占。候选始终来自真实词库，原输入仍由联想层保留。
     */
    private fun correctTypo(prefix: String, limit: Int, enabledFuzzy: Set<String>): List<String> {
        val current = lexicon ?: return emptyList()
        var bestCost = Double.MAX_VALUE
        val hits = LinkedHashMap<String, Entry>()
        for (correction in PinyinTypoCorrector.corrections(prefix, enabledFuzzy)) {
            if (correction.cost > bestCost) break
            val entries = try { current.lookup(correction.query, limit) } catch (_: Exception) { emptyList() }
            if (entries.isEmpty()) continue
            if (correction.cost < bestCost) {
                bestCost = correction.cost
                hits.clear()
            }
            for (entry in entries) {
                val old = hits[entry.word]
                if (old == null || entry.freq > old.freq) hits[entry.word] = entry
            }
        }
        if (hits.isEmpty()) return emptyList()
        return hits.values.sortedWith(
            compareByDescending<Entry> { it.freq }.thenBy { it.word }
        ).map { it.word }.take(limit)
    }

    /** 幂等预加载；由服务在 onCreate/首次显示时调用，不阻塞调用线程。 */
    fun preload() {
        synchronized(lock) {
            if (state != State.IDLE) return
            state = State.LOADING
        }
        // 不要降级优先级：低优先级线程在模拟器/低端机上会被输入路径长期饿死，
        // 实测冷启 23s 才出候选；默认优先级随系统调度即可（仍不阻塞主线程）。
        Thread({ loadNow() }, "erci-lexicon-load").apply {
            isDaemon = true
        }.start()
    }

    private fun loadNow() {
        val startedAt = System.nanoTime()
        try {
            val loaded = appContext.assets.open(ASSET_NAME).use { input -> Lexicon.load(input) }
            // 骨架索引仍在这条后台线程构建；先发布 suggester 再发布 lexicon，主线程看到 lexicon 时兜底已就绪。
            val built = AssociativeSuggester(loaded)
            suggester = built
            lexicon = loaded
            state = State.READY
            try {
                val map = HashMap<String, MutableList<String>>(60000)
                appContext.assets.open("associations.bin").buffered().use { input ->
                    val dis = java.io.DataInputStream(input)
                    val magic = ByteArray(4); dis.readFully(magic)
                    require(String(magic, Charsets.US_ASCII) == "ERCA")
                    val version = dis.readUnsignedByte() or (dis.readUnsignedByte() shl 8)
                    require(version == 1)
                    val n = Integer.reverseBytes(dis.readInt())
                    val pb = ByteArray(16); val nb = ByteArray(16)
                    repeat(n) {
                        val pl = dis.readUnsignedByte(); dis.readFully(pb, 0, pl); val p = String(pb, 0, pl, Charsets.UTF_8)
                        val nl = dis.readUnsignedByte(); dis.readFully(nb, 0, nl); val w = String(nb, 0, nl, Charsets.UTF_8)
                        dis.readInt()
                        map.getOrPut(p) { ArrayList(6) }.add(w)
                    }
                }
                nextWords = map
                Log.i(TAG, "associations loaded: prefixes=${map.size}")
            } catch (e: Exception) {
                Log.w(TAG, "associations unavailable (${e.javaClass.simpleName})")
            }
            val costMs = (System.nanoTime() - startedAt) / 1_000_000
            Log.i(TAG, "lexicon loaded: ${loaded.size} entries in $costMs ms (associations ready)")
            // 英文单独容错：资产缺失只影响英文补全候选，不拖垮已就绪的中文输入。
            try {
                val en = appContext.assets.open(ENGLISH_ASSET_NAME).use { input -> Lexicon.load(input) }
                englishLexicon = en
                Log.i(TAG, "english lexicon loaded: ${en.size} entries")
            } catch (e: Exception) {
                Log.w(TAG, "english lexicon unavailable (${e.javaClass.simpleName})")
            }
            // 独立可选数据：不在APK中重复携带，只读映射filesDir模型；未下载时基础拼音行为完全不变。
            try {
                val modelFile = File(appContext.filesDir, CONTEXT_MODEL_RELATIVE_PATH)
                if (modelFile.isFile) {
                    val started = System.nanoTime()
                    val model = ContextNgramModel.open(modelFile.toPath())
                    contextNgram = model
                    Log.i(TAG, "context ngram ready: ${ContextNgramModel.describe(model)} in ${(System.nanoTime() - started) / 1_000_000} ms")
                } else {
                    Log.i(TAG, "context ngram optional model not installed")
                }
            } catch (e: Exception) {
                contextNgram = null
                Log.w(TAG, "context ngram unavailable (${e.javaClass.simpleName})")
            }
            mainHandler.post { onReady?.invoke() }
        } catch (e: Exception) {
            state = State.FAILED
            Log.w(TAG, "lexicon load failed: $ASSET_NAME missing or broken (${e.javaClass.simpleName})")
        }
    }

    private enum class State { IDLE, LOADING, READY, FAILED }

    private companion object {
        const val TAG = "ErciLexicon"
        const val ASSET_NAME = "lexicon.bin"
        const val ENGLISH_ASSET_NAME = "english_lexicon.bin"
        const val MAX_CANDIDATES = 128
        const val CONTEXT_MODEL_RELATIVE_PATH = "models/context/context-zh.erng"
        private val typoCache = LinkedHashMap<String, List<String>>()
        private val CURATED = mapOf(
            "今天" to listOf("天气", "上午", "下午", "晚上", "是", "有", "会", "要"),
            "明天" to listOf("早上", "上午", "下午", "天气", "一起", "见", "再", "继续"),
            "我们" to listOf("一起", "都", "要", "可以", "需要", "已经", "还是", "大家"),
            "谢谢" to listOf("你", "您", "大家", "支持", "分享", "关注", "帮助"),
            "你好" to listOf("吗", "呀", "世界", "请问", "朋友"),
            "没有" to listOf("问题", "关系", "办法", "想到", "什么", "人", "事"),
            "中国" to listOf("人", "政府", "共产党", "经济", "文化", "历史", "企业", "队"),
            "手机" to listOf("号码", "号", "端", "应用", "游戏", "系统", "浏览器", "开发", "银行", "丢了"),
            "电脑" to listOf("系统", "屏幕", "软件", "硬件", "网络", "键盘", "重启", "上"),
            "可以" to listOf("吗", "的", "用", "看到", "理解", "说", "做", "接受", "试试"),
            "需要" to listOf("帮助", "时间", "注意", "了解", "更新", "支持", "什么", "多少"),
            "已经" to listOf("完成", "更新", "安装", "测试", "提交", "发送", "好了", "开始"),
            "一下" to listOf("吧", "吗", "看看", "情况", "配置", "谢谢", "可以吗"),
            "工作" to listOf("人员", "时间", "内容", "压力", "经验", "需要", "顺利", "效率"),
            "学习" to listOf("成绩", "方法", "计划", "中文", "拼音", "英语", "进步", "知识"),
            "输入" to listOf("法", "框", "文字", "密码", "手机号", "完成", "错误", "内容"),
            "人工" to listOf("智能", "成本", "服务", "客服", "审核", "干预"),
            "智能" to listOf("手机", "助手", "语音", "输入", "设备", "家居", "识别", "推荐"),
            "问题" to listOf("解决", "是什么", "吗", "的", "原因", "反馈", "发现", "处理"),
            "用户" to listOf("体验", "数据", "协议", "信息", "需求", "界面", "可以", "隐私"),
            "天气" to listOf("预报", "不错", "很好", "怎么样", "真", "转凉", "变化", "炎热"),
            "请" to listOf("问", "稍等", "确认", "注意", "联系", "检查", "回复", "不要"),
            "麻烦" to listOf("了", "你", "您", "一下", "确认", "处理", "尽快"),
            "非常" to listOf("感谢", "好", "满意", "重要", "方便", "抱歉", "喜欢"),
            "还有" to listOf("什么", "吗", "呢", "其他", "问题", "别的", "哪些"),
            "不是" to listOf("很", "吗", "的", "这样", "问题", "我", "故意"),
            "正在" to listOf("使用", "加载", "处理", "更新", "输入", "测试", "进行"),
            "希望" to listOf("能", "可以", "帮助", "你", "尽快", "顺利", "喜欢"),
            "现在" to listOf("开始", "可以", "是", "就", "去", "回来", "完成"),
            "记得" to listOf("保存", "备份", "更新", "检查", "带", "吃", "回复"),
            "密码" to listOf("是多少", "忘了", "错误", "管理", "保存", "修改", "安全", "正确"),
            "账号" to listOf("密码", "登录", "错误", "被锁", "注册", "注销", "绑定"),
        )
    }
}
