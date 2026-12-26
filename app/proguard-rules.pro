# Keep rules for StormBridge

# Shizuku instantiates GamepadUserService by class name in a separate shell process.
-keep class com.example.stormbridge.GamepadUserService {
    public <init>(android.content.Context);
    *;
}

# Keep AIDL Binder interfaces and stubs across UI, :bridge, and Shizuku processes.
-keep interface com.example.stormbridge.IGamepadService** { *; }
-keep class com.example.stormbridge.IGamepadService$** { *; }
-keep interface com.example.stormbridge.IBridgeController** { *; }
-keep class com.example.stormbridge.IBridgeController$** { *; }
-keep interface com.example.stormbridge.IBridgeListener** { *; }
-keep class com.example.stormbridge.IBridgeListener$** { *; }

# Preserve Shizuku runtime classes loaded inside the user-service process.
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
