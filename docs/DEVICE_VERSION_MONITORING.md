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
