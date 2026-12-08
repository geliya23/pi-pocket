# Pi Pocket 使用指南

## 安装

从 [GitHub 最新 Release](https://github.com/geliya23/pi-pocket/releases/latest) 下载 `pi-pocket-0.1.0.apk`，不要安装 CI 的 debug APK。Android 8.0+；无需 WebView 或额外伴随应用。首次安装按系统提示授权安装未知来源应用。

应用签名证书 SHA-256：

```text
34bd57083b4bfab7afb941d500a02c748c5f408693bc1210733bccea1b88df80
```

Release 同时提供精确字节签名的 manifest、DER 签名和校验和。应用以仓库内固定 P-256 公钥验证 OTA manifest，再验证下载大小、SHA-256、包名、版本和签名证书。首次下载的基线 APK 仍应来自可信 Release，校验和本身不能代替认证。

## 首次连接

1. 打开 Settings。
2. Base URL 填 `https://pi-pocket.finchina.qzz.io`，不要追加 `/api` 或 WebSocket 路径。
3. 填主机管理员私下提供的 **connection token**。
4. 需要管理服务端更新时，再填不同的 **admin token**；只聊天不必分发管理员令牌。
5. 点 **Save**。子更新页面使用已保存设置，不使用尚未保存的输入。
6. 选择 Workspace 项目、新建会话，再选择可用模型并发消息。

不要将令牌放到 URL、截图、GitHub Issue 或公开聊天。此部署明确复用主机 root 环境：配对客户端可令代理执行 root 权限任务，令牌不是文件系统沙箱。当前固定域名已改为 Cloudflare Tunnel 回源，不要求服务器公网入站端口；手机不需要安装 cloudflared、VPN 或 Origin CA。连接失败时先检查主机的 `pi-pocket-tunnel.service` 与网关状态，不要关闭 TLS 校验。

若没有可用模型，主机需先运行 `pi` 并由用户自己通过 `/login` 配置提供商；不要经聊天粘贴密钥。连接/get_state 成功不代表已经可以进行真实模型推理。

## 聊天与重连

- 支持模型选择、流式文本和工具事件、会话历史、图片附件。
- 单条最多 4 张图片，处理后的图片合计不超过 4 MiB。
- 手机断线不会主动终止主机任务。重新连接后恢复状态/历史；对接收结果不确定的消息不自动重发，以免重复执行。
- 当前为轻量预览版：文本式 Markdown；图片不做 EXIF 旋转；没有后台常驻保活。

## 检测 Android GitHub Release / OTA

Settings → **Android app update** → **Check signed stable release**。

初版安装 code=1，最新版本同为 0.1.0/code=1 时，正常显示 **Up to date (0.1.0)**，下载/安装按钮禁用。这不表示已做过一次跨版本升级；后续更高 code 的正式 Release 才会触发更新。

出现兼容的新版本后：**Download** → **Install verified APK** → Android 未知来源授权 → 返回应用再次安装 → 应用与系统双重确认。不静默安装。前台下载切后台会取消，不支持断点续传，应用进程退出后需重新检查/下载。

## 服务端受控 OTA

Settings → **Server OTA (admin)**：

1. **Check server release**，然后 **Refresh release information**。
2. 有兼容的新稳定版时 **Download**。
3. **Refresh status** 确认 `downloaded`。
4. **Apply** 并明确确认目标版本。
5. 手动刷新观察 `waitingForIdle` → `applying` → `healthy`；新版本启动/探测失败会尝试恢复为 `rolledBack`。

服务端先下载再等 Pi 真正空闲；独立 systemd oneshot 切换版本并探测。更新结束、oneshot 完全退出前不接受下一次更新操作。不会顺带升级 Pi Coding Agent。初版 0.1.0 不允许原版本覆盖或降级。

## 验收边界

GitHub 的 JVM 测试、Lint、Linux RPC 集成与真实 systemd 升级/回滚，不替代真机安装、生命周期、PackageInstaller 与 PSS 测量。首次实际手机连接和提供商推理仍需要用户设备/凭据。所有内存目标均非实测承诺；网关、Pi/Node 与合计成本应分别记录。
