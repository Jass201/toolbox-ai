# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class com.toolboxai.app.** {
    *** Companion;
}
-keepclasseswithmembers class com.toolboxai.app.** {
    kotlinx.serialization.KSerializer serializer(...);
}
# PdfBox-Android
-keep class com.tom_roush.pdfbox.** { *; }
-dontwarn com.gemalto.jp2.**
-dontwarn org.bouncycastle.**
# apksig
-dontwarn javax.annotation.**
