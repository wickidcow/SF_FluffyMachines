# Native energy conservation regression

This disposable helper invokes the actual registered `WATER_SPRINKLER` and
`ADVANCED_CHARGING_BENCH`, `AUTO_TABLE_SAW` and `AUTO_CRAFTING_TABLE` tickers against supplied, unchanged core and addon JARs.
It writes real machine data and inventories, stops the server normally, starts
a separate JVM, and verifies the persisted energy, upgrade tier, crops, block
states, item metadata, amounts and slot order.

The helper runs only in its newly created loopback test server. It never patches
production classes, publishes a fixture JAR, changes the supplied binaries, or
loads an operator's world. Ambient ticking of these four machine types is paused
before the isolated fixtures are loaded. The registered ticker is then invoked
directly on the Paper owner thread. This is not proof of Folia scheduling,
concurrent energy-network allocation, live player interaction, or crash recovery.

## Behavior cases

The six sprinkler cases have two or three wheat crops and 15, 16 or 32 joules.
`randomTickSpeed` is zero and the supported success setting is temporarily set to
one, then restored. An attempt costs the existing 16 joules per crop. Crops are
tested in the real scan order; the entire 5 × 3 × 5 block area and native machine
menu are also compared, including unrelated blocks and menu slots.

| Case | Expected item/crop change | Expected remaining energy |
| --- | --- | --- |
| 2 or 3 crops, 15 J | No growth | 15 J |
| 2 or 3 crops, 16 J | First crop grows once | 0 J |
| 2 crops, 32 J | Both crops grow once | 0 J |
| 3 crops, 32 J | First two crops grow once | 0 J |
| Tier 1 bench, 20 J | Registered jetpack gains 10 charge | 0 J |
| Tier 0 bench, 10 J, after tier 1 | Jetpack gains 5 charge | 0 J |
| Tier 0 bench, 20 J | Jetpack gains 5 charge | 10 J |
| Tier 1 bench, 10 J, after tier 0 | No item change | 10 J |

Every bench is a distinct physical location using the same registered addon
item. Its saved tier is set through the public block-data API. No private field
is changed. Each menu contains a real rechargeable Slimefun jetpack with typed
STRING, LONG and BYTE_ARRAY PDC and an unrelated dirt stack of 13 items. The
expected successful charge uses that item's public `Rechargeable` method as the
native metadata oracle.

Fixed-mode testing adds four refusal cases: absent, noninteger, negative and
greater-than-100 saved tiers. Each fixture stages a historical stored energy
string of `2000` through the public data container. This is deliberately above
the invalid tier-101 operation's cost, so insufficient funds cannot accidentally
make the range refusal pass. It is not a claim that a regulator normally assigns
that amount. The tick must preserve the exact energy string, absent/invalid tier,
whole native menu bytes, world state and existing capacity/consumption bridge.
Each of these four fixtures is also checked after the fresh JVM restart.

Four high-tier startup cases cover tiers 12 and 100, each starting with either
zero or 128 joules. An actual valid low-tier tick establishes the default shared
capacity of 128 without reflection or private-field writes. An unfunded high-tier
tick must preserve energy and items while advertising its valid capacity. The
test then calls the real public `addCharge` API to reach the local operation cost
and invokes the actual ticker again. Tier 12 must accept 130 joules and add 65
item charge; tier 100 must accept 1010 joules and add 505 item charge, each leaving
zero machine energy. These cases use the registered `BIG_PORTABLE_CHARGER` with
1024 capacity, avoiding item saturation that could hide the expected increment.

After all 32 stored fixtures have been checked in a fresh JVM, the two initially
empty high-tier fixtures perform another public refill and ticker cycle. Their
full expected menus are compared against the native after-images, including the
second exact item-charge increment. These explicit new operations are recorded
separately from the passive restart snapshots. A low-tier warmup again establishes
the default bridge between cases; no raw energy write is used to make a high-tier
refill succeed. This guards the admission-order regression where a 128-joule
default capacity otherwise prevents a tier-12 or higher bench from ever funding
the tick that updates its capacity. It does not resolve distinct simultaneous
per-location capacities or prove actual regulator allocation.

## Crafting-budget cases

The actual table-saw and crafting-table tickers each run seven cases with a
registered vanilla oak-log recipe: 127 J (insufficient), exactly 128 J, two ticks
sharing a single 128 J budget, three ticks sharing 256 J, incompatible full output,
disabled machine and invalid recipe input. Every successful operation consumes
one log and must debit 128 J. The saw produces eight oak planks and the crafting
table four. Work stops when its local budget cannot fund another operation;
refused work changes neither energy nor inventory.

Each of the 14 fixtures checks the complete 54-slot native menu after every tick,
not just the input/output counts. A separate valid output slot carries 13 emeralds
with an owner STRING and a LONG larger than the exact integer range of a double.
That unrelated stack must remain byte-identical. The crafting key is created by
the real `AutoCraftingTable.createKeyItem` method, and the real menu preset is
initialized after setting the saved enabled state, so normal GUI rebuilding on
restart is part of the fixture setup. No regenerated GUI border is used to hold
foreign items. All 14 full menus, enabled states, energy values and surrounding
blocks are checked again after the independent JVM restart. The observer yields
for two owner ticks after native menu loading before taking the restart snapshot:
core schedules the location-owned preset initialization separately from publishing
the loaded menu. This waits behind queued lifecycle callbacks, without changing
any slot or polling for a desired item value; the complete menu assertion remains
unchanged.

These checks preserve the existing recipe and virtual-menu callback semantics.
They do not claim atomic rollback of arbitrary third-party consumption/insertion
callbacks, concurrent energy-network allocation, or connected-player behavior.

## Modes and acceptance

`--expect fixed` is the release gate. All 32 behavior cases, all 32 passive
restart cases, and both active high-tier refill cases after restart must pass.
Missing, duplicated or unexpected cases, empty/inconsistent
assertions, a reused process ID, plugin failures, changed inputs, or a partial
restart are rejected. Tests for this rejection contract run with both ordinary
Python and `python -O`.

`--expect baseline` is only a regression witness for the unchanged faulty source.
It requires exactly the original ten cases: five positive controls and these
five failures, plus ten successful restart cases:

- `sprinkler-2-crops-16j`
- `sprinkler-3-crops-16j`
- `sprinkler-3-crops-32j`
- `bench-low-after-high`
- `bench-high-after-low`

Baseline mode does not run the invalid-tier or high-tier acceptance controls and
does not describe its addon as fixed. A candidate release must never use baseline
mode as a successful behavior gate.

`--expect crafting-baseline` is a separate diagnostic for the source that already
passes the 18 sprinkler/bench cases but still crafts without paying. It runs the
same 32/34 fixture as fixed mode and requires exactly six failures: the funded
single and repeated crafting cases for both machines. It additionally verifies
actual log consumption and increasing plank output at each tick while the exact
initial energy remains unchanged. The eight crafting refusal controls, all 18
sprinkler/bench controls and all 34 restart controls must pass. This mode cannot
be accepted by the fixed release gate.

The recorded shared `getCapacity()` values remain a diagnostic. On older cores
such as v4.1.83, `EnergyNetComponent.getCapacityLong()` has no location argument;
different physical benches still cannot report independent upgrade capacities
through that interface. The retained no-argument bridge preserves high-tier
startup and the earlier per-tick cost repair, but does not fix mixed-tier
regulator allocation on those cores. Changing a global maximum and clamping a
later per-location write could discard energy that the regulator already
allocated, so it is not a substitute for the paired API and allocation proof.

## Paired location-aware capacity

The bench also implements the two location-aware hooks introduced by
[Slimefun Legacy #691](https://github.com/wickidcow/Slimefun-Legacy/pull/691):
`getCapacityLong(Location, ASlimefunDataContainer)` and
`isChargeable(Location, ASlimefunDataContainer)`. Both use only the supplied
container's saved tier, with no cache lookup or shared last-ticked tier. A loaded,
nonremoved tier from 0 through 100 has capacity `128 * (tier + 1)` joules.
Missing, unreadable, out-of-range, unloaded or removed data exposes zero capacity
and is not chargeable. These reads never normalize or rewrite a saved tier or
historical energy string. An upgrade is visible to the next local-capacity read
without first ticking that bench.

The methods omit `@Override` so the same source can compile against older API
versions. The no-argument capacity/consumption bridge is retained for those
versions; modern allocation must use the paired location-aware core routes.
`AdvancedChargingBenchLocationCapacityTest` exercises the production hooks and
tick admission with controlled storage and a real in-memory data container.
It does not replace native allocation or restart acceptance.

The paired native fixture lives in Slimefun Legacy at
`scripts/runtime/energy_location_capacity`. Its fixed mode requires the actual
registered bench override, both mixed-tier tick orders, uniform-tier controls,
historical consumer/source balances, exact item-charge costs, complete typed
menus, and passive plus active replay after a new JVM starts. The original
older-core baseline remains a separate witness with three known failures.
Qualification must name the exact paired core/addon sources and JAR hashes;
passing this addon's older-core energy fixture alone cannot qualify the new
regulator-capacity behavior.

Invalid-tier cases check raw stored energy separately from the public readable
charge. An older core reads the preserved 2,000 J; the paired location-aware
core exposes zero usable charge for an invalid tier while retaining the exact
saved `2000` string. Both contracts require unchanged storage and menus before
and after the tick and a fresh JVM restart. The harness records which public
core admission API is present; receipt validation rejects changed raw balances,
wrong read values, or inconsistent API modes across those four cases.

## Running

Use checksum-verified input JARs and a new, disposable destination:

```bash
python3 scripts/runtime/energy/run_probe.py \
  --paper /absolute/path/to/paper.jar \
  --core /absolute/path/to/Slimefun-Legacy.jar \
  --addon /absolute/path/to/SF_FluffyMachines.jar \
  --java /absolute/path/to/java \
  --javac /absolute/path/to/javac \
  --work-dir /absolute/path/to/new-energy-fixture \
  --expect fixed
python3 -m unittest scripts.test_energy_probe -v
python3 -O -m unittest scripts.test_energy_probe -v
```

Compilation uses `--release 21`. An optional `--runtime-template` copies only
Paper's `cache`, `libraries` and `versions` after matching the server JAR digest.
It does not copy worlds, plugin databases, helper outputs, or existing fixture
receipts. Supplied binaries are CRC-checked and SHA-256 checked before and after
the run. Network settings honor only an already configured credentials-free
proxy; no new endpoint or authentication is introduced. Telemetry stays disabled.

## Evidence and CI binding

Retain `evidence/*` and `plugins/FluffyEnergyProbe/*.json`, including the input and
helper identities, all three server logs, exact case reports, persisted fixture
state, both native persistence encoding streams and the active refill after-images.
The manifest binds all four helper
source files by SHA-256. Typed NBT comparisons retain DataVersion, all tag types,
primitive values and bits, arrays, ordered lists, components and every PDC field.
Only NBT compound-entry ordering is unordered; no item or production data is
rewritten by this observer. Raw byte hashes and byte equality remain recorded.

The repository workflow runs fixed mode for the existing pinned minimum
Paper 1.21.11 and current stable Paper 26.3 inputs against official v4.1.83, using
the same candidate JAR that will be uploaded. All existing native lanes remain.
The additional `.native-energy/source.json` receipt binds the clean exact
workflow HEAD/tree, candidate and core JAR hashes, Paper pins, helper source
hashes, successful 32/34 receipts, native logs and original persisted fixture
encodings. Identities must remain unchanged after both runs. Evidence is uploaded
even on failure, and successful energy gates precede raw artifact publication.
Cache reuse still creates new worlds and databases.
