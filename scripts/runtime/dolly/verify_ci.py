#!/usr/bin/env python3
"""Require connected Dolly reuse and name refusal from the clean same-job build."""
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile

CASES = {"reuse": ["single", "double", "offhand"], "names": ["primary", "secondary", "rich"]}
PHASES = {"reuse": ["seed", "place", "empty", "reuse", "replace", "verify"], "names": ["seed", "verify"]}
PINS = {"paper": "5ffef465eeeb5f2a3c23a24419d97c51afd7dbb4923ff42df9a3f58bba1ccfba",
        "core": "1be90c31dd69f42c3508e81b5575d38c57cdc12a9aa03923cf4d6774d1dc5f73"}
PROBE_FILES = ("run_probe.py", "clients.js", "compare_native_nbt.py", "plugin.yml", "src/audit/DollyConnectedProbe.java")


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def safe_file(root, relative):
    rel = Path(relative)
    require(not rel.is_absolute() and ".." not in rel.parts, "Unexpected evidence path")
    path = root / rel
    require(path.resolve().is_relative_to(root.resolve()), "Evidence resolves outside its declared root")
    require(path.is_file() and not path.is_symlink(), "Missing regular evidence file")
    return path


def validate_contract(name, result, addon_sha, source_files, client_lock):
    require(name in CASES and result.get("result") == "PASS", "Complete literal native PASS required")
    require(result.get("cases") == CASES[name], "All ordered connected cases required")
    phases = result.get("phases")
    require(type(phases) is list and [p.get("phase") for p in phases] == PHASES[name],
            "Every fresh native phase is required")
    require(all(type(p.get("server_pid")) is int and p["server_pid"] > 0 for p in phases)
            and len({p["server_pid"] for p in phases}) == len(phases), "Distinct native process IDs required")
    require(all(type(p.get(k)) is int and p[k] == 0 for p in phases for k in ("server_exit", "client_exit")),
            "All client/server processes must exit zero")
    pins = {**PINS, "addon": addon_sha}
    inputs = result.get("inputs")
    require(type(inputs) is dict and set(inputs) == set(pins)
            and all(inputs[n].get("sha256") == sha for n, sha in pins.items()), "Exact input binding required")
    require(result.get("source_files") == source_files and result.get("client_lock") == client_lock,
            "Helper sources and pinned client lock differ from this checkout")
    require(result.get("immutable_input_bytes_retained") is True, "Native binary retention check required")
    q = result.get("qualification", {})
    require(q.get("crash_or_failure_atomicity_claim") is False
            and q.get("supplemental_fixture_persistence_calls") is False,
            "Refuse unsupported crash claims or supplemental persistence")
    require(q.get("case_count") == 3 and type(q.get("typed_items_compared")) is int
            and q["typed_items_compared"] > 0 and type(q.get("quiescent_persisted_byte_images_verified")) is int
            and q["quiescent_persisted_byte_images_verified"] > 0, "Complete typed and persisted evidence required")
    if name == "reuse":
        require(q.get("asynchronous_placement_gate_pass") is True, "Actual cold asynchronous lifecycle required")
        require(q.get("causal_read_barrier_cases") == [phase + "-" + case for phase in ("place", "reuse", "replace") for case in CASES[name]],
                "All nine causal read barriers must be requalified")
        for key in ("observed_async_placement_cases", "observed_async_bound_reuse_cases",
                    "observed_async_replacement_cases", "empty_refusal_cases"):
            require(q.get(key) == CASES[name], "All three connected lifecycle cases required: " + key)
    else:
        require(q.get("connected_refusal_gate_pass") is True and q.get("phase_case_count") == 6
                and q.get("genuine_name_refusal_messages") == 6 and q.get("profile_storage_rows_unchanged") is True
                and q.get("no_backpack_rows") is True, "All six unchanged name refusals required")


def verify_lane(name, work, addon_sha, addon_version, source_root, client_lock):
    manifest_path = work / "evidence/manifest.json"
    result = json.loads(manifest_path.read_text())
    sources = {n: {"size": (source_root / n).stat().st_size, "sha256": digest(source_root / n)} for n in PROBE_FILES}
    validate_contract(name, result, addon_sha, sources, client_lock)
    for phase in result["phases"]:
        environment = json.loads(safe_file(work, "plugins/DollyConnectedProbe/"
                                          + phase["phase"] + "-environment.json").read_text())
        require(environment == {"phase": phase["phase"], "pid": phase["server_pid"],
                                "core": "4.1.83", "addon": addon_version,
                                "server": "1.21.11-132-c5eb079 (MC: 1.21.11)",
                                "dolly_class": "io.ncbpfluffybear.fluffymachines.items.tools.Dolly"},
                "Native environment differs from the launched phase and exact built plugin")
    proofs = result.get("proof_files")
    require(type(proofs) is dict and proofs, "Complete proof file index required")
    actual_paths = {str(p.relative_to(work))
                    for folder in (work / "plugins/DollyConnectedProbe", work / "evidence")
                    for p in folder.rglob("*") if p.is_file() and p.name != "manifest.json"}
    require(set(proofs) == actual_paths, "Proof index must cover every retained native file exactly")
    for rel, pin in proofs.items():
        file = safe_file(work, rel)
        require(type(pin) is dict and file.stat().st_size == pin.get("size")
                and digest(file) == pin.get("sha256"), "Retained proof file differs: " + rel)
    helper = safe_file(work, "plugins/DollyConnectedProbe.jar")
    require(helper.stat().st_size == result.get("helper", {}).get("size")
            and digest(helper) == result["helper"].get("sha256"), "Exact native helper binary required")
    sys.path.insert(0, str(source_root))
    try:
        spec = importlib.util.spec_from_file_location("dolly_" + name + "_receipt_reader", source_root / "run_probe.py")
        reader = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(reader)
        for phase in result["phases"]:
            label = phase["phase"]
            for suffix, field in ((".log", "log_sha256"), ("-client.log", "client_log_sha256"),
                                  ("-client.jsonl", "wire_sha256")):
                require(digest(safe_file(work, "evidence/" + label + suffix)) == phase.get(field),
                        "Phase log or wire digest differs from the known relative evidence file")
            require(not reader.log_check(safe_file(work, "evidence/" + label + ".log")),
                    "Retained server log reports a native plugin/storage/fixture error")
        recomputed = reader.qualify(work, CASES[name], result, write_derived=False)
    finally:
        sys.path.pop(0)
    require(recomputed == result["qualification"], "Raw connected receipts do not reproduce the recorded qualification")
    require(all(digest(safe_file(work, rel)) == pin["sha256"] for rel, pin in proofs.items()),
            "Read-only qualification changed retained evidence")
    return {"name": name, "root": str(work.resolve()), "manifest": "evidence/manifest.json",
            "manifest_sha256": digest(manifest_path), "proof_files": len(proofs),
            "helper_sha256": digest(helper), "qualification": result["qualification"]}


def main():
    root = Path(__file__).resolve().parent
    head = git("rev-parse", "HEAD")
    require(head == os.environ.get("GITHUB_SHA") and not git("status", "--porcelain", "--untracked-files=no"),
            "Connected CI requires the clean exact source checkout")
    paths = git("ls-files", "scripts/runtime/dolly").splitlines()
    require(paths and all(Path(p).is_file() for p in paths), "Tracked connected test sources required")
    sources = {p: digest(p) for p in paths}
    node = subprocess.check_output(["node", "--version"], text=True).strip()
    require(re.fullmatch(r"v[0-9]+\.[0-9]+\.[0-9]+", node) is not None
            and int(node[1:].split(".")[0]) >= 22, "Pinned client needs Node22 or newer")
    inputs = json.loads(Path(".native-inputs/inputs.json").read_text())
    require(inputs.get("result") == "PASS", "Verified native input manifest required")
    paper = Path(inputs["paper"]["1.21.11"]["path"]).resolve()
    core = Path(".native-inputs/Slimefun-Legacy4.1.83.jar").resolve()
    addon = (Path("target") / os.environ["OUTPUT_NAME"]).resolve()
    require(digest(paper) == PINS["paper"] and digest(core) == PINS["core"], "Pinned Paper132/core83 required")
    addon_sha = digest(addon)
    with zipfile.ZipFile(addon) as jar:
        require(jar.testzip() is None, "Candidate addon ZIP integrity failed")
        versions = [line.split(":", 1)[1].strip().strip("'\"")
                    for line in jar.read("plugin.yml").decode().splitlines() if line.startswith("version:")]
        require(len(versions) == 1 and versions[0], "One actual addon version required")
        addon_version = versions[0]
    client = root / "client"
    client_lock = {p: digest(client / p) for p in ("package.json", "package-lock.json")}
    destination = Path(".native-dolly")
    require(not destination.exists(), "Refusing stale connected results")
    destination.mkdir()
    receipt = {"schema": 1, "result": "INCOMPLETE", "source_commit": head,
               "source_tree": git("rev-parse", "HEAD^{tree}"),
               "build_api_core_commit": git("-C", ".deps/Slimefun-Legacy", "rev-parse", "HEAD"),
               "runtime_core_source": "07999236e2a66a55fb4fb510c869afc3f19194b4",
               "addon_sha256": addon_sha, "addon_size": addon.stat().st_size,
               "paper_sha256": digest(paper), "core_sha256": digest(core), "node_version": node,
               "npm_version": subprocess.check_output(["npm", "--version"], text=True).strip(),
               "addon_version": addon_version,
               "sources": sources, "client_lock": client_lock, "lanes": [],
               "scope": "Connected Paper132 ordinary reuse and unchanged-name refusals with normal shutdown; no hard-crash or Folia claim"}
    def save():
        (destination / "source.json").write_text(json.dumps(receipt, indent=2) + "\n")
    save()
    for name in ("reuse", "names"):
        work = (destination / name).resolve()
        subprocess.run(["python3", str(root / name / "run_probe.py"),
                        "--paper", str(paper), "--core", str(core), "--addon", str(addon),
                        "--expected-addon-sha256", addon_sha,
                        "--java-home", os.environ["JAVA_HOME"],
                        "--runtime-template", str(Path(".native-backpacks/1.21.11").resolve()),
                        "--client-dir", str(client), "--lock-source", str(client), "--work-dir", str(work)], check=True)
        receipt["lanes"].append(verify_lane(name, work, addon_sha, addon_version, root / name, client_lock))
        save()
    require(git("rev-parse", "HEAD") == head and not git("status", "--porcelain", "--untracked-files=no")
            and {p: digest(p) for p in paths} == sources and digest(addon) == addon_sha
            and digest(paper) == PINS["paper"] and digest(core) == PINS["core"],
            "Source or binary bytes changed during verification")
    receipt["result"] = "PASS"
    save()


if __name__ == "__main__":
    main()
