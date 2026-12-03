#!/usr/bin/env python3
"""Require both pinned native altar endpoints from the clean same-job build."""

import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import zipfile


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def main():
    source_root = Path(__file__).resolve().parent
    head = git("rev-parse", "HEAD")
    require(head == os.environ.get("GITHUB_SHA")
            and not git("status", "--porcelain", "--untracked-files=no"),
            "Altar CI requires the clean exact workflow checkout")
    source_files = ("run_probe.py", "compare_native_nbt.py", "plugin.yml",
                    "src/audit/AltarOutputProbe.java")
    probe_sources = {name: sha256(source_root / name) for name in source_files}
    ci_sources = {name: sha256(source_root / name)
                  for name in ("verify_ci.py", "souljars-pin.json", "test_receipts.py")}
    inputs = json.loads(Path(".native-inputs/inputs.json").read_text())
    require(inputs.get("result") == "PASS"
            and {"1.21.11", "26.3"}.issubset(inputs.get("paper", {})),
            "Both verified altar runtime endpoints are required")
    pin = json.loads((source_root / "souljars-pin.json").read_text())
    soul = Path(".native-inputs") / pin["asset"]
    if not soul.exists():
        subprocess.run([
            "curl", "--fail", "--show-error", "--silent", "--location", "--retry", "2",
            "--proto", "=https", "--proto-redir", "=https", "--tlsv1.2",
            "--connect-timeout", "20", "--max-time", "240", "-o", str(soul), pin["url"],
        ], check=True)
    require(soul.stat().st_size == pin["size"] and sha256(soul) == pin["sha256"],
            "SoulJars bytes differ from the immutable official pin")
    with zipfile.ZipFile(soul) as jar:
        require(jar.testzip() is None, "SoulJars failed CRC verification")
        descriptor = jar.read("plugin.yml").decode()
        require("name: SoulJars\n" in descriptor and "version: " + pin["version"] + "\n" in descriptor,
                "SoulJars descriptor differs from the pinned dependency")
    core = Path(".native-inputs/Slimefun-Legacy4.1.83.jar")
    require(core.stat().st_size == 8930873 and sha256(core)
            == "1be90c31dd69f42c3508e81b5575d38c57cdc12a9aa03923cf4d6774d1dc5f73",
            "Altar checks require the exact published v83 core")
    addon = Path("target") / os.environ["OUTPUT_NAME"]
    with zipfile.ZipFile(addon) as jar:
        descriptor = jar.read("plugin.yml").decode()
        versions = [line.split(":", 1)[1].strip().strip("'\"")
                    for line in descriptor.splitlines() if line.startswith("version:")]
        require(len(versions) == 1, "Missing or ambiguous addon descriptor version")
    sys.path.insert(0, str(source_root))
    spec = importlib.util.spec_from_file_location("altar_probe", source_root / "run_probe.py")
    probe = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(probe)
    receipt = {
        "schema": 1, "result": "INCOMPLETE", "source_commit": head,
        "source_tree": git("rev-parse", "HEAD^{tree}"),
        "build_api_core_commit": git("-C", ".deps/Slimefun-Legacy", "rev-parse", "HEAD"),
        "runtime_core_source": "07999236e2a66a55fb4fb510c869afc3f19194b4",
        "core_sha256": sha256(core), "addon_sha256": sha256(addon),
        "souljars_pin": pin, "probe_sources": probe_sources, "ci_sources": ci_sources, "lanes": [],
        "scope": "Registered altar recipes with a controlled SoulJars dependency order and native restart; no connected-player, concurrent-callback or Folia claim",
    }
    destination = Path(".native-altar/source.json")
    destination.parent.mkdir(parents=True, exist_ok=True)
    require(not destination.exists(), "Refusing a stale altar source receipt")
    destination.write_text(json.dumps(receipt, indent=2) + "\n")
    proof_names = {
        "plugins/FluffyAltarProbe/fixtures.json", "plugins/FluffyAltarProbe/restart-encodings.json",
        "plugins/FluffyAltarProbe/run-result.json", "plugins/FluffyAltarProbe/read-result.json",
        "evidence/typed-native-restart-comparisons.json", "evidence/typed-native-operation-comparisons.json",
    }
    for version in ("1.21.11", "26.3"):
        paper = Path(inputs["paper"][version]["path"])
        binaries = {name: probe.jar_input(path.resolve())
                    for name, path in (("addon", addon), ("core", core), ("paper", paper), ("souljars", soul))}
        require(all(binaries["paper"][key] == inputs["paper"][version][key]
                    for key in ("size", "sha256")), "Paper bytes differ from the verified native pin")
        work = Path(".native-altar") / version
        subprocess.run([
            "python3", str(source_root / "run_probe.py"),
            "--paper", str(paper.resolve()), "--core", str(core.resolve()),
            "--addon", str(addon.resolve()), "--souljars", str(soul.resolve()),
            "--work-dir", str(work), "--runtime-template", str(Path(".native-backpacks") / version),
            "--java", str(Path(os.environ["JAVA_HOME"]) / "bin/java"), "--expect", "fixed",
        ], check=True)
        manifest = work / "evidence/manifest.json"
        result = json.loads(manifest.read_text())
        require(result.get("result") == "PASS" and result.get("expected_mode") == "fixed"
                and result.get("inputs") == binaries and result.get("probe_sources") == probe_sources
                and result.get("helper", {}).get("source_sha256") == probe_sources["src/audit/AltarOutputProbe.java"]
                and result.get("binary_identity_retained") is True
                and result.get("native_restart_typed_item_parity") is True
                and result.get("native_operation_oracle_parity") is True,
                "Altar proof does not bind to the same-job candidate, inputs and helper")
        phases = result["phases"]
        require([phase["label"] for phase in phases] == ["bootstrap", "transfers", "restart"],
                "Incomplete native altar process evidence")
        failures = [entry for phase in phases for entry in phase["log_checks"]["plugin_failures"]]
        require(probe.validate_reports(phases[1]["result"], phases[2]["result"], "fixed", failures)["accepted"],
                "All eight operation and eight fresh-JVM persistence cases must pass")
        for phase in phases:
            require(phase["exit_code"] == 0 and sha256(phase["log"]) == phase["log_sha256"],
                    "Native altar shutdown or log identity differs")
        for phase in phases[1:]:
            env = phase["result"]["environment"]
            require(env["core_version"] == "4.1.83" and env["souljars_version"] == pin["version"]
                    and env["fluffy_version"] == versions[0], "Loaded plugin versions differ from supplied JARs")
        require(set(result["proof_files"]) == proof_names, "Incomplete raw altar proof file set")
        for relative, entry in result["proof_files"].items():
            path = work / relative
            require(path.stat().st_size == entry["size"] and sha256(path) == entry["sha256"],
                    "Raw altar proof changed: " + relative)
        raw_parity = probe.verify_native_receipts(work, phases[1]["result"], "fixed")
        require(all(result.get(key) == value for key, value in raw_parity.items()),
                "Raw altar recomputation differs from the recorded observation")
        require(all((work / relative).stat().st_size == entry["size"]
                    and sha256(work / relative) == entry["sha256"]
                    for relative, entry in result["proof_files"].items()),
                "Recomputed altar proof bytes differ from the recorded receipts")
        receipt["lanes"].append({"version": version, "paper": binaries["paper"],
                                 "manifest_sha256": sha256(manifest), "proof_files": result["proof_files"]})
        destination.write_text(json.dumps(receipt, indent=2) + "\n")
    require(git("rev-parse", "HEAD") == head and not git("status", "--porcelain", "--untracked-files=no")
            and sha256(addon) == receipt["addon_sha256"] and sha256(core) == receipt["core_sha256"]
            and sha256(soul) == pin["sha256"]
            and {name: sha256(source_root / name) for name in source_files} == probe_sources
            and {name: sha256(source_root / name) for name in ci_sources} == ci_sources,
            "Altar source, observer or production binaries changed during qualification")
    receipt["result"] = "PASS"
    destination.write_text(json.dumps(receipt, indent=2) + "\n")


if __name__ == "__main__":
    main()
