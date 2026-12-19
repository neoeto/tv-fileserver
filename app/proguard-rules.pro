# Keep server models clean (no reflection used in core-server, just standard safety)
-keep class com.tvfileserver.server.** { *; }
-dontwarn com.google.zxing.**
