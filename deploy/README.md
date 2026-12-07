# Linux/root 部署

只面向已明确授权的 root 部署。与现有 Pi 共用 `/root/.pi/agent` 的提供商登录/扩展设置；`pi --version` 必须 >=1.8.0。服务并非沙箱。已有主机使用 `/root/dsh-workspace/.tools/bin/pi`，systemd 的 HOME/PATH 必须与该环境一致。

## 布局

```
/opt/pi-pocket/releases/0.1.0/pi-pocket-server
/opt/pi-pocket/current -> /opt/pi-pocket/releases/0.1.0
/etc/pi-pocket/config.json
/etc/pi-pocket/connection-token     # 0600，至少32非空白字符
/etc/pi-pocket/admin-token          # 0600，必须不同
/etc/pi-pocket/release-public-key.pem
/etc/pi-pocket/tls/cert.pem
/etc/pi-pocket/tls/key.pem           # 0600
/var/lib/pi-pocket                  # 0700
```

从本仓库 Release 下载 APK、musl tar、manifest 与 DER 签名；先使用仓库可信公钥 `openssl dgst -sha256 -verify release-public-key.pem -signature release-manifest.sig release-manifest.json` 验签，再对照 manifest 大小/hash，不要仅信同源 SHA256SUMS。tar 必须只有常规文件 `pi-pocket-server`。检查后安装到版本目录并设置 `current` 链接。

复制示例配置并调整项目绝对路径；只允许配置内项目，不接受手机传入任意 cwd。通过 `openssl rand -hex 32` 各生成一个连接和管理员 token，妥善保存，勿输出到公开记录。

安装两个 systemd unit，执行 `systemctl daemon-reload && systemctl enable pi-pocket.service pi-pocket-update.service && systemctl start pi-pocket.service`。更新 unit 仅为启动恢复启用：无已确认的待更新任务时立即退出，不是第二个常驻进程。`TimeoutStopSec=infinity` 和 `KillMode=process` 是为了正常停止时不强制中断正在运行的 Pi；有任务时停止可能长期等待，请不要随意 kill -9。

## Cloudflare

本次使用新增独立 hostname `pi-pocket.finchina.qzz.io`，保留旧 `pi.finchina.qzz.io` 和所有其他路由。代理 DNS A 指向主机，Cloudflare strict SSL → 源站 rustls 443，Origin CA 证书只含新 hostname。没有新 Node 代理、cloudflared、Docker 或 Caddy 常驻进程。

Origin CA 不是浏览器公信证书，公网客户端经 Cloudflare 边缘公信证书访问，不能把 Origin CA 导入手机来绕过校验。不开 insecure TLS、不把 token 放进 URL。保持全区 SSL 设置不变；若原区非 strict，仅配置新 hostname 的 scoped SSL 规则，不降级其他站点。

公网 `/health` 仅返回 `{status:ok}`，API 需 bearer，更新 API 只接受 admin bearer。除 minimal health 外不要匿名暴露模型、项目、历史、版本或诊断信息。

## 管理

```sh
systemctl status pi-pocket.service pi-pocket-update.service
/opt/pi-pocket/current/pi-pocket-server update check --config /etc/pi-pocket/config.json
/opt/pi-pocket/current/pi-pocket-server update download --config /etc/pi-pocket/config.json
/opt/pi-pocket/current/pi-pocket-server update apply --confirm --target-version X.Y.Z --config /etc/pi-pocket/config.json
/opt/pi-pocket/current/pi-pocket-server update status --config /etc/pi-pocket/config.json
/opt/pi-pocket/current/pi-pocket-server update cancel --config /etc/pi-pocket/config.json
```

只接受固定仓库、兼容的更高 stable semver、正确签名/hash/架构。下载和应用由持久状态和锁串行化，下载可以早于空闲；应用在独立 oneshot 中等待空闲，切换原子 symlink，重启固定主 unit，通过私有 0600 Unix socket 做鉴权健康/info/Pi get_state 探测，失败恢复旧二进制和配置。仅保留当前和前一版本。中断应用/恢复也必须由 updater 处理，勿手工覆盖正运行的二进制。

如果需要首次配置提供商，在主机运行 `pi` 然后 `/login`；请用户自己输入凭据，不经聊天粘贴。服务启动/get_state 不要求已配置模型，但真正推理需要。

## 内存与验收

`ps -o pid,ppid,rss,args -C pi-pocket-server` 可看网关 RSS；另记 Pi/Node 子进程。空闲 TTL 后 Pi 退出，但网关继续服务。RSS 不等于 PSS、也不等于所有进程总成本。Android 用真机 `adb shell dumpsys meminfo io.github.geliya23.pipocket`，不能以桌面 CI 成功替代手机内存或交互验收。
