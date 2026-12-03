param(
    [Parameter(Mandatory=$true)][string]$Serial,
    [string]$Adb = "adb",
    [ValidateSet("com.picapico.audioshare.official","com.picapico.audioshare.official.debug","com.picapico.audioshare.stable","com.picapico.audioshare.stable.debug","com.picapico.audioshare")]
    [string]$Package = "com.picapico.audioshare.official",
    [string]$OutputDirectory = ".\audio-diagnostics"
)
$ErrorActionPreference = "Stop"
$targetDirectory = Join-Path $OutputDirectory (Get-Date -Format "yyyyMMdd-HHmmss-fff")
New-Item -ItemType Directory -Force -Path $targetDirectory | Out-Null
function Save-AdbOutput([string]$Name, [string[]]$Arguments) {
    & $Adb -s $Serial @Arguments 2>&1 | Out-File -Encoding utf8 (Join-Path $targetDirectory $Name)
    if ($LASTEXITCODE -ne 0) { Write-Warning "adb failed for $Name; see its output." }
}
Save-AdbOutput "model.txt" @("shell", "getprop", "ro.product.model")
Save-AdbOutput "android.txt" @("shell", "getprop", "ro.build.version.release")
Save-AdbOutput "sdk.txt" @("shell", "getprop", "ro.build.version.sdk")
Save-AdbOutput "coloros.txt" @("shell", "getprop", "ro.build.version.opporom")
Save-AdbOutput "package.txt" @("shell", "dumpsys", "package", $Package)
Save-AdbOutput "audio.txt" @("shell", "dumpsys", "audio")
Save-AdbOutput "audioflinger.txt" @("shell", "dumpsys", "media.audio_flinger")
Save-AdbOutput "logcat.txt" @("logcat", "-d", "-v", "threadtime", "-t", "3000", "AudioShareService:V", "AudioTrackEngine:V", "AudioShareOpenSL:V", "AudioTrack:V", "AudioFlinger:V", "AudioPolicyManager:V", "AndroidRuntime:E", "*:S")
Write-Output "Saved diagnostics to $targetDirectory. Review device and app information before sharing the files."
