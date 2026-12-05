#!/usr/bin/env python3
"""Run real AutoCrafter public-recipe quantity witnesses in a disposable Paper directory.

Supplied production JARs remain unchanged. All three registered subclasses run
21 independently specified quantity, SINGLE-state and cooperative callback controls.
Full native images, normal shutdown and a fresh JVM bind conservation to persistence.
"""

from __future__ import annotations

import argparse
import atexit
import hashlib
import json
import os
from pathlib import Path
import shutil
import re
import signal
import socket
import subprocess
import sys
import time
from urllib.parse import urlparse
import xml.etree.ElementTree as ET
import zipfile


# This contract is independent of the Java helper and product implementation.
# Each trace row is (occupied input amounts, energy, output count, SINGLE-ready).
PROVIDERS = {
    "enhanced": ("AUTO_ENHANCED_CRAFTING_TABLE", "AutoEnhancedCraftingTable", "EnhancedCraftingTable"),
    "armor": ("AUTO_ARMOR_FORGE", "AutoArmorForge", "ArmorForge"),
    "magic": ("AUTO_MAGIC_WORKBENCH", "AutoMagicWorkbench", "MagicWorkbench"),
}
RECIPES = {
    "two": ([2], ["light_blue_glazed_terracotta"], False),
    "one": ([1], ["orange_glazed_terracotta"], False),
    "mixed23": ([2, 3], ["red_glazed_terracotta", "yellow_glazed_terracotta"], False),
    "mixed12": ([1, 2], ["blue_glazed_terracotta", "green_glazed_terracotta"], False),
    "virtual2": ([2], ["magenta_glazed_terracotta"], True),
    "virtual23": ([2, 3], ["magenta_glazed_terracotta", "cyan_glazed_terracotta"], True),
}
CASE_CONFIG = {
    "two-below": ("two", [1], 128, ["keep"], "empty", True, True),
    "two-exact": ("two", [2], 128, ["keep"], "empty", True, True),
    "two-excess": ("two", [3], 128, ["keep"], "empty", True, True),
    "two-repeated": ("two", [3], 384, ["keep"] * 3, "empty", True, True),
    "one-control": ("one", [1], 128, ["keep"], "empty", True, True),
    "two-full-output": ("two", [2], 128, ["keep"], "full", True, True),
    "two-partial-incompatible": ("two", [2], 128, ["keep"], "partial", True, True),
    "two-insufficient-127": ("two", [2], 127, ["keep"], "empty", True, True),
    "two-disabled": ("two", [2], 128, ["keep"], "empty", False, True),
    "two-invalid": ("two", [2], 128, ["keep"], "empty", True, False),
    "mixed-below-first": ("mixed23", [1, 3], 128, ["keep"], "empty", True, True),
    "mixed-below-second": ("mixed23", [2, 2], 128, ["keep"], "empty", True, True),
    "mixed-exact": ("mixed23", [2, 3], 128, ["keep"], "empty", True, True),
    "mixed-excess": ("mixed23", [3, 4], 128, ["keep"], "empty", True, True),
    "mixed-repeated": ("mixed23", [5, 7], 384, ["keep"] * 3, "empty", True, True),
    "mixed-single-refused": ("mixed12", [1, 2], 128, ["keep"], "empty", True, True),
    "mixed-one-buffered": ("mixed12", [2, 2], 128, ["keep"], "empty", True, True),
    "one-refill-blocked": ("one", [1], 384, ["keep", "refill"], "empty", True, True),
    "one-empty-rearm": ("one", [1], 384, ["keep", "refill", "empty", "refill"], "empty", True, True),
    "virtual-two-exact": ("virtual2", [2], 128, ["keep"], "empty", True, True),
    "virtual-mixed-excess": ("virtual23", [3, 4], 128, ["keep"], "empty", True, True),
}
CONTRACT_TRACES = {
    "two-below": [([1], 128, 0, True)],
    "two-exact": [([0], 0, 1, False)],
    "two-excess": [([1], 0, 1, False)],
    "two-repeated": [([1], 256, 1, False)] * 3,
    "one-control": [([0], 0, 1, False)],
    "two-full-output": [([2], 128, 0, True)],
    "two-partial-incompatible": [([2], 128, 0, True)],
    "two-insufficient-127": [([2], 127, 0, True)],
    "two-disabled": [([2], 128, 0, True)],
    "two-invalid": [([2], 128, 0, True)],
    "mixed-below-first": [([1, 3], 128, 0, True)],
    "mixed-below-second": [([2, 2], 128, 0, True)],
    "mixed-exact": [([0, 0], 0, 1, False)],
    "mixed-excess": [([1, 1], 0, 1, False)],
    "mixed-repeated": [([3, 4], 256, 1, False), ([1, 1], 128, 2, False), ([1, 1], 128, 2, False)],
    "mixed-single-refused": [([1, 2], 128, 0, True)],
    "mixed-one-buffered": [([1, 0], 0, 1, False)],
    "one-refill-blocked": [([0], 256, 1, False), ([1], 256, 1, False)],
    "one-empty-rearm": [([0], 256, 1, False), ([1], 256, 1, False), ([0], 256, 1, True), ([0], 128, 2, False)],
    "virtual-two-exact": [([0], 0, 1, False)],
    "virtual-mixed-excess": [([1, 1], 0, 1, False)],
}
BASELINE_OVERRIDES = {
    "two-exact": [([1], 0, 1, False)],
    "two-excess": [([2], 0, 1, False)],
    "two-repeated": [([2], 256, 1, False), ([1], 128, 2, False), ([1], 128, 2, False)],
    "mixed-exact": [([1, 2], 0, 1, False)],
    "mixed-excess": [([2, 3], 0, 1, False)],
    "mixed-repeated": [([4, 6], 256, 1, False), ([3, 5], 128, 2, False), ([2, 4], 0, 3, False)],
    "mixed-one-buffered": [([1, 1], 0, 1, False)],
    "virtual-two-exact": [([1], 0, 1, False)],
    "virtual-mixed-excess": [([2, 3], 0, 1, False)],
}
FAILURE_CONTRACT = {
    "two-exact": {"menu_transaction", "input_quantity"},
    "two-excess": {"menu_transaction", "input_quantity"},
    "two-repeated": {"energy_budget", "menu_transaction", "output_quantity"},
    "mixed-exact": {"menu_transaction", "input_quantity"},
    "mixed-excess": {"menu_transaction", "input_quantity"},
    "mixed-repeated": {"energy_budget", "menu_transaction", "input_quantity", "output_quantity"},
    "mixed-one-buffered": {"menu_transaction", "input_quantity"},
    "virtual-two-exact": {"menu_transaction", "input_quantity", "callback_quantities"},
    "virtual-mixed-excess": {"menu_transaction", "input_quantity", "callback_quantities"},
}
SCENARIO_CONFIG = {provider + "/" + case: config for provider in PROVIDERS for case, config in CASE_CONFIG.items()}
SCENARIOS = set(SCENARIO_CONFIG)
SEED_ASSERTIONS = {"energy_budget", "menu_transaction", "input_quantity", "output_quantity", "callback_quantities", "unrelated_inventory", "world_state", "authoritative_menu", "persistent_settings", "recipe_templates", "owner_thread"}
RESTART_ASSERTIONS = {"fresh_jvm", "stored_state", "world_state", "inventory_layout", "native_inventory"}
NEGATIVE_ASSERTIONS = {provider + "/" + case: failed for provider in PROVIDERS for case, failed in FAILURE_CONTRACT.items()}
NEGATIVE_CONTROLS = set(NEGATIVE_ASSERTIONS)
INPUTS = [19, 20, 21, 28, 29, 30, 37, 38, 39]
PAPER_SHA = "5ffef465eeeb5f2a3c23a24419d97c51afd7dbb4923ff42df9a3f58bba1ccfba"
CORE_SHA = "1be90c31dd69f42c3508e81b5575d38c57cdc12a9aa03923cf4d6774d1dc5f73"
BASELINE_ADDON_SHA = "b1d8f2b41471e502d332afb4661e86e2cca17560c564f2784c522c7d9abe34fc"
BASELINE_SOURCE = "432d1b48f94e905d2e6da55e00b863e9ca74e1ef"
BASELINE_TREE = "9825e93706a49526fa4d736b4492c8f844fac7b1"
BASELINE_ADDON_VERSION = "26.2.26"


def require(value, message):
    if not value:
        raise RuntimeError(message)


def exact(left, right):
    return json.dumps(left, sort_keys=True, separators=(",", ":")) == json.dumps(right, sort_keys=True, separators=(",", ":"))


def frozen_contract():
    return {"providers": PROVIDERS, "recipes": RECIPES, "cases": CASE_CONFIG,
            "contract_traces": CONTRACT_TRACES, "baseline_overrides": BASELINE_OVERRIDES,
            "baseline_failure_assertions": {name: sorted(ids) for name, ids in NEGATIVE_ASSERTIONS.items()}}


def expected_cases(mode):
    require(mode in {"baseline", "fixed"}, "Unknown expectation")
    return set(SCENARIOS)


def expected_restart_cases(mode):
    return {"restart-" + name for name in expected_cases(mode)}


def expected_addon_version(mode, version=None):
    if mode == "baseline":
        require(version in (None, BASELINE_ADDON_VERSION), "Historical baseline version cannot be overridden")
        return BASELINE_ADDON_VERSION
    require(mode == "fixed" and isinstance(version, str)
            and re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version) is not None,
            "Fixed mode requires an explicit numeric addon version")
    return version


def valid_environment(env, addon_version):
    if not isinstance(env, dict) or env.get("core_version") != "4.1.83" or env.get("fluffy_version") != addon_version:
        return False
    providers = env.get("providers")
    if (env.get("public_recipe_registration") != "MultiBlockMachine.addRecipe"
            or env.get("public_virtual_registration") != "SlimefunItem.register/VirtualItemHandler"
            or not isinstance(providers, list) or len(providers) != 3
            or not all(isinstance(row, dict) for row in providers)
            or {row.get("name") for row in providers} != set(PROVIDERS)):
        return False
    for row in providers:
        machine_id, machine_class, registry_class = PROVIDERS[row["name"]]
        before, after, recipes = row.get("recipe_storage_before"), row.get("recipe_storage_after"), row.get("constructed_recipes")
        if not (row.get("id") == machine_id
                and row.get("registered_autocrafter_class") == "io.ncbpfluffybear.fluffymachines.machines." + machine_class
                and row.get("registered_ticker_synchronized") is False
                and row.get("recipe_registry_class") == "io.github.thebusybiscuit.slimefun4.implementation.items.multiblocks." + registry_class
                and type(before) is int and before >= 0 and type(after) is int and after == before + 12
                and isinstance(recipes, list) and len(recipes) == len(RECIPES)
                and all(isinstance(recipe, dict) for recipe in recipes)
                and {recipe.get("name") for recipe in recipes} == set(RECIPES)):
            return False
        for recipe in recipes:
            required, _, virtual = RECIPES[recipe["name"]]
            if not (exact(recipe.get("required"), required) and recipe.get("virtual") is virtual
                    and isinstance(recipe.get("input"), list) and len(recipe["input"]) == 9
                    and isinstance(recipe.get("output"), list) and len(recipe["output"]) == 1):
                return False
    return True


def validate_reports(seed, restart, mode, plugin_failures, *, addon_version=None):
    try:
        addon_version = expected_addon_version(mode, addon_version)
    except RuntimeError:
        return {"accepted": False}
    srows = seed.get("cases", []) if isinstance(seed, dict) else []
    rrows = restart.get("cases", []) if isinstance(restart, dict) else []
    if not isinstance(srows, list) or not isinstance(rrows, list) or not all(isinstance(r, dict) for r in [*srows, *rrows]):
        return {"accepted": False}
    cases, reread = {r.get("name"): r for r in srows}, {r.get("name"): r for r in rrows}
    complete = set(cases) == SCENARIOS and len(cases) == len(srows) and set(reread) == expected_restart_cases(mode) and len(reread) == len(rrows)
    def valid_row(row, keys):
        rows = row.get("assertions")
        return (isinstance(rows, list) and all(isinstance(a, dict) for a in rows)
                and len(rows) == len(keys) and {a.get("id") for a in rows} == keys
                and all(type(a.get("passed")) is bool for a in rows)
                and type(row.get("passed")) is bool and row["passed"] == all(a["passed"] for a in rows))
    consistent = all(valid_row(r, SEED_ASSERTIONS) for r in srows) and all(valid_row(r, RESTART_ASSERTIONS) for r in rrows)
    failures = {n for n, r in cases.items() if r.get("passed") is not True}
    refail = {n for n, r in reread.items() if r.get("passed") is not True}
    exact_failures = all(valid_row(r, SEED_ASSERTIONS) and {a["id"] for a in r["assertions"] if not a["passed"]}
                        == (NEGATIVE_ASSERTIONS.get(n, set()) if mode == "baseline" else set()) for n, r in cases.items())
    runtime = (isinstance(seed, dict) and isinstance(restart, dict) and not seed.get("fatal") and not restart.get("fatal") and not plugin_failures
               and type(seed.get("pid")) is int and type(restart.get("pid")) is int and seed["pid"] > 0 and restart["pid"] > 0 and seed["pid"] != restart["pid"]
               and seed.get("phase") == "run" and restart.get("phase") == "read"
               and seed.get("passed") is (mode == "fixed") and restart.get("passed") is True
               and valid_environment(seed.get("environment"), addon_version) and exact(seed.get("environment"), restart.get("environment")))
    return {"accepted": bool(complete and consistent and exact_failures and runtime and failures == (NEGATIVE_CONTROLS if mode == "baseline" else set()) and not refail),
            "complete_case_sets": complete, "assertions_consistent": consistent, "exact_failure_assertions": exact_failures,
            "runtime_valid": runtime, "failed_cases": sorted(failures), "failed_restart_cases": sorted(refail)}


def compare_streams(before, after, name, output, differences=frozenset()):
    from compare_native_nbt import compare
    require(isinstance(before, list) and isinstance(after, list) and len(before) == len(after) == 81, "Complete native 54+27 slot streams required")
    changed = set()
    for index, (old, new) in enumerate(zip(before, after)):
        require(isinstance(old, str) and isinstance(new, str), "Native item encodings must be strings")
        if not old and not new:
            continue
        row = compare(old, new) if old and new else {"typed_tree_equal_ignoring_compound_order_only": False, "presence_changed": True}
        if not row["typed_tree_equal_ignoring_compound_order_only"]:
            changed.add(index)
        output.append({"name": name, "slot": index, **row})
    require(changed == set(differences), f"{name}: native mismatch set {sorted(changed)} != {sorted(differences)}")


def native_item(encoded):
    from compare_native_nbt import decode
    require(isinstance(encoded, str), "Native encoding must be text")
    if not encoded:
        return None
    tree = decode(encoded)[2]
    require(tree.get("root_tag") == 10 and tree.get("root_name") == "" and tree["value"].get("type") == "COMPOUND", "Native item must be a named-root compound")
    fields = tree["value"]["entries"]
    require(fields.get("id", {}).get("type") == "STRING" and fields.get("count", {}).get("type") == "INT"
            and type(fields["count"].get("value")) is int and fields["count"]["value"] > 0, "Native material/count types must be preserved")
    return fields


def raw_count(encoded):
    item = native_item(encoded)
    return item["count"]["value"] if item else 0


def with_count(template, count):
    if count == 0:
        return None
    require(template is not None and type(count) is int and count > 0, "Positive native oracle needs an item template")
    value = json.loads(json.dumps(template))
    value["count"]["value"] = count
    return value


def verify_image(encoded, before, output, amounts, outputs, layout):
    require(isinstance(encoded, list) and len(encoded) == len(before) == 81, "Complete per-tick native image required")
    expected = [native_item(value) for value in before]
    for position, slot in enumerate(INPUTS):
        expected[slot] = with_count(expected[slot], amounts[position] if position < len(amounts) else 0)
    if layout == "empty":
        expected[33] = with_count(native_item(output), outputs)
    for slot, value in enumerate(encoded):
        require(exact(native_item(value), expected[slot]), f"Independent typed native oracle differs at slot {slot}")


def expected_callbacks(case, baseline=False):
    recipe, initial, _, _, _, _, _ = CASE_CONFIG[case]
    required, _, virtual = RECIPES[recipe]
    if not virtual:
        return []
    # Both virtual cases are exactly one funded attempt; no callback count is inferred from the helper.
    return [{"id": "AUTOCRAFTER_QUANTITY_PROBE_" + str(position), "amount": 1 if baseline else amount,
             "before": initial[position], "after": initial[position] - (1 if baseline else amount),
             "replace_consumables": False, "context": "MENU_CONSUME", "owner_thread": True}
            for position, amount in enumerate(required)]


def verify_native_receipts(work, seed, mode, write_derived=True, *, addon_version=None):
    addon_version = expected_addon_version(mode, addon_version)
    root = work / "plugins/FluffyAutoCrafterProbe"
    fixtures = json.loads((root / "fixtures.json").read_text())
    restart = json.loads((root / "restart-encodings.json").read_text())
    require(valid_environment(seed.get("environment"), addon_version), "Raw evidence requires the expected addon version and all three exact registered providers")
    for name, rows in (("fixtures", fixtures), ("restart", restart)):
        require(isinstance(rows, list) and len(rows) == len(SCENARIOS) and all(isinstance(r, dict) for r in rows)
                and {r.get("name") for r in rows} == SCENARIOS, f"Incomplete or duplicate {name} rows")
    by_name = {r["name"]: r for r in fixtures}
    passive, immediate, observations = [], [], {}
    for row in restart:
        require(row.get("seed") == by_name[row["name"]]["menu"], "Passive stream is not bound to persisted seed")
        compare_streams(row["seed"], row["restart"], row["name"], passive)
    for row in seed["cases"]:
        name, o = row["name"], row["observation"]
        provider, case = name.split("/")
        recipe, initial, energy, actions, layout, enabled, valid = CASE_CONFIG[case]
        required, materials, virtual = RECIPES[recipe]
        premises = {"provider": provider, "machine_id": PROVIDERS[provider][0], "recipe": recipe,
                    "required_amounts": required, "initial_amounts": initial, "ticks": len(actions), "actions": actions,
                    "initial_energy": energy, "layout": layout, "enabled": enabled, "valid": valid, "virtual": virtual}
        require(all(exact(o.get(key), value) for key, value in premises.items()), "Case premise differs: " + name)
        registry = next(r for r in seed["environment"]["providers"] if r["name"] == provider)
        registered = next(r for r in registry["constructed_recipes"] if r["name"] == recipe)
        require(o["recipe_input"] == registered["input"] and [o["recipe_output"]] == registered["output"], "Case must use its exact registered public recipe")
        require(len(o["recipe_input"]) == 9 and all(value == "" for value in o["recipe_input"][len(required):]), "Constructed recipe shape changed")
        for position, amount in enumerate(required):
            ingredient = native_item(o["recipe_input"][position])
            require(ingredient["count"]["value"] == amount and ingredient["id"]["value"] == "minecraft:" + materials[position], "Native registered ingredient differs")
            actual_input = native_item(o["menu_before"][INPUTS[position]])
            if valid:
                require(exact(actual_input, with_count(ingredient, initial[position])), "Initial native recipe input differs")
            else:
                require(actual_input["id"]["value"] == "minecraft:granite" and actual_input["count"]["value"] == initial[position], "Invalid-material control changed")
        require(all(o["menu_before"][slot] == "" for slot in INPUTS[len(required):]), "Unexpected initial recipe position")
        require(raw_count(o["recipe_output"]) == 1 and native_item(o["recipe_output"])["id"]["value"] == "minecraft:paper", "Constructed output differs")
        require(len(o["menu_before"]) == 81 and raw_count(o["menu_before"][33]) == {"empty": 0, "full": 64, "partial": 63}[layout]
                and raw_count(o["menu_before"][34]) == (64 if layout == "full" else 13), "Initial output capacity control differs")
        require(o["menu_after"] == by_name[name]["menu"] and by_name[name]["inventory_lengths"] == [54, 27]
                and by_name[name]["seed_pid"] == seed["pid"], "Observed afterimage is not bound to persisted fixture")
        require(isinstance(o.get("steps"), list) and len(o["steps"]) == len(actions), "Full actual tick sequence required")
        contract, old = CONTRACT_TRACES[case], BASELINE_OVERRIDES.get(case, CONTRACT_TRACES[case])
        for number, (step, wanted, one) in enumerate(zip(o["steps"], contract, old), 1):
            require(type(step.get("tick")) is int and step["tick"] == number and step.get("action") == actions[number - 1], "Missing, duplicate or reordered actual tick/action")
            actual = one if mode == "baseline" else wanted
            for prefix, trace in (("expected", wanted), ("one_per_slot", one), ("actual", actual)):
                amounts, charge, outputs, ready = trace
                fields = {prefix + "_energy": charge, prefix + "_input": amounts + [0] * (9 - len(amounts)),
                          prefix + "_output": outputs, prefix + "_ready": str(ready).lower() if prefix == "actual" else ready,
                          prefix + "_callbacks": expected_callbacks(case, baseline=(prefix == "one_per_slot" or prefix == "actual" and mode == "baseline"))}
                require(all(exact(step.get(key), value) for key, value in fields.items()), f"{name} tick{number}: independent quantity/state/callback contract differs")
                image = {"expected": "menu_expected", "one_per_slot": "one_per_slot_oracle", "actual": "menu_after"}[prefix]
                verify_image(step[image], o["menu_before"], o["recipe_output"], amounts, outputs, layout)
            exact_oracle = step["one_per_slot_oracle"] if mode == "baseline" else step["menu_expected"]
            compare_streams(exact_oracle, step["menu_after"], f"{name}-tick{number}-exact-oracle", immediate)
            differences = {INPUTS[position] for position in range(len(required)) if wanted[0][position] != actual[0][position]}
            if wanted[2] != actual[2]:
                differences.add(33)
            compare_streams(step["menu_expected"], step["menu_after"], f"{name}-tick{number}-recipe-contract", immediate, differences)
        final, final_actual = contract[-1], old[-1] if mode == "baseline" else contract[-1]
        require(o["steps"][-1]["menu_after"] == o["menu_after"] and o["steps"][-1]["menu_expected"] == o["menu_expected"]
                and o["steps"][-1]["one_per_slot_oracle"] == o["one_per_slot_oracle"], "Final tick is not bound to transaction")
        for key, value in (("actual_energy_after", final_actual[1]), ("expected_energy_after", final[1]), ("expected_ready_after", final[3]),
                           ("expected_callbacks", expected_callbacks(case)), ("one_per_slot_callbacks", expected_callbacks(case, True)),
                           ("actual_callbacks", expected_callbacks(case, mode == "baseline"))):
            require(exact(o.get(key), value), name + ": final independent receipt differs: " + key)
        state = {"id": PROVIDERS[provider][0], "energy-charge": str(final_actual[1]), "enabled": str(enabled).lower(),
                 "single-craft-ready": str(final_actual[3]).lower()}
        require(exact(o.get("actual_state_after"), state) and exact(by_name[name]["state"], state), "Persisted machine ID/energy/SINGLE state differs")
        require(o["world_before"] == o["world_after"] == by_name[name]["world"] and len(o["world_before"]) == 75, "Complete unchanged world envelope required")
        if mode == "baseline" and name in NEGATIVE_CONTROLS:
            observations[name] = {"required_per_craft": required, "initial_input": initial, "expected_input": final[0],
                                  "actual_input": final_actual[0], "expected_outputs": final[2], "actual_outputs": final_actual[2],
                                  "expected_energy": final[1], "actual_energy": final_actual[1], "actual_ticks": len(actions),
                                  "expected_callbacks": expected_callbacks(case), "actual_callbacks": expected_callbacks(case, True)}
    derived = {"typed-native-restart-comparisons.json": passive, "typed-native-operation-comparisons.json": immediate}
    for name, value in derived.items():
        encoded = json.dumps(value, indent=2) + "\n"
        if write_derived:
            (work / "evidence" / name).write_text(encoded)
        else:
            require((work / "evidence" / name).read_text() == encoded, "Derived raw reader comparison differs: " + name)
    return {"native_restart_typed_item_parity": True, "native_operation_oracle_parity": True,
            "native_passive_items_checked": len(passive), "native_operation_items_checked": len(immediate),
            "baseline_underconsumption_observations": observations}


def inspect_log(path: Path) -> dict:
    """Classify concrete plugin failures separately from retained host/network diagnostics."""
    clean = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", path.read_text(encoding="utf-8", errors="replace"))
    lines = clean.splitlines()
    failures = []
    diagnostics = []
    for index, line in enumerate(lines):
        owner_or_storage = re.search(
            r"Thread failed main thread check|Accessing (?:poi|entity|block) chunk off-main|"
            r"Error executing task on Server|Asynchronous (?:entity|world|chunk|block).*|"
            r"(?:Failed|Could not|Couldn't|Unable)(?: to)? (?:save|write|flush|close) (?:the )?(?:chunk|world|level|region|database|storage)|"
            r"(?:Error|Exception) (?:while )?(?:saving|writing|flushing) (?:chunk|world|level|region|database|storage)|"
            r"(?:chunk|storage|database).*(?:shutdown is not clean|failed to shut down)|"
            r"Timed out waiting for (?:chunk|world|region|storage|database)|"
            r"\[(?:ChunkHolderManager|RegionFileIOThread|RegionFileStorage)\].*(?:ERROR|Exception|Failed|failed)",
            line, re.IGNORECASE)
        task = re.search(r"Task #\d+ for (?:FluffyMachines|Slimefun|FluffyAutoCrafterProbe) v.* generated an exception", line)
        if owner_or_storage:
            failures.append({"kind": "native-owner-thread-storage-task", "line": line.strip(),
                             "trace": "\n".join(lines[index:index + 28])})
        elif task:
            context = "\n".join(lines[index:index + 28])
            failures.append({"kind": "scheduled-task", "line": line.strip(),
                             "trace": context})
        elif re.search(r"(?:Error occurred while enabling|Could not load plugin|Failed to load plugin|"
                       r"NoClassDefFoundError|NoSuchMethodError|AbstractMethodError|IncompatibleClassChangeError|"
                       r"ExceptionInInitializerError|UnsupportedClassVersionError|ClassNotFoundException|"
                       r"Exception thrown while executing write task|An Exception occurred while saving a backpack|"
                       r"Could not stage backpack|shutdown is not clean|A error occurred in database thread|"
                       r"Exception while trying to .*energy-charge)", line) or re.search(
                           r"(?:ERROR|SEVERE)\]:\s*\[(?:Slimefun|FluffyMachines|SoulJars|FluffyAutoCrafterProbe|SF-[^\]]+)\]", line):
            failures.append({"kind": "plugin-linkage-storage-enable", "line": line.strip()})
        elif re.search(r"(?:WARN|ERROR|SEVERE)\]", line) and not re.search(r"\bat (?:java\.|org\.|io\.|com\.|audit\.)", line):
            diagnostics.append(line.strip())
    return {"plugin_failures": failures, "other_diagnostics": diagnostics}


def digest(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def jar_input(path: Path) -> dict:
    if not path.is_file():
        raise RuntimeError(f"Missing supplied JAR: {path}")
    with zipfile.ZipFile(path) as archive:
        bad = archive.testzip()
        if bad is not None:
            raise RuntimeError(f"Corrupt supplied JAR {path}: {bad}")
    return {"path": str(path), "size": path.stat().st_size, "sha256": digest(path)}


def addon_version_contract(path: Path, mode: str, version=None, source_pom: Path | None = None) -> dict:
    """Bind the independent version expectation to source and actual raw descriptor bytes."""
    version = expected_addon_version(mode, version)
    source = None
    if mode == "fixed":
        require(source_pom is not None and source_pom.is_file(), "Fixed mode requires its exact source pom.xml")
        raw_pom = source_pom.read_bytes()
        try:
            project = ET.fromstring(raw_pom)
        except ET.ParseError as failure:
            raise RuntimeError("Invalid source pom.xml") from failure
        ns = "{http://maven.apache.org/POM/4.0.0}"
        require(project.tag == ns + "project", "Expected a Maven project POM")
        for key, expected in (("groupId", "io.ncbpfluffybear"), ("artifactId", "FluffyMachines"), ("version", version)):
            values = project.findall(ns + key)
            require(len(values) == 1 and (values[0].text or "").strip() == expected,
                    "Declared addon version/identity differs from exact source pom.xml: " + key)
        source = {"size": len(raw_pom), "sha256": hashlib.sha256(raw_pom).hexdigest()}
    else:
        require(source_pom is None, "Historical baseline must not use the candidate source POM")
    with zipfile.ZipFile(path) as archive:
        require(archive.namelist().count("plugin.yml") == 1, "Exactly one raw addon descriptor required")
        descriptor = archive.read("plugin.yml")
    values = re.findall(r"(?m)^version:([^\r\n]*)$", descriptor.decode("utf-8"))
    require(len(values) == 1, "Exactly one raw addon version required")
    actual = values[0].strip()
    if actual.startswith(("'", '"')):
        require(len(actual) >= 2 and actual[-1] == actual[0], "Raw addon version quotes differ")
        actual = actual[1:-1]
    require(actual == version, "Raw addon descriptor differs from the expected source version")
    return {"mode": mode, "expected_version": version, "source_pom": source,
            "raw_descriptor_version": actual, "raw_descriptor_sha256": hashlib.sha256(descriptor).hexdigest()}


def core_identity(path: Path, expected_source: str) -> dict:
    """Bind a declared runtime source to the actual unchanged core JAR metadata."""
    with zipfile.ZipFile(path) as archive:
        properties = {}
        for line in archive.read("git.properties").decode("utf-8").splitlines():
            if not line.strip() or line.lstrip().startswith(("#", "!")):
                continue
            key, separator, value = line.partition("=")
            require(separator and key not in properties, "Missing or duplicate embedded core source property")
            properties[key] = value
        descriptor = archive.read("plugin.yml").decode("utf-8")
    require(properties.get("git.commit.id") == properties.get("git.source.commit") == expected_source
            and properties.get("git.build.version") == "4.1.83"
            and re.search(r"(?m)^version:\s*['\"]?4\.1\.83['\"]?\s*$", descriptor),
            "Declared core source/version differs from the actual embedded raw JAR identity")
    return {"source_commit": expected_source, "version": "4.1.83", "properties": properties}


def free_port() -> int:
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        return server.getsockname()[1]


def java_proxy_arguments() -> list[str]:
    """Honor an existing credentials-free environment proxy; never invent a route."""
    value = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
    if not value:
        return []
    proxy = urlparse(value)
    if proxy.scheme != "http" or not proxy.hostname or not proxy.port or proxy.username or proxy.password:
        return []
    arguments = [f"-Dhttps.proxyHost={proxy.hostname}", f"-Dhttps.proxyPort={proxy.port}",
                 f"-Dhttp.proxyHost={proxy.hostname}", f"-Dhttp.proxyPort={proxy.port}",
                 "-Dhttp.nonProxyHosts=localhost|127.*|[::1]"]
    system_trust = Path("/etc/ssl/certs/java/cacerts")
    if system_trust.is_file():
        arguments.append(f"-Djavax.net.ssl.trustStore={system_trust}")
    return arguments


def capture_threads(work: Path, java: Path, label: str, process: subprocess.Popen) -> None:
    """Leave a bounded startup/fixture diagnostic before the launcher times out."""
    target = work / "evidence" / f"{label}.threads.txt"
    jcmd = java.with_name("jcmd")
    if not jcmd.is_file():
        return
    try:
        result = subprocess.run([str(jcmd), str(process.pid), "Thread.print", "-l"],
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=8)
        target.write_text(result.stdout, encoding="utf-8")
    except (OSError, subprocess.TimeoutExpired) as failure:
        target.write_text(f"Thread diagnostic unavailable: {failure}\n", encoding="utf-8")


def server_cycle(work: Path, java: Path, label: str, action: str | None, timeout: int) -> dict:
    log_path = work / "evidence" / f"{label}.log"
    result_path = work / "plugins" / "FluffyAutoCrafterProbe" / f"{action}-result.json" if action else None
    if result_path and result_path.exists():
        raise RuntimeError(f"Refusing stale phase evidence: {result_path}")
    metrics_config = work / "plugins" / "bStats" / "config.yml"
    if not metrics_config.is_file() or not re.search(r"(?m)^enabled:\s*false\s*$", metrics_config.read_text(encoding="utf-8")):
        raise RuntimeError("Disposable native runs require bStats telemetry disabled before every server boot")
    command = [str(java), *java_proxy_arguments(), "-Xms256M", "-Xmx1024M", "-jar", "server.jar", "--nogui"]
    print(f"[{label}] Starting a disposable Paper process", flush=True)
    with log_path.open("w", encoding="utf-8") as log:
        process = subprocess.Popen(command, cwd=work, stdin=subprocess.PIPE, stdout=log,
                                   stderr=subprocess.STDOUT, text=True)
        try:
            deadline = time.monotonic() + timeout
            diagnostic_at = time.monotonic() + min(45, timeout / 2)
            diagnosed = False
            ready = False
            while process.poll() is None and time.monotonic() < deadline:
                text = log_path.read_text(encoding="utf-8", errors="replace")
                if "Done (" in text:
                    ready = True
                    break
                if "Failed to start the minecraft server" in text:
                    break
                if not diagnosed and time.monotonic() > diagnostic_at:
                    capture_threads(work, java, f"{label}-startup", process)
                    diagnosed = True
                time.sleep(0.5)
            if not ready:
                if process.poll() is None:
                    process.send_signal(signal.SIGQUIT)
                    time.sleep(0.5)
                raise RuntimeError(f"Paper did not become ready; see {log_path}")
            startup_problem = None
            startup_checks = {"logs": inspect_log(log_path), "remapped_jars": []}
            for remapped in sorted((work / "plugins" / ".paper-remapped").glob("*.jar")):
                try:
                    startup_checks["remapped_jars"].append(jar_input(remapped))
                except (RuntimeError, zipfile.BadZipFile) as failure:
                    startup_problem = f"Paper-generated remap is invalid: {remapped}: {failure}"
            if startup_checks["logs"]["plugin_failures"]:
                startup_problem = startup_problem or f"Plugin startup failed; see {log_path}"
            (work / "evidence" / f"{label}-startup-checks.json").write_text(
                json.dumps({**startup_checks, "fatal": startup_problem}, indent=2) + "\n", encoding="utf-8")
            if action and not startup_problem:
                if process.stdin is None: raise RuntimeError("Native process stdin unavailable")
                process.stdin.write(f"fluffyautocrafterprobe {action}\n")
                process.stdin.flush()
                deadline = time.monotonic() + timeout
                diagnostic_at = time.monotonic() + min(90, timeout / 2)
                diagnosed = False
                while process.poll() is None and time.monotonic() < deadline:
                    if result_path and result_path.is_file():
                        break
                    if "Command exception: /fluffyautocrafterprobe" in log_path.read_text(encoding="utf-8", errors="replace"):
                        startup_problem = f"Native helper command failed; see {log_path}"
                        break
                    if not diagnosed and time.monotonic() > diagnostic_at:
                        capture_threads(work, java, f"{label}-probe", process)
                        diagnosed = True
                    time.sleep(0.2)
                if not startup_problem and (not result_path or not result_path.is_file()):
                    if process.poll() is None:
                        process.send_signal(signal.SIGQUIT)
                        time.sleep(0.5)
                    raise RuntimeError(f"Probe did not produce {action} evidence; see {log_path}")
            if process.stdin is None: raise RuntimeError("Native process stdin unavailable")
            process.stdin.write("stop\n")
            process.stdin.flush()
            try:
                code = process.wait(timeout=60)
            except subprocess.TimeoutExpired as failure:
                raise RuntimeError(f"Paper did not shut down normally; see {log_path}") from failure
            if code != 0:
                raise RuntimeError(f"Paper exited {code}; see {log_path}")
            if startup_problem:
                raise RuntimeError(startup_problem)
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=10)
            if process.stdin:
                process.stdin.close()
    evidence = {"label": label, "log": str(log_path), "log_sha256": digest(log_path), "exit_code": 0, "pid": process.pid}
    if not re.search(r"(?m)^enabled:\s*false\s*$", metrics_config.read_text(encoding="utf-8")):
        raise RuntimeError("The disposable bStats telemetry setting changed during the server phase")
    evidence["bstats_enabled"] = False
    evidence["log_checks"] = inspect_log(log_path)
    if result_path:
        evidence["result"] = json.loads(result_path.read_text(encoding="utf-8"))
        copied = work / "evidence" / f"{label}.json"
        shutil.copy2(result_path, copied)
        evidence["result_path"] = str(copied)
    print(f"[{label}] Normal shutdown", flush=True)
    return evidence


def finalize_evidence(manifest, work, supplied, accepted):
    """Do not publish PASS until every trailing binary and raw-proof check has completed."""
    manifest["result"] = "INCOMPLETE"
    installed = {"core": work / "plugins" / "Slimefun-Legacy.jar",
                 "addon": work / "plugins" / "FluffyMachines.jar",
                 "paper": work / "server.jar"}
    if set(supplied) != set(installed):
        raise RuntimeError("Every production input identity is required")
    manifest["binary_identity_retained"] = all(
        digest(Path(row["path"])) == row["sha256"] and digest(installed[name]) == row["sha256"]
        for name, row in supplied.items())
    proof_files = [
        work / "plugins/FluffyAutoCrafterProbe" / name
        for name in ("fixtures.json", "restart-encodings.json", "run-result.json", "read-result.json")
    ] + [work / "evidence" / name for name in
         ("typed-native-restart-comparisons.json", "typed-native-operation-comparisons.json")]
    if manifest["expected_mode"] == "fixed":
        source_pom = work / "evidence/addon-source-pom.xml"
        require(exact({"size": source_pom.stat().st_size, "sha256": digest(source_pom)},
                      manifest["addon_version_contract"]["source_pom"]),
                "Retained source POM changed before evidence finalization")
        proof_files.append(source_pom)
    manifest["proof_files"] = {
        str(path.relative_to(work)): {"size": path.stat().st_size, "sha256": digest(path)}
        for path in proof_files
    }
    manifest["result"] = ("EXPECTED_QUANTITY_UNDERCONSUMPTION_REPRODUCED" if manifest["expected_mode"] == "baseline" else "PASS") if accepted and manifest["binary_identity_retained"] else "FAIL"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--paper", required=True, type=Path)
    parser.add_argument("--core", required=True, type=Path)
    parser.add_argument("--addon", required=True, type=Path)
    parser.add_argument("--expected-addon-sha256", required=True)
    parser.add_argument("--expected-addon-version", help="Required fixed-mode version from the reviewed source/workflow")
    parser.add_argument("--addon-source-pom", type=Path, help="Required fixed-mode source pom.xml; never used for the historical baseline")
    parser.add_argument("--expected-core-sha256", default=CORE_SHA)
    parser.add_argument("--core-source-commit", default="07999236e2a66a55fb4fb510c869afc3f19194b4")
    parser.add_argument("--addon-source-commit", required=True)
    parser.add_argument("--addon-source-tree", required=True)
    parser.add_argument("--work-dir", required=True, type=Path)
    parser.add_argument("--java", type=Path, default=Path(shutil.which("java") or "java"))
    parser.add_argument("--javac", type=Path)
    parser.add_argument("--expect", choices=("baseline", "fixed"), required=True)
    parser.add_argument("--runtime-template", type=Path,
                        help="Copy only Paper's cache/libraries/versions from a prior run of the same server JAR")
    parser.add_argument("--timeout", type=int, default=300)
    args = parser.parse_args()
    work = args.work_dir.resolve()
    if work.exists():
        parser.error("The disposable work directory must not exist; previous evidence is never overwritten")
    supplied = {name: jar_input(getattr(args, name).resolve()) for name in ("paper", "core", "addon")}
    require(supplied["paper"]["sha256"] == PAPER_SHA and supplied["core"]["sha256"] == args.expected_core_sha256, "Exact Paper132 and explicitly pinned core bytes required")
    require(supplied["addon"]["sha256"] == args.expected_addon_sha256, "Addon SHA argument differs")
    require(re.fullmatch(r"[0-9a-f]{64}", args.expected_core_sha256) is not None
            and all(re.fullmatch(r"[0-9a-f]{40}", value) is not None for value in
                    (args.core_source_commit, args.addon_source_commit, args.addon_source_tree)), "Complete source and binary identities required")
    actual_core_identity = core_identity(Path(supplied["core"]["path"]), args.core_source_commit)
    if args.expect == "baseline":
        require(args.expected_addon_sha256 == BASELINE_ADDON_SHA and args.addon_source_commit == BASELINE_SOURCE
                and args.addon_source_tree == BASELINE_TREE and args.expected_core_sha256 == CORE_SHA,
                "New baseline must use unchanged master432d and immutable corev83")
    version_contract = addon_version_contract(Path(supplied["addon"]["path"]), args.expect,
                                             args.expected_addon_version, args.addon_source_pom)
    java = args.java.resolve()
    javac = args.javac.resolve() if args.javac else java.with_name("javac")
    if not java.is_file() or not javac.is_file():
        parser.error("A complete JDK is required; supply --java and optionally --javac")
    reserve = 1024 ** 3
    template_bytes = sum(p.stat().st_size for name in ("cache", "libraries", "versions") for p in (args.runtime_template / name).rglob("*") if p.is_file()) if args.runtime_template else 0
    required = reserve + template_bytes + sum(v["size"] for v in supplied.values())
    if shutil.disk_usage(work.parent).free < required:
        raise RuntimeError("Insufficient disk for fresh input/cache copies and the one-GiB reserve")
    work.mkdir(parents=True)
    (work / "evidence").mkdir()
    if args.expect == "fixed":
        shutil.copyfile(args.addon_source_pom, work / "evidence/addon-source-pom.xml")
        require(digest(work / "evidence/addon-source-pom.xml") == version_contract["source_pom"]["sha256"],
                "Source POM changed before the native snapshot")
    (work / "plugins").mkdir()
    metrics_config = work / "plugins" / "bStats" / "config.yml"
    metrics_config.parent.mkdir()
    metrics_config.write_text(
        "enabled: false\nlogFailedRequests: false\nlogSentData: false\nlogResponseStatusText: false\n", encoding="utf-8")
    shutil.copy2(supplied["paper"]["path"], work / "server.jar")
    manifest = {"schema": 1, "expected_mode": args.expect, "inputs": supplied,
                "java_version": subprocess.check_output([str(java), "-version"], stderr=subprocess.STDOUT, text=True),
                "scope": "Constructed public recipes using three actual registered AutoCrafter tickers/native menus; exact quantities, SINGLE state, cooperative callback amounts/order, energy, native items/world and ordinary shutdown persistence. No private craft, reentrant/exception/concurrent atomicity, player/Folia, natural async scheduling or supplemental persistence claim",
                "addon_source_commit": args.addon_source_commit, "addon_source_tree": args.addon_source_tree,
                "addon_version_contract": version_contract,
                "runtime_core_source_commit": args.core_source_commit,
                "runtime_core_identity": actual_core_identity,
                "independent_contract": frozen_contract(),
                "phases": [], "result": "INCOMPLETE", "bstats_enabled_before_first_boot": False}
    manifest_path = work / "evidence" / "manifest.json"
    atexit.register(lambda: manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8"))
    if args.runtime_template:
        template = args.runtime_template.resolve()
        if digest(template / "server.jar") != supplied["paper"]["sha256"]:
            raise RuntimeError("Runtime template uses a different Paper JAR")
        for name in ("cache", "libraries", "versions"):
            if (template / name).is_dir():
                shutil.copytree(template / name, work / name)
        manifest["runtime_template"] = str(template)
        print("[cache] Verified runtime cache copy complete", flush=True)
    (work / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (work / "server.properties").write_text(
        f"server-ip=127.0.0.1\nserver-port={free_port()}\nonline-mode=false\n"
        "level-name=probe-world\nlevel-type=minecraft:flat\ngenerate-structures=false\n"
        'generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}],"features":false,"lakes":false}\n'
        "spawn-protection=0\nview-distance=2\nsimulation-distance=2\n"
        "max-players=1\nspawn-animals=false\nspawn-monsters=false\n"
        "pause-when-empty-seconds=-1\nenable-rcon=false\nenable-query=false\n",
        encoding="utf-8")
    (work / "bukkit.yml").write_text("settings:\n  allow-end: false\n", encoding="utf-8")
    # Bootstrap without plugins supplies the exact Paper API/runtime dependencies.
    manifest["phases"].append(server_cycle(work, java, "bootstrap", None, args.timeout))
    shutil.copy2(supplied["core"]["path"], work / "plugins" / "Slimefun-Legacy.jar")
    shutil.copy2(supplied["addon"]["path"], work / "plugins" / "FluffyMachines.jar")
    manifest["production_descriptors"] = {}
    for name in ("core", "addon"):
        with zipfile.ZipFile(supplied[name]["path"]) as jar:
            descriptor = jar.read("plugin.yml")
        manifest["production_descriptors"][name] = {"sha256": hashlib.sha256(descriptor).hexdigest(), "text": descriptor.decode("utf-8")}
    core_config = work / "plugins" / "Slimefun"
    core_config.mkdir(exist_ok=True)
    manifest["storage_fixture_configs"] = {}
    with zipfile.ZipFile(supplied["core"]["path"]) as archive:
        for filename in ("profile-storage.yml", "block-storage.yml"):
            original = archive.read(filename)
            config = original.decode("utf-8")
            config, count = re.subn(r"(?m)^storageType:\s*[^\r\n]+$", "storageType: SQLITE", config)
            if count != 1:
                raise RuntimeError(f"Expected exactly one storageType in packaged {filename}")
            if filename == "block-storage.yml":
                config, count = re.subn(r"(?m)^dataLoadMode:\s*[^\r\n]+$", "dataLoadMode: LOAD_WITH_CHUNK", config)
                if count != 1:
                    raise RuntimeError("Expected exactly one dataLoadMode in packaged block-storage.yml")
            target = core_config / filename
            target.write_text(config, encoding="utf-8")
            manifest["storage_fixture_configs"][filename] = {
                "packaged_sha256": hashlib.sha256(original).hexdigest(), "fixture_sha256": digest(target),
                "storageType": "SQLITE", **({"dataLoadMode": "LOAD_WITH_CHUNK"} if filename == "block-storage.yml" else {})}
    (core_config / "config.yml").write_text(
        "options:\n  auto-update: false\n  auto-save-delay-in-minutes: 10\n"
        "researches:\n  enable-researching: false\n"
        "stability:\n  item-doctor:\n    repair-player-on-join: false\n"
        "    repair-opened-inventories: false\n    repair-chunks-on-load: false\n"
        "    repair-picked-up-items: false\n", encoding="utf-8")
    addon_config = work / "plugins" / "FluffyMachines"
    addon_config.mkdir(exist_ok=True)
    (addon_config / "config.yml").write_text("options:\n  auto-update: false\n", encoding="utf-8")
    source_root = Path(__file__).resolve().parent
    source = source_root / "src" / "audit" / "AutoCrafterQuantityProbe.java"
    manifest["probe_sources"] = {
        relative: digest(source_root / relative)
        for relative in ("run_probe.py", "compare_native_nbt.py", "plugin.yml", "src/audit/AutoCrafterQuantityProbe.java")}
    frozen = work / "evidence" / "probe-sources"
    frozen.mkdir()
    for relative in manifest["probe_sources"]:
        target = frozen / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source_root / relative, target)
    classes = work / "probe-classes"
    classes.mkdir()
    libraries = sorted({p.resolve() for name in ("libraries", "versions") for p in (work / name).rglob("*.jar")})
    if not libraries:
        raise RuntimeError("Paper bootstrap did not provide its runtime libraries")
    classpath = os.pathsep.join([supplied["core"]["path"], supplied["addon"]["path"], *map(str, libraries)])
    compile_command = [str(javac), "--release", "21", "-encoding", "UTF-8", "-cp", classpath,
                       "-d", str(classes), str(source)]
    compiled = subprocess.run(compile_command, text=True, capture_output=True)
    (work / "evidence" / "probe-compile.log").write_text(compiled.stdout + compiled.stderr, encoding="utf-8")
    if compiled.returncode:
        raise RuntimeError(f"Native helper compilation failed; see {work / 'evidence/probe-compile.log'}")
    shutil.copy2(source_root / "plugin.yml", classes / "plugin.yml")
    helper = work / "plugins" / "FluffyAutoCrafterProbe.jar"
    with zipfile.ZipFile(helper, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for file in sorted(classes.rglob("*")):
            if file.is_file():
                archive.write(file, file.relative_to(classes).as_posix())
    manifest["helper"] = {"source_sha256": digest(source), **jar_input(helper)}
    seed_command = "run"
    manifest["phases"].append(server_cycle(work, java, "transfers", seed_command, args.timeout))
    if manifest["phases"][-1]["result"].get("fatal"):
        manifest["result"] = "FAIL"
        manifest["infrastructure_failure"] = manifest["phases"][-1]["result"]["fatal"]
        print(json.dumps({"result": "FAIL", "fatal": manifest["infrastructure_failure"], "evidence": str(manifest_path)}, indent=2))
        return 2
    # Preserve the exact normal-stop afterimage before another JVM can touch it.
    saved = work / "cycle-1-data"
    saved.mkdir()
    for relative in ("data-storage", "probe-world", "probe-world_nether"):
        if (work / relative).is_dir(): shutil.copytree(work / relative, saved / relative)
    manifest["cycle_1_saved_files"] = {
        str(path.relative_to(saved)): {"size": path.stat().st_size, "sha256": digest(path)}
        for path in sorted(saved.rglob("*")) if path.is_file()}
    require(any(name.endswith("block-storage.db") for name in manifest["cycle_1_saved_files"]),
            "Normal-stop SQLite evidence must be retained before restart")
    manifest["phases"].append(server_cycle(work, java, "restart", "read", args.timeout))
    transfer = manifest["phases"][-2]["result"]
    restart = manifest["phases"][-1]["result"]
    plugin_failures = [issue for phase in manifest["phases"] for issue in phase["log_checks"]["plugin_failures"]]
    require(len({p["pid"] for p in manifest["phases"]})==3 and all(type(p["pid"]) is int and p["pid"]>0 and p["exit_code"]==0 for p in manifest["phases"]), "Distinct normal-exit native processes required")
    require(transfer["pid"]==manifest["phases"][-2]["pid"] and restart["pid"]==manifest["phases"][-1]["pid"], "Helper results must bind actual native process IDs")
    validation = validate_reports(transfer, restart, args.expect, plugin_failures,
                                  addon_version=version_contract["expected_version"])
    accepted = validation["accepted"]
    failures = set(validation["failed_cases"])
    case_set_ok = validation["complete_case_sets"]
    log_ok = not plugin_failures
    if args.expect == "baseline":
        manifest["baseline_reproduced"] = sorted(NEGATIVE_CONTROLS & failures)
    manifest.update(verify_native_receipts(work, transfer, args.expect, addon_version=version_contract["expected_version"]))
    require(addon_version_contract(Path(supplied["addon"]["path"]), args.expect,
                                   args.expected_addon_version, args.addon_source_pom) == version_contract,
            "Source POM or raw addon version identity changed during qualification")
    require(all((saved / name).stat().st_size == row["size"] and digest(saved / name) == row["sha256"]
                for name, row in manifest["cycle_1_saved_files"].items()), "Retained seed persistence bytes changed")
    require(all(digest(source_root / name) == value and digest(frozen / name) == value
                for name, value in manifest["probe_sources"].items()), "Helper or reader source changed during qualification")
    manifest["validation"] = validation
    manifest["observed_failed_cases"] = sorted(failures)
    manifest["observed_failed_restart_cases"] = sorted(row["name"] for row in restart["cases"] if row.get("passed") is not True)
    manifest["expected_case_set_present"] = case_set_ok
    manifest["plugin_log_gate_passed"] = log_ok
    finalize_evidence(manifest, work, supplied, accepted)
    (work / "evidence" / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"result": manifest["result"], "mode": args.expect,
                      "failed_cases": sorted(failures), "evidence": str(work / 'evidence/manifest.json')}, indent=2))
    return 0 if manifest["result"] in {"PASS", "EXPECTED_QUANTITY_UNDERCONSUMPTION_REPRODUCED"} else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, ValueError, zipfile.BadZipFile) as failure:
        print(f"Native AutoCrafter quantity probe failed: {failure}", file=sys.stderr)
        sys.exit(2)
