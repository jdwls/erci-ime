package com.erci.engine

/**
 * 可选只读上下文语言评分器。返回自然对数概率；没有模型上下文时返回缺失值而不是伪造分数。
 * 打字候选排序与语音终句重打分只依赖这个窄接口，不把文件IO或Android类带入纯算法。
 */
interface ContextLanguageScorer {
    /** 给定已有上下文（从旧到新，只使用最后两个词），返回候选词作为下一词的对数条件概率。 */
    fun scoreNext(word: String, previous: List<String>): Double?

    /** 给定历史是否真的拥有可用的上下文ID，避免无上下文时仅用另一套词频扰乱现有静态排序。 */
    fun hasContext(previous: List<String>): Boolean
}
