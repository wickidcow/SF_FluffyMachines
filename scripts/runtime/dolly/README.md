# Connected Dolly preservation regression

These disposable loopback tests use real connected Minecraft 1.21.11 clients,
the registered Dolly handler, complete native item encodings and separate JVMs.
Paper 1.21.11-132 and official Slimefun Legacy 4.1.83 are pinned by SHA-256.
The addon is the exact JAR built by the current workflow checkout.

## Coverage

The `reuse` lane checks a single chest, an equal-name/equal-lock double chest,
and an off-hand trapped chest with an independent main-hand sentinel. Each
actor completes pickup, cold placement, empty-Dolly refusal, bound reuse,
return placement and a passive restart check across six fresh JVMs. Actual
cold asynchronous completions and the original storage UUID, owner and one
allocation are required. Every player, ender, sentinel and backing slot is
compared, along with both physical chest halves and the bounded world.

Cold cache state alone does not prove an asynchronous callback: the real
database future can finish before the handler attaches its continuation.
The three cold placement/reuse stages therefore arm a causal barrier in the
disposable server's existing fixed read pool. Each reader runs a bounded
latch task; the server thread polls readiness without waiting. Only once
every reader is held does the real client receive permission to click. The
MONITOR receipt must show the unchanged cold cache, an actual pending Dolly
operation and a newly queued read. Release occurs on a later server tick,
then the ordinary handler must finish and preserve all original item,
inventory, world and restart checks. The executor, cache and future are not
replaced, and no production scheduling or storage code changes.

The fixture expires unsuccessful arming/interactions after 20 seconds, each
worker has an independent 30-second escape, and failure or shutdown releases
every latch. Raw evidence includes worker entry/exit counts, distinct reader
threads, queue depths and tick/monotonic ordering. Timeout, cleanup release,
partial occupancy or observer-only delay cannot qualify. All nine causal
barriers are required by both the native reader and final CI wrapper.

The `names` lane checks both possible clicked halves of an unequally named
double chest and a rich custom name that the legacy string cannot represent.
It requires actual production refusal messages and identical source/player
state before and after normal shutdown, with no Dolly binding or backpack
allocation. Both phases use actual connected clicks. Unchanged state without
the observed production refusal cannot pass.

The reproduced baseline moved an unequal-name double chest successfully but
overwrote its secondary custom name with the primary name. The production
guard now simulates the exact existing legacy-string restore on detached
public chest snapshots before pickup. A name that cannot survive that format
is refused without changing the chest. The storage format, item identities
and existing lock checks remain unchanged.

## Reproducibility and evidence

`verify_ci.py` binds the clean commit/tree, built addon digest, build API core,
runtime core, helper sources and binary, client lock, Node/npm versions and
per-phase runtime identities. It requires all cases, all fresh processes,
normal client/server exits and literal `PASS`; an asynchronous-pending result
or a case subset cannot qualify. Node 24 and `npm ci --ignore-scripts` install
the reviewed integrity-pinned protocol client. Fixtures bind only loopback
and whitelist their three disposable offline identities.

Each phase retains byte images of quiescent database, player and world files
and checks complete typed native items, ignoring only compound-entry order.
No extra backpack/player save is used to manufacture persistence. The separate
`native-connected-dolly-reports` artifact includes the source receipt, both
manifests, every indexed proof file (including nested images/classes), and
both exact helper JARs. Absolute paths in original manifests identify their
recorded runtime roots; downloaded review must map each declared root to its
same-named `reuse` or `names` artifact directory and preserve the original
JSON bytes.

These are orderly-shutdown tests on Paper132. They do not establish hard-crash
atomicity, stale-hand/disconnect races, arbitrary chest TileState metadata,
current 26.3 wire compatibility or Folia support. Existing twelve native
backpack/furnace/energy/altar lanes remain required separately.
