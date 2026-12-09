# Building a GraalVM native image of Cryptomator CLI

This document describes how this fork builds a self-contained native binary of the CLI with
GraalVM Native Image, which upstream build steps are involved, why the upstream
`feature/native-cli` branch was not reused, and what the resulting binary can and cannot do.

> [!IMPORTANT]
> The rebased branch inherits upstream's JDK 27 target and runtime dependencies.
> Running the Native Image step on this branch requires a Native Image toolchain
> compatible with JDK 27 bytecode. The JDK 25 toolchain below cannot build it.
> Native reachability metadata, WebDAV and FUSE have not been revalidated against
> the new dependency set. The earlier test results and benchmarks describe the
> JDK 25 prototype, not this branch.

## Quick start for the historical JDK 25 prototype

Target: Linux, GraalVM Community on JDK 25. These commands are for the
[original prototype revision](https://github.com/yuyu1025/cli/commit/a8d2387e88d3c272d952ee64c196a1a603ff0f3d).

```bash
export JAVA_HOME=/path/to/graalvm-community-25
export PATH="$JAVA_HOME/bin:$PATH"
./mvnw -B -Pnative -DskipTests package
./target/cryptomator-cli --help
```

Output: `target/cryptomator-cli` in that historical revision (`target/native/cryptomator-cli`
on this branch so it does not collide with the `jpackage` app-image directory
`target/cryptomator-cli`), a single ~45 MB executable with no JVM dependency.
The intermediate fat jar is `target/cli-0.7.0-SNAPSHOT-native-bundle.jar`.

Runtime requirements for the produced binary are the same as for the JVM build, minus the JVM:

- WebDAV mounting (`FallbackMounter`, `LinuxGioMounter`): none beyond `glibc`.
- FUSE mounting (`LinuxFuseMountProvider`): `libfuse3` plus a usable `/dev/fuse` and
  `fusermount3` with `CAP_SYS_ADMIN`.

## Why not simply reuse upstream `feature/native-cli`

Upstream experimented with this and parked it ("currently on hold") on GraalVM 22, where the
Foreign Function API in Native Image lacked `Arena.ofShared` and upcall handlers, which jfuse
needs. That branch also depends on a patched `cryptofs` 2.8.0-SNAPSHOT, JDK 22 and GraalVM 22,
so it did not apply to the JDK 25 prototype (`cryptofs` 2.8.0, jfuse 0.7.3).

GraalVM 25 does support upcalls on x64 Linux and does not require a shared arena in the jfuse
version used here, so the FFI path works without the upstream `cryptofs` patch. What was needed
instead: build-time initialization hygiene, SPI registration, and reachability metadata.

## Changes in this fork

1. `pom.xml`
   - exec plugin now uses `${java.home}/bin/java` instead of `java`; otherwise annotation
     processing for picocli runs on whatever JDK is first on `PATH`.
   - new `native` profile: `maven-shade-plugin` produces a fat jar, then `exec` invokes
     `build_native.sh` to write the native executable to `target/native/cryptomator-cli`
     (separate from the `jpackage` app-image directory `target/cryptomator-cli`). Shade filters
     out `module-info.class`, signatures, and – for the `org.cryptomator:cryptofs` artifact
     only – the `java.nio.file.spi.FileSystemProvider` service file.
2. `build_native.sh` – thin wrapper around `native-image` with the flags the image needs
   (see below).
3. `org.cryptomator.cli.LazyCryptoFileSystemProvider` (new) – a `FileSystemProvider` shell for
   scheme `cryptomator` that lazily creates the real `CryptoFileSystemProvider` on first use.
   It is registered through the module descriptor and through
   `META-INF/services/java.nio.file.spi.FileSystemProvider`, and it replaces the cryptofs
   registration in the fat jar.
4. `LogbackConfigurator` – no longer registered as a logback `Configurator` SPI (see issue 1),
   gains an `ensureConfigured()` entry point, keeps ANSI colour only when not running as a
   native image.
5. `CryptomatorCli` – the `static` block that configures logging moved above the `LOG` field,
   so the logger is created after the appender configuration exists.
6. `src/main/resources/META-INF/native-image/org.cryptomator/cli/reachability-metadata.json.gz.b64`
   – a base64-wrapped gzip of `reachability-metadata.json`; `build_native.sh` unwraps it beside
   the output binary (`target/native/native-metadata`) and adds that directory to the image
   classpath. Contents are the merged output of
   three `native-image-agent` runs (`list-mounters`, `create`, `unlock` over WebDAV, `unlock`
   over FUSE) plus hand-written entries: logback `NopStatusListener`, 264 Caffeine cache classes
   with their `FACTORY` field, jfuse generated bindings, and 19 upcall / 22 downcall foreign
   descriptors (including `libfuse >= 3.12` multithreaded loop configuration and macOS/Windows
   jfuse signatures).

## Problems solved, in order of appearance

| Symptom | Root cause | Fix |
| --- | --- | --- |
| `System.out was changed during image building` | The logback `Configurator` SPI file caused logback to initialise during image build and swap `System.out` | Drop the SPI registration; configure logging explicitly from `CryptomatorCli` |
| `CryptoFileSystemProvider` found in image heap, marked run-time initialised | The JDK `FileSystemProvider` registry is build-time initialised and instantiates every registered provider; cryptofs' constructor calls `SecureRandom.getInstanceStrong()`, which would bake a build-machine PRNG seed into the image | Register a lazy provider shell instead, exclude the cryptofs SPI file from the fat jar |
| `Unknown module: org.cryptomator.frontend.fuse` from `native-maven-plugin` | Plugin resolves modules against the image classpath, which does not contain that module name | Replace the plugin with an explicit `native-image` invocation (`build_native.sh`) |
| exec plugin mangles `-cp`/`-o` arguments | exec duplicates arguments for spaced values | Keep the argument set inside the shell script |
| `ClassNotFoundException: com.github.benmanes.caffeine.cache.SI` | Caffeine resolves its generated cache implementation via `Class.forName`/`Lookup.findConstructor` | Register all `S*`/`P*` cache classes with `allDeclaredConstructors` |
| `MissingReflectionRegistrationError` on `SI.FACTORY` | Caffeine reads the static `FACTORY` field reflectively | Add `fields: [{name: FACTORY}]` for those classes |
| `NoSuchMethodException: ...fuse_operations$access$Function.apply(MemorySegment, int)` | jfuse's generated callback interfaces were not reachable for `invokeInterface` linkage | Register the `org.cryptomator.jfuse.*` classes with `allDeclaredMethods` |
| `MissingForeignRegistrationError: Cannot perform downcall with leaf type (long,long,int)int` | Foreign descriptors must be declared explicitly in Native Image until the API stabilises | Collect them with `native-image-agent` on the JVM and merge into `reachability-metadata.json` |
| FUSE mount hangs in kernel `D` state on first access without `-s` | On `libfuse >= 3.12`, `FuseMountImpl.loop()` calls `fuse_loop_cfg_create` (`() -> void*`) and `fuse_loop_cfg_set_clone_fd`/`fuse_loop_cfg_set_max_threads` (`(void*, jint) -> void`). Missing those downcall descriptors threw `MissingForeignRegistrationError` inside `Fuse`'s `ExecutorService` `FutureTask` after `fuse_mount()` had already mounted `/dev/fuse`, leaving `jfuse_mount_probe` blocked in kernel `D` state with no log output | Register the missing downcall descriptors in `reachability-metadata.json`; remove the forced `-s` workaround |
| `MalformedURLException: Accessing a URL protocol that was not enabled` (`http`) on WebDAV `unlock` | `webdav-nio-adapter`'s `AbstractMountBuilder` validates `volumeId` and loopback host via `new URL("http", ...)` and Native Image disables the `http` URL stream handler by default | Pass `--enable-url-protocols=http` to `native-image` in `build_native.sh` |

Build flags used:

```bash
native-image -cp <fat-jar> -o <binary> -J-Xmx2600m -O2 -march=armv8.1-a+aes \
  -H:+UnlockExperimentalVMOptions -H:+ForeignAPISupport \
  -H:+ReportExceptionStackTraces --enable-url-protocols=http \
  --enable-native-access=ALL-UNNAMED \
  --initialize-at-build-time=org.cryptomator.cli.LazyCryptoFileSystemProvider \
  org.cryptomator.cli.CryptomatorCli
```

`-march=armv8.1-a+aes` only applies to AArch64 (see below); on AMD64 the default `x86-64-v3`
already covers AES-NI. `-O2` yields a 45 MB image here — `-Ob` came out slightly larger (48 MB)
and no faster on the crypto path. Peak build memory stays under ~3 GB.

## Measurements

Same host, 2 vCPU, 4 GB, 512 KiB random payloads over the loopback WebDAV mount,
`FallbackMounter`.

| Metric | Native image | JVM (module path) |
| --- | --- | --- |
| `--version` wall time | 19–20 ms | 533–654 ms |
| Peak RSS for `--version` | 20 MB | 125–127 MB |
| WebDAV write, 10 files × 512 KiB | 285–307 ms | 230–527 ms |
| WebDAV read, 10 files × 512 KiB | 270–279 ms | 202–213 ms |
| Distribution size | one 45 MB binary | 44 KB jar + 18 MB modules + 0.7 MB libs |

Startup and resident memory are the real wins (25× faster start, ~6× smaller footprint at
rest). Steady-state throughput is unchanged within noise, as expected: the crypto and virtual
file system work happens inside cryptolib/cryptofs either way, and AOT does not remove the
allocation and copying costs that dominate small-file I/O. `--version` prints `SNAPSHOT`
in both builds; that comes from the fallback value in `CryptomatorCli`, not from the native
image.

## Verified behaviour

- `create` on the native binary produces a Vault Format 8 vault the JVM build can unlock, and
  files written through the native WebDAV mount are readable through the JVM build
  (`a.txt`, `dir1/b.txt` round-tripped across implementations).
- `list-mounters` reports all three mount providers.
- `unlock` with `FallbackMounter` serves `PUT`/`GET`/`MKCOL`/`PROPFIND` correctly, with
  payloads byte-identical on read-back.
- `unlock` with `LinuxFuseMountProvider` was exercised end to end inside a privileged
  `linux/arm64` container (`ubuntu:24.04`, `libfuse3` 3.14.0, `/dev/fuse` available): mount,
  `ls`, `mkdir`, `write`, read-back and graceful unmount all succeed. The JVM build behaves
  identically in the same container.

### Native-image multithreaded FUSE (`fuse_loop_mt`)

Earlier revisions worked around a mount-time hang by prepending `-s` (single-threaded loop) in
`MountSetup.prepareMountBuilder`, attributing the hang to SubstrateVM not supporting FFM upcalls
from native pthreads. Inspection of GraalVM 25's `LowLevelUpcallStub` and `jfuse`'s
`FuseMountImpl.loop()` shows that was a misdiagnosis:

- GraalVM 25 already emits `CEntryPointEnterNode.attachThread(isolate, false, true)` in every FFM
  upcall stub, so native pthreads created by `fuse_loop_mt` attach automatically as SubstrateVM
  daemon threads (`System-0`, `System-1`, …) and run FUSE callbacks concurrently.
- The hang occurred because `reachability-metadata.json` lacked the two downcall descriptors used
  by `FuseMountImpl.loop()` on `libfuse >= 3.12`: `() -> void*` (`fuse_loop_cfg_create`) and
  `(void*, jint) -> void` (`fuse_loop_cfg_set_clone_fd` / `fuse_loop_cfg_set_max_threads`).
  `Fuse.mount()` calls `fuse_mount()` before submitting `FuseMount::loop` to its executor, so
  `MissingForeignRegistrationError` was silently captured in the `FutureTask` while
  `waitForMountingToComplete()` blocked in kernel `D` state on `stat("/jfuse_mount_probe")`.

With those foreign descriptors registered, `MountSetup` no longer forces `-s` and native images
run `fuse_loop_mt` by default just like the JVM build (users can still pass `-mop -s` explicitly).

Verified caveats for multithreaded FUSE in GraalVM 25:

- **Foreign pthread detachment (`libfuse < 3.12`)**: SubstrateVM 25's `LowLevelUpcallStub` leaves
  via `LeaveAction.Leave` and does not install a `pthread_key` destructor to detach exiting native
  threads. On `libfuse >= 3.12` (Ubuntu 24.04 / Debian 12+ / RHEL 9+), `fuse_loop_cfg_create()`
  defaults to `max_threads=10` and `max_idle_threads=-1` (idle workers are never destroyed until
  unmount), so steady-state thread count and RSS stay flat (verified across 10 waves × 32 parallel
  readers = 20 GiB read). On older `libfuse 3.2–3.11` (where idle workers above
  `max_idle_threads` are destroyed), pass `-mop -s` or raise `max_idle_threads` if bursty
  workloads churn threads.
- **Shutdown warning (`Arena.ofShared`)**: `Fuse.close()` unmounts and destroys the FUSE session
  cleanly before closing `fuseArena`, which logs `UnsupportedFeatureError: Support for
  Arena.ofShared is not active`. Enabling `-H:+SharedArenaSupport` triggers a GraalVM 25.0.2
  compiler NPE (`HIRBlock.isLoopHeader()` in `FuseImpl.readdir`), so the flag stays off until
  GraalVM fixes that bug.
- Only the Linux path was exercised end to end here; the macOS and Windows foreign descriptors are
  registered from jfuse's bindings but have not been verified on real hardware.

### AArch64 needs `-march=...+aes`

The default AArch64 target of native-image is `armv8.1-a`, which does **not** imply the crypto
extensions. Without them AES/GCM falls back to a software implementation and the binary moves
data at ~42 MB/s while pinning one core, instead of ~550 MB/s. `build_native.sh` therefore adds
`-march=armv8.1-a+aes` on AArch64 (override with e.g. `NATIVE_MARCH=armv8.1-a`, or set
`NATIVE_MARCH=` to omit `-march` and use `native-image`'s default). `+aes` is supported by every
ARMv8.1+ server core; `NATIVE_MARCH=native` is faster still but ties the binary to the build
host's CPU. On AMD64 nothing changes: the default `x86-64-v3` already enables AES-NI/PCLMUL.

## Performance

Measured in a 10 vCPU `linux/arm64` VM (`ubuntu:24.04`, libfuse 3.14, page cache dropped before
every read), same vault, same 64 MiB file, one run per cell after a warm-up read:

| workload | JVM, `fuse_loop_mt` | JVM, `-s` | native `-s`, default march | native `-s`, `+aes` |
|---|---|---|---|---|
| 64 MiB sequential read | 0.12 s (538 MB/s) | 0.11 s (604 MB/s) | 1.55 s (41 MB/s) | 0.10 s (550 MB/s) |
| 512 MiB, 8 readers in parallel | 0.41 s (1.24 GB/s) | 0.79 s (648 MB/s) | 12.5 s (39 MB/s) | 0.80 s (640 MB/s) |

Reading of this table:

- The forced `-s` is cheap: ~1.0× on a single stream, ~2× with eight concurrent readers. Metadata
  and small-file operations are unaffected (500 × 4 KiB writes: 0.51 s native vs 1.00 s JVM).
- The `-march` gap was worth 11-13×, i.e. far more than the loop ever costs. It is a build flag
  issue, not a runtime limitation.
- With `-s` removed and `fuse_loop_mt` enabled (same 10 vCPU `linux/arm64` host, GraalVM CE 25.0.2,
  `libfuse 3.16.2`, page cache dropped, 3 runs after warm-up):

| workload / metric | native `-s` | native `fuse_loop_mt` | JVM `-s` | JVM `fuse_loop_mt` |
|---|---|---|---|---|
| 64 MiB sequential read | 965 MiB/s | **959–1058 MiB/s** | 1411 MiB/s | 869–896 MiB/s |
| 512 MiB, 8 readers in parallel | 926–937 MiB/s | **3933–3996 MiB/s (4.2×)** | 1417–1459 MiB/s | 4483–5135 MiB/s |
| 256 MiB, 8 writers in parallel | 780 MiB/s | **1982 MiB/s (2.5×)** | 768 MiB/s | 2087 MiB/s |
| peak RSS / threads | 85 MB / 7 | **102 MB / 17** | 402 MB / 32 | 474 MB / 42 |

### On a small real server (3 vCPU, Ampere Neoverse-N1, historical `-s` baseline)

Native images get picked for machines that have little to spare, so the numbers were re-measured
on a 3 vCPU / 16 GiB Oracle A1 instance (Ampere Altra, `aes` + `pmull`), with the JVM build as a
control. Same vault, same 256 MiB file, page cache dropped, median of five runs after warm-up:

| workload / metric | native `-s` | JVM, `fuse_loop_mt` | JVM, `-s` |
|---|---|---|---|
| sequential read | 417 MB/s | 749-815 MB/s | 651 MB/s |
| 8 readers in parallel | 415 MB/s | 686-907 MB/s | 503 MB/s |
| cores used, 8 readers | **0.96** | 2.25 | 1.49 |
| peak RSS | **136 MB** | 336 MB | 336 MB |
| `--version`, cold | 0.01 s | 0.91 s | 0.80 s |
| mount ready | 1.1 s | 2.3 s | 2.4 s |
| threads while mounted | 6 | 33 | 23 |

Two things stand out:

- The native binary **never exceeds one core**. Eight concurrent readers still average 0.96 cores,
  and idle CPU is exactly zero (the loop blocks in `poll`), so on a three-core box it can occupy at
  most a third of the machine and leaves the rest to other services. Peak RSS stayed at 136 MB even
  after writing 3000 small files and re-reading the directory - nothing grows over time.
- Per-core crypto throughput is lower than HotSpot's on this core: 417 MB/s per core against about
  690 MB/s. The binary does contain `aese`/`aesmc`/`pmull` (210/195/69 instructions), so AES is
  hardware-accelerated; the gap sits in the GCM driver, which HotSpot intrinsifies further than
  GraalVM does on AArch64. On Apple silicon the two builds landed within 5% of each other, so this
  is a server-core effect rather than a general property.

Net effect on such a machine: about half the throughput of the JVM build, in exchange for a third
of the cores, 40% of the memory and near-instant start-up.

## Known limitations

- On `libfuse 3.2–3.11` (prior to `fuse_loop_cfg_create()`), idle FUSE worker pthreads are
  destroyed above `max_idle_threads`, and SubstrateVM 25 does not automatically detach exiting
  foreign pthreads after an FFM upcall. On `libfuse >= 3.12` workers are kept alive until unmount
  (`max_idle_threads=-1` by default), avoiding thread churn.
- Per-core AArch64 AES-GCM throughput trails HotSpot C2 because GraalVM CE 25 registers separate
  `CounterModeAES` and `GHASHProcessBlocks` stubs rather than HotSpot's stitched AES-GCM intrinsic,
  and GraalVM CE uses single-threaded Serial GC without PGO.
- The image is 45–60 MB, ~8 MB of which exists only to make the optional FUSE path reachable.
  Dropping the jfuse reachability entries yields a ~37 MB binary that can do everything except
  FUSE.
- Native Image still keeps the `java.security` providers, so the binary is not hardened
  against memory forensics in the way a Rust implementation could be; decrypted data lives in
  ordinary heap. That limitation is inherited from the Java design, not introduced by AOT.
- The image is bound to the platform and CPU baseline it was built for (Linux x86_64 or aarch64
  here); other platforms need their own build host, and a `+aes` binary needs an ARMv8.1+ core.
