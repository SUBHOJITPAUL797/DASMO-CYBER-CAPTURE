const fs = require('fs');

function encodePowerShellUtf16(scriptText) {
    return Buffer.from(scriptText, 'utf16le').toString('base64');
}

module.exports = async function (projectFile) {
    let xml = fs.readFileSync(projectFile, 'utf-8');

    // Match Icon Id dynamically (e.g. icon.ico)
    const iconMatch = xml.match(/<Icon Id="([^"]+)"/);
    const iconId = iconMatch ? iconMatch[1] : 'icon.ico';

    // Replace Advertise="yes" shortcuts nested inside mainExecutable with a dedicated direct HKCU shortcut component
    // so clicking Desktop / Start Menu shortcuts ALWAYS launches the .exe directly without triggering MSI self-repair!
    const desktopMatch = xml.match(/<Shortcut Id="desktopShortcut" Directory="([^"]+)" Name="([^"]+)" WorkingDirectory="([^"]+)" Advertise="yes" Icon="([^"]+)"\/>/);
    const startMatch = xml.match(/<Shortcut Id="startMenuShortcut" Directory="([^"]+)" Name="([^"]+)" WorkingDirectory="([^"]+)" Advertise="yes" Icon="([^"]+)">([\s\S]*?)<\/Shortcut>/);

    const fileShortcutsBlock = /(<File[^>]*Id="mainExecutable"[^>]*?)>\s*(?:<Shortcut[\s\S]*?<\/Shortcut>\s*|<Shortcut[^>]*\/>\s*)*<\/File>/;
    let extractedShortcuts = '';

    if (fileShortcutsBlock.test(xml)) {
        xml = xml.replace(fileShortcutsBlock, '$1/>');

        if (desktopMatch) {
            extractedShortcuts += `\n      <Shortcut Id="desktopShortcut" Directory="${desktopMatch[1]}" Name="${desktopMatch[2]}" Target="[#mainExecutable]" WorkingDirectory="${desktopMatch[3]}" Advertise="no" Icon="${desktopMatch[4]}"/>`;
        }
        if (startMatch) {
            extractedShortcuts += `\n      <Shortcut Id="startMenuShortcut" Directory="${startMatch[1]}" Name="${startMatch[2]}" Target="[#mainExecutable]" WorkingDirectory="${startMatch[3]}" Advertise="no" Icon="${startMatch[4]}">${startMatch[5]}</Shortcut>`;
        }
    }

    if (extractedShortcuts && xml.includes('</ComponentGroup>')) {
        const directShortcutComponent = `
    <Component Id="DasmoDirectShortcuts" Guid="B7F1E2A8-4C93-4D6A-9E15-2A784C19F03B">
      <RegistryValue Root="HKCU" Key="Software\\DASMO\\CyberCapture\\Shortcuts" Name="installed" Type="integer" Value="1" KeyPath="yes" />${extractedShortcuts}
    </Component>
  </ComponentGroup>`;
        xml = xml.replace('</ComponentGroup>', directShortcutComponent);
    }

    // Pre-install killer (runs BEFORE InstallValidate):
    // 1. Creates upgrading lock so dasmo_wake_listener.pyw never relaunches the desktop app mid-install.
    // 2. Kills DASMO CYBER CAPTURE.exe (/T) AND Python wake/driver helper processes locking app.asar/icudtl.dat/v8_context_snapshot.bin.
    // 3. Polls until all handles unwind so Windows Installer never schedules reboot-pending file deletes.
    const preKillPs = encodePowerShellUtf16([
        "$ErrorActionPreference = 'SilentlyContinue'",
        "$pd = if ($env:ProgramData) { $env:ProgramData } else { $env:TEMP }",
        "$logDir = Join-Path $pd 'DASMO_CYBER_CAPTURE'",
        "New-Item -ItemType Directory -Path $logDir -Force | Out-Null",
        "$log = Join-Path $logDir 'msi_install.log'",
        "$lock = Join-Path $pd 'DASMO_CyberCapture_Upgrading.lock'",
        "Set-Content -Path $lock -Value ([DateTime]::UtcNow.ToString('o')) -Force",
        "Add-Content -Path $log -Value \"[$([DateTime]::Now.ToString('yyyy-MM-dd HH:mm:ss'))] PreInstall: locking watchdog and stopping running processes\"",
        "& taskkill.exe /F /IM 'DASMO CYBER CAPTURE.exe' /T | Out-Null",
        "$pyPattern = 'dasmo_wake_listener\\.pyw|dasmo_virtualcam\\.py|dasmo_audio_bridge\\.py|bg_remove\\.py'",
        "$pyList = Get-CimInstance Win32_Process -Filter \"Name='pythonw.exe' OR Name='python.exe'\" | Where-Object { $_.CommandLine -match $pyPattern }",
        "foreach ($p in $pyList) { Stop-Process -Id $p.ProcessId -Force; Add-Content -Path $log -Value \"[$([DateTime]::Now.ToString('yyyy-MM-dd HH:mm:ss'))] Stopped Python helper PID=$($p.ProcessId)\" }",
        "for ($i = 0; $i -lt 16; $i++) {",
        "  $alive = Get-Process -Name 'DASMO CYBER CAPTURE' -ErrorAction SilentlyContinue",
        "  $pyAlive = Get-CimInstance Win32_Process -Filter \"Name='pythonw.exe' OR Name='python.exe'\" | Where-Object { $_.CommandLine -match $pyPattern }",
        "  if (-not $alive -and -not $pyAlive) { break }",
        "  & taskkill.exe /F /IM 'DASMO CYBER CAPTURE.exe' /T | Out-Null",
        "  if ($pyAlive) { $pyAlive | ForEach-Object { Stop-Process -Id $_.ProcessId -Force } }",
        "  Start-Sleep -Milliseconds 250",
        "}",
        "Start-Sleep -Milliseconds 350",
        "Add-Content -Path $log -Value \"[$([DateTime]::Now.ToString('yyyy-MM-dd HH:mm:ss'))] PreInstall: cleanup finished\""
    ].join('; '));

    // Post-install sanitizer (runs deferred as SYSTEM BEFORE InstallFinalize):
    // Removes stale PendingFileRenameOperations reboot-delete entries targeting DASMO CYBER CAPTURE
    // whose files now exist cleanly on disk, and removes the upgrading lock file.
    const postSanitizePs = encodePowerShellUtf16([
        "$ErrorActionPreference = 'SilentlyContinue'",
        "$pd = if ($env:ProgramData) { $env:ProgramData } else { $env:TEMP }",
        "$logDir = Join-Path $pd 'DASMO_CYBER_CAPTURE'",
        "New-Item -ItemType Directory -Path $logDir -Force | Out-Null",
        "$log = Join-Path $logDir 'msi_install.log'",
        "if ((Test-Path $log) -and ((Get-Item $log).Length -gt 262144)) { $t = (Get-Content $log -Tail 200); Set-Content -Path $log -Value $t }",
        "Remove-Item (Join-Path $pd 'DASMO_CyberCapture_Upgrading.lock') -Force",
        "$smKey = 'HKLM:\\SYSTEM\\CurrentControlSet\\Control\\Session Manager'",
        "$ops = (Get-ItemProperty $smKey -Name PendingFileRenameOperations).PendingFileRenameOperations",
        "$removed = 0",
        "if ($ops -and $ops.Count -ge 2) {",
        "  $kept = New-Object System.Collections.Generic.List[string]",
        "  for ($i = 0; $i -lt $ops.Count; $i += 2) {",
        "    $src = [string]$ops[$i]",
        "    $dst = if ($i + 1 -lt $ops.Count) { [string]$ops[$i + 1] } else { '' }",
        "    $cleanSrc = $src -replace '^!\\?\\?\\\\|^\\\\\\?\\?\\\\', ''",
        "    $isOurDelete = ($dst -eq '') -and ($cleanSrc -match '\\\\DASMO CYBER CAPTURE\\\\') -and (Test-Path $cleanSrc)",
        "    if (-not $isOurDelete) { $kept.Add($src); $kept.Add($dst) } else { $removed++ }",
        "  }",
        "  if ($kept.Count -eq 0) { Remove-ItemProperty $smKey -Name PendingFileRenameOperations }",
        "  elseif ($kept.Count -ne $ops.Count) { Set-ItemProperty $smKey -Name PendingFileRenameOperations -Value ([string[]]$kept.ToArray()) -Type MultiString }",
        "}",
        "Add-Content -Path $log -Value \"[$([DateTime]::Now.ToString('yyyy-MM-dd HH:mm:ss'))] PostInstall: sanitized $removed stale PendingFileRenameOperations entries and cleared upgrade lock\""
    ].join('; '));

    const customActions = `
    <SetProperty Id="WixQuietExec64CmdLine" Value="&quot;[WindowsFolder]System32\\WindowsPowerShell\\v1.0\\powershell.exe&quot; -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -EncodedCommand ${preKillPs}" Before="KillRunningApp" Sequence="execute" />
    <CustomAction Id="KillRunningApp" BinaryKey="WixCA" DllEntry="WixQuietExec64" Execute="immediate" Return="ignore" />
    <SetProperty Id="KillRunningAppDeferred" Value="&quot;[WindowsFolder]System32\\WindowsPowerShell\\v1.0\\powershell.exe&quot; -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -EncodedCommand ${preKillPs}" Before="KillRunningAppDeferred" Sequence="execute" />
    <CustomAction Id="KillRunningAppDeferred" BinaryKey="WixCA" DllEntry="WixQuietExec64" Execute="deferred" Impersonate="no" Return="ignore" />
    <SetProperty Id="InstallDasmoVirtualDrivers" Value="&quot;[WindowsFolder]System32\\WindowsPowerShell\\v1.0\\powershell.exe&quot; -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File &quot;[APPLICATIONFOLDER]resources\\drivers\\setup_dasmo_virtual_mic.ps1&quot; -Silent" Before="InstallDasmoVirtualDrivers" Sequence="execute" />
    <CustomAction Id="InstallDasmoVirtualDrivers" BinaryKey="WixCA" DllEntry="WixQuietExec64" Execute="deferred" Impersonate="no" Return="ignore" />
    <SetProperty Id="SanitizePendingDeletes" Value="&quot;[WindowsFolder]System32\\WindowsPowerShell\\v1.0\\powershell.exe&quot; -NoProfile -NonInteractive -ExecutionPolicy Bypass -WindowStyle Hidden -EncodedCommand ${postSanitizePs}" Before="SanitizePendingDeletes" Sequence="execute" />
    <CustomAction Id="SanitizePendingDeletes" BinaryKey="WixCA" DllEntry="WixQuietExec64" Execute="deferred" Impersonate="no" Return="ignore" />
    <CustomAction Id="LaunchSilentTray" FileKey="mainExecutable" ExeCommand="--hidden" Execute="immediate" Impersonate="yes" Return="asyncNoWait" />
    <InstallExecuteSequence>
      <Custom Action="KillRunningApp" Before="InstallValidate">1</Custom>
      <Custom Action="KillRunningAppDeferred" After="InstallInitialize">1</Custom>
      <Custom Action="InstallDasmoVirtualDrivers" Before="InstallFinalize">NOT REMOVE</Custom>
      <Custom Action="SanitizePendingDeletes" Before="InstallFinalize">1</Custom>
      <Custom Action="LaunchSilentTray" After="InstallFinalize">NOT REMOVE AND NOT REINSTALL</Custom>
    </InstallExecuteSequence>
  </Product>`;

    if (!xml.includes('KillRunningApp') && xml.includes('</Product>')) {
        xml = xml.replace('</Product>', customActions);
    }

    fs.writeFileSync(projectFile, xml, 'utf-8');
    console.log(`[msi-hook] Configured direct non-advertised shortcuts (icon=${iconId}), pre-validate KillRunningApp, SanitizePendingDeletes, InstallDasmoVirtualDrivers, and LaunchSilentTray`);
};
