# Check the exact Android exports, including all extracted file bytes.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
if ($env:EXPECTED_SHA256 -cnotmatch '^[0-9a-f]{64}$') { throw 'Missing candidate hash' }
if ($env:EXPECTED_TEST_SHA256 -cnotmatch '^[0-9a-f]{64}$') { throw 'Missing test package hash' }

foreach ($api in '17', '25') {
    $folder = Join-Path $PWD "reports/emulator-export-api-$api"
    $summary = Get-Content -LiteralPath "$folder/verified.json" -Raw -Encoding UTF8 | ConvertFrom-Json
    $archive = Get-Item -LiteralPath "$folder/report.zip"
    $hash = (Get-FileHash -LiteralPath $archive.FullName -Algorithm SHA256).Hash
    if ($summary.api -ne $api -or $summary.apk_sha256 -cne $env:EXPECTED_SHA256 -or
        $summary.test_apk_sha256 -cne $env:EXPECTED_TEST_SHA256 -or
        $archive.Length -ne $summary.bytes -or $hash -ne $summary.sha256) {
        throw "Wrong candidate, test package, API, ZIP size or SHA-256 on API $api"
    }
    # The screenshot measurement must belong to the same run and background result.
    if ($summary.background -cnotin 'hidden', 'independent' -or $summary.window -cnotin 'SERVICE', 'ACTIVITY' -or
        -not $summary.pixels.StartsWith("PIXELS_PASS API=$api ") -or
        -not $summary.pixels.Contains(" mode=$($summary.background) ")) {
        throw "Screenshot result does not match the report on API $api"
    }

    $target = Join-Path $folder 'expanded'
    if (Test-Path -LiteralPath $target) { throw "Extraction directory already exists on API $api" }
    Expand-Archive -LiteralPath $archive.FullName -DestinationPath $target
    $manifest = Join-Path $target 'SHA256-MANIFEST.txt'
    if ((Get-FileHash -LiteralPath $manifest -Algorithm SHA256).Hash -ne $summary.manifest_sha256) {
        throw "Extracted manifest differs from the Linux copy on API $api"
    }
    $lines = [IO.File]::ReadAllLines($manifest, [Text.Encoding]::UTF8)
    if ($lines[0] -cne 'SHA256  BYTES  PATH' -or $lines.Length -ne $summary.files) {
        throw "Manifest header or file count mismatch on API $api"
    }
    $files = [Collections.Generic.Dictionary[string, IO.FileInfo]]::new([StringComparer]::Ordinal)
    foreach ($file in Get-ChildItem -LiteralPath $target -Recurse -File -Force) {
        $relative = $file.FullName.Substring($target.Length + 1).Replace('\', '/')
        if ($relative -cne 'SHA256-MANIFEST.txt') { $files.Add($relative, $file) }
    }
    for ($i = 1; $i -lt $lines.Length; $i++) {
        if ($lines[$i] -cnotmatch '^([0-9a-f]{64})  ([0-9]+)  (.+)$') {
            throw "Invalid manifest row $i on API $api"
        }
        $expectedHash = $Matches[1]
        $expectedSize = [long]$Matches[2]
        $name = $Matches[3]
        if (-not $files.ContainsKey($name)) { throw "Missing or duplicate row $i on API $api" }
        $file = $files[$name]
        if ($file.Length -ne $expectedSize -or
            (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash -ne $expectedHash) {
            throw "Extracted file size or SHA-256 mismatch at row $i on API $api"
        }
        [void]$files.Remove($name)
    }
    if ($files.Count) { throw "Extra extracted files on API $api" }
    "WINDOWS_PASS API=$api Expand-Archive files=$($lines.Length) bytes=$($archive.Length) sha256=$($hash.ToLowerInvariant()) apk=$env:EXPECTED_SHA256 test=$env:EXPECTED_TEST_SHA256 background=$($summary.background) window=$($summary.window)"
}
