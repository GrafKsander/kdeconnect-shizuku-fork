package org.kde.kdeconnect.plugins.clipboard;

import android.os.ParcelFileDescriptor;

import org.kde.kdeconnect.plugins.clipboard.IClipboardMonitorCallback;

interface IClipboardMonitorService {
    void start(IClipboardMonitorCallback callback) = 1;
    void stop() = 2;
    void destroy() = 16777114;
    String copyClipboardImageToFile(in ParcelFileDescriptor destination, String expectedClipStamp) = 3;
}
