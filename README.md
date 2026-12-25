# 森罗星群（Senluo Constellation）

**简体中文** | [English](README.en.md)

> AI 助手账号切换与多端协作工作台。保留上游核心能力，移除广告、赞助、赞赏与交流群入口，采用自有私有同步服务。

## 这是什么

森罗星群是一个本地优先的 AI 账号管理器：把多个 AI 助手的登录会话集中到一个桌面应用中管理、切换、对话与协作，并支持多设备加密同步与本地 MCP 桥接。

- 本地保存账号会话；不上传 Cookie 到第三方服务器
- 多账号切换、会话保活、分组与多 Agent 群聊
- 笔记、代理池、浏览器桥接、本地 MCP 工具
- 自建零知识同步：端到端加密，口令仅保存在本地
- 桌面端（Windows / macOS）、移动端（Android / iOS）与浏览器扩展

## 去广告与定制说明

本仓库是独立的定制分支（`custom`），相对上游做了以下收敛：

- 移除应用内所有赞助商、抽奖福利、公告、交流群与「特别感谢 / 赞赏」页面及远端请求
- 移除上游 GitHub Release / API 更新检查；仅保留可选的私有同步服务更新查询
- 应用更名与重标：森罗星群 / Senluo Constellation，独立图标（星群连线意象）、bundle id 与包名
- 同步服务更名 `senluo-constellation-sync`，仅私有访问使用
- 保留 [Apache-2.0](LICENSE) 许可证与上游出处归属

上游出处：[ldjx7/multi-agent-account-manager](https://github.com/ldjx7/multi-agent-account-manager)（Apache-2.0）。上游项目自带的赞助、交流群、赞赏与官网内容与本定制版无关，已全部移除。

## 私有同步服务

同步服务位于 [`sync-server/`](sync-server)，包名 `senluo-constellation-sync`。

- 默认只监听 `127.0.0.1:8787`；请通过本机 SSH 隧道、Tailscale 或可信内网访问
- 服务端开启登录鉴权（`ALLOW_REGISTER=first_only` 或关闭注册），Cookie 同步载荷为客户端端到端加密密文
- 不提供匿名公开读写接口；不要把 `8787` 直接裸露到公网
- 应用的本地 MCP 桥接只绑定 `127.0.0.1:19732`，要求 Bearer Token

```bash
cd sync-server
BIND_ADDR=127.0.0.1:8787 ALLOW_REGISTER=first_only INVITE_CODE='<your-invite>' docker compose up -d
```

客户端构建时通过 `SENLUO_SERVER_URL` 指定私有同步服务地址（例如 Tailscale/内网地址）。

## 下载与构建

从本仓库的 GitHub Releases 获取安装包，或自行构建：

```bash
npm ci
node scripts/fetch-sing-box.mjs
npm run tauri -- build --config src-tauri/tauri.desktop.conf.json
```

Android / Windows / macOS 的 CI 构建见 [`.github/workflows/release-custom.yml`](.github/workflows/release-custom.yml)。

## 许可与归属

- 许可证：[Apache-2.0](LICENSE)
- 基于 [ldjx7/multi-agent-account-manager](https://github.com/ldjx7/multi-agent-account-manager) 的 Apache-2.0 开源工作
- 出站网络请求与隐私说明见 [PRIVACY.md](PRIVACY.md)
