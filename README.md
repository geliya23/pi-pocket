# Pi Pocket

轻量原生 Android 客户端 + Rust Pi RPC 网关。Android Views / Kotlin，不包含 WebView、Compose 或常驻后台保活；Rust 单线程 Tokio，把已有 Pi Coding Agent 的 JSONL RPC 转为 HTTPS/WSS。

- [下载稳定版 APK](https://github.com/geliya23/pi-pocket/releases/latest)
- [GitHub Actions 构建](https://github.com/geliya23/pi-pocket/actions)
- [原生客户端说明](android/README.md) · [协议](PROTOCOL.md) · [部署说明](deploy/README.md)

## 连接

1. Android 8.0+ 安装签名 APK；允许浏览器/文件管理器安装来源。首次安装同样需要系统确认。
2. 打开 Settings，输入 `https://pi-pocket.finchina.qzz.io`、连接 token。服务端管理 token 可选，单独保存，用于服务器更新。
3. 选择项目、新建或恢复会话。点击 Model 选择服务端已登录的模型。图片会先缩放再上传。
4. 手机断线不终止服务端任务；重连补状态，不自动重发不确定是否已接收的 prompt。

连接 token 和管理 token **不会写进 APK 或公开仓库**。Android Keystore 加密本地保存；换设备需要重新输入。

> 本次部署按用户明确选择复用 root。手机控制的 Pi 任务拥有 root 能力。Token/TLS 不构成文件沙箱；只给可信设备配对，不要公开 token。建议仅上传/运行可信项目，并关注 Pi 的扩展信任提示。

## 更新

客户端设置中检查 GitHub Release，验证精确 manifest 字节的 ECDSA P-256/SHA-256 签名、文件大小/SHA256、包名、版本、Android SDK、协议和 APK 证书，再通过 PackageInstaller 请求用户确认安装。不能静默安装。

服务器更新需要独立管理 token：检查→下载→明确确认应用。下载不打断当前任务；应用等待 `agent_settled` 和命令队列排空，经单次 systemd updater 切换版本、健康/RPC 探测，失败回滚。没有第二个常驻更新进程，不自动升级 Pi。

`vX.Y.Z` 标签触发双平台构建和签名发布。VERSION、VERSION_CODE 和 Cargo 版本需同步；正式 APK 始终使用同一 PKCS12 证书。首次安装只信任本仓库 Release，不使用 Debug APK 作为 OTA 基线。GitHub 私钥 Secrets 不进入构建产物。

## 构建与测试

Rust 和 Android **都由 GitHub Actions 编译**。目标主机只下载产物，不安装 Rust/JDK/SDK。CI 运行 Rust fmt/clippy/tests + musl release；Android JVM 单元测试/lint/assemble；Python 发布工具测试。Release 工作流运行签名 APK 构建，核对证书和包版本后签 manifest，完整上传后才公开 Release。

本地可运行不需要编译器的检查：

```sh
python3 scripts/check_versions.py
python3 -m unittest discover -s scripts/tests -v
# 已部署服务、连接 token 文件路径；不输出 token
node scripts/smoke.mjs https://your-host /private/connection-token /private/admin-token
```

源代码可审计；GitHub Actions 固定到明确 action commit，Cargo.lock 和 Gradle distribution 校验值锁定依赖基础。第三方包和编译器仍属于供应链信任范围。

## 验证边界

原生设备安装/旋转/后台恢复/图片 EXIF 和 PackageInstaller 的系统交互必须真机验证。无提供商登录时只能验证真实 Pi RPC 启动/get_state/模型列表，不能宣称成功推理。内存目标是网关空闲约 10–15 MiB、文本场景 Android Release PSS 约 80–100 MiB；它们不是测量结论或上限承诺，Pi/Node、TLS 和 Android 需分项实测。

测试证据分层，互不替代：

- JVM/Rust 单元测试与 fake-Pi 桥接测试：协议解析、边界和队列语义，不代表模型可用。
- Android 模拟器中的 MockWebServer 测试：真实 Activity/ViewModel/WebSocket 和原生控件交互；截图明确标为 fixture，不代表真实服务或推理。
- `node scripts/native_ui_acceptance.mjs --pi-command /absolute/path/to/pi`：用全新独立配置启动实际 Pi 1.8.0，只加载无副作用的验收扩展，验证九种 UI 方法的回调、取消和清空；不继承提供商凭据、不调用模型。
- `node scripts/native_bridge_ui_acceptance.mjs --server-command /absolute/path/to/pi-pocket-server --pi-command /absolute/path/to/pi`：启动独立临时 Rust 网关和真实 Pi，验证九种 UI 方法、原始请求 ID、独立回执、快照、取消及 `handled` 后权威空闲状态；无模型调用，进程组结束后才报告通过。
- `scripts/real_task_acceptance.mjs`：需单独配置隔离临时网关并显式传 `--allow-inference`，实际读取随机挑战、修改文件、运行受限任务并核对最终答复；默认拒绝推理且不重试不确定任务。只有这层通过才记为真实模型任务成功。

当前源码已接入原生 CommonMark 文本样式和鉴权图片引用；HTML 仅显示字面文本，Markdown 远程图片不自动加载，外部链接须确认主机名。会话名称搜索、模型能力／服务器可用思考档位、可空用量统计及分支绑定历史均有界处理。源码实现与 CI 验收不等于正式发布；稳定版以 Release 为准。
