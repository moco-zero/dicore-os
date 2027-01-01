//! 对齐原版 `ShellShizukuBridge` 的一键特权自授权与车机本机无线 ADB 开关脚本编排器。

/// DiCore 固定 Android 应用包名。
pub const DICORE_PACKAGE_NAME: &str = "cc.dicore.caros";

/// 生成针对 `cc.dicore.caros` 默认无障碍与媒体通知监听服务的一键自授权幂等 Shell 指令集。
pub fn build_default_dicore_authorize_script() -> String {
    build_one_click_authorize_script(
        DICORE_PACKAGE_NAME,
        "cc.dicore.caros.service.CarAccessibilityService",
        "cc.dicore.caros.service.MediaNotificationService",
    )
}

/// 生成授予录音、定位、存储、悬浮窗、系统设置修改、无障碍服务与通知监听权限的幂等 Shell 脚本。
pub fn build_one_click_authorize_script(
    pkg: &str,
    accessibility_service_cls: &str,
    notification_listener_cls: &str,
) -> String {
    let acc_comp = format!("{pkg}/{accessibility_service_cls}");
    let nl_comp = format!("{pkg}/{notification_listener_cls}");
    format!(
        "pm grant {pkg} android.permission.RECORD_AUDIO 2>/dev/null; \
         pm grant {pkg} android.permission.ACCESS_FINE_LOCATION 2>/dev/null; \
         pm grant {pkg} android.permission.ACCESS_COARSE_LOCATION 2>/dev/null; \
         pm grant {pkg} android.permission.WRITE_EXTERNAL_STORAGE 2>/dev/null; \
         pm grant {pkg} android.permission.READ_EXTERNAL_STORAGE 2>/dev/null; \
         appops set {pkg} SYSTEM_ALERT_WINDOW allow 2>/dev/null; \
         appops set {pkg} WRITE_SETTINGS allow 2>/dev/null; \
         cur_acc=$(settings get secure enabled_accessibility_services); \
         case \"$cur_acc\" in *\"{acc_comp}\"*) ;; *) \
           if [ -z \"$cur_acc\" ] || [ \"$cur_acc\" = \"null\" ]; then \
             settings put secure enabled_accessibility_services \"{acc_comp}\"; \
           else \
             settings put secure enabled_accessibility_services \"$cur_acc:{acc_comp}\"; \
           fi ;; esac; \
         settings put secure accessibility_enabled 1; \
         cmd notification allow_listener \"{nl_comp}\" 2>/dev/null; \
         cur_nl=$(settings get secure enabled_notification_listeners); \
         case \"$cur_nl\" in *\"{nl_comp}\"*) ;; *) \
           if [ -z \"$cur_nl\" ] || [ \"$cur_nl\" = \"null\" ]; then \
             settings put secure enabled_notification_listeners \"{nl_comp}\"; \
           else \
             settings put secure enabled_notification_listeners \"$cur_nl:{nl_comp}\"; \
           fi ;; esac; \
         echo AUTH_DONE"
    )
}

/// 生成开启或关闭车机本机 `5555` 端口无线 ADB 守护进程（STR 自愈 / 特权保活）的 Shell 命令。
pub fn build_toggle_wireless_adb_script(enable: bool) -> &'static str {
    if enable {
        "settings put global adb_enabled 1; setprop service.adb.tcp.port 5555; stop adbd; start adbd; echo ADB_ON"
    } else {
        "setprop service.adb.tcp.port -1; stop adbd; start adbd; echo ADB_OFF"
    }
}

#[cfg(test)]
#[path = "adb_tests.rs"]
mod adb_tests;
