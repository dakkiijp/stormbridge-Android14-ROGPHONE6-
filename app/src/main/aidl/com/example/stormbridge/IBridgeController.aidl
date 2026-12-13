package com.example.stormbridge;

import com.example.stormbridge.IBridgeListener;

interface IBridgeController {
    void addListener(IBridgeListener listener);
    void removeListener(IBridgeListener listener);
    void connectShizuku();
    void connectUsb();
    void stopReadingByUser();
}
