package com.example.stormbridge;

interface IGamepadService {
    String start() = 0;
    oneway void sendReport(in byte[] report) = 1;
    void destroy() = 16777114;
}
