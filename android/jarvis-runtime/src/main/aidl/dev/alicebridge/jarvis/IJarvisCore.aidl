package dev.alicebridge.jarvis;

interface IJarvisCore {
    int startCore(String configJson) = 0;
    void stopCore() = 1;
    String statusJson() = 2;
    boolean setMode(String mode) = 3;
    int boundPort() = 4;
}