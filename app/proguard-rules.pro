# 协议栈里有反射与 JNI 入口，整包保留，R8 只裁掉没用到的第三方代码。
-keep class com.shilapi.xcertplay.** { *; }
-keep class org.concentus.** { *; }
-keep class org.bouncycastle.jcajce.provider.** { *; }
-keep class org.bouncycastle.jce.provider.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.jmdns.**
-dontwarn org.slf4j.**
-keep class javax.jmdns.** { *; }
# 跑跑通过 AIDL 风格的 Binder 接口调用分区服务
-keep class com.paopao.play.bridge.** { *; }
