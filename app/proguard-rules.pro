# Keep Media3, OkHttp, Gson, and model classes intact
-keep class com.subdub.player.model.** { *; }
-keepattributes Signature,InnerClasses,EnclosingMethod
-keepattributes *Annotation*
-dontwarn okhttp3.**
-dontwarn okio.**
