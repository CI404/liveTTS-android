package com.livetts.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * DS-17 回归：PMX 生命感控制器（`pmx-life.js`）从鸿蒙主仓**逐字节**移植到 Android，
 * 并在 `pmx.html` 里按鸿蒙 `engine-host.html` 的同序接入（restore → VMD → configure → step → adapter.update）。
 *
 * 为什么需要这些断言：
 *  - 引擎 bundle 与鸿蒙是同一份（SHA-256 19D02933…0534），`PmxLife` 依赖的 PmxAdapter API
 *    （setIdleEnabled / _readIdleParams / updateAnimation / applyMorph / idle.triggerAction / VmdPlayer.morphMap）
 *    全部存在，因此不需要桥接层；但接入顺序错了会「待机 release 擦掉 VMD 首帧」或「生命感覆盖口型」，
 *    这是静态可查的契约，锁在单测里；
 *  - pmx-life.js 必须与鸿蒙同字节（SHA-256 531A2D1F…C68B），后续若有人改了 Android 副本会立刻失败；
 *  - DS-10 的 3D 加载修复（fixed 舞台 / __probe 兜底 / 帧率默认 30）不能被这次接入破坏。
 *
 * 这些检查直接读仓库里的 assets（与 APK 内同一份文件），不依赖 Android AssetManager。
 */
class PmxLifeAssetTest {

    private fun assetsDir(): File {
        val cwd = File("").absoluteFile
        val candidates = listOf(
            File(cwd, "src/main/assets"),
            File(cwd, "app/src/main/assets"),
        )
        candidates.firstOrNull { it.isDirectory }?.let { return it }
        var dir: File? = cwd
        while (dir != null) {
            val a = File(dir, "app/src/main/assets")
            if (a.isDirectory) return a
            val b = File(dir, "src/main/assets")
            if (b.isDirectory) return b
            dir = dir.parentFile
        }
        error("assets dir not found from ${cwd.absolutePath}")
    }

    private fun read(rel: String): String {
        val f = File(assetsDir(), rel)
        assertTrue("assets/$rel 应存在", f.isFile)
        return f.readText(Charsets.UTF_8)
    }

    private fun sha256Hex(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(f.readBytes())
        return digest.joinToString("") { "%02X".format(it) }
    }

    @Test fun pmxLifeMatchesHarmonyByteForByte() {
        val f = File(assetsDir(), "character/pmx-life.js")
        assertTrue("assets/character/pmx-life.js 应存在", f.isFile)
        assertEquals("pmx-life.js 应与鸿蒙主仓同字节（18535 B）", 18535L, f.length())
        assertEquals(
            "pmx-life.js 应与鸿蒙主仓同字节（SHA-256 531A2D1F…C68B）",
            "531A2D1F44DE39BE05D69426BEEB432B42CBB69D71BD31986AFF0A7AE48EC68B",
            sha256Hex(f),
        )
        val src = f.readText(Charsets.UTF_8)
        assertTrue("pmx-life.js 应导出 window.PmxLife", src.contains("root.PmxLife = Life;"))
        for (k in listOf("breathing:", "sway:", "arm:", "headTarget:", "blink:", "actions:")) {
            assertTrue("pmx-life.js 应保留生命感参数 $k", src.contains(k))
        }
        assertFalse(
            "pmx-life.js 不应引入鸿蒙路径/宿主依赖",
            Regex("rawfile|entry/src|@ohos|vitsHost|engine-host", RegexOption.IGNORE_CASE).containsMatchIn(src),
        )
    }

    @Test fun pmxHtmlLoadsPmxLifeLocallyBeforeMainScript() {
        val html = read("character/pmx.html")
        val iEngine = html.indexOf("<script src=\"./engine.bundle.js\"></script>")
        val iLife = html.indexOf("<script src=\"./pmx-life.js\"></script>")
        val iMain = html.indexOf("<script>", if (iLife >= 0) iLife else 0)
        assertTrue("pmx.html 应以本地相对路径加载 ./pmx-life.js", iLife >= 0)
        assertTrue("pmx-life.js 应在 engine.bundle.js 之后加载", iEngine >= 0 && iLife > iEngine)
        assertTrue("pmx-life.js 应在主脚本之前加载（主脚本初始化时 window.PmxLife 已就绪）", iMain > iLife)
    }

    @Test fun pmxHtmlDrivesPmxLifeInHongmengOrder() {
        val html = read("character/pmx.html")
        assertTrue("应声明 pmxLife 控制器", html.contains("var pmxLife = null;"))
        assertTrue("应提供与鸿蒙同签名的 window.liveConversation", html.contains("window.liveConversation = function (listening, thinking)"))
        assertTrue(
            "加载完成后应 new window.PmxLife(adapter, Math.random, pmxAnim.loop)",
            html.contains("new window.PmxLife(adapter, Math.random, pmxAnim.loop)"),
        )
        assertTrue("每帧应 restore 上一帧增量", html.contains("pmxLife.restore();"))
        assertTrue("每帧应 configure(!motionBusy)", html.contains("pmxLife.configure(!motionBusy)"))
        assertTrue(
            "每帧应以鸿蒙同参数调用 step（mode/emotion.name/listening/thinking/pointer/background/longFrame）",
            Regex("""pmxLife\.step\(dt / 1000, params, pmxAnim\.mode, emotion\.name, listeningNow,""").containsMatchIn(html),
        )
        assertTrue("触碰应接 pmxLife.tap(zone)", html.contains("pmxLife.tap(zone)"))
        assertTrue("life 异常应降级为 hostDiag('pmx-life', 'fallback')", html.contains("hostDiag('pmx-life', 'fallback');"))
        assertTrue(
            "切模型/卸载时 pmxAnimDetach 应把 pmxLife 置空",
            Regex("""function pmxAnimDetach\(\) \{\s*\n\s*pmxLife = null;""").containsMatchIn(html),
        )
        assertTrue("pmxAnimState 应暴露 lifeBones（与鸿蒙一致）", html.contains("lifeBones: pmxLife ? pmxLife.slots.length : 0"))
        assertTrue("pmxAnimState 应暴露 lifeAccessories（与鸿蒙一致）", html.contains("lifeAccessories: pmxLife ? pmxLife.tails.length : 0"))
    }

    @Test fun pmxLifeRunsBeforeAdapterUpdateInsideTick() {
        val html = read("character/pmx.html")
        val tickStart = html.indexOf("function tick(dt, now, longFrame)")
        assertTrue("tick(dt, now, longFrame) 应存在", tickStart > 0)
        val tickEnd = html.indexOf("function updateBlink(dt)", tickStart)
        assertTrue("tick 结束锚点应存在", tickEnd > tickStart)
        val tick = html.substring(tickStart, tickEnd)
        val iRestore = tick.indexOf("pmxLife.restore();")
        val iFrame = tick.indexOf("pmxAnimFrame(dt / 1000);")
        val iConf = tick.indexOf("pmxLife.configure(!motionBusy);")
        val iStep = tick.indexOf("pmxLife.step(dt / 1000")
        val iUpdate = tick.indexOf("adapter.update(dt, params);")
        assertTrue("restore 必须在 pmxAnimFrame 之前（先交还骨骼再采样 VMD）", iRestore >= 0 && iRestore < iFrame)
        assertTrue("configure 必须在 pmxAnimFrame 之后、step 之前", iConf > iFrame && iConf < iStep)
        assertTrue("step 必须在 adapter.update 之前（本帧写入由 update 蒙皮）", iStep > 0 && iStep < iUpdate)
        assertTrue("step 必须包在 try/catch 中", tick.substring(iStep - 40, iStep).contains("try"))
        assertTrue("step 的 mood 参数仍是 emotion.name", tick.contains("emotion.name"))
        assertTrue("background 参数兼容 window.liveIdle / window.androidPaused", tick.contains("window.liveIdle || window.androidPaused"))
        assertTrue("longFrame 来自 startLoop 的 dt>100", html.contains("var longFrame = dt > 100;") && html.contains("tick(dt, now, longFrame);"))
        assertTrue("动作活跃时先 configure(false) 让位", tick.contains("if (pmxAnim.mode !== 'none' && pmxAnim.mode !== 'idle') { pmxLife.configure(false); }"))
    }

    @Test fun ds10FixesSurvivePmxLifeIntegration() {
        val html = read("character/pmx.html")
        val css = Regex("""#stage-wrap\s*\{[^}]*\}""").find(html)?.value ?: ""
        assertTrue("DS-10：#stage-wrap 必须仍为 position:fixed", Regex("""position\s*:\s*fixed""").containsMatchIn(css))
        for (fn in listOf("drain", "info", "snapshot")) {
            assertTrue("DS-10：__probe.$fn 兜底不能丢（宿主每 2s 调 drain）", Regex("""__probe\.$fn\s*=""").containsMatchIn(html))
        }
        assertTrue(
            "DS-10：帧率默认 30 的兜底逻辑不能丢",
            html.contains("window.androidFps = isNaN(qf) ? 30 : (qf > 0 ? Math.min(240, qf) : 0)"),
        )
        assertTrue(
            "DS-06：startLoop 切片锚点必须保留（test_pmx_loop.mjs 依赖）",
            html.contains("\n\n  function startLoop() {") && html.contains("\n  // 真实帧率：按 rAF 时间差统计"),
        )
    }
}
