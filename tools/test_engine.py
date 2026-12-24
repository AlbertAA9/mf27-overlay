#!/usr/bin/env python3
"""Quick local sanity check verifying MADFUT 27 HiLo probability rules and formulas."""

import math


def rarity_class(tipo: str) -> str:
    if tipo == "rare_bronze":
        return "bronze"
    if tipo == "rare_silver":
        return "prata"
    if tipo == "rare_gold":
        return "ouro"
    return "especial"


WEIGHTS = {"bronze": 0.19, "prata": 0.08, "ouro": 1.0, "especial": 0.9}
PER_OVR = 1.145
SMOOTH = 0.25


def card_weight(tipo: str, ovr: int) -> float:
    return WEIGHTS[rarity_class(tipo)] * (PER_OVR ** (ovr - 80.0))


def predict(cards: list[dict], stat: str, current_val: int, clues: dict, exclude_id: str | None = None):
    elig = [c for c in cards if c["homem"] == 1 and c["pos"] != "GK"]
    # Base rate excluding ties
    base_pool = [c for c in elig if c[stat] != current_val]
    base_total = sum(card_weight(c["tipo"], c["ovr"]) for c in base_pool)
    base = (
        sum(card_weight(c["tipo"], c["ovr"]) for c in base_pool if c[stat] > current_val) / base_total
        if base_total > 0
        else 0.5
    )

    used = {k: v for k, v in clues.items() if v}
    discarded = []

    def filter_pool(active_clues):
        res = []
        for c in elig:
            if exclude_id and c["id"] == exclude_id:
                continue
            ok = True
            for k, vals in active_clues.items():
                allowed = vals if isinstance(vals, (list, set, tuple)) else [vals]
                if c[k] not in allowed:
                    ok = False
                    break
            if ok:
                res.append(c)
        return res

    pool = filter_pool(used)
    while not pool and used:
        drop_key = next(iter(used))
        discarded.append(drop_key)
        del used[drop_key]
        pool = filter_pool(used)

    ties = sum(1 for c in pool if c[stat] == current_val)
    non_ties = [c for c in pool if c[stat] != current_val]
    n_hi = sum(1 for c in non_ties if c[stat] > current_val)
    n_lo = sum(1 for c in non_ties if c[stat] < current_val)

    soma = sum(card_weight(c["tipo"], c["ovr"]) for c in non_ties)
    soma_hi = sum(card_weight(c["tipo"], c["ovr"]) for c in non_ties if c[stat] > current_val)
    if soma <= 0:
        p_hi = base
    else:
        k = SMOOTH * (soma / max(len(non_ties), 1))
        p_hi = (soma_hi + k * base) / (soma + k)

    side = "HIGHER" if p_hi >= 0.5 else "LOWER"
    conf = max(p_hi, 1.0 - p_hi)
    unanimous = len(non_ties) > 0 and bool(used) and (not discarded) and (0 in (n_hi, n_lo))
    verdict = side if unanimous else "SKIP"
    return {"verdict": verdict, "side": side, "conf": conf, "n_hi": n_hi, "n_lo": n_lo, "ties": ties, "discarded": discarded}


def main():
    sample = [
        {"id": "1", "ovr": 88, "pos": "ST", "pac": 90, "tipo": "rare_gold", "clube": 10, "homem": 1},
        {"id": "2", "ovr": 84, "pos": "ST", "pac": 82, "tipo": "rare_gold", "clube": 10, "homem": 1},
        {"id": "3", "ovr": 75, "pos": "GK", "pac": 70, "tipo": "rare_gold", "clube": 10, "homem": 1},  # GK ignored
        {"id": "4", "ovr": 91, "pos": "ST", "pac": 95, "tipo": "rare_gold", "clube": 10, "homem": 0},  # women ignored
        {"id": "5", "ovr": 62, "pos": "CM", "pac": 60, "tipo": "rare_bronze", "clube": 99, "homem": 1},
    ]

    r1 = predict(sample, "pac", 78, {"clube": 10})
    assert r1["verdict"] == "HIGHER" and r1["n_hi"] == 2 and r1["n_lo"] == 0, f"Unexpected r1: {r1}"

    r2 = predict(sample, "pac", 85, {"clube": 10})
    assert r2["verdict"] == "SKIP" and r2["n_hi"] == 1 and r2["n_lo"] == 1, f"Unexpected r2: {r2}"

    r3 = predict(sample, "pac", 85, {"clube": 10}, exclude_id="2")
    assert r3["verdict"] == "HIGHER" and r3["n_hi"] == 1 and r3["n_lo"] == 0, f"Unexpected r3: {r3}"

    r4 = predict(sample, "pac", 80, {"clube": 12345})
    assert r4["verdict"] == "SKIP" and r4["discarded"] == ["clube"], f"Unexpected r4: {r4}"

    assert math.isclose(card_weight("rare_gold", 80), 1.0)
    assert math.isclose(card_weight("rare_bronze", 80), 0.19)
    print("All MADFUT 27 HiLo engine checks passed!")


if __name__ == "__main__":
    main()
