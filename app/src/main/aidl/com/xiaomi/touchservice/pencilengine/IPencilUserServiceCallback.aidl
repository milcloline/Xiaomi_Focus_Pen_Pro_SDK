// ファイルが置かれているディレクトリと package が食い違っており、
// moe.shizuku.priv.api.IPencilUserServiceCallback の二重定義になっていた。
package com.xiaomi.touchservice.pencilengine;

interface IPencilUserServiceCallback {
    void onEngineEvent(int code, int a, int b, int c, String data);
    void onEngineStatus(String message);
}
