# Add project specific ProGuard rules here.
# Preserve Room entities and DAOs
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**

# Preserve ML Kit text recognition classes
-keep class com.google.mlkit.** { *; }
-dontwarn com.google.mlkit.**

# Preserve org.json and security crypto
-dontwarn org.json.**
-keepclassmembers class * {
    @androidx.annotation.Keep <methods>;
}
