# Error Lessons

### [ERR-0001] GitHub Actions rejected secrets in step condition
- **Date first seen**: 2026-12-17
- **Signature / Error message** (exact or regex pattern): `Unrecognized named-value: 'secrets'` in an `if` expression
- **Context**: `.github/workflows/build-all-releases.yml`, iOS artifact upload step
- **Root cause**: GitHub Actions does not allow the `secrets` context directly in that step-level `if` expression.
- **Solution that worked**: Gate the upload with `hashFiles('ios/dist/*.ipa') != ''` instead.
- **Alternative solutions tried**: None.
- **Status**: Active
- **Last verified**: 2026-12-18
- **Related files / PRs**: `.github/workflows/build-all-releases.yml`

### [ERR-0002] Unsupported macOS ARM hosted runner label/capacity
- **Date first seen**: 2026-12-17
- **Signature / Error message** (exact or regex pattern): `The configuration 'macos-14-arm64-us-default' is not supported`; `The job was not acquired by Runner of type hosted`; `Due to capacity constraints`
- **Context**: `desktop-macos-arm64` and `ios` GitHub Actions jobs
- **Root cause**: The selected macOS ARM hosted runner was unavailable or could not be acquired for the repository at that time.
- **Solution that worked**: Use `macos-latest` and bounded sequential retry matrix attempts; publish only from successful artifact-producing jobs.
- **Alternative solutions tried**: `macos-14`, which was rejected as unsupported.
- **Status**: Needs verification
- **Last verified**: 2026-12-18
- **Related files / PRs**: `.github/workflows/build-all-releases.yml`

### [ERR-0003] Ubuntu package name was not installable
- **Date first seen**: 2026-12-17
- **Signature / Error message** (exact or regex pattern): `E: Unable to locate package dpkg-deb`
- **Context**: Linux packaging job dependency installation
- **Root cause**: `dpkg-deb` is an executable supplied by the `dpkg` package, not the package name; the runner image also uses `libfuse2t64` instead of the older `libfuse2` name.
- **Solution that worked**: Install `dpkg` and try `libfuse2t64`, falling back to `libfuse2`.
- **Alternative solutions tried**: Installing `dpkg-deb` directly.
- **Status**: Active
- **Last verified**: 2026-12-18
- **Related files / PRs**: `.github/workflows/build-all-releases.yml`

### [ERR-0004] Android CI debug keystore missing
- **Date first seen**: 2026-12-17
- **Signature / Error message** (exact or regex pattern): `Keystore file '.../debug.keystore' not found for signing config 'debugConfig'`
- **Context**: Android debug build in GitHub Actions
- **Root cause**: The project explicitly references a repository-local debug keystore that is intentionally not committed.
- **Solution that worked**: Generate a temporary CI-only debug keystore with the expected alias/password before the debug build.
- **Alternative solutions tried**: None.
- **Status**: Active
- **Last verified**: 2026-12-18
- **Related files / PRs**: `.github/workflows/build-all-releases.yml`, `app/build.gradle.kts`

### [ERR-0005] Linux mount parser instantiated PosixPath on Windows
- **Date first seen**: 2026-12-17
- **Signature / Error message** (exact or regex pattern): `NotImplementedError: cannot instantiate 'PosixPath' on your system`
- **Context**: Windows desktop test that mocks the Linux mount parser
- **Root cause**: `PosixPath` cannot be constructed on Windows even for a mocked parser path.
- **Solution that worked**: Use `PurePosixPath` when running on Windows and the native `Path` implementation on non-Windows systems.
- **Alternative solutions tried**: Returning `PosixPath` unconditionally, which failed on Windows.
- **Status**: Active
- **Last verified**: 2026-12-18
- **Related files / PRs**: `desktop/smartdisksorter/core/disks.py`

### [ERR-0006] Windows duplicate-action count mismatch
- **Date first seen**: 2026-12-17
- **Signature / Error message** (exact or regex pattern): `AssertionError: 2 != 1` in `test_dry_run_execute_duplicates_sidecars_and_incremental_skip`
- **Context**: Windows desktop test suite, end-to-end planner test
- **Root cause**: A matching digest in the placed inventory path could leave `keep=None`, causing every current copy in the group to be emitted as a duplicate action. Windows exposed this through its filesystem/inventory behavior.
- **Solution that worked**: When a placed digest matches a current group, retain the first current item as a representative and only mark the remaining current items as duplicates.
- **Alternative solutions tried**: None.
- **Status**: Active
- **Last verified**: 2026-12-18
- **Related files / PRs**: `desktop/tests/test_end_to_end.py`, `desktop/smartdisksorter/core/planner.py`

### [ERR-0007] iOS Xcode project used invalid configuration-list ISA
- **Date first seen**: 2026-12-17
- **Signature / Error message** (exact or regex pattern): `Exception: unknown class name PBXConfigurationList`
- **Context**: iOS `xcodebuild` project parsing in the release workflow
- **Root cause**: Xcode project objects were labeled `PBXConfigurationList`; the valid ISA is `XCConfigurationList`.
- **Solution that worked**: Replace the three configuration-list `isa` values with `XCConfigurationList`.
- **Alternative solutions tried**: None.
- **Status**: Needs verification
- **Last verified**: 2026-12-18
- **Related files / PRs**: `ios/SmartDiskSorter.xcodeproj/project.pbxproj`

### [ERR-0009] iOS Xcode project used invalid build-configuration ISA
- **Date first seen**: 2026-12-18
- **Signature / Error message** (exact or regex pattern): `unknown class name PBXBuildConfiguration`; `The project ... is damaged and cannot be opened`
- **Context**: iOS `xcodebuild test` after the configuration-list correction
- **Root cause**: The six build-configuration objects were labeled `PBXBuildConfiguration`; Xcode expects `XCBuildConfiguration`.
- **Solution that worked**: Replace every build-configuration `isa` value with `XCBuildConfiguration`.
- **Alternative solutions tried**: None.
- **Status**: Needs verification
- **Last verified**: 2026-12-18
- **Related files / PRs**: `ios/SmartDiskSorter.xcodeproj/project.pbxproj`

### [ERR-0010] iOS CI hard-coded unavailable simulator
- **Date first seen**: 2026-12-18
- **Signature / Error message** (exact or regex pattern): `Unable to find a device matching the provided destination specifier`; `name:iPhone 15`
- **Context**: iOS XCTest step in `.github/workflows/build-all-releases.yml` via `ios/packaging/build_ios.sh`
- **Root cause**: The hosted Xcode image no longer included an iPhone 15 simulator, while newer iPhone simulator models were available.
- **Solution that worked**: Select the first available iPhone from `xcrun simctl list devices available`, trim leading and trailing whitespace, and retain `IOS_SIMULATOR_NAME` as an explicit override.
- **Alternative solutions tried**: Retrying the same hard-coded simulator three times.
- **Status**: Active
- **Last verified**: 2026-12-18
- **Related files / PRs**: `ios/packaging/build_ios.sh`

### [ERR-0011] Windows duplicate-action overcount on hosted runner
- **Date first seen**: 2026-12-18
- **Signature / Error message** (exact or regex pattern): `AssertionError: 2 != 1` in `test_dry_run_execute_duplicates_sidecars_and_incremental_skip`; report shows `Duplicates -> ToDelete: 0` before execution.
- **Context**: `desktop-windows-x64` job, `Run Desktop Python tests`, commit `4835017`.
- **Root cause**: The hosted Windows run still emitted two duplicate actions from the end-to-end fixture despite the placed-digest representative safeguard. The local Linux reproduction passes, so the remaining platform-specific input/grouping behavior is not yet isolated.
- **Solution that worked**: Under investigation; do not mask this with `continue-on-error` or weaken the assertion.
- **Alternative solutions tried**: Retaining one current representative when a placed digest matches the current duplicate group; this fixed an earlier failure but did not fully eliminate the hosted Windows reproduction.
- **Status**: Needs verification
- **Last verified**: 2026-12-18
- **Related files / PRs**: `desktop/tests/test_end_to_end.py`, `desktop/smartdisksorter/core/planner.py`, commit `4835017`

### [ERR-0008] Android release signing secrets unavailable
- **Date first seen**: 2026-12-17
- **Signature / Error message** (exact or regex pattern): `ERROR: Tag release requires ANDROID_KEYSTORE_BASE64, ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS, and ANDROID_KEY_PASSWORD secrets.`; GitHub API `HTTP 403: Resource not accessible by integration` for `actions/secrets/public-key`
- **Context**: Android release APK/AAB build on a `v*` tag
- **Root cause**: No release keystore secrets were configured, and the current GitHub token previously returned HTTP 403 when listing Actions secrets.
- **Solution that worked**: Pending; configure a release keystore and store it only as GitHub Actions secrets, never in Git.
- **Alternative solutions tried**: None.
- **Status**: Needs verification
- **Last verified**: 2026-12-18
- **Related files / PRs**: `.github/workflows/build-all-releases.yml`, `app/build.gradle.kts`
