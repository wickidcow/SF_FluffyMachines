#!/usr/bin/env python3
"""Run real FluffyMachines energy budget witnesses in a new disposable Paper directory.

Supplied JARs are never rebuilt or rewritten. The probe invokes actual registered
sprinkler, charging-bench, table-saw and crafting-table tickers. A baseline run must reproduce five specific
failures while five positive controls and ten restart controls pass. A fixed run
must pass all original cases, four invalid-tier controls, four high-tier startup
controls, fourteen crafting-budget cases, their persistence checks and two actual
high-tier refills after restart. Crafting-baseline mode separately requires six
actual unpaid-recipe witnesses while every other control and restart passes.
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


NEGATIVE_CONTROLS = {"sprinkler-2-crops-16j", "sprinkler-3-crops-16j", "sprinkler-3-crops-32j", "bench-low-after-high", "bench-high-after-low"}
EXPECTED_CASES = {f"sprinkler-{crops}-crops-{energy}j" for crops in (2,3) for energy in (15,16,32)} | {"bench-high-funded", "bench-low-after-high", "bench-low-funded", "bench-high-after-low"}
ORDINARY_CONTROLS = EXPECTED_CASES - NEGATIVE_CONTROLS
REFUSAL_CONTROLS = {"bench-tier-missing", "bench-tier-malformed", "bench-tier-negative", "bench-tier-above-max"}
STARTUP_CONTROLS = {f"bench-startup-tier-{tier}-{energy}j" for tier in (12, 100) for energy in (0, 128)}
RESTART_REFILL_CONTROLS = {f"restart-refill-bench-startup-tier-{tier}-0j" for tier in (12, 100)}
CRAFTING_CONTROLS = {f"{kind}-{mode}" for kind in ("saw", "crafting")
                     for mode in ("insufficient", "exact", "repeat-one-budget", "repeat-two-budgets",
                                  "blocked", "disabled", "invalid")}
CRAFTING_NEGATIVE_CONTROLS = {f"{kind}-{mode}" for kind in ("saw", "crafting")
                              for mode in ("exact", "repeat-one-budget", "repeat-two-budgets")}
REGISTERED_TICKER_FLAGS = {"WATER_SPRINKLER": True, "ADVANCED_CHARGING_BENCH": False,
                           "AUTO_TABLE_SAW": False, "AUTO_CRAFTING_TABLE": False}



def expected_cases(mode: str) -> set[str]:
    if mode not in {"baseline", "crafting-baseline", "fixed"}:
        raise ValueError("Unknown energy witness expectation")
    return EXPECTED_CASES | (REFUSAL_CONTROLS | STARTUP_CONTROLS | CRAFTING_CONTROLS if mode != "baseline" else set())


def expected_restart_cases(mode: str) -> set[str]:
    return {"restart-" + name for name in expected_cases(mode)} | (RESTART_REFILL_CONTROLS if mode != "baseline" else set())



def unpaid_recipe_witnesses(cases: dict) -> bool:
    """Require actual recipe output and unchanged energy at every diagnostic tick."""
    for name in CRAFTING_NEGATIVE_CONTROLS:
        kind, mode = name.split("-", 1)
        initial = 256 if mode == "repeat-two-budgets" else 128
        ticks = {"exact": 1, "repeat-one-budget": 2, "repeat-two-budgets": 3}[mode]
        produced = 8 if kind == "saw" else 4
        observation = cases.get(name, {}).get("observation", {})
        steps = observation.get("steps", [])
        if (observation.get("initial_energy") != initial or observation.get("energy_after") != initial
                or observation.get("machine") != ("AUTO_TABLE_SAW" if kind == "saw" else "AUTO_CRAFTING_TABLE")
                or observation.get("mode") != mode or len(steps) != ticks):
            return False
        for index, step in enumerate(steps, start=1):
            expected = {"tick": index, "energy": initial, "input_amount": 6 - index, "planks": produced * index}
            if any(type(step.get(key)) is not int or step[key] != value for key, value in expected.items()):
                return False
    return True


def invalid_tier_witnesses(cases: dict, restarted: dict) -> bool:
    """Stored energy must survive even when a newer core refuses charge reads."""
    api_modes = set()
    for name in REFUSAL_CONTROLS:
        observed = cases.get(name, {}).get("observation", {})
        after_restart = restarted.get("restart-" + name, {}).get("observation", {})
        local = observed.get("location_aware_admission")
        if type(local) is not bool:
            return False
        api_modes.add(local)
        expected_readable = 0 if local else 2000
        if (observed.get("raw_energy_before") != "2000" or observed.get("raw_energy_after") != "2000"
                or after_restart.get("raw_energy") != "2000"):
            return False
        for value in (observed.get("readable_energy_before"), observed.get("energy_after"),
                      after_restart.get("energy")):
            if type(value) is not int or value != expected_readable:
                return False
    return len(api_modes) == 1


def validate_reports(transfer: dict, restart: dict, expected: str, plugin_failures: list) -> dict:
    """Accept complete native behavior receipts; a baseline needs exact failure witnesses."""
    expected_seed = expected_cases(expected)
    expected_restart = expected_restart_cases(expected)
    seed_rows = transfer.get("cases", [])
    restart_rows = restart.get("cases", [])
    cases = {row.get("name"): row for row in seed_rows}
    reread = {row.get("name"): row for row in restart_rows}
    complete = (set(cases) == expected_seed and len(cases) == len(seed_rows)
                and set(reread) == expected_restart and len(reread) == len(restart_rows))
    def valid_row(row):
        assertions = row.get("assertions", [])
        return bool(assertions) and all(type(a.get("passed")) is bool for a in assertions) and (
            type(row.get("passed")) is bool and row["passed"] == all(a["passed"] for a in assertions))
    consistent = all(valid_row(row) for row in [*seed_rows, *restart_rows])
    failures = {name for name, row in cases.items() if row.get("passed") is not True}
    runtime_ok = (not transfer.get("fatal") and not restart.get("fatal") and not plugin_failures
                  and type(transfer.get("pid")) is int and type(restart.get("pid")) is int
                  and transfer["pid"] > 0 and restart["pid"] > 0 and transfer["pid"] != restart["pid"]
                  and transfer.get("phase") == ("run" if expected == "baseline" else "run-fixed")
                  and restart.get("phase") == "read"
                  and restart.get("passed") is True and all(row.get("passed") is True for row in restart_rows)
                  and transfer.get("registered_synchronized_tickers") == REGISTERED_TICKER_FLAGS
                  and all(type(value) is bool for value in transfer.get("registered_synchronized_tickers", {}).values()))
    if expected == "baseline":
        behavior_ok = (failures == NEGATIVE_CONTROLS and transfer.get("passed") is False
                       and all(cases.get(name, {}).get("passed") is True for name in ORDINARY_CONTROLS))
    elif expected == "crafting-baseline":
        behavior_ok = (failures == CRAFTING_NEGATIVE_CONTROLS and transfer.get("passed") is False
                       and all(cases.get(name, {}).get("passed") is True
                               for name in expected_seed - CRAFTING_NEGATIVE_CONTROLS)
                       and unpaid_recipe_witnesses(cases))
    else:
        behavior_ok = not failures and transfer.get("passed") is True
    if expected != "baseline":
        behavior_ok = behavior_ok and invalid_tier_witnesses(cases, reread)
    return {"accepted": bool(complete and consistent and runtime_ok and behavior_ok),
            "complete_case_sets": complete, "assertions_consistent": consistent,
            "failed_cases": sorted(failures)}


def inspect_log(path: Path) -> dict:
    """Classify concrete plugin failures separately from retained host/network diagnostics."""
    clean = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", path.read_text(encoding="utf-8", errors="replace"))
    lines = clean.splitlines()
    failures = []
    diagnostics = []
    for index, line in enumerate(lines):
        task = re.search(r"Task #\d+ for (?:FluffyMachines|Slimefun|FluffyEnergyProbe) v.* generated an exception", line)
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
                           r"(?:ERROR|SEVERE)\]:\s*\[(?:Slimefun|FluffyMachines|FluffyEnergyProbe|SF-[^\]]+)\]", line):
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
    result_path = work / "plugins" / "FluffyEnergyProbe" / f"{action}-result.json" if action else None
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
                assert process.stdin is not None
                process.stdin.write(f"fluffyenergyprobe {action}\n")
                process.stdin.flush()
                deadline = time.monotonic() + timeout
                diagnostic_at = time.monotonic() + min(90, timeout / 2)
                diagnosed = False
                while process.poll() is None and time.monotonic() < deadline:
                    if result_path and result_path.is_file():
                        break
                    if "Command exception: /fluffyenergyprobe" in log_path.read_text(encoding="utf-8", errors="replace"):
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
            assert process.stdin is not None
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


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--paper", required=True, type=Path)
    parser.add_argument("--core", required=True, type=Path)
    parser.add_argument("--addon", required=True, type=Path)
    parser.add_argument("--work-dir", required=True, type=Path)
    parser.add_argument("--java", type=Path, default=Path(shutil.which("java") or "java"))
    parser.add_argument("--javac", type=Path)
    parser.add_argument("--expect", choices=("baseline", "crafting-baseline", "fixed"), required=True)
    parser.add_argument("--runtime-template", type=Path,
                        help="Copy only Paper's cache/libraries/versions from a prior run of the same server JAR")
    parser.add_argument("--timeout", type=int, default=300)
    args = parser.parse_args()
    work = args.work_dir.resolve()
    if work.exists():
        parser.error("The disposable work directory must not exist; previous evidence is never overwritten")
    supplied = {name: jar_input(getattr(args, name).resolve()) for name in ("paper", "core", "addon")}
    java = args.java.resolve()
    javac = args.javac.resolve() if args.javac else java.with_name("javac")
    if not java.is_file() or not javac.is_file():
        parser.error("A complete JDK is required; supply --java and optionally --javac")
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
                "scope": "Disposable registered energy-machine tickers, real crop/menu/energy state and normal restart; no connected-player or Folia claim",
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
    source = source_root / "src" / "audit" / "EnergyConservationProbe.java"
    manifest["probe_sources"] = {
        relative: digest(source_root / relative)
        for relative in ("run_probe.py", "compare_native_nbt.py", "plugin.yml", "src/audit/EnergyConservationProbe.java")}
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
    helper = work / "plugins" / "FluffyEnergyProbe.jar"
    with zipfile.ZipFile(helper, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for file in sorted(classes.rglob("*")):
            if file.is_file():
                archive.write(file, file.relative_to(classes).as_posix())
    manifest["helper"] = {"source_sha256": digest(source), **jar_input(helper)}
    seed_command = "run" if args.expect == "baseline" else "run-fixed"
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
    elif args.expect == "crafting-baseline":
        manifest["baseline_reproduced"] = sorted(CRAFTING_NEGATIVE_CONTROLS & failures)
        manifest["actual_unpaid_recipe_witnesses"] = unpaid_recipe_witnesses(
            {row["name"]: row for row in transfer["cases"]})
    from compare_native_nbt import compare
    native_encodings = json.loads((work / "plugins/FluffyEnergyProbe/restart-encodings.json").read_text())
    nbt_comparisons = []
    required_cases = expected_cases(args.expect)
    if len(native_encodings) != len(required_cases) or {row["name"] for row in native_encodings} != required_cases:
        raise RuntimeError("Incomplete native restart encoding receipts")
    for row in native_encodings:
        if len(row["seed"]) != len(row["restart"]):
            raise RuntimeError("Native menu slot count changed")
        for slot, (before, after) in enumerate(zip(row["seed"], row["restart"])):
            if not before and not after:
                continue
            if not before or not after:
                raise RuntimeError("Native menu gained/lost an item")
            comparison = compare(before, after)
            nbt_comparisons.append({"name":row["name"], "slot":slot, **comparison})
            if not comparison["typed_tree_equal_ignoring_compound_order_only"]:
                raise RuntimeError("Native item typed data changed across restart")
    (work / "evidence/typed-native-restart-comparisons.json").write_text(json.dumps(nbt_comparisons,indent=2)+"\n")
    manifest["native_restart_typed_item_parity"] = True
    active_encodings = json.loads((work / "plugins/FluffyEnergyProbe/restart-active-encodings.json").read_text())
    expected_active = RESTART_REFILL_CONTROLS if args.expect != "baseline" else set()
    if len(active_encodings) != len(expected_active) or {row["name"] for row in active_encodings} != expected_active:
        raise RuntimeError("Incomplete native high-tier restart/refill encoding receipts")
    active_comparisons = []
    active_parity = True
    for row in active_encodings:
        if len(row["expected"]) != len(row["actual"]):
            raise RuntimeError("Active refill menu slot count changed")
        for slot, (expected, actual) in enumerate(zip(row["expected"], row["actual"])):
            if not expected and not actual:
                continue
            if not expected or not actual:
                raise RuntimeError("Active refill gained/lost a native item")
            comparison = compare(expected, actual)
            active_comparisons.append({"name": row["name"], "slot": slot, **comparison})
            active_parity = active_parity and comparison["typed_tree_equal_ignoring_compound_order_only"]
    (work / "evidence/typed-native-refill-comparisons.json").write_text(json.dumps(active_comparisons,indent=2)+"\n")
    manifest["native_restart_refill_item_parity"] = active_parity
    accepted = accepted and active_parity
    manifest["observed_failed_cases"] = sorted(failures)
    manifest["observed_failed_restart_cases"] = sorted(row["name"] for row in restart["cases"] if row.get("passed") is not True)
    manifest["expected_case_set_present"] = case_set_ok
    manifest["plugin_log_gate_passed"] = log_ok
    manifest["result"] = "PASS" if accepted else "FAIL"
    installed = {"core": work / "plugins" / "Slimefun-Legacy.jar", "addon": work / "plugins" / "FluffyMachines.jar", "paper": work / "server.jar"}
    manifest["binary_identity_retained"] = all(
        digest(Path(row["path"])) == row["sha256"] and digest(installed[name]) == row["sha256"]
        for name, row in supplied.items())
    if not manifest["binary_identity_retained"]:
        manifest["result"] = "FAIL"
    (work / "evidence" / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"result": manifest["result"], "mode": args.expect,
                      "failed_cases": sorted(failures), "evidence": str(work / 'evidence/manifest.json')}, indent=2))
    return 0 if manifest["result"] == "PASS" else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, RuntimeError, ValueError, zipfile.BadZipFile) as failure:
        print(f"Native energy probe failed: {failure}", file=sys.stderr)
        sys.exit(2)
