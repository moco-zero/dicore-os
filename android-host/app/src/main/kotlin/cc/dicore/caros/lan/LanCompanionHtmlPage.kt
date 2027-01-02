package cc.dicore.caros.lan

/**
 * 手机浏览器扫码局域网一站式快传与桌面配置备份响应式中文 H5 单页视图模板。
 *
 * 功能分区：
 * 1. **快捷推送长文本配置到车机**：手机一键粘贴推送大模型 URL/Key、火山语音 Key、家的地址、公司地址；
 * 2. **一键导出 / 导入恢复桌面备份 JSON**：包含非密钥公开配置 + `kv_store`（主题、方控绑定、联动规则、行程与补能报表）；
 * 3. **手机直传 `.zip` 插件包或 `.apk` 安装包**：支持高德车机共存版 APK 流式直传（`<= 250 MB`）与 `.zip` 插件安全解包（`<= 4 MB`）。
 */
internal object LanCompanionHtmlPage {

    fun renderHtml(sessionPathPrefix: String): String = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1" />
<title>迪核 CarOS · 手机局域网快传与配置备份</title>
<style>
  :root{--bg:#0b1120;--card:#131c2e;--edge:#23314d;--txt:#f1f5f9;--sub:#94a3b8;--acc:#10b981;--danger:#ef4444}
  *{box-sizing:border-box}
  body{margin:0;padding:16px;background:var(--bg);color:var(--txt);font:14px/1.55 -apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft YaHei",sans-serif}
  .wrap{max-width:560px;margin:0 auto}
  h1{font-size:19px;margin:4px 0 4px}
  .lead{font-size:12.5px;color:var(--sub);margin-bottom:14px}
  .card{background:var(--card);border:1px solid var(--edge);border-radius:16px;padding:15px;margin-bottom:14px}
  .card h2{font-size:15.5px;margin:0 0 10px;color:#34d399}
  label{display:block;font-size:12px;color:var(--sub);margin:9px 0 4px}
  input{width:100%;padding:10px 12px;border-radius:10px;border:1px solid var(--edge);background:#0f172a;color:var(--txt);font-size:14px}
  .row{display:flex;gap:10px;margin-top:12px;flex-wrap:wrap}
  button,.btn{flex:1;min-height:42px;padding:9px 14px;border-radius:11px;border:none;font:600 14px sans-serif;cursor:pointer;background:var(--acc);color:#042f2e;text-align:center;text-decoration:none;display:inline-flex;align-items:center;justify-content:center}
  button.sec,.btn.sec{background:#1e293b;color:var(--txt);border:1px solid var(--edge)}
  .status{margin-top:10px;font-size:12.5px;color:#34d399;word-break:break-all;min-height:18px}
  .status.err{color:var(--danger)}
</style>
</head>
<body>
<div class="wrap">
  <h1>迪核 CarOS · 宋PLUS DM-i 手机快传助手</h1>
  <div class="lead">本页面采用 128-bit 一次性局域网会话令牌保护，空闲 10 分钟或关闭车机弹窗后自动失效。</div>

  <div class="card">
    <h2>① 快捷推送 API 密钥与常用地址</h2>
    <label>语言大模型 API 地址（留空不修改）</label>
    <input id="llmBase" type="url" placeholder="https://api.deepseek.com" />
    <label>语言大模型 API 密钥（粘贴免车机手敲，留空不修改）</label>
    <input id="llmKey" type="password" placeholder="sk-..." autocomplete="off" />
    <label>默认模型 ID（可选）</label>
    <input id="llmModel" placeholder="deepseek-flash" />
    <label>火山引擎语音 API 密钥（TTS + ASR，留空不修改）</label>
    <input id="speechKey" type="password" placeholder="粘贴豆包/火山语音密钥" autocomplete="off" />
    <label>家的地址（车机一键回家使用）</label>
    <input id="homeAddr" placeholder="例如：西安市高新区某某小区" />
    <label>公司地址</label>
    <input id="compAddr" placeholder="例如：西安市软件新城" />
    <div class="row"><button type="button" id="btnPush">一键推送到车机并保存</button></div>
    <div class="status" id="stPush"></div>
  </div>

  <div class="card">
    <h2>② 桌面配置与行程报表备份 / 恢复</h2>
    <div class="lead" style="margin-bottom:8px">导出内容含主题外观、方控绑定、座舱联动规则、行程与补能统计报表（自动剥离 API 私钥）。</div>
    <div class="row">
      <a class="btn sec" href="$sessionPathPrefix/api/backup-export" download="dicore-backup.json">下载车机备份 JSON</a>
      <button type="button" id="btnImportPick">上传备份 JSON 恢复</button>
    </div>
    <input id="fileBackup" type="file" accept=".json,application/json" style="display:none" />
    <div class="status" id="stBackup"></div>
  </div>

  <div class="card">
    <h2>③ 手机直传插件 (.zip) 或车机应用 (.apk)</h2>
    <div class="lead" style="margin-bottom:8px">支持直传迪核扩展插件包（≤ 4 MB，默认安全停用）、高德车机共存版 APK，或连好 Shizuku 后直传 <b>standard-launcher</b> 标准桌面版 APK 免拦截一键直升真系统级桌面（≤ 250 MB）。</div>
    <div class="row">
      <button type="button" class="sec" id="btnZip">上传 .zip 插件包</button>
      <button type="button" id="btnApk">上传 .apk 安装包</button>
    </div>
    <div class="row" id="rowPrivilegeInstallApk" style="display:none">
      <button type="button" id="btnPrivilegeInstallApk">⚡ UID 2000 特权免拦截静默安装（绕过桌面类限制）</button>
    </div>
    <div class="row" id="rowRetriggerApk" style="display:none">
      <button type="button" class="sec" id="btnRetriggerApk">📲 在车机端重新唤起安装弹窗</button>
    </div>
    <input id="fileZip" type="file" accept=".zip,application/zip" style="display:none" />
    <input id="fileApk" type="file" accept=".apk,application/vnd.android.package-archive" style="display:none" />
    <div class="status" id="stUpload"></div>
  </div>
</div>
<script>
(function(){
  const base = "$sessionPathPrefix";
  function show(id, msg, isErr) {
    const el = document.getElementById(id);
    el.textContent = msg;
    el.className = isErr ? 'status err' : 'status';
  }
  document.getElementById('btnPush').onclick = async function() {
    show('stPush', '正在推送至车机…', false);
    const body = {
      llmBase: document.getElementById('llmBase').value.trim(),
      llmKey: document.getElementById('llmKey').value.trim(),
      llmModel: document.getElementById('llmModel').value.trim(),
      speechKey: document.getElementById('speechKey').value.trim(),
      homeAddress: document.getElementById('homeAddr').value.trim(),
      companyAddress: document.getElementById('compAddr').value.trim()
    };
    try {
      const r = await fetch(base + '/api/push-config', {
        method: 'POST',
        headers: {'Content-Type': 'application/json'},
        body: JSON.stringify(body)
      });
      const j = await r.json();
      show('stPush', j.ok ? ('✅ ' + (j.message || '车机配置已更新')) : ('❌ ' + (j.error || '推送失败')), !j.ok);
    } catch (e) { show('stPush', '❌ 网络异常：' + e.message, true); }
  };
  const fb = document.getElementById('fileBackup');
  document.getElementById('btnImportPick').onclick = () => fb.click();
  fb.onchange = async () => {
    const f = fb.files && fb.files[0]; if (!f) return;
    show('stBackup', '正在上传恢复备份…', false);
    try {
      const txt = await f.text();
      const r = await fetch(base + '/api/backup-import', {
        method: 'POST', headers: {'Content-Type': 'application/json'}, body: txt
      });
      const j = await r.json();
      show('stBackup', j.ok ? ('✅ 已恢复 ' + j.importedKvCount + ' 项桌面数据') : ('❌ ' + (j.error || '恢复失败')), !j.ok);
    } catch (e) { show('stBackup', '❌ 备份文件无效：' + e.message, true); }
    fb.value = '';
  };
  function bindBinaryUpload(btnId, inputId, apiPath, maxMb) {
    const inp = document.getElementById(inputId);
    document.getElementById(btnId).onclick = () => inp.click();
    inp.onchange = async () => {
      const f = inp.files && inp.files[0]; if (!f) return;
      if (f.size > maxMb * 1024 * 1024) {
        show('stUpload', '❌ 文件体积超出 ' + maxMb + ' MB 上限', true);
        inp.value = ''; return;
      }
      show('stUpload', '正在流式上传 ' + f.name + ' (' + (f.size / 1048576).toFixed(2) + ' MB)…', false);
      try {
        const r = await fetch(base + apiPath, {
          method: 'POST',
          headers: {'Content-Type': 'application/octet-stream', 'X-File-Name': encodeURIComponent(f.name)},
          body: f
        });
        const j = await r.json();
        if (j.ok && apiPath === '/api/upload-apk') {
          document.getElementById('rowRetriggerApk').style.display = 'flex';
          document.getElementById('rowPrivilegeInstallApk').style.display = j.uid2000Ready ? 'flex' : 'none';
        }
        show('stUpload', j.ok ? ('✅ ' + (j.message || '上传成功')) : ('❌ ' + (j.error || '上传失败')), !j.ok);
      } catch (e) { show('stUpload', '❌ 传输中断：' + e.message, true); }
      inp.value = '';
    };
  }
  bindBinaryUpload('btnZip', 'fileZip', '/api/upload-plugin', 4);
  bindBinaryUpload('btnApk', 'fileApk', '/api/upload-apk', 250);
  document.getElementById('btnPrivilegeInstallApk').onclick = async function() {
    const btn = document.getElementById('btnPrivilegeInstallApk');
    btn.disabled = true;
    show('stUpload', '⚡ 正在通过车机 Shizuku / ADB (UID 2000) 执行免拦截静默安装，请稍候…', false);
    try {
      const r = await fetch(base + '/api/install-apk-privileged', { method: 'POST' });
      const j = await r.json();
      show('stUpload', j.ok ? ('✅ ' + (j.message || '免拦截静默安装完成')) : ('❌ ' + (j.error || '特权安装失败，请在车机屏幕使用普通安装器')), !j.ok);
    } catch (e) { show('stUpload', '❌ 网络异常（若正在覆盖升级迪核桌面属正常重启现象）：' + e.message, true); }
    btn.disabled = false;
  };
  document.getElementById('btnRetriggerApk').onclick = async function() {
    show('stUpload', '正在通知车机重新弹出安装确认…', false);
    try {
      const r = await fetch(base + '/api/retrigger-apk', { method: 'POST' });
      const j = await r.json();
      show('stUpload', j.ok ? ('✅ ' + (j.message || '已通知车机')) : ('❌ ' + (j.error || '重唤失败')), !j.ok);
    } catch (e) { show('stUpload', '❌ 网络异常：' + e.message, true); }
  };
})();
</script>
</body>
</html>"""
}
