# Schedule data source

This branch is the stable, branch-independent source for the read-only MahaMart expiry inspection schedule.

## Canonical data file
- `app/src/main/assets/inspection_schedule.json`

## Rules
- Keep this branch named `schedule-data`; do not rename or delete it.
- Update the JSON here whenever the inspection calendar changes.
- Read-only HTML pages must fetch the JSON from:
  `https://raw.githubusercontent.com/rajuuddanti/Expiry/schedule-data/app/src/main/assets/inspection_schedule.json`
- Do not make the HTML depend on an Android feature branch name.
- Do not merge this branch into `main`. It is a standalone data source.
- When creating new development branches, the HTML may be copied with its stable URL; schedule data itself remains hosted here.
