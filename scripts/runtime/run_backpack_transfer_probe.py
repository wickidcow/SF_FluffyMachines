#!/usr/bin/env python3
"""Run real FluffyMachines backpack transfers in a new disposable Paper directory.

Supplied JARs are never rebuilt or rewritten. The probe gates the actual Slimefun
callback executor and invokes the registered machine tickers. A baseline run must
reproduce specific failures while its ordinary-transfer and restart controls pass.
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
from paxel_native_nbt import verify_paxel_receipts


NEGATIVE_CONTROLS = {
    "loader-backpack-swap",
    "unloader-backpack-swap",
    "loader-input-shulker-swap",
    "loader-input-backpack-swap",
    "unloader-energy-budget",
    "unloader-empty-output-filled",
    "invalidated-backpack",
}
ORDINARY_CONTROLS = {
    "normal-loader", "normal-unloader", "legacy-lore-loader", "legacy-lore-unloader",
    "loader-bound-backpack-routing", "loader-unbound-backpack-routing",
    "loader-full-backpack-routing", "unloader-unbound-backpack-routing",
    "unloader-empty-backpack-routing", "unloader-nonempty-output-filled", "removed-machine",
}
EXPECTED_CASES = NEGATIVE_CONTROLS | ORDINARY_CONTROLS | {
    "dolly-native-locked-chest-state",
    "foundry-native-bucket-metadata",
    "paxel-native-item-metadata",
    "loader-cache-eviction", "unloader-cache-eviction", "loader-menu-replacement", "unloader-menu-replacement",
    "barrel-display-and-quantities", "barrel-native-input-consumption",
    "barrel-native-virtual-replacement", "barrel-slimefun-cargo-metadata",
    "barrel-canonical-presentation-self-heal", "barrel-historical-item-nonmerge",
    "barrel-cargo-restart-write", "barrel-actual-cargo-network",
    "barrel-quick-withdraw-two-outputs", "barrel-break-drop-conservation", "watering-can-native-charge-parity",
    "watering-can-real-paper-sapling", "barrel-native-unsafe-state-reason",
    "barrel-doctor-invalid-count-preserved"}
EXPECTED_RESTART_CASES = {f"restart-{identity}-BACKPACK_{machine}"
                          for identity in ("pdc", "legacy") for machine in ("LOADER", "UNLOADER")} | {"restart-barrel-single-reserve", "restart-barrel-single-buffer", "restart-barrel-mixed-break", "restart-barrel-cargo-contents", "restart-barrel-real-cargo-network", "restart-dolly-locked-chest-state",
                                                                       "restart-barrel-historical-item-nonmerge",
                                                                       "restart-watering-can-charge-parity", "restart-barrel-doctor-invalid-count-preserved"} | {
    f"restart-barrel-virtual-{kind}-{variant}"
    for kind in ("registration", "deposit", "withdrawal")
    for variant in ("same_owner_noop", "different_owner_noop", "same_owner_consume", "different_owner_consume")
}
EXPECTED_RESTART_CASES |= {f"restart-foundry-ignition-{mode}"
                           for mode in ("accepted", "cancelled", "replace_furnace", "replace_hand", "reentrant")}

EXPECTED_RESTART_CASES |= {f"restart-dolly-lock-guard-{mode}" for mode in (
    "unlocked", "legacy_name", "item_material", "item_unnamed_pdc", "item_named_pdc",
    "pair_equal_legacy", "pair_equal_unlocked", "pair_different_legacy", "pair_locked_unlocked", "pair_unlocked_locked")}

EXPECTED_RESTART_CASES |= {f"restart-paxel-native-{tier}-{amount}"
                           for tier in ("diamond", "netherite") for amount in (1, 3)}

def inspect_log(path: Path) -> dict:
    """Classify concrete plugin failures separately from retained host/network diagnostics."""
    clean = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", path.read_text(encoding="utf-8", errors="replace"))
    lines = clean.splitlines()
    failures = []
    diagnostics = []
    for index, line in enumerate(lines):
        task = re.search(r"Task #\d+ for (?:FluffyMachines|Slimefun|FluffyBackpackProbe) v.* generated an exception", line)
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
                           r"(?:ERROR|SEVERE)\]:\s*\[(?:Slimefun|FluffyMachines|FluffyBackpackProbe|SF-[^\]]+)\]", line):
            failures.append({"kind": "plugin-linkage-storage-enable", "line": line.strip(),
                             "baseline_locked_menu_control": False})
        elif re.search(r"(?:WARN|ERROR|SEVERE)\]", line) and not re.search(r"\bat (?:java\.|org\.|io\.|com\.|audit\.)", line):
            diagnostics.append(line.strip())
    return {"plugin_failures": failures, "other_diagnostics": diagnostics}


def digest(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()



def paxel_reader_evidence() -> dict:
    source = Path(__file__).resolve().with_name("paxel_native_nbt.py")
    return {"path": str(source), "sha256": digest(source)}


def verify_paxel_receipts_pinned(folder: Path, expected_reader: dict) -> dict:
    if paxel_reader_evidence() != expected_reader:
        raise ValueError("Paxel native receipt reader changed during the run")
    return {"reader_source_sha256": expected_reader["sha256"], **verify_paxel_receipts(folder)}


def retain_paxel_receipts(work: Path) -> dict:
    """Preserve both original native streams in the uploaded evidence directory."""
    receipts = {}
    for name in ("paxel-registered-restart-fixtures.json", "paxel-registered-native-reload.json"):
        source = work / "plugins" / "FluffyBackpackProbe" / name
        destination = work / "evidence" / name
        if destination.exists():
            raise ValueError("Refusing stale retained Paxel receipt: " + name)
        identity = {"size": source.stat().st_size, "sha256": digest(source)}
        shutil.copy2(source, destination)
        if (destination.stat().st_size != identity["size"] or digest(destination) != identity["sha256"]
                or source.stat().st_size != identity["size"] or digest(source) != identity["sha256"]):
            raise ValueError("Paxel native receipt changed while retaining evidence: " + name)
        receipts[name] = identity
    return receipts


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
    result_path = work / "plugins" / "FluffyBackpackProbe" / f"{action}-result.json" if action else None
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
                process.stdin.write(f"fluffybackpackprobe {action}\n")
                process.stdin.flush()
                deadline = time.monotonic() + timeout
                diagnostic_at = time.monotonic() + min(90, timeout / 2)
                diagnosed = False
                while process.poll() is None and time.monotonic() < deadline:
                    if result_path and result_path.is_file():
                        break
                    if "Command exception: /fluffybackpackprobe" in log_path.read_text(encoding="utf-8", errors="replace"):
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
                "scope": "Disposable real Paper inventories, registered addon tickers and core persistence; no connected player or Folia claim",
                "phases": [], "result": "INCOMPLETE", "bstats_enabled_before_first_boot": False,
                "paxel_native_receipt_reader": paxel_reader_evidence()}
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
    source = source_root / "src" / "audit" / "BackpackTransferLifecycleProbe.java"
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
    helper = work / "plugins" / "FluffyBackpackProbe.jar"
    with zipfile.ZipFile(helper, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        for file in sorted(classes.rglob("*")):
            if file.is_file():
                archive.write(file, file.relative_to(classes).as_posix())
    manifest["helper"] = {"source_sha256": digest(source), **jar_input(helper)}
    manifest["phases"].append(server_cycle(work, java, "transfers", "run", args.timeout))
    if manifest["phases"][-1]["result"].get("fatal"):
        manifest["result"] = "FAIL"
        manifest["infrastructure_failure"] = manifest["phases"][-1]["result"]["fatal"]
        print(json.dumps({"result": "FAIL", "fatal": manifest["infrastructure_failure"], "evidence": str(manifest_path)}, indent=2))
        return 2
    manifest["phases"].append(server_cycle(work, java, "restart", "read", args.timeout))
    transfer = manifest["phases"][-2]["result"]
    restart = manifest["phases"][-1]["result"]
    cases = {case["name"]: case for case in transfer.get("cases", [])}
    failures = {name for name, case in cases.items() if not case.get("passed")}
    restart_names = [case["name"] for case in restart.get("cases", [])]
    case_set_ok = (set(cases) == EXPECTED_CASES and len(cases) == len(transfer.get("cases", []))
                   and set(restart_names) == EXPECTED_RESTART_CASES and len(restart_names) == len(EXPECTED_RESTART_CASES))
    plugin_failures = [issue for phase in manifest["phases"] for issue in phase["log_checks"]["plugin_failures"]]
    log_ok = not plugin_failures if args.expect == "fixed" else all(issue["baseline_locked_menu_control"] for issue in plugin_failures)
    infrastructure_ok = not transfer.get("fatal") and not restart.get("fatal") and restart.get("passed") and case_set_ok and log_ok
    if args.expect == "baseline":
        negatives_ok = NEGATIVE_CONTROLS.issubset(failures)
        ordinary_ok = all(cases.get(name, {}).get("passed") for name in ORDINARY_CONTROLS)
        accepted = infrastructure_ok and negatives_ok and ordinary_ok
        manifest["baseline_reproduced"] = sorted(NEGATIVE_CONTROLS & failures)
    else:
        synchronized = transfer.get("registered_synchronized_tickers", {})
        accepted = (infrastructure_ok and transfer.get("passed") and not failures
                    and synchronized == {"BACKPACK_LOADER": True, "BACKPACK_UNLOADER": True})
    try:
        manifest["paxel_native_raw_receipts"] = retain_paxel_receipts(work)
        manifest["paxel_native_item_receipt_gate"] = verify_paxel_receipts_pinned(
            work / "evidence", manifest["paxel_native_receipt_reader"])
    except (OSError, ValueError, KeyError, TypeError, AssertionError) as failure:
        manifest["paxel_native_item_receipt_gate"] = {"error": str(failure)}
        accepted = False
    manifest["observed_failed_cases"] = sorted(failures)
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
        print(f"Native backpack probe failed: {failure}", file=sys.stderr)
        sys.exit(2)
