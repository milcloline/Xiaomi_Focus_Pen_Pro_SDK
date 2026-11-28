package moe.shizuku.priv.api;

import moe.shizuku.priv.api.IPencilUserServiceCallback;

interface IPencilUserService {
    void bindPencilEngine();
    void setCallback(IPencilUserServiceCallback callback);
}
