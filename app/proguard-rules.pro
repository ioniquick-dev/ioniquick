# Gson reads Hyundai's replies and the app's saved state by field name, so keep
# every data model's fields and constructors. Code is still optimised and shrunk.
-keep class com.bluedeck.data.models.** { *; }
-keep class com.bluedeck.data.api.** { *; }
-keep class com.bluedeck.data.repository.** { <fields>; <init>(...); }
-keep class com.bluedeck.data.auth.** { <fields>; <init>(...); }
-keep class com.ioniqquick.** { <fields>; <init>(...); }
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*
-keepclassmembers,allowobfuscation class * { @com.google.gson.annotations.SerializedName <fields>; }

# Retrofit service interfaces are created by reflection.
-keep,allowobfuscation interface com.bluedeck.data.api.** 
-keepclassmembers interface * { @retrofit2.http.* <methods>; }

# No logging in release builds.
-assumenosideeffects class android.util.Log { public static int d(...); public static int v(...); public static int i(...); }
