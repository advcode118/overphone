package dev.droidkit.pocketharness.shizuku;

interface IShizukuShellService {
    void destroy() = 16777114;

    String execCommand(String command) = 1;
    int tap(int x, int y, int displayId) = 2;
    int longPress(int x, int y, long durationMs, int displayId) = 3;
    int swipe(int x1, int y1, int x2, int y2, long durationMs, int displayId) = 4;
    int typeText(String text, int displayId) = 5;
    int pressKey(String keyCodeOrName, int displayId) = 6;
    int openApp(String packageName, int displayId, String activityName) = 7;
    String listPackages(boolean includeSystem) = 8;
    String getSetting(String namespace, String key) = 9;
    int setSetting(String namespace, String key, String value) = 10;
    byte[] screencap(int displayId) = 11;
    String getTopPackage(int displayId) = 12;
    int createGhostDisplay(String name, int width, int height, int dpi) = 13;
    int destroyGhostDisplay(int displayId) = 14;
    byte[] captureGhostDisplay(int displayId) = 15;
}
