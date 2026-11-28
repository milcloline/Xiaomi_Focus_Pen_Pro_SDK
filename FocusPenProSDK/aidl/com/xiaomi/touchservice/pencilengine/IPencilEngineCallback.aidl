// 実機 dex 解析で確定した実装（TouchService.apk 内の同名インターフェースと一致）。
// package 名 + ファイル名 = Binder descriptor
//   "com.xiaomi.touchservice.pencilengine.IPencilEngineCallback"
// がサーバ側と一致するため、この生成 Stub をそのままコールバックとして使える。
package com.xiaomi.touchservice.pencilengine;

interface IPencilEngineCallback {
    /**
     * type=0 は ColorPick 専用（(0, colorSpace, ARGB color)）。
     * IMU / ジェスチャは callback には流れない（KeyEvent 経路 → SDK_SPEC.md §6）。
     */
    void onChange(int type, int a, int b);
}
