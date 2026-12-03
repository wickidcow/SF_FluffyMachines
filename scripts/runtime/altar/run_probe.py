#!/usr/bin/env python3
"""Run real Auto Ancient Altar / SoulJars output admission witnesses in a disposable Paper directory.

Supplied production JARs remain unchanged. A diagnostic-only dependency order enables
the actual SoulJars branch; eight real ticker cases and passive fresh-JVM
verification distinguish a blocked-output loss from accepted/refused controls.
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
import zipfile


SCENARIOS = {"jar-incompatible-partial", "jar-full", "jar-empty", "jar-insufficient-127", "jar-compatible-partial", "ordinary-incompatible-partial", "ordinary-empty", "jar-invalid-recipe"}
SEED_ASSERTIONS = {"energy_budget", "menu_transaction", "input_quantity", "output_quantity", "unrelated_inventory", "world_state", "authoritative_menu", "persistent_settings", "recipe_templates", "owner_thread"}
RESTART_ASSERTIONS = {"fresh_jvm", "stored_state", "world_state", "inventory_layout", "native_inventory"}
NEGATIVE_CONTROLS = {"jar-incompatible-partial"}
NEGATIVE_ASSERTIONS = {"energy_budget", "menu_transaction", "input_quantity"}
INPUT_SLOTS = {19, 20, 21, 28, 29, 30, 37, 38, 39}

def expected_cases(mode):
    if mode not in {"baseline", "fixed"}:
        raise ValueError("Unknown altar expectation")
    return set(SCENARIOS)

def expected_restart_cases(mode):
    return {"restart-" + name for name in expected_cases(mode)}

def valid_environment(env):
    return (isinstance(env, dict)
            and isinstance(env.get("load_at_probe_enable"), dict)
            and set(env["load_at_probe_enable"]) == {"SoulJars", "FluffyMachines", "Slimefun"}
            and env["load_at_probe_enable"].get("SoulJars") is True
            and env["load_at_probe_enable"].get("FluffyMachines") is False
            and env["load_at_probe_enable"].get("Slimefun") is True
            and env.get("FluffyMachines_enable_seen_after_probe") is True
            and env.get("production_souljars_flag") is True
            and env.get("registered_altar_class") == "io.ncbpfluffybear.fluffymachines.machines.AutoAncientAltar"
            and env.get("registered_ticker_synchronized") is False
            and env.get("filled_jar_id") == "FILLED_ZOMBIE_SOUL_JAR"
            and env.get("spawner_recipe_id") == "ZOMBIE_BROKEN_SPAWNER"
            and env.get("ordinary_recipe_id") == "SOUL_JAR"
            and isinstance(env.get("souljars_version"), str)
            and isinstance(env.get("fluffy_version"), str)
            and isinstance(env.get("core_version"), str))

def validate_reports(seed, restart, mode, plugin_failures):
    seed_rows = seed.get("cases", []) if isinstance(seed, dict) else []
    restart_rows = restart.get("cases", []) if isinstance(restart, dict) else []
    valid_rows = isinstance(seed_rows, list) and isinstance(restart_rows, list)
    if not valid_rows or not all(isinstance(row, dict) for row in [*seed_rows, *restart_rows]):
        return {"accepted": False, "complete_case_sets": False, "assertions_consistent": False, "failed_cases": []}
    cases = {row.get("name"): row for row in seed_rows}
    reread = {row.get("name"): row for row in restart_rows}
    complete = (set(cases) == expected_cases(mode) and len(cases) == len(seed_rows)
                and set(reread) == expected_restart_cases(mode) and len(reread) == len(restart_rows))
    def valid_row(row, ids):
        assertions = row.get("assertions", [])
        if not isinstance(assertions, list) or not all(isinstance(a, dict) for a in assertions):
            return False
        names = [a.get("id") for a in assertions]
        return (set(names) == ids and len(names) == len(ids)
                and all(type(a.get("passed")) is bool for a in assertions)
                and type(row.get("passed")) is bool
                and row["passed"] == all(a["passed"] for a in assertions))
    consistent = (all(valid_row(row, SEED_ASSERTIONS) for row in seed_rows)
                  and all(valid_row(row, RESTART_ASSERTIONS) for row in restart_rows))
    failures = {name for name, row in cases.items() if row.get("passed") is not True}
    restart_failures = {name for name, row in reread.items() if row.get("passed") is not True}
    required_failures = NEGATIVE_CONTROLS if mode == "baseline" else set()
    exact = True
    for name, row in cases.items():
        if not valid_row(row, SEED_ASSERTIONS):
            exact = False
            continue
        observed = {a["id"] for a in row["assertions"] if not a["passed"]}
        required = NEGATIVE_ASSERTIONS if mode == "baseline" and name in NEGATIVE_CONTROLS else set()
        exact = exact and observed == required
    runtime_ok = (isinstance(seed, dict) and isinstance(restart, dict)
                  and not seed.get("fatal") and not restart.get("fatal") and not plugin_failures
                  and type(seed.get("pid")) is int and type(restart.get("pid")) is int
                  and seed["pid"] > 0 and restart["pid"] > 0 and seed["pid"] != restart["pid"]
                  and seed.get("phase") == "run" and restart.get("phase") == "read"
                  and seed.get("passed") is (mode == "fixed") and restart.get("passed") is True
                  and valid_environment(seed.get("environment")) and valid_environment(restart.get("environment"))
                  and seed.get("environment") == restart.get("environment"))
    return {"accepted": bool(complete and consistent and runtime_ok and exact
                             and failures == required_failures and not restart_failures),
            "complete_case_sets": complete, "assertions_consistent": consistent,
            "exact_failure_assertions": exact, "load_order_and_runtime_valid": runtime_ok,
            "failed_cases": sorted(failures), "failed_restart_cases": sorted(restart_failures)}

def compare_streams(expected, actual, name, output, allowed_differences=frozenset()):
    from compare_native_nbt import compare
    if not isinstance(expected, list) or not isinstance(actual, list) or len(expected) != 81 or len(actual) != 81:
        raise RuntimeError("Complete 54+27 native slot streams required")
    differences = set()
    for slot, (before, after) in enumerate(zip(expected, actual)):
        if not isinstance(before, str) or not isinstance(after, str):
            raise RuntimeError("Native item encoding must be a string")
        if not before and not after:
            continue
        if not before or not after:
            equal = False
            comparison = {"typed_tree_equal_ignoring_compound_order_only": False, "presence_changed": True}
        else:
            comparison = compare(before, after)
            equal = comparison["typed_tree_equal_ignoring_compound_order_only"]
        output.append({"name": name, "slot": slot, **comparison})
        if not equal:
            differences.add(slot)
    if differences != set(allowed_differences):
        raise RuntimeError(f"{name}: native item mismatch set {sorted(differences)} differs from {sorted(allowed_differences)}")
    return sorted(differences)

def verify_native_receipts(work, transfer, mode):
    root = work / "plugins/FluffyAltarProbe"
    streams = json.loads((root / "restart-encodings.json").read_text())
    if not isinstance(streams, list) or len(streams) != len(SCENARIOS) or {r.get("name") for r in streams} != SCENARIOS:
        raise RuntimeError("Incomplete or duplicate passive restart streams")
    fixtures = json.loads((root / "fixtures.json").read_text())
    if not isinstance(fixtures, list) or len(fixtures) != len(SCENARIOS) or {r.get("name") for r in fixtures} != SCENARIOS:
        raise RuntimeError("Incomplete or duplicate seed fixtures")
    by_name = {r["name"]: r for r in fixtures}
    passive = []
    for row in streams:
        if row["seed"] != by_name[row["name"]]["menu"]:
            raise RuntimeError("Restart stream is not bound to the persisted seed fixture")
        compare_streams(row["seed"], row["restart"], row["name"], passive)
    immediate = []
    negative_observations = {}
    for row in transfer["cases"]:
        name, observed = row["name"], row["observation"]
        if observed["menu_after"] != by_name[name]["menu"]:
            raise RuntimeError("Persisted afterimage is not bound to the actual observed transaction")
        bad_baseline = mode == "baseline" and name in NEGATIVE_CONTROLS
        differences = compare_streams(observed["menu_expected"], observed["menu_after"], name, immediate,
                                      INPUT_SLOTS if bad_baseline else frozenset())
        if bad_baseline:
            compare_streams(observed["loss_oracle_menu"], observed["menu_after"], name + "-exact-loss-shape", immediate)
            if not (observed["initial_energy"] == 128 and observed["actual_energy_after"] == 0
                    and observed["expected_energy_after"] == 128 and observed["output_fits_before"] is False
                    and observed["input_before_counts"] == [2] * 9 and observed["input_after_counts"] == [1] * 9
                    and observed["matching_outputs_before"] == observed["matching_outputs_after"] == 0):
                raise RuntimeError("Baseline loss amounts or exact refusal premise differ")
            negative_observations[name] = {"lost_ingredients": 9, "lost_energy": 128, "outputs_produced": 0,
                                           "changed_slots": differences}
    (work / "evidence/typed-native-restart-comparisons.json").write_text(json.dumps(passive, indent=2) + "\n")
    (work / "evidence/typed-native-operation-comparisons.json").write_text(json.dumps(immediate, indent=2) + "\n")
    return {"native_restart_typed_item_parity": True, "native_operation_oracle_parity": True,
            "native_passive_items_checked": len(passive), "native_operation_items_checked": len(immediate),
            "baseline_loss_observations": negative_observations}


def inspect_log(path: Path) -> dict:
    """Classify concrete plugin failures separately from retained host/network diagnostics."""
    clean = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", path.read_text(encoding="utf-8", errors="replace"))
    lines = clean.splitlines()
    failures = []
    diagnostics = []
    for index, line in enumerate(lines):
        task = re.search(r"Task #\d+ for (?:FluffyMachines|Slimefun|SoulJars|FluffyAltarProbe) v.* generated an exception", line)
        if task:
            context = "\n".join(lines[index:index + 28])
            failures.append({"kind": "scheduled-task", "line": line.strip(),
                             "trace": context})
        elif re.search(r"(?:Error occurred while enabling|Could not load plugin|Failed to load plugin|"
                       r"NoClassDefFoundError|NoSuchMethodError|AbstractMethodError|IncompatibleClassChangeError|"
                       r"ExceptionInInitializerError|UnsupportedClassVersionError|ClassNotFoundException|"
                       r"Exception thrown while executing write task|An Exception occurred while saving a backpack|"
                       r"Could not stage backpack|shutdown is not clean|A error occurred in database thread|"
                       r"Exception while trying to .*energy-charge)", line) or re.search(
                           r"(?:ERROR|SEVERE)\]:\s*\[(?:Slimefun|FluffyMachines|SoulJars|FluffyAltarProbe|SF-[^\]]+)\]", line):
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
    result_path = work / "plugins" / "FluffyAltarProbe" / f"{action}-result.json" if action else None
    if result_path and result_path.exists():
        raise RuntimeError(f"Refusing stale phase evidence: {result_path}")
    metrics_config = work / "plugins" / "bStats" / "config.yml"
    if not metrics_config.is_file() or not re.search(r"(?m)^enabled:\s*false\s*$", metrics_config.read_text(encoding="utf-8")):
        raise RuntimeError("Disposable native runs require bStats telemetry disabled before every server boot")
    command = [str(java), *java_proxy_arguments(), "-Xms512M", "-Xmx1536M", "-jar", "server.jar", "--nogui"]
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
                process.stdin.write(f"fluffyaltarprobe {action}\n")
                process.stdin.flush()
                deadline = time.monotonic() + timeout
                diagnostic_at = time.monotonic() + min(90, timeout / 2)
                diagnosed = False
                while process.poll() is None and time.monotonic() < deadline:
                    if result_path and result_path.is_file():
                        break
                    if "Command exception: /fluffyaltarprobe" in log_path.read_text(encoding="utf-8", errors="replace"):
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
    evidence = {"label": label, "log": str(log_path), "log_sha256": digest(log_path), "exit_code": 0}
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
                 "paper": work / "server.jar", "souljars": work / "plugins" / "SoulJars.jar"}
    if set(supplied) != set(installed):
        raise RuntimeError("Every production input identity is required")
    manifest["binary_identity_retained"] = all(
        digest(Path(row["path"])) == row["sha256"] and digest(installed[name]) == row["sha256"]
        for name, row in supplied.items())
    proof_files = [
        work / "plugins/FluffyAltarProbe" / name
        for name in ("fixtures.json", "restart-encodings.json", "run-result.json", "read-result.json")
    ] + [work / "evidence" / name for name in
         ("typed-native-restart-comparisons.json", "typed-native-operation-comparisons.json")]
    manifest["proof_files"] = {
        str(path.relative_to(work)): {"size": path.stat().st_size, "sha256": digest(path)}
        for path in proof_files
    }
    manifest["result"] = "PASS" if accepted and manifest["binary_identity_retained"] else "FAIL"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--paper", required=True, type=Path)
    parser.add_argument("--core", required=True, type=Path)
    parser.add_argument("--addon", required=True, type=Path)
    parser.add_argument("--souljars", required=True, type=Path)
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
    supplied = {name: jar_input(getattr(args, name).resolve()) for name in ("paper", "core", "addon", "souljars")}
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
    (work / "plugins").mkdir()
    metrics_config = work / "plugins" / "bStats" / "config.yml"
    metrics_config.parent.mkdir()
    metrics_config.write_text(
        "enabled: false\nlogFailedRequests: false\nlogSentData: false\nlogResponseStatusText: false\n", encoding="utf-8")
    shutil.copy2(supplied["paper"]["path"], work / "server.jar")
    manifest = {"schema": 1, "expected_mode": args.expect, "inputs": supplied,
                "java_version": subprocess.check_output([str(java), "-version"], stderr=subprocess.STDOUT, text=True),
                "scope": "Actual registered Auto Ancient Altar ticker and maintained SoulJars recipes under explicit diagnostic-only dependency ordering; entire native menu/chest, energy, world and fresh-JVM persistence. No production descriptor/flag replacement, natural-order, connected-player or Folia claim",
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
    shutil.copy2(supplied["souljars"]["path"], work / "plugins" / "SoulJars.jar")
    manifest["production_descriptors"] = {}
    for name in ("core", "addon", "souljars"):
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
    source = source_root / "src" / "audit" / "AltarOutputProbe.java"
    manifest["probe_sources"] = {
        relative: digest(source_root / relative)
        for relative in ("run_probe.py", "compare_native_nbt.py", "plugin.yml", "src/audit/AltarOutputProbe.java")}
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
    helper = work / "plugins" / "FluffyAltarProbe.jar"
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
    manifest["phases"].append(server_cycle(work, java, "restart", "read", args.timeout))
    transfer = manifest["phases"][-2]["result"]
    restart = manifest["phases"][-1]["result"]
    plugin_failures = [issue for phase in manifest["phases"] for issue in phase["log_checks"]["plugin_failures"]]
    validation = validate_reports(transfer, restart, args.expect, plugin_failures)
    accepted = validation["accepted"]
    failures = set(validation["failed_cases"])
    case_set_ok = validation["complete_case_sets"]
    log_ok = not plugin_failures
    if args.expect == "baseline":
        manifest["baseline_reproduced"] = sorted(NEGATIVE_CONTROLS & failures)
    manifest.update(verify_native_receipts(work, transfer, args.expect))
    manifest["validation"] = validation
    manifest["observed_failed_cases"] = sorted(failures)
    manifest["observed_failed_restart_cases"] = sorted(row["name"] for row in restart["cases"] if row.get("passed") is not True)
    manifest["expected_case_set_present"] = case_set_ok
    manifest["plugin_log_gate_passed"] = log_ok
    finalize_evidence(manifest, work, supplied, accepted)
    (work / "evidence" / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"result": manifest["result"], "mode": args.expect,
                      "failed_cases": sorted(failures), "evidence": str(work / 'evidence/manifest.json')}, indent=2))
    return 0 if manifest["result"] == "PASS" else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, ValueError, zipfile.BadZipFile) as failure:
        print(f"Native altar probe failed: {failure}", file=sys.stderr)
        sys.exit(2)
