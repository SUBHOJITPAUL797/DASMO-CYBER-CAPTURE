const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('dasmoAPI', {
    // Auto-Discovery API
    getDiscoveredDevices: () => ipcRenderer.invoke('discovery:get-devices'),
    scanNetworkNow: () => ipcRenderer.invoke('discovery:scan-now'),
    onDeviceFound: (callback) => {
        const handler = (event, device) => callback(device);
        ipcRenderer.on('discovery:device_found', handler);
        return () => ipcRenderer.removeListener('discovery:device_found', handler);
    },
    onDeviceLost: (callback) => {
        const handler = (event, deviceId) => callback(deviceId);
        ipcRenderer.on('discovery:device_lost', handler);
        return () => ipcRenderer.removeListener('discovery:device_lost', handler);
    },

    // Active Connection
    setActiveDevice: (device) => ipcRenderer.invoke('connection:set-active', device),
    getActiveDevice: () => ipcRenderer.invoke('connection:get-active'),
    onConnectionChanged: (callback) => {
        const handler = (event, device) => callback(device);
        ipcRenderer.on('connection:changed', handler);
        return () => ipcRenderer.removeListener('connection:changed', handler);
    },

    // Virtual Camera Driver Bridge
    checkDriverEnvironment: () => ipcRenderer.invoke('driver:check-env'),
    installDriverDependencies: () => ipcRenderer.invoke('driver:install-deps'),
    installCameraDriver: () => ipcRenderer.invoke('driver:install-cam-driver'),
    configureDeviceNames: () => ipcRenderer.invoke('driver:configure-device-names'),
    installAudioDriver: () => ipcRenderer.invoke('driver:install-audio'),
    uninstallAudioDriver: () => ipcRenderer.invoke('driver:uninstall-audio'),
    startVirtualCamera: (phoneIp) => ipcRenderer.invoke('driver:start-cam', phoneIp),
    stopVirtualCamera: () => ipcRenderer.invoke('driver:stop-cam'),
    setVirtualCamBg: (params) => ipcRenderer.invoke('driver:set-cam-bg', params),
    setVirtualCamFit: (mode) => ipcRenderer.invoke('driver:set-cam-fit', mode),
    freezeVirtualCamera: (imageParam) => ipcRenderer.invoke('driver:freeze-cam', imageParam),
    unfreezeVirtualCamera: () => ipcRenderer.invoke('driver:unfreeze-cam'),
    startAudioBridge: (phoneIp) => ipcRenderer.invoke('driver:start-audio-bridge', phoneIp),
    stopAudioBridge: () => ipcRenderer.invoke('driver:stop-audio-bridge'),
    getDriverStatus: () => ipcRenderer.invoke('driver:get-status'),
    onDriverStatusChange: (callback) => {
        const handler = (event, data) => callback(data);
        ipcRenderer.on('driver:status_change', handler);
        return () => ipcRenderer.removeListener('driver:status_change', handler);
    },
    onAudioStatusChange: (callback) => {
        const handler = (event, data) => callback(data);
        ipcRenderer.on('driver:audio_status_change', handler);
        return () => ipcRenderer.removeListener('driver:audio_status_change', handler);
    },

    // Window Controls
    minimizeWindow: () => ipcRenderer.invoke('window:minimize'),
    maximizeWindow: () => ipcRenderer.invoke('window:maximize'),
    closeWindow: () => ipcRenderer.invoke('window:close'),
    popoutPreview: (streamUrl) => ipcRenderer.invoke('window:popout', streamUrl),

    // System Autostart
    getAutoStart: () => ipcRenderer.invoke('autostart:get'),
    setAutoStart: (enable) => ipcRenderer.invoke('autostart:set', enable),

    // Phone Remote Control
    sendPhoneControl: (action, value) => ipcRenderer.invoke('phone:control', { action, value }),

    // Phone Auto-Wake Notification
    onPhoneWake: (callback) => {
        const handler = (event, data) => callback(data);
        ipcRenderer.on('wake:phone_opened', handler);
        return () => ipcRenderer.removeListener('wake:phone_opened', handler);
    },

    // OTA Updates
    checkForUpdates: () => ipcRenderer.invoke('updater:check'),
    getAppVersion: () => ipcRenderer.invoke('app:get-version'),

    // Studio AI Photo Background Removal & Matting
    removeBackground: (params) => ipcRenderer.invoke('capture:remove-bg', params),
    copyImageToClipboard: (dataUrl) => ipcRenderer.invoke('capture:copy-image', dataUrl),
    saveImageToFile: (params) => ipcRenderer.invoke('capture:save-image', params),

    // Diagnostic Logs
    getLogsInfo: () => ipcRenderer.invoke('logs:get-info'),
    openLogsFolder: () => ipcRenderer.invoke('logs:open-folder'),
    copyDiagnosticLogs: () => ipcRenderer.invoke('logs:copy-diagnostics'),
    logRendererEvent: (level, source, message, details = null) =>
        ipcRenderer.send('logs:renderer-event', { level, source, message, details }),

    // External URLs
    openExternal: (url) => ipcRenderer.invoke('shell:open-external', url)
});

