package io.github.yingdu

import java.text.Normalizer

/**
 * 显示到眼镜前的统一整理（自动做，不用设置）：
 *  - NFKC 正规化：互换漢字（U+F900 起，看起来一样但编码不同，例如从 PDF / 网页复制来的「们」）
 *    和全角、兼容字符换成标准写法。眼镜字库只认标准写法，所以这类字会显示成空白或缺字。
 *  - 去掉看不见的字符：零宽空格、BOM、软连字符、方向控制符等。它们占位但不显示，还会打乱换行。
 *  - 去掉其他控制字符（保留换行和制表符）。
 */
object TextClean {
    private val INVISIBLE = Regex("[\\u00AD\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2064\\u2066-\\u206F\\uFEFF\\uFE00-\\uFE0F]")
    private val CONTROL = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")

    fun clean(s: String): String {
        if (s.isEmpty()) return s
        val n = Normalizer.normalize(s, Normalizer.Form.NFKC)
        return n.replace(INVISIBLE, "").replace(CONTROL, "")
    }
}
