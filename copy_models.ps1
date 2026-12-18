# Only the label metadata from the offline export belongs in the Android app.
$ErrorActionPreference = "Stop"
$TargetDir = "app\src\main\assets"
New-Item -ItemType Directory -Force -Path $TargetDir | Out-Null
Copy-Item -LiteralPath "..\android_model_exports\model_metadata.json" -Destination $TargetDir
