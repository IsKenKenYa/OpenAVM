# Contributing to OpenAVM

Please read [AGENTS.md](AGENTS.md) and the [feature matrix](docs/architecture/feature-map.md) before proposing a change. Issues and pull requests are welcome in English or Chinese.

## Reuse and licensing

Check the [upstream inventory](docs/architecture/reuse-and-refresh.md) first. Describe which upstream component you used, the revision and any local patches. Keep the license and attribution in [THIRD_PARTY.md](THIRD_PARTY.md). OpenAVM's own code uses [AGPL-3.0-only](LICENSE). Keep proprietary material, ROMs, private keys, APKs and device dumps out of the repository.

## Translate the host

The host uses Android resources under [res](host-app/app/src/main/res). Add each user-facing string to `values/` in English and `values-zh/` in Chinese. Use `stringResource` in Compose and `getString` elsewhere. Use numbered format arguments so translations can reorder values. Keep protocol tokens, package names and log identifiers independent of locale.

Check both app languages with Android's per-app language setting. Verify long labels, enlarged fonts and confirmation buttons on a small display. The Guest has its own language settings.

## Verify your change

Run the relevant checks in [AGENTS.md](AGENTS.md) with existing caches. For host UI changes, run `./gradlew :app:testDebugUnitTest :app:assembleDebug` from `host-app/` and inspect Android Lint translation findings. Use `gradlew.bat` on Windows.

Include the tested build, device model, Android version, Guest image build, steps and actual results in your pull request. Identify untested paths. For display changes report the requested rate, active mode, measurement window and unique presentation timestamps. Compare equivalent workloads on the same device. Remove serial numbers, account data and private paths from evidence.
