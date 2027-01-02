# ==============================================================================
# DiCore（迪核 CarOS / cc.dicore.caros）R8 / ProGuard 混淆保留规则
# 确保 JNI 跨语言桥接签名、WebView @JavascriptInterface 方法、比亚迪硬件反射及四大组件不被裁剪或重命名
# ==============================================================================

# 保留 JavascriptInterface 注解属性及所有标记了 @JavascriptInterface 的桥接方法名（CarOSNative / Studio）
-keepattributes JavascriptInterface,*Annotation*
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
-keep class cc.dicore.caros.bridge.** {
    *;
}
-keep class cc.dicore.caros.ui.StudioWindow$StudioBridge {
    *;
}

# 保留本机 ADB AndroidKeyStore RSA 挑战签名桥接接口与实现（由 Rust JNI 反射调用 signDigestInfo / getEnrollPublicKey）
-keep class cc.dicore.caros.adb.** {
    *;
}

# 保留 Rust JNI 唯一绑定门面类及其所有 native 静态方法签名
-keep class cc.dicore.caros.ffi.RustCoreBridge {
    *;
}

# 保留比亚迪 BYDAuto 反射桥接类及测试扩展接口
-keep class cc.dicore.caros.hardware.** {
    *;
}

# 保留主动在线升级（OTA）协调器与公共 APK 安装核验器
-keep class cc.dicore.caros.ota.** {
    *;
}

# 显式保留全部 Android 四大组件派生类的 public 无参构造器（防止 R8 fullMode 裁剪 <init>()V 导致 InstantiationException）
-keep public class * extends android.app.Activity { public <init>(); }
-keep public class * extends android.app.Service { public <init>(); }
-keep public class * extends android.content.BroadcastReceiver { public <init>(); }
-keep public class * extends android.content.ContentProvider { public <init>(); }

# 保留桌面双层宿主 Activity、ADB 仿真广播接收器、快传安全安装源与后台辅助服务及其 public 无参构造器
-keep class cc.dicore.caros.MainActivity { public <init>(); }
-keep class cc.dicore.caros.debug.SimDebugReceiver { public <init>(); }
-keep class cc.dicore.caros.lan.ApkInstallFileProvider { public <init>(); }
-keep class cc.dicore.caros.service.BootReceiver { public <init>(); }
-keep class cc.dicore.caros.overlay.GlobalBarService { public <init>(); }
-keep class cc.dicore.caros.service.CarAccessibilityService { public <init>(); }
-keep class cc.dicore.caros.service.MediaNotificationService { public <init>(); }

# 保留 Shizuku 13.x Binder 客户端 Provider 与 IShizukuService / IRemoteProcess AIDL 跨进程接口
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**
