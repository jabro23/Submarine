# JSch resolves transport, signature and key implementations by class name.
-keep,allowoptimization class com.jcraft.jsch.** { *; }
# Optional JSch integrations unused by this client.
-dontwarn com.jcraft.jzlib.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.bouncycastle.openssl.**
-dontwarn org.bouncycastle.pkcs.**
-dontwarn com.sun.jna.**
-dontwarn org.ietf.jgss.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.**
