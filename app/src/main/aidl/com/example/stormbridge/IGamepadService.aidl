package com.example.stormbridge;

interface IGamepadService {
    String start() = 0;
    oneway void sendReport(in byte[] report) = 1;
    void watchBridge(IBinder bridgeToken, String componentName) = 2;
    void unwatchBridge(IBinder bridgeToken) = 3;
    String startUsb() = 4;
    void stopUsb() = 5;
    String usbSnapshot() = 6;
    void destroy() = 16777114;
}
