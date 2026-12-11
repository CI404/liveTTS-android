# -*- coding: utf-8 -*-
"""
A2 probe: Japanese G2P, a 1:1 Python port of
    E:\\liveTTS\\entry\\src\\main\\ets\\services\\G2P.ets

This file is deliberately written as a *structural* mirror of the ArkTS original
(and therefore of the Kotlin port) so the two can be diffed by eye:
same method names, same branch order, same constants.

Pipeline:  text --(accent dict, longest match first)--> phoneme string --> ids
           text --(kana table + long-vowel/trailing rules)--> phonemes (fallback)

The phoneme string is IPA-ish, NOT the VITS symbol table: it gets filtered
char-by-char through meta.symbols, and anything not in symbols is dropped.

Reference implementations live at:
    G2P.ets      (this file's source)
    TtsText.ets  (normalize/split/normalizePeak)
"""
from __future__ import annotations

import json
import os
from typing import Dict, List, Optional

# --- punctuation that the kana/rule path passes straight through -------------
# Mirrors the ArkTS constant:  '-,.!?…~ '  plus the explicit CJK branches.
SENT_END = "。！？!?\n"
TRAIL_OK = "。！？!?,.、"

# kana whose last character triggers the long-vowel merge with the next う/い
O_DAN = "おこごそぞとのほぼぽもよろょ"
E_DAN = "えけげせぜてでねへべぺめれ"

INVISIBLE = "\ufeff\u200b\u200c\u200d\u3000"


class G2PResult:
    __slots__ = ("phonemes", "ids", "dict_hit_ratio")

    def __init__(self) -> None:
        self.phonemes: str = ""
        self.ids: List[int] = []
        self.dict_hit_ratio: float = 0.0


def normalize(text: str) -> str:
    """Port of TtsText.normalize: kill invisible chars, squeeze spaces, trim."""
    s = text
    for ch in INVISIBLE:
        s = s.replace(ch, " ")
    while "  " in s:
        s = s.replace("  ", " ")
    return s.strip()


def split_text(text: str, max_chars: int = 40) -> List[str]:
    """Port of TtsText.split: sentence split + hard split at 2*maxChars."""
    s = normalize(text)
    if not s:
        return []
    by_sent: List[str] = []
    buf = ""
    for ch in s:
        buf += ch
        if ch in SENT_END and buf.strip():
            by_sent.append(buf.strip())
            buf = ""
    if buf.strip():
        by_sent.append(buf.strip())

    out: List[str] = []
    hard_limit = max_chars * 2
    for seg in by_sent:
        while len(seg) > hard_limit:
            out.append(seg[:hard_limit])
            seg = seg[hard_limit:]
        if not seg.strip():
            continue
        if any(c not in TRAIL_OK for c in seg):
            out.append(seg)
    return out


class G2P:
    def __init__(self, symbols: List[str], add_blank: bool) -> None:
        self.symbols = list(symbols)
        self.add_blank = bool(add_blank)
        self.sym2id: Dict[str, int] = {s: i for i, s in enumerate(symbols)}

        self.kana_map: Dict[str, List[str]] = {}
        self.accent: Dict[str, str] = {}
        self.accent_keys: List[str] = []
        self.max_key_len: int = 1
        self.loaded: bool = False

    # ------------------------------------------------------------------ load
    def load(self, kana_table_path: str, accent_dict_path: str) -> None:
        if kana_table_path and os.path.isfile(kana_table_path):
            with open(kana_table_path, "r", encoding="utf-8") as f:
                rows = json.load(f)
            for r in rows:
                self.kana_map[r["kana"]] = r["phonemes"]

        # 「は」alone is a topic particle -> wa; 「へ」 -> e
        self.kana_map["は"] = ["w", "a"]
        self.kana_map["へ"] = ["e"]
        # 「ー」 must go through the long-vowel rule, not the table
        self.kana_map.pop("ー", None)

        if accent_dict_path and os.path.isfile(accent_dict_path):
            with open(accent_dict_path, "r", encoding="utf-8") as f:
                self._load_accent_json(json.load(f))
        self.loaded = True

    def _load_accent_json(self, root: dict) -> None:
        entries = root.get("entries") if isinstance(root, dict) else None
        if not entries:
            return
        for e in entries:
            self.accent[e["w"]] = e["p"]
        self.accent_keys = sorted(self.accent.keys(), key=len, reverse=True)
        self.max_key_len = max((len(k) for k in self.accent_keys), default=1)

    # -------------------------------------------------------------- helpers
    @staticmethod
    def kata_to_hira(s: str) -> str:
        out = []
        for ch in s:
            c = ord(ch)
            if 0x30A1 <= c <= 0x30F6:
                out.append(chr(c - 0x60))
            else:
                out.append(ch)
        return "".join(out)

    @staticmethod
    def is_kanji(ch: str) -> bool:
        return 0x4E00 <= ord(ch) <= 0x9FFF

    @staticmethod
    def is_vowel_symbol(p: str) -> bool:
        return p in ("a", "i", "u", "e", "o")

    # --------------------------------------------------- kana -> phoneme list
    def kana_to_phonemes(self, text: str) -> List[str]:
        hira = G2P.kata_to_hira(text)
        out: List[str] = []
        last_seg = ""
        i = 0
        n = len(hira)
        while i < n:
            matched = False
            for ln in (2, 1):
                if i + ln > n:
                    continue
                seg = hira[i:i + ln]
                ph = self.kana_map.get(seg)
                if ph is None:
                    continue
                # long vowel: o-dan + う, e-dan + い
                if (seg == "う" and out and last_seg
                        and out[-1] == "o" and last_seg[-1] in O_DAN):
                    out.append("o")
                elif (seg == "い" and out and last_seg
                        and out[-1] == "e" and last_seg[-1] in E_DAN):
                    out.append("e")
                else:
                    out.extend(ph)
                last_seg = seg
                i += ln
                matched = True
                break
            if matched:
                continue

            ch = hira[i]
            if ch == "っ":
                out.append("Q")
            elif ch == "ん":
                out.append("N")
            elif ch == "ー":
                for k in range(len(out) - 1, -1, -1):
                    if G2P.is_vowel_symbol(out[k]):
                        out.append(out[k])
                        break
            elif ch == "、":
                out.append(",")
            elif ch == "。":
                out.append(".")
            elif ch == "！":
                out.append("!")
            elif ch == "？":
                out.append("?")
            elif ch in "-,.!?…~ ":
                out.append(ch)
            last_seg = ch
            i += 1
        return out

    @staticmethod
    def phonemes_to_ipa(phs: List[str]) -> str:
        """Replicates zh_ja_mixture_cleaners' Japanese substitutions.
        ORDER MATTERS: u->ɯ must come last or it eats the source of nothing else,
        but ch->ʧ must precede because 'ch' contains no 'u' anyway - keeping the
        original order is what makes output byte-identical to the ArkTS version."""
        s = "".join(phs)
        s = s.replace("ch", "ʧ")
        s = s.replace("sh", "ʃ")
        s = s.replace("cl", "Q")
        s = s.replace("ts", "ʦ")
        s = s.replace("u", "ɯ")
        return s

    # --------------------------------------------------- text -> phoneme str
    def to_phonemes(self, text: str) -> str:
        out = ""
        buf = ""
        hit_len = 0
        total_len = 0

        def flush() -> None:
            nonlocal buf, out
            if buf:
                out += G2P.phonemes_to_ipa(self.kana_to_phonemes(buf))
                buf = ""

        i = 0
        n = len(text)
        while i < n:
            hit: Optional[str] = None
            hit_n = 0
            max_ln = min(self.max_key_len, n - i)
            for ln in range(max_ln, 0, -1):
                seg = text[i:i + ln]
                v = self.accent.get(seg)
                if v is not None:
                    hit = v
                    hit_n = ln
                    break
            if hit is not None:
                flush()
                out += hit
                hit_len += hit_n
                total_len += hit_n
                i += hit_n
            else:
                ch = text[i]
                if G2P.is_kanji(ch):
                    # unrecorded kanji: no on-device reading source, skip it
                    flush()
                    total_len += 1
                    i += 1
                    continue
                buf += ch
                total_len += 1
                i += 1
        flush()
        return out

    # -------------------------------------------------------- text -> ids
    def text_to_ids(self, text: str) -> G2PResult:
        res = G2PResult()
        ipa = self.to_phonemes(text)
        res.phonemes = ipa

        raw: List[int] = []
        for ch in ipa:
            idx = self.sym2id.get(ch)
            if idx is not None:
                raw.append(idx)
        if not raw:
            return res

        if self.add_blank:
            ids: List[int] = []
            for r in raw:
                ids.append(0)
                ids.append(r)
            ids.append(0)
            res.ids = ids
        else:
            res.ids = raw
        return res


def load_from_meta(meta: dict, tts_dir: str) -> G2P:
    """Convenience: build a G2P straight from a card meta.json."""
    g = G2P(meta["symbols"], bool(meta["add_blank"]))
    g.load(os.path.join(tts_dir, os.path.basename(meta["kana_table"])),
           os.path.join(tts_dir, os.path.basename(meta["accent_dict"])))
    return g
