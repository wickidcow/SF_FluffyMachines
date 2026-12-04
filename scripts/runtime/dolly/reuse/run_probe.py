#!/usr/bin/env python3
"""Connected Dolly cold transfers, empty refusal and bound reuse on disposable Paper132."""
from __future__ import annotations
import argparse
import atexit
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import time
from urllib.parse import urlparse
import uuid
import zipfile
from compare_native_nbt import compare

HERE = Path(__file__).resolve().parent
CASES = {"single": "DollySingle", "double": "DollyDouble", "offhand": "DollyOffhand"}
PHASES = ("seed", "place", "empty", "reuse", "replace", "verify")
CARRYING_PHASES = {"seed", "reuse"}
ASYNC_PHASES = ("place", "reuse", "replace")
BASE_CHECKS = {"connected_real_player", "owner_thread", "full_player_inventory", "ender_unchanged", "sentinel_unchanged", "full_backpack", "world_exact", "no_item_drops", "selected_slot_retained", "owner_binding", "profile_storage_count"}
EVENT_CHECKS = {"actual_event_path"}
PLACE_CHECKS = {"placed_full_contents", "placed_halves"}
PINS = {"paper": "5ffef465eeeb5f2a3c23a24419d97c51afd7dbb4923ff42df9a3f58bba1ccfba", "core": "1be90c31dd69f42c3508e81b5575d38c57cdc12a9aa03923cf4d6774d1dc5f73"}
RESERVE = 1024 ** 3

def require(condition, message):
    if not condition:
        raise RuntimeError(message)

def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def read(path):
    return json.loads(Path(path).read_text())

def ready_json(path):
    try:
        return read(path)
    except (FileNotFoundError, json.JSONDecodeError):
        return None

def lines(path):
    if not path.exists():
        return []
    out = []
    for line in path.read_text().splitlines():
        try:
            out.append(json.loads(line))
        except json.JSONDecodeError:
            pass
    return out

def compare_items(expected, actual, label, comparisons, length):
    require(type(expected) is list and type(actual) is list and len(expected) == len(actual) == length,
            label + ": full native inventory layout required")
    for slot, (before, after) in enumerate(zip(expected, actual)):
        require(type(before) is str and type(after) is str, label + ": native bytes must be strings")
        if not before and not after:
            continue
        require(bool(before) and bool(after), label + ": item presence changed at " + str(slot))
        item = compare(before, after)
        comparisons.append({"label": label, "slot": slot, **item})
        require(item["typed_tree_equal_ignoring_compound_order_only"] is True, label + ": full typed data changed at " + str(slot))

def compare_halves(expected, actual, label, comparisons, count):
    require(type(expected) is list and type(actual) is list and len(expected) == len(actual) == count, label + ": missing physical half")
    for i, (a, b) in enumerate(zip(expected, actual)):
        require(type(a) is dict and type(b) is dict and set(a) == set(b), label + ": changed half state schema")
        for key in ("material", "block_data", "lock", "custom_name"):
            require(a.get(key) == b.get(key), label + ": changed " + key)
        if "items" in a:
            compare_items(a["items"], b["items"], f"{label}-{i}-items", comparisons, 27)
            compare_items([a["full_state_item"]], [b["full_state_item"]], f"{label}-{i}-complete-state", comparisons, 1)

def case_checks(phase):
    return BASE_CHECKS | (EVENT_CHECKS if phase != "verify" else set()) | (PLACE_CHECKS if phase not in CARRYING_PHASES else set()) | ({"same_storage_identity"} if phase != "seed" else set()) | ({"empty_refusal_completed_without_mutation"} if phase == "empty" else set())

def validate_read_barrier(row, phase):
    barrier = row.get("read_barrier")
    if phase not in ASYNC_PHASES:
        require(barrier is None, "Unexpected forced-read barrier outside the async cases")
        return
    require(type(barrier) is dict, "Bounded causal read barrier receipt required")
    require(barrier.get("executor_class") == "com.xzavier0722.mc.plugin.slimefun4.storage.controller.TrackedReadExecutor",
            "Actual pinned core read executor required")
    workers = barrier.get("workers")
    require(type(workers) is int and 0 < workers <= 16, "Bounded native worker count required")
    require(all(type(barrier.get(k)) is int and barrier[k] == workers for k in ("entered", "exited")),
            "Every actual reader must enter and leave the barrier")
    threads = barrier.get("threads")
    require(type(threads) is list and len(threads) == workers and all(type(t) is str and t for t in threads)
            and len(set(threads)) == workers, "Every distinct read worker must be observed")
    require(barrier.get("released_normally") is True and barrier.get("timed_out") is False
            and barrier.get("interrupted") is False, "Timeout/cleanup cannot qualify as normal release")
    event = row.get("event", {})
    for key in ("read_barrier_held_at_monitor", "backpack_cold_at_monitor", "pending_at_monitor", "operation_pending_at_monitor"):
        require(event.get(key) is True, "Actual held cold asynchronous operation required: " + key)
    for key in ("armed_tick", "monitor_tick", "release_tick", "armed_nanos", "monitor_nanos", "released_nanos", "queued_before", "queued_at_monitor"):
        require(type(barrier.get(key)) is int and barrier[key] >= 0, "Exact barrier observations required: " + key)
    for container, key in ((event, "tick_before"), (event, "nanos_before"), (row, "complete_tick"), (row, "complete_nanos")):
        require(type(container.get(key)) is int and container[key] >= 0, "Exact operation ordering required: " + key)
    require(barrier["armed_tick"] <= event["tick_before"] == barrier["monitor_tick"] < barrier["release_tick"] <= row["complete_tick"],
            "Release must occur after the genuine pending event tick")
    require(barrier["armed_nanos"] < event["nanos_before"] <= barrier["monitor_nanos"] < barrier["released_nanos"] < row["complete_nanos"],
            "Actual monotonic barrier and completion ordering required")
    require(barrier["queued_before"] == 0 and barrier["queued_at_monitor"] > 0,
            "Native read must be queued by the interaction while every reader is held")

def validate_row(row, phase, case):
    require(type(row) is dict and row.get("phase") == phase and row.get("case") == case, "Wrong or missing native case")
    expected = case_checks(phase)
    checks = row.get("checks")
    require(type(checks) is dict and set(checks) == expected, "Missing or extra native assertions")
    require(all(type(v) is bool and v is True for v in checks.values()), "Native assertion failed or is not boolean")
    require(row.get("passed") is True and type(row.get("pid")) is int and row["pid"] > 0, "Native phase result/PID invalid")
    require(row.get("player") == CASES[case] and row.get("dolly_slot") == (40 if case == "offhand" else 3), "Wrong actual player/hand")
    require(row.get("registered_usable") is True and type(row.get("has_research")) is bool, "Eligibility not recorded")
    require(row.get("backpack_owner") == row.get("uuid") and isinstance(row.get("backpack_uuid"), str), "Owner binding missing")
    require(type(row.get("profile_backpack_num")) is int and row["profile_backpack_num"] == 1, "Unexpected storage allocation count")
    if phase != "verify":
        event = row.get("event")
        require(type(event) is dict and event.get("event_item_class") == "org.bukkit.craftbukkit.inventory.CraftItemStack", "Actual native event mirror missing")
        for key in ("event_native_is_original", "event_native_is_current_hand", "online", "connected"):
            require(event.get(key) is True, "Actual native event/connection assertion missing")
        require(event.get("hand") == ("OFF_HAND" if case == "offhand" else "HAND") and event.get("use_item") == event.get("use_block") == "DENY", "Actual item/hand dispatch differs")
        require(type(event.get("pending_at_monitor")) is bool, "Asynchronous ordering not observed")
        require(type(event.get("operation_pending_at_monitor")) is bool, "Production operation completion not observed")
        require(type(event.get("native_hand_object_retained_after")) is bool, "Post-operation native reference observation missing")
    if phase != "seed":
        require(row.get("backpack_cached_before_" + phase) is False, "Cold backpack was prefetched or not observed")
    validate_read_barrier(row, phase)

def client_item_seen(rows, name, slot, item_id, after_click):
    clicks = [r["ordinal"] for r in rows if r.get("kind") == "click" and r.get("name") == name]
    threshold = clicks[-1] if after_click and clicks else 0
    if after_click and len(clicks) != 1:
        return False
    expected_window_slot = 45 if slot == 40 else 36 + slot
    for r in rows:
        if r.get("kind") != "inventory" or r.get("name") != name or r.get("ordinal", 0) <= threshold:
            continue
        correct_slot = (r.get("slot") == slot if r.get("packet") in {"set_player_inventory", "set_slot_-2"}
                        else r.get("slot") == expected_window_slot)
        if correct_slot and r.get("item_id") == item_id and r.get("amount") == 1:
            return True
    return False

def empty_refusal_seen(rows, name):
    clicks = [r["ordinal"] for r in rows if r.get("kind") == "click" and r.get("name") == name]
    return len(clicks) == 1 and any(r.get("kind") == "system_chat" and r.get("name") == name
            and r.get("ordinal", 0) > clicks[0] and "This Dolly is not carrying a chest" in r.get("content", "") for r in rows)

def client_result_seen(rows, name, slot, phase):
    if phase == "empty":
        return empty_refusal_seen(rows, name) and client_item_seen(rows, name, slot, 854, False)
    return client_item_seen(rows, name, slot, 855 if phase in CARRYING_PHASES else 854, phase != "verify")

def phase_processes(manifest):
    phases = manifest.get("phases")
    require(type(phases) is list and len(phases) == len(PHASES), "All real server phases required")
    require([p.get("phase") for p in phases] == list(PHASES), "Exact ordered phase set required")
    require(all(type(p.get("server_pid")) is int and p["server_pid"] > 0 for p in phases), "Actual process PID missing")
    require(len({p["server_pid"] for p in phases}) == len(PHASES), "Fresh process per phase required")
    require(all(type(p.get(key)) is int and p[key] == 0 for p in phases for key in ("server_exit", "client_exit")), "Normal client/server exits required")
    return {p["phase"]: p["server_pid"] for p in phases}

def read_phase_rows(root, phase, cases, process_pid):
    rows = []
    for case in cases:
        row = read(root / f"{phase}-{case}.json")
        validate_row(row, phase, case)
        require(row["pid"] == process_pid, "Native receipt PID differs from launched server")
        rows.append((case, row))
    return rows

def validate_terrain(client, name):
    terrain = [r for r in client if r.get("kind") == "terrain_loaded" and r.get("name") == name]
    require(len(terrain) == 1 and type(terrain[0].get("chunks_received")) is int and terrain[0]["chunks_received"] > 0, "Client did not acknowledge actual received terrain")
    t = terrain[0]
    positions = [r for r in client if r.get("kind") == "position_ack" and r.get("name") == name and r.get("ordinal", 0) < t.get("ordinal", 0)]
    require(bool(positions), "Terrain acknowledgement preceded actual position")
    p = positions[0]
    require(all(type(p.get(k)) in (int, float) and math.isfinite(p[k]) for k in ("x", "z")), "Initial position is invalid")
    expected = [math.floor(p["x"] / 16), math.floor(p["z"] / 16)]
    require(t.get("initial_position_chunk") == expected, "Terrain acknowledgement refers to another chunk")
    require(any(r.get("kind") == "chunk_received" and r.get("name") == name and [r.get("x"), r.get("z")] == expected and r.get("ordinal", 0) < t.get("ordinal", 0) for r in client), "Initial-position chunk was not received before acknowledgement")

def validate_persisted_images(work, phase, player_uuids):
    pins = phase.get("persisted_files")
    require(type(pins) is dict, "Persisted image map missing")
    required = {"data-storage/Slimefun/block-storage.db", "data-storage/Slimefun/profile.db"}
    required.update(f"dolly-world/playerdata/{uid}.dat" for uid in player_uuids)
    require(required <= set(pins), "Every actual database/player image must be retained")
    for rel, pin in pins.items():
        expected = Path("evidence/persisted-images") / phase["phase"] / rel
        require(not Path(rel).is_absolute() and ".." not in Path(rel).parts and pin.get("snapshot_path") == str(expected), "Unexpected persisted image path")
        retained_path = work / expected
        require(retained_path.is_file() and retained_path.stat().st_size == pin.get("size") and digest(retained_path) == pin.get("sha256"), "Quiescent persisted byte image changed: " + rel)
    return len(pins)

def qualify(work, cases, manifest, *, write_derived=True):
    root = work / "plugins/DollyConnectedProbe"
    comparisons = []
    phase_pids = []
    async_cases = []
    async_reuse_cases = []
    async_replacement_cases = []
    processes = phase_processes(manifest)
    for phase in PHASES:
        phase_rows = read_phase_rows(root, phase, cases, processes[phase])
        pids = {r.get("pid") for _, r in phase_rows}
        require(len(pids) == 1, "Each phase needs one real server process")
        phase_pids.extend(pids)
        life = read(root / f"{phase}-lifecycle.json")
        world_loaded = read(root / f"{phase}-world-loaded.json")
        client = lines(work / "evidence" / f"{phase}-client.jsonl")
        require(not any(r.get("kind") in {"error", "kick", "unexpected_end"} for r in client), "Client reported an unexpected failure")
        require(len([r for r in client if r.get("kind") == "ready"]) == 1, "One exact client controller required")
        for case, row in phase_rows:
            name = CASES[case]
            lifecycle = [r for r in life if r.get("player") == name]
            require([r.get("event") for r in lifecycle] == ["join", "quit"], "Actual login/quit pair missing")
            require(all(r.get("uuid") == row["uuid"] and r.get("phase") == phase for r in lifecycle), "Lifecycle identity mismatch")
            require(lifecycle[0].get("online") is True and lifecycle[0].get("connected") is True, "Join was not a connected player")
            loaded = [r for r in world_loaded if r.get("player") == name]
            require(len(loaded) == 1 and loaded[0].get("timeout") is False and loaded[0].get("uuid") == row["uuid"], "Real client load acknowledgement missing or timed out")
            validate_terrain(client, name)
            require(len([r for r in client if r.get("kind") == "login" and r.get("name") == name]) == 1 and len([r for r in client if r.get("kind") == "end" and r.get("name") == name]) == 1, "Client login/end pair missing")
            clicks = [r for r in client if r.get("kind") == "click" and r.get("name") == name]
            require(len(clicks) == (0 if phase == "verify" else 1), "Actual finite client click count differs")
            require(client_result_seen(client, name, row["dolly_slot"], phase), "Client did not observe the actual result/refusal")
            before, after = row["before"], row["after"]
            compare_items(row["expected_player"], after["player"], f"{phase}-{case}-player-operation", comparisons, 43)
            compare_items(before["ender"], after["ender"], f"{phase}-{case}-ender-operation", comparisons, 27)
            compare_items(before["sentinel"], after["sentinel"], f"{phase}-{case}-sentinel-operation", comparisons, 27)
            compare_items(row["expected_backpack"], row["backpack"], f"{phase}-{case}-backpack-operation", comparisons, 54)
            compare_items(after["player"], lifecycle[-1]["inventory"], f"{phase}-{case}-quit-player", comparisons, 43)
            compare_items(after["ender"], lifecycle[-1]["ender"], f"{phase}-{case}-quit-ender", comparisons, 27)
            half_count = 2 if case == "double" else 1
            if phase != "seed":
                passive = row["passive_" + phase]
                for label, size in (("player", 43), ("ender", 27), ("sentinel", 27)):
                    compare_items(passive["expected"][label], passive["actual"][label], f"{phase}-{case}-passive-{label}", comparisons, size)
                require(passive["expected"]["world"] == passive["actual"]["world"], "Whole bounded world restart differs")
                compare_halves(passive["expected"]["source_halves"], passive["actual"]["source_halves"], f"{phase}-{case}-passive-source", comparisons, half_count)
                compare_halves(passive["expected"]["target_halves"], passive["actual"]["target_halves"], f"{phase}-{case}-passive-target", comparisons, half_count)
                if phase not in CARRYING_PHASES:
                    destination = "target_halves" if phase in {"place", "empty"} else "source_halves"
                    compare_halves(row["source_halves"], after[destination], f"{phase}-{case}-placed-original-halves", comparisons, half_count)
                seed = read(root / f"seed-{case}.json")
                require(row["backpack_uuid"] == seed["backpack_uuid"] and row["uuid"] == seed["uuid"], "Storage/player identity changed across restart")
            if phase == "place" and row["event"]["pending_at_monitor"] is True and row["complete_tick"] > row["event"]["tick_before"]:
                async_cases.append(case)
            if phase == "reuse" and row["event"]["pending_at_monitor"] is True and row["complete_tick"] > row["event"]["tick_before"]:
                async_reuse_cases.append(case)
            if phase == "replace" and row["event"]["pending_at_monitor"] is True and row["complete_tick"] > row["event"]["tick_before"]:
                async_replacement_cases.append(case)
    require(len(phase_pids) == len(PHASES) and len(set(phase_pids)) == len(PHASES), "Six fresh native server processes required")
    retained = 0
    player_uuids = [read(root / f"seed-{case}.json")["uuid"] for case in cases]
    for phase in manifest["phases"]:
        retained += validate_persisted_images(work, phase, player_uuids)
    comparison_path = work / "evidence/typed-native-comparisons.json"
    comparison_text = json.dumps(comparisons, indent=2) + "\n"
    if write_derived:
        comparison_path.write_text(comparison_text)
    else:
        require(comparison_path.read_text() == comparison_text, "Derived typed report differs from raw native receipts")
    return {"normal_connected_lifecycle_pass": True, "case_count": len(cases), "fresh_processes": phase_pids,
            "typed_items_compared": len(comparisons), "observed_async_placement_cases": async_cases,
            "observed_async_bound_reuse_cases": async_reuse_cases, "observed_async_replacement_cases": async_replacement_cases,
            "empty_refusal_cases": list(cases), "quiescent_persisted_byte_images_verified": retained,
            "causal_read_barrier_cases": [phase + "-" + case for phase in ASYNC_PHASES for case in cases],
            "asynchronous_placement_gate_pass": set(async_cases) == set(async_reuse_cases) == set(async_replacement_cases) == set(cases),
            "crash_or_failure_atomicity_claim": False, "supplemental_fixture_persistence_calls": False}

def proxy_args():
    value = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
    if not value:
        return []
    p = urlparse(value)
    if p.scheme != "http" or not p.hostname or not p.port or p.username or p.password:
        return []
    args = [f"-Dhttps.proxyHost={p.hostname}", f"-Dhttps.proxyPort={p.port}", f"-Dhttp.proxyHost={p.hostname}", f"-Dhttp.proxyPort={p.port}", "-Dhttp.nonProxyHosts=localhost|127.*|[::1]"]
    if Path("/etc/ssl/certs/java/cacerts").is_file():
        args.append("-Djavax.net.ssl.trustStore=/etc/ssl/certs/java/cacerts")
    return args

def log_check(path):
    text = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", path.read_text(errors="replace"))
    pattern = (r"Task #\d+ for (?:Slimefun|FluffyMachines|DollyConnectedProbe) .* generated an exception|"
               r"Error occurred while enabling|Could not load plugin|Failed to load plugin|NoClassDefFoundError|"
               r"NoSuchMethodError|AbstractMethodError|IncompatibleClassChangeError|ExceptionInInitializerError|"
               r"UnsupportedClassVersionError|ClassNotFoundException|Exception thrown while executing write task|"
               r"An Exception occurred while saving a backpack|Could not stage backpack|shutdown is not clean|"
               r"A error occurred in database thread|Dolly fixture failed|Could not store a Dolly chest|Could not place a Dolly chest|"
               r"(?:ERROR|SEVERE)\]:\s*\[(?:Slimefun|FluffyMachines|DollyConnectedProbe)\]")
    return [line for line in text.splitlines() if re.search(pattern, line)]

def send(process, message):
    require(process.poll() is None and process.stdin is not None, "Native process not writable")
    process.stdin.write(message + "\n"); process.stdin.flush()

def wait(predicate, processes, work, label, timeout=180):
    until = time.monotonic() + timeout
    while time.monotonic() < until:
        require(not (work / "plugins/DollyConnectedProbe/failure.txt").exists(), "Fixture failure while waiting for " + label)
        require(all(p.poll() is None for p in processes), "Native process ended before " + label)
        require(shutil.disk_usage(work).free >= RESERVE, "One-GiB disk reserve reached; preserve incomplete evidence")
        value = predicate()
        if value:
            return value
        time.sleep(0.1)
    raise RuntimeError("Timed out waiting for " + label)

def cycle(args, work, phase, cases, port):
    root = work / "plugins/DollyConnectedProbe"; evidence = work / "evidence"
    server_log = evidence / f"{phase}.log"; client_log = evidence / f"{phase}-client.log"; wire = evidence / f"{phase}-client.jsonl"
    with server_log.open("w") as output, client_log.open("w") as client_output:
        server = subprocess.Popen([str(args.java_home / "bin/java"), *proxy_args(), "-Xms384M", "-Xmx1280M", f"-Ddolly.phase={phase}", "-jar", "server.jar", "--nogui"], cwd=work, stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT, text=True)
        client = None
        try:
            print(f"[{phase}] Starting one native Paper process", flush=True)
            wait(lambda: "Done (" in server_log.read_text(errors="replace") and f"DOLLY_CONNECTED_PROBE_READY {phase}" in server_log.read_text(errors="replace"), [server], work, "native startup")
            client = subprocess.Popen(["node", str(HERE / "clients.js"), str(port), "1.21.11", str(args.client_dir), str(wire)], stdin=subprocess.PIPE, stdout=client_output, stderr=subprocess.STDOUT, text=True)
            wait(lambda: any(r.get("kind") == "ready" for r in lines(wire)), [server, client], work, "wire readiness")
            for case in cases:
                name = CASES[case]
                send(client, json.dumps({"action": "connect", "name": name}))
                wait(lambda: ready_json(root / f"{phase}-joined-{name}.json"), [server, client], work, name + " real join/profile")
                prior_position = len([r for r in lines(wire) if r.get("kind") == "position_ack" and r.get("name") == name])
                send(server, "dollyprobe " + case)
                if phase != "verify":
                    command = wait(lambda: ready_json(root / f"{phase}-ready-{case}.json"), [server, client], work, case + " prepared")
                    wait(lambda: len([r for r in lines(wire) if r.get("kind") == "position_ack" and r.get("name") == name]) > prior_position, [server, client], work, case + " actual teleport acknowledgement")
                    wait(lambda: any(r.get("kind") == "chunk_received" and r.get("name") == name and r.get("x") == command["location"][0] // 16 and r.get("z") == command["location"][2] // 16 for r in lines(wire)), [server, client], work, name + " actual clicked chunk receipt")
                    send(client, json.dumps({"action": "click", "name": name, "hand": command["hand"], "location": command["location"], "direction": command["direction"], "cursor": command["cursor"], "sequence": 1}))
                report = wait(lambda: ready_json(root / f"{phase}-{case}.json"), [server, client], work, case + " native result")
                wait(lambda: client_result_seen(lines(wire), name, report["dolly_slot"], phase), [server, client], work, case + " client result/refusal", timeout=20)
                print(f"[{phase}] {case}: native checks={report.get('passed')}", flush=True)
                send(client, json.dumps({"action": "close", "name": name}))
                wait(lambda: any(r.get("event") == "quit" and r.get("player") == name for r in (ready_json(root / f"{phase}-lifecycle.json") or [])) and any(r.get("kind") == "end" and r.get("name") == name for r in lines(wire)), [server, client], work, name + " real quit")
            send(client, '{"action":"stop"}')
            require(client.wait(timeout=15) == 0, "Client did not exit cleanly")
            send(server, "stop"); require(server.wait(timeout=60) == 0, "Native server did not stop cleanly")
        finally:
            if client is not None and client.poll() is None:
                try:
                    send(client, '{"action":"stop"}'); client.wait(timeout=10)
                except Exception:
                    client.terminate(); client.wait(timeout=10)
            if server.poll() is None:
                try:
                    send(server, "stop"); server.wait(timeout=60)
                except Exception:
                    server.terminate(); server.wait(timeout=10)
    require(not log_check(server_log), "Native plugin/storage/fixture error; retained full log")
    require(client is not None and server.returncode == client.returncode == 0, "Every native process must exit zero")
    # Preserve exact files after the server's own quit/save/drain. No helper save is added.
    persisted = {}
    paths = [path for path in sorted(work.rglob("*")) if path.is_file() and (path.suffix in {".db", ".dat", ".dat_old"} or "-wal" in path.name) and not any(part in {"cache", "libraries", "versions", "evidence"} for part in path.relative_to(work).parts)]
    for path in paths:
        relative = path.relative_to(work)
        retained = evidence / "persisted-images" / phase / relative
        retained.parent.mkdir(parents=True, exist_ok=True)
        require(not retained.exists(), "Earlier persisted image must never be replaced")
        pin = {"size": path.stat().st_size, "sha256": digest(path), "snapshot_path": str(retained.relative_to(work))}
        shutil.copy2(path, retained)
        require(digest(retained) == pin["sha256"], "Quiescent persisted image copy differs")
        persisted[str(relative)] = pin
    (evidence / f"{phase}-persisted-files.json").write_text(json.dumps(persisted, indent=2) + "\n")
    print(f"[{phase}] Real clients quit and native server stopped normally", flush=True)
    return {"phase": phase, "server_pid": server.pid, "server_exit": server.returncode, "client_exit": client.returncode,
            "log": str(server_log), "log_sha256": digest(server_log), "client_log_sha256": digest(client_log), "wire_sha256": digest(wire), "persisted_files": persisted}

def link_verified(source, target, ledger):
    require(source.is_file() and not source.is_symlink() and not target.exists(), "Immutable link input required")
    target.parent.mkdir(parents=True, exist_ok=True); before = digest(source); os.link(source, target)
    require(digest(target) == before, "Linked immutable input hash changed")
    ledger.append({"source": str(source), "target": str(target), "size": source.stat().st_size, "sha256": before})

def prepare(args, work, cases, port):
    require(not work.exists() and work.parent.is_dir(), "Fresh disposable directory required")
    require(shutil.disk_usage(work.parent).free >= RESERVE + 48 * 1024 ** 2, "Insufficient new-world headroom above one-GiB reserve")
    inputs = {}
    pins = {**PINS, "addon": args.expected_addon_sha256}
    require(re.fullmatch(r"[0-9a-f]{64}", pins["addon"]) is not None, "Exact candidate SHA256 is required")
    for name, expected in pins.items():
        source = getattr(args, name).resolve(); require(digest(source) == expected, "Exact reviewed " + name + " pin required")
        inputs[name] = {"path": str(source), "size": source.stat().st_size, "sha256": expected}
    require(digest(args.runtime_template / "server.jar") == PINS["paper"], "Runtime template differs")
    for name in ("package.json", "package-lock.json"):
        require(digest(args.client_dir / name) == digest(args.lock_source / name), "Client package definition differs from reviewed core lock")
    work.mkdir(); (work / "evidence").mkdir(); (work / "plugins").mkdir()
    ledger = []
    link_verified(args.paper, work / "server.jar", ledger); link_verified(args.core, work / "plugins/Slimefun-Legacy.jar", ledger); link_verified(args.addon, work / "plugins/FluffyMachines.jar", ledger)
    for directory in ("cache", "libraries", "versions"):
        for source in sorted((args.runtime_template / directory).rglob("*")):
            if source.is_file():
                link_verified(source, work / directory / source.relative_to(args.runtime_template / directory), ledger)
    # Only the immutable mapped Paper JAR is shared; no mutable remapper index/config or world state is reused.
    mapped = args.runtime_template / "plugins/.paper-remapped/remap-classpath"
    if mapped.is_dir():
        for source in sorted(mapped.glob("*.jar")):
            link_verified(source, work / "plugins/.paper-remapped/remap-classpath" / source.name, ledger)
    (work / "evidence/immutable-input-links.json").write_text(json.dumps(ledger, indent=2) + "\n")
    (work / "eula.txt").write_text("eula=true\n")
    (work / "server.properties").write_text(f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nenforce-secure-profile=false\nwhite-list=true\n"
        "level-name=dolly-world\nlevel-type=minecraft:flat\ngenerate-structures=false\n"
        'generator-settings={"biome":"minecraft:plains","layers":[{"block":"minecraft:bedrock","height":1},{"block":"minecraft:dirt","height":2},{"block":"minecraft:grass_block","height":1}],"features":false,"lakes":false}\n'
        "spawn-protection=0\nview-distance=2\nsimulation-distance=2\nmax-players=3\nspawn-animals=false\nspawn-monsters=false\nallow-nether=false\npause-when-empty-seconds=-1\nenable-rcon=false\nenable-query=false\n")
    (work / "bukkit.yml").write_text("settings:\n  allow-end: false\n")
    (work / "whitelist.json").write_text(json.dumps([{"name": CASES[c], "uuid": str(uuid.UUID(bytes=hashlib.md5(("OfflinePlayer:" + CASES[c]).encode()).digest(), version=3))} for c in cases]))
    core_config = work / "plugins/Slimefun"; core_config.mkdir()
    with zipfile.ZipFile(args.core) as jar:
        for filename in ("profile-storage.yml", "block-storage.yml"):
            config = jar.read(filename).decode(); config, count = re.subn(r"(?m)^storageType:\s*[^\r\n]+$", "storageType: SQLITE", config)
            require(count == 1, "Known native storage configuration required")
            if filename == "block-storage.yml":
                config, count = re.subn(r"(?m)^dataLoadMode:\s*[^\r\n]+$", "dataLoadMode: LOAD_WITH_CHUNK", config); require(count == 1, "Known native chunk mode required")
            (core_config / filename).write_text(config)
    (core_config / "config.yml").write_text("options:\n  auto-update: false\nresearches:\n  enable-researching: false\nstability:\n  item-doctor:\n    enabled: false\n    repair-player-on-join: false\n    repair-opened-inventories: false\n    repair-chunks-on-load: false\n    repair-picked-up-items: false\n    live-identity-monitor:\n      enabled: false\n")
    (work / "plugins/FluffyMachines").mkdir(); (work / "plugins/FluffyMachines/config.yml").write_text("options:\n  auto-update: false\n")
    (work / "plugins/bStats").mkdir(); (work / "plugins/bStats/config.yml").write_text("enabled: false\nlogFailedRequests: false\nlogSentData: false\nlogResponseStatusText: false\n")
    classes = work / "evidence/probe-classes"; classes.mkdir()
    cp = [args.core, args.addon, *sorted((work / "libraries").rglob("*.jar")), *sorted((work / "versions").rglob("*.jar"))]
    compiled = subprocess.run([str(args.java_home / "bin/javac"), "--release", "21", "-encoding", "UTF-8", "-cp", ":".join(map(str, cp)), "-d", str(classes), str(HERE / "src/audit/DollyConnectedProbe.java")], text=True, capture_output=True)
    (work / "evidence/compile.log").write_text(compiled.stdout + compiled.stderr); require(compiled.returncode == 0, "Helper compilation failed")
    shutil.copy2(HERE / "plugin.yml", classes / "plugin.yml")
    helper = work / "plugins/DollyConnectedProbe.jar"
    with zipfile.ZipFile(helper, "w", zipfile.ZIP_DEFLATED) as z:
        for source in sorted(classes.rglob("*")):
            if source.is_file():
                z.write(source, source.relative_to(classes).as_posix())
    return inputs, ledger, {"path": str(helper), "sha256": digest(helper), "size": helper.stat().st_size}

def main():
    ap = argparse.ArgumentParser(description=__doc__)
    for name in ("paper", "core", "addon", "java-home", "runtime-template", "client-dir", "lock-source", "work-dir"):
        ap.add_argument("--" + name, type=Path, required=True)
    ap.add_argument("--expected-addon-sha256", required=True)
    ap.add_argument("--cases", default="single,double,offhand")
    args = ap.parse_args(); cases = args.cases.split(","); require(len(set(cases)) == len(cases) and set(cases) <= set(CASES) and cases, "Known distinct bounded cases required")
    work = args.work_dir.resolve()
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0)); port = s.getsockname()[1]
    manifest = {"schema": 1, "result": "INCOMPLETE", "cases": cases, "phases": [], "scope": "Real loopback Paper132 player interactions and orderly restart only; no hard-crash/failure-atomicity/Folia claim"}
    try:
        inputs, ledger, helper = prepare(args, work, cases, port)
        manifest.update(inputs=inputs, helper=helper, source_files={str(p.relative_to(HERE)): {"size": p.stat().st_size, "sha256": digest(p)} for p in [HERE / "run_probe.py", HERE / "clients.js", HERE / "compare_native_nbt.py", HERE / "plugin.yml", HERE / "src/audit/DollyConnectedProbe.java"]}, client_lock={name: digest(args.client_dir / name) for name in ("package.json", "package-lock.json")})
        for phase in PHASES:
            manifest["phases"].append(cycle(args, work, phase, cases, port))
            (work / "evidence/manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
        manifest["qualification"] = qualify(work, cases, manifest)
        require(all(digest(Path(r["source"])) == digest(Path(r["target"])) == r["sha256"] for r in ledger), "Immutable input/template bytes changed")
        require(digest(Path(helper["path"])) == helper["sha256"], "Native helper binary changed")
        manifest["immutable_input_bytes_retained"] = True
        manifest["proof_files"] = {str(p.relative_to(work)): {"size": p.stat().st_size, "sha256": digest(p)} for folder in (work / "plugins/DollyConnectedProbe", work / "evidence") for p in sorted(folder.rglob("*")) if p.is_file() and p.name != "manifest.json"}
        manifest["result"] = "PASS" if manifest["qualification"]["asynchronous_placement_gate_pass"] else "PASS_NORMAL_ASYNC_PENDING"
        print(json.dumps({"result": manifest["result"], **manifest["qualification"]}), flush=True)
        return 0
    except Exception as failure:
        manifest["failure"] = str(failure)
        raise
    finally:
        if (work / "evidence").is_dir():
            (work / "evidence/manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")

if __name__ == "__main__":
    raise SystemExit(main())
