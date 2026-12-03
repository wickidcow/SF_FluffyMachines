#!/usr/bin/env python3
"""Run registered Superheated Furnace ticks and restart checks on disposable Paper.

Supplied binaries remain unchanged. Baseline acceptance requires exactly the
seven known capacity/overflow regressions and all ordinary/restart controls.
"""

from __future__ import annotations

import argparse
import atexit
import base64
import uuid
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


NEGATIVE_CONTROLS = {
    "exact-boundary-copper-dust", "full-copper-dust", "full-copper-ingot",
    "full-gold4k", "overfull-copper-dust", "overflow-copper-dust", "overflow-vanilla-iron",
}
BASELINE_COUNTERS = {
    "exact-boundary-copper-dust": "138240",
    "full-copper-dust": "138277", "full-copper-ingot": "138277", "full-gold4k": "138277",
    "overfull-copper-dust": "138284",
    "overflow-copper-dust": "-2147483614", "overflow-vanilla-iron": "-2147483614",
}
# Values are independent expected post-tick counters and whether the whole input is consumed.
EXPECTED = {
    "initial-copper-dust": ("37", True), "normal-copper-dust": ("165", True),
    "normal-copper-ingot": ("165", True), "normal-gold4k": ("165", True),
    "normal-vanilla-iron": ("165", True), "below-boundary-copper-dust": ("138239", True),
    "exact-boundary-copper-dust": ("138239", False), "exact-boundary-vanilla-iron": ("138239", False),
    "full-copper-dust": ("138240", False), "full-copper-ingot": ("138240", False),
    "full-gold4k": ("138240", False), "full-vanilla-iron": ("138240", False),
    "overfull-copper-dust": ("138247", False), "overflow-copper-dust": ("2147483645", False),
    "overflow-vanilla-iron": ("2147483645", False), "different-metal": ("128", False),
    "custom-vanilla-iron": ("128", False),
}
EXPECTED_CASES = set(EXPECTED)
ORDINARY_CONTROLS = EXPECTED_CASES - NEGATIVE_CONTROLS
EXPECTED_RESTART_CASES = {"restart-" + name for name in EXPECTED_CASES}


def validate_receipts(run: dict, restart: dict, mode: str, token: str) -> set[str]:
    """Reject incomplete/mistyped receipts and independently recompute capacity observations."""
    if mode not in {"fixed", "baseline"}:
        raise ValueError("Unknown native expectation mode")
    for report, phase, names in ((run, "run", EXPECTED_CASES), (restart, "read", EXPECTED_RESTART_CASES)):
        required = {"schema", "phase", "run_token", "pid", "server", "core_version", "addon_version",
                    "loaded_binaries", "registered_ticker_present", "ticker_is_synchronized", "cases", "fatal", "passed"}
        if not isinstance(report, dict) or not required.issubset(report):
            raise ValueError("Missing required native report fields")
        if (type(report["schema"]) is not int or report["schema"] != 1 or report["phase"] != phase
                or report["run_token"] != token or type(report["pid"]) is not int or report["pid"] <= 0
                or report["fatal"] is not None or report["registered_ticker_present"] is not True
                or type(report["ticker_is_synchronized"]) is not bool or type(report["passed"]) is not bool):
            raise ValueError("Native identity, lifecycle, or failure receipt invalid")
        if any(not isinstance(report[k], str) or not report[k] for k in ("server", "core_version", "addon_version")):
            raise ValueError("Native version identity missing")
        loaded = report["loaded_binaries"]
        if not isinstance(loaded, dict) or set(loaded) != {"core", "addon"}:
            raise ValueError("Actual loaded binary sources missing")
        for identity in loaded.values():
            if (not isinstance(identity, dict) or type(identity.get("size")) is not int or identity["size"] <= 0
                    or any(not isinstance(identity.get(k), str) or not identity[k] for k in ("path", "class_name"))
                    or any(not isinstance(identity.get(k), str) or re.fullmatch(r"[0-9a-f]{64}", identity[k]) is None
                           for k in ("sha256", "class_sha256"))):
                raise ValueError("Actual loaded binary source identity invalid")
        rows = report["cases"]
        if (not isinstance(rows, list) or len(rows) != len(names)
                or any(not isinstance(row, dict) for row in rows)
                or {row.get("name") for row in rows} != names):
            raise ValueError("Native case set incomplete or duplicated")
        for row in rows:
            keys = ("counter_correct", "input_correct", "type_retained", "outputs_retained") if phase == "run" else ("before_tick_retained", "after_tick_retained")
            if any(type(row.get(k)) is not bool for k in (*keys, "passed")):
                raise ValueError("Native facts must be explicit booleans")
            if row["passed"] != all(row[k] for k in keys):
                raise ValueError("Native row result disagrees with its facts")
            if phase == "run":
                expected_stored, consumed = EXPECTED[row["name"]]
                if row.get("expected_stored") != expected_stored or row.get("expected_consumed") is not consumed:
                    raise ValueError("Native capacity expectation differs from independent oracle")
                before, after = row.get("input_before"), row.get("input_after")
                if not isinstance(before, str) or not before or "input_after" not in row:
                    raise ValueError("Original native item capture missing")
                for value in (before, after):
                    if value is not None and (not isinstance(value, str) or not base64.b64decode(value, validate=True)):
                        raise ValueError("Native item capture invalid")
                correct_input = after is None if consumed else before == after
                if row["input_correct"] != correct_input or row["counter_correct"] != (row.get("stored_after") == expected_stored):
                    raise ValueError("Native facts disagree with retained input/counter observations")
                for slot in ("a", "b"):
                    before_output = row.get(f"output_{slot}_before")
                    after_output = row.get(f"output_{slot}_after")
                    if not isinstance(before_output, str) or not before_output or f"output_{slot}_after" not in row:
                        raise ValueError("Immutable native output preimage missing")
                    for value in (before_output, after_output):
                        if value is not None and (not isinstance(value, str) or not base64.b64decode(value, validate=True)):
                            raise ValueError("Native output capture invalid")
                preserved_outputs = all(row[f"output_{slot}_before"] == row[f"output_{slot}_after"] for slot in ("a", "b"))
                if row["outputs_retained"] != preserved_outputs:
                    raise ValueError("Native output facts disagree with immutable preimages")
        if report["passed"] != all(row["passed"] for row in rows):
            raise ValueError("Native aggregate result disagrees with case results")
    if run["pid"] == restart["pid"]:
        raise ValueError("Restart must execute in a different JVM")
    if any(run[k] != restart[k] for k in ("server", "core_version", "addon_version", "loaded_binaries")):
        raise ValueError("Native inputs changed across restart")
    if restart["passed"] is not True:
        raise ValueError("Persisted fixture or first restart tick changed observed contents")
    failures = {row["name"] for row in run["cases"] if not row["passed"]}
    expected = NEGATIVE_CONTROLS if mode == "baseline" else set()
    if failures != expected:
        raise ValueError(f"Unexpected native failed cases: {sorted(failures)}; expected {sorted(expected)}")
    if mode == "baseline":
        for row in run["cases"]:
            if row["type_retained"] is not True or row["outputs_retained"] is not True:
                raise ValueError("Baseline has additional metal-type or output corruption")
            if row["name"] in BASELINE_COUNTERS and (
                    row["stored_after"] != BASELINE_COUNTERS[row["name"]] or row["input_after"] is not None):
                raise ValueError("Baseline did not reproduce the exact consumption and counter mutation")
    return failures


def validate_withdrawals(transfer: dict, restart: dict) -> None:
    # Independent native oracle. No missing cases, false facts, or retry accounting.
    expected = {
        "overflow-ordinary": (4000, 3240, True, 51),
        "overflow-cancelled": (4000, 0, True, 1),
        "overflow-partial": (4000, 64, True, 2),
        "overflow-reduced": (4000, 32, True, 1),
        "overflow-transformed": (4000, 0, True, 1),
        "overflow-oversized": (4000, 0, True, 1),
        "overflow-removed": (4000, 0, True, 1),
        "small-ordinary": (37, 37, False, 1),
        "small-cancelled": (37, 0, True, 1),
        "overflow-opposite-corner": (4000, 3240, True, 51),
        "throw-before-first": (4000, 0, True, 0),
        "throw-after-first": (4000, 64, True, 1),
        "throw-before-second": (4000, 64, True, 1),
        "throw-after-second": (4000, 128, True, 2),
    }
    fault_calls = {"throw-before-first": 1, "throw-after-first": 1,
                   "throw-before-second": 2, "throw-after-second": 2}
    rows = transfer["withdrawals"]
    if len(rows) != len(expected) or {row["name"] for row in rows} != set(expected):
        raise ValueError("Native withdrawal case set incomplete or duplicated")
    for row in rows:
        initial, delivered, cancelled, attempts = expected[row["name"]]
        fault = row["name"] in fault_calls
        if (row["registered_handler"] is not (not fault)
                or row["spawn_calls"] != fault_calls.get(row["name"], attempts)
                or row["fault_reports"] != (1 if fault else 0)
                or row["return_matches_record"] is not True
                or row["initial"] != initial or row["stored_after"] != str(initial - delivered)
                or row["live_dust"] != delivered or row["foreign_entities"] != 0
                or row["cancelled"] is not cancelled or row["attempts"] != attempts
                or len(row["immediate_attempts"]) != attempts
                or len({entity["uuid"] for entity in row["immediate_attempts"]}) != attempts
                or any(not (row["x"] <= entity["x"] < row["x"] + 1
                            and row["z"] <= entity["z"] < row["z"] + 1)
                       for entity in row["immediate_attempts"])
                or initial != int(row["stored_after"]) + row["live_dust"]
                or any(row[k] is not True for k in ("slots_retained", "template_retained", "record_retained", "quantity_conserved", "passed"))):
            raise ValueError("Native reserve delivery conservation failed: " + row["name"])
    retained = {name for name, (_, _, cancelled, _) in expected.items() if cancelled}
    rows = restart["withdrawals"]
    if len(rows) != len(retained) or {row["name"] for row in rows} != retained or any(row["passed"] is not True for row in rows):
        raise ValueError("Retained withdrawal records failed native restart")


def verify_loaded_binaries(report: dict, supplied: dict, work: Path) -> dict:
    """Bind the observed runtime code sources/resources to the supplied immutable inputs."""
    expected = {"core": "io.github.thebusybiscuit.slimefun4.implementation.Slimefun",
                "addon": "io.ncbpfluffybear.fluffymachines.multiblocks.components.SuperheatedFurnace"}
    installed_names = {"core": "Slimefun-Legacy.jar", "addon": "FluffyMachines.jar"}
    plugins = (work / "plugins").resolve()
    bindings = {}
    for name, class_name in expected.items():
        observed = report["loaded_binaries"][name]
        loaded = Path(observed["path"]).resolve(strict=True)
        original = plugins / installed_names[name]
        if (not original.is_file() or digest(original) != supplied[name]["sha256"]
                or original.stat().st_size != supplied[name]["size"]):
            raise ValueError("Installed original plugin differs from the supplied verified input")
        if (not loaded.is_relative_to(plugins) or observed["class_name"] != class_name
                or observed["size"] != loaded.stat().st_size or digest(loaded) != observed["sha256"]):
            raise ValueError("Actual loaded plugin JAR differs from its observed source")
        binding = {"input_sha256": supplied[name]["sha256"], "loaded_sha256": observed["sha256"],
                   "loaded_class_sha256": observed["class_sha256"]}
        if loaded == original.resolve():
            if observed["sha256"] != supplied[name]["sha256"]:
                raise ValueError("Direct runtime source differs from the supplied input")
            binding["mode"] = "direct"
        else:
            remapped = plugins / ".paper-remapped"
            index_path = remapped / "index.json"
            index = json.loads(index_path.read_text(encoding="utf-8"))
            mapped_name = index.get("hashes", {}).get(supplied[name]["sha256"].upper())
            mappings_hash = index.get("mappingsHash")
            if (loaded.parent != remapped.resolve() or not isinstance(mapped_name, str)
                    or Path(mapped_name).name != mapped_name or mapped_name != original.name
                    or loaded != (remapped / mapped_name).resolve()
                    or not isinstance(mappings_hash, str) or re.fullmatch(r"[0-9A-Fa-f]{64}", mappings_hash) is None):
                raise ValueError("Paper remap index does not bind the exact original hash to the loaded JAR")
            binding.update(mode="paper-remapped", index_sha256=digest(index_path),
                           mappings_sha256=mappings_hash.lower())
        with zipfile.ZipFile(loaded) as archive:
            actual = hashlib.sha256(archive.read(class_name.replace('.', '/') + ".class")).hexdigest()
        if actual != observed["class_sha256"]:
            raise ValueError("Actual loaded class resource differs from its plugin JAR")
        bindings[name] = binding
    return bindings


def inspect_log(path: Path) -> dict:
    """Classify concrete plugin failures separately from retained host/network diagnostics."""
    clean = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", path.read_text(encoding="utf-8", errors="replace"))
    lines = clean.splitlines()
    failures = []
    diagnostics = []
    for index, line in enumerate(lines):
        task = re.search(r"Task #\d+ for (?:FluffyMachines|Slimefun|FluffyFurnaceProbe) v.* generated an exception", line)
        if task:
            context = "\n".join(lines[index:index + 28])
            allowed_old = ("for FluffyMachines v" in line
                           and "Cannot push item when menu is locked" in context
                           and "BackpackUnloader" in context)
            failures.append({"kind": "scheduled-task", "line": line.strip(),
                             "baseline_locked_menu_control": allowed_old, "trace": context})
        elif re.search(r"(?:Error occurred while enabling|Could not load plugin|Failed to load plugin|"
                       r"NoClassDefFoundError|NoSuchMethodError|AbstractMethodError|IncompatibleClassChangeError|"
                       r"ExceptionInInitializerError|UnsupportedClassVersionError|ClassNotFoundException|"
                       r"Exception thrown while executing write task|An Exception occurred while saving a backpack|"
                       r"Could not stage backpack|shutdown is not clean|A error occurred in database thread|"
                       r"Exception while trying to .*energy-charge)", line) or re.search(
                           r"(?:ERROR|SEVERE)\]:\s*\[(?:Slimefun|FluffyMachines|FluffyFurnaceProbe|SF-[^\]]+)\]", line):
            failures.append({"kind": "plugin-linkage-storage-enable", "line": line.strip(),
                             "baseline_locked_menu_control": False})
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
    result_path = work / "plugins" / "FluffyFurnaceProbe" / f"{action}-result.json" if action else None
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
                assert process.stdin is not None
                process.stdin.write(f"fluffyfurnaceprobe {action}\n")
                process.stdin.flush()
                deadline = time.monotonic() + timeout
                diagnostic_at = time.monotonic() + min(90, timeout / 2)
                diagnosed = False
                while process.poll() is None and time.monotonic() < deadline:
                    if result_path and result_path.is_file():
                        break
                    if "Command exception: /fluffyfurnaceprobe" in log_path.read_text(encoding="utf-8", errors="replace"):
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
    parser.add_argument("--expect", choices=("baseline", "fixed"), required=True)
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
                "scope": "Disposable real Paper furnace BlockMenu/SQLite, registered production ticker and restart; no player, complete Foundry assembly or Folia claim",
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
    source = source_root / "SuperheatedFurnaceCapacityProbe.java"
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
    helper = work / "plugins" / "FluffyFurnaceProbe.jar"
    with zipfile.ZipFile(helper, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for file in sorted(classes.rglob("*")):
            if file.is_file():
                archive.write(file, file.relative_to(classes).as_posix())
    manifest["helper"] = {"source_sha256": digest(source), **jar_input(helper)}
    with zipfile.ZipFile(supplied["addon"]["path"]) as archive:
        name = "io/ncbpfluffybear/fluffymachines/multiblocks/components/SuperheatedFurnace.class"
        manifest["furnace_class_sha256"] = hashlib.sha256(archive.read(name)).hexdigest()
    token = str(uuid.uuid4())
    probe_data = work / "plugins" / "FluffyFurnaceProbe"
    probe_data.mkdir()
    (probe_data / "run-token.txt").write_text(token + "\n", encoding="utf-8")
    if args.expect == "fixed":
        (probe_data / "withdrawal-checks.txt").write_text("required\n", encoding="utf-8")
    manifest["run_token"] = token
    manifest["phases"].append(server_cycle(work, java, "transfers", "run", args.timeout))
    if manifest["phases"][-1]["result"].get("fatal"):
        manifest["result"] = "FAIL"
        manifest["infrastructure_failure"] = manifest["phases"][-1]["result"]["fatal"]
        print(json.dumps({"result": "FAIL", "fatal": manifest["infrastructure_failure"], "evidence": str(manifest_path)}, indent=2))
        return 2
    checkpoint = probe_data / "restart-fixtures.json"
    retained_checkpoint = work / "evidence" / "restart-fixtures.json"
    checkpoint_hash = digest(checkpoint)
    shutil.copy2(checkpoint, retained_checkpoint)
    manifest["restart_checkpoint"] = {"path": str(retained_checkpoint), "size": checkpoint.stat().st_size,
                                      "sha256": checkpoint_hash}
    before_bindings = verify_loaded_binaries(manifest["phases"][-1]["result"], supplied, work)
    manifest["loaded_binary_bindings"] = before_bindings
    remap_index = work / "plugins" / ".paper-remapped" / "index.json"
    if any(binding["mode"] == "paper-remapped" for binding in before_bindings.values()):
        retained_index = work / "evidence" / "paper-remap-index.json"
        shutil.copy2(remap_index, retained_index)
        manifest["paper_remap_index"] = {"path": str(retained_index), "sha256": digest(remap_index)}
    withdrawal_checkpoint = probe_data / "withdrawal-fixtures.json"
    if args.expect == "fixed":
        withdrawal_hash = digest(withdrawal_checkpoint)
        shutil.copy2(withdrawal_checkpoint, work / "evidence" / "withdrawal-fixtures.json")
        manifest["withdrawal_checkpoint_sha256"] = withdrawal_hash
    manifest["phases"].append(server_cycle(work, java, "restart", "read", args.timeout))
    if args.expect == "fixed" and (digest(withdrawal_checkpoint) != withdrawal_hash
            or digest(work / "evidence" / "withdrawal-fixtures.json") != withdrawal_hash):
        raise RuntimeError("Withdrawal restart expectations changed during read JVM")
    if digest(checkpoint) != checkpoint_hash or digest(retained_checkpoint) != checkpoint_hash:
        raise RuntimeError("Original restart expectations changed during the read JVM")
    manifest["restart_checkpoint_unchanged"] = True
    if "paper_remap_index" in manifest:
        expected_index = manifest["paper_remap_index"]["sha256"]
        if digest(remap_index) != expected_index or digest(Path(manifest["paper_remap_index"]["path"])) != expected_index:
            raise RuntimeError("Paper input-to-runtime remap index changed across restart")
        manifest["paper_remap_index_unchanged"] = True
    transfer = manifest["phases"][-2]["result"]
    restart = manifest["phases"][-1]["result"]
    failures = set()
    validation_error = None
    try:
        failures = validate_receipts(transfer, restart, args.expect, token)
        if args.expect == "fixed":
            validate_withdrawals(transfer, restart)
        if verify_loaded_binaries(transfer, supplied, work) != before_bindings or verify_loaded_binaries(restart, supplied, work) != before_bindings:
            raise ValueError("Loaded runtime sources changed across restart")
    except (ValueError, TypeError, KeyError, OSError) as failure:
        validation_error = str(failure)
    plugin_failures = [issue for phase in manifest["phases"] for issue in phase["log_checks"]["plugin_failures"]]
    log_ok = not plugin_failures
    manifest["observed_failed_cases"] = sorted(failures)
    manifest["receipt_validation_error"] = validation_error
    manifest["plugin_log_gate_passed"] = log_ok
    manifest["result"] = "PASS" if validation_error is None and log_ok else "FAIL"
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
        print(f"Native furnace probe failed: {failure}", file=sys.stderr)
        sys.exit(2)
