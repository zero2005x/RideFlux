# `:data:preferences` — DataStore read policy

This module owns the four `DataStore<Preferences>` files the rider's garage, HUD settings, Begode
profile and battery-pack answers are persisted in. Reads used to be wrapped in

```kotlin
dataStore.data.catch { if (it is IOException) emit(emptyPreferences()) else throw it }
```

which emits **once** and then completes the flow. One transient `IOException` (for example the
first read racing the first write) permanently stopped the eager `StateFlow`: `profiles.value`
stayed empty while the file still held the rider's vehicles, until the process was restarted.

All six read sites now go through `DataStoreReadRetry.kt`:

| file | site |
|---|---|
| `DataStoreVehicleProfileStore.kt` | `profiles` (`stateIn(Eagerly)`) |
| `DataStoreVehicleProfileStore.kt` | `current()` |
| `DataStoreSettingsRepository.kt` | `settings` (`stateIn(Eagerly)`) |
| `DataStoreSettingsRepository.kt` | `current()` |
| `DataStoreBegodeProfileStore.kt` | `profiles` (`stateIn(Eagerly)`) |
| `DataStoreWheelBatteryPackStore.kt` | `seriesCells` (`stateIn(Eagerly)`) |

No other production read wraps DataStore errors; `grep -rn "is IOException" data app core domain
hud-app` has no remaining match.

## Retry policy (`DataStoreReadPolicy`)

| constant | value | meaning |
|---|---|---|
| `MAX_CONSECUTIVE_ATTEMPTS` | 6 | failed reads before a warning/cooldown; an emission does not reset it |
| `INITIAL_BACKOFF_MILLIS` | 100 ms | delay after the first failure |
| `MAX_BACKOFF_MILLIS` | 1 600 ms | cap of a single exponential step |
| `COOLDOWN_MILLIS` | 60 000 ms | pause before a new burst |

- Backoff is `100, 200, 400, 800, 1600` ms.
- Published flows (`stateIn(Eagerly)`) **never complete because of a transient `IOException`**.
  After an exhausted burst (about 3.1 s) the failure is written to logcat through
  `DataStoreReadDiagnostics.Logcat` (tag `RideFluxDataStore`) and the collector waits the 60 s
  cooldown before trying again. While the failure persists that is at most six attempts per
  minute, so it is not a busy loop; the `StateFlow` keeps its last successfully published value.
  When the file becomes readable again the next attempt emits the stored data.
- One-shot reads (`current()`) retry the same burst, then report and fall back to the decoded
  empty preferences (the old "unreadable store means defaults" contract). They do not enter the
  60 s loop because their callers run at app/boot start.
- Any non-`IOException` propagates unchanged.
- The constants and the optional `DataStoreReadDiagnostics` constructor parameter are `internal`:
  tests can observe the bound and the report without widening the public API.

## The other half of the freeze: the DataStore first-read/first-write race

Retrying only helps when the read *fails*. While measuring the fix, the real-DataStore
`DataStoreVehicleProfileStoreTest.concurrentAtomicUpdatesMergeAgainstTheLatestStoredRecord` (store
constructed, then `upsert` immediately) still failed about 3 % of runs (2/60) with `profiles.value`
empty and no exception at all: the live flow had emitted the empty snapshot and was still
collecting, while a fresh `current()` read the persisted profile. DataStore 1.1.1 pairs the
version counter with the data on its first unlocked read; when the first write lands between the
two, the reader captures the new version with the old snapshot and then drops the write's cache
update, so the update is lost until the next write.

Retry cannot see this (there is no error), so writes now warm the store with one read first
(`editWithWarmRead` in `DataStoreReadRetry.kt`): every mutation performs `data.first()` before
`edit`. That initialises the cache/version pair before the mutation (the same ordering as the
removed test-only pre-warm, but in the product, for every caller). Measured on the same 200-run
stress: 2/60 failures before the warm read, 0/200 after.
`aWriteReadsTheStoreBeforeMutatingSoTheFirstReadCannotDropItsUpdate` covers the ordering
deterministically.

This is a workaround for DataStore 1.1.1, not a desired end state: the correct long-term fix is
upgrading DataStore (out of scope here; it lives in the shared version catalog) and dropping the
warm read. A missed update can still happen if two *independent* `DataStore` instances write the
same file concurrently, which these stores never do.

## `CorruptionException`

`androidx.datastore.core.CorruptionException` is an `IOException` subclass, so the old `.catch`
silently treated a corrupt file as an empty one. Retrying cannot repair bytes, so the new code
reports it once (logcat, `RideFluxDataStore`) and does **not** retry it: a published flow keeps
its last value and completes; `current()` logs and falls back to the defaults.

There is currently **no `ReplaceFileCorruptionHandler`**: all four files are created by bare
`preferencesDataStore(name = "...")` delegates, and `PreferenceDataStoreFactory.create` appears
only in tests. Without a handler a corrupt file keeps failing on every read until the app data is
cleared. Recommended follow-up (deliberately not done here, because it overwrites the rider's
file): pass `corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }` to each
delegate. That needs an owner decision on data loss.

## User-visible differences (needs owner sign-off)

These are behaviour changes, not just refactoring:

1. **A transient read error no longer blanks the garage/settings until restart.** The flow retries
   (first retry after 100 ms) and republishes the stored vehicles/settings. Previously the screen
   stayed empty/on defaults for the lifetime of the process.
2. **A persistent read failure is no longer silent.** The last value stays published and a
   warning is logged once per exhausted burst (about once a minute). Previously the flow
   completed silently and the UI froze without any signal.
3. **The first `current()` read can take up to ~3.1 s** before falling back to defaults when the
   file stays unreadable. Previously the fallback was immediate. Callers
   (`MainActivity`, `BridgeBootReceiver`, `TripBackupManager`) keep the same return contract.
4. **Corruption is logged** instead of being indistinguishable from an empty file. The UI still
   shows the defaults and no automatic repair happens (see above).
5. Non-`IOException` failures are still rethrown exactly as before.
6. Writes now perform one read first (to close the first-read/first-write race above). This is
   invisible to callers except that the very first write also initialises the store; it does not
   change any stored value.

## Tests

`DataStoreTransientReadFailureTest` drives each of the six sites with a fake `DataStore` whose
`data` flow fails exactly one collection and then serves a persisted snapshot; it asserts the
`StateFlow`/`current()` ends up with the stored value. Backoff is virtual (`runTest`), so the
tests do not wait or depend on machine load. Further tests cover a persistent failure (bounded
burst, ~30 s with no attempt, a new burst after the cooldown), last-value retention, corruption
being reported once and not retried, and the warm-read-before-write ordering. Run with:

```
./gradlew :data:preferences:testDebugUnitTest --rerun
```
