# Called from Rust over JNI by name, so R8 cannot see the uses.
-keep class com.rustshell.client.Native { *; }
-keep interface com.rustshell.client.NativeCallback { *; }
-keepclassmembers class * implements com.rustshell.client.NativeCallback {
    public void on*(...);
}
