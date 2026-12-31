package com.kilon.agentvscreen.api

import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiptDiffTest {
    @Test fun deltaWhenMostlySame() {
        ReceiptDiff.resetForTest()
        val base = (1..40).joinToString("\n") { "第${it}行 屏幕文字内容填充填充填充" }
        ReceiptDiff.compress("s1", base)
        val out = ReceiptDiff.compress("s1", base + "\n新出现签到成功")
        assertTrue(out.contains("增量回执")); assertTrue(out.contains("+ 新出现签到成功"))
        assertTrue(out.length < base.length)
    }
    @Test fun fullMarkerBypasses() {
        ReceiptDiff.resetForTest()
        val base = (1..40).joinToString("\n") { "第${it}行 屏幕文字内容填充填充填充" }
        ReceiptDiff.compress("s2", base)
        assertTrue(ReceiptDiff.compress("s2", "【全文】" + base).contains("第40行"))
    }
    @Test fun differentScreenNotCompressed() {
        ReceiptDiff.resetForTest()
        ReceiptDiff.compress("s3", (1..40).joinToString("\n") { "甲${it} 填充填充填充填充" })
        val out = ReceiptDiff.compress("s3", (1..40).joinToString("\n") { "乙${it} 填充填充填充填充" })
        assertTrue(!out.contains("增量回执"))
    }
}
