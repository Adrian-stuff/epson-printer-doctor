#!/usr/bin/env python3
"""Export Epson Printer Doctor model database, maintenance commands, and fatal error tables to Android JSON assets.

Reads:
  - PRINTER_CONFIG from epson_print_conf.py (via AST; stdlib-only)
  - EXTRA_PRINTER_CONFIG from extra_models.py
  - data/devices.xml (per-model cleaning levels, ink charge/flush commands, and fatal error tables)
  - data/fatal_codes.json (user overrides)

Writes:
  - android/app/src/main/assets/models.json
  - android/app/src/main/assets/fatal_codes.json
  - android/app/src/main/assets/fatal_codes_db.json
"""

from __future__ import annotations

import ast
import copy
import hashlib
import itertools
import json
import re
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
ANDROID_ASSETS = HERE / "android" / "app" / "src" / "main" / "assets"
DEVICES_XML = HERE / "data" / "devices.xml"


def load_builtin_config() -> dict[str, dict[str, Any]]:
    src = (HERE / "epson_print_conf.py").read_text(encoding="utf-8")
    tree = ast.parse(src)
    pc_node = None
    for node in tree.body:
        if isinstance(node, ast.ClassDef) and node.name == "EpsonPrinter":
            for item in node.body:
                if isinstance(item, ast.Assign):
                    for target in item.targets:
                        if isinstance(target, ast.Name) and target.id == "PRINTER_CONFIG":
                            pc_node = item.value
                            break
    if pc_node is None:
        raise RuntimeError("Could not find PRINTER_CONFIG in epson_print_conf.py")
    code = compile(ast.Expression(pc_node), "epson_print_conf.py", "eval")
    return eval(code, {"range": range, "chain": itertools.chain, "itertools": itertools})


def load_extra_config() -> dict[str, dict[str, Any]]:
    import extra_models

    return copy.deepcopy(extra_models.EXTRA_PRINTER_CONFIG)


def _to_int_list(val: Any) -> list[int]:
    if isinstance(val, (range, list, tuple, itertools.chain)):
        return [int(x) for x in val]
    return [int(x) for x in list(val)]


def _expand_itertools_in_dict(d: dict[str, Any]) -> None:
    for key, value in list(d.items()):
        if isinstance(value, dict):
            _expand_itertools_in_dict(value)
        elif isinstance(
            value,
            (
                range,
                itertools.chain,
                itertools.cycle,
                itertools.islice,
                itertools.permutations,
                itertools.combinations,
                itertools.product,
                itertools.zip_longest,
                itertools.starmap,
                itertools.groupby,
            ),
        ):
            d[key] = list(value)
        elif isinstance(value, (list, tuple)):
            new_list = []
            for item in value:
                if isinstance(item, dict):
                    _expand_itertools_in_dict(item)
                    new_list.append(item)
                elif isinstance(item, (range, itertools.chain)):
                    new_list.append(list(item))
                else:
                    new_list.append(item)
            d[key] = new_list


def expand_conf(conf: dict[str, dict[str, Any]]) -> dict[str, dict[str, Any]]:
    result: dict[str, dict[str, Any]] = {}
    for name, data in conf.items():
        d = copy.deepcopy(data)
        _expand_itertools_in_dict(d)
        result[name] = d

    for printer_name, printer_data in list(result.items()):
        aliases = printer_data.get("alias")
        if isinstance(aliases, list):
            for alias_name in aliases:
                if alias_name not in result:
                    cloned = copy.deepcopy(printer_data)
                    cloned.pop("alias", None)
                    cloned["_alias_of"] = printer_name
                    result[alias_name] = cloned

    for _ in range(3):
        for printer_name, printer_data in list(result.items()):
            same_as = printer_data.get("same-as")
            if same_as and same_as in result:
                merged = copy.deepcopy(result[same_as])
                merged.pop("alias", None)
                merged.pop("_alias_of", None)
                merged.update(printer_data)
                result[printer_name] = merged

    return result


def _parse_hex_bytes(text: str | None) -> list[int]:
    if not text:
        return []
    out = []
    for tok in text.strip().split():
        try:
            out.append(int(tok, 16) & 0xFF)
        except ValueError:
            pass
    return out


def _clean_label(raw: str | None, fallback: str) -> str:
    if not raw:
        return fallback
    s = raw.replace("% ", " ").replace("%", "").strip()
    return re.sub(r"\s+", " ", s)


def _normalize_hex_code(raw: str) -> str:
    s = raw.strip().upper()
    if s.startswith("0X"):
        return "0x" + s[2:]
    return "0x" + s


class DevicesXmlIndex:
    """Fast lookup of per-model cleaning, charging, and fatal error tables from data/devices.xml."""

    def __init__(self, xml_path: Path) -> None:
        self.root = ET.parse(xml_path).getroot()
        self.printers: list[tuple[str, list[str]]] = []
        for p in self.root.iterfind(".//printer"):
            title = p.attrib.get("title", "")
            specs = [s.strip() for s in p.attrib.get("specs", "").split(",") if s.strip()]
            if title and specs:
                self.printers.append((title, specs))

        # Index all referenced spec elements anywhere in the XML tree
        needed_specs = {s for _, specs in self.printers for s in specs}
        self.spec_elements: dict[str, list[ET.Element]] = {}
        for elm in self.root.iter():
            if elm.tag in needed_specs:
                self.spec_elements.setdefault(elm.tag, []).append(elm)

        # Build global catalog of all fatal codes grouped by kind -> code -> text
        self.global_fatals: dict[str, dict[str, str]] = {}
        for fat in self.root.iterfind(".//fatals/fatal"):
            code = (fat.findtext("code") or "").strip()
            ftype = (fat.findtext("type") or "PRINTER").strip().lower()
            text = (fat.findtext("text") or "").strip()
            if code and text:
                norm = _normalize_hex_code(code)
                self.global_fatals.setdefault(ftype, {}).setdefault(norm, text)

    def find_specs(self, model_name: str) -> list[str] | None:
        pattern = re.compile(rf"\b{re.escape(model_name)}\b", re.IGNORECASE)
        for title, specs in self.printers:
            if pattern.search(title):
                return specs
        return None

    def extract_for_model(self, model_name: str, fallback_name: str | None = None) -> dict[str, Any]:
        specs = self.find_specs(model_name)
        if specs is None and fallback_name:
            specs = self.find_specs(fallback_name)
        if not specs:
            return {"cleanings": [], "chargings": [], "fatals": {}}

        cleanings: list[dict[str, Any]] = []
        chargings: list[dict[str, Any]] = []
        fatals: dict[str, dict[str, str]] = {}

        for spec in specs:
            for elm in self.spec_elements.get(spec, []):
                # Cleaning definitions (later spec overrides earlier if present)
                cl_elms = elm.findall("./cleaning/cleaning")
                if cl_elms:
                    cleanings = []
                    for c in cl_elms:
                        ctype = (c.findtext("type") or "service").strip().lower()
                        data = _parse_hex_bytes(c.findtext("data"))
                        cleanings.append({
                            "name": _clean_label(c.findtext("name"), "Head Cleaning"),
                            "type": ctype,
                            "data": data,
                        })
                ch_elms = elm.findall("./cleaning/charging")
                if ch_elms:
                    chargings = []
                    for c in ch_elms:
                        ctype = (c.findtext("type") or "service").strip().lower()
                        data = _parse_hex_bytes(c.findtext("data"))
                        chargings.append({
                            "name": _clean_label(c.findtext("name"), "Ink Charge / Flush"),
                            "type": ctype,
                            "data": data,
                        })
                # Fatal error code meanings
                for fat in elm.iterfind("./fatals/fatal"):
                    code = (fat.findtext("code") or "").strip()
                    ftype = (fat.findtext("type") or "PRINTER").strip().lower()
                    text = (fat.findtext("text") or "").strip()
                    if code and text:
                        fatals.setdefault(ftype, {})[_normalize_hex_code(code)] = text

        return {"cleanings": cleanings, "chargings": chargings, "fatals": fatals}


def build_merged_assets() -> tuple[dict[str, dict[str, Any]], dict[str, Any]]:
    builtin_raw = load_builtin_config()
    extra_raw = load_extra_config()
    xml_index = DevicesXmlIndex(DEVICES_XML)

    known = set(builtin_raw.keys())
    for conf in builtin_raw.values():
        known.update(conf.get("alias", []))

    combined_raw = copy.deepcopy(builtin_raw)
    for name, conf in extra_raw.items():
        if name in known:
            if name in combined_raw:
                for k in ("last_printer_fatal_errors", "fatal_log"):
                    if conf.get(k) and not combined_raw[name].get(k):
                        combined_raw[name][k] = copy.deepcopy(conf[k])
            continue
        entry = copy.deepcopy(conf)
        if "alias" in entry:
            entry["alias"] = [a for a in entry["alias"] if a not in known]
            if not entry["alias"]:
                del entry["alias"]
        combined_raw[name] = entry

    expanded = expand_conf(combined_raw)

    models_out: dict[str, dict[str, Any]] = {}
    waste_keys = ("main_waste", "borderless_waste", "first_waste", "second_waste", "third_waste")

    # Deduplicate per-model fatal tables into compact profile IDs
    fatal_profiles: dict[str, dict[str, dict[str, str]]] = {}

    for name in sorted(expanded.keys()):
        raw = expanded[name]
        if "read_key" not in raw:
            continue

        item: dict[str, Any] = {
            "name": name,
            "read_key": [int(x) for x in raw["read_key"]],
        }

        alias_of = raw.get("_alias_of")
        if alias_of:
            item["alias_of"] = alias_of
        if raw.get("alias"):
            item["aliases"] = [str(a) for a in raw["alias"]]

        if "write_key" in raw and raw["write_key"] is not None:
            wk = raw["write_key"]
            if isinstance(wk, str):
                wk = wk.encode("latin-1")
            item["write_key"] = [int(b) for b in wk]

        if "idProduct" in raw and raw["idProduct"] is not None:
            item["id_product"] = int(raw["idProduct"])

        if "serial_number" in raw and raw["serial_number"] is not None:
            sn = raw["serial_number"]
            if isinstance(sn, list) and sn and isinstance(sn[0], (list, tuple)):
                item["serial_number"] = [[int(x) for x in grp] for grp in sn]
            else:
                item["serial_number"] = [[int(x) for x in _to_int_list(sn)]]

        for extra_list_key in ("printer_head_id_h", "printer_head_id_f", "wifi_mac_address", "brand_name", "model_name"):
            if extra_list_key in raw and raw[extra_list_key]:
                item[extra_list_key] = _to_int_list(raw[extra_list_key])

        if "ink_replacement_counters" in raw and isinstance(raw["ink_replacement_counters"], dict):
            item["ink_replacement_counters"] = {
                str(color): {str(k): int(v) for k, v in m.items()}
                for color, m in raw["ink_replacement_counters"].items()
                if isinstance(m, dict)
            }

        waste: dict[str, dict[str, Any]] = {}
        for wk_name in waste_keys:
            if wk_name in raw and isinstance(raw[wk_name], dict):
                waste[wk_name] = {
                    "oids": [int(x) for x in raw[wk_name]["oids"]],
                    "divider": float(raw[wk_name]["divider"]),
                }
        if waste:
            item["waste"] = waste

        if "raw_waste_reset" in raw and isinstance(raw["raw_waste_reset"], dict):
            item["raw_waste_reset"] = {
                str(int(k)): int(v) for k, v in raw["raw_waste_reset"].items()
            }

        if "waste_reset_commit" in raw and isinstance(raw["waste_reset_commit"], dict):
            item["waste_reset_commit"] = {
                str(int(k)): int(v) for k, v in raw["waste_reset_commit"].items()
            }

        if "stats" in raw and isinstance(raw["stats"], dict):
            item["stats"] = {
                str(k): [int(x) for x in _to_int_list(v)]
                for k, v in raw["stats"].items()
            }

        if "fatal_log" in raw and isinstance(raw["fatal_log"], list):
            item["fatal_log"] = [
                {
                    "name": str(g["name"]),
                    "kind": str(g.get("kind", "printer")),
                    "registers": [int(r) for r in g["registers"]],
                }
                for g in raw["fatal_log"]
            ]

        if "last_printer_fatal_errors" in raw and raw["last_printer_fatal_errors"]:
            item["last_printer_fatal_errors"] = [
                int(x) for x in _to_int_list(raw["last_printer_fatal_errors"])
            ]

        # Enrich from data/devices.xml: cleaning levels, ink charging/flush, and fatal code table
        xml_info = xml_index.extract_for_model(name, fallback_name=alias_of or raw.get("same-as"))
        if xml_info["cleanings"]:
            item["cleanings"] = xml_info["cleanings"]
        if xml_info["chargings"]:
            item["chargings"] = xml_info["chargings"]
        if xml_info["fatals"]:
            canonical_json = json.dumps(xml_info["fatals"], sort_keys=True)
            pid = "p_" + hashlib.sha1(canonical_json.encode("utf-8")).hexdigest()[:8]
            fatal_profiles[pid] = xml_info["fatals"]
            item["fatal_profile"] = pid

        models_out[name] = item

    fatal_db = {
        "version": 1,
        "profiles": fatal_profiles,
        "catalog": xml_index.global_fatals,
    }
    return models_out, fatal_db


def main() -> None:
    ANDROID_ASSETS.mkdir(parents=True, exist_ok=True)
    desktop_data = HERE / "data"
    desktop_data.mkdir(parents=True, exist_ok=True)
    models, fatal_db = build_merged_assets()

    models_path = ANDROID_ASSETS / "models.json"
    models_path.write_text(
        json.dumps({"version": 2, "models": models}, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )

    fatal_db_text = json.dumps(fatal_db, indent=2, sort_keys=True) + "\n"
    (ANDROID_ASSETS / "fatal_codes_db.json").write_text(fatal_db_text, encoding="utf-8")
    (desktop_data / "fatal_codes_db.json").write_text(fatal_db_text, encoding="utf-8")

    # Compact per-model maintenance + fatal_profile index for the desktop app
    desktop_ops = {}
    for name, m in models.items():
        entry = {}
        if m.get("cleanings"):
            entry["cleanings"] = m["cleanings"]
        if m.get("chargings"):
            entry["chargings"] = m["chargings"]
        if m.get("fatal_profile"):
            entry["fatal_profile"] = m["fatal_profile"]
        if entry:
            desktop_ops[name] = entry
    (desktop_data / "maintenance_ops.json").write_text(
        json.dumps({"version": 1, "models": desktop_ops}, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )

    fatal_src = desktop_data / "fatal_codes.json"
    fatal_dst = ANDROID_ASSETS / "fatal_codes.json"
    fatal_dst.write_text(fatal_src.read_text(encoding="utf-8"), encoding="utf-8")

    with_cleanings = sum(1 for m in models.values() if m.get("cleanings"))
    with_chargings = sum(1 for m in models.values() if m.get("chargings"))
    with_fatals = sum(1 for m in models.values() if m.get("fatal_profile"))
    catalog_total = sum(len(v) for v in fatal_db["catalog"].values())
    print(
        f"Exported {len(models)} models ({with_cleanings} with cleaning levels, "
        f"{with_chargings} with ink charge/flush, {with_fatals} with fatal profiles) "
        f"and {len(fatal_db['profiles'])} deduplicated fatal profiles / {catalog_total} catalog error codes."
    )


if __name__ == "__main__":
    main()
