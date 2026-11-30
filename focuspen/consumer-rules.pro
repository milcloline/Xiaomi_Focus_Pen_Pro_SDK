# Applied to the consuming app's build through consumerProguardFiles.
#
# Verified by the verification app's R8 build (./gradlew :app:assembleRelease, which sets
# minifyEnabled true): with these rules mapping.txt keeps the names below, while the same
# build with this file emptied renamed FocusPenSdk to c.e0 and IPencilEngineCallback$Stub
# to b.a.
#
# 1) PencilEngine AIDL. The Binder descriptor and the generated Stub are part of
#    the protocol spoken with com.xiaomi.touchservice, so keep them unrenamed.
-keep class com.xiaomi.touchservice.pencilengine.** { *; }

# 2) Public SDK surface. Host code is compiled together with the AAR, so this is
#    not required for shrinking; it keeps the names stable for Java consumers
#    and for apps that look the SDK up reflectively.
-keep public class io.github.milcloline.focuspen.FocusPenSdk {
    public *;
}
-keep public class io.github.milcloline.focuspen.FocusPenSdk$* {
    public *;
}

# No rule is needed for KeyEvent#getScanCode(): the SDK calls it directly (public API
# since API 9) and framework methods in android.jar are never shrunk or renamed.
