package com.livetts.android.core.bubble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 气泡状态机单测（假时钟 + 手动调度器，纯 JVM）。
 *
 * 覆盖 docs/BUBBLE_TTS_ANDROID.md 里的语义铁律：
 *  - 有语音时只由 audio-end + 150ms 隐藏（4.2s 旧定时器不再生效，合成/播放再久也不隐藏）；
 *  - 多段 / 连续 speak、流式 hold>0 期间不隐藏；最后一个 audio-end 且无 hold 才排隐藏；
 *  - 新气泡替换 / 旧代次 / 重复 audio-end 无效；
 *  - 无语音（静音、合成失败、纯提示）走文本兜底 max(2000, chars×180) 上限 20s，
 *    且到点仍检查 pending/holds（含调度器取消失效的防御路径）；
 *  - uiHidden 立即隐藏且不复活；状态机只输出 show/hide，没有任何停止语音的能力。
 */
class BubbleSyncTest {

    // ------------------------------------------------------------------
    // 测试夹具
    // ------------------------------------------------------------------

    private class FakeClock(var now: Long = 0L)

    private class ManualScheduler(private val clock: FakeClock) : BubbleSync.Scheduler {
        private class Task(val dueAt: Long, val runnable: Runnable) {
            var cancelled = false
            var fired = false
        }

        private val tasks = ArrayList<Task>()

        /** true = cancel() 不生效（模拟取消失败/竞态），用于验证定时器到点仍会复查状态。 */
        var leakyCancel = false

        override fun schedule(delayMs: Long, task: Runnable): BubbleSync.Cancellable {
            val t = Task(clock.now + delayMs, task)
            tasks += t
            return BubbleSync.Cancellable { if (!leakyCancel) t.cancelled = true }
        }

        fun advanceBy(deltaMs: Long) {
            require(deltaMs >= 0) { "time only moves forward" }
            val target = clock.now + deltaMs
            var guard = 0
            while (true) {
                val next = tasks
                    .filter { !it.cancelled && !it.fired && it.dueAt <= target }
                    .minByOrNull { it.dueAt } ?: break
                clock.now = maxOf(clock.now, next.dueAt)
                next.fired = true
                next.runnable.run()
                check(++guard < 10_000) { "timer loop did not settle" }
            }
            clock.now = target
        }

        fun armedCount(): Int = tasks.count { !it.cancelled && !it.fired }
    }

    private class RecordingRenderer : BubbleSync.Renderer {
        val events = ArrayList<String>()
        var visible = false
        var showCount = 0
        var hideCount = 0
        var lastJp = ""
        var lastZh = ""

        override fun show(jp: String, zh: String) {
            showCount++
            visible = true
            lastJp = jp
            lastZh = zh
            events += "show($jp|$zh)"
        }

        override fun hide() {
            hideCount++
            visible = false
            events += "hide"
        }
    }

    private class Harness {
        val clock = FakeClock()
        val scheduler = ManualScheduler(clock)
        val renderer = RecordingRenderer()
        val logs = ArrayList<String>()
        val sync = BubbleSync(
            clock = { clock.now },
            scheduler = scheduler,
            renderer = renderer,
        ) { logs += it }

        fun advance(ms: Long) = scheduler.advanceBy(ms)
        fun snap() = sync.snapshot()
        fun hides() = logs.filter { it.startsWith("hide ") }
    }

    // 12 字 / 20 字：兜底分别为 2160ms / 3600ms
    private val jp12 = "あいうえおかきくけこさし"
    private val jp20 = "あいうえおかきくけこさしすせそたちつてと"

    // ------------------------------------------------------------------
    // 1. 4.2s 旧定时器不再生效：长合成 + 长播放只由 audio-end + 150ms 收尾
    // ------------------------------------------------------------------

    @Test
    fun longSynthesisAndPlaybackStayVisiblePastOld4200msUntilAudioEnd() {
        val h = Harness()
        h.sync.holdBegin()
        h.sync.show("これはとても長いせりふです。", "这是一句很长很长的台词。")
        h.sync.speechQueued(1)

        // t=4200：旧 Web 自动隐藏点，必须仍可见
        h.advance(4_200)
        assertTrue("4.2s 后不得自动隐藏", h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)

        // t=10000：合成 + 播放共 10s，audio-end 还没到
        h.advance(5_800)
        assertTrue(h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)

        // 语音真正播完（worker finally → speechEnded），随后 hold 释放
        h.sync.speechEnded(1, hadAudio = true)
        h.sync.holdEnd()

        // 150ms 宽限内仍可见，到点才隐藏
        h.advance(149)
        assertTrue(h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)

        val hides = h.hides()
        assertEquals(1, hides.size)
        assertTrue(hides[0], hides[0].contains("by=audio-end"))
        assertFalse("有语音时不应出现 fallback", hides.any { it.contains("by=fallback") })
        assertTrue(h.logs.any { it.startsWith("arm-hide") && it.contains("by=audio-end") && it.contains("delay=150ms") })
    }

    @Test
    fun singleLongSpeakWithManySegmentsHidesOnlyAtItsOwnAudioEnd() {
        // Voice.speak 内部会按 TtsText 切多段，但整段 speak 的 finally 才发一次 audio-end；
        // 这里模拟一段耗时 14s 的 speak（多段连续播放/合成）。
        val h = Harness()
        h.sync.show("長い", "很长")
        h.sync.speechQueued(1)
        h.advance(4_000)
        assertTrue(h.renderer.visible)
        h.advance(10_000) // 14s：段间/合成期间都不隐藏
        assertTrue(h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)
        h.sync.speechEnded(1, hadAudio = true)
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=audio-end"))
    }

    // ------------------------------------------------------------------
    // 2. 多段 / 连续 speak：后面还有 pending 时绝不隐藏
    // ------------------------------------------------------------------

    @Test
    fun queuedSecondSpeakKeepsBubbleUntilLastOneEnds() {
        val h = Harness()
        h.sync.show("最初の文。", "第一句。")
        h.sync.speechQueued(1)
        h.sync.speechQueued(2) // 第二句已入队（排队 / 合成中）
        assertEquals(2, h.snap().pending)

        h.advance(3_000)
        h.sync.speechEnded(1, hadAudio = true) // 第一段播完，第二段仍在
        assertEquals(1, h.snap().pending)
        h.advance(5_000)
        assertTrue("还有 pending 时不得隐藏", h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)
        assertTrue(h.logs.any { it.startsWith("speech-end id=1") && it.contains("pending=1") })

        h.sync.speechEnded(2, hadAudio = true)
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=audio-end"))
    }

    @Test
    fun speechQueuedBeforeBubbleStillAlignsWithThatBubble() {
        // 云端 onSentence 只 speak、onDone 才 bubble；长按先 playFiller 再 bubble。
        val h = Harness()
        h.sync.speechQueued(1)
        h.advance(1_000)
        h.sync.show("日本語", "中文")
        assertEquals(1, h.snap().pending)
        assertEquals("audio-end 前没有兜底定时器", 0, h.scheduler.armedCount())

        h.advance(10_000)
        assertTrue(h.renderer.visible)
        h.sync.speechEnded(1, hadAudio = true)
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertTrue(h.hides().single().contains("by=audio-end"))
    }

    @Test
    fun speechQueuedDuringFallbackCancelsFallbackAndWaitsForAudioEnd() {
        val h = Harness()
        h.sync.show(jp12, "")
        assertEquals("fallback", h.snap().timerReason)
        h.advance(1_000)
        h.sync.speechQueued(1)
        assertFalse(h.snap().timerArmed)
        h.advance(5_000) // 越过旧的兜底到期点
        assertTrue(h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)

        h.sync.speechEnded(1, hadAudio = true)
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertTrue(h.hides().single().contains("by=audio-end"))
    }

    // ------------------------------------------------------------------
    // 3. hold：流式生成间隙不隐藏；hold 结束且 pending==0 才排隐藏
    // ------------------------------------------------------------------

    @Test
    fun holdPreventsHideBetweenStreamingSentences() {
        val h = Harness()
        h.sync.holdBegin() // 流式生成整段
        h.sync.show("最初の文。", "第一句。")
        h.sync.speechQueued(1)

        h.advance(2_000)
        h.sync.speechEnded(1, hadAudio = true)
        h.advance(8_000) // 上一句已播完，下一句还在生成（hold>0）
        assertTrue("流式 hold 期间不得隐藏", h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)

        h.sync.speechQueued(2) // 下句入队
        h.advance(3_000)
        h.sync.speechEnded(2, hadAudio = true)
        h.advance(8_000) // onDone 已到、语音也播完，但生成流程还没结束
        assertTrue(h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)

        h.sync.holdEnd()
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=audio-end"))
    }

    @Test
    fun holdEndWithPendingSpeechDoesNotArmHideUntilAudioEnd() {
        val h = Harness()
        h.sync.holdBegin()
        h.sync.show("文", "句")
        h.sync.speechQueued(1)
        h.sync.holdEnd() // 流程结束（如无 awaitIdle 的 NO_MODEL 分支），语音还在播
        assertEquals(0, h.scheduler.armedCount())
        h.advance(10_000)
        assertTrue(h.renderer.visible)
        h.sync.speechEnded(1, hadAudio = true)
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertTrue(h.hides().single().contains("by=audio-end"))
    }

    @Test
    fun holdEndAfterAudioEndArmsAudioEndGrace() {
        val h = Harness()
        h.sync.holdBegin()
        h.sync.show("文", "句")
        h.sync.speechQueued(1)
        h.advance(5_000)
        h.sync.speechEnded(1, hadAudio = true) // hold 还在 → 不排隐藏
        assertFalse(h.snap().timerArmed)
        h.advance(5_000)
        assertTrue(h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)

        h.sync.holdEnd()
        assertEquals("audio-end", h.snap().timerReason)
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertTrue(h.hides().single().contains("by=audio-end"))
    }

    @Test
    fun holdEndWithoutAnySpeechStartsTextFallbackFromHoldEnd() {
        val h = Harness()
        h.sync.holdBegin()
        h.sync.show(jp12, "")
        h.advance(10_000)
        assertTrue("hold 期间无语音也不隐藏", h.renderer.visible)
        assertFalse(h.snap().timerArmed)
        assertEquals(0, h.renderer.hideCount)

        h.sync.holdEnd()
        assertEquals("fallback", h.snap().timerReason)
        assertEquals(2_160L, h.snap().fallbackMs)
        h.advance(2_159)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=fallback"))
    }

    @Test
    fun speechEndedWithoutAudioAfterHoldFallsBackToTextLength() {
        val h = Harness()
        h.sync.holdBegin()
        h.sync.show("文", "句")
        h.sync.speechQueued(1)
        h.advance(2_000)
        h.sync.speechEnded(1, hadAudio = false) // 合成空 / 播放异常：没有真正出声
        h.sync.holdEnd()
        assertEquals("fallback", h.snap().timerReason)
        val ttl = h.snap().fallbackMs
        assertEquals(2_000L, ttl)
        h.advance(149)
        assertTrue("没有出声时不得走 150ms audio-end 宽限", h.renderer.visible)
        h.advance(ttl - 150)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertTrue(h.hides().single().contains("by=fallback"))
    }

    // ------------------------------------------------------------------
    // 4. 新气泡替换 / 旧代次 / 重复 audio-end
    // ------------------------------------------------------------------

    @Test
    fun newBubbleResetsFallbackTimerAndInvalidatesOldPlan() {
        val h = Harness()
        h.sync.show("古い", "旧")
        val oldTtl = h.snap().fallbackMs
        assertEquals(2_000L, oldTtl)
        h.advance(1_500)

        h.sync.show("これは新しい長めの台詞です。", "这是一段更新后更长的气泡内容。")
        val newTtl = h.snap().fallbackMs
        assertTrue("新文本更长，兜底时间应重算", newTtl > oldTtl)
        assertTrue(h.logs.any { it.startsWith("show ") && it.contains("replace=1") })
        assertEquals(2L, h.snap().token)
        assertEquals(2, h.renderer.showCount)
        assertEquals("替换气泡不调用 hide，不闪烁", 0, h.renderer.hideCount)

        h.advance(500) // 到达旧气泡的兜底到期点
        assertTrue("旧兜底定时器不得隐藏新气泡", h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)

        h.advance(newTtl - 501)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=fallback"))
    }

    @Test
    fun newBubbleAndNewSpeechAreNotHiddenByOldAudioEndGraceTimer() {
        val h = Harness()
        h.sync.show("一", "一")
        h.sync.speechQueued(1)
        h.sync.speechEnded(1, hadAudio = true) // 150ms 后隐藏（旧 token）
        h.advance(100)

        // 让旧定时器取消失效，直接验证到点 token 校验（timer-drop）也不会隐藏新气泡。
        h.scheduler.leakyCancel = true
        h.sync.show("二", "二") // 新气泡替换
        h.sync.speechQueued(2)
        h.advance(50) // 旧定时器到期点
        assertTrue(h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)
        assertTrue(h.logs.any { it.startsWith("timer-drop") && it.contains("by=audio-end") })

        h.advance(5_000)
        assertTrue(h.renderer.visible)
        h.sync.speechEnded(2, hadAudio = true)
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
    }

    @Test
    fun duplicateAndStaleAudioEndAreIgnored() {
        val h = Harness()
        h.sync.show("一", "一")
        h.sync.speechQueued(1)
        h.sync.speechEnded(1, hadAudio = true)
        h.sync.speechEnded(1, hadAudio = true) // 重复 audio-end：忽略，不重排、不二次隐藏
        assertTrue(h.logs.any { it.startsWith("speech-end id=1 ignored") })
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)

        // 新气泡 + 新语音；旧代次的迟到 audio-end 不能影响它
        h.sync.show("二", "二")
        h.sync.speechQueued(2)
        h.sync.speechEnded(1, hadAudio = true) // 旧 id，已不在 activeSpeech
        h.advance(5_000)
        assertTrue(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)

        h.sync.speechEnded(2, hadAudio = true)
        h.advance(150)
        assertFalse(h.renderer.visible)
        assertEquals(2, h.renderer.hideCount)
    }

    @Test
    fun unknownAudioEndOnFreshStateIsNoOp() {
        val h = Harness()
        h.sync.speechEnded(42, hadAudio = true)
        h.advance(10_000)
        assertFalse(h.renderer.visible)
        assertEquals(0, h.renderer.showCount)
        assertEquals(0, h.renderer.hideCount)
        assertEquals(0, h.scheduler.armedCount())
    }

    @Test
    fun duplicateSpeechQueuedIdIsIgnored() {
        val h = Harness()
        h.sync.show("文", "句")
        h.sync.speechQueued(1)
        h.sync.speechQueued(1)
        assertEquals(1, h.snap().pending)
        h.sync.speechEnded(1, hadAudio = true)
        h.advance(150)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
    }

    // ------------------------------------------------------------------
    // 5. 无语音兜底：max(2000, chars×180)，上限 20s
    // ------------------------------------------------------------------

    @Test
    fun fallbackFormulaAndTextCounting() {
        assertEquals(2_000L, BubbleSync.fallbackDurationMs(0))
        assertEquals(2_000L, BubbleSync.fallbackDurationMs(5))
        assertEquals(2_000L, BubbleSync.fallbackDurationMs(11)) // 1980 → 下限 2000
        assertEquals(2_160L, BubbleSync.fallbackDurationMs(12))
        assertEquals(9_000L, BubbleSync.fallbackDurationMs(50))
        assertEquals(19_980L, BubbleSync.fallbackDurationMs(111))
        assertEquals(20_000L, BubbleSync.fallbackDurationMs(112)) // 上限 20s
        assertEquals(20_000L, BubbleSync.fallbackDurationMs(500))

        assertEquals(5, BubbleSync.countBubbleChars("あいう", "你好"))
        assertEquals(5, BubbleSync.countBubbleChars("あ い\u3000う\n", "你\t好"))
        assertEquals(0, BubbleSync.countBubbleChars("", ""))
        assertEquals(0, BubbleSync.countBubbleChars(" \u3000\n\r\t", ""))
        assertEquals(12, BubbleSync.countBubbleChars(jp12, ""))
        assertEquals(jp20.length, BubbleSync.countBubbleChars(jp20, ""))
    }

    @Test
    fun noSpeechFallbackHidesAtTextLengthWithoutAnySpeech() {
        val h = Harness()
        h.sync.show(jp12, "")
        assertEquals(2_160L, h.snap().fallbackMs)
        assertEquals("fallback", h.snap().timerReason)

        h.advance(2_159)
        assertTrue(h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=fallback"))
    }

    @Test
    fun fallbackIsCappedAtTwentySecondsForVeryLongText() {
        val h = Harness()
        h.sync.show("あ".repeat(200), "")
        assertEquals(BubbleSync.FALLBACK_MAX_MS, h.snap().fallbackMs)
        h.advance(19_999)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=fallback"))
    }

    @Test
    fun fallbackShortTextUsesMinimumTwoSeconds() {
        val h = Harness()
        h.sync.show("あ", "啊")
        assertEquals(2_000L, h.snap().fallbackMs)
        h.advance(1_999)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=fallback"))
    }

    @Test
    fun muteRacedAfterQueueEndsWithoutAudioUsesFallbackNotGrace() {
        // 入队后、worker 播放前被静音：speak 任务直接丢弃 → speechEnded(hadAudio=false)。
        val h = Harness()
        h.sync.show(jp20, "")
        h.sync.speechQueued(1)
        h.advance(1_000)
        h.sync.speechEnded(1, hadAudio = false)
        assertEquals("fallback", h.snap().timerReason)
        val ttl = h.snap().fallbackMs
        assertEquals(3_600L, ttl)

        h.advance(149)
        assertTrue("没有出声不得按 audio-end 的 150ms 收尾", h.renderer.visible)
        h.advance(ttl - 150)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertTrue(h.hides().single().contains("by=fallback"))
    }

    @Test
    fun mutedPathNeverEntersSpeechQueueAndHidesByFallback() {
        // 静音时 Voice.speak 入口直接 return，不会调用 speechQueued；
        // 气泡按文本兜底，且整个兜底期间没有任何“停止/打断”回调。
        val h = Harness()
        h.sync.holdBegin()
        h.sync.show("まだ準備ができてないの。", "人家还没准备好呢。")
        h.sync.holdEnd()
        assertEquals(0, h.snap().pending)
        assertEquals("fallback", h.snap().timerReason)
        val ttl = h.snap().fallbackMs
        assertEquals(3_780L, ttl) // 21 字 × 180 = 3780
        h.advance(ttl - 1)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=fallback"))
        assertEquals(listOf("show(まだ準備ができてないの。|人家还没准备好呢。)", "hide"), h.renderer.events)
    }

    // ------------------------------------------------------------------
    // 6. 兜底/超时到点必须复查 pending / holds（包括取消失效的防御路径）
    // ------------------------------------------------------------------

    @Test
    fun fallbackArmedButSpeechQueuedAtSameInstantNeverHidesEvenIfCancelLeaks() {
        val h = Harness()
        h.scheduler.leakyCancel = true
        h.sync.show(jp12, "")
        h.advance(1_000)
        h.sync.speechQueued(1) // cancel 不生效：旧兜底定时器仍在任务表里
        h.advance(1_160) // t=2160：旧兜底到点，此时 pending=1
        assertTrue("到点仍检查 pending：有语音在途绝不隐藏", h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)
        assertTrue(h.logs.any { it.startsWith("timer-blocked") && it.contains("by=fallback") })
        assertFalse(h.snap().timerArmed)

        h.advance(5_000)
        assertTrue(h.renderer.visible)
        h.sync.speechEnded(1, hadAudio = true)
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=audio-end"))
    }

    @Test
    fun fallbackArmedButHoldActiveAtDueTimeNeverHidesEvenIfCancelLeaks() {
        val h = Harness()
        h.scheduler.leakyCancel = true
        h.sync.show(jp12, "")
        h.advance(1_000)
        h.sync.holdBegin() // cancel 不生效
        h.advance(1_160) // t=2160：旧兜底到点，此时 holds=1
        assertTrue("到点仍检查 holds：流式在途绝不隐藏", h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)
        assertTrue(h.logs.any { it.startsWith("timer-blocked") && it.contains("by=fallback") })

        h.advance(5_000)
        assertTrue(h.renderer.visible)
        h.sync.holdEnd() // 重新排完整兜底
        val ttl = h.snap().fallbackMs
        h.advance(ttl - 1)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=fallback"))
    }

    @Test
    fun audioEndGraceTimerRechecksHoldsWhenCancelLeaks() {
        val h = Harness()
        h.scheduler.leakyCancel = true
        h.sync.show("文", "句")
        h.sync.speechQueued(1)
        h.sync.speechEnded(1, hadAudio = true) // 150ms 后 audio-end
        h.advance(100)
        h.sync.holdBegin() // cancel 不生效
        h.advance(50) // 到点：holds=1 → 不得隐藏
        assertTrue(h.renderer.visible)
        assertEquals(0, h.renderer.hideCount)
        assertTrue(h.logs.any { it.startsWith("timer-blocked") && it.contains("by=audio-end") })

        h.advance(5_000)
        assertTrue(h.renderer.visible)
        h.sync.holdEnd()
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=audio-end"))
    }

    // ------------------------------------------------------------------
    // 7. uiHidden：立即隐藏、不排后续、旧事件不复活
    // ------------------------------------------------------------------

    @Test
    fun uiHiddenHidesImmediatelyCancelsPlansAndSuppressesNewBubbles() {
        val h = Harness()
        h.sync.show(jp12, "")
        h.advance(500)
        assertEquals(1, h.renderer.showCount)

        h.sync.setUiHidden(true)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertTrue(h.hides().single().contains("by=ui-hidden"))
        assertFalse(h.snap().visible)
        assertEquals(0, h.scheduler.armedCount())
        assertEquals(0, h.snap().pending) // 只隐藏 DOM，不涉及语音队列

        // 隐藏期间不排任何后续隐藏；旧兜底（原本 t=2160）不得再触发
        h.advance(10_000)
        assertEquals(1, h.renderer.hideCount)

        // 隐藏期间的新气泡不渲染
        h.sync.show("隠れる", "隐藏")
        assertEquals(1, h.renderer.showCount)
        assertFalse(h.snap().visible)
        assertTrue(h.logs.any { it.startsWith("show ") && it.contains("suppressed by=ui-hidden") })

        // 回到角色页：旧气泡不复活
        h.sync.setUiHidden(false)
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.showCount)
        h.advance(10_000)
        assertEquals(1, h.renderer.hideCount)

        // 之后的新气泡正常工作
        h.sync.show("戻った", "回来了")
        assertTrue(h.renderer.visible)
        assertEquals(2, h.renderer.showCount)
        h.advance(h.snap().fallbackMs - 1)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(2, h.renderer.hideCount)
    }

    @Test
    fun uiHiddenRepeatedCallsAreIdempotentAndShowRecoveryIsClean() {
        val h = Harness()
        h.sync.show("一", "一")
        h.sync.setUiHidden(true)
        h.sync.setUiHidden(true)
        assertEquals(1, h.renderer.hideCount)

        h.sync.setUiHidden(false)
        h.sync.setUiHidden(false)
        assertEquals(1, h.renderer.hideCount)
        assertFalse(h.renderer.visible)
        h.advance(10_000)
        assertEquals(1, h.renderer.hideCount)
    }

    @Test
    fun uiHiddenWhileSpeakingHidesImmediatelyButSpeechEndStillDecrementsPending() {
        val h = Harness()
        h.sync.show("一", "一")
        h.sync.speechQueued(1)
        assertEquals(1, h.snap().pending)

        h.sync.setUiHidden(true) // 只隐藏气泡；状态机没有停止语音的调用
        assertFalse(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)
        assertEquals(1, h.snap().pending) // 语音仍在途

        h.sync.speechEnded(1, hadAudio = true) // 隐藏期间的 audio-end：只扣 pending，不排隐藏
        assertEquals(0, h.snap().pending)
        assertFalse(h.snap().timerArmed)
        h.advance(10_000)
        assertEquals(1, h.renderer.hideCount)

        h.sync.setUiHidden(false)
        h.advance(10_000)
        assertFalse("旧 audio-end 不能让旧气泡复活", h.renderer.visible)
        assertEquals(1, h.renderer.hideCount)

        // 回角色页后的新气泡不再被旧语音 pending 阻塞
        h.sync.show("二", "二")
        h.sync.speechQueued(2)
        h.advance(3_000)
        h.sync.speechEnded(2, hadAudio = true)
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(2, h.renderer.hideCount)
        assertTrue(h.hides().last().contains("by=audio-end"))
    }

    @Test
    fun oldUiHiddenTimerCannotHideBubbleAfterReturningToCharacterPage() {
        val h = Harness()
        h.sync.show(jp12, "")
        h.advance(1_000)
        h.sync.setUiHidden(true) // 立即隐藏并取消原定 t=2160 的兜底
        h.advance(500)
        h.sync.setUiHidden(false)
        h.sync.show("戻り", "回来了")
        h.advance(1_000) // 越过旧气泡的兜底到期点
        assertTrue(h.renderer.visible)
        assertEquals(1, h.renderer.hideCount) // 只有 ui-hidden 那一次
        val ttl = h.snap().fallbackMs
        h.advance(ttl - 1_001)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        assertEquals(2, h.renderer.hideCount)
        assertTrue(h.hides().last().contains("by=fallback"))
    }

    // ------------------------------------------------------------------
    // 8. 不可截断语音：状态机只暴露 show/hide
    // ------------------------------------------------------------------

    @Test
    fun rendererOnlyExposesShowAndHideNoSpeechControlExists() {
        val methods = BubbleSync.Renderer::class.java.declaredMethods.map { it.name }.toSet()
        assertEquals(setOf("show", "hide"), methods)
    }

    @Test
    fun complexMixedScenarioOnlyEmitsShowAndHide() {
        val h = Harness()
        // 一来一回：流式 hold + 语气词 + 多句 + 替换 + audio-end
        h.sync.holdBegin() // longPressReaction
        h.sync.speechQueued(1) // playFiller
        h.sync.show("ん？", "嗯？")
        h.sync.holdEnd()
        h.sync.holdBegin() // runTurn
        h.sync.holdBegin() // 若外层再包一次（嵌套 hold 计数）
        h.sync.speechQueued(2)
        h.sync.show("最初の文。", "第一句。")
        h.advance(1_000)
        h.sync.speechEnded(1, hadAudio = true) // 语气词播完，还有 pending=1
        h.advance(5_000)
        h.sync.show("最初の文。続き。", "第一句。后续。")
        h.sync.speechEnded(2, hadAudio = true)
        h.advance(5_000)
        assertTrue(h.renderer.visible) // hold 还在
        h.sync.holdEnd()
        h.advance(5_000)
        assertTrue(h.renderer.visible) // 仍有一层 hold
        h.sync.holdEnd()
        h.advance(149)
        assertTrue(h.renderer.visible)
        h.advance(1)
        assertFalse(h.renderer.visible)
        h.sync.setUiHidden(true)
        h.sync.setUiHidden(false)
        h.advance(60_000)

        assertEquals(3, h.renderer.showCount)
        // ui-hidden 总会幂等调用一次 hide，因此隐藏事件 = audio-end 一次 + ui-hidden 一次
        assertEquals(2, h.renderer.hideCount)
        assertEquals(1, h.hides().size)
        assertTrue(h.hides()[0].contains("by=audio-end"))
        assertTrue(h.logs.any { it.startsWith("ui-hidden token=") })
        assertEquals(0, h.snap().pending)
        assertEquals(0, h.snap().holds)
        assertTrue("所有页面事件只能是 show/hide", h.renderer.events.all { it == "hide" || it.startsWith("show(") })
    }
}
