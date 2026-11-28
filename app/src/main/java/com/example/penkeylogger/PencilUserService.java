package com.example.penkeylogger;

import android.content.*;
import android.os.*;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import moe.shizuku.priv.api.IPencilUserService;
import moe.shizuku.priv.api.IPencilUserServiceCallback;

public class PencilUserService extends IPencilUserService.Stub {
    private static final String TAG = "PenShizuku";

    private IPencilUserServiceCallback appCallback;  // アプリへの転送先
    private ServiceConnection engineConn;

    /**
     * 他プロセスへ渡す Binder は側で強く参照しておかないと GC で finalize され、
     * コールバックが途絶える。probeEngine が生成したものを回収しておく。
     */
    private final List<EngineCallback> callbacks = new ArrayList<>();

    @Override
    public void setCallback(IPencilUserServiceCallback callback) {
        this.appCallback = callback;
        Log.d(TAG, "Callback registered");
    }

    /** アプリへステータスを送る */
    private void notifyStatus(String msg) {
        Log.d(TAG, msg);
        if (appCallback != null) {
            try { appCallback.onEngineStatus(msg); } catch (Exception e) {}
        }
    }

    /** アプリへイベントを送る */
    private void notifyEvent(int code, int a, int b, int c, String data) {
        Log.d(TAG, "🔔 code=" + code + " [" + a + "," + b + "," + c + "] " + data);
        if (appCallback != null) {
            try { appCallback.onEngineEvent(code, a, b, c, data); } catch (Exception e) {}
        }
    }

    /** hidden API は公開 SDK に無いので、必ずリフレクションで呼ぶ */
    private Object invokeHidden(String name, Object receiver, Class<?>... params) {
        try {
            Class<?> cls = receiver != null
                    ? receiver.getClass()
                    : Class.forName("android.app.ActivityThread");
            Method m = cls.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m.invoke(receiver);
        } catch (Throwable t) {
            notifyStatus("⚠ ActivityThread." + name + "() 失敗: " + t);
            return null;
        }
    }

    /**
     * ActivityThread#getSystemContext()
     * Application が生成されていない UserService プロセスでも取得できる。
     * （currentApplication() は null のままなので、それだけだと詰む）
     */
    private Context systemContext() {
        Object at = invokeHidden("currentActivityThread", null);
        if (at == null) {
            notifyStatus("⚠ currentActivityThread() が null");
            return null;
        }
        Object ctx = invokeHidden("getSystemContext", at);
        return ctx instanceof Context ? (Context) ctx : null;
    }

    /** ActivityThread#currentApplication()（Application があるプロセスのみ） */
    private Context applicationContext() {
        Object app = invokeHidden("currentApplication", null);
        return app instanceof Context ? (Context) app : null;
    }

    /**
     * バインドに使う Context を作る。
     *
     * UserService は shell の権限で起動されたプロセスだが、ActivityThread に
     * 紐づく Context の package 名は「android」か「com.example.penkeylogger」の
     * ままで、UID(shell) と package が不一致になり AMS に拒否されやすい。
     * そこで自分と同じ UID の「com.android.shell」の Context を作って
     * callingPackage と UID を一致させる（ユーザー提供の方式）。
     *
     * 失敗時のフォールバック:
     *   2) systemContext（package = "android"）
     *   3) currentApplication()
     */
    private Context createBindContext() {
        Context sysCtx = systemContext();
        if (sysCtx != null) {
            try {
                return sysCtx.createPackageContext("com.android.shell",
                        Context.CONTEXT_IGNORE_SECURITY);
            } catch (Throwable t) {
                // package visibility(Android 11+) で NameNotFoundException になりやすい
                notifyStatus("⚠ com.android.shell の Context 取得失敗: " + t);
            }
        }
        if (sysCtx != null) {
            notifyStatus("⚠ system Context(package=" + sysCtx.getPackageName()
                    + ") にフォールバック");
            return sysCtx;
        }
        Context app = applicationContext();
        if (app != null) {
            notifyStatus("⚠ currentApplication(package=" + app.getPackageName()
                    + ") にフォールバック");
            return app;
        }
        notifyStatus("❌ Context を 1 つも取得できませんでした");
        return null;
    }

    @Override
    public void bindPencilEngine() {
        notifyStatus("bindPencilEngine called (shell UID)");

        if (engineConn != null) {
            notifyStatus("⚠ 既に PencilEngine をバインド済み");
            return;
        }

        Context context = createBindContext();
        if (context == null) {
            return; // createBindContext() 側で原因を通知済み
        }
        notifyStatus("bind context: package=" + context.getPackageName()
                + " uid=" + android.os.Process.myUid());

        Intent intent = new Intent("touchservice.intent.bind");
        // action 指定だと exported=false の .TouchService に解決されて拒否される。
        // 明示 Component で exported=true・permission なしの本体を指す。
        intent.setComponent(new ComponentName("com.xiaomi.touchservice",
            "com.xiaomi.touchservice.pencilengine.PencilEngineManagerService"));

        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                notifyStatus("✅ PencilEngine BOUND via Shizuku!");
                probeEngine(service);
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                engineConn = null;
                notifyStatus("❌ PencilEngine disconnected");
            }
        };
        engineConn = conn;

        try {
            boolean ok = context.bindService(intent, conn, Context.BIND_AUTO_CREATE);
            notifyStatus("bindService → " + ok);
            if (!ok) engineConn = null;
        } catch (Exception e) {
            engineConn = null;
            notifyStatus("❌ Bind failed: " + e.getMessage());
        }
    }

    private void probeEngine(IBinder binder) {
        for (int txn = 1; txn <= 10; txn++) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(
                    "com.xiaomi.touchservice.pencilengine.IPencilEngine");
                data.writeString("com.example.penkeylogger");
                EngineCallback cb = new EngineCallback();
                callbacks.add(cb);   // 参照を保持しないと GC でコールバックが切れる
                data.writeStrongBinder(cb);

                boolean ok = binder.transact(txn, data, reply, 0);
                reply.readException();
                notifyStatus("txn#" + txn + " → ok=" + ok);
            } catch (Exception e) {
                notifyStatus("txn#" + txn + " ✗ " + e.getMessage());
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
        notifyStatus("--- probe done ---");
    }

    /** ペンエンジンからのイベント → アプリへ転送 */
    private class EngineCallback extends android.os.Binder {
        @Override
        protected boolean onTransact(int code, Parcel data,
                                     Parcel reply, int flags) {
            try {
                data.enforceInterface(
                    "com.xiaomi.touchservice.pencilengine.IPencilEngineCallback");
                int a = data.readInt();
                int b = data.readInt();
                int c = data.readInt();
                String s = data.readString();
                notifyEvent(code, a, b, c, s);
            } catch (Exception e) {
                notifyEvent(code, -1, -1, -1, "raw");
            }
            return true;
        }
    }
}
