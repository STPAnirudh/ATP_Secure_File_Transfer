# ATP Secure File Transfer release (R8) rules.
#
# The app itself uses no reflection-based serialization (JSON is built
# by hand with org.json), so only the bundled libraries that are
# reached by name need explicit keeps. AndroidX/Material/coroutines
# ship their own consumer rules.

# Bouncy Castle: registered as a JCA provider and its algorithms
# (X25519, HKDF) are looked up by name at runtime. Keep it whole;
# shrinking it is how "no such algorithm" bugs happen.
-keep class org.bouncycastle.** { *; }
-keep interface org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**

# NanoHTTPD embedded HTTP server: keep the public server API surface
# (it also instantiates handler/session classes reflectively in some
# configurations).
-keep class fi.iki.elonen.** { *; }
-dontwarn fi.iki.elonen.**

# ZXing core + embedded scanner: barcode formats/readers are selected
# by enum/name and the scanner view is inflated from layout XML.
-keep class com.google.zxing.** { *; }
-keep class com.journeyapps.barcodescanner.** { *; }
-dontwarn com.google.zxing.**
-dontwarn com.journeyapps.**

# Kotlin metadata / coroutines service-loader entries.
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes *Annotation*
-dontwarn java.lang.invoke.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
