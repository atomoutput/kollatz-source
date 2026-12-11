# kotlinx.serialization — keep serializable classes and their serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Application serializable data classes
-keep,includedescriptorclasses class com.atomoutput.kollatz.data.**$$serializer { *; }
-keepclassmembers class com.atomoutput.kollatz.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.atomoutput.kollatz.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep enum entries for serialization
-keepclassmembers enum com.atomoutput.kollatz.data.** {
    **[] values();
    public *;
}

# kotlinx.serialization runtime — prevent R8 full mode from stripping internals
-keep class kotlinx.serialization.** { *; }
-keepclassmembers @kotlinx.serialization.Serializable class * {
    static ** INSTANCE;
    <init>(...);
}
