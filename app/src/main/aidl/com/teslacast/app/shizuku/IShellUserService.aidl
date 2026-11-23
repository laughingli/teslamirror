package com.teslacast.app.shizuku;

interface IShellUserService {
    boolean launchAppOnDisplay(int displayId, String packageName) = 1;
    void injectTouch(int displayId, float x, float y, int action) = 2;
    void injectKey(int keyCode) = 3;
    String execCommand(String cmd) = 4;
    void destroy() = 16777114;
}
