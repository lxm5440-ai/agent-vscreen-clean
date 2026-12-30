package com.kilon.agentvscreen.cmd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** xl: AP 空格被吞的步骤写法自动纠正（真机实锤 tap福利 / text签到 / look 写进 act）。 */
class XlToleranceTest {
    @Test fun gluedTapAndCondition() {
        val steps = Steps.parseAll("tap福利; wait text签到", tolerant = true)
        assertEquals(StepKind.TAP, steps[0].kind)
        assertEquals("福利", (steps[0].target as StepTarget.Words).text)
        assertEquals(StepKind.WAIT, steps[1].kind)
        assertEquals("签到", steps[1].until?.first()?.text)
    }
    @Test fun lookInsideActIsLookStep() {
        val steps = Steps.parseAll("tap 福利; look", tolerant = true)
        assertEquals(2, steps.size)
        assertEquals(StepKind.SLEEP, steps[1].kind)
    }
    @Test fun variants() {
        assertEquals(StepKind.TAP, Steps.parse("点击福利").kind)
        assertEquals(StepKind.TAP, Steps.parse("福利").kind)
        assertEquals(StepKind.SCROLL, Steps.parse("scrolldown").kind)
        assertEquals(StepKind.KEY, Steps.parse("keyback").kind)
        assertEquals(StepKind.KEY, Steps.parse("返回").kind)
        assertEquals("签到", Steps.cond("text签到").text)
        assertEquals("签到", Steps.cond("签到").text)
        val s = Steps.parse("tap福利until text:签到")
        assertEquals(StepKind.TAP, s.kind)
        assertEquals("签到", s.until?.first()?.text)
    }
    @Test fun badStepBecomesCheckpointNotWholeFailure() {
        val steps = Steps.parseAll("tap 福利; frobnicate xyz; tap 签到", tolerant = true)
        assertEquals(3, steps.size)
        assertEquals(StepKind.TAP, steps[0].kind)
        assertEquals(StepKind.CHECK, steps[1].kind)
        assertTrue(steps[1].text!!.contains("没认出来"))
        assertEquals(StepKind.TAP, steps[2].kind)
    }
}
