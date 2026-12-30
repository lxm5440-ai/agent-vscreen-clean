package com.kilon.agentvscreen.cmd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XlPageStateTest {
    @Test fun signInDone() {
        val v = PageState.analyze(listOf("福利", "已签到", "连签 3 天"), listOf("福利"), "红果免费短剧", "福利")
        assertTrue(v.header.startsWith("【状态】"))
        assertTrue(v.signIn.contains("已完成"))
        assertTrue(v.next.contains("不要再 launch"))
    }

    @Test fun signInTodoButton() {
        val v = PageState.analyze(listOf("福利", "立即签到", "金币"), listOf("立即签到", "福利"), "红果免费短剧", null)
        assertTrue(v.signIn.contains("未签到"))
        assertTrue(v.next.contains("tap 立即签到"))
    }

    @Test fun signInButtonMissing() {
        val v = PageState.analyze(listOf("福利", "看视频赚金币"), listOf("福利"), "红果免费短剧", null)
        assertTrue(v.signIn.contains("没看到签到按钮"))
        assertTrue(v.next.contains("不要 done"))
    }

    @Test fun popupFirst() {
        val v = PageState.analyze(listOf("恭喜获得奖励", "关闭"), listOf("关闭"), "某应用", null)
        assertTrue(v.next.contains("关弹窗"))
    }

    @Test fun relaunchLoopGuard() {
        PageState.resetForTest()
        PageState.noteDone("com.example.app", 1_000L)
        assertTrue(PageState.relaunchIsLoop("com.example.app", 60_000L))
        assertFalse(PageState.relaunchIsLoop("com.other.app", 60_000L))
        assertFalse(PageState.relaunchIsLoop("com.example.app", 1_000L + 181_000L))
        PageState.resetForTest()
    }

    @Test fun taskStepCap() {
        PageState.resetForTest()
        var last = ""
        repeat(12) { last = PageState.step("s1", "act", "com.example.app", 1_000L + it) }
        assertTrue(last.contains("步数上限"))
        assertEquals(12, PageState.taskSteps("s1"))
        PageState.endTask("s1")
        assertEquals(0, PageState.taskSteps("s1"))
        PageState.resetForTest()
    }

    @Test fun headerBounded() {
        val v = PageState.analyze((1..100).map { "文字$it" }, emptyList(), "应用", "页面")
        assertTrue(v.header.length <= 220)
        assertEquals("无签到相关", v.signIn)
    }
}
