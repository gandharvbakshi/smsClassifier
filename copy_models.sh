#!/bin/bash
# Only the label metadata from the offline export belongs in the Android app.
set -eu
mkdir -p app/src/main/assets
cp ../android_model_exports/model_metadata.json app/src/main/assets/model_metadata.json
