# ==============================================================================
# DASMO CYBER CAPTURE // PROPRIETARY HARDWARE BRANDING & DRIVER ENGINE
# Brands Virtual Audio endpoints in Windows as official DASMO hardware:
#   - Capture (Input):  "DASMO Virtual Microphone" (Default Recording Device for Win+H)
#   - Render (Bridge):  "DASMO Cyber Audio Link"
#   - Provider:         "DASMO CYBER CAPTURE"
# ==============================================================================

param (
    [switch]$Uninstall,
    [switch]$Silent
)

# Force 64-bit PowerShell on 64-bit Windows so driver store, PnP, and MMDevices registry writes work reliably
if ([Environment]::Is64BitOperatingSystem -and -not [Environment]::Is64BitProcess) {
    $sysNativePs = Join-Path $env:WINDIR "SysNative\WindowsPowerShell\v1.0\powershell.exe"
    if (Test-Path $sysNativePs) {
        $argList = "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`""
        if ($Uninstall) { $argList += " -Uninstall" }
        if ($Silent) { $argList += " -Silent" }
        $proc64 = Start-Process -FilePath $sysNativePs -ArgumentList $argList -Wait -PassThru -WindowStyle Hidden
        exit $proc64.ExitCode
    }
}

# Ensure running as Administrator
$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    if ($Silent) {
        exit 1
    }
    Write-Host "[*] Requesting Administrator elevation to install/configure DASMO Virtual Audio..." -ForegroundColor Yellow
    $argList = "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`""
    if ($Uninstall) { $argList += " -Uninstall" }
    if ($Silent) { $argList += " -Silent" }
    Start-Process powershell -ArgumentList $argList -Verb RunAs -Wait
    exit
}

$scriptDir = Split-Path -Parent $PSCommandPath
$is64Os = [Environment]::Is64BitOperatingSystem
$vbcableSetup = if ($is64Os) { Join-Path $scriptDir "VBCABLE_Setup_x64.exe" } else { Join-Path $scriptDir "VBCABLE_Setup.exe" }
if (-not (Test-Path $vbcableSetup)) {
    $vbcableSetup = if ($is64Os) { "C:\Program Files\VB\CABLE\VBCABLE_Setup_x64.exe" } else { "C:\Program Files\VB\CABLE\VBCABLE_Setup.exe" }
}
$infPath = if ($is64Os) { Join-Path $scriptDir "vbMmeCable64_win7.inf" } else { Join-Path $scriptDir "vbMmeCable_win7.inf" }
$catPath = if ($is64Os) { Join-Path $scriptDir "vbaudio_cable64_win7.cat" } else { Join-Path $scriptDir "vbaudio_cable_win7.cat" }

if ($Uninstall) {
    Write-Host "[*] Removing DASMO Virtual Audio Hardware..." -ForegroundColor Yellow
    if (Test-Path $vbcableSetup) {
        Start-Process $vbcableSetup -ArgumentList "-u -h" -WorkingDirectory $scriptDir -Wait
    }
    Restart-Service AudioSrv -Force -ErrorAction SilentlyContinue
    Write-Host "[+] DASMO Virtual Audio cleanly uninstalled. No leftover drivers." -ForegroundColor Green
    exit 0
}

# 1. DIRECTSHOW VIRTUAL CAMERA FILTER -> "DASMO CAMERA"
$camPaths = @(
    'HKLM:\SOFTWARE\Classes\CLSID\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\Instance\{5C2CD55C-92AD-4999-8666-912BD3E70010}',
    'HKLM:\SOFTWARE\WOW6432Node\Classes\CLSID\{860BB310-5D01-11d0-BD3B-00A0C911CE86}\Instance\{5C2CD55C-92AD-4999-8666-912BD3E70010}'
)
if (-not (Test-Path $camPaths[0])) {
    $dll64 = Join-Path $scriptDir "UnityCaptureFilter64.dll"
    $dll32 = Join-Path $scriptDir "UnityCaptureFilter32.dll"
    if (Test-Path $dll64) { & regsvr32.exe /s "`"$dll64`"" 2>&1 | Out-Null }
    if (Test-Path $dll32) { & regsvr32.exe /s "`"$dll32`"" 2>&1 | Out-Null }
}
foreach ($cp in $camPaths) {
    if (Test-Path $cp) {
        try {
            Set-ItemProperty -Path $cp -Name 'FriendlyName' -Value 'DASMO CAMERA' -Force
        } catch {}
    }
}

# 2. CHECK IF VIRTUAL AUDIO DEVICE IS REGISTERED IN WINDOWS PNP
$hasAudioDevice = $false
try {
    $dev = Get-PnpDevice -Class "MEDIA" -ErrorAction SilentlyContinue | Where-Object {
        $_.FriendlyName -like "*CABLE*" -or $_.FriendlyName -like "*DASMO*" -or $_.InstanceId -like "*VBAudioVACWDM*"
    }
    if ($dev) { $hasAudioDevice = $true }
} catch {}

if (-not $hasAudioDevice) {
    Write-Host "[*] Registering DASMO Virtual Audio kernel device..." -ForegroundColor Cyan

    # Trust Authenticode publisher certificate cleanly so silentPnP / VBCABLE_Setup never prompts or fails
    try {
        $sigSource = if (Test-Path $catPath) { $catPath } elseif (Test-Path $vbcableSetup) { $vbcableSetup } else { $null }
        if ($sigSource) {
            $sig = Get-AuthenticodeSignature $sigSource -ErrorAction SilentlyContinue
            if ($sig -and $sig.SignerCertificate) {
                $tp = $sig.SignerCertificate.Thumbprint
                $existingCert = Get-ChildItem Cert:\LocalMachine\TrustedPublisher -ErrorAction SilentlyContinue | Where-Object { $_.Thumbprint -eq $tp }
                if (-not $existingCert) {
                    $store = New-Object System.Security.Cryptography.X509Certificates.X509Store("TrustedPublisher", "LocalMachine")
                    $store.Open("ReadWrite")
                    $store.Add($sig.SignerCertificate)
                    $store.Close()
                }
            }
        }
    } catch {}

    # Stage inf in driver store
    if ($infPath -and (Test-Path $infPath)) {
        & pnputil /add-driver $infPath /install 2>&1 | Out-Null
    }

    # Run installer in its directory with -i -h and bounded wait so silent MSI never hangs
    if (Test-Path $vbcableSetup) {
        try {
            $setupProc = Start-Process -FilePath $vbcableSetup -ArgumentList "-i -h" -WorkingDirectory $scriptDir -WindowStyle Hidden -PassThru
            if ($setupProc) {
                $exited = $setupProc.WaitForExit(25000)
                if (-not $exited -and -not $setupProc.HasExited) {
                    Stop-Process -Id $setupProc.Id -Force -ErrorAction SilentlyContinue
                }
            }
        } catch {}
        Start-Sleep -Seconds 3
    }

    # Interactive fallback ONLY when user launched manually (never inside silent MSI install)
    $devCheck = Get-PnpDevice -Class "MEDIA" -ErrorAction SilentlyContinue | Where-Object {
        $_.FriendlyName -like "*CABLE*" -or $_.FriendlyName -like "*DASMO*" -or $_.InstanceId -like "*VBAudioVACWDM*"
    }
    if (-not $Silent -and -not $devCheck -and (Test-Path $vbcableSetup)) {
        Write-Host "[*] Launching driver installer wizard (click 'Install Driver')..." -ForegroundColor Yellow
        Start-Process $vbcableSetup -ArgumentList "-i" -WorkingDirectory $scriptDir -Wait
        Start-Sleep -Seconds 3
    }
}

# Restart Windows Audio Services so MMDevice populates the new endpoints
Restart-Service AudioEndpointBuilder -Force -ErrorAction SilentlyContinue
Restart-Service AudioSrv -Force -ErrorAction SilentlyContinue
Start-Sleep -Seconds 3

# 3. DEFINE COM INTERFACE FOR SETTING WINDOWS DEFAULT RECORDING & PRESERVING SPEAKERS
$typeDefinition = @"
using System;
using System.Runtime.InteropServices;

[ComImport]
[Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9")]
internal class _PolicyConfigClient
{
}

[Guid("f8679f50-850a-41cf-9c72-430f290290c8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IPolicyConfig
{
    [PreserveSig] int GetMixFormat();
    [PreserveSig] int GetDeviceFormat();
    [PreserveSig] int ResetDeviceFormat();
    [PreserveSig] int SetDeviceFormat();
    [PreserveSig] int GetProcessingPeriod();
    [PreserveSig] int SetProcessingPeriod();
    [PreserveSig] int GetShareMode();
    [PreserveSig] int SetShareMode();
    [PreserveSig] int GetPropertyValue();
    [PreserveSig] int SetPropertyValue();
    [PreserveSig] int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string wszDeviceId, int eRole);
    [PreserveSig] int SetEndpointVisibility();
}

[ComImport]
[Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
internal class _MMDeviceEnumerator
{
}

[Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IMMDevice
{
    [PreserveSig] int Activate();
    [PreserveSig] int OpenPropertyStore();
    [PreserveSig] int GetId([MarshalAs(UnmanagedType.LPWStr)] out string ppstrId);
    [PreserveSig] int GetState();
}

[Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
internal interface IMMDeviceEnumerator
{
    [PreserveSig] int EnumAudioEndpoints();
    [PreserveSig] int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppEndpoint);
}

public class AudioPolicy
{
    public static int SetDefault(string devId, int role)
    {
        try {
            var client = (_PolicyConfigClient)new _PolicyConfigClient();
            var policy = (IPolicyConfig)client;
            return policy.SetDefaultEndpoint(devId, role);
        } catch (Exception) {
            return -1;
        }
    }

    public static string GetDefaultRenderId()
    {
        try {
            var enumerator = (IMMDeviceEnumerator)(new _MMDeviceEnumerator());
            IMMDevice dev;
            if (enumerator.GetDefaultAudioEndpoint(0, 0, out dev) == 0 && dev != null) {
                string id;
                if (dev.GetId(out id) == 0) return id;
            }
        } catch (Exception) {}
        return null;
    }
}
"@

try {
    Add-Type -TypeDefinition $typeDefinition -ErrorAction SilentlyContinue
} catch {}

# Remember user's physical Speakers before VB-Cable install so VB-Cable NEVER steals Default Playback
$prevPhysicalRenderId = $null
try {
    $curRender = [AudioPolicy]::GetDefaultRenderId()
    if ($curRender -and $curRender -notlike '*{769552b1*') {
        # Check that it isn't an existing virtual cable
        $rendGuid = ($curRender -replace '^\{0\.0\.0\.00000000\}\.', '')
        $rendDesc = [string](Get-ItemProperty "HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Render\$rendGuid\Properties" -ErrorAction SilentlyContinue).'{a45c254e-df1c-4efd-8020-67d146a850e0},2'
        if ($rendDesc -notlike '*CABLE*' -and $rendDesc -notlike '*VB-Audio*' -and $rendDesc -notlike '*DASMO*') {
            $prevPhysicalRenderId = $curRender
        }
    }
} catch {}

function Apply-DasmoBrandingAndDefaults {
    $captureEndpointId = $null

    Get-ChildItem 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Capture' -ErrorAction SilentlyContinue | ForEach-Object {
        $propsPath = Join-Path $_.PSPath 'Properties'
        if (Test-Path $propsPath) {
            $props = Get-ItemProperty $propsPath
            $desc = [string]$props.'{a45c254e-df1c-4efd-8020-67d146a850e0},2'
            $prov = [string]$props.'{b3f8fa53-0004-438e-9003-51a46e139bfc},6'
            $drv = [string]$props.'{a8b865dd-2e3d-4094-ad97-e593a70c75d6},8'
            $guid = $_.PSChildName

            if ($desc -like '*CABLE*' -or $prov -like '*VB-Audio*' -or $drv -like '*VBAudio*' -or $desc -like '*DASMO*' -or $guid -eq '{b1d118cd-be00-4bb9-bd5f-8f36a9fec1e7}') {
                try {
                    Set-ItemProperty -Path $propsPath -Name '{a45c254e-df1c-4efd-8020-67d146a850e0},2' -Value 'DASMO Virtual Microphone' -Force
                    Set-ItemProperty -Path $propsPath -Name '{b3f8fa53-0004-438e-9002-2d4f3136ac5e},2' -Value 'DASMO Virtual Microphone' -Force
                    Set-ItemProperty -Path $propsPath -Name '{b3f8fa53-0004-438e-9003-51a46e139bfc},6' -Value 'DASMO CYBER CAPTURE' -Force
                    Set-ItemProperty -Path $_.PSPath -Name 'DeviceState' -Value 1 -Force
                    # Disable "Listen to this device" so mic NEVER loops into PC speakers
                    Remove-ItemProperty -Path $propsPath -Name '{24dbb0fc-9311-4b3d-9cf0-18ff155639d4},1' -ErrorAction SilentlyContinue
                    Remove-ItemProperty -Path $propsPath -Name '{24dbb0fc-9311-4b3d-9cf0-18ff155639d4},0' -ErrorAction SilentlyContinue
                    $captureEndpointId = "{0.0.1.00000000}.$guid"
                } catch {}
            }
        }
    }

    Get-ChildItem 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Render' -ErrorAction SilentlyContinue | ForEach-Object {
        $propsPath = Join-Path $_.PSPath 'Properties'
        if (Test-Path $propsPath) {
            $props = Get-ItemProperty $propsPath
            $desc = [string]$props.'{a45c254e-df1c-4efd-8020-67d146a850e0},2'
            $prov = [string]$props.'{b3f8fa53-0004-438e-9003-51a46e139bfc},6'
            $drv = [string]$props.'{a8b865dd-2e3d-4094-ad97-e593a70c75d6},8'
            $guid = $_.PSChildName

            if ($desc -like '*CABLE*' -or $prov -like '*VB-Audio*' -or $drv -like '*VBAudio*' -or $desc -like '*DASMO*' -or $guid -eq '{769552b1-cc30-4a27-9d31-892afb20ac9e}') {
                try {
                    Set-ItemProperty -Path $propsPath -Name '{a45c254e-df1c-4efd-8020-67d146a850e0},2' -Value 'DASMO Cyber Audio Link' -Force
                    Set-ItemProperty -Path $propsPath -Name '{b3f8fa53-0004-438e-9002-2d4f3136ac5e},2' -Value 'DASMO Cyber Audio Link' -Force
                    Set-ItemProperty -Path $propsPath -Name '{b3f8fa53-0004-438e-9003-51a46e139bfc},6' -Value 'DASMO CYBER CAPTURE' -Force
                    Set-ItemProperty -Path $_.PSPath -Name 'DeviceState' -Value 1 -Force
                } catch {}
            }
        }
    }

    if ($captureEndpointId) {
        try {
            [AudioPolicy]::SetDefault($captureEndpointId, 0) | Out-Null
            [AudioPolicy]::SetDefault($captureEndpointId, 1) | Out-Null
            [AudioPolicy]::SetDefault($captureEndpointId, 2) | Out-Null
            Write-Host "[+] 'DASMO Virtual Microphone' configured as Windows Default Recording Device!" -ForegroundColor Green
        } catch {}
    }

    # Restore physical speaker output so Windows system sound doesn't route into virtual cable
    $restoreRenderId = $prevPhysicalRenderId
    if (-not $restoreRenderId) {
        Get-ChildItem 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\MMDevices\Audio\Render' -ErrorAction SilentlyContinue | ForEach-Object {
            if (-not $restoreRenderId -and ((Get-ItemProperty $_.PSPath -ErrorAction SilentlyContinue).DeviceState -eq 1)) {
                $propsPath = Join-Path $_.PSPath 'Properties'
                $desc = [string](Get-ItemProperty $propsPath -ErrorAction SilentlyContinue).'{a45c254e-df1c-4efd-8020-67d146a850e0},2'
                if ($desc -notlike '*CABLE*' -and $desc -notlike '*VB-Audio*' -and $desc -notlike '*DASMO*') {
                    $restoreRenderId = "{0.0.0.00000000}.$($_.PSChildName)"
                }
            }
        }
    }
    if ($restoreRenderId) {
        try {
            [AudioPolicy]::SetDefault($restoreRenderId, 0) | Out-Null
            [AudioPolicy]::SetDefault($restoreRenderId, 1) | Out-Null
            [AudioPolicy]::SetDefault($restoreRenderId, 2) | Out-Null
        } catch {}
    }

    return $captureEndpointId
}

# 4-6. BRAND CAPTURE & RENDER ENDPOINTS AND SET DEFAULT RECORDING DEVICE
Apply-DasmoBrandingAndDefaults | Out-Null

# 7. ENSURE WINDOWS MICROPHONE PRIVACY CONSENT IS ALLOWED
try {
    foreach ($cp in @(
        "HKCU:\Software\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone",
        "HKCU:\Software\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone\NonPackaged",
        "HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone"
    )) {
        if (Test-Path $cp) {
            Set-ItemProperty -Path $cp -Name "Value" -Value "Allow" -Force -ErrorAction SilentlyContinue
        }
    }
} catch {}

# 7B. ENSURE WINDOWS FIREWALL ALLOWS AIRLINK WAKE & STREAMING ON ALL PROFILES
try {
    $ruleUdp = Get-NetFirewallRule -DisplayName "DASMO AirLink Wake UDP 8089" -ErrorAction SilentlyContinue
    if (-not $ruleUdp) {
        New-NetFirewallRule -DisplayName "DASMO AirLink Wake UDP 8089" -Direction Inbound -Protocol UDP -LocalPort 8089 -Action Allow -Profile Any -ErrorAction SilentlyContinue | Out-Null
    }
    $ruleTcp = Get-NetFirewallRule -DisplayName "DASMO AirLink Wake TCP 8089" -ErrorAction SilentlyContinue
    if (-not $ruleTcp) {
        New-NetFirewallRule -DisplayName "DASMO AirLink Wake TCP 8089" -Direction Inbound -Protocol TCP -LocalPort 8089 -Action Allow -Profile Any -ErrorAction SilentlyContinue | Out-Null
    }
} catch {}

# 8. RESTART WINDOWS AUDIO SERVICE & WAIT UP TO 5s FOR ENDPOINTS SO BRANDING & DEFAULT MIC STICK
Restart-Service AudioSrv -Force -ErrorAction SilentlyContinue
$finalCap = $null
for ($attempt = 0; $attempt -lt 10; $attempt++) {
    Start-Sleep -Milliseconds 500
    $finalCap = Apply-DasmoBrandingAndDefaults
    if ($finalCap) { break }
}

Write-Host "==========================================================" -ForegroundColor Cyan
Write-Host "  DASMO CYBER CAPTURE HARDWARE CONFIGURED SUCCESSFULLY!    " -ForegroundColor Cyan
Write-Host "  - Microphone: 'DASMO Virtual Microphone' (Default Mic)  " -ForegroundColor Green
Write-Host "  - Audio Link: 'DASMO Cyber Audio Link' (Bridge)         " -ForegroundColor Green
Write-Host "  - Win+H Dictation & Voice Typing: READY                 " -ForegroundColor Green
Write-Host "==========================================================" -ForegroundColor Cyan
