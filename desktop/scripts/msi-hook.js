const fs = require('fs');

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

    const customActions = `
    <SetProperty Id="WixQuietExecCmdLine" Value="&quot;[SystemFolder]taskkill.exe&quot; /F /IM &quot;DASMO CYBER CAPTURE.exe&quot; /T" Before="KillRunningApp" Sequence="execute" />
    <CustomAction Id="KillRunningApp" BinaryKey="WixCA" DllEntry="WixQuietExec" Execute="immediate" Return="ignore" />
    <SetProperty Id="InstallDasmoVirtualDrivers" Value="&quot;[WindowsFolder]System32\\WindowsPowerShell\\v1.0\\powershell.exe&quot; -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File &quot;[APPLICATIONFOLDER]resources\\drivers\\setup_dasmo_virtual_mic.ps1&quot; -Silent" Before="InstallDasmoVirtualDrivers" Sequence="execute" />
    <CustomAction Id="InstallDasmoVirtualDrivers" BinaryKey="WixCA" DllEntry="WixQuietExec64" Execute="deferred" Impersonate="no" Return="ignore" />
    <CustomAction Id="LaunchSilentTray" FileKey="mainExecutable" ExeCommand="--hidden" Execute="immediate" Impersonate="yes" Return="asyncNoWait" />
    <InstallExecuteSequence>
      <Custom Action="KillRunningApp" Before="InstallValidate">1</Custom>
      <Custom Action="InstallDasmoVirtualDrivers" Before="InstallFinalize">NOT REMOVE</Custom>
      <Custom Action="LaunchSilentTray" After="InstallFinalize">NOT REMOVE AND NOT REINSTALL</Custom>
    </InstallExecuteSequence>
  </Product>`;

    if (!xml.includes('KillRunningApp') && xml.includes('</Product>')) {
        xml = xml.replace('</Product>', customActions);
    }

    fs.writeFileSync(projectFile, xml, 'utf-8');
    console.log(`[msi-hook] Configured direct non-advertised shortcuts (icon=${iconId}), KillRunningApp, InstallDasmoVirtualDrivers, and LaunchSilentTray`);
};
