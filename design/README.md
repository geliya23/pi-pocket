# Native · Pi Pocket

## 规范与实现入口

- `../DESIGN.md`：从 https://stringers.io/styles/cards/native.md 原样保存，不混入本项目补充说明。
- `native-reference.jpg`：https://stringers.io/styles/refs/native.jpg 的原始参考图。
- `../android/app/src/main/res/values/native_tokens.xml`：统一浅色、几何、字号、间距、动效 Token；`values-night/native_tokens.xml` 只覆盖深色语义色。
- `NativeTheme.kt`：一次绘制蓝灰 mist 与右上局部 amber glow，提供渐变白色细边、宽而轻的阴影、24/26/28dp 玻璃面板。

原生 Android Views 无跨版本、低内存的 backdrop-filter；采用规范明确允许的 78% 浅色玻璃降级（深色 60%），不截屏模糊、不分配全屏位图、不引入 WebView/Compose 或新依赖。Android 使用设备系统 sans 与系统中文 fallback；不捆绑、仿制 SF/PingFang 字体。API 26–27 的硬件 Canvas 对形状阴影支持有限，仍保留半透明表面与明暗渐变 rim。

## 产品映射

Pi Pocket 是对话型工具，不是数据仪表盘。没有自然统计量的页面遵循 Native 的 large-title/list 分支，不添加假数字、假趋势图或无功能 tab。真实项目/会话名使用 34sp 标题，工具栏是浮动玻璃胶囊/圆形控件；对话使用 26dp 玻璃分组，工具输出 24dp，输入器 28dp。正文 17sp、说明 15sp、系统字体；正文和用户消息不染琥珀色。代码保留解析、复制、选择能力，以 well 背景区分，使用同一系统字体。设置/搜索/诊断/确认与扩展输入统一为玻璃弹窗与无边框表单行。

保留原主界面全部 28 个 View ID 与类型，保留网络、ViewModel、协议、存储、更新与媒体行为：

- 项目/会话选择、新建、名称搜索与分页、重命名、历史/分支、重新打开及同步；
- 模型能力、图片能力、服务端思考档位与可空用量统计；
- 普通消息/调整任务/后续消息、附件与移除、停止/清队列、发送回执与不确定草稿恢复；
- 命令发现、参数确认、扩展通知/组件/建议/选择/确认/输入/编辑、超时与取消；
- 加密令牌、未保存输入诊断、高级管理令牌、应用与服务端更新及安装确认。

窄屏和字体放大：空态可滚动、表单自适应高度，弹窗内容在 IME 上方限高滚动；主编辑器打开键盘时暂收起标题/连接摘要，关闭键盘后恢复，不改变连接状态。主输入器保持浮动的底部安全间距。

## 验证

```sh
python3 scripts/check_versions.py
python3 -m unittest discover -s scripts/tests -v
# Android SDK/JDK 环境：
cd android
./gradlew --no-daemon --max-workers=2 testDebugUnitTest lintDebug assembleDebug
# 隔离 API 35 模拟器（会清除测试连接配置）
bash ../scripts/android_visual_test.sh
```

静态资源契约测试覆盖精确 Native 色值、统一圆角、夜间继承、旧调色板只能引用 Token、原 28 个交互 ID/类型。现有 Android 仪器测试覆盖离线引导、未保存输入诊断、示例 Markdown/对话、深色主题及运行时协议 fixtures；真实截图由 GitHub Actions artifact 收集。示例/MockWebServer 数据不是实际推理或用户会话。构建、截图、真机和真实提供商任务是不同验证层，互不替代。此次不修改版本号、不创建发布标签、不发布 OTA。
