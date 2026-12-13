const fs = require('fs');
const path = require('path');
const { execFileSync } = require('child_process');

function findSignTool() {
    const kitsBase = 'C:\\Program Files (x86)\\Windows Kits\\10\\bin';
    if (fs.existsSync(kitsBase)) {
        const versions = fs.readdirSync(kitsBase)
            .filter(d => /^\d+\./.test(d))
            .sort((a, b) => b.localeCompare(a, undefined, { numeric: true }));
        for (const ver of versions) {
            const candidate = path.join(kitsBase, ver, 'x64', 'signtool.exe');
            if (fs.existsSync(candidate)) return candidate;
        }
        const legacy = path.join(kitsBase, 'x64', 'signtool.exe');
        if (fs.existsSync(legacy)) return legacy;
    }

    const cacheBase = path.join(process.env.LOCALAPPDATA || '', 'electron-builder', 'Cache', 'winCodeSign');
    if (fs.existsSync(cacheBase)) {
        for (const sub of fs.readdirSync(cacheBase)) {
            const candidate = path.join(cacheBase, sub, 'windows-10', 'x64', 'signtool.exe');
            if (fs.existsSync(candidate)) return candidate;
        }
    }

    return null;
}

function signViaPowerShell(targetPath, pfxPath, pfxPassword) {
    const script = [
        '$ErrorActionPreference = "Stop"',
        '$pw = $env:DASMO_TMP_PFX_PW',
        '$cert = New-Object System.Security.Cryptography.X509Certificates.X509Certificate2($env:DASMO_TMP_PFX_FILE, $pw, [System.Security.Cryptography.X509Certificates.X509KeyStorageFlags]::Exportable)',
        'try {',
        '  $res = Set-AuthenticodeSignature -FilePath $env:DASMO_TMP_TARGET -Certificate $cert -HashAlgorithm SHA256 -TimestampServer "http://timestamp.digicert.com"',
        '  if ($res.Status -eq "UnknownError") { throw $res.StatusMessage }',
        '} catch {',
        '  $res = Set-AuthenticodeSignature -FilePath $env:DASMO_TMP_TARGET -Certificate $cert -HashAlgorithm SHA256',
        '}',
        '$sig = Get-AuthenticodeSignature -FilePath $env:DASMO_TMP_TARGET',
        'if (-not $sig.SignerCertificate) { throw "No signature applied" }',
        'Write-Output ("Signed via PowerShell Authenticode: " + $sig.SignerCertificate.Subject + " [" + $sig.Status + "]")'
    ].join('; ');

    execFileSync('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-Command', script], {
        stdio: 'inherit',
        env: {
            ...process.env,
            DASMO_TMP_TARGET: path.resolve(targetPath),
            DASMO_TMP_PFX_FILE: path.resolve(pfxPath),
            DASMO_TMP_PFX_PW: pfxPassword
        }
    });
}

function signFileWithPfx(targetPath, pfxPath, pfxPassword) {
    if (!targetPath || !fs.existsSync(targetPath)) {
        throw new Error(`Sign target not found: ${targetPath}`);
    }
    if (!pfxPath || !fs.existsSync(pfxPath) || !pfxPassword) {
        console.log(`[Sign] Skipping signature for ${path.basename(targetPath)} (no PFX configured).`);
        return false;
    }

    const signtool = findSignTool();
    if (!signtool) {
        signViaPowerShell(targetPath, pfxPath, pfxPassword);
        return true;
    }

    const args = [
        'sign',
        '/f', pfxPath,
        '/p', pfxPassword,
        '/fd', 'SHA256',
        '/tr', 'http://timestamp.digicert.com',
        '/td', 'SHA256',
        targetPath
    ];

    try {
        execFileSync(signtool, args, { stdio: 'inherit' });
    } catch (err) {
        console.warn(`[Sign] Timestamped signtool failed (${err.message}); retrying local SHA256 sign...`);
        execFileSync(signtool, ['sign', '/f', pfxPath, '/p', pfxPassword, '/fd', 'SHA256', targetPath], { stdio: 'inherit' });
    }
    return true;
}

if (require.main === module) {
    const target = process.argv[2];
    const pfx = process.env.DASMO_PFX_PATH || '';
    const pw = process.env.DASMO_PFX_PASSWORD || '';
    if (!target) {
        console.error('Usage: node sign-windows.js <filePath>');
        process.exit(1);
    }
    signFileWithPfx(target, pfx, pw);
}

module.exports = { findSignTool, signFileWithPfx };
