# Native Superheated Furnace capacity regression

This focused probe invokes the registered production `SUPERHEATED_FURNACE`
`BlockTicker` on real Paper blocks, `BlockMenu` inventories, and the core's SQLite
storage. The callback is invoked explicitly on Paper's main thread while ambient
ticks for this item are paused. It contains no alternative furnace implementation.

The 17 cases cover ordinary copper dust/ingot, gold 4K and vanilla iron inputs;
initial type registration; the existing strict `stored + amount < 138240`
boundary; full and already-overfull reserves; signed-integer addition overflow;
different metals; and vanilla iron with custom metadata. Rejected input is
compared using complete native serialized bytes. The Slimefun fixtures include
typed long/byte-array PDC and Adventure lore insertion metadata. Both unrelated
output slots and registered input templates must remain unchanged.
Output-slot expectations are immutable byte preimages captured before the tick,
so an in-place mutation cannot alter both the expected and observed values.

Counters are deliberately seeded through the real block-data API to model those
saved states. They are controlled fixtures, not a historical player world or a
claim that the probe physically deposited 138,240 items. Successful deposits keep
the furnace's existing conversion to its aggregate count. The metadata guarantee
applies to rejected input, untouched outputs, and canonical templates.

After the first server stops normally, a second JVM loads all 17 observed fixture
states from the same saved world. It checks the machine identity, reserve, metal,
input, and both output slots before and after another real production tick.
Baseline restart checks preserve the *observed buggy results*; they do not label
the baseline's incorrect quantities as correct capacity behavior.
The original `restart-fixtures.json` is copied into the evidence directory and
hashed before the read JVM; both copies must retain that hash afterward.

## Run

Supply independently verified server, core and addon binaries. A complete JDK is
required; the probe compiles with Java 21 target. `--java` chooses the runtime and
`--javac` may point to a separate complete compiler.

```sh
python3 scripts/runtime/superheated_furnace/run_probe.py \
  --paper /tmp/paper.jar --core /tmp/Slimefun.jar --addon /tmp/FluffyMachines.jar \
  --java "$JAVA_HOME/bin/java" --expect fixed \
  --work-dir /tmp/fluffy-furnace-candidate
```

Use `--expect baseline` with the original official FluffyMachines 26.2.25 JAR.
The baseline must reproduce exactly seven named regressions, including their
exact counter mutations and consumed inputs; its ten ordinary controls and all
17 restart comparisons must pass. Setup exceptions, absent cases, arbitrary
corruption, malformed receipts and plugin failures do not qualify as a baseline
reproduction. `fixed` requires every case and restart comparison to pass.

`--runtime-template PREVIOUS_WORK_DIR` copies only `cache`, `libraries` and
`versions`, after verifying the identical server JAR. Worlds, inventories and
plugin data are always fresh. Existing work directories are refused. The local
test server accepts the EULA, binds to loopback, disables updates and bStats, and
uses an available port. No production server or player data is accessed.

`evidence/manifest.json` retains supplied binary hashes, the exact production
furnace class hash, helper source/JAR hashes, fresh run token, native receipts,
log hashes and normal exits. `transfers.json` and `restart.json` retain individual
observations, including native input bytes and distinct JVM process IDs. The
validator independently recomputes the input and counter facts. Its unit tests
use explicitly synthetic receipts and are not native execution evidence.

The native helper also hashes the actual loaded core and furnace class code-source
JARs and class resources. Direct code sources must match the supplied bytes and
sizes. On Paper 1.21.11, which remaps plugins, the original installed bytes must
still match the supplied input and Paper's freshly generated source-SHA-256 index
must map that exact original hash to the observed remapped file. Loaded JAR/class
hashes are checked against their actual files; the remap index and its mapping
identity are retained and must remain unchanged through restart. Remapped bytes
are reported separately and are never labelled identical to the supplied JAR.

The existing build workflow runs the candidate checks on its already-pinned
Paper 1.21.11 and 26.3 inputs against the immutable official v4.1.83 core. It
retains a separate source receipt linking the clean same-job Git commit/tree,
build API revision, built addon hash, loaded runtime hashes and both native
manifests. This is workflow/build provenance: the addon currently has no embedded
Git revision. A local dirty-worktree candidate is artifact-level development
evidence and does not establish a source-pinned release build.

This establishes the tested Paper/core/addon capacity and ordinary restart
behavior. It does not establish Folia admission, asynchronous scheduler safety,
complete Foundry multiblock assembly, player interactions, crash recovery,
cosmetic-stand removal, or cancelled item-spawn accounting in the break handler.
Negative reserves, invalid amounts and arithmetic guard boundaries additionally
have focused Java policy tests. The native type-null case here exercises normal
registration; it does not establish malformed null-type storage recovery.
