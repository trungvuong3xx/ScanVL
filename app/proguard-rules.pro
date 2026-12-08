# Giữ tên class & các hàm native JNI của lõi C++ NDK NEON
-keep class com.scanvl.app.nativecore.ScanVlNative {
    native <methods>;
}
# App dùng org.json thủ công nên không cần Gson/reflection rules.
# Compose / Coil / Reorderable đã kèm consumer rules.
