# JSch finds its algorithms and authentication methods by class name. These are the ones
# JschGitSshConnector offers; nothing else of JSch is needed by name.
# Some of them are package-private, so the code that makes them has to stay in its package:
# moved or inlined elsewhere, every handshake ends in an IllegalAccessException.
-keep,allowshrinking class com.jcraft.jsch.** { *; }
-keep class com.jcraft.jsch.DHEC256, com.jcraft.jsch.DHEC384, com.jcraft.jsch.DHEC521 { <init>(); }
-keep class com.jcraft.jsch.DHG14256, com.jcraft.jsch.DHG16, com.jcraft.jsch.DHGEX256 { <init>(); }
-keep class com.jcraft.jsch.DH25519MLKEM768, com.jcraft.jsch.DH25519SNTRUP761 { <init>(); }
-keep class com.jcraft.jsch.bc.MLKEM768, com.jcraft.jsch.bc.SNTRUP761, com.jcraft.jsch.bc.XDH { <init>(); }
-keep class com.jcraft.jsch.UserAuthNone, com.jcraft.jsch.UserAuthPublicKey { <init>(); }
-keep class com.jcraft.jsch.CipherNone { <init>(); }
-keep class com.jcraft.jsch.jce.DH, com.jcraft.jsch.jce.ECDHN, com.jcraft.jsch.jce.Random { <init>(); }
-keep class com.jcraft.jsch.jce.SHA256, com.jcraft.jsch.jce.SHA384, com.jcraft.jsch.jce.SHA512 { <init>(); }
-keep class com.jcraft.jsch.jce.SignatureECDSA* { <init>(); }
-keep class com.jcraft.jsch.jce.SignatureRSASHA256, com.jcraft.jsch.jce.SignatureRSASHA512 { <init>(); }
-keep class com.jcraft.jsch.jce.AES*CTR, com.jcraft.jsch.jce.AES*GCM { <init>(); }
-keep class com.jcraft.jsch.jce.HMACSHA256, com.jcraft.jsch.jce.HMACSHA512 { <init>(); }
-keep class com.jcraft.jsch.jce.HMACSHA256ETM, com.jcraft.jsch.jce.HMACSHA512ETM { <init>(); }

# Optional libraries that are deliberately not there.
-dontwarn com.sun.jna.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.ietf.jgss.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.slf4j.**
