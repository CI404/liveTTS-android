package com.livetts.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * DS-10 回归：3D 外观页（PMX / glTF / Spine）的静态资源必须齐全，且 Android WebView 下舞台按视口尺寸布局。
 *
 * 背景（用户反馈「不加载 3D 模型」，RC02/RC04 均可在模拟器复现）：
 *  1) `assets/character/pmx.html` 引用 `./style.css`，但 APK 的 `assets/character/` 里从来没有这个文件
 *     （git 历史里也从未提交过）→ `.loading.hidden{display:none}` 不生效，「解析 PMX 并上传贴图…」一直挂在页面上；
 *     同时缺 `html, body { height: 100% }`。
 *  2) 本机 Android WebView（模拟器 WebView 101 / 真机 WebView 158 同款问题）里 `html/body` 的 `height:100%`
 *     与 `100vh` 都解析成 0（实测 `window.innerHeight=837` 正常、`100vh=0px`），绝对定位的 `#stage-wrap`
 *     高度 0 → WebGL canvas 0 高：模型其实画了（renderer drawCalls/triangles 正常）但屏幕上看不见；
 *     `scene.html` 的 `canvas{height:100vh}` 同样为 0 → glTF/Spine 也不显示。
 *     修复与 `assets/live2d/index.html` 的 `#stage{position:fixed}` 同款：舞台改成 fixed（包含块是视口，100% 可用，
 *     且普通定位的 WebGL canvas 在 Android WebView 上不参与合成）。
 *  3) 3D 页没有 probe.js，`window.__probe` 缺 `drain/info/snapshot`，宿主每 2s 调 `drain()` 会抛
 *     `Uncaught TypeError: window.__probe.drain is not a function`。
 *
 * 这些检查直接读仓库里的 assets（与 APK 内同一份文件），不依赖 Android AssetManager。
 */
class CharacterAssetTest {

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

    /** assetsDir = <root>/app/src/main/assets → 仓库根 = 往上 4 层。 */
    private fun projectDir(): File =
        assetsDir().parentFile.parentFile.parentFile.parentFile

    private fun read(rel: String): String {
        val f = File(assetsDir(), rel)
        assertTrue("assets/$rel 应存在", f.isFile)
        return f.readText(Charsets.UTF_8)
    }

    /** 取 HTML 里所有本地 src/href 引用（跳过 http(s)/data/#/绝对路径）。 */
    private fun localRefs(html: String): List<String> {
        val out = ArrayList<String>()
        val re = Regex("""(?:src|href)\s*=\s*["']([^"']+)["']""")
        for (m in re.findAll(html)) {
            val ref = m.groupValues[1].trim()
            if (ref.isEmpty() || ref.startsWith("#") || ref.startsWith("/")) continue
            if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(ref)) continue
            out += ref
        }
        return out
    }

    private fun normalize(path: String): String {
        val parts = ArrayList<String>()
        for (seg in path.replace('\\', '/').split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1) else parts.add("..")
                else -> parts.add(seg)
            }
        }
        return parts.joinToString("/")
    }

    private fun assetOrSnapshotExists(rel: String): Boolean {
        if (File(assetsDir(), rel).isFile) return true
        // 大文件（web/model_data.js、web/lib、vits/onnx）不进仓库源码树，构建时从 assets-link 快照
        // 或鸿蒙源树 stage 进 APK；仓库里能核对的是 assets-link 快照。
        return File(projectDir(), "assets-link/$rel").isFile
    }

    @Test fun pmxPageLocalRefsAllExist() {
        val html = read("character/pmx.html")
        val refs = localRefs(html)
        assertTrue("pmx.html 应引用 style.css（页面样式与 .loading.hidden 都靠它）", refs.any { it.endsWith("style.css") })
        assertTrue("pmx.html 应引用 engine.bundle.js", refs.any { it.endsWith("engine.bundle.js") })
        assertTrue("pmx.html 应引用 scene.js", refs.any { it.endsWith("scene.js") })
        for (ref in refs) {
            val target = normalize("character/$ref")
            assertTrue("pmx.html 引用的 assets/$target 缺失（3D 页会白屏/一直显示加载文案）", File(assetsDir(), target).isFile)
        }
    }

    @Test fun scenePageLocalRefsAllExist() {
        val html = read("character/scene.html")
        val refs = localRefs(html)
        assertTrue("scene.html 应引用 engine.bundle.js", refs.any { it.endsWith("engine.bundle.js") })
        assertTrue("scene.html 应引用 scene.js", refs.any { it.endsWith("scene.js") })
        for (ref in refs) {
            val target = normalize("character/$ref")
            assertTrue("scene.html 引用的 assets/$target 缺失", File(assetsDir(), target).isFile)
        }
    }

    @Test fun live2dIndexRefsExist() {
        val html = read("live2d/index.html")
        val refs = localRefs(html)
        assertTrue("live2d/index.html 应引用 ../web/style.css", refs.any { it.endsWith("web/style.css") })
        for (ref in refs) {
            val target = normalize("live2d/$ref")
            assertTrue("live2d/index.html 引用的 assets/$target 缺失（源树或 assets-link 快照里都没有）", assetOrSnapshotExists(target))
        }
    }

    @Test fun characterStyleCssIsUsable() {
        val css = read("character/style.css")
        assertTrue("style.css 应设置 html/body 撑满视口", Regex("""html\s*,\s*body\s*\{[^}]*height\s*:\s*100%""").containsMatchIn(css))
        assertTrue("style.css 应提供 .loading.hidden{display:none}（否则加载文案永不消失）", Regex("""\.loading\.hidden\s*\{[^}]*display\s*:\s*none""").containsMatchIn(css))
        assertTrue("style.css 应提供 .bubble 基础样式（3D 页气泡）", css.contains(".bubble"))
        assertTrue("style.css 应提供 .bubble.hidden", css.contains(".bubble.hidden"))
    }

    @Test fun stageUsesFixedLayoutNotVh() {
        val pmx = read("character/pmx.html")
        val pmxStyle = Regex("""#stage-wrap\s*\{[^}]*\}""").find(pmx)?.value ?: ""
        assertTrue("#stage-wrap 规则应存在", pmxStyle.isNotEmpty())
        assertTrue("#stage-wrap 必须是 position: fixed（Android WebView 下 html/body 高度与 100vh 都是 0，绝对定位的舞台高度 0）", Regex("""position\s*:\s*fixed""").containsMatchIn(pmxStyle))

        val scene = read("character/scene.html")
        val canvasRule = Regex("""(?m)^\s*canvas\s*\{[^}]*\}""").find(scene)?.value ?: ""
        assertTrue("scene.html 应有 canvas 规则", canvasRule.isNotEmpty())
        assertTrue("scene.html 的 canvas 必须 position: fixed 且用 100% 而不是 100vh（100vh 在本机 WebView 里恒为 0）", Regex("""position\s*:\s*fixed""").containsMatchIn(canvasRule))
        assertFalse("scene.html 的 canvas 不应再用 100vh 定高", Regex("""100vh""").containsMatchIn(canvasRule))
        assertTrue("scene.html 的 canvas 应 width/height 100%", canvasRule.contains("100%"))
    }

    @Test fun threeDProbeHasHostMethods() {
        // 宿主 MainActivity 每 2s 调 window.__probe.drain()；3D 页没有 probe.js，必须自带空实现。
        val sceneJs = read("character/scene.js")
        for (fn in listOf("drain", "info", "snapshot")) {
            assertTrue("scene.js 的 window.__probe 应定义 $fn()（否则每 2s 抛 TypeError）", Regex("""\b$fn\s*\(""").containsMatchIn(sceneJs))
        }
        val pmx = read("character/pmx.html")
        for (fn in listOf("drain", "info", "snapshot")) {
            assertTrue("pmx.html 的 window.__probe 兜底应定义 $fn()", Regex("""__probe\.$fn\s*=""").containsMatchIn(pmx))
        }
    }
}
