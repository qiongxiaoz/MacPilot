#!/bin/zsh
# Check code identity without launching either app or changing privacy settings.
set -euo pipefail
if (( $# != 2 )); then
  echo "Usage: $0 <installed.app> <candidate.app>" >&2
  exit 2
fi

# A valid ad-hoc signature can still change on every rebuild. Require a
# trusted baseline, then test the new app against the old designated requirement.
codesign --verify --strict --deep -R="anchor trusted" "$1" || {
  echo "The installed app needs a trusted signing identity as the baseline." >&2
  exit 1
}
requirement=$(codesign -d -r- "$1" 2>&1 | sed -n 's/^.*designated => //p')
if [[ -z "$requirement" ]]; then
  echo "Cannot read the installed app's designated requirement." >&2
  exit 1
fi
codesign --verify --strict --deep -R="$requirement" "$2" || {
  echo "Upgrade rejected. Check APP_SIGN_ID and the app's bundle identifier." >&2
  exit 1
}
echo "Upgrade signing check passed."
