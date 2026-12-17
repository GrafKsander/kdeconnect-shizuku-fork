package org.kde.kdeconnect.plugins.clipboard;

interface IClipboardMonitorCallback {
    void onClipboardTextChanged(String text, boolean isSensitive);
    void onClipboardUriObserved(String uri, String mimeType, String packageName, String openResult, long bytesRead, String errorType, String clipStamp);
}
