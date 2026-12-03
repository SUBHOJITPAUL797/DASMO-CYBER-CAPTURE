const fs = require('fs');

module.exports = async function (projectFile) {
    let xml = fs.readFileSync(projectFile, 'utf-8');

    const customActions = `
    <Property Id="WixQuietExecCmdLine" Value="&quot;taskkill.exe&quot; /F /IM &quot;DASMO CYBER CAPTURE.exe&quot; /T" />
    <CustomAction Id="KillRunningApp" BinaryKey="WixCA" DllEntry="WixQuietExec" Execute="immediate" Return="ignore" />
    <CustomAction Id="LaunchSilentTray" FileKey="mainExecutable" ExeCommand="--hidden" Execute="immediate" Impersonate="yes" Return="asyncNoWait" />
    <InstallExecuteSequence>
      <Custom Action="KillRunningApp" Before="InstallValidate">1</Custom>
      <Custom Action="LaunchSilentTray" After="InstallFinalize">NOT REMOVE</Custom>
    </InstallExecuteSequence>
  </Product>`;

    if (!xml.includes('KillRunningApp') && xml.includes('</Product>')) {
        xml = xml.replace('</Product>', customActions);
        fs.writeFileSync(projectFile, xml, 'utf-8');
        console.log('[msi-hook] Injected silent KillRunningApp + LaunchSilentTray into project.wxs');
    }
};
