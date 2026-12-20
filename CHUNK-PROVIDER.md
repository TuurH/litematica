# Litematica chunk provider for Fabric 26.3

Based on stable Litematica **0.29.2**, upstream `sakura-ryoko/litematica` commit
`2260a9a019b3e32beac2c97ac4c319fbdcdd960c`. This is a modified Litematica build,
plus an independent server companion. Both use the upstream LGPLv3 license.

## Install

| Location | Install |
| --- | --- |
| Client | Replace the existing Litematica jar with `litematica-fabric-26.3-CLIENT-0.29.2+chunkprovider.7.jar`. Keep MaLiLib 0.30.3 or compatible 0.30.x. Install Fabric API 0.166.2+26.3. |
| Server | Add `litematica-chunk-provider-SERVER-1.2.0+26.3.jar` and Fabric API 0.166.2+26.3 to `mods`, then restart. The server does not need Litematica or MaLiLib. |

Minecraft 26.3, Fabric Loader 0.19.5 and Java 25 are the build/test targets.
Only keep one Litematica jar on the client. The companion is optional on clients;
its main use there is to enable its server side in an integrated server.

## Use

- **New schematic:** select an area and save it normally, to disk or memory.
  On a supported dedicated server, the save task requests every required chunk,
  including chunks outside view distance. Captures include block states, full
  block-entity NBT, entities unless disabled, and pending block/fluid ticks.
  The existing task HUD shows progress; cancel through Litematica's task manager.
- **Verifier:** start the selected placement's verifier normally. Nearby chunks
  use the live client world; distant chunks come from the server. Expected blocks
  are built directly from the selected placement, including rotations/mirroring
  and enabled subregions, without depending on the schematic renderer's cache.
- **Ctrl+Alt+V:** `refreshVerifierLoadedChunks` rechecks the placement's currently
  loaded client chunks. You can rebind it under Litematica → Configuration → Hotkeys.
  The **Refresh loaded chunks** button performs the same operation.
- **Full refresh (keep selections):** the new verifier button starts a fresh scan
  across the whole placement while retaining selected mismatch rows, selected
  categories, ignored mismatch pairs and the current result filter.

Selected rows are remembered even when they temporarily have zero matches.
A block that no longer matches a selected row disappears from its overlay; the
other selected blocks remain highlighted through walls using Litematica's normal
verifier renderer. If a selected *missing-block category* still applies to a
position, that position correctly remains highlighted as missing.
Normal received block updates also queue a rescan of previously verified chunks.
Refresh replaces each chunk's results and counters, rather than accumulating them.

## Server settings

First launch creates `config/litematica-chunk-provider.properties`:

```properties
configVersion=3
permissionLevel=2
maxConcurrentChunks=128
maxChunksPerPlayer=32
snapshotsPerTick=16
compressionThreads=4
compressionLevel=6
captureBudgetMs=8
uploadLimitMbit=10
uploadHeadroomPercent=10
maxBufferedMiB=64
```

The default allows players with game-master command permission (normally op
level 2 or above). Set `permissionLevel=0` to allow every player. Restart after
editing. Requests are restricted to the player's current dimension and the world
border, with a negotiated request window per player and a global concurrency limit.
Loading tickets do not enable simulation, and are released after a response,
cancellation, timeout, dimension change, disconnect or server shutdown.

## Behavior and limits

- Without the companion, Litematica retains its normal behavior of waiting for
  chunks to be loaded locally. Loaded-chunk refresh still works.
- Remote snapshots are task-local, bounded by the request window plus sixteen chunks and never inserted
  into the live client cache. Visible-only capture keeps a neighboring-chunk halo.
- A transfer is limited to 8 MiB compressed and 32 MiB expanded per chunk. An
  oversized or malformed chunk aborts with a visible error; it is never saved as
  an empty chunk. After a remote error the verifier keeps verifying loaded chunks and reopens the provider
  session with a backoff (not after "permission denied"); the info HUD says why far chunks are waiting.
- Captures and full refreshes observe chunks as they are processed; they are not
  an atomic snapshot of the entire world. Distant snapshots do not subscribe to
  ongoing block updates. Use Full refresh to update distant results.
- This build targets dedicated-server use. Single-player capture retains
  Litematica's existing integrated-server save path.
- English and Dutch labels are provided; other languages fall back to English.

## Build and tests

With JDK 25:

```sh
./gradlew build
```

Client jar: `build/libs/` (file name contains `CLIENT`). Server jar: `chunk-provider-server/build/libs/` (file name contains `SERVER`).
The normal build runs transfer round-trip, fragmentation and size-limit tests.
The optional `integration-tests` module contains a real dedicated-server/client
test for capture, verification, refresh selection persistence, mined-marker
removal, repeated refresh counts and client cache isolation. It is excluded from
normal builds and distributions; enable with `-PintegrationTests`.

For integration testing only, create `integration-tests/run-server/eula.txt` with
`eula=true` and a server.properties using port 25575, bind address 127.0.0.1 and
`online-mode=false`, `white-list=false` and `enforce-whitelist=false`. Start `:integration-tests:runServer -PintegrationTests`, then
`:integration-tests:runClient -PintegrationTests` in a separate process. The test
server creates fixtures at X/Z 5000 and grants its test player op permission.
The client writes `integration-tests/run-client/self-test/result.txt` and exits.
The test module and its temporary world are for development only.

## Fast scanning (protocol 2)

**Update both jars together.** The client/server protocol changed to support multiple
concurrent requests; the previous server jar cannot supply remote chunks to this client.
The client jar remains client-only; the server companion remains a separate jar.

Litematica → Configuration → Generic:

| Setting | Default | Range | Purpose |
| --- | --- | --- | --- |
| `chunkProviderRequestWindow` | 32 | 1–128 | Chunk requests in flight. The server advertises its own cap. |
| `chunkProviderWorkers` | 20 | 1–32 | Verifier comparison workers and snapshot decompression workers. |
| `schematicScanBudgetMs` | 8 | 1–45 | Time per tick for each scan/decode stage, checked between chunks. |

Server options use `config/litematica-chunk-provider.properties`, shown above.
`uploadLimitMbit` is the server's whole upload in Mbit/s (default 10). The server measures what every
player connection actually sends and gives chunk snapshots all of the upload that game traffic is not
using, minus `uploadHeadroomPercent` (default 10) for bursts and TCP/IP overhead. Game traffic keeps
priority: when players load terrain, snapshot sending slows down. `uploadLimitMbit=0` removes the limit
and leaves only each connection's own backpressure. Chunks are sent in fragments, round-robin over every
player waiting, and only while that player's connection has room.
Increasing the request window can hide network latency. Increasing capture and
scan budgets trades server tick time and client frame time for throughput.
Compression level 6 (default since server 1.2.0) roughly halves traffic compared to 1 for a little
more server CPU; 0 sends larger gzip streams. Minecraft's own chunk loading/generation already uses
its engine's scheduling; this mod does not access mutable worlds from workers.

Live chunk reads, schematic placement transforms, block-entity/entity serialization,
world-cache installation and verifier result application stay on the appropriate
Minecraft thread. Workers compress/decompress owned byte arrays and compare copied
chunk sections. Correct-block counts are aggregated instead of doing item-cache
work for every matching block. Partial loaded-chunk refresh also uses aggregation.

The original untouched server defaults (4 concurrent chunks and 1 snapshot per tick)
are upgraded automatically to the new defaults on first launch. Other custom limits
are preserved. Restart the server to apply server config changes; start a new scan
or capture after changing client worker/window settings.

The server bounds buffered work with `maxBufferedMiB`; the client caps compressed
receive buffers at 64 MiB per session and bounds expanded jobs by its worker count.
Cancellation invalidates a whole session, including queued/parallel work. Server
busy replies apply backpressure and are retried instead of aborting the scan.

## Verifier rebuild crash fix

A failure to rebuild the expected schematic chunk previously escaped the automatic
local-recheck callback and terminated Minecraft. This build pauses verification and
reports the affected region/chunk instead. Chunks no longer covered by an enabled
subregion drop their old results. Expected verifier chunks contain only block states;
entities and block-entity NBT are not instantiated for block comparisons.

The automatic rechecks run when block updates are received for verified chunks.
Manual loaded refresh remains a fallback; Full refresh updates distant chunks too.
Verifier rendering and the upstream line-width default are unchanged. Set Visuals →
`verifierMismatchLineWidth` to `1.0` for thinner lines (upstream default: `2.0`).

## chunkprovider.3

- Verifier: mismatch positions are kept in hash sets instead of lists. Rechecking a chunk used to remove
  each old mismatch with a linear search through every mismatch of the same kind, which froze the client
  for minutes on placements with millions of mismatches. Removal is now constant time per block.
- A chunk's results are registered before they are filled in, so an error part-way through a chunk can no
  longer leave untracked mismatches behind.
- `chunkProviderWorkers` now defaults to 20 (maximum 32). Existing configs keep their saved value; change it
  under Litematica → Configuration → Generic.
- The server companion is unchanged (byte-identical to 1.1.0); only its file name now says SERVER.
- Integration test server needs a view distance below 10 (for example `view-distance=6`), otherwise the
  visible-capture stage sees a chunk that vanilla loaded normally.

## chunkprovider.4

- Verifier rechecks now follow every change the client world actually applies, not only block-update
  packets. Blocks you place or break yourself are predicted by the client and the server's final state is
  applied later when the prediction is acknowledged (for example a different facing with accurate/easy
  placement); that final state was never rechecked, leaving stale or missing highlights nearby.
- Chunks that are (re)loaded on the client are rechecked if they were already verified, so changes made
  while a chunk was out of view distance are picked up when you return.
- The highlight list holds the closest `verifierErrorHilightMaxPositions` mismatches. It was only rebuilt
  around the player's position at the last recheck or selection change, so after walking away the
  mismatches next to you could be missing. It now follows the player (rebuilt after moving 2 blocks).
- Building that list selects the nearest positions with a bounded heap instead of sorting every selected
  position twice, and rebuilds are rate-limited by their own cost (at least 50 ms, at most 2 s apart), so
  huge selections no longer stall the client on every block change.

## chunkprovider.5

- Schematic rendering meshes large chunk columns over several frames within Generic →
  `schematicRenderBudgetMs` (default 4) instead of building whole columns in one frame. Large placements
  with many unplaced blocks no longer drop the game to a few frames per second.
- The verifier works on disabled placements, and selected mismatch highlights survive rechecks.

## chunkprovider.6 / server 1.2.0

- Server: snapshots use the upload that game traffic leaves free, within `uploadLimitMbit` (replaces
  `sendMiBPerTick`, which was effectively unlimited and filled the server's uplink, lagging every player).
  Sends are fair between players and wait for the connection to have room. Existing configs are migrated; `compressionLevel=1` becomes 6.
  The protocol is unchanged: the 1.2.0 server works with chunkprovider.3 and newer clients and vice versa.
- Verifier: the expected blocks of each chunk are built on the comparison workers instead of the client
  thread, which was the bottleneck for remote verification of large schematics.
- Verifier: a provider error no longer stops the verification. The session is reopened with a backoff,
  timeouts count from the last received fragment, and the info HUD shows why far chunks are waiting
  (server mod missing, permission denied, or the last error).

## chunkprovider.7

- Schematic rendering no longer flickers while things in it change. A rebuild cleared the column's current
  render data when it started; since chunkprovider.5 meshes a rebuild over several frames, the column was
  missing for those frames. The old mesh now stays on screen until the new one replaces it, and all layers
  of a finished rebuild are uploaded at once instead of one per frame.
