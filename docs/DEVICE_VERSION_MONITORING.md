# Device version monitoring

## Identity
- Android already reads `Settings.Secure.ANDROID_ID` and sends its SHA-256 hash as `device_hash` to the existing `store-access` Edge Function.
- `installation_id` is an app-installation identifier and is not used as the physical-device key.
- `private.expiry_device_registry` keeps the store-specific device ID for each Android device and store. Switching stores updates the current monitoring row; switching back reuses the device ID previously assigned to that device/store pair.

## Database changes
Migration: `202611290003_device_version_monitoring.sql`

- Adds `device_hash` and `version_updated_at` to `public.app_installations`.
- Backfills the hash by matching existing installation rows to `private.expiry_device_registry`.
- Collapses duplicate installation rows for the same Android ID hash, retaining the most recently seen row.
- Changes `private.store_device_access` so registration and confirmed store switches upsert by `device_hash`, not `installation_id`.
- Creates `public.store_device_version_status` with:
  - `store`
  - `device_id`
  - `latest_app_version`
  - `updated`
  - `current_version`
  - `last_updated`

The `updated` flag compares numeric app version codes, not version-name strings. `last_updated` changes only when the reported installed app version changes. Repeated logins update `last_seen_at` without changing `last_updated`.

## Existing data note
At migration time, the three Dharmaram rows in `app_installations` all matched the same `device_hash` in `private.expiry_device_registry`. The migration retained the most recently seen row for that Android ID. If two physically separate devices are expected, each must report a distinct Android ID hash; check both devices after they next sign in.

## No Android configuration changes
The existing Android code already supplies the hashed Android ID and current app version to the Edge Function. No Supabase URL/key, `local.properties`, package ID, or app configuration changes are required.


## 2026-11-29 — Installed-version reporting follow-up

- Android source on this branch is configured as versionName `2.5.4`, versionCode `10` in `app/build.gradle.kts`.
- Added `StoreAccessClient.reportInstalledVersion()` and an app-start call for an already-authenticated saved session. This reports the installed version without requiring logout, reinstall, or a new login.
- Added the `report-version` action to `supabase/functions/store-access/index.ts`. It validates the bearer session, checks that the supplied device hash matches the session device hash, and calls the dedicated `report_installed_version` RPC.
- Added migration file `supabase/migrations/202611290004_report_installed_version.sql`. It updates the existing `public.app_installations` row by device hash or inserts a row using the already-registered store/device ID. It does not allocate a new device ID or change login/store-switch behavior.
- Live Supabase deployment completed: migration recorded as `20261129123615 / report_installed_version`; `store-access` Edge Function is ACTIVE at version 8. The public and private RPCs were verified to exist.
- Post-deployment database check still showed the existing two Dharmaram installations at versionName `2.5.3` / versionCode `9`, the release row at `2.5.3` / code `9`, and both device status rows at `2.5.3`. Therefore the new phone report has **not yet been confirmed**. Do not manually overwrite these rows or claim the device is on 2.5.4 until the installed APK version and a successful report are verified.
- Next verification: check Android App info for the installed version, open the app online with its saved session, then inspect `app_installations.last_seen_at`, `app_version_name`, `app_version_code`, and `version_updated_at` for that device. If it remains unchanged, inspect the Edge Function logs and the app's report request path.
- Preserve Supabase URL/key, `local.properties`, existing Room data, archive data, and login/session state. No logout, uninstall, or data clear is part of this fix.


## Follow-up fix — 2026-11-29

- Improved the app-start version report in `MainActivity.kt`: it now makes up to three attempts with short increasing delays and writes success/failure details to Logcat under tag `ExpiryVersionReport`. Failures remain non-blocking and do not clear, replace, or revoke the saved session.
- Published release metadata row `version_code=10`, `version_name=2.5.4`, `min_supported_version_code=9`, `is_mandatory=false` in `public.app_releases`. The existing 2.5.3 release row was retained.
- The two existing installation rows and their derived device status still report 2.5.3/code 9 as of this check. The installed phone report is not yet proven; it must be verified after installing/running the 2.5.4 APK with network access.
- Latest Android change commit: `50556a458c025c95de42f8a08eadbe6323e0b92a`.
