# AutoCrafter required-quantity native qualification

This disposable fixture drives the actual registered Auto Enhanced Crafting
Table, Auto Armor Forge, and Auto Magic Workbench tickers through their native
Slimefun block data and 54-slot menus. Six constructed recipes are added to each
public `MultiBlockMachine.addRecipe` registry. Production JARs, registered
machines, tickers and menus remain unchanged; no private craft method is invoked.

The Python reader has a separate literal per-attempt quantity, output, energy and
SINGLE-ready table. It checks both Java expectation images and actual images
against that table. A helper mistake cannot become its own acceptance criterion.

## Independent case contract

Each row runs on all three subclasses: **63 operation cases and 63 fresh-JVM
persistence cases**. Unchanged master has exactly 27 declared failing operation
cases. All other operations and all restarts must pass. Candidate mode accepts
no failed assertion.

| Controls per subclass | Required | Expected behavior |
| --- | --- | --- |
| Below / exact / excess / repeated | 2 | Input 1 refuses; 2 and 3 consume 2; repeated input 3 cannot spend the remaining 1 |
| One-item control | 1 | SINGLE consumes 1, creates one output, spends 128 J and closes its latch |
| Full / incompatible partial output | 2 | Both fit refusals preserve inputs, charge and state |
| 127 J / disabled / wrong material | 2 | All refusals conserve the full native image and relevant state |
| Mixed below first / below second / exact / excess / repeated | 2 and 3 | Requirements remain independent; repeated inputs 5 and 7 create two outputs for 256 J |
| Mixed SINGLE/buffered refusal | 1 and 2 | Inputs 1 and 2 retain the existing mixed-mode refusal |
| Mixed buffered recipe | 1 and 2 | Inputs 2 and 2 consume 1 and 2 respectively |
| SINGLE refill refusal | 1 | Refill after success cannot perform another SINGLE craft until rearmed |
| Empty-grid rearm | 1 | Success, refill refusal, empty-grid tick, then refill creates a second output for a total 256 J |
| Cooperative virtual exact / mixed | 2 / 2 and 3 | `VirtualItemHandler.consume` receives exact amounts in slot order and returns detached decremented replacements |

`FAILURE_CONTRACT` declares the exact baseline assertion failures before native
execution. Exact/excess/mixed controls witness quantity loss; repeated controls
also witness excess output/charge; virtual controls witness one-unit callbacks.
Actual failures are never converted into expected negatives after a run.

## Evidence and limits

Ambient tickers for the three machines are paused. The real registered ticker is
invoked on the Paper owner thread. Fixture refill/clear actions are recorded
separately from machine attempts. Public recipes and virtual ingredients belong
to the disposable helper. Every recipe registry is snapshotted and must remain
unchanged. Registry lookup occurs only after the production plugins are enabled.

Each attempt records all 54 machine slots and a separate 27-slot sentinel chest,
exact native item encodings, all nine input amounts, output, charge, SINGLE state
and callback receipts. The reader checks complete typed native trees; only
compound key ordering is ignored. Amount, material, components, PDC types and
unrelated items cannot be normalized away. The 75 surrounding block states and
persisted machine ID/settings are also bound to each case.

Runs use three distinct JVMs: plugin-free bootstrap, operations, and persistence.
Restart waits for both loaded block data and a published menu, then crosses a
two-tick owner-thread preset callback fence. There is no success/content-based
retry. Ordinary `stop` performs all saves; no extra flush is invoked. Database and
world bytes after the first normal stop are copied before restart. Binaries are
checked before and after the run. Stdout goes directly to a file; ending logs are
scanned after process exit and file closure. Known owner-thread, server-task,
chunk-save and storage errors block acceptance even after a helper PASS and zero
exit. Failed directories and their logs/data remain retained and are never reused.

This establishes the supported synthetic public-recipe contract and cooperative
virtual replacement. It does not establish hostile/reentrant callback rollback,
exception/concurrent transaction atomicity, ambient asynchronous scheduling,
connected-player behavior, Folia behavior, arbitrary addon recipes or crash
recovery.

## Running and CI

`run_probe.py` requires exact Paper 1.21.11 build 132 bytes, an explicit addon SHA
and source commit/tree, a pinned core SHA/source, a new work directory and a JDK.
Core commit/version labels must match both embedded `git.properties` source
fields and the actual descriptor. The runtime core descriptor remains pinned to
`4.1.83`; a future core version requires an explicit reviewed contract change and
fresh proof. Baseline mode additionally pins addon version `26.2.26`, unchanged
master `432d1b48f94e905d2e6da55e00b863e9ca74e1ef`, raw addon SHA
`b1d8f2b41471e502d332afb4661e86e2cca17560c564f2784c522c7d9abe34fc`, and immutable
published v83. Baseline mode cannot override that version or borrow a candidate
POM. Candidate mode uses the same literal quantity, state and callback oracles and
requires every case assertion to pass. Exact additional core pairings use `--expected-core-sha256` and
`--core-source-commit`, with their actual bytes/embedded identity recorded.

Fixed mode requires `--expected-addon-version` from the reviewed release contract
and `--addon-source-pom` from the exact source checkout. The literal version must
agree with the FluffyMachines project POM, the supplied raw JAR's single
`plugin.yml` version, and both native runtime reports. The runner retains and
hashes the source POM before boot and checks it again before final acceptance.
Neither the raw descriptor nor a successful runtime report can choose its own
expected version. Old `26.2.26` proof therefore cannot qualify `26.2.27`.

CI runs normal and optimized Python rejection tests, then `verify_ci.py` against
the same-job raw addon and immutable v83/Paper132. The wrapper binds clean source
commit/tree, build API core source, actual runtime core identity, raw inputs,
compiled helper, all probe/observer sources, ending logs, raw reports and saved
normal-stop images. It reads the independent expected addon version from the
reviewed workflow's `LEGACY_ARTIFACT_VERSION`, requires the source POM and raw
descriptor to agree, and records that contract in both source and native receipts.
It independently rereads the retained POM and every operation/restart image before
accepting. Evidence uploads run even after failure. Existing native gates remain
required. Historical receipts keep their original source, readers and version
pins; this contract does not relabel or replace them.

## Recovered baseline provenance

The initial authoritative `fixture/` files came from
`autocrafter-quantity-baseline-evidence.tar.gz` (1,203,103 bytes), SHA256
`f93c130431f9120ee5a9f6f0cda623de59383fe061ff8db9553501bbe17d22a6`; original
manifest SHA256
`a39f2fc2ccd121bb1b68692b8e2d9927174b422847318e99df189f948d158a77`.
Their reader/source/input/log/raw receipts were requalified before derivation.
That ten-case baseline and its older addon remain separate historical evidence;
they are not relabelled as the expanded current-master baseline. Historical
generation scripts were not used as authoritative source.
