#!/usr/bin/env python3
"""
Standalone builder for the MADFUT 27 card database (cards.zip + cards.json).

Uses ONLY Python standard library modules.
Sources (strictly MADFUT 27, not EA FC 27):
  - https://madfutdata.com/27/json/realm27.json
  - https://firestore.googleapis.com/v1/projects/trivela-madfut/databases/(default)/documents
      collections: objectives, sbcGroups, draftLeagues, updates, images (docs starting with "27_")
  - https://madfutdata.com/27/js/Mappings.js
  - https://madfutdata.com/27/json/color.json
  - https://mf-data.b-cdn.net/27/Badges/{Clubs,Leagues,Nations}/*

Output format matches the Android app (and is also compatible with nuccig/hilo-helper schema):
  - cartas.json
  - nomes.json
  - assets/clubes/{id}.png
  - assets/ligas/{id}.png
  - assets/nacoes/{id}.png
  - assets/tipos/{tipo}.png
Packaged into cards.zip + cards.json (SHA-256 manifest).
"""

from __future__ import annotations

import argparse
import concurrent.futures
import hashlib
import io
import json
import os
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from datetime import datetime, timezone
from pathlib import Path

SITE = "https://madfutdata.com"
FS = "https://firestore.googleapis.com/v1/projects/trivela-madfut/databases/(default)/documents"
CDN = "https://mf-data.b-cdn.net/27"
ANO = "27_"

HEADERS = {
    "User-Agent": "Mozilla/5.0 (compatible; MF27HiLoOverlay/1.0)",
    "Referer": f"{SITE}/",
    "Accept": "*/*",
}


def fetch_bytes(url: str, timeout: int = 45) -> bytes:
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def fetch_json(url: str, timeout: int = 45):
    return json.loads(fetch_bytes(url, timeout=timeout).decode("utf-8"))


def fetch_text(url: str, timeout: int = 45) -> str:
    return fetch_bytes(url, timeout=timeout).decode("utf-8", errors="replace")


def fs_value(v):
    if not isinstance(v, dict):
        return v
    if "integerValue" in v:
        try:
            return int(v["integerValue"])
        except (TypeError, ValueError):
            return 0
    if "doubleValue" in v:
        try:
            return float(v["doubleValue"])
        except (TypeError, ValueError):
            return 0.0
    if "booleanValue" in v:
        return bool(v["booleanValue"])
    if "stringValue" in v:
        return str(v["stringValue"])
    if "nullValue" in v:
        return None
    if "arrayValue" in v:
        return [fs_value(x) for x in v["arrayValue"].get("values", [])]
    if "mapValue" in v:
        return {k: fs_value(x) for k, x in v["mapValue"].get("fields", {}).items()}
    return v


def fs_list_docs(collection: str) -> list[dict]:
    docs: list[dict] = []
    page_token = ""
    while True:
        params = {"pageSize": "300"}
        if page_token:
            params["pageToken"] = page_token
        url = f"{FS}/{collection}?{urllib.parse.urlencode(params)}"
        data = fetch_json(url, timeout=45)
        for doc in data.get("documents", []):
            name = str(doc.get("name", "")).rsplit("/", 1)[-1]
            if name.startswith(ANO):
                docs.append(doc)
        page_token = data.get("nextPageToken", "")
        if not page_token:
            break
    return docs


def players_from_doc(doc: dict) -> list[dict]:
    fields = doc.get("fields", doc)
    if not isinstance(fields, dict):
        return []
    raw_players = fields.get("players")
    if isinstance(raw_players, dict) and "arrayValue" in raw_players:
        items = raw_players["arrayValue"].get("values", [])
    elif isinstance(raw_players, list):
        items = raw_players
    else:
        return []

    out: list[dict] = []
    for item in items:
        if isinstance(item, dict) and "mapValue" in item:
            pfields = item["mapValue"].get("fields", {})
        elif isinstance(item, dict):
            pfields = item
        else:
            continue
        if isinstance(pfields, dict):
            out.append(pfields)
    return out


def compact_card(f: dict, origem: str):
    def g(key, default=None):
        val = f.get(key, default)
        return fs_value(val) if isinstance(val, dict) else val

    cid = g("id")
    nome = g("name")
    ovr = g("rating")
    if cid is None or nome is None or ovr is None:
        return None
    try:
        ovr_int = int(ovr)
    except (TypeError, ValueError):
        return None

    def gi(key):
        val = g(key)
        try:
            return int(val or 0)
        except (TypeError, ValueError):
            return 0

    pos = str(g("position") or "").strip().upper()
    alt = str(g("altPositions") or "").strip().upper()
    tipo = str(g("color") or "").strip().lower()
    homem = 1 if g("man") is True else 0

    return [
        str(cid),
        str(nome).strip(),
        ovr_int,
        pos,
        alt,
        gi("PAC"),
        gi("SHO"),
        gi("PAS"),
        gi("DRI"),
        gi("DEF"),
        gi("PHY"),
        gi("nationId"),
        gi("leagueId"),
        gi("clubId"),
        tipo,
        homem,
        origem,
    ]


def collect_numbered_json(group: str, origem: str, cards_by_id: dict, counts: dict):
    errors = 0
    for n in range(1, 41):
        url = f"{SITE}/27/json/{group}/27_{n}.json"
        try:
            doc = fetch_json(url, timeout=30)
        except Exception:
            errors += 1
            if errors >= 2:
                break
            continue
        errors = 0
        for p in players_from_doc(doc):
            row = compact_card(p, origem)
            if row is not None:
                cards_by_id[row[0]] = row
                counts[origem] = counts.get(origem, 0) + 1


def parse_mappings(js_text: str) -> dict[str, dict[str, str]]:
    result = {"clubes": {}, "ligas": {}, "nacoes": {}}
    key_map = {
        "clubIdToName": "clubes",
        "leagueIdToName": "ligas",
        "nationIdToName": "nacoes",
    }
    for m in re.finditer(r"export\s+const\s+(\w+)\s*=\s*(\{.*?\})\s*;", js_text, flags=re.S):
        var_name, body = m.group(1), m.group(2)
        if var_name not in key_map:
            continue
        target = key_map[var_name]
        cleaned = re.sub(r",\s*}", "}", body)
        parsed = None
        try:
            parsed = json.loads(cleaned)
        except json.JSONDecodeError:
            parsed = {}
            for em in re.finditer(r'"?(\d+)"?\s*:\s*"((?:[^"\\]|\\.)*)"', body):
                parsed[em.group(1)] = bytes(em.group(2), "utf-8").decode("unicode_escape")
        result[target] = {str(k): str(v) for k, v in parsed.items()}
    return result


def read_designs() -> dict[str, dict[str, str]]:
    designs: dict[str, dict[str, str]] = {}

    def ingest_docs(docs: list[dict]):
        for doc in docs:
            fields = doc.get("fields", {})
            arr = fields.get("images", {}).get("arrayValue", {}).get("values", [])
            entries = arr if arr else ([doc] if "mapValue" in doc else [])
            for it in entries:
                mf = it.get("mapValue", {}).get("fields", {}) if isinstance(it, dict) else {}
                if not mf:
                    continue
                did = str(fs_value(mf.get("id")) or fs_value(mf.get("name")) or "").strip().lower()
                if not did:
                    continue
                name = str(fs_value(mf.get("name")) or did).strip()
                url_micro = str(fs_value(mf.get("url_micro")) or "").strip()
                url_small = str(fs_value(mf.get("url_small")) or "").strip()
                url = url_micro or url_small
                if url:
                    designs[did] = {"nome": name, "micro": url}

    try:
        color_doc = fetch_json(f"{SITE}/27/json/color.json", timeout=30)
        ingest_docs(color_doc.get("documents", [color_doc]))
    except Exception as exc:
        print(f"[warn] color.json failed: {exc}", file=sys.stderr)

    try:
        fs_docs = fs_list_docs("images")
        ingest_docs(fs_docs)
    except Exception as exc:
        print(f"[warn] Firestore images failed: {exc}", file=sys.stderr)

    return designs


def download_image(task: tuple[str, Path]) -> tuple[str, bool]:
    url, dest = task
    if dest.exists() and dest.stat().st_size > 100:
        return (str(dest), True)
    try:
        data = fetch_bytes(url, timeout=25)
        if len(data) < 50:
            return (str(dest), False)
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
        return (str(dest), True)
    except Exception:
        return (str(dest), False)


def build_database(out_dir: Path, skip_images: bool = False, workers: int = 16, allow_partial: bool = False):
    out_dir.mkdir(parents=True, exist_ok=True)
    work_dir = out_dir / "_build"
    work_dir.mkdir(parents=True, exist_ok=True)

    cards_by_id: dict[str, list] = {}
    counts: dict[str, int] = {}

    print("[1/5] Fetching objectives, sbcGroups, draftLeague...")
    for fs_col, site_group, origem in [
        ("objectives", "objectives", "objectives"),
        ("sbcGroups", "sbcGroups", "sbcGroups"),
    ]:
        try:
            for doc in fs_list_docs(fs_col):
                for p in players_from_doc(doc):
                    row = compact_card(p, origem)
                    if row:
                        cards_by_id[row[0]] = row
                        counts[origem] = counts.get(origem, 0) + 1
        except Exception as exc:
            print(f"[warn] Firestore {fs_col}: {exc}", file=sys.stderr)
        collect_numbered_json(site_group, origem, cards_by_id, counts)

    try:
        for doc in fs_list_docs("draftLeagues"):
            for p in players_from_doc(doc):
                row = compact_card(p, "draftLeague")
                if row:
                    cards_by_id[row[0]] = row
                    counts["draftLeague"] = counts.get("draftLeague", 0) + 1
    except Exception as exc:
        print(f"[warn] Firestore draftLeagues: {exc}", file=sys.stderr)
    try:
        dl = fetch_json(f"{SITE}/27/json/draftLeague.json", timeout=30)
        for p in players_from_doc(dl):
            row = compact_card(p, "draftLeague")
            if row:
                cards_by_id[row[0]] = row
                counts["draftLeague"] = counts.get("draftLeague", 0) + 1
    except Exception:
        pass

    print("[2/5] Fetching realm27.json (base MADFUT 27 database)...")
    realm = fetch_json(f"{SITE}/27/json/realm27.json", timeout=120)
    if isinstance(realm, list):
        for p in realm:
            if isinstance(p, dict):
                row = compact_card(p, "realm")
                if row:
                    cards_by_id[row[0]] = row
                    counts["realm"] = counts.get("realm", 0) + 1
    elif isinstance(realm, dict):
        for p in players_from_doc(realm):
            row = compact_card(p, "realm")
            if row:
                cards_by_id[row[0]] = row
                counts["realm"] = counts.get("realm", 0) + 1

    print("[3/5] Fetching latest Firestore updates...")
    try:
        for doc in fs_list_docs("updates"):
            for p in players_from_doc(doc):
                row = compact_card(p, "updates")
                if row:
                    cards_by_id[row[0]] = row
                    counts["updates"] = counts.get("updates", 0) + 1
    except Exception as exc:
        print(f"[warn] Firestore updates: {exc}", file=sys.stderr)

    cartas = list(cards_by_id.values())
    print(f"    Collected {len(cartas)} unique MADFUT 27 cards ({counts}).")

    print("[4/5] Fetching Mappings.js & card designs...")
    mappings = parse_mappings(fetch_text(f"{SITE}/27/js/Mappings.js", timeout=30))
    designs = read_designs()

    tipos_usados = sorted({r[14] for r in cartas if r[14]})
    tipos_nomes = {
        t: (designs[t]["nome"] if t in designs else t.replace("_", " ").title())
        for t in tipos_usados
    }
    nomes = {
        "clubes": mappings["clubes"],
        "ligas": mappings["ligas"],
        "nacoes": mappings["nacoes"],
        "tipos": tipos_nomes,
    }

    now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    cartas_payload = {
        "meta": {"gerado_em": now, "total": len(cartas), "fontes": counts},
        "colunas": [
            "id", "nome", "ovr", "pos", "alt",
            "pac", "sho", "pas", "dri", "def", "phy",
            "nacao", "liga", "clube", "tipo", "homem", "origem",
        ],
        "cartas": cartas,
    }

    cartas_path = work_dir / "cartas.json"
    nomes_path = work_dir / "nomes.json"
    cartas_path.write_text(json.dumps(cartas_payload, ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    nomes_path.write_text(json.dumps(nomes, ensure_ascii=False, indent=0), encoding="utf-8")

    assets_dir = work_dir / "assets"
    image_files: list[Path] = []
    if not skip_images:
        print("[5/5] Downloading clue icons (clubs, leagues, nations, card types)...")
        eligiveis = [r for r in cartas if r[15] == 1 and r[3] != "GK"]
        clubes = sorted({r[13] for r in eligiveis if r[13] > 0})
        ligas = sorted({r[12] for r in eligiveis if r[12] > 0})
        nacoes = sorted({r[11] for r in eligiveis if r[11] > 0})

        tasks: list[tuple[str, Path]] = []
        for cid in clubes:
            tasks.append((f"{CDN}/Badges/Clubs/club_small_{cid}.png", assets_dir / "clubes" / f"{cid}.png"))
        for lid in ligas:
            tasks.append((f"{CDN}/Badges/Leagues/league_small_{lid}.png", assets_dir / "ligas" / f"{lid}.png"))
        for nid in nacoes:
            tasks.append((f"{CDN}/Badges/Nations/nation_small_{nid}.png", assets_dir / "nacoes" / f"{nid}.png"))
        for t in tipos_usados:
            url = designs.get(t, {}).get("micro")
            if url:
                tasks.append((url, assets_dir / "tipos" / f"{t}.png"))

        ok = 0
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
            for path_str, success in pool.map(download_image, tasks):
                if success:
                    ok += 1
                    image_files.append(Path(path_str))
        print(f"    Downloaded/cached {ok}/{len(tasks)} clue images.")
    else:
        print("[5/5] Skipping clue image downloads (--skip-images).")

    if not allow_partial:
        if len(cartas) < 20000:
            raise RuntimeError(f"Expected >= 20,000 MADFUT 27 cards, got {len(cartas)}")
        if not skip_images and len(image_files) < 900:
            raise RuntimeError(f"Expected >= 900 clue images, got {len(image_files)}")
        if any(not v for v in nomes.values()):
            raise RuntimeError("One or more mapping tables in nomes.json are empty")

    zip_path = out_dir / "cards.zip"
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        zf.write(cartas_path, arcname="cartas.json")
        zf.write(nomes_path, arcname="nomes.json")
        for img in sorted(image_files):
            rel = img.relative_to(work_dir).as_posix()
            zf.write(img, arcname=rel)

    sha = hashlib.sha256(zip_path.read_bytes()).hexdigest()
    manifest = {
        "versao": now,
        "cartas": len(cartas),
        "imagens": len(image_files),
        "sha256": sha,
    }
    manifest_path = out_dir / "cards.json"
    manifest_path.write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    print(f"Done! Wrote {zip_path} ({zip_path.stat().st_size / 1_048_576:.1f} MB) and {manifest_path}.")


def main():
    parser = argparse.ArgumentParser(description="Build MADFUT 27 cards.zip + cards.json for MF27 HiLo Overlay")
    parser.add_argument("--out", default="dist", help="Output directory (default: dist)")
    parser.add_argument("--skip-images", action="store_true", help="Build JSON only without downloading clue PNGs")
    parser.add_argument("--workers", type=int, default=16, help="Parallel image downloads")
    parser.add_argument("--allow-partial", action="store_true", help="Skip >=20k cards / >=900 images guard")
    args = parser.parse_args()
    build_database(Path(args.out), skip_images=args.skip_images, workers=args.workers, allow_partial=args.allow_partial)


if __name__ == "__main__":
    main()
