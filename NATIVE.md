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
| Software AES-GCM (~35 MiB/s) on AMD64 under default `-march=x86-64-v3` | GraalVM's `x86-64-v3` baseline omits `AES` and `CLMUL` (`objdump` confirms 0 `aesenc`/`pclmulqdq` instructions) | Default to `-march=haswell` (`x86-64-v3 + AES + CLMUL`, 277 hardware crypto instructions) on AMD64 in `build_native.sh` |

Build flags used:

```bash
native-image -cp <fat-jar> -o <binary> -J-Xmx2600m -O2 -march=<arch-default> \
  -H:+UnlockExperimentalVMOptions -H:+ForeignAPISupport \
  -H:+ReportExceptionStackTraces --enable-url-protocols=http \
  --enable-native-access=ALL-UNNAMED \
  --initialize-at-build-time=org.cryptomator.cli.LazyCryptoFileSystemProvider \
  org.cryptomator.cli.CryptomatorCli
```

`build_native.sh` selects `-march=armv8.1-a+aes` on AArch64 and `-march=haswell` on AMD64 (see
below). `-O2` yields a 59–62 MB image here (with full FUSE reachability) and peak build memory
stays under ~3 GB.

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
  threads. On `libfuse >= 3.12` (e.g. Ubuntu 24.04 / Debian 12+), `fuse_loop_cfg_create()`
  defaults to `max_threads=10` and `max_idle_threads=-1` (idle workers are never destroyed until
  unmount), so steady-state thread count and RSS stay flat (verified across 10 waves × 32 parallel
  readers = 20 GiB read). On older `libfuse 3.2–3.11` (e.g. RHEL 9, which ships `fuse3-libs`
  3.10.2), idle workers above `max_idle_threads` are destroyed; check your installed `libfuse`
  version (for example via your package manager or `fusermount3 --version`) and pass `-mop -s` or
  raise `max_idle_threads` if bursty workloads churn threads.
- **Shutdown warning (`Arena.ofShared`)**: `Fuse.close()` unmounts and destroys the FUSE session
  cleanly before closing `fuseArena`, which logs `UnsupportedFeatureError: Support for
  Arena.ofShared is not active`. Enabling `-H:+SharedArenaSupport` triggers a GraalVM 25.0.2
  compiler NPE (`HIRBlock.isLoopHeader()` in `FuseImpl.readdir`), so the flag stays off until
  GraalVM fixes that bug.
- Only the Linux path was exercised end to end here; the macOS and Windows foreign descriptors are
  registered from jfuse's bindings but have not been verified on real hardware.

### Hardware AES/CLMUL needs explicit `-march` on both AArch64 and AMD64

Neither Native Image default enables hardware AES-GCM instructions:

- **AArch64** defaults to `armv8.1-a`, which omits `AES`/`PMULL` (~41 MiB/s software AES instead of
  >550 MiB/s). `build_native.sh` defaults to `-march=armv8.1-a+aes`, supported by every ARMv8.1+
  server core.
- **AMD64** defaults to `x86-64-v3`, which per `native-image -march=list` omits `AES` and `CLMUL`
  (`objdump` shows 0 `aesenc`/`pclmulqdq` instructions; measured 35–37 MiB/s on a Xeon Gold 6148).
  `build_native.sh` defaults to `-march=haswell`, which is strictly `x86-64-v3 + AES + CLMUL` (277
  `aesenc`/`pclmulqdq` instructions; 672 MiB/s on the same host, a 19× gain).

Both defaults can be overridden with `NATIVE_MARCH=<target>` (e.g. `NATIVE_MARCH=native`), or set
`NATIVE_MARCH=` explicitly to omit `-march` and use `native-image`'s built-in default.

## Performance

Re-measured end to end with the JDK 25 prototype (`a8d2387` + current `MountSetup.java`,
`reachability-metadata.json.gz.b64`, and `build_native.sh`) on GraalVM CE 25.0.2 and
`libfuse 3.16.2` across three hosts (x86_64 server, ARM64 server, and Apple Silicon ARM64 VM).
All three used the same benchmark script: `tmpfs`-backed vault so cloud block-storage IOPS do not
mask crypto/FUSE CPU throughput, kernel FUSE page cache dropped (`/proc/sys/vm/drop_caches`) before
every read, two warm-up passes, median of five read runs / three write runs, CPU cores from
`/proc/<pid>/stat`, and peak RSS from `VmHWM`.

### 1. Linux `x86_64` — 2 vCPU Intel Xeon Gold 6148, 7.8 GiB RAM (`-march=haswell`)

Control with default `-march=x86-64-v3` (0 `aesenc`/`pclmulqdq` instructions): 37.3 MiB/s sequential
read, 35.0 MiB/s parallel read. With `-march=haswell` (277 hardware crypto instructions):

| workload / metric | native `fuse_loop_mt` | native `-s` | JVM `fuse_loop_mt` | JVM `-s` |
|---|---|---|---|---|
| `--version`, cold | **8.4 ms** | 8.4 ms | 451.8 ms | 451.8 ms |
| mount ready | **0.69 s** | 0.62 s | 5.32 s | 3.76 s |
| FUSE `1×64 MiB` seq read | **435.3 MiB/s** (1.02 cores) | 476.8 MiB/s (0.92 cores) | 412.1 MiB/s (1.66 cores) | 513.0 MiB/s (1.07 cores) |
| FUSE `8×64 MiB` par read | **672.3 MiB/s** (1.46 cores) | 446.1 MiB/s (0.97 cores) | 730.7 MiB/s (1.43 cores) | 731.7 MiB/s (0.98 cores) |
| FUSE `8×32 MiB` par write | **482.6 MiB/s** (1.62 cores) | 302.3 MiB/s (0.99 cores) | 416.7 MiB/s (1.72 cores) | 343.4 MiB/s (1.62 cores) |
| FUSE peak RSS (`VmHWM`) / threads | **121 MiB** / 15 | 121 MiB / 5 | 349 MiB / 31 | 339 MiB / 21 |
| WebDAV `8×64 MiB` par GET | **564.3 MiB/s** (122 MiB) | — | 755.0 MiB/s (273 MiB) | — |

### 2. Linux `aarch64` — 3 vCPU Ampere Neoverse-N1, 16.5 GiB RAM (`-march=armv8.1-a+aes`)

| workload / metric | native `fuse_loop_mt` | native `-s` | JVM `fuse_loop_mt` | JVM `-s` |
|---|---|---|---|---|
| `--version`, cold | **8.3 ms** | 8.3 ms | 431.4 ms | 431.4 ms |
| mount ready | **0.50 s** | 0.50 s | 2.52 s | 2.13 s |
| FUSE `1×64 MiB` seq read | **466.4 MiB/s** (1.50 cores) | 334.2 MiB/s (0.91 cores) | 390.0 MiB/s (1.97 cores) | 523.1 MiB/s (1.04 cores) |
| FUSE `8×64 MiB` par read | **770.1 MiB/s** (2.35 cores) | 379.7 MiB/s (0.99 cores) | 1111.8 MiB/s (2.18 cores) | 581.5 MiB/s (1.03 cores) |
| FUSE `8×32 MiB` par write | **690.7 MiB/s** (2.41 cores) | 332.2 MiB/s (1.00 cores) | 475.6 MiB/s (2.38 cores) | 429.9 MiB/s (1.68 cores) |
| FUSE peak RSS (`VmHWM`) / threads | **134 MiB** / 16 | 126 MiB / 6 | 473 MiB / 33 | 391 MiB / 23 |
| WebDAV `8×64 MiB` par GET | **566.1 MiB/s** (124 MiB) | — | 932.0 MiB/s (368 MiB) | — |

### 3. Linux `aarch64` container on Apple M1 Max — 10 vCPU, 15.7 GiB RAM (`-march=armv8.1-a+aes`)

| workload / metric | native `fuse_loop_mt` | native `-s` | JVM `fuse_loop_mt` | JVM `-s` |
|---|---|---|---|---|
| `--version`, cold | **2.9 ms** | 2.9 ms | 199.5 ms | 199.5 ms |
| mount ready | **0.25 s** | 0.29 s | 0.78 s | 0.84 s |
| FUSE `1×64 MiB` seq read | **1129.8 MiB/s** (1.27 cores) | 984.1 MiB/s (0.97 cores) | 1194.8 MiB/s (2.29 cores) | 1421.7 MiB/s (0.93 cores) |
| FUSE `8×64 MiB` par read | **4065.0 MiB/s** (5.16 cores) | 938.3 MiB/s (1.01 cores) | 4372.0 MiB/s (4.55 cores) | 1398.1 MiB/s (1.04 cores) |
| FUSE `8×32 MiB` par write | **2089.6 MiB/s** (3.67 cores) | 757.4 MiB/s (1.01 cores) | 1654.4 MiB/s (5.20 cores) | 1006.7 MiB/s (1.26 cores) |
| FUSE peak RSS (`VmHWM`) / threads | **153 MiB** / 18 | 128 MiB / 7 | 497 MiB / 43 | 463 MiB / 31 |
| WebDAV `8×64 MiB` par GET | **4225.9 MiB/s** (128 MiB) | — | 5423.7 MiB/s (395 MiB) | — |

Key takeaways:

- **Multithreaded FUSE scales across all three hosts**: removing `-s` lifted parallel FUSE read by
  1.5× on the 2-vCPU Xeon (to 92% of JVM), 2.0× on the 3-vCPU Neoverse-N1, and 4.3× on the 10-vCPU
  Apple Silicon VM (to 93% of JVM), while **parallel FUSE write beat JVM MT on all three hosts**
  (+16% on Xeon, +45% on Neoverse-N1, +26% on M1 Max).
- **Peak RSS and startup**: 52–69× faster cold `--version`, 3–8× faster mount ready, and 2.9–3.5×
  smaller peak RSS (121–153 MiB vs 349–497 MiB).
- **Remaining read gap on Neoverse-N1**: Native MT reaches 69% of JVM MT parallel read (770 vs
  1112 MiB/s) at comparable CPU usage (2.35 vs 2.18 cores) because GraalVM CE 25 registers separate
  `CounterModeAES` and `GHASHProcessBlocks` stubs rather than HotSpot C2's stitched AArch64 AES-GCM
  intrinsic.

## Known limitations

- On `libfuse 3.2–3.11` (prior to `fuse_loop_cfg_create()`, e.g. RHEL 9's `fuse3-libs` 3.10.2),
  idle FUSE worker pthreads are destroyed above `max_idle_threads`, and SubstrateVM 25 does not
  automatically detach exiting foreign pthreads after an FFM upcall. Check your installed `libfuse`
  version (via your package manager or `fusermount3 --version`) and pass `-mop -s` or raise
  `max_idle_threads` on `< 3.12` hosts with bursty thread churn. On `libfuse >= 3.12` workers are
  kept alive until unmount (`max_idle_threads=-1` by default), avoiding thread churn.
- Per-core AArch64 AES-GCM throughput trails HotSpot C2 because GraalVM CE 25 registers separate
  `CounterModeAES` and `GHASHProcessBlocks` stubs rather than HotSpot's stitched AES-GCM intrinsic,
  and GraalVM CE uses single-threaded Serial GC without PGO.
- The image is 59–62 MB, ~8 MB of which exists only to make the optional FUSE path reachable.
  Dropping the jfuse reachability entries yields a ~37 MB binary that can do everything except
  FUSE.
- Native Image still keeps the `java.security` providers, so the binary is not hardened
  against memory forensics in the way a Rust implementation could be; decrypted data lives in
  ordinary heap. That limitation is inherited from the Java design, not introduced by AOT.
- The image is bound to the platform and CPU baseline it was built for (Linux x86_64 or aarch64
  here); other platforms need their own build host, a `+aes` binary needs an ARMv8.1+ core with
  crypto extensions, and a `haswell` binary needs an x86-64-v3 + AES-NI/PCLMUL CPU (Intel Haswell /
  AMD Excavator or newer).
