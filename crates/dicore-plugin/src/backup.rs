//! 对齐原版 `PluginManager` 的 `.backups/<id>/<ts>` 最多 8 版本快照轮转与一键回滚引擎。

use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};

use dicore_protocol::DiCoreError;
use serde_json::{json, Value};

use crate::manifest::sanitize_plugin_id;

/// 单个插件保留的最大历史快照份数（超出后按名称升序自动清理最旧快照）。
pub const MAX_BACKUPS_PER_PLUGIN: usize = 8;

/// 原子写入文本文件（先写 `<file>.tmp` + `sync_all`，再原子重命名替换目标文件）。
pub fn write_text_atomic(path: &Path, content: &str) -> Result<(), DiCoreError> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| DiCoreError::IoFailure {
            reason: format!("创建插件目录失败: {e}"),
        })?;
    }
    let tmp_name = format!(
        "{}.tmp",
        path.file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("plugin_file")
    );
    let tmp_path = path.with_file_name(tmp_name);
    let mut f = File::create(&tmp_path).map_err(|e| DiCoreError::IoFailure {
        reason: format!("创建临时文件失败: {e}"),
    })?;
    f.write_all(content.as_bytes())
        .and_then(|()| f.sync_all())
        .map_err(|e| DiCoreError::IoFailure {
            reason: format!("落盘插件文件失败: {e}"),
        })?;
    drop(f);

    if fs::rename(&tmp_path, path).is_err() {
        let _ = fs::remove_file(path);
        fs::rename(&tmp_path, path).map_err(|e| DiCoreError::IoFailure {
            reason: format!("原子替换插件文件失败: {e}"),
        })?;
    }
    Ok(())
}

/// 统计指定插件当前现存的历史备份快照数量。
pub fn count_snapshots(plugins_root: &Path, plugin_id: &str) -> usize {
    let Ok(safe_id) = sanitize_plugin_id(plugin_id) else {
        return 0;
    };
    sorted_snapshot_dirs(&backup_plugin_dir(plugins_root, &safe_id)).len()
}

/// 列出指定插件的所有历史快照（按时间戳降序排列，最新在前）。
pub fn list_snapshots_json(plugins_root: &Path, plugin_id: &str) -> Result<Value, DiCoreError> {
    let safe_id = sanitize_plugin_id(plugin_id)?;
    let mut dirs = sorted_snapshot_dirs(&backup_plugin_dir(plugins_root, &safe_id));
    dirs.reverse();

    let mut items = Vec::with_capacity(dirs.len());
    for (name, dir_path) in dirs {
        let files = list_flat_files(&dir_path);
        items.push(json!({
            "name": name,
            "files": files,
        }));
    }
    Ok(json!({
        "ok": true,
        "id": safe_id,
        "count": items.len(),
        "snapshots": items,
    }))
}

/// 为现有插件目录创建一份快照至 `.backups/<id>/<ts>/`，并自动轮转保留最新 8 份。
pub fn create_backup_snapshot(
    plugins_root: &Path,
    plugin_id: &str,
    now_ms: u64,
    seq: u64,
) -> Result<Option<String>, DiCoreError> {
    let safe_id = sanitize_plugin_id(plugin_id)?;
    let src_dir = plugins_root.join(&safe_id);
    if !src_dir.is_dir() {
        return Ok(None);
    }
    let files = list_flat_files(&src_dir);
    if files.is_empty() {
        return Ok(None);
    }

    let snap_name = format!("{now_ms:016}-{:09}", seq % 1_000_000_000);
    let plugin_bak_root = backup_plugin_dir(plugins_root, &safe_id);
    let snap_dir = plugin_bak_root.join(&snap_name);
    fs::create_dir_all(&snap_dir).map_err(|e| DiCoreError::IoFailure {
        reason: format!("无法创建快照目录，已取消修改: {e}"),
    })?;

    for file_name in &files {
        let from = src_dir.join(file_name);
        let to = snap_dir.join(file_name);
        fs::copy(&from, &to).map_err(|e| DiCoreError::IoFailure {
            reason: format!("无法备份插件文件 '{file_name}'，已取消修改: {e}"),
        })?;
    }

    // 超出 8 份快照上限时，按升序删除最旧快照
    let all_snaps = sorted_snapshot_dirs(&plugin_bak_root);
    if all_snaps.len() > MAX_BACKUPS_PER_PLUGIN {
        let excess = all_snaps.len() - MAX_BACKUPS_PER_PLUGIN;
        for (_, old_dir) in all_snaps.into_iter().take(excess) {
            let _ = fs::remove_dir_all(old_dir);
        }
    }

    Ok(Some(snap_name))
}

/// 将指定插件回滚到最新快照（或指定 `snapshot_name` 快照），并在恢复成功后消费移除该快照目录。
pub fn rollback_snapshot(
    plugins_root: &Path,
    plugin_id: &str,
    snapshot_name: Option<&str>,
) -> Result<Value, DiCoreError> {
    let safe_id = sanitize_plugin_id(plugin_id)?;
    let plugin_bak_root = backup_plugin_dir(plugins_root, &safe_id);
    let all_snaps = sorted_snapshot_dirs(&plugin_bak_root);
    if all_snaps.is_empty() {
        return Err(DiCoreError::Conflict {
            reason: format!("插件 '{safe_id}' 暂无可回滚的历史备份快照"),
        });
    }

    let (chosen_name, chosen_dir) =
        if let Some(req_name) = snapshot_name.filter(|s| !s.trim().is_empty()) {
            let clean_snap = sanitize_plugin_id(req_name)?;
            all_snaps
                .into_iter()
                .find(|(n, _)| n == &clean_snap)
                .ok_or_else(|| DiCoreError::InvalidPayload {
                    reason: format!("未找到指定的备份快照: '{clean_snap}'"),
                })?
        } else {
            all_snaps
                .into_iter()
                .last()
                .ok_or_else(|| DiCoreError::Conflict {
                    reason: "无可用快照".to_string(),
                })?
        };

    let snap_files = list_flat_files(&chosen_dir);
    if snap_files.is_empty() {
        return Err(DiCoreError::IoFailure {
            reason: format!("快照 '{chosen_name}' 为空，拒绝破坏性回滚"),
        });
    }

    let target_dir = plugins_root.join(&safe_id);
    if target_dir.exists() {
        fs::remove_dir_all(&target_dir).map_err(|e| DiCoreError::IoFailure {
            reason: format!("清理待回滚插件目录失败: {e}"),
        })?;
    }
    fs::create_dir_all(&target_dir).map_err(|e| DiCoreError::IoFailure {
        reason: format!("重建回滚插件目录失败: {e}"),
    })?;

    for file_name in &snap_files {
        fs::copy(chosen_dir.join(file_name), target_dir.join(file_name)).map_err(|e| {
            DiCoreError::IoFailure {
                reason: format!("恢复快照文件 '{file_name}' 失败: {e}"),
            }
        })?;
    }

    let _ = fs::remove_dir_all(&chosen_dir);
    let remaining = count_snapshots(plugins_root, &safe_id);
    Ok(json!({
        "ok": true,
        "id": safe_id,
        "restoredSnapshot": chosen_name,
        "remainingBackups": remaining,
    }))
}

/// 枚举单层目录下所有普通文件名（忽略隐藏临时文件 `.tmp` 并按字典序排序）。
pub fn list_flat_files(dir: &Path) -> Vec<String> {
    let Ok(entries) = fs::read_dir(dir) else {
        return Vec::new();
    };
    let mut names: Vec<String> = entries
        .filter_map(Result::ok)
        .filter(|e| e.file_type().map(|ft| ft.is_file()).unwrap_or(false))
        .filter_map(|e| e.file_name().into_string().ok())
        .filter(|n| !n.ends_with(".tmp"))
        .collect();
    names.sort();
    names
}

fn backup_plugin_dir(plugins_root: &Path, safe_id: &str) -> PathBuf {
    plugins_root.join(".backups").join(safe_id)
}

fn sorted_snapshot_dirs(plugin_bak_root: &Path) -> Vec<(String, PathBuf)> {
    let Ok(entries) = fs::read_dir(plugin_bak_root) else {
        return Vec::new();
    };
    let mut dirs: Vec<(String, PathBuf)> = entries
        .filter_map(Result::ok)
        .filter(|e| e.file_type().map(|ft| ft.is_dir()).unwrap_or(false))
        .filter_map(|e| {
            let name = e.file_name().into_string().ok()?;
            if name.starts_with('.') {
                return None;
            }
            Some((name, e.path()))
        })
        .collect();
    dirs.sort_by(|a, b| a.0.cmp(&b.0));
    dirs
}
