# Building a GraalVM native image of Cryptomator CLI

This document describes how this fork builds a self-contained native binary of the CLI with
GraalVM Native Image, which upstream build steps are involved, why the upstream
`feature/native-cli` branch was not reused, and what the resulting binary can and cannot do.

Target: `x86_64 Linux`, GraalVM Community JDK 25 (`native-image` 25.0.5.1), JDK 25 toolchain.

## Quick start

```bash
export JAVA_HOME=/path/to/graalvm-community-25
export PATH="$JAVA_HOME/bin:$PATH"
./mvnw -B -Pnative -DskipTests package
./target/cryptomator-cli --help
```

Output: `target/cryptomator-cli`, a single ~50 MB executable with no JVM dependency.
The intermediate fat jar is `target/cli-0.7.0-SNAPSHOT-native-bundle.jar`.

Runtime requirements for the produced binary are the same as for the JVM build, minus the JVM:

- WebDAV mounting (`FallbackMounter`, `LinuxGioMounter`): none beyond `glibc`.
- FUSE mounting (`LinuxFuseMountProvider`): `libfuse3` plus a usable `/dev/fuse` and
  `fusermount3` with `CAP_SYS_ADMIN`.

## Why not simply reuse upstream `feature/native-cli`

Upstream experimented with this and parked it ("currently on hold") on GraalVM 22, where the
Foreign Function API in Native Image lacked `Arena.ofShared` and upcall handlers, which jfuse
needs. That branch also depends on a patched `cryptofs` 2.8.0-SNAPSHOT, JDK 22 and GraalVM 22,
so it does not apply to the current `develop` tree (JDK 25, `cryptofs` 2.8.0 release, jfuse 0.7.3).

GraalVM 25 does support upcalls on x64 Linux and does not require a shared arena in the jfuse
version used here, so the FFI path works without the upstream `cryptofs` patch. What was needed
instead: build-time initialization hygiene, SPI registration, and reachability metadata.

## Changes in this fork

1. `pom.xml`
   - exec plugin now uses `${java.home}/bin/java` instead of `java`; otherwise annotation
     processing for picocli runs on whatever JDK is first on `PATH`.
   - new `native` profile: `maven-shade-plugin` produces a fat jar, then `exec` invokes
     `build_native.sh`. Shade filters out `module-info.class`, signatures, and – for the
     `org.cryptomator:cryptofs` artifact only – the `java.nio.file.spi.FileSystemProvider`
     service file.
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
   – a base64-wrapped gzip of `reachability-metadata.json`; `build_native.sh` unwraps it next to
   the bundle and adds that directory to the image classpath. Contents are the merged output of
   three `native-image-agent` runs (`list-mounters`, `create`, `unlock` over WebDAV, `unlock`
   over FUSE) plus hand-written entries: logback `NopStatusListener`, 264 Caffeine cache classes
   with their `FACTORY` field, jfuse generated bindings, and 14 upcall / 16 downcall foreign
   descriptors.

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

Build flags used:

```bash
native-image -cp <fat-jar> -o <binary> -J-Xmx2600m -Ob \
  -H:+UnlockExperimentalVMOptions -H:+ForeignAPISupport \
  -H:+ReportExceptionStackTraces --enable-native-access=ALL-UNNAMED \
  --initialize-at-build-time=org.cryptomator.cli.LazyCryptoFileSystemProvider \
  org.cryptomator.cli.CryptomatorCli
```

`-Ob` (optimise for size) keeps the image around 50 MB; `-O2` or `-O3` grow it by 10–20 MB
for an unmeasurable gain on an I/O bound tool. Peak build memory stays under ~3 GB.

## Measurements

Same host, 2 vCPU, 4 GB, 512 KiB random payloads over the loopback WebDAV mount,
`FallbackMounter`.

| Metric | Native image | JVM (module path) |
| --- | --- | --- |
| `--version` wall time | 19–20 ms | 533–654 ms |
| Peak RSS for `--version` | 20 MB | 125–127 MB |
| WebDAV write, 10 files × 512 KiB | 285–307 ms | 230–527 ms |
| WebDAV read, 10 files × 512 KiB | 270–279 ms | 202–213 ms |
| Distribution size | one 50 MB binary | 44 KB jar + 18 MB modules + 0.7 MB libs |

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

### Native-image FUSE fix: forced single-threaded loop

GraalVM Native Image cannot service libfuse upcalls from the native threads created by
libfuse's multithreaded event loop (`fuse_loop_mt`). The mount point is established, but the
first filesystem operation (`ls`/`readdir`) hangs forever in kernel D state and no log output
is produced — the Java upcall stub never returns. This is a Substrate-VM limitation with
upcalls originating from arbitrary native pthreads (HotSpot handles this fine), reproducible
with both native-image 25.0.2 and 25.0.5.1, and is **not** present in the JVM build.

`MountSetup.prepareMountBuilder` therefore prepends the `-s` flag (libfuse single-threaded
loop) automatically when running in a native image with any jfuse-based mounter — every mount
provider shipped by `fuse-nio-adapter` lives in `org.cryptomator.frontend.fuse.mount` and
selects its loop the same way (`fuse_loop_mt` unless `-s` is in the mount flags), on libfuse
(Linux), macFUSE and FUSE-T (macOS) and WinFsp (Windows) alike. This routes FUSE callbacks
through the mounting Java thread, where the upcall works. WebDAV mounts never receive the flag,
and the JVM build is untouched, so its default multithreaded loop stays in place.

Only the Linux path could be exercised end to end here; the macOS and Windows branches are
covered by the same code path but have not been verified on real hardware.

## Known limitations

- FUSE runs single-threaded in the native image (forced `-s`). Correctness is unaffected, but
  concurrent FUSE throughput is lower than the JVM build's multithreaded loop.
- The image is 50 MB, ~8 MB of which exists only to make the optional FUSE path reachable.
  Dropping the jfuse reachability entries yields a ~42 MB binary that can do everything except
  FUSE.
- Native Image still keeps the `java.security` providers, so the binary is not hardened
  against memory forensics in the way a Rust implementation could be; decrypted data lives in
  ordinary heap. That limitation is inherited from the Java design, not introduced by AOT.
- The image is bound to x86_64 Linux; other platforms need their own build host.
