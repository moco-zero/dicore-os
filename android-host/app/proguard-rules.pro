# ==============================================================================
# DiCore（cc.dicore.caros）R8 / ProGuard 混淆保留规则
# 确保 JNI 跨语言桥接签名、比亚迪硬件反射类及四大组件入口不被裁剪或重命名
# ==============================================================================

# 保留 Rust JNI 唯一绑定门面类及其所有 native 静态方法签名
-keep class cc.dicore.caros.ffi.RustCoreBridge {
    *;
}

# 保留比亚迪 BYDAuto 反射桥接类及测试扩展接口
-keep class cc.dicore.caros.hardware.** {
    *;
}

# 保留桌面双层宿主 Activity 与后台辅助服务
-keep class cc.dicore.caros.MainActivity
-keep class cc.dicore.caros.overlay.GlobalBarService
-keep class cc.dicore.caros.service.CarAccessibilityService
-keep class cc.dicore.caros.service.MediaNotificationService
