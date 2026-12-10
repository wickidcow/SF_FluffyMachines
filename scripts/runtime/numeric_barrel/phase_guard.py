"""Fail closed on dirty native numeric Barrel evidence."""
import json
import re

FLAT_SETTINGS = json.dumps({
    "biome": "minecraft:plains",
    "layers": [{"block": "minecraft:bedrock", "height": 1},
               {"block": "minecraft:dirt", "height": 2},
               {"block": "minecraft:grass_block", "height": 1}],
    "features": False, "lakes": False, "structure_overrides": [],
}, separators=(",", ":"))


def verify_phase(phase, report, console):
    if phase not in ("seed", "apply", "verify"):
        raise AssertionError("Unknown numeric Barrel phase")
    expected = (f"PASS {phase}: native Barrel/MiniBarrel private group, occupied outputs, "
                "zero reserve, full reserve, custom metadata, display and restart\nfailures: 0\n")
    if report != expected:
        raise AssertionError("Invalid or ambiguous numeric Barrel receipt: " + phase)
    if re.search(r"\b(?:ERROR|FATAL)\]:|No key layers in MapLike|watchdog|NoSuchMethodError|NoClassDefFoundError|VerifyError|LinkageError", console, re.IGNORECASE):
        raise AssertionError("Critical numeric Barrel console diagnostic: " + phase)
    boot = re.search(r"\bDone \([^\n]+\)!", console)
    stop = re.search(r"\bStopping server\b", console)
    if not boot or not stop or stop.start() <= boot.end():
        raise AssertionError("Missing ordered native boot/shutdown: " + phase)
