# ArcMounts

ArcMounts is the standalone Paper plugin for the RusCrafting mount collection.
ARC remains the runtime owner of the public mount service API and shared core
providers; this plugin consumes those services and owns mount gameplay.

The two immutable Maven coordinates have independent versions:

- Runtime plugin: `ru.ruscrafting:ArcMounts:0.1.34`
- Java API: `ru.ruscrafting.arc:arc-mounts-api:0.1.1`

ARC shades the API at runtime. Add-ons compile against the API and must not
embed its classes or the shared SQL, Redis, or metrics provider implementations.
Change `mountsApiVersion` before publishing any public API contract change;
never overwrite a published version. Runtime plugin releases can advance
without changing the API version.

## Personal vehicles

Admins can start a full ride at the maximum level without changing ownership.
Owners select their vehicles in the corresponding category of `/mount`.
All four use the server resource pack and have three grant-only levels.
For example, `/mount admin grant level PlayerName jet 3` unlocks the jet.

| Vehicle | Test ride | Category | Storage |
| --- | --- | --- | --- |
| Ducati V4 | `/mount admin summon ducati` | Ground | 9 |
| LADA Vesta NG | `/mount admin summon vesta` | Ground | 27 |
| Истребитель «Сокол» | `/mount admin summon jet` | Air | 18 |
| Подлодка «Наутилус» | `/mount admin summon submarine` | Water | 27 |

Hold W to let the vehicle steer around obstacles. It returns to its original
course after a short obstacle when the exit is clear. At a long wall it turns
toward the nearer open end when it can see one. A/D override the assist.

The default mode keeps horizontal steering on A/D. Right-click a vehicle in
`/mount` or open `/mount view ducati`, then click **Управление клавишами** to
steer by looking. Hold W and turn the camera to change course. When the camera
points into a wall, the vehicle follows the wall until it clears the corner.
Look away to leave the wall. A/D take priority and S keeps its usual function.
Click **Управление по взгляду** to restore free horizontal look.

The setting applies to the current ride and is saved separately per player
and vehicle in `arc.mounts.<id>.tuning.steer-by-look`. A test rider with
`arc.mounts.use` and `arc.mounts.admin` can set it without unlocking a level.
Test ride cards for unowned vehicles offer only this setting.

With the bundled settings at level 3 and 20 TPS, straight-line speed in
blocks per second is 28.8 / 33.1 on the Ducati, 25.0 / 28.7 in the Vesta,
56.1 / 64.5 in the jet and 24.3 / 27.9 in the submarine (W / W + sprint).
Vehicle limits use `movement.maximum-vehicle-speed-blocks-per-tick` and
`movement.jet-maximum-vertical-speed`. Other mounts keep their own caps.

### Air and water

Use W for thrust, A/D to turn and sprint to accelerate. Look up or down
while moving forward to climb or descend. Space takes the jet off the
runway and surfaces the submarine. S brakes and reverses the submarine
or a grounded jet. In flight, S brakes and descends. Releasing thrust
lets the jet settle and the submarine hold depth.

Summon the submarine in water deep enough for its 0.76 block draft.
The cabin supplies air only while riding. A parked boat can be boarded
again in the water. A jet parks only on the ground. Exiting in flight
uses the configured slow falling duration.

The client receives four display parts for the jet and three for the boat.
Keep the player attachment and hinge coordinates in `CraftModel.kt` aligned
with `scripts/assets/jet.py` and `scripts/assets/submarine.py` in the ops
repository. Test a launch, landing and reboarding in both game modes after
a carrier or Paper update. The boat must stay at the same depth.
`scripts/assets/sky_sea_sounds.py` generates 23 events. Ignition blends
into the first loop after 28 ticks. Each following take lasts 24 ticks
and overlaps the next one by four ticks. Publish the pack before activation.

### Road vehicles

W accelerates, S brakes and reverses, A/D steer, sprint boosts speed and the
mouse controls the camera. Hold W to drive up a clear two-block ledge
from rest on the Ducati or in the Vesta. Old 1.10 and 1.50 selections
resolve to 2.00 without rewriting the rider’s profile. The bundled level 3
settings also offer 3 and 4 blocks. Other mounts keep their own step heights.

The rider needs headroom on the way up and on the landing. The carrier
uses its native step height. If a drop leaves a wheel caught on a curb,
the vehicle eases onto a clear patch at the same height, up to 1.5 blocks away.
When parking against a step, the longer Vesta can also roll up to 3 blocks
along its own axis on continuous level ground to leave room for reboarding.
The assist needs solid ground and room for the body to turn. In a dead end,
reverse with S.

The Ducati leans into the actual turn, whether you use A/D, the camera or
the obstacle assist. Its lean builds with road speed up to 34 degrees.
The front and rear tyres have different widths, so the frame pitches
slightly as the bike leans to keep both tyre shoulders on the road.
The camera stays level. Parking immediately returns the bike upright.

The automatic gearbox uses actual wheel travel for its sound. Listen for a
rising pull, a short cut and a lower note after each shift. Lifting the
throttle or braking lets the engine wind down. Reverse has one ratio. The
sound does not change acceleration or top speed. Keep the timings in
`RoadEngine.kt` in sync with `scripts/assets/road_engines.py` in the ops repo.
Publish the pack with all 58 events before activation. At idle and cruise the
client plays successive parts of a continuous take attached to the driver.
The invisible carrier is silent, so clients discard sounds attached to it.

### Parking and storage

Press and release sneak twice within one second or use `/mount exit`.
On the ground, or in water for the submarine, the vehicle stays parked
for up to two minutes within the current ride. Right-click the body to get back in.
Right-click the rear or sneak and right-click anywhere on the vehicle to
open storage. Only the driver has access. A new summon, logout, death, world
change or chunk unload clears the parked model. If a branch blocks a road
vehicle, boarding can roll it up to 1.5 blocks onto nearby clear ground.
The driver's view of the seat and the path to it must stay clear.

Each backend keeps separate storage for each owner and vehicle.
Vehicle certificates are disabled to preserve access.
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
