# These rules are applied to the consuming app's build (consumerProguardFiles).
#
# PencilEngine AIDL: the Binder descriptor and Stub signatures are part of the
# protocol spoken with com.xiaomi.touchservice, so they must not be renamed.
-keep class com.xiaomi.touchservice.pencilengine.** { *; }

# Public SDK surface (Listener, Gesture, StylusKey, ...). Host apps are
# compiled together with the SDK, but keeping the names also keeps Java
# callers and any reflective use working.
-keep class io.github.milcloline.focuspen.FocusPenSdk { *; }
-keep class io.github.milcloline.focuspen.FocusPenSdk$* { *; }

# FocusPenSdk reads KeyEvent#getScanCode() (hidden API) through reflection.
# The framework class itself is not obfuscated, but keep the member explicit
# so shrinking tools do not warn or strip the accessor on older toolchains.
-keepclassmembers class android.view.KeyEvent {
    int getScanCode();
}
