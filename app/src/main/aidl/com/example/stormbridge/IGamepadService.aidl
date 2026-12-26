package com.example.stormbridge;

interface IGamepadService {
    String start() = 0;
    void watchBridge(IBinder bridgeToken) = 1;
    void unwatchBridge(IBinder bridgeToken) = 2;
    String startUsb() = 3;
    void stopUsb() = 4;
    String usbSnapshot() = 5;
    void destroy() = 16777114;
}
