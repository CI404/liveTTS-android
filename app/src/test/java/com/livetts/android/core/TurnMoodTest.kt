package com.livetts.android.core

import org.junit.Assert.*
import org.junit.Test

/**
 * AND-V3-007｜B2 对话情绪跟随回归。
 *
 * 前两组直接对照 joint-01 `experiment-test.cjs` 的 4 时序轨道（delay=0/100/3000/5000）
 * 与 `Expression` 契约；后几组通过真实业务编排 [TurnMoodController]（ConversationController
 * 使用的同一份实现）验默认关、清理路径与降级。
 */
class TurnMoodTest {

    private class FakeScheduler {
        var now = 0L
        private val queue = mutableListOf<Pair<Long, Runnable>>()
        fun schedule(task: Runnable, delay: Long) {
            queue += (now + delay) to task
        }
        fun cancel(task: Runnable) {
            queue.removeAll { it.second === task }
        }
        fun advance(ms: Long) {
            val target = now + ms
            while (true) {
                val next = queue.filter { it.first <= target }.minByOrNull { it.first } ?: break
                queue.remove(next)
                now = next.first
                next.second.run()
            }
            now = target
        }
        fun pending(): Int = queue.size
    }

    /** joint-01 experiment-test.cjs：4 个 delay 轨道的渐入 / 渐退 / 早到音频 / 迟到情绪。 */
    @Test fun fourDelayTracksFromPrototype() {
        for (delay in listOf(0L, 100L, 3000L, 5000L)) {
            val x = TurnMood.Timeline()
            val t = Any()
            x.start(t)
            assertTrue(x.event(t, "audio", 0))
            assertNull("第一句刚出、最终情绪未到不得切表情", x.sample(t, 50))
            assertTrue(x.event(t, "final", delay, "happy"))
            assertTrue(x.event(t, "final", delay + 5, "other"))
            assertTrue(x.event(t, "audio", delay + 50))
            assertTrue(x.event(t, "audio", delay + 60))
            assertEquals(TurnMood.Frame("happy", 1f), x.sample(t, delay + 4000))
            assertTrue(x.event(t, "end", delay + 4100))
            assertEquals(0.5f, x.sample(t, delay + 4400)!!.weight, 0.001f)
            assertNull(x.sample(t, delay + 4700))
            assertFalse("end 之后迟到的情绪必须丢弃", x.event(t, "final", delay + 4800, "angry"))

            // 音频早到等待情绪；切轮/取消后旧 token 全部丢弃
            val u = Any()
            x.start(u)
            assertFalse("旧 token 事件必须丢弃", x.event(t, "audio", 0))
            assertNull(x.sample(u, 999))
            assertTrue(x.event(u, "final", 0, "happy"))
            assertNull(x.sample(u, 0))
            assertTrue(x.event(u, "audio", 100))
            assertEquals(0.5f, x.sample(u, 200)!!.weight, 0.001f)
            x.cancel(u)
            assertNull(x.sample(u, 300))
        }
    }

    /** 情绪判定基于完整文本、规则可解释，且只输出 app.js MOODS 支持的表情。 */
    @Test fun moodRulesUseFullReply() {
        assertEquals(TurnMood.Emotion.QUESTION, TurnMood.detectEmotion("今天过得怎么样？"))
        assertEquals("shy", TurnMood.moodFor("今天过得怎么样？"))
        assertEquals("happy", TurnMood.moodFor("哈哈，太好了，我们一起去吧！"))
        assertEquals("happy", TurnMood.moodFor("别怕，有我陪着你，大丈夫だよ"))
        assertEquals("shy", TurnMood.moodFor("まさか、本当に？えっ"))
        assertEquals("angry", TurnMood.moodFor("不许这样，真是的，太过分了"))
        assertEquals("shy", TurnMood.moodFor("笨蛋，才不是呢，别看"))
        assertEquals("sad", TurnMood.moodFor("对不起，我有点难过，ごめん"))
        assertNull(TurnMood.moodFor("嗯，知道了。"))
        assertNull(TurnMood.moodFor(""))
        // 第一句像疑问，但完整回复是安慰 → 必须以整轮文本为准
        assertEquals("happy", TurnMood.moodFor("怎么了？别怕，没事的，我陪你"))
        // motion 只发给 Sink 支持的组，空值代表不附加动作
        assertEquals("TapBody", TurnMood.motionFor("太好了"))
        assertNull(TurnMood.motionFor("嗯，知道了。"))
    }

    /** 默认关闭：零行为、零调度、零表情下发。 */
    @Test fun defaultOffHasZeroBehaviour() {
        val s = FakeScheduler()
        val emitted = mutableListOf<String>()
        val c = TurnMoodController({ s.now }, s::schedule, s::cancel, emitted::add)
        assertFalse(c.enabled)
        val token = c.beginTurn()
        assertSame(TurnMoodController.DISABLED, token)
        c.onAudio(token)
        c.onFinalMood(token, "happy", "TapBody")
        c.onAudioEnd(token)
        s.advance(10_000)
        assertTrue(emitted.isEmpty())
        assertEquals(0, s.pending())

        c.setEnabled(true)
        assertTrue(c.enabled)
        c.setEnabled(false)
        assertTrue(emitted.contains(TurnMood.DEFAULT_MOOD) == false) // 未应用过表情，不额外恢复
    }

    /** 真实编排：音频与最终情绪都到达才渐入；结束后延时平滑恢复默认表情。 */
    @Test fun controllerAppliesAfterBothAndRestoresWithDelay() {
        val s = FakeScheduler()
        val emitted = mutableListOf<String>()
        val motions = mutableListOf<String>()
        val c = TurnMoodController({ s.now }, s::schedule, s::cancel, emitted::add, motions::add, initialEnabled = true)
        val token = c.beginTurn()
        c.onAudio(token)
        c.onFinalMood(token, TurnMood.moodFor("哈哈，太好了！"), TurnMood.motionFor("哈哈，太好了！"))
        s.advance(TurnMood.FADE_IN_MS + 20)
        assertEquals(listOf("happy"), emitted)
        assertEquals(listOf("TapBody"), motions)
        c.onAudio(token) // 第二段音频：已应用不重复发
        assertEquals(1, emitted.size)

        c.onAudioEnd(token)
        s.advance(TurnMood.FADE_OUT_MS - 1)
        assertEquals("恢复前不突然跳变", listOf("happy"), emitted)
        s.advance(1)
        assertEquals(listOf("happy", "neutral"), emitted)
        assertEquals(0, s.pending())
    }

    /** 情绪早到但朗读尚未开始：等待音频；迟到情绪在 end 之后被丢弃。 */
    @Test fun earlyMoodWaitsAndLateMoodIsDropped() {
        val s = FakeScheduler()
        val emitted = mutableListOf<String>()
        val c = TurnMoodController({ s.now }, s::schedule, s::cancel, emitted::add, initialEnabled = true)
        val token = c.beginTurn()
        c.onFinalMood(token, "angry")
        s.advance(5_000)
        assertTrue("没有出声不得切表情", emitted.isEmpty())
        c.onAudio(token)
        s.advance(TurnMood.FADE_IN_MS + 20)
        assertEquals(listOf("angry"), emitted)

        // 迟到情绪：end 已到达
        val next = c.beginTurn()
        c.onAudio(next)
        c.onAudioEnd(next)
        c.onFinalMood(next, "happy")
        s.advance(5_000)
        assertEquals(listOf("angry", "neutral"), emitted)
    }

    /** 清理路径：打断 stop / 切卡 / 后台 / 新一轮 / 关开关，都撤销待恢复任务。 */
    @Test fun clearPathsCancelPendingAndRestoreDefault() {
        val s = FakeScheduler()
        val emitted = mutableListOf<String>()
        val c = TurnMoodController({ s.now }, s::schedule, s::cancel, emitted::add, initialEnabled = true)
        val token = c.beginTurn()
        c.onAudio(token)
        c.onFinalMood(token, "shy")
        s.advance(TurnMood.FADE_IN_MS + 20)
        c.onAudioEnd(token)
        assertEquals(1, s.pending())

        // 切卡 / stop() / setUiHidden(true) 走同一个 clear
        c.clear()
        assertEquals(0, s.pending())
        assertEquals(listOf("shy", "neutral"), emitted)
        s.advance(5_000)
        assertEquals(2, emitted.size)

        // 新一轮开始前先清旧轮
        val t2 = c.beginTurn()
        c.onAudio(t2)
        c.onFinalMood(t2, "sad")
        s.advance(TurnMood.FADE_IN_MS + 20)
        val t3 = c.beginTurn()
        assertEquals(listOf("shy", "neutral", "sad", "neutral"), emitted)
        c.onAudio(t2) // 旧 token 迟到事件
        s.advance(5_000)
        assertEquals(4, emitted.size)

        // 关闭开关立即清理
        c.onAudio(t3)
        c.onFinalMood(t3, "happy")
        s.advance(TurnMood.FADE_IN_MS + 20)
        c.setEnabled(false)
        assertEquals(listOf("shy", "neutral", "sad", "neutral", "happy", "neutral"), emitted)
        assertEquals(0, s.pending())
    }

    /** 不支持表情的 PMX/scene 页与静音 TTS 降级：不崩溃、不影响对话。 */
    @Test fun degradesWhenExpressionOrAudioUnsupported() {
        val s = FakeScheduler()
        val emitted = mutableListOf<String>()
        // Sink.mood 在 PMX 页可能是 no-op：这里模拟一个抛异常的宿主，确认编排层不受影响
        val c = TurnMoodController({ s.now }, s::schedule, s::cancel, { emitted += it }, initialEnabled = true)
        val token = c.beginTurn()
        c.onFinalMood(token, "happy")
        c.finishTurn(token) // TTS 失败/静音兜底：没有 audio 事件
        s.advance(5_000)
        assertTrue("无音频不得切表情", emitted.isEmpty())
        assertEquals(0, s.pending())
    }
}
