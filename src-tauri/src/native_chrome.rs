use crate::storage::AccountKey;
use serde::Serialize;
#[cfg(windows)]
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Mutex;

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NativeChromeRuntimeInfo {
  pub available: bool,
  pub browser_name: String,
  pub active_key: Option<AccountKey>,
  pub active_running: bool,
  pub active_detached: bool,
  pub active_error: Option<String>,
  pub running_keys: Vec<AccountKey>,
}

#[derive(Debug, Clone, Copy)]
pub struct DockRect {
  pub x: i32,
  pub y: i32,
  pub width: i32,
  pub height: i32,
}

#[cfg(windows)]
#[derive(Debug, Clone)]
struct HostedChromeEntry {
  #[allow(dead_code)]
  pid: u32,
  hwnd: isize,
  owner_hwnd: isize,
  detached: bool,
  proxy_signature: String,
  last_applied_rect: Option<(i32, i32, i32, i32, bool)>,
}

#[derive(Default)]
pub struct NativeChromeManager {
  #[cfg(windows)]
  state: Mutex<NativeChromeInner>,
  #[cfg(not(windows))]
  _unused: Mutex<()>,
}

#[cfg(windows)]
#[derive(Default)]
struct NativeChromeInner {
  entries: HashMap<AccountKey, HostedChromeEntry>,
  active_key: Option<AccountKey>,
  last_error: Option<(AccountKey, String)>,
}

impl NativeChromeManager {
  pub fn new() -> Self {
    Self::default()
  }

  #[cfg(windows)]
  pub fn detect_browser() -> Option<(PathBuf, &'static str)> {
    let mut candidates: Vec<(PathBuf, &'static str)> = vec![
      (
        PathBuf::from(r"C:\Program Files\Google\Chrome\Application\chrome.exe"),
        "Chrome",
      ),
      (
        PathBuf::from(r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe"),
        "Chrome",
      ),
    ];
    if let Ok(local_app_data) = std::env::var("LOCALAPPDATA") {
      candidates.push((
        PathBuf::from(&local_app_data)
          .join("Google")
          .join("Chrome")
          .join("Application")
          .join("chrome.exe"),
        "Chrome",
      ));
      candidates.push((
        PathBuf::from(&local_app_data)
          .join("Microsoft")
          .join("Edge")
          .join("Application")
          .join("msedge.exe"),
        "Edge",
      ));
    }
    candidates.push((
      PathBuf::from(r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe"),
      "Edge",
    ));
    candidates.push((
      PathBuf::from(r"C:\Program Files\Microsoft\Edge\Application\msedge.exe"),
      "Edge",
    ));
    candidates.into_iter().find(|(p, _)| p.is_file())
  }

  #[cfg(not(windows))]
  pub fn detect_browser() -> Option<(PathBuf, &'static str)> {
    None
  }

  pub fn runtime_info(&self, active_account: Option<&AccountKey>) -> NativeChromeRuntimeInfo {
    #[cfg(windows)]
    {
      let detected = Self::detect_browser();
      let (available, browser_name) = match detected {
        Some((_, name)) => (true, name.to_string()),
        None => (false, String::new()),
      };
      let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
      guard.entries.retain(|_, e| Self::is_hwnd_alive(e.hwnd));
      let running_keys: Vec<AccountKey> = guard.entries.keys().cloned().collect();
      let active_key = active_account.cloned().or_else(|| guard.active_key.clone());
      let (active_running, active_detached) = active_key
        .as_ref()
        .and_then(|k| guard.entries.get(k))
        .map(|e| (true, e.detached))
        .unwrap_or((false, false));
      let active_error = active_key.as_ref().and_then(|k| {
        guard
          .last_error
          .as_ref()
          .filter(|(ek, _)| ek == k)
          .map(|(_, msg)| msg.clone())
      });
      NativeChromeRuntimeInfo {
        available,
        browser_name,
        active_key,
        active_running,
        active_detached,
        active_error,
        running_keys,
      }
    }
    #[cfg(not(windows))]
    {
      let _ = active_account;
      NativeChromeRuntimeInfo::default()
    }
  }

  #[cfg(windows)]
  fn is_hwnd_alive(raw_hwnd: isize) -> bool {
    if raw_hwnd == 0 {
      return false;
    }
    unsafe {
      use windows::Win32::Foundation::{HWND, RECT};
      use windows::Win32::UI::WindowsAndMessaging::GetWindowRect;
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let mut rect = RECT::default();
      GetWindowRect(hwnd, &mut rect).is_ok()
    }
  }

  #[cfg(windows)]
  fn enum_chrome_hwnds() -> Vec<(isize, u32, i32, i32)> {
    use windows::core::BOOL;
    use windows::Win32::Foundation::{HWND, LPARAM, RECT};
    use windows::Win32::UI::WindowsAndMessaging::{
      EnumWindows, GetClassNameW, GetWindowRect, GetWindowThreadProcessId, IsWindowVisible,
    };

    struct Collector {
      out: Vec<(isize, u32, i32, i32)>,
    }

    unsafe extern "system" fn callback(hwnd: HWND, lparam: LPARAM) -> BOOL {
      let col = &mut *(lparam.0 as *mut Collector);
      if !IsWindowVisible(hwnd).as_bool() {
        return BOOL(1);
      }
      let mut buf = [0u16; 64];
      let len = GetClassNameW(hwnd, &mut buf);
      if len <= 0 {
        return BOOL(1);
      }
      let cls = String::from_utf16_lossy(&buf[..len as usize]);
      if cls != "Chrome_WidgetWin_1" {
        return BOOL(1);
      }
      let mut rect = RECT::default();
      if GetWindowRect(hwnd, &mut rect).is_err() {
        return BOOL(1);
      }
      let w = rect.right - rect.left;
      let h = rect.bottom - rect.top;
      if w < 120 || h < 120 {
        return BOOL(1);
      }
      let mut pid: u32 = 0;
      let _ = GetWindowThreadProcessId(hwnd, Some(&mut pid));
      col.out.push((hwnd.0 as isize, pid, w, h));
      BOOL(1)
    }

    let mut collector = Collector { out: Vec::new() };
    unsafe {
      let _ = EnumWindows(
        Some(callback),
        LPARAM((&mut collector as *mut Collector) as isize),
      );
    }
    collector.out
  }

  #[cfg(windows)]
  fn set_hwnd_owner(raw_hwnd: isize, owner_hwnd: isize) {
    if raw_hwnd == 0 {
      return;
    }
    unsafe {
      use windows::Win32::Foundation::HWND;
      use windows::Win32::UI::WindowsAndMessaging::{SetWindowLongPtrW, GWLP_HWNDPARENT};
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let _ = SetWindowLongPtrW(hwnd, GWLP_HWNDPARENT, owner_hwnd);
    }
  }

  #[cfg(windows)]
  fn apply_hwnd_dock(raw_hwnd: isize, owner_hwnd: isize, rect: DockRect, activate: bool) {
    if raw_hwnd == 0 {
      return;
    }
    if owner_hwnd != 0 {
      Self::set_hwnd_owner(raw_hwnd, owner_hwnd);
    }
    unsafe {
      use windows::Win32::Foundation::HWND;
      use windows::Win32::UI::WindowsAndMessaging::{
        IsIconic, SetForegroundWindow, SetWindowPos, ShowWindow, HWND_TOP, SWP_NOACTIVATE,
        SWP_SHOWWINDOW, SW_RESTORE,
      };
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      if IsIconic(hwnd).as_bool() {
        let _ = ShowWindow(hwnd, SW_RESTORE);
      }
      // 补偿 Windows 10/11 Chrome 隐形阴影边框（左右底约 7px）；
      // 沉浸全屏模式下（rect.x 贴近屏幕左侧 <= 24px）保留左侧边缘不被阴影吃掉，确保鼠标靠左能触发账号切换抽屉
      let left_pad = if rect.x <= 24 { 0 } else { 7 };
      let x = rect.x - left_pad;
      let y = rect.y;
      let w = (rect.width + left_pad + 7).max(320);
      let h = (rect.height + 7).max(240);
      let flags = if activate {
        SWP_SHOWWINDOW
      } else {
        SWP_NOACTIVATE | SWP_SHOWWINDOW
      };
      let _ = SetWindowPos(hwnd, Some(HWND_TOP), x, y, w, h, flags);
      if activate {
        let _ = SetForegroundWindow(hwnd);
      }
    }
  }

  #[cfg(windows)]
  fn park_hwnd_behind_main(raw_hwnd: isize, main_hwnd: isize, rect: DockRect) {
    if raw_hwnd == 0 || main_hwnd == 0 {
      return;
    }
    // 解除 Owner 以便叠放到主窗口正后方，保持可见可出帧，防止 Chromium 停止合成导致插件截图/点击停滞
    Self::set_hwnd_owner(raw_hwnd, 0);
    unsafe {
      use windows::Win32::Foundation::HWND;
      use windows::Win32::UI::WindowsAndMessaging::{
        IsIconic, SetWindowPos, ShowWindow, SWP_NOACTIVATE, SWP_SHOWWINDOW, SW_SHOWNOACTIVATE,
      };
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let owner = HWND(main_hwnd as *mut core::ffi::c_void);
      if IsIconic(hwnd).as_bool() {
        let _ = ShowWindow(hwnd, SW_SHOWNOACTIVATE);
      }
      // 严丝合缝藏在主窗口右侧舞台正后方并内缩 2px，避免边缘露边，同时保持渲染管线全速运转
      let x = rect.x + 2;
      let y = rect.y + 2;
      let w = (rect.width - 4).max(320);
      let h = (rect.height - 4).max(240);
      let _ = SetWindowPos(
        hwnd,
        Some(owner),
        x,
        y,
        w,
        h,
        SWP_NOACTIVATE | SWP_SHOWWINDOW,
      );
    }
  }

  #[cfg(windows)]
  fn hide_hwnd(raw_hwnd: isize) {
    if raw_hwnd == 0 {
      return;
    }
    unsafe {
      use windows::Win32::Foundation::HWND;
      use windows::Win32::UI::WindowsAndMessaging::{ShowWindow, SW_HIDE};
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let _ = ShowWindow(hwnd, SW_HIDE);
    }
  }

  #[cfg(windows)]
  fn close_hwnd(raw_hwnd: isize) {
    if raw_hwnd == 0 {
      return;
    }
    unsafe {
      use windows::Win32::Foundation::{HWND, LPARAM, WPARAM};
      use windows::Win32::UI::WindowsAndMessaging::{PostMessageW, WM_CLOSE};
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let _ = PostMessageW(Some(hwnd), WM_CLOSE, WPARAM(0), LPARAM(0));
    }
  }

  #[cfg(windows)]
  fn focus_hwnd(raw_hwnd: isize) {
    if raw_hwnd == 0 {
      return;
    }
    unsafe {
      use windows::Win32::Foundation::HWND;
      use windows::Win32::UI::WindowsAndMessaging::{
        IsIconic, SetForegroundWindow, ShowWindow, SW_RESTORE, SW_SHOW,
      };
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      if IsIconic(hwnd).as_bool() {
        let _ = ShowWindow(hwnd, SW_RESTORE);
      } else {
        let _ = ShowWindow(hwnd, SW_SHOW);
      }
      let _ = SetForegroundWindow(hwnd);
    }
  }

  #[allow(clippy::too_many_arguments)]
  pub async fn ensure_and_show(
    &self,
    key: AccountKey,
    app_data_dir: &Path,
    entry_url: &str,
    proxy_url: Option<&url::Url>,
    owner_hwnd: isize,
    initial_rect: Option<DockRect>,
    should_show_now: bool,
  ) -> Result<(), String> {
    #[cfg(not(windows))]
    {
      let _ = (
        key,
        app_data_dir,
        entry_url,
        proxy_url,
        owner_hwnd,
        initial_rect,
        should_show_now,
      );
      return Err("原装 Chrome 贴合托管模式仅支持 Windows 桌面端".to_string());
    }

    #[cfg(windows)]
    {
      let (chrome_exe, browser_name) = Self::detect_browser().ok_or_else(|| {
        "未在本机检测到 Chrome 或 Edge 浏览器，请先安装 Google Chrome 后重试".to_string()
      })?;

      let resolved_proxy_str = if let Some(upstream) = proxy_url {
        let local_proxy = crate::proxy_bridge::resolve_local_http_proxy(upstream)?;
        let scheme = local_proxy.scheme().to_ascii_lowercase();
        let host = local_proxy
          .host_str()
          .ok_or_else(|| "代理地址缺少主机名".to_string())?;
        let port = local_proxy
          .port_or_known_default()
          .ok_or_else(|| "代理地址缺少端口".to_string())?;
        Some(format!("{scheme}://{host}:{port}"))
      } else {
        None
      };
      let proxy_sig = resolved_proxy_str.clone().unwrap_or_default();

      // 检查是否已在运行且代理一致
      let mut old_hwnd_to_close: Option<isize> = None;
      let existing_ok = {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.entries.retain(|_, e| Self::is_hwnd_alive(e.hwnd));
        guard.active_key = Some(key.clone());
        guard.last_error = None;
        if let Some(entry) = guard.entries.get(&key) {
          if entry.proxy_signature == proxy_sig {
            Some((entry.hwnd, entry.detached))
          } else {
            old_hwnd_to_close = Some(entry.hwnd);
            guard.entries.remove(&key);
            None
          }
        } else {
          None
        }
      };

      if let Some(old_hwnd) = old_hwnd_to_close {
        Self::close_hwnd(old_hwnd);
        tokio::time::sleep(std::time::Duration::from_millis(300)).await;
      }

      if let Some((hwnd, detached)) = existing_ok {
        if detached {
          Self::focus_hwnd(hwnd);
        } else if should_show_now {
          if let Some(rect) = initial_rect {
            Self::apply_hwnd_dock(hwnd, owner_hwnd, rect, false);
          }
        }
        return Ok(());
      }

      let profile_dir = app_data_dir.join("chrome-profiles").join(&key.uuid);
      std::fs::create_dir_all(&profile_dir)
        .map_err(|e| format!("创建独立 Chrome 配置目录失败: {e}"))?;

      let existing_hwnds: std::collections::HashSet<isize> =
        Self::enum_chrome_hwnds().into_iter().map(|(h, ..)| h).collect();
      let owned_hwnds: std::collections::HashSet<isize> = {
        let guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.entries.values().map(|e| e.hwnd).collect()
      };

      let mut cmd = std::process::Command::new(&chrome_exe);
      cmd
        .arg(format!("--user-data-dir={}", profile_dir.display()))
        .arg("--no-first-run")
        .arg("--no-default-browser-check")
        .arg("--disable-backgrounding-occluded-windows");
      if let Some(ref p) = resolved_proxy_str {
        cmd.arg(format!("--proxy-server={p}"));
      }
      if let Some(rect) = initial_rect {
        cmd.arg(format!("--window-position={},{}", rect.x - 7, rect.y));
        cmd.arg(format!(
          "--window-size={},{}",
          (rect.width + 14).max(320),
          (rect.height + 7).max(240)
        ));
      }
      cmd.arg(entry_url);

      let child = cmd.spawn().map_err(|e| {
        let msg = format!("启动原装 {browser_name} 失败: {e}");
        let mut guard = self.state.lock().unwrap_or_else(|e2| e2.into_inner());
        guard.last_error = Some((key.clone(), msg.clone()));
        msg
      })?;
      let child_pid = child.id();

      let mut found_hwnd: Option<isize> = None;
      for attempt in 0..75 {
        tokio::time::sleep(std::time::Duration::from_millis(80)).await;
        let wins = Self::enum_chrome_hwnds();
        if let Some((h, ..)) = wins
          .iter()
          .find(|(h, pid, ..)| *pid == child_pid && !owned_hwnds.contains(h))
        {
          found_hwnd = Some(*h);
          break;
        }
        if attempt >= 5 {
          if let Some((h, ..)) = wins
            .iter()
            .find(|(h, ..)| !existing_hwnds.contains(h) && !owned_hwnds.contains(h))
          {
            found_hwnd = Some(*h);
            break;
          }
        }
      }

      let Some(hwnd) = found_hwnd else {
        let msg = format!(
          "已启动 {browser_name}，但暂未捕获到窗口句柄；请稍后点「重试贴合」或切到该窗口"
        );
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.last_error = Some((key.clone(), msg.clone()));
        return Err(msg);
      };

      let still_active = {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.entries.insert(
          key.clone(),
          HostedChromeEntry {
            pid: child_pid,
            hwnd,
            owner_hwnd,
            detached: false,
            proxy_signature: proxy_sig,
            last_applied_rect: None,
          },
        );
        guard.active_key.as_ref() == Some(&key)
      };

      if still_active && should_show_now {
        if let Some(rect) = initial_rect {
          Self::apply_hwnd_dock(hwnd, owner_hwnd, rect, false);
        }
      } else if let (true, Some(rect)) = (owner_hwnd != 0, initial_rect) {
        if let Ok(mut guard) = self.state.lock() {
          if let Some(e) = guard.entries.get_mut(&key) {
            e.owner_hwnd = 0;
          }
        }
        Self::park_hwnd_behind_main(hwnd, owner_hwnd, rect);
      } else {
        if owner_hwnd != 0 {
          Self::set_hwnd_owner(hwnd, owner_hwnd);
        }
        Self::hide_hwnd(hwnd);
      }

      crate::observability::log_event(
        "INFO",
        "native_chrome",
        &format!(
          "launched browser={browser_name} provider={} id={} pid={child_pid} proxy={}",
          key.provider_id.as_str(),
          &key.uuid[..8.min(key.uuid.len())],
          resolved_proxy_str.is_some()
        ),
      );
      Ok(())
    }
  }

  pub fn sync_layout(
    &self,
    owner_hwnd: isize,
    active_chrome_key: Option<&AccountKey>,
    dock_rect: Option<DockRect>,
    modal_active: bool,
    main_hidden: bool,
  ) {
    #[cfg(not(windows))]
    {
      let _ = (
        owner_hwnd,
        active_chrome_key,
        dock_rect,
        modal_active,
        main_hidden,
      );
    }
    #[cfg(windows)]
    {
      let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
      guard.entries.retain(|_, e| Self::is_hwnd_alive(e.hwnd));
      guard.active_key = active_chrome_key.cloned();

      let mut to_hide: Vec<isize> = Vec::new();
      let mut to_park: Vec<(isize, DockRect)> = Vec::new();
      let mut to_dock: Option<(isize, isize, DockRect)> = None;

      for (k, entry) in guard.entries.iter_mut() {
        if entry.detached {
          continue;
        }
        if main_hidden || dock_rect.is_none() || owner_hwnd == 0 {
          if entry.last_applied_rect.is_some_and(|s| s.4) || entry.last_applied_rect.is_none() {
            entry.last_applied_rect = Some((0, 0, 0, 0, false));
            to_hide.push(entry.hwnd);
          }
          continue;
        }
        let rect = dock_rect.unwrap();
        let is_target = active_chrome_key == Some(k);
        if is_target && !modal_active {
          let need_owner = if entry.owner_hwnd != owner_hwnd {
            entry.owner_hwnd = owner_hwnd;
            owner_hwnd
          } else {
            0
          };
          let sig = (rect.x, rect.y, rect.width, rect.height, true);
          entry.last_applied_rect = Some(sig);
          to_dock = Some((entry.hwnd, need_owner, rect));
        } else {
          // 切走的非当前账号或弹窗打开期间：不再 SW_HIDE，改为叠放在主窗口正后方保持可见出帧，
          // 确保 Muse 浏览器插件的后台截图、点击与页面任务 100% 满速运行不中断
          entry.owner_hwnd = 0;
          let sig = (rect.x + 2, rect.y + 2, rect.width, rect.height, true);
          entry.last_applied_rect = Some(sig);
          to_park.push((entry.hwnd, rect));
        }
      }
      drop(guard);

      for hwnd in to_hide {
        Self::hide_hwnd(hwnd);
      }
      for (hwnd, rect) in to_park {
        Self::park_hwnd_behind_main(hwnd, owner_hwnd, rect);
      }
      if let Some((hwnd, need_owner, rect)) = to_dock {
        Self::apply_hwnd_dock(hwnd, need_owner, rect, false);
      }
    }
  }

  pub fn set_detached(
    &self,
    key: &AccountKey,
    detached: bool,
    owner_hwnd: isize,
    dock_rect: Option<DockRect>,
  ) -> bool {
    #[cfg(not(windows))]
    {
      let _ = (key, detached, owner_hwnd, dock_rect);
      false
    }
    #[cfg(windows)]
    {
      let target_hwnd = {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.entries.retain(|_, e| Self::is_hwnd_alive(e.hwnd));
        if let Some(entry) = guard.entries.get_mut(key) {
          entry.detached = detached;
          entry.owner_hwnd = if detached { 0 } else { owner_hwnd };
          entry.last_applied_rect = None;
          Some(entry.hwnd)
        } else {
          None
        }
      };
      let Some(hwnd) = target_hwnd else {
        return false;
      };
      if detached {
        Self::set_hwnd_owner(hwnd, 0);
        Self::focus_hwnd(hwnd);
      } else if let Some(rect) = dock_rect {
        Self::apply_hwnd_dock(hwnd, owner_hwnd, rect, true);
      }
      true
    }
  }

  pub fn focus_account(&self, key: &AccountKey) -> bool {
    #[cfg(not(windows))]
    {
      let _ = key;
      false
    }
    #[cfg(windows)]
    {
      let hwnd_opt = {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.entries.retain(|_, e| Self::is_hwnd_alive(e.hwnd));
        guard.entries.get(key).map(|e| e.hwnd)
      };
      if let Some(hwnd) = hwnd_opt {
        Self::focus_hwnd(hwnd);
        true
      } else {
        false
      }
    }
  }

  pub fn close_account(&self, key: &AccountKey) {
    #[cfg(not(windows))]
    {
      let _ = key;
    }
    #[cfg(windows)]
    {
      let hwnd_opt = {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        if guard.active_key.as_ref() == Some(key) {
          guard.active_key = None;
        }
        guard.entries.remove(key).map(|e| e.hwnd)
      };
      if let Some(hwnd) = hwnd_opt {
        Self::close_hwnd(hwnd);
      }
    }
  }

  pub fn hide_all_docked(&self) {
    #[cfg(windows)]
    {
      let hwnds: Vec<isize> = {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.entries.retain(|_, e| Self::is_hwnd_alive(e.hwnd));
        guard
          .entries
          .values_mut()
          .filter(|e| !e.detached)
          .map(|e| {
            e.last_applied_rect = Some((0, 0, 0, 0, false));
            e.hwnd
          })
          .collect()
      };
      for h in hwnds {
        Self::hide_hwnd(h);
      }
    }
  }

  pub fn close_all_docked_on_exit(&self) {
    #[cfg(windows)]
    {
      let hwnds: Vec<isize> = {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let mut out = Vec::new();
        guard.entries.retain(|_, e| {
          if !e.detached && Self::is_hwnd_alive(e.hwnd) {
            out.push(e.hwnd);
            false
          } else {
            true
          }
        });
        out
      };
      for h in hwnds {
        Self::close_hwnd(h);
      }
    }
  }
}
