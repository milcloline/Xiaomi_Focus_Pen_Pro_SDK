package moe.shizuku.priv.api;

interface IPencilUserServiceCallback {
    void onEngineEvent(int code, int a, int b, int c, String data);
    void onEngineStatus(String message);
}
