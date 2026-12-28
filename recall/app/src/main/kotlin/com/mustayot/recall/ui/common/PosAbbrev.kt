package com.mustayot.recall.ui.common

/** 词性英文缩写（设计规范：卡片与列表统一用 n./v./adj. 等，不显示中文全称）。 */
fun abbreviatePos(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    return when (raw.trim().lowercase()) {
        "noun", "名词", "n", "n." -> "n."
        "verb", "动词", "v", "v." -> "v."
        "transitive verb", "及物动词", "vt", "vt." -> "vt."
        "intransitive verb", "不及物动词", "vi", "vi." -> "vi."
        "adjective", "形容词", "adj", "adj." -> "adj."
        "adverb", "副词", "adv", "adv." -> "adv."
        "preposition", "介词", "prep", "prep." -> "prep."
        "conjunction", "连词", "conj", "conj." -> "conj."
        "pronoun", "代词", "pron", "pron." -> "pron."
        "determiner", "限定词", "det", "det." -> "det."
        "interjection", "感叹词", "int", "int." -> "int."
        "numeral", "数词", "num", "num." -> "num."
        "phrase", "phr", "短语", "phr." -> "phr."
        else -> raw
    }
}
