# Explicit numeric Barrel refresh (v84 staging)

Base: held Fluffy #72 at 389d55d7011005032a14963e7a3634856ef22dac. Paired core preparation source:
a19c170e2f5602eddc126aba0df420e085d0d549 on dev/v84-numeric-persisted-owner-boundary.

The owning ticker checks explicit Doctor authorization and at most once per
two seconds per live menu prepares slot 31, inputs 19/20 and outputs 24/25.
Weak menu-key cadence entries do not retain unloaded menus. The core journals
every changed preimage before returning candidates. The addon independently
checks all non-first-model data and amounts, decoded private marker, strict
output identity, total physical quantity, raw reserve/trash/holo/capacity,
actual owner/region and active delivery guard. No reserve or flag writes and
no weakened matching. Empty or missing private identities and unresolved
custom conflicts stay protected. Output-only zero reserve is supported.
A failed setter or dirty callback restores only its own writes while the
owner is still verified, even if authorization was revoked; an unresolved
group locks the still-authoritative menu against break/open/deposit/transport.
This is a runtime quarantine, not a permanent saved incident or automatic
rollback after a process crash. Retain the original Doctor backup.

The exact new helper blob 79b83b1648ffa09f58168f70c334f27177ead837 compiled
on JDK21 and passed a standalone 35-assertion fault-injection probe. Six
JUnit tests are added. No full build or Minecraft runtime evidence is
claimed for this adapter yet. Require exact paired native Paper tests for
normal and Mini Barrel, occupied output, output-only reserve zero, unknown
model, mixed known aliases, actual transfers, and clean restart, before
integration. Existing display-manager cadence rebuilds the cosmetic display
from the verified template; test its behavior as part of the pair.

## Paired native qualification added

The existing build now pins the exact staged core `a19c170e2f5602eddc126aba0df420e085d0d549` and reuses the existing compiled candidate and checksum-verified Paper 26.3 runtime assets. The additional disposable three-boot test seeds real registered Barrel/MiniBarrel production ticker input/output, including positive reserve, zero reserve with mixed old/new physical output, a full Mini Barrel with matching pending input, unrelated input and unknown custom models. It verifies preview/restart barrier, exact slot metadata and counts, reserve/capacity/trash/hologram policy, real one-item refill and three-item credit, journal scope, actual ItemDisplay refresh, restart and repeat behavior. Existing published-v83 native suites are retained. This is staged test source, not a passing native receipt yet; Folia and real connected-network proof are still separate.

## Continuous observed-custody boundary

A single per-attempt latch now spans the owner snapshot, core preparation and five-slot publication. A false or throwing ownership check permanently retires that attempt; readback, conditional compensation and the runtime menu lock cannot reacquire it. The original authorization-revocation policy (restore own writes only while custody remains verified) is retained. Owner loss after a write deliberately leaves unresolved before-image evidence rather than writing to a replacement owner. This is not an exclusive lease or durable quarantine across restart, and an unobserved transient change cannot be ruled out without the paired core owner/epoch contract. No model mapping, stock, recipe or ordinary transfer semantics are changed. Native and exact paired qualification remain required.
