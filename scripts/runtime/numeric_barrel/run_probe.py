#!/usr/bin/env python3
"""Reuse verified Paper runtime assets in an isolated three-boot Barrel/Doctor pair."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import zipfile

from phase_guard import FLAT_SETTINGS, verify_phase


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("runtime-template", "work-dir", "core", "addon", "java"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("--timeout", type=int, default=300)
    args = parser.parse_args()
    work = args.work_dir.resolve()
    if work.exists():
        parser.error("Use a fresh disposable work directory")
    template = args.runtime_template.resolve()
    source_manifest = json.loads((template / "evidence/manifest.json").read_text())
    server = template / "server.jar"
    if source_manifest.get("result") != "PASS" or hashlib.sha256(server.read_bytes()).hexdigest() != source_manifest["inputs"]["paper"]["sha256"]:
        raise AssertionError("Runtime template does not bind to its passed Paper input")
    work.mkdir(parents=True)
    shutil.copy2(server, work / "server.jar")
    for name in ("cache", "libraries", "versions"):
        if (template / name).is_dir():
            shutil.copytree(template / name, work / name)
    plugins = work / "plugins"
    plugins.mkdir()
    shutil.copy2(args.core, plugins / "Slimefun-Legacy.jar")
    shutil.copy2(args.addon, plugins / "FluffyMachines.jar")
    core_data = plugins / "Slimefun"
    core_data.mkdir()
    (core_data / "item-models.yml").write_text("STEEL_INGOT: 0\n")
    (core_data / "configSFLAddons.yml").write_text("resource-pack:\n  enabled: false\n  ownership-mode: external\n")
    (core_data / "config.yml").write_text(
        "options:\n  auto-update: false\n  auto-save-delay-in-minutes: 10\n"
        "stability:\n  item-doctor:\n    repair-chunks-on-load: false\n    repair-opened-inventories: false\n")
    (plugins / "FluffyMachines").mkdir()
    (plugins / "FluffyMachines/config.yml").write_text("options:\n  auto-update: false\n")
    (plugins / "bStats").mkdir()
    (plugins / "bStats/config.yml").write_text("enabled: false\n")
    (work / "eula.txt").write_text("eula=true\n")
    (work / "server.properties").write_text(
        "server-ip=127.0.0.1\nserver-port=0\nonline-mode=false\nenforce-secure-profile=false\n"
        "level-type=minecraft:flat\ngenerate-structures=false\nview-distance=2\nsimulation-distance=2\n"
        f"generator-settings={FLAT_SETTINGS}\n"
        "spawn-protection=0\npause-when-empty-seconds=-1\nmax-tick-time=120000\nenable-rcon=false\nenable-query=false\n")
    source = Path(__file__).with_name("NativeNumericBarrelProbe.java")
    classes = work / "classes"
    classes.mkdir()
    libraries = sorted({p.resolve() for name in ("libraries", "versions") for p in (work / name).rglob("*.jar")})
    if not libraries:
        raise AssertionError("Verified Paper API/runtime libraries missing")
    arguments = ["--release", "21", "-encoding", "UTF-8", "-cp",
                 os.pathsep.join(map(str, [args.core.resolve(), args.addon.resolve(), *libraries])),
                 "-d", str(classes), str(source.resolve())]
    argfile = work / "javac.args"
    argfile.write_text("\n".join(json.dumps(argument) for argument in arguments))
    subprocess.run([str(args.java.resolve().with_name("javac")), "@" + str(argfile)], check=True)
    with zipfile.ZipFile(plugins / "NativeNumericBarrelProbe.jar", "w", zipfile.ZIP_DEFLATED) as jar:
        for compiled in classes.rglob("*.class"):
            jar.write(compiled, compiled.relative_to(classes))
        jar.writestr("plugin.yml", 'name: NativeNumericBarrelProbe\nversion: 1.0\n'
                     'main: verification.NativeNumericBarrelProbe\napi-version: "1.21"\n'
                     'depend: [Slimefun, FluffyMachines]\n')
    evidence = {name: hashlib.sha256(path.read_bytes()).hexdigest() for name, path in {
        "paper": work / "server.jar", "core": args.core, "addon": args.addon, "probe": source}.items()}
    evidence["phases"] = {}
    evidence_path = work / "numeric-evidence.json"
    for phase in ("seed", "apply", "verify"):
        result = plugins / "NativeNumericBarrelProbe" / ("results-" + phase + ".txt")
        if result.exists():
            raise AssertionError("Refusing stale phase receipt")
        command = [str(args.java.resolve()), "-Xms256M", "-Xmx1G", "-XX:ActiveProcessorCount=2",
                   "-Dterminal.jline=false", "-Dterminal.ansi=false", "-Dfluffy.numeric.probe=disposable",
                   "-Dfluffy.numeric.phase=" + phase, "-jar", "server.jar", "--nogui"]
        log = work / ("numeric-" + phase + ".log")
        if log.exists():
            raise AssertionError("Refusing stale phase console")
        with log.open("x") as output:
            process = subprocess.Popen(command, cwd=work, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT)
            try:
                code = process.wait(timeout=args.timeout)
            except subprocess.TimeoutExpired:
                process.terminate()
                try:
                    process.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=20)
                raise
        if code or not result.is_file():
            print("\n".join(log.read_text(errors="replace").splitlines()[-100:]))
            raise AssertionError("Native numeric Barrel phase failed: " + phase)
        report = result.read_text()
        print(report, flush=True)
        verify_phase(phase, report, log.read_text(errors="replace"))
        evidence["phases"][phase] = report
        evidence_path.write_text(json.dumps(evidence, indent=2) + "\n")
    evidence["result"] = "PASS"
    evidence_path.write_text(json.dumps(evidence, indent=2) + "\n")


if __name__ == "__main__":
    main()
