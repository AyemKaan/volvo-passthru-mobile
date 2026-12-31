# ============================================================================
# Volvo PassThru Mobile — Deterministic Offline DTC Asset Generator
# Author  : Kaan Yıldırım (Ayem Kaan Yildirim)
# Website : https://kaanyildirim.com/
# Repo    : https://github.com/AyemKaan/volvo-passthru-mobile
# Copyright (C) 2026 Kaan Yıldırım — Licensed under GNU GPL-3.0
# SPDX-License-Identifier: GPL-3.0-or-later
# ============================================================================
# Reads volvo_service_reference.generated.h (30,236 variants) +
# volvo_dtc_full.generated.h (4,147 fallback entries) from the desktop
# volvo-passthru-cem companion repository and writes a compact deterministic
# TSV asset (MODULE\tCODE\tTR\tEN\n) into app/src/main/assets/dtc_catalog.tsv.
# ============================================================================
import argparse
import pathlib
import re
from collections import OrderedDict

REPO_ROOT = pathlib.Path(__file__).resolve().parents[1]
DEFAULT_OUT = REPO_ROOT / "app" / "src" / "main" / "assets" / "dtc_catalog.tsv"


def resolve_default_src() -> pathlib.Path:
    for name in ("volvo-passthru-cem", "volvo_github", "volvo"):
        cand = REPO_ROOT.parent / name
        if (cand / "volvo_service_reference.generated.h").is_file():
            return cand
    return REPO_ROOT.parent / "volvo-passthru-cem"


def clean_field(s: str) -> str:
    s = s.replace("\\\"", "\"").replace("\\\\", "\\").replace("\\n", " ").replace("\\r", " ").replace("\\t", " ")
    s = " ".join(s.split())
    return s.strip()


def strip_leading_code(code: str, text: str) -> str:
    if text.upper().startswith(code.upper() + " "):
        return text[len(code) + 1:].strip()
    if text.upper().startswith(code.upper() + ":"):
        return text[len(code) + 1:].strip()
    return text


def is_placeholder(code: str, text: str) -> bool:
    if not text:
        return True
    low = text.lower()
    if "arıza teşhis kodu (" in low or "diagnostic trouble code (" in low:
        return True
    return low == code.lower()


def append_unique(existing_list, value, max_chars=220):
    if not value or value in existing_list:
        return
    joined = " / ".join(existing_list + [value])
    if len(joined) <= max_chars or not existing_list:
        existing_list.append(value[:max_chars])


def main():
    ap = argparse.ArgumentParser(description="Build deterministic offline Volvo DTC TSV asset.")
    ap.add_argument("--src-dir", type=pathlib.Path, default=resolve_default_src(), help="Path to volvo-passthru-cem directory")
    ap.add_argument("--out", type=pathlib.Path, default=DEFAULT_OUT, help="Output dtc_catalog.tsv path")
    args = ap.parse_args()

    svc_text = (args.src_dir / "volvo_service_reference.generated.h").read_text(encoding="utf-8")
    m_start = svc_text.find("static const VolvoServiceDtcVariant VOLVO_SERVICE_DTC_VARIANTS[] = {")
    if m_start < 0:
        raise RuntimeError("VOLVO_SERVICE_DTC_VARIANTS not found")
    m_end = svc_text.find("};", m_start)
    svc_block = svc_text[m_start:m_end]

    pat_svc = re.compile(
        r'\{\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*,'
    )
    entries = OrderedDict()
    variant_count = 0

    for m in pat_svc.finditer(svc_block):
        code = clean_field(m.group(1)).upper()
        mod = clean_field(m.group(2)).upper()
        tr = strip_leading_code(code, clean_field(m.group(4)))
        en = strip_leading_code(code, clean_field(m.group(5)))
        if not code:
            continue
        if not mod:
            mod = code.split("-", 1)[0] if "-" in code else "*"
        variant_count += 1
        key = (mod, code)
        if key not in entries:
            entries[key] = [[], []]
        if not is_placeholder(code, tr):
            append_unique(entries[key][0], tr)
        if not is_placeholder(code, en):
            append_unique(entries[key][1], en)

    full_text = (args.src_dir / "volvo_dtc_full.generated.h").read_text(encoding="utf-8")
    f_start = full_text.find("static const VolvoDtcRecord VOLVO_FULL_DTC_TABLE[] = {")
    if f_start < 0:
        raise RuntimeError("VOLVO_FULL_DTC_TABLE not found")
    f_end = full_text.find("};", f_start)
    full_block = full_text[f_start:f_end]

    pat_full = re.compile(
        r'\{\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*,\s*"((?:[^"\\]|\\.)*)"\s*,'
    )
    legacy_added = 0
    for m in pat_full.finditer(full_block):
        code = clean_field(m.group(1)).upper()
        mod = clean_field(m.group(2)).upper()
        tr = strip_leading_code(code, clean_field(m.group(3)))
        en = strip_leading_code(code, clean_field(m.group(4)))
        if not code:
            continue
        tr_ok = not is_placeholder(code, tr)
        en_ok = not is_placeholder(code, en)
        if not tr_ok and not en_ok:
            continue
        key = (mod, code)
        if key not in entries:
            entries[key] = [[], []]
            legacy_added += 1
        if not entries[key][0] and tr_ok:
            append_unique(entries[key][0], tr)
        if not entries[key][1] and en_ok:
            append_unique(entries[key][1], en)

    args.out.parent.mkdir(parents=True, exist_ok=True)
    lines = []
    for (mod, code), (tr_list, en_list) in entries.items():
        tr_out = " / ".join(tr_list) if tr_list else " / ".join(en_list)
        en_out = " / ".join(en_list) if en_list else " / ".join(tr_list)
        if not tr_out and not en_out:
            continue
        lines.append(f"{mod}\t{code}\t{tr_out}\t{en_out}")

    raw_bytes = ("\n".join(lines) + "\n").encode("utf-8")
    args.out.write_bytes(raw_bytes)

    print(f"Service variants scanned: {variant_count}")
    print(f"Legacy non-placeholder records added: {legacy_added}")
    print(f"Total unique (module, code) rows written: {len(lines)}")
    print(f"TSV asset bytes: {len(raw_bytes):,} -> {args.out}")


if __name__ == "__main__":
    main()
