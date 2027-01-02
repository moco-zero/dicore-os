//! 对齐原版 `ShellShizukuBridge` 的一键特权自授权与车机本机无线 ADB 开关脚本编排器。

/// DiCore 固定 Android 应用包名。
pub const DICORE_PACKAGE_NAME: &str = "cc.dicore.caros";

/// 生成针对 `cc.dicore.caros` 默认常规权限与媒体通知监听服务的一键自授权幂等 Shell 指令集。
///
/// 安全红线：连接 Shizuku 或本机无线 ADB 时，**严禁静默修改 `enabled_accessibility_services` / `accessibility_enabled` 强开无障碍服务**，
/// 亦严禁执行 `set-home-activity` / `add-role-holder` 静默篡改锁定系统默认桌面。
pub fn build_default_dicore_authorize_script() -> String {
    build_one_click_authorize_script(
        DICORE_PACKAGE_NAME,
        "cc.dicore.caros.service.CarAccessibilityService",
        "cc.dicore.caros.service.MediaNotificationService",
    )
}

/// 生成授予录音、定位、存储、悬浮窗、系统设置修改、媒体通知监听与后台保活白名单的幂等 Shell 脚本（严禁静默强开无障碍或锁定默认桌面）。
pub fn build_one_click_authorize_script(
    pkg: &str,
    _accessibility_service_cls: &str,
    notification_listener_cls: &str,
) -> String {
    let nl_comp = format!("{pkg}/{notification_listener_cls}");
    format!(
        "rc=0; \
         pm grant {pkg} android.permission.RECORD_AUDIO || rc=$?; \
         pm grant {pkg} android.permission.ACCESS_FINE_LOCATION || rc=$?; \
         pm grant {pkg} android.permission.ACCESS_COARSE_LOCATION || rc=$?; \
         pm grant {pkg} android.permission.WRITE_EXTERNAL_STORAGE || rc=$?; \
         pm grant {pkg} android.permission.READ_EXTERNAL_STORAGE || rc=$?; \
         appops set {pkg} SYSTEM_ALERT_WINDOW allow || rc=$?; \
         appops set {pkg} WRITE_SETTINGS allow || rc=$?; \
         cmd notification allow_listener \"{nl_comp}\" 2>/dev/null || true; \
         cur_nl=$(settings get secure enabled_notification_listeners) || rc=$?; \
         case \"$cur_nl\" in *\"{nl_comp}\"*) ;; *) \
           if [ -z \"$cur_nl\" ] || [ \"$cur_nl\" = \"null\" ]; then \
             settings put secure enabled_notification_listeners \"{nl_comp}\" || rc=$?; \
           else \
             settings put secure enabled_notification_listeners \"$cur_nl:{nl_comp}\" || rc=$?; \
           fi ;; esac; \
         cmd deviceidle whitelist +{pkg} >/dev/null 2>&1 || true; \
         appops set {pkg} RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true; \
         appops set {pkg} RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true; \
         if [ \"$rc\" -eq 0 ]; then echo AUTH_DONE; else echo \"AUTH_FAILED:$rc\" >&2; exit \"$rc\"; fi"
    )
}

/// 生成开启或关闭车机本机 `5555` 端口无线 ADB 守护进程（STR 自愈 / 特权保活）的 Shell 命令。
///
/// 严格透传 `settings` / `setprop` 真实退出码，仅在配置写入成功后再后台异步重启 `adbd` 并输出状态标记。
pub fn build_toggle_wireless_adb_script(enable: bool) -> &'static str {
    if enable {
        "rc=0; settings put global adb_enabled 1 || rc=$?; setprop service.adb.tcp.port 5555 || rc=$?; \
         if [ \"$rc\" -eq 0 ]; then (stop adbd; start adbd) >/dev/null 2>&1 & echo ADB_ON; \
         else echo \"ADB_TOGGLE_FAILED:$rc\" >&2; exit \"$rc\"; fi"
    } else {
        "rc=0; setprop service.adb.tcp.port -1 || rc=$?; \
         if [ \"$rc\" -eq 0 ]; then (stop adbd; start adbd) >/dev/null 2>&1 & echo ADB_OFF; \
         else echo \"ADB_TOGGLE_FAILED:$rc\" >&2; exit \"$rc\"; fi"
    }
}

#[cfg(test)]
#[path = "adb_tests.rs"]
mod adb_tests;
