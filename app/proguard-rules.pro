# OkHttp ships consumer ProGuard rules in its AAR/JAR; keep optional Conscrypt/BouncyCastle warnings quiet.
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
