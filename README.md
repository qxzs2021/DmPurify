# DmPurify

[![Release](https://img.shields.io/github/v/release/qxzs2021/DmPurify)](https://github.com/qxzs2021/DmPurify/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

一个用于 [动漫共和国](https://www.dongman.to)（Android）的 LSPosed 模块，在宿主设置页内嵌一个「净化助手」面板，提供广告拦截、界面净化、任务自动化与加固检测绕过等功能。

> **直接下载编译好的 APK**：[Releases 最新版本](https://github.com/qxzs2021/DmPurify/releases/latest)（v2.9.9 · 80KB）

本仓库开源的是**可复用的 LSPosed 模块工程架构**；针对特定宿主版本的具体 Hook 目标（类名、方法签名）仅作示例，随上游更新随时可能失效。架构设计详见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)，版本变化见 [CHANGELOG.md](CHANGELOG.md)。

## 功能

模块入口位于宿主「设置 → 关于 → 净化助手」，使用宿主的 Compose 主题渲染，风格与宿主原生页面一致。

<div align="center">
<img src="docs/screenshots/02-purify-page.jpg" width="280" alt="净化助手 - 广告/检测/净化">
<img src="docs/screenshots/01-purify-page.jpg" width="280" alt="净化助手 - 任务/其他/自检">
</div>

| 分组 | 功能 |
|---|---|
| 广告 | 秒发奖、插屏秒发奖、干掉广告遮罩 |
| 检测 | 关掉加固和检测 |
| 净化 | 跳过启动页、首次启动也跳过、隐藏「继续观看」、隐藏「免费兑换」、隐藏「SVIP 尊享」、去掉「任务」入口、隐藏「升级会员」 |
| 任务 | 自动签到、自动看视频 |
| 其他 | 阻止热更新补丁、不检查更新、提示开关 |
| 自检 | 每个 Hook 点的 REG / MISS / FIRE / FAIL 四态实时展示 |

## 特性

- **零存储权限**：配置、日志、状态报告全部写入宿主私有目录 `filesDir/`，不依赖 MMKV、公共存储或 MediaStore。
- **多进程安全**：区分主进程与子进程，只在主进程装依赖 Context / 写文件 / UI 的 Hook。
- **状态不说谎**：Hook 分「已注册 / 已触发 / 失败 / 缺失」四态，避免"一片绿但功能没生效"。
- **失败可重试**：每个子 Hook 独立成功标志 + `ClassLoader.loadClass` 门铃懒加载补装，只补失败的，不重复安装成功的。
- **高性能读配置**：不可变 volatile 快照 + 后台刷新，Hook 读配置零锁零拷贝零磁盘 IO。
- **离线可复现构建**：不依赖 Gradle，`build.sh` 一条命令完成 javac → d8 → aapt2 → zipalign → apksigner。

## 编译

依赖：

- JDK 21+
- Android SDK：build-tools 36.0.0、platform android-36
- Python 3
- Git Bash / MSYS2（需要 `cygpath`）

Xposed API 82 已随包提供于 `libs/api-82.jar`。工具链路径优先读环境变量（`JAVA_HOME`、`ANDROID_SDK_ROOT` / `ANDROID_HOME`、`PYTHON`、`XPOSED_API_JAR`），其次探测常见安装位置。

```bash
cd purify
bash ./build.sh
# 产物：out/动漫净化助手-DmPurify-2.9.9.apk
```

若未放置签名密钥，构建脚本会自动生成一份临时调试密钥（可用 `DMPURIFY_KEYSTORE` 指定自己的 keystore）。

## 安装

1. 安装编译出的 APK。
2. 在 LSPosed 中启用模块，勾选目标宿主的作用域。
3. 重启宿主，进入「设置 → 关于 → 净化助手」。

## 项目结构

```
.
├── AndroidManifest.xml      # 模块清单
├── assets/xposed_init       # 模块入口类声明
├── libs/api-82.jar          # Xposed API 82
├── src/                     # Java 源码
│   ├── Init.java            # 模块入口，Hook 安装调度
│   ├── HookKit.java         # Hook 状态上报（REG/MISS/FIRE/FAIL）
│   ├── HostSettingsHooks.java # 设置页内嵌 UI
│   └── core/                # 配置、日志、状态等基础设施
├── res/                     # 资源
├── build.sh                 # 离线构建脚本
├── docs/ARCHITECTURE.md     # 通用工程架构说明
└── docs/screenshots/        # 界面截图
```

## 免责声明

本项目仅用于个人学习、研究与软件测试，供 Android 逆向与 LSPosed 模块开发的技术交流。项目不含针对任何服务的攻击、绕过付费或牟利功能。使用第三方 Hook 可能违反相应软件的使用条款，由此产生的一切后果由使用者自行承担。

## License

[MIT](LICENSE)
