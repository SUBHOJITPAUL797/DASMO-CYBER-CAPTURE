const path = require('path');
const fs = require('fs');
const { signFileWithPfx } = require('./sign-windows');

module.exports = async function afterPack(context) {
    if (context.electronPlatformName !== 'win32') return;
    const pfx = process.env.DASMO_PFX_PATH || '';
    const pw = process.env.DASMO_PFX_PASSWORD || '';
    if (!pfx || !pw) return;

    const appExe = path.join(context.appOutDir, `${context.packager.appInfo.productFilename}.exe`);
    if (fs.existsSync(appExe)) {
        console.log(`[afterPack] Signing Windows executable: ${appExe}`);
        signFileWithPfx(appExe, pfx, pw);
    }
};
