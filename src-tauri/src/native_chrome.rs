use crate::storage::AccountKey;
use serde::Serialize;
#[cfg(windows)]
use std::collections::HashMap;
use std::path::{Path, PathBuf};
#[cfg(windows)]
use std::sync::Arc;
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
  pub no_left_pad: bool,
  pub immersive: bool,
  pub immersive_drawer_open: bool,
}

#[cfg(windows)]
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
struct PersistedChromeHandle {
  pid: u32,
  hwnd: isize,
  #[serde(default)]
  proxy_signature: String,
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
  state: Arc<Mutex<NativeChromeInner>>,
  #[cfg(not(windows))]
  _unused: Mutex<()>,
}

#[cfg(windows)]
#[derive(Default)]
struct NativeChromeInner {
  entries: HashMap<AccountKey, HostedChromeEntry>,
  active_key: Option<AccountKey>,
  last_error: Option<(AccountKey, String)>,
  last_main_hwnd: isize,
  last_dock_rect: Option<DockRect>,
  last_modal_active: bool,
  last_main_hidden: bool,
  was_immersive: bool,
  fullscreen_tucked_hwnd: Option<isize>,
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
  fn handle_file_path(app_data_dir: &Path, uuid: &str) -> PathBuf {
    app_data_dir
      .join("chrome-profiles")
      .join(uuid)
      .join(".senluo-chrome.json")
  }

  #[cfg(windows)]
  fn save_persisted_handle(
    app_data_dir: &Path,
    uuid: &str,
    pid: u32,
    hwnd: isize,
    proxy_signature: &str,
  ) {
    let path = Self::handle_file_path(app_data_dir, uuid);
    let data = PersistedChromeHandle {
      pid,
      hwnd,
      proxy_signature: proxy_signature.to_string(),
    };
    if let Ok(raw) = serde_json::to_string(&data) {
      let _ = std::fs::write(path, raw);
    }
  }

  #[cfg(windows)]
  fn load_live_persisted_handle(app_data_dir: &Path, uuid: &str) -> Option<PersistedChromeHandle> {
    let path = Self::handle_file_path(app_data_dir, uuid);
    let raw = std::fs::read_to_string(path).ok()?;
    let saved: PersistedChromeHandle = serde_json::from_str(&raw).ok()?;
    if saved.hwnd == 0 || !Self::is_chrome_hwnd_matching_pid(saved.hwnd, saved.pid) {
      return None;
    }
    Some(saved)
  }

  #[cfg(windows)]
  fn is_profile_lockfile_held(profile_dir: &Path) -> bool {
    let lock_path = profile_dir.join("lockfile");
    if !lock_path.exists() {
      return false;
    }
    std::fs::OpenOptions::new()
      .write(true)
      .open(&lock_path)
      .is_err()
  }

  #[cfg(windows)]
  fn find_existing_profile_window(uuid: &str) -> Option<(isize, u32)> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    if uuid.is_empty() || !uuid.chars().all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_') {
      return None;
    }
    let needle = format!("chrome-profiles\\{uuid}");
    let ps_cmd = format!(
      "Get-CimInstance Win32_Process -Filter \"Name='chrome.exe' OR Name='msedge.exe'\" | Where-Object {{ $_.CommandLine -like '*{needle}*' -and $_.CommandLine -notlike '*--type=*' }} | Select-Object -ExpandProperty ProcessId"
    );
    let output = std::process::Command::new("powershell.exe")
      .args(["-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-Command", &ps_cmd])
      .creation_flags(CREATE_NO_WINDOW)
      .output()
      .ok()?;
    let stdout = String::from_utf8_lossy(&output.stdout);
    let pids: Vec<u32> = stdout
      .lines()
      .filter_map(|line| line.trim().parse::<u32>().ok())
      .collect();
    if pids.is_empty() {
      return None;
    }
    let wins = Self::enum_chrome_hwnds();
    for pid in pids {
      if let Some((hwnd, win_pid, ..)) = wins.iter().find(|(_, p, ..)| *p == pid) {
        return Some((*hwnd, *win_pid));
      }
    }
    None
  }

  #[cfg(windows)]
  fn is_chrome_hwnd_matching_pid(raw_hwnd: isize, expected_pid: u32) -> bool {
    if raw_hwnd == 0 {
      return false;
    }
    unsafe {
      use windows::Win32::Foundation::{HWND, RECT};
      use windows::Win32::UI::WindowsAndMessaging::{
        GetClassNameW, GetWindowRect, GetWindowThreadProcessId,
      };
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let mut rect = RECT::default();
      if GetWindowRect(hwnd, &mut rect).is_err() {
        return false;
      }
      let mut buf = [0u16; 64];
      let len = GetClassNameW(hwnd, &mut buf);
      if len <= 0 || String::from_utf16_lossy(&buf[..len as usize]) != "Chrome_WidgetWin_1" {
        return false;
      }
      if expected_pid == 0 {
        return true;
      }
      let mut actual_pid: u32 = 0;
      let _ = GetWindowThreadProcessId(hwnd, Some(&mut actual_pid));
      actual_pid == expected_pid
    }
  }

  #[cfg(windows)]
  fn foreground_chrome_hwnd() -> Option<(isize, u32)> {
    unsafe {
      use windows::Win32::UI::WindowsAndMessaging::{
        GetClassNameW, GetForegroundWindow, GetWindowThreadProcessId,
      };
      let hwnd = GetForegroundWindow();
      if hwnd.is_invalid() {
        return None;
      }
      let mut buf = [0u16; 64];
      let len = GetClassNameW(hwnd, &mut buf);
      if len <= 0 || String::from_utf16_lossy(&buf[..len as usize]) != "Chrome_WidgetWin_1" {
        return None;
      }
      let mut pid: u32 = 0;
      let _ = GetWindowThreadProcessId(hwnd, Some(&mut pid));
      Some((hwnd.0 as isize, pid))
    }
  }

  #[cfg(windows)]
  fn raw_foreground_hwnd() -> isize {
    unsafe {
      use windows::Win32::UI::WindowsAndMessaging::GetForegroundWindow;
      let hwnd = GetForegroundWindow();
      if hwnd.is_invalid() {
        0
      } else {
        hwnd.0 as isize
      }
    }
  }

  #[cfg(windows)]
  fn get_window_rect(raw_hwnd: isize) -> Option<(i32, i32, i32, i32)> {
    if raw_hwnd == 0 {
      return None;
    }
    unsafe {
      use windows::Win32::Foundation::{HWND, RECT};
      use windows::Win32::UI::WindowsAndMessaging::GetWindowRect;
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let mut r = RECT::default();
      if GetWindowRect(hwnd, &mut r).is_ok() {
        Some((r.left, r.top, r.right, r.bottom))
      } else {
        None
      }
    }
  }

  #[cfg(windows)]
  fn get_cursor_pos() -> Option<(i32, i32)> {
    unsafe {
      use windows::Win32::Foundation::POINT;
      use windows::Win32::UI::WindowsAndMessaging::GetCursorPos;
      let mut pt = POINT::default();
      if GetCursorPos(&mut pt).is_ok() {
        Some((pt.x, pt.y))
      } else {
        None
      }
    }
  }

  #[cfg(windows)]
  fn is_hwnd_chrome_fullscreen(raw_hwnd: isize) -> bool {
    if raw_hwnd == 0 {
      return false;
    }
    unsafe {
      use windows::Win32::Foundation::{HWND, RECT};
      use windows::Win32::UI::WindowsAndMessaging::{
        GetWindowLongW, GetWindowRect, GWL_STYLE, WS_CAPTION,
      };
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let style = GetWindowLongW(hwnd, GWL_STYLE) as u32;
      let has_caption = (style & WS_CAPTION.0) == WS_CAPTION.0;
      if has_caption {
        return false;
      }
      let mut r = RECT::default();
      if GetWindowRect(hwnd, &mut r).is_err() {
        return false;
      }
      (r.right - r.left) >= 640 && (r.bottom - r.top) >= 400
    }
  }

  #[cfg(windows)]
  fn tuck_fullscreen_chrome_behind_main(raw_hwnd: isize, main_hwnd: isize) {
    if raw_hwnd == 0 || main_hwnd == 0 {
      return;
    }
    Self::set_hwnd_owner(raw_hwnd, 0);
    unsafe {
      use windows::Win32::Foundation::HWND;
      use windows::Win32::UI::WindowsAndMessaging::{
        SetForegroundWindow, SetWindowPos, SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE,
      };
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let owner = HWND(main_hwnd as *mut core::ffi::c_void);
      let _ = SetWindowPos(
        hwnd,
        Some(owner),
        0,
        0,
        0,
        0,
        SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE,
      );
      let _ = SetForegroundWindow(owner);
    }
  }

  #[cfg(windows)]
  fn restore_fullscreen_chrome_front(raw_hwnd: isize, main_hwnd: isize, activate: bool) {
    if raw_hwnd == 0 {
      return;
    }
    if main_hwnd != 0 {
      Self::set_hwnd_owner(raw_hwnd, main_hwnd);
    }
    unsafe {
      use windows::Win32::Foundation::HWND;
      use windows::Win32::UI::WindowsAndMessaging::{
        SetForegroundWindow, SetWindowPos, HWND_TOP, SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE,
        SWP_SHOWWINDOW,
      };
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let flags = if activate {
        SWP_NOMOVE | SWP_NOSIZE | SWP_SHOWWINDOW
      } else {
        SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW
      };
      let _ = SetWindowPos(hwnd, Some(HWND_TOP), 0, 0, 0, 0, flags);
      if activate {
        let _ = SetForegroundWindow(hwnd);
      }
    }
  }

  #[cfg(windows)]
  fn exit_chrome_fullscreen_hwnd(raw_hwnd: isize) {
    if raw_hwnd == 0 || !Self::is_hwnd_chrome_fullscreen(raw_hwnd) {
      return;
    }
    unsafe {
      use windows::Win32::Foundation::{HWND, LPARAM, WPARAM};
      use windows::Win32::UI::WindowsAndMessaging::{PostMessageW, WM_KEYDOWN, WM_KEYUP};
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let _ = PostMessageW(Some(hwnd), WM_KEYDOWN, WPARAM(0x7A), LPARAM(0x00570001));
      let _ = PostMessageW(
        Some(hwnd),
        WM_KEYUP,
        WPARAM(0x7A),
        LPARAM(0xC0570001u32 as isize),
      );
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
      // 沉浸全屏模式下保留左侧边缘不被阴影吃掉，确保鼠标靠左能触发账号切换抽屉（兼容多屏与高 DPI）
      let left_pad = if rect.no_left_pad { 0 } else { 7 };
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
        IsIconic, SetWindowPos, ShowWindow, SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE,
        SWP_SHOWWINDOW, SW_SHOWNOACTIVATE,
      };
      let hwnd = HWND(raw_hwnd as *mut core::ffi::c_void);
      let owner = HWND(main_hwnd as *mut core::ffi::c_void);
      if IsIconic(hwnd).as_bool() {
        let _ = ShowWindow(hwnd, SW_SHOWNOACTIVATE);
      }
      if Self::is_hwnd_chrome_fullscreen(raw_hwnd) {
        let _ = SetWindowPos(
          hwnd,
          Some(owner),
          0,
          0,
          0,
          0,
          SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW,
        );
        return;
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

      // 1) 检查内存表是否已在运行且代理一致；若刚升级/重启过，则先尝试从 .senluo-chrome.json 秒级无感重连旧窗口（绝不再多开重复标签页）
      let mut old_hwnd_to_close: Option<isize> = None;
      let existing_ok = {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.entries.retain(|_, e| Self::is_hwnd_alive(e.hwnd));
        guard.active_key = Some(key.clone());
        guard.last_error = None;
        if !guard.entries.contains_key(&key) {
          if let Some(saved) = Self::load_live_persisted_handle(app_data_dir, &key.uuid) {
            let owned_by_other = guard.entries.values().any(|e| e.hwnd == saved.hwnd);
            if !owned_by_other {
              if saved.proxy_signature == proxy_sig {
                guard.entries.insert(
                  key.clone(),
                  HostedChromeEntry {
                    pid: saved.pid,
                    hwnd: saved.hwnd,
                    owner_hwnd: 0,
                    detached: false,
                    proxy_signature: saved.proxy_signature,
                    last_applied_rect: None,
                  },
                );
              } else {
                old_hwnd_to_close = Some(saved.hwnd);
              }
            }
          }
        }
        if let Some(entry) = guard.entries.get_mut(&key) {
          if entry.proxy_signature == proxy_sig {
            entry.owner_hwnd = if entry.detached { 0 } else { owner_hwnd };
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
            if Self::is_hwnd_chrome_fullscreen(hwnd) && rect.immersive && !rect.immersive_drawer_open
            {
              Self::restore_fullscreen_chrome_front(hwnd, owner_hwnd, true);
            } else {
              Self::apply_hwnd_dock(hwnd, owner_hwnd, rect, false);
            }
          }
        } else if let (true, Some(rect)) = (owner_hwnd != 0, initial_rect) {
          Self::park_hwnd_behind_main(hwnd, owner_hwnd, rect);
        }
        return Ok(());
      }

      let profile_dir = app_data_dir.join("chrome-profiles").join(&key.uuid);
      std::fs::create_dir_all(&profile_dir)
        .map_err(|e| format!("创建独立 Chrome 配置目录失败: {e}"))?;

      // 2) 若该账号配置目录已有正在运行的旧版 Chrome（lockfile 被独占锁定，例如升级前就已打开、尚未写入 .senluo-chrome.json），
      // 先按精确目录名找到它的进程与窗口句柄直接接管，绝对不重复拉起 chrome.exe，彻底杜绝切回来多开重复页签！
      if Self::is_profile_lockfile_held(&profile_dir) {
        let uuid_clone = key.uuid.clone();
        let adopted = tokio::task::spawn_blocking(move || Self::find_existing_profile_window(&uuid_clone))
          .await
          .ok()
          .flatten();
        if let Some((hwnd, resolved_pid)) = adopted {
          Self::save_persisted_handle(app_data_dir, &key.uuid, resolved_pid, hwnd, &proxy_sig);
          let still_active = {
            let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
            let owned_by_other = guard
              .entries
              .iter()
              .any(|(k, e)| k != &key && e.hwnd == hwnd);
            if !owned_by_other {
              guard.entries.insert(
                key.clone(),
                HostedChromeEntry {
                  pid: resolved_pid,
                  hwnd,
                  owner_hwnd: if should_show_now { owner_hwnd } else { 0 },
                  detached: false,
                  proxy_signature: proxy_sig.clone(),
                  last_applied_rect: None,
                },
              );
              guard.active_key.as_ref() == Some(&key)
            } else {
              false
            }
          };
          if still_active && should_show_now {
            if let Some(rect) = initial_rect {
              Self::apply_hwnd_dock(hwnd, owner_hwnd, rect, false);
            }
          } else if let (true, Some(rect)) = (owner_hwnd != 0, initial_rect) {
            Self::park_hwnd_behind_main(hwnd, owner_hwnd, rect);
          }
          crate::observability::log_event(
            "INFO",
            "native_chrome",
            &format!(
              "adopted existing profile browser={browser_name} provider={} id={} pid={resolved_pid}",
              key.provider_id.as_str(),
              &key.uuid[..8.min(key.uuid.len())]
            ),
          );
          return Ok(());
        }
      }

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

      let mut found_hwnd: Option<(isize, u32)> = None;
      for attempt in 0..75 {
        tokio::time::sleep(std::time::Duration::from_millis(80)).await;
        let wins = Self::enum_chrome_hwnds();
        if let Some((h, pid, ..)) = wins
          .iter()
          .find(|(h, pid, ..)| *pid == child_pid && !owned_hwnds.contains(h))
        {
          found_hwnd = Some((*h, *pid));
          break;
        }
        if attempt >= 5 {
          if let Some((h, pid, ..)) = wins
            .iter()
            .find(|(h, ..)| !existing_hwnds.contains(h) && !owned_hwnds.contains(h))
          {
            found_hwnd = Some((*h, *pid));
            break;
          }
        }
        // 兜底：若该账号的旧 Chrome 窗口升级前就已打开，Chrome 会把启动请求转给旧窗口并激活它到前台，
        // 此时直接接管前台的未归属 Chrome 窗口并持久化句柄，避免报错及后续重复开标签页
        if attempt >= 12 {
          if let Some((fg_h, fg_pid)) = Self::foreground_chrome_hwnd() {
            if !owned_hwnds.contains(&fg_h) {
              found_hwnd = Some((fg_h, fg_pid));
              break;
            }
          }
        }
      }

      let Some((hwnd, resolved_pid)) = found_hwnd else {
        let msg = format!(
          "已启动 {browser_name}，但暂未捕获到窗口句柄；请先手动关闭旧的 {browser_name} 窗口后再点「重启」"
        );
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.last_error = Some((key.clone(), msg.clone()));
        return Err(msg);
      };

      Self::save_persisted_handle(app_data_dir, &key.uuid, resolved_pid, hwnd, &proxy_sig);

      let still_active = {
        let mut guard = self.state.lock().unwrap_or_else(|e| e.into_inner());
        guard.entries.insert(
          key.clone(),
          HostedChromeEntry {
            pid: resolved_pid,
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

  pub fn spawn_immersive_edge_watcher(&self, app: tauri::AppHandle) {
    #[cfg(not(windows))]
    {
      let _ = app;
    }
    #[cfg(windows)]
    {
      use tauri::{Emitter, Manager};
      let state = Arc::clone(&self.state);
      tauri::async_runtime::spawn(async move {
        let mut edge_open = false;
        let mut opened_at: Option<std::time::Instant> = None;
        let mut leave_since: Option<std::time::Instant> = None;
        let mut last_chrome_fs_hwnd: Option<isize> = None;
        let mut drift_since: Option<std::time::Instant> = None;
        loop {
          let snap = {
            let guard = state.lock().unwrap_or_else(|e| e.into_inner());
            let active_hwnd = guard
              .active_key
              .as_ref()
              .and_then(|k| guard.entries.get(k))
              .filter(|e| !e.detached)
              .map(|e| e.hwnd);
            (
              active_hwnd,
              guard.last_main_hwnd,
              guard.last_dock_rect,
              guard.last_modal_active,
              guard.last_main_hidden,
            )
          };

          let (Some(chrome_hwnd), main_hwnd, dock_rect, modal_active, main_hidden) = snap else {
            edge_open = false;
            leave_since = None;
            last_chrome_fs_hwnd = None;
            drift_since = None;
            tokio::time::sleep(std::time::Duration::from_millis(220)).await;
            continue;
          };

          if main_hwnd == 0 || main_hidden || modal_active || !Self::is_hwnd_alive(chrome_hwnd) {
            edge_open = false;
            leave_since = None;
            drift_since = None;
            if !Self::is_hwnd_alive(chrome_hwnd) {
              last_chrome_fs_hwnd = None;
            }
            tokio::time::sleep(std::time::Duration::from_millis(180)).await;
            continue;
          }

          let chrome_fs = Self::is_hwnd_chrome_fullscreen(chrome_hwnd);
          let senluo_fs = dock_rect.is_some_and(|r| r.immersive);

          // 关键修复：当原生 Chrome 自身退出 F11 全屏（true -> false）时，
          // 无论焦点是否在主窗口，都立即通知森罗退出沉浸全屏并恢复顶栏/侧边栏，避免残留黑底无界面
          if chrome_fs {
            last_chrome_fs_hwnd = Some(chrome_hwnd);
            drift_since = None;
          } else if last_chrome_fs_hwnd == Some(chrome_hwnd) {
            last_chrome_fs_hwnd = None;
            edge_open = false;
            leave_since = None;
            drift_since = None;
            if let Ok(mut guard) = state.lock() {
              if guard.fullscreen_tucked_hwnd == Some(chrome_hwnd) {
                guard.fullscreen_tucked_hwnd = None;
              }
            }
            let main_is_fs = app
              .get_window("main")
              .and_then(|w| w.is_fullscreen().ok())
              .unwrap_or(false);
            if senluo_fs || main_is_fs {
              let _ = app.emit("desktop-set-immersive", false);
            } else if let Some(rect) = dock_rect {
              Self::apply_hwnd_dock(chrome_hwnd, main_hwnd, rect, false);
            }
            tokio::time::sleep(std::time::Duration::from_millis(160)).await;
            continue;
          }

          // 兜底自愈：若森罗处于沉浸全屏、抽屉关闭、且 Chrome 非全屏却停在普通停靠偏移位置（露出左侧/顶部空白），
          // 自动退出森罗沉浸模式，彻底杜绝黑屏卡死
          if senluo_fs
            && !chrome_fs
            && !edge_open
            && dock_rect.is_some_and(|r| !r.immersive_drawer_open)
            && opened_at.is_none_or(|t| t.elapsed() >= std::time::Duration::from_millis(600))
          {
            if let (Some((ml, mt, _, _)), Some((cl, ct, _, _))) = (
              Self::get_window_rect(main_hwnd),
              Self::get_window_rect(chrome_hwnd),
            ) {
              if ct > mt + 36 || cl > ml + 80 {
                match drift_since {
                  None => drift_since = Some(std::time::Instant::now()),
                  Some(t) if t.elapsed() >= std::time::Duration::from_millis(260) => {
                    drift_since = None;
                    let _ = app.emit("desktop-set-immersive", false);
                    tokio::time::sleep(std::time::Duration::from_millis(200)).await;
                    continue;
                  }
                  _ => {}
                }
              } else {
                drift_since = None;
              }
            }
          } else {
            drift_since = None;
          }

          // 若前端已主动关闭抽屉（例如用户在抽屉中点击了某个账号），同步复位边缘状态
          if edge_open
            && opened_at.is_some_and(|t| t.elapsed() >= std::time::Duration::from_millis(450))
            && dock_rect.is_some_and(|r| r.immersive && !r.immersive_drawer_open)
          {
            edge_open = false;
            leave_since = None;
          }

          let fg = Self::raw_foreground_hwnd();
          let is_our_focus = fg == main_hwnd || fg == chrome_hwnd;
          if !is_our_focus {
            if edge_open {
              edge_open = false;
              leave_since = None;
            }
            tokio::time::sleep(std::time::Duration::from_millis(120)).await;
            continue;
          }

          if !chrome_fs && !senluo_fs {
            if edge_open {
              edge_open = false;
              leave_since = None;
            }
            tokio::time::sleep(std::time::Duration::from_millis(120)).await;
            continue;
          }

          let bounds = if chrome_fs {
            Self::get_window_rect(chrome_hwnd)
          } else {
            Self::get_window_rect(main_hwnd)
          };
          let Some((left, top, _right, bottom)) = bounds else {
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
            continue;
          };
          let Some((cx, cy)) = Self::get_cursor_pos() else {
            tokio::time::sleep(std::time::Duration::from_millis(100)).await;
            continue;
          };

          let in_vertical = cy >= top && cy <= bottom;
          if !edge_open {
            if in_vertical && cx >= left - 2 && cx <= left + 10 {
              edge_open = true;
              opened_at = Some(std::time::Instant::now());
              leave_since = None;
              if chrome_fs {
                if let Ok(mut guard) = state.lock() {
                  guard.fullscreen_tucked_hwnd = Some(chrome_hwnd);
                }
                Self::tuck_fullscreen_chrome_behind_main(chrome_hwnd, main_hwnd);
              }
              let _ = app.emit(
                "desktop-immersive-edge-hover",
                serde_json::json!({
                  "open": true,
                  "fromChromeFullscreen": chrome_fs,
                }),
              );
            }
          } else {
            let scale = app
              .get_window("main")
              .and_then(|w| w.scale_factor().ok())
              .unwrap_or(1.0);
            let drawer_right = left + ((296.0 * scale).round() as i32);
            if !in_vertical || cx > drawer_right {
              match leave_since {
                None => leave_since = Some(std::time::Instant::now()),
                Some(t) if t.elapsed() >= std::time::Duration::from_millis(260) => {
                  edge_open = false;
                  leave_since = None;
                  let _ = app.emit(
                    "desktop-immersive-edge-hover",
                    serde_json::json!({
                      "open": false,
                      "fromChromeFullscreen": chrome_fs,
                    }),
                  );
                }
                _ => {}
              }
            } else {
              leave_since = None;
            }
          }

          tokio::time::sleep(std::time::Duration::from_millis(75)).await;
        }
      });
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
      let prev_immersive = guard.was_immersive;
      let now_immersive = dock_rect.is_some_and(|r| r.immersive);
      guard.was_immersive = now_immersive;
      guard.last_main_hwnd = owner_hwnd;
      guard.last_dock_rect = dock_rect;
      guard.last_modal_active = modal_active;
      guard.last_main_hidden = main_hidden;
      let prev_tucked = guard.fullscreen_tucked_hwnd;
      let mut next_tucked = prev_tucked;

      let mut to_hide: Vec<isize> = Vec::new();
      let mut to_park: Vec<(isize, DockRect)> = Vec::new();
      let mut to_dock: Option<(isize, isize, DockRect)> = None;
      let mut to_tuck_fs: Option<isize> = None;
      let mut to_restore_fs: Option<(isize, bool)> = None;
      let mut to_exit_fs: Option<(isize, isize, DockRect)> = None;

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
          let is_chrome_fs = Self::is_hwnd_chrome_fullscreen(entry.hwnd);
          if is_chrome_fs && !(prev_immersive && !now_immersive) {
            if rect.immersive_drawer_open {
              entry.owner_hwnd = 0;
              next_tucked = Some(entry.hwnd);
              to_tuck_fs = Some(entry.hwnd);
            } else {
              entry.owner_hwnd = owner_hwnd;
              let was_tucked = prev_tucked == Some(entry.hwnd);
              if was_tucked {
                next_tucked = None;
              }
              to_restore_fs = Some((entry.hwnd, was_tucked));
            }
          } else {
            if prev_tucked == Some(entry.hwnd) {
              next_tucked = None;
            }
            entry.owner_hwnd = owner_hwnd;
            let sig = (rect.x, rect.y, rect.width, rect.height, true);
            entry.last_applied_rect = Some(sig);
            if is_chrome_fs && prev_immersive && !now_immersive {
              to_exit_fs = Some((entry.hwnd, owner_hwnd, rect));
            } else {
              to_dock = Some((entry.hwnd, owner_hwnd, rect));
            }
          }
        } else {
          // 切走的非当前账号或弹窗打开期间：不再 SW_HIDE，改为叠放在主窗口正后方保持可见出帧，
          // 确保 Muse 浏览器插件的后台截图、点击与页面任务 100% 满速运行不中断
          entry.owner_hwnd = 0;
          let sig = (rect.x + 2, rect.y + 2, rect.width, rect.height, true);
          entry.last_applied_rect = Some(sig);
          to_park.push((entry.hwnd, rect));
        }
      }
      guard.fullscreen_tucked_hwnd = next_tucked;
      drop(guard);

      for hwnd in to_hide {
        Self::hide_hwnd(hwnd);
      }
      for (hwnd, rect) in to_park {
        Self::park_hwnd_behind_main(hwnd, owner_hwnd, rect);
      }
      if let Some(hwnd) = to_tuck_fs {
        Self::tuck_fullscreen_chrome_behind_main(hwnd, owner_hwnd);
      }
      if let Some((hwnd, activate)) = to_restore_fs {
        Self::restore_fullscreen_chrome_front(hwnd, owner_hwnd, activate);
      }
      if let Some((hwnd, need_owner, rect)) = to_exit_fs {
        Self::restore_fullscreen_chrome_front(hwnd, need_owner, false);
        Self::exit_chrome_fullscreen_hwnd(hwnd);
        let state_ref = Arc::clone(&self.state);
        tauri::async_runtime::spawn(async move {
          tokio::time::sleep(std::time::Duration::from_millis(140)).await;
          let latest = {
            let guard = state_ref.lock().unwrap_or_else(|e| e.into_inner());
            let still_active = guard
              .active_key
              .as_ref()
              .and_then(|k| guard.entries.get(k))
              .is_some_and(|e| e.hwnd == hwnd && !e.detached);
            if still_active && !guard.last_modal_active && !guard.last_main_hidden {
              guard.last_dock_rect.or(Some(rect))
            } else {
              None
            }
          };
          if let Some(final_rect) = latest {
            Self::apply_hwnd_dock(hwnd, need_owner, final_rect, false);
          }
        });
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
