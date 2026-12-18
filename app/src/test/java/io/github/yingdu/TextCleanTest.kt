package io.github.yingdu

import org.junit.Assert.assertEquals
import org.junit.Test

class TextCleanTest {
    @Test fun compatibilityIdeographBecomesStandard() {
        // U+F900 是互换漢字「豈」，标准写法是 U+8C48
        assertEquals("\u8C48", TextClean.clean("\uF900"))
    }

    @Test fun invisibleCharactersRemoved() {
        assertEquals("我们", TextClean.clean("我\u200B们\uFEFF"))
        assertEquals("ab", TextClean.clean("a\u00ADb"))
    }

    @Test fun newlineAndTabKept() {
        assertEquals("一\n二\t三", TextClean.clean("一\n二\t三"))
    }

    @Test fun normalTextUnchanged() {
        assertEquals("一四九二年谈起", TextClean.clean("一四九二年谈起"))
        assertEquals("", TextClean.clean(""))
    }
}
