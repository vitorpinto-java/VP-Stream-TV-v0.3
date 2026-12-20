$ErrorActionPreference = 'Stop'
$taskRoot = [System.IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..'))
$taskTools = Join-Path $taskRoot 'tools\ffmpeg'
$taskBinary = Join-Path $taskTools 'ffmpeg-9.1-essentials_build\bin\ffmpeg.exe'
if (Test-Path -LiteralPath $taskBinary) {
    Write-Output "FFmpeg já disponível em $taskBinary"
    exit 0
}
New-Item -ItemType Directory -Path $taskTools -Force | Out-Null
$taskArchive = Join-Path $taskTools 'ffmpeg-9.1-essentials_build.zip'
$taskUrl = 'https://www.gyan.dev/ffmpeg/builds/packages/ffmpeg-9.1-essentials_build.zip'
$taskChecksum = 'b9bbbb3acece000cbeec994f856649354e52c773807841e78908374b24d658fd'
& curl.exe --fail --location --retry 2 --silent --show-error --output $taskArchive $taskUrl
if ($LASTEXITCODE -ne 0) { throw 'Não foi possível descarregar o FFmpeg.' }
if ((Get-FileHash -LiteralPath $taskArchive -Algorithm SHA256).Hash.ToLowerInvariant() -ne $taskChecksum) {
    throw 'O checksum do FFmpeg não corresponde à versão verificada. O ficheiro não será executado.'
}
Expand-Archive -LiteralPath $taskArchive -DestinationPath $taskTools -Force
if (-not (Test-Path -LiteralPath $taskBinary)) { throw 'O pacote não contém o executável esperado.' }
Remove-Item -LiteralPath $taskArchive
Write-Output "FFmpeg instalado apenas neste projeto: $taskBinary"
