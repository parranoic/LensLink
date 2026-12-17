$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot
if (!$env:ANDROID_HOME -and !$env:ANDROID_SDK_ROOT) {
    $candidate = Join-Path $env:LOCALAPPDATA 'Android/Sdk'
    if (!(Test-Path $candidate)) { throw 'Set ANDROID_HOME to the installed Android SDK.' }
    $env:ANDROID_HOME = $candidate
}
if (!$env:LENSLINK_KEYSTORE) {
    $signing = Join-Path $root '.tools/signing'
    New-Item -ItemType Directory -Force $signing | Out-Null
    $env:LENSLINK_KEYSTORE = Join-Path $signing 'lenslink.p12'
    $passwordFile = Join-Path $signing 'signing-password.xml'
    $env:LENSLINK_KEY_ALIAS = 'lenslink'
    if (!(Test-Path $passwordFile)) {
        if (Test-Path $env:LENSLINK_KEYSTORE) { throw 'The signing password is missing. Restore it before rebuilding the APK.' }
        $bytes = New-Object byte[] 24
        $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
        try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
        [Convert]::ToBase64String($bytes) | ConvertTo-SecureString -AsPlainText -Force | Export-Clixml $passwordFile
    }
    $secure = Import-Clixml $passwordFile
    $env:LENSLINK_STORE_PASSWORD = [Net.NetworkCredential]::new('', $secure).Password
    $env:LENSLINK_KEY_PASSWORD = $env:LENSLINK_STORE_PASSWORD
    if (!(Test-Path $env:LENSLINK_KEYSTORE)) {
        & keytool -genkeypair -storetype PKCS12 -keystore $env:LENSLINK_KEYSTORE -alias $env:LENSLINK_KEY_ALIAS `
            -storepass:env LENSLINK_STORE_PASSWORD -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=LensLink'
        if ($LASTEXITCODE) { throw 'APK signing key generation failed.' }
    }
}
foreach ($credential in @('LENSLINK_STORE_PASSWORD','LENSLINK_KEY_ALIAS','LENSLINK_KEY_PASSWORD')) {
    if (![Environment]::GetEnvironmentVariable($credential)) { throw "Missing $credential." }
}
try {
    & "$root/android/gradlew.bat" -p "$root/android" --no-daemon :app:assembleRelease
    if ($LASTEXITCODE) { throw 'Android build failed.' }
    $apk = "$root/android/app/build/outputs/apk/release/app-release.apk"
    if (!(Test-Path $apk)) { throw 'Gradle did not produce the signed release APK.' }
    New-Item -ItemType Directory -Force "$root/releases" | Out-Null
    Copy-Item $apk "$root/releases/LensLink.apk" -Force
} finally {
    Remove-Item Env:LENSLINK_STORE_PASSWORD,Env:LENSLINK_KEY_PASSWORD -ErrorAction SilentlyContinue
}

