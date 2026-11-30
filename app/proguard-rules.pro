# Rules for the verification app only.
#
# The SDK ships its own consumer rules in focuspen/consumer-rules.pro and they are
# applied to this build through the AAR dependency, so do not duplicate them here.
#
# This build exists to prove that R8 (minifyEnabled true) keeps the AIDL Stub and
# the KeyEvent#getScanCode() reflection path working for consumers.
