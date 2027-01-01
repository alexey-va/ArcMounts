# ArcMounts

ArcMounts is the standalone Paper plugin for the RusCrafting mount collection.
ARC remains the runtime owner of the public mount service API and shared core
providers; this plugin consumes those services and owns mount gameplay.

The two immutable Maven coordinates have independent versions:

- Runtime plugin: `ru.ruscrafting:ArcMounts:0.1.28`
- Java API: `ru.ruscrafting.arc:arc-mounts-api:0.1.1`

ARC shades the API at runtime. Add-ons compile against the API and must not
embed its classes or the shared SQL, Redis, or metrics provider implementations.
Change `mountsApiVersion` before publishing any public API contract change;
never overwrite a published version. Runtime plugin releases can advance
without changing the API version.

## Road vehicles

Use `/mount admin summon ducati` or `/mount admin summon vesta` for a full
ride at maximum level without changing ownership. To unlock one permanently
for a player, use e.g. `/mount admin grant level PlayerName ducati 3`.
Owners use the ground category in `/mount`. Both vehicles require the
matching `arc:mounts` item models and sound events from the server pack.

W accelerates, S brakes and reverses, A/D steer, sprint boosts speed and the
mouse controls the camera. With the wheel straight, a clear shoulder lets
the vehicle bend around a post or wall end and resume its original heading.
Steering takes over immediately. Glancing contact keeps the free component
of motion along a wall. A solid wall or closed corner still blocks the ride.
Steer away under power or back out to clear the bumper.

The automatic gearbox uses actual wheel travel for its sound. Listen for a
rising pull, a short cut and a lower note after each shift. Lifting the
throttle or braking lets the engine wind down. Reverse has one ratio. The
sound does not change acceleration or top speed. Keep the timings in
`RoadEngine.kt` in sync with `scripts/assets/road_engines.py` in the ops repo.
Publish the pack with all 58 events before activation. At idle and cruise the
client plays successive parts of a continuous take attached to the driver.
The invisible carrier is silent, so clients discard sounds attached to it.

Press and release sneak twice within one second or use `/mount exit`.
On the ground this parks the vehicle for up to two minutes within the
current ride. Right-click the body to get back in.
Right-click the rear or sneak and right-click anywhere on the vehicle to
open storage. Only the driver has access. A new summon, logout, death, world
change or chunk unload clears the parked model.

Each backend keeps separate storage for each owner and vehicle (9 slots on the
Ducati, 27 on the Vesta). Vehicle certificates are disabled to preserve access.
The files live under `plugins/ARC/data/mount-trunks/<uuid>/`. Back up this
directory together with the corresponding player inventory snapshots.
HuskSync carries a revision for each local trunk in the inventory profile.
Standalone servers keep the revision in playerdata. Contents stay on the backend.

After an interrupted write, access fails closed. With the player offline,
preserve the `.bin`, `.open`, `.pending` and any `data/mount-trunk-recovery`
files. Compare them with player inventory snapshots before reconciling the two
inventories. Removing a checkout marker or rolling back only one inventory can
duplicate or lose the transferred items.

## Build and verification

Requires JDK 25. Unit tests run with MockBukkit through `arc-core`'s published
Paper test kit. Integration tests use disposable services and require Docker.

For the Paper 26.3 classpath, set `PAPER_TEST_INIT` to
`.github/actions/paper-tests/paper263.init.gradle` from the arc-core commit
pinned in [CI](.github/workflows/ci.yml). CI also runs
`./gradlew --init-script "$PAPER_TEST_INIT" integrationTest` on a disposable runner.

```bash
./gradlew --init-script "$PAPER_TEST_INIT" test
./gradlew shadowJar
./scripts/verify-shadow-jar.sh
```

CI runs the central `arc-core` consumer verifier, unit tests, integration tests,
and the production JAR ownership check. On a green push to `main`, it publishes
the plugin JAR/POM and the API JAR, sources JAR, POM, and Gradle module metadata
to the public RusCrafting Maven repository. There is no GitHub Release step.

If only the Maven upload or readback times out, rerun the failed `publish`
job. For seven days it can reuse the exact archive from the successful
verification job. The download checks its digest. An expired archive
requires a new build.

The local `arcCoreDir` Gradle property can point to an `arc-core` checkout for
composite development. CI uses the release pinned in [arc-core-consumer.toml](arc-core-consumer.toml).

## Daily quest integration

With ArcRanks enabled, `MountQuestEligibility` exposes a cache-only ownership
lookup from the active catalog and effective LuckPerms cache: owned, none, or
unknown when the module/user cache is unavailable. It never loads user data or
performs persistence on the calling thread.

Actual controlled rides accumulate 3D movement with fractional carry. Native
vehicles use their entity position; visual flight uses the pilot position.
Invalid coordinates, world changes, teleports and steps above 16 blocks do not
count. Whole blocks are submitted about every five seconds and on dismount,
using `mounts_ride`, `mount.travel` and the same session UUID/sequence on retry.
The typed `arc-ranks-api:0.1.0` stays runtime-owned by ArcRanks. Writes are
asynchronous, with at most three retries after the first attempt. There is no
durable travel outbox: a crash/reload or unavailable provider can lose unrecorded
distance. No player ownership or mount reward is changed by this integration.
