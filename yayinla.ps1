<#
HakoPlayer'ı tek komutla yayınlar: test + derleme, imza/sürüm denetimi, version.json, commit, push, GitHub release.

  .\yayinla.ps1 -Surum 2.4.1 -Notlar "Çıkınca tamamen kapanır", "Yeni simgeler"
  .\yayinla.ps1 -Surum 2.4.1 -Notlar "..." -Deneme     # hiçbir şey yayınlamaz, dosyaları geri alır

Yayınlamadan önce tüm değişiklikler commit edilmiş olmalı. Herhangi bir denetim tutmazsa durur.
#>
param(
    [Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Surum,
    [Parameter(Mandatory)][string[]]$Notlar,
    [switch]$Deneme
)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

# Cihazlardaki kurulu sürümlerin imzası: farklı anahtarla imzalı APK güncelleme olarak kurulamaz
$Imza     = '8596448983d02a535f01b4b82085274438a24da63ddb56433fff3f5eeb92a6a2'
$AnaDepo  = 'smallsword82/hakoplayer'
$ApkDepo  = 'smallsword82/hakoplayer-release'
$Gradle   = Join-Path $PSScriptRoot 'app\build.gradle.kts'
$Json     = Join-Path $PSScriptRoot 'update\version.json'
$Apk      = Join-Path $PSScriptRoot 'app\build\outputs\apk\release\app-release.apk'
$UpdApk   = Join-Path $PSScriptRoot 'update\HakoPlayer.apk'
$Utf8     = New-Object Text.UTF8Encoding($false)

function Write-Step($m) { Write-Host "`n== $m" -ForegroundColor Cyan }
function Invoke-Native([string]$Hata, [scriptblock]$Komut) {
    & $Komut
    if ($LASTEXITCODE -ne 0) { throw $Hata }
}
function Set-Text($Yol, $Metin) { [IO.File]::WriteAllText($Yol, $Metin, $Utf8) }

Write-Step 'Ön denetim'
Invoke-Native 'git fetch başarısız.' { git fetch -q origin }
if (-not $Deneme) {
    if (git status --porcelain --untracked-files=no) { throw 'Commit edilmemiş değişiklikler var. Önce commit edin.' }
    $unutulan = git ls-files --others --exclude-standard -- app gradle
    if ($unutulan) { throw "Git'e eklenmemiş dosyalar var: $($unutulan -join ', ')" }
    git merge-base --is-ancestor origin/main HEAD
    if ($LASTEXITCODE -ne 0) { throw 'Bu dal origin/main''in gerisinde. Önce güncelleyin: git merge origin/main' }
    Invoke-Native 'GitHub oturumu yok. Önce: gh auth login' { gh auth status | Out-Null }
}
$eski = [IO.File]::ReadAllText($Json, $Utf8) | ConvertFrom-Json
if ([version]$Surum -le [version]$eski.versionName) { throw "Sürüm $($eski.versionName) zaten yayında; daha büyük bir sürüm verin." }
$kod = [int]$eski.versionCode + 1
Write-Host "$($eski.versionName) ($($eski.versionCode))  ->  $Surum ($kod)"

$eskiGradle = [IO.File]::ReadAllText($Gradle, $Utf8)
$bitti = $false
try {
    $yeni = $eskiGradle -replace 'versionCode = \d+', "versionCode = $kod" -replace 'versionName = "[^"]*"', "versionName = `"$Surum`""
    Set-Text $Gradle $yeni

    Write-Step 'Test ve derleme'
    Invoke-Native 'Test ya da derleme başarısız.' { .\gradlew.bat testDebugUnitTest assembleRelease --parallel -q }

    Write-Step 'İmza ve sürüm denetimi'
    $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
    $arac = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory |
        Where-Object { $_.Name -match '^\d+(\.\d+)+$' } | Sort-Object { [version]$_.Name } | Select-Object -Last 1
    if (-not $arac) { throw 'Android build-tools bulunamadı.' }
    $sertifika = (Invoke-Native 'APK imzası geçersiz.' { & (Join-Path $arac.FullName 'apksigner.bat') verify --print-certs $Apk }) -join "`n"
    if ($sertifika -notmatch $Imza) { throw 'APK YANLIŞ ANAHTARLA imzalı; yayınlanmadı.' }
    $bilgi = (Invoke-Native 'APK okunamadı.' { & (Join-Path $arac.FullName 'aapt.exe') dump badging $Apk }) -join "`n"
    if ($bilgi -notmatch "versionCode='$kod' versionName='$([regex]::Escape($Surum))'") { throw 'APK içindeki sürüm beklenenden farklı.' }
    Write-Host 'İmza ve sürüm doğru.' -ForegroundColor Green

    if ($Deneme) { Write-Host "`nDeneme bitti, hiçbir şey yayınlanmadı. APK: $Apk" -ForegroundColor Green; return }

    Write-Step 'Commit ve push'
    $not = ($Notlar | ForEach-Object { "• $_" }) -join "`n"
    Copy-Item $Apk $UpdApk -Force
    $metin = $not | ConvertTo-Json
    Set-Text $Json "{`n  `"versionCode`": $kod,`n  `"versionName`": `"$Surum`",`n  `"apk`": `"HakoPlayer.apk`",`n  `"notes`": $metin`n}`n"
    # Bu bilgisayarda git kimliği ayarlı değilse son commit'in sahibi kullanılır
    $ad = git log -1 --format=%an origin/main; $posta = git log -1 --format=%ae origin/main
    $kimlik = @('-c', "user.name=$ad", '-c', "user.email=$posta")
    $gecici = Join-Path ([IO.Path]::GetTempPath()) ("hako-" + [guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory $gecici | Out-Null
    $mesaj = Join-Path $gecici 'mesaj.txt'; Set-Text $mesaj "${Surum}: yayın`n`n$not`n"
    $notDosya = Join-Path $gecici 'not.txt'; Set-Text $notDosya $not

    # Önce APK deposu hazırlanır; iki commit de hazır olmadan hiçbir şey gönderilmez
    $kopya = Join-Path $gecici 'release'
    Invoke-Native 'APK deposu indirilemedi.' { git clone -q --depth 1 "https://github.com/$ApkDepo.git" $kopya }
    Copy-Item $UpdApk (Join-Path $kopya 'HakoPlayer.apk') -Force
    Copy-Item $Json (Join-Path $kopya 'version.json') -Force
    Invoke-Native 'APK deposuna commit edilemedi.' { git -C $kopya @kimlik commit -q -a -F $mesaj }
    Invoke-Native 'Dosyalar eklenemedi.' { git add app/build.gradle.kts update/version.json update/HakoPlayer.apk }
    Invoke-Native 'Commit edilemedi.' { git @kimlik commit -q -F $mesaj }
    $bitti = $true
    Invoke-Native 'Ana depoya push edilemedi. Commit yerelde duruyor.' { git push -q origin HEAD:main }
    Invoke-Native "APK deposuna push edilemedi. Hazır commit: $kopya" { git -C $kopya push -q origin HEAD:main }

    Write-Step 'GitHub release'
    $dosya = Join-Path $gecici "HakoPlayer-$Surum.apk"; Copy-Item $UpdApk $dosya
    Invoke-Native 'Ana depoda release oluşturulamadı.' { gh release create "v$Surum" $dosya -R $AnaDepo --target main -t "HakoPlayer $Surum" -F $notDosya }
    Invoke-Native 'APK deposunda release oluşturulamadı.' { gh release create $Surum $dosya -R $ApkDepo --target main -t "HakoPlayer $Surum" -F $notDosya }
    Remove-Item $gecici -Recurse -Force
    Write-Host "`nHakoPlayer $Surum yayında. Cihazlar birkaç dakika içinde görür (GitHub önbelleği)." -ForegroundColor Green
}
finally {
    if (-not $bitti) {
        # Yarıda kaldı ya da deneme: sürüm dosyalarını eski haline getir
        Set-Text $Gradle $eskiGradle
        if (-not $Deneme) { git restore --staged --worktree -- update/version.json update/HakoPlayer.apk app/build.gradle.kts }
    }
}
