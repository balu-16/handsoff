-keepattributes Signature,InnerClasses,EnclosingMethod
-keep class com.balarakesh.handsoff.service.** { *; }
-keep class com.balarakesh.handsoff.widget.** { *; }
-dontwarn okio.**
-dontwarn javax.annotation.**
# HandsOff: FileProvider keep removed with the updater.
-keep class rikka.shizuku.** { *; }
-keep interface rikka.shizuku.** { *; }
-keep class * extends android.os.Binder { *; }
-keep class * implements android.os.IInterface { *; }
-keep class com.balarakesh.handsoff.accessibility.IShizukuRebinder** { *; }
-keep class com.balarakesh.handsoff.accessibility.ShizukuRebinderUserService {
    <init>();
    <init>(android.content.Context);
    *;
}
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
