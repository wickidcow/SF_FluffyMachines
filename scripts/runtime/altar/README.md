# Native SoulJars altar output admission

This disposable test invokes the actual registered `AUTO_ANCIENT_ALTAR` ticker
with unchanged FluffyMachines, Slimefun and SoulJars JARs. It checks whether the
complete recipe output fits before the machine spends 128 joules or consumes
one item from each of its nine input slots. The production fix routes the
filled SoulJar recipe through the same `craft` admission check already used by
the altar's other recipes.

## Reproduced loss and controls

The faulty source accepts a partly filled output slot containing an incompatible
item. Its preliminary check only sees free stack capacity, so the SoulJars path
consumes all nine ingredients and 128 joules, then produces no broken spawner.
The native baseline records exactly this failure. A completely full output is
already refused by the preliminary check and is a separate control.

The fixture exercises these eight cases with real registered recipe items:

| Case | Required behavior |
| --- | --- |
| Filled SoulJar, incompatible partial output | Preserve all ingredients, output slots and 128 J |
| Filled SoulJar, completely full output | Preserve all ingredients, output slots and 128 J |
| Filled SoulJar, empty output | Consume one of each ingredient and 128 J; produce the registered zombie broken spawner |
| Filled SoulJar, only 127 J | Preserve all ingredients, output slots and energy |
| Filled SoulJar, compatible partial output | Consume one of each ingredient and 128 J; add exactly one matching broken spawner |
| Ordinary SoulJar recipe, incompatible partial output | Preserve all ingredients, output slots and 128 J |
| Ordinary SoulJar recipe, empty output | Consume one of each ingredient and 128 J; produce the registered SoulJar |
| Filled SoulJar, invalid pedestal recipe | Preserve all ingredients, output slots and 128 J |

Every case compares the complete 54-slot machine menu and an unrelated 27-slot
chest, including native item amounts, typed PDC and slot order. The fixture also
checks the surrounding block states, registered recipe templates, authoritative
menu identity and saved settings. After a normal shutdown, a separate JVM checks
all eight persisted fixtures without repeating their operations. Typed native
NBT comparisons ignore only compound-entry ordering; tag types, primitive
values, arrays, ordered lists, components and every PDC field remain exact.

## Dependency order and scope

The diagnostic plugin depends on Slimefun and SoulJars and loads before
FluffyMachines. It waits until normal plugin startup has finished before running
the fixture. This creates an explicit, valid dependency order in which the
production `Constants.isSoulJarsInstalled` flag is naturally true. No production
descriptor, static flag or class is patched. The receipt verifies the observed
enable order and actual registered altar and recipe identities.

This setup proves behavior when the existing SoulJars integration is enabled;
it does not claim that FluffyMachines' current descriptor guarantees that order
on every installation. Ambient altar ticking is paused for the isolated test
locations, and the real ticker runs on the Paper owner thread. Connected-player
interaction, concurrent third-party callbacks, crash recovery and Folia
scheduling are outside this fixture's scope.

## Running and acceptance

Use checksum-verified JARs and a new disposable directory:

```bash
python3 scripts/runtime/altar/run_probe.py \
  --paper /absolute/path/to/paper.jar \
  --core /absolute/path/to/Slimefun-Legacy.jar \
  --addon /absolute/path/to/SF_FluffyMachines.jar \
  --souljars /absolute/path/to/SF_SoulJars.jar \
  --java /absolute/path/to/java \
  --javac /absolute/path/to/javac \
  --work-dir /absolute/path/to/new-altar-fixture \
  --expect fixed
python3 -m unittest discover -s scripts/runtime/altar -p 'test_receipts.py' -v
python3 -O -m unittest discover -s scripts/runtime/altar -p 'test_receipts.py' -v
```

The helper compiles with `--release 21`. Optional `--runtime-template` reuse is
limited to Paper extraction caches with an identical server JAR digest; worlds,
databases and old receipts are never copied. The runner refuses an existing
destination and checks supplied and installed JAR identities before accepting
the result.

Fixed mode requires every operation and restart assertion to pass. Baseline
mode is diagnostic only: it requires exactly the incompatible partial SoulJar
case to fail its energy, menu and input-quantity checks, verifies the observed
nine-item/128-joule loss and absent output from the raw encodings, and requires
every other control and restart assertion to pass. A release gate cannot accept
baseline mode. Missing, duplicated or inconsistent case sets, failed plugin
startup/storage, reused JVM identities, changed binaries and incomplete native
receipts are rejected in normal and optimized Python execution.

## Permanent CI evidence

`verify_ci.py` runs fixed mode on the repository's pinned Paper 1.21.11 and 26.3
inputs against official Slimefun v4.1.83 and the immutable SoulJars v1.0.5 asset
in `souljars-pin.json`. Both runs use the same raw addon JAR built in that job.
The source receipt binds the clean workflow commit and tree, build API commit,
runtime core, addon and dependency hashes, helper and observer sources, logs,
case reports and native item encodings. Raw native comparisons are recomputed
before the source receipt can become `PASS`.

CI retains `.native-altar/source.json`, each lane's `evidence/*` and
`plugins/FluffyAltarProbe/*.json`, including on failure. These two additional
native lanes preserve all ten existing backpack, furnace and energy lanes and
must finish before the raw release artifact is staged. This pinned-core gate
does not substitute for final v84 source-pinned full-stack qualification.
