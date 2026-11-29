# 2.5.6 Release & Update Rollout — Quick Reference

Date: 2026-11-29  
Repository: `rajuuddanti/Expiry`  
Branch: `feature/v2.5-login-data-archive`

## User decision

The user confirmed that v2.5.6 testing is complete, but does **not** want every store device to receive the update yet.

**Current decision: keep the shared live update manifest unchanged.** Use manual APK distribution only for specifically selected test devices until the user explicitly approves broad rollout.

## Build identity

- Version name: `2.5.6`
- Version code: `12`
- APK filename: `MahaMart-Expiry-Manager-v2.5.6.apk`
- APK SHA-256: `273d4191af1f780fe584ec1a11654de4bf2de9840e4e09410774d8efe5c18a5b`
- Compared against uploaded v2.5.1 APK.
- Signing certificate SHA-256 reported identical for both APKs:
  `85:5B:A8:E1:23:36:F7:DC:D6:BD:2D:F1:BA:99:1A:CC:12:9B:D8:25:92:F5:B1:98:95:C5:B7:B0:A4:86:7D:F5`
- Both APKs were identified as Android Debug-signed. Matching does not establish a production signing-key strategy.

## Update mechanism

The inspected app source `app/src/main/java/com/mahalaxmi/expiry/AppUpdateManager.kt` reads:
`https://raw.githubusercontent.com/rajuuddanti/Mahalaxmi-App-Updates/main/Expiry-Manager/update.json`

Expected JSON fields:
`versionCode`, `versionName`, `mandatory`, `releaseNotes`, `apkUrl`, `sha256`.

This is a single shared manifest. There is no per-store/device allowlist or staged rollout logic in the inspected code.

## Proposed manifest for a future all-device rollout

Not live and not to be uploaded until user approval:

```json
{
  "versionCode": 12,
  "versionName": "2.5.6",
  "mandatory": false,
  "releaseNotes": "Tested 2.5.6 release with stability improvements.",
  "apkUrl": "https://github.com/rajuuddanti/Expiry/releases/download/v2.5.6/MahaMart-Expiry-Manager-v2.5.6.apk",
  "sha256": "273d4191af1f780fe584ec1a11654de4bf2de9840e4e09410774d8efe5c18a5b"
}
```

Before using it, confirm the release/tag and APK asset URL actually exist and match the uploaded APK. Publishing a GitHub Release does not itself change this static manifest.

## Supabase version tracking

`public.app_releases` already has `version_code=12`, `version_name=2.5.6`. Do not insert another row for the same version.

## GitHub release-recording workflow

- Workflow: `.github/workflows/record-app-release.yml`
- Feature-branch workflow commit: `374a44567ee843520386fb55ffcb07c5fac7b011`
- Trigger was changed to tag push.
- User confirmed repository Actions secrets `SUPABASE_URL` and `SUPABASE_SERVICE_ROLE_KEY` are configured.
- No successful workflow run has been confirmed yet.
- No new 2.5.6 release/tag was created in this conversation.

## Exact branch safety rule

All follow-up work must remain on `feature/v2.5-login-data-archive`. Never merge into `main` unless the user explicitly reverses the instruction.

## Next steps

1. Check whether the 2.5.6 tag/release already exists.
2. If requested, publish the tested APK as a GitHub Release without changing the live manifest.
3. Keep the rollout manual and limited to selected devices.
4. Only change the shared manifest after explicit approval for all-device rollout.
5. Verify the Actions run if needed; do not duplicate the existing Supabase version row.
