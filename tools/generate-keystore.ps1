# Genera el keystore de release "LBs" para ALTV.
# Requisito: keytool (viene con Android Studio -> jbr\bin, o cualquier JDK).
# Uso:  powershell -ExecutionPolicy Bypass -File tools\generate-keystore.ps1

$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$keystore = Join-Path $root "altv-release.jks"

# Buscar keytool: Android Studio JBR primero, luego PATH
$keytool = $null
$studioJbr = "C:\Program Files\Android\Android Studio\jbr\bin\keytool.exe"
if (Test-Path $studioJbr) { $keytool = $studioJbr }
else {
    $cmd = Get-Command keytool -ErrorAction SilentlyContinue
    if ($cmd) { $keytool = $cmd.Source }
}
if (-not $keytool) {
    Write-Error "No se encontro keytool. Instala Android Studio o un JDK 17+."
}
Write-Host "Usando: $keytool"

if (Test-Path $keystore) {
    Write-Host "Ya existe $keystore — se omitira (borralo si quieres regenerar)."
    exit 0
}

# Password por defecto: cambialo si quieres (debe coincidir con los Secrets).
$password = Read-Host "Password del keystore (Enter = altv2024!)" -AsSecureString
$plain = [Runtime.InteropServices.Marshal]::PtrToStringAuto(
    [Runtime.InteropServices.Marshal]::SecureStringToBSTR($password))
if ([string]::IsNullOrEmpty($plain)) { $plain = "altv2024!" }

& $keytool -genkeypair -v `
    -keystore $keystore `
    -storetype JKS `
    -alias lbs `
    -keyalg RSA -keysize 2048 -validity 10000 `
    -storepass $plain -keypass $plain `
    -dname "CN=LBs, OU=ALTV, O=LBs, L=Caracas, ST=DC, C=VE"

if ($LASTEXITCODE -eq 0) {
    Write-Host ""
    Write-Host "Keystore creado: $keystore"
    Write-Host "Alias: lbs"
    Write-Host ""
    Write-Host "Siguiente paso — genera el BASE64 para GitHub Secrets:"
    Write-Host "  [Convert]::ToBase64String([IO.File]::ReadAllBytes('$keystore')) | Set-Clipboard"
}
