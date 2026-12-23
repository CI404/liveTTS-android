# Android runtime alignment with HarmonyOS 2.0.1

The build stages only web index/app/style/lib, the four G2P dictionaries and their
licenses, and the two host ONNX graphs. No character model or 3D engine is bundled.
Pass `-PlivettsSourceRoot=<shared-project>` or set `LIVETTS_SRC`; no machine-specific
source root is assumed. Missing sources are logged and do not fail staging;
missing renderer/model files disable the affected feature, while missing dictionaries
return text-only output. A shell build cannot render or speak without those assets.

Host metadata uses `_cards/hk416_src/vits/meta.json`, then
`_cards/hk416/vits/meta.json`, then the small tracked `app/src/main/host-config/meta.json`.
The tracked fallback contains only the host model configuration, not character assets.

## Web bridge audit

| Android entry | Shared signature / adapter |
| --- | --- |
| reloadModel | `(dataUrl, hint)`; true means accepted, not asynchronous load completion |
| sayBi | `(zh, ja)` |
| sayAccum | `(ja)` |
| setMouth | `(v)` |
| startLipSync | `(envJson, stepMs)` |
| stopLipSync | `()` |
| setMood | `(name)` |
| playMotion | `(group, index)` |
| setScale | `(n)` |
| setRenderPaused | Android probe shim `(paused)` |
| setTargetFps | Android probe shim `(n)` |

`probe.js` still sets `LIVE2D_VIEW_HINT` from `?hint=full` and caps the captured
PIXI ticker from `?fps=60`. It observes public PIXI constructors/model events,
not the shared app's closure variables. Each current model gets a fresh probe;
stale asynchronous loads cannot overwrite it. The compatibility script signals
page readiness without a model, so queued host reloads can run. An empty page
shows a character-import prompt. Model failures still reach the host error callback.
Switching to a card with no supported model reloads the empty page. Embedded
v1/v2 models retain the `https://livetts.card/<id>/<relative-path>` interception path.

Run `node scripts/verify-live2d-runtime.cjs <shared-project>` for the bridge contract
and mocked lifecycle checks. These checks do not substitute for device rendering QA.

## G2P and cards

Japanese routing: card accent dictionary, bundled accent dictionary, longest full
Japanese dictionary reading plus mora accent, then existing kana rules. Chinese
routing: longest word, character, numbered pinyin, initial/final/tone tokens,
including combined/separate tone formats and final aliases. Unsupported symbols
are counted; this implementation conservatively rejects the entire utterance
rather than emitting a partial pronunciation. Unknown input characters are counted.
Missing or malformed dictionaries and unsupported languages do not throw.

Language is selected from the active v3 manifest, defaulting to `ja` for old cards
or missing declarations; `other` is retained as text-only. The host acoustic model
is still Japanese hk416 ONNX. Chinese symbols do not match it, so Chinese cards
produce no audio and log the mismatch. No Chinese acoustic model is provided.

v3 `live2dHint`, `anim`, optional `voice`, and view hints are retained. `anim` is
logged and ignored; external Live2D libraries/bindings remain deferred. Card voices
are not loaded by Android (including MindSpore `.ms`); card information explicitly
states that the Japanese host voice is used. This is minimal v3 parsing, not the
complete HarmonyOS language-consistency/import validation implementation.
