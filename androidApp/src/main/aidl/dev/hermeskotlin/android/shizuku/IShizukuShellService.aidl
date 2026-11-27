package dev.hermeskotlin.android.shizuku;

interface IShizukuShellService {
    void destroy() = 16777114;
    String exec(in String[] argv, long timeoutMs) = 1;
    byte[] screencap(int displayId) = 2;
    byte[] dumpUiXml(int displayId) = 3;
    boolean setClipboardText(String text) = 4;
    String getClipboardText() = 5;
}
