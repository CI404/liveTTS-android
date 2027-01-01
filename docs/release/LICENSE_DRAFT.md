# 许可证建议（LICENSE 草案）

> 状态：P0 交付物（A5），2026-12-11
> **已落地（2027-01-01，DS-16，RC04 发布文档与许可对齐）**：仓库根 `LICENSE` 已按本文结论从官方源原样落盘 —— Apache License 2.0，11,358 字节，LF，无 BOM，SHA-256 `CFC7749B96F63BD31C3C42B5C471BF756814053E847C10F3EB003417BC523D30`（取自 <https://www.apache.org/licenses/LICENSE-2.0.txt>，未改写正文，保留官方附录占位）。根 `NOTICE` 尚未落盘（可选，待项目版权人署名确定后由 Lead 决定）；第三方组件与资产不在本许可内，见 `THIRD_PARTY_NOTICES.md` §0。以下为原始决策记录，保留。
> 结论：**用 Apache-2.0**。本文给理由、给落地步骤、给要贴的具体行。
> 这里**不抄写许可证全文** —— 许可证全文必须从官方站点原样复制，手打一份是给自己埋坑。

---

## 1. 结论

**本项目代码采用 [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0)。**

- 许可证正文：从 <https://www.apache.org/licenses/LICENSE-2.0.txt> 下载后**原样**保存为仓库根目录 `LICENSE`（不改一个字）。
- 版权行（`NOTICE` 里写，`LICENSE` 末尾的附录模板可选填）：

```
Copyright 2026 <你的名字或组织>
```

- 本许可**只覆盖**本仓库内我们自己的代码与文档。第三方资产与 Live2D Cubism Core **不在**本许可范围内（见 `THIRD_PARTY_NOTICES.md` §0）。

---

## 2. MIT vs Apache-2.0：差在哪（决策用）

| 维度 | MIT | Apache-2.0 | 对本项目的意义 |
|---|---|---|---|
| 篇幅 | 约 170 词 | 约 10 页 | MIT 好读；Apache 长但是标准文本，不用自己解释 |
| 版权与许可声明 | 必须保留 | 必须保留 | 平手 |
| **专利授权** | **不提供明示授权** | **§3 明示授予专利许可** | **本项目最需要这一条**：涉及 llama.cpp / ONNX 推理，贡献者随手写的实现可能带上别人的专利，明示授权 + 报复条款能让下游放心用 |
| 专利报复 | 无 | 有（§3 末段） | 有人拿本项目去告专利侵权时，其许可自动终止 |
| 商标 | 未提及 | **明确不授予商标权**（§6） | 避免有人用 `liveTTS` 名字做衍生品牌 |
| 修改标注 | 不要求 | 要求标注"被修改过"（§4(b)） | 略麻烦，但正好逼我们写清"相对上游改了什么"（对 JNI 裁剪尤其有用） |
| NOTICE 机制 | 无 | 有（§4(d)） | `THIRD_PARTY_NOTICES.md` 有了天然的挂载点 |
| 与 GPLv2 兼容 | 兼容 | **不兼容** | 本项目不打算与 GPLv2 代码混合，无影响 |
| 生态一致 | —— | 与 AndroidX / Compose / Kotlin 相同 | 贡献者不用再学一份 |
| 一个真实缺点 | 有的公司内部合规流程对 MIT 也要走一遍 | 少数公司对 Apache 的专利条款更谨慎（怕被反诉） | 影响极小 |

**推荐 Apache-2.0 的三个理由（按重要性）：**

1. **专利授权**。这是唯一一条 MIT 给不了、而本项目真正需要的东西。
2. **NOTICE 机制**。本项目第三方组件多（MIT / Apache / 专有 / CC BY 混在一起），有一个法定挂载点能显著降低"漏署名"的概率。
3. **与 Android 生态一致**，减少贡献者的认知成本。

**如果用户偏好极简**：MIT 也完全可用。那就必须在 `README.md` 里加一句
"本项目按 MIT 许可发布，不包含明示的专利授权"，让使用者知道边界。

---

## 3. 落地步骤（5 分钟）

```powershell
Set-Location '<local-path>'

# 1) 取官方正文（不要手打）
Invoke-WebRequest -Uri 'https://www.apache.org/licenses/LICENSE-2.0.txt' -OutFile 'LICENSE'

# 2) 校验：开头应为 "Apache License"、含 "Version 2.0"
Get-Content LICENSE -TotalCount 3
(Get-Content LICENSE -Raw).Contains('Version 2.0, January 2004')   # 期望 True

# 3) 建 NOTICE（内容见 THIRD_PARTY_NOTICES.md §3）
New-Item -ItemType File -Path NOTICE -Force | Out-Null

# 4) 确认编码：无 BOM
$bytes = [System.IO.File]::ReadAllBytes('LICENSE')[0..2]
if ($bytes[0] -eq 0xEF) { "有 BOM，需要去掉" } else { "无 BOM，OK" }
```

然后在 `README.md` 里加"许可"一节（`README_DRAFT.md` 已写好）。

---

## 4. 源文件头（可选，但建议）

至少给 `app/src/main/java/**` 与 `native/*.cpp` 的核心文件加一个短头，明确"这是 Apache-2.0 而不是某个第三方许可"：

```kotlin
/*
 * liveTTS-Android
 * Copyright 2026 <你的名字或组织>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
```

**不要**给下面这些文件加这个头（它们不是我们的代码，加了就是许可污染）：

- `app/src/main/assets/web/lib/*.js`（第三方前端库）
- 任何 `live2dcubismcore*.js`（专有）
- 用户自备的模型/卡

---

## 5. 三个必须在 README/NOTICE 里说清的事实

写错任何一个都会变成 issue，甚至变成投诉：

| # | 事实 | 该写在哪 |
|---|---|---|
| 1 | **本仓库不含任何角色资产**（模型、语音、卡），也不含 Live2D Cubism Core | README 顶部醒目位置 + NOTICE |
| 2 | 我们的 `LICENSE` **不覆盖**第三方组件与用户自备资产 | NOTICE §0 + README 许可节 |
| 3 | Live2D Cubism Core 是**专有软件**，不是开源；它的使用与发布受 Live2D 自己的协议约束 | THIRD_PARTY_NOTICES §2.3 + 应用内"关于"页 |

---

## 6. 是否需要 `LICENSE` 之外的东西

| 文件 | 要不要 | 说明 |
|---|---|---|
| `LICENSE` | **要** | Apache-2.0 全文 |
| `NOTICE` | **要**（Apache-2.0 §4(d) 要求随分发附带） | 见模板 |
| `THIRD_PARTY_NOTICES.md` | **要** | 本项目的第三方清单 |
| `CONTRIBUTING.md` | 建议要 | 至少写清"不要提交角色资产与 Live2D 运行时" |
| `CODE_OF_CONDUCT.md` | 可选 | 单人项目可省 |
| `SECURITY.md` | 建议要 | 一句话："本应用不上传对话内容；漏洞请私下报告" |
| `COPYING` / `LICENSE.md` 等其他命名 | **不要** | 多个许可证文件会让人分不清主从，`LICENSE` 一个就够 |
