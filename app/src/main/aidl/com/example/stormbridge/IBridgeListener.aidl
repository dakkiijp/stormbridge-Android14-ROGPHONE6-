package com.example.stormbridge;

oneway interface IBridgeListener {
    void onSnapshot(String shizukuStatus, String usbStatus, long packets, long hz,
        int buttons, float lt, float rt, float lx, float ly, float rx, float ry);
}
