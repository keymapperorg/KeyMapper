# The non-native methods are called from Rust by name.
-keep class io.github.sds100.keymapper.keymapengine.KeyMapEngine {
    native <methods>;
    private void onActivateKeyMap(long);
    private void onDeactivateKeyMap(long);
    private boolean areConditionsSatisfied(long);
}

# Protobuf lite reflects on message fields by name.
# See https://github.com/protocolbuffers/protobuf/blob/main/java/lite.md
-keepclassmembers class io.github.sds100.keymapper.keymapengine.proto.** extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
