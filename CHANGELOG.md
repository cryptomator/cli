# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

The changelog starts with version 0.6.2.
Changes to prior versions can be found on the [Github release page](https://github.com/cryptomator/cli/releases).

## [Unreleased](https://github.com/cryptomator/cli/compare/0.7.1...HEAD)

No changes yet.


## [0.7.1](https://github.com/cryptomator/cli/releases/tag/0.7.1) - 2026-12-21

### Fixed

* macOS app is killed at launch ([#114](https://github.com/cryptomator/cli/issues/114), [#115](https://github.com/cryptomator/cli/pull/115))


## [0.7.0](https://github.com/cryptomator/cli/releases/tag/0.7.0) - 2026-12-11

### Added

* Command `create` to create a new vault with default settings ([#101](https://github.com/cryptomator/cli/pull/101))

### Changed

* Update org.cryptomator:cryptofs from 2.8.0 to 2.12.1
* Update org.cryptomator:webdav-nio-adapter from 2.0.10 to 4.0.0-beta1
* Update org.cryptomator:fuse-nio-adapter from 5.0.5 to 7.0.1
* Update org.slf4j:slf4j-api from 2.0.17 to 2.0.20
* Update ch.qos.logback:logback-* from 1.5.18 to 1.6.8
* Update org.fusesource.jansi:jansi from 2.4.1 to 2.4.3
* Update build JDK from 24.0.0+36 to 27.0.1.1+4 (Zulu instead of Temurin on macOS x64)

### Fixed

* An empty password file causes a meaningful error message instead of an `IndexOutOfBoundsException`

### Security

* Fix deserialization vulnerabilities CVE-2026-9828 and CVE-2026-10532 in logback


## [0.6.2](https://github.com/cryptomator/cli/releases/tag/0.6.2) - 2025-04-10

### Changed

* Update org.cryptomator:cryptofs from 2.7.1 to 2.8.0
* Update org.cryptomator:webdav-nio-adapter from 2.0.7 to 2.0.10
* Update org.cryptomator:fuse-nio-adapter from 5.0.4 to 5.0.5
* Update org.slf4j:slf4j-api from 2.0.16 to 2.0.17
* Update ch.qos.logback:logback-* from 1.5.13 to 1.5.18
* Update build JDK from 23 to 24.0.0+36

### Fixed

* Mount fails with libfuse3.17.1 ([#87](https://github.com/cryptomator/cli/issues/87))
