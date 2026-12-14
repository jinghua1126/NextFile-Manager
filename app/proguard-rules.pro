# Next File - shrink-only rules (1.38.9)
#
# The debug APK used to be built with minifyEnabled false: 13 dex files,
# ~70 MB of bytecode, 36,924 classes and no baseline profile. Opening all of
# that is the fixed cold-start cost behind the flat launch window. Shrinking
# removes unused code (11,527 unused material-icons-extended descriptors);
# obfuscation and optimisation stay off so reflective call sites keep working.
-dontobfuscate
-dontoptimize

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault

# App code: Compose compiler output, Gson models, menu/XML references.
-keep class com.nextfile.manager.** { *; }

# Framework components named by the manifest or by resources.
-keep public class * extends android.app.Application { *; }
-keep public class * extends android.app.Activity { *; }
-keep public class * extends android.app.Service { *; }
-keep public class * extends android.content.BroadcastReceiver { *; }
-keep public class * extends android.content.ContentProvider { *; }
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keepclassmembers class * implements android.os.Parcelable {
    public static final android.os.Parcelable$Creator *;
}
-keepclassmembers class * {
    public <init>(android.content.Context, android.util.AttributeSet);
}

# Gson reflective models and adapters.
-keep class com.google.gson.** { *; }
-keep class * implements com.google.gson.TypeAdapterFactory { *; }
-keep class * implements com.google.gson.JsonSerializer { *; }
-keep class * implements com.google.gson.JsonDeserializer { *; }
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Libraries that resolve classes by name at runtime.
-keep class jcifs.** { *; }
-keep class org.bouncycastle.** { *; }
-keep class coil.** { *; }
-keep class okhttp3.** { *; }
-keep class org.apache.commons.net.** { *; }
-keep class androidx.media3.** { *; }

-keepclassmembers class kotlin.Metadata { *; }
-dontwarn kotlinx.coroutines.**
-dontwarn javax.**
-dontwarn org.conscrypt.**
-dontwarn org.slf4j.**

# Android has no JGSS: jcifs-ng's Kerberos classes reference org.ietf.jgss,
# which is never loaded here (SMB uses NTLM). R8 reports them as missing.
-dontwarn org.ietf.jgss.**
-dontwarn org.ietf.**
-dontwarn sun.**
-dontwarn java.beans.**
