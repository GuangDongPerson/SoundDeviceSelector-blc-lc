# Sound Device Selector

Minecraft 1.8.9 客户端（Badlion / Lunar）的音频输出设备插件。用聊天指令切换 OpenAL 端点，跟随 Windows 默认设备变化，切换过程不重载游戏、不重载资源包、不掉帧。

这是 agent 型插件：由启动器注入进程，不是独立的 mod，也不能直接拖进 `mods/`。

## 指令

| 指令 | 行为 |
|---|---|
| `/snd` · `/snd list` | 列出全部端点，第 1 项固定是「跟随系统」，当前项标注 |
| `/snd 3` | 按编号切换 |
| `/snd realtek` | 按名称或片段匹配；命中多个时要求改用编号 |
| `/snd follow` · `/snd system` · `/snd default` · `/snd 跟随系统` | 回到跟随系统 |
| `/snd info` | 当前设备、系统默认、端点数量、跟随开关 |
| `/snd reload` | 重新应用当前选择（等于手动 resync） |

越界、无匹配、多义、设备已拔出、正在切换 —— 各有单独文案，**选择保持不变**。回复语言跟随游戏语言：游戏是中文回中文，其余回英文，游戏内改语言 1 秒内生效。

`config.properties` 的 `device` / `autoFollow` 是启动器拥有的设置项：启动器写，插件只读。游戏里用 `/snd` 做的选择记在插件自己的 `data/selection.properties`，跨重启保留；在启动器设置页再次修改后，新设置优先。

## 安装

```
%LOCALAPPDATA%\Xelun\plugin\sound-device\
    SoundDeviceSelector-1.1.3.jar
    plugin.json          ← 描述符副本
    state.json           ← {"enabled":true}
    config.properties    ← 启动器写，插件只读
    data\selection.properties ← 插件记的 /snd 选择
    logs\plugin.log      ← 插件自己的诊断
```

启动客户端后，`%LOCALAPPDATA%\Xelun\plugin\sound-device\logs\plugin.log` 里应出现：

```
2026-11-29T15:10:00.000Z [sound-device] INFO starting (java 17…, dir …\plugin\sound-device, config=…\config.properties)
2026-11-29T15:10:00.000Z [sound-device] INFO bound: …Minecraft.mcSoundHandler -> …SoundManager.sndSystem
2026-11-29T15:10:00.000Z [sound-device] INFO chat language: zh_CN
```

## 构建

### 依赖

| 依赖 | 说明 |
|---|---|
| JDK 17+ | 目标字节码 `--release 8`，客户端跑在 8 和 17 上 |
| paulscode / LWJGL jar | 编译期用，不打进产物。来自客户端 `libraries` 目录 |
| BridgeTap core | 聊天 API 与日志，编译期用 |

### 环境变量

| 变量 | 缺省行为 |
|---|---|
| `BT_JAVA_HOME` | 先 `JAVA_HOME`，再 `<repo>/../../.tools/jdk-*` |
| `BT_MC_LIBRARIES` | `%APPDATA%\.minecraft\libraries` |
| `BT_CORE` | `../../BridgeTap-Compat/core/build/classes/java/main`，再 `../../Xelun-Launcher-Rust/vendor/launcher/bridgetap-agent-*.jar` |

本仓库只含插件本身，所以这三个变量通常都要手动给：

```bash
export BT_JAVA_HOME=/c/tools/jdk-21
export BT_MC_LIBRARIES="/c/Users/me/AppData/Roaming/.minecraft/libraries"
export BT_CORE=/c/work/BridgeTap-Compat/core/build/classes/java/main
python build.py
```

```bat
set BT_JAVA_HOME=C:\tools\jdk-21
set BT_MC_LIBRARIES=C:\Users\me\AppData\Roaming\.minecraft\libraries
set BT_CORE=C:\work\BridgeTap-Compat\core\build\classes\java\main
python build.py
```

产出 `dist/SoundDeviceSelector-<version>.jar`。构建末尾会校验：`plugin.json` 在根、无 `com/bridger/` 泄漏、无 `module-info.class`、`javaVersion` 缺失或非法时按 8 降级、每个 class 的 major 不超声明值、entry 类真的在包里、可选 MANIFEST 入口若存在则指向真实类、`settings` / `requires` 形状合规范、语言包键集合一致且键名全小写点分层。

## 测试

| 命令 | 覆盖 |
|---|---|
| `python test/run.py` | 99 项离线断言：指令层 17、游戏语言 13、抖动确认 8、配置持久化 20、真 OpenAL 播放与三次热切换 41 |
| `bash test/follow.sh 30` | 30 秒跟随循环，期间用 `test/audiodefault.ps1 -Set/-Restore` 真改 Windows 默认设备 |
| `python test/live_probe.py <n>` | 生成改名探针，往**运行中**的客户端注入（同名类无法在活 JVM 里替换） |

`test/audiodefault.ps1` 会真的改系统默认输出设备，用完 `-Restore` 还原。

## 几个必须这么写的地方

**设备名是 GBK 字节。** LWJGL 的 `alcOpenDevice(String)` 按 UTF-8 编码，而 OpenAL Soft 按 ANSI 码页比对，中文端点名永远匹配不上。所以走 `nalcOpenDevice(long)` 把枚举返回的原始字节直接交回去。`alcGetString(handle, 0x1005)` 对任何 handle 都回 `"OpenAL Soft"`，不能拿来校验，只认 handle 非零加 ALC 错误码。

**设备库必须定义在游戏加载器里。** `DeviceLibrary` 继承 `paulscode.sound.libraries.LibraryLWJGLOpenAL`，把它的字节当普通 class 打进 jar 会被 bootstrap 先加载然后链接不到超类。所以构建时把整个包的字节编译进 `DeviceLibraryBytes`，运行时由一个自建子加载器 `defineClass`。子加载器的查找分三段：自己的包 → 游戏加载器（解析 paulscode/LWJGL）→ 直接问 bootstrap（插件自己的 `DeviceState`）。第三段是 Lunar 必需的：`com.moonsworth.lunar.genesis.*` 不向 bootstrap 委托，缺了它就是 `NoClassDefFoundError: DeviceState`。

**切换不能重建 SoundSystem。** 它的构造函数里有一句无条件的 `snooze(200)`，`cleanup()` 还会轮询命令线程最多 5 秒 —— 只要重建系统，就永远有可感知的卡顿。所以切换拆成两段：工作线程 `prepare(name)` 开设备建上下文（旧上下文继续出声），客户端线程只做一次 `alcMakeContextCurrent` 加建通道池，旧上下文交给后台线程延迟销毁。客户端线程实测 1–5 ms。

**跟随检测不能轮询 `0x1012`。** `ALC_DEFAULT_ALL_DEVICES_SPECIFIER` 在本机 OpenAL Soft 上是加载时缓存的，系统默认切走后它能 40 秒一动不动。用 `0x1013`（全设备列表），OpenAL Soft 把当前默认排在首位，每次调用都重新枚举。

**语言按形状读。** 两个客户端的类名完全不同（BLC 是 `ave`/`avh`，Lunar 是 deobf 的 `Minecraft`/`GameSettings`），所以不认名字：从 Minecraft 实例里找一个对象，它自身带一个形如 `zh_CN` 的 String 字段。字段引用首次命中后缓存，之后每次只读两个字段。

## 目录

```
src/agent/java/com/daoke/snddev/    插件本体（bootstrap 加载）
    SoundDeviceAgent        入口 agentmain(String)
    SoundService            绑定游戏、切换、watcher、配置
    DeviceLibrary*          由构建生成，库的字节
    GameLanguage            游戏语言探测
    Lang                    两张语言表 + 切换开关
    ConfigFile              启动器配置只读与字节比对
    SelectionStore          /snd 选择在 data/ 下的跨重启保存
src/lib/java/com/daoke/snddev/library/
    DeviceLibrary           继承 paulscode 的实现，运行时定义
src/lang/*.properties       语言包（构建时另生成一份进常量表）
test/                       离线断言、跟随探针、改名注入探针
build.py                    构建与产物自检
plugin.json                 插件描述符
```

## 已知限制

- 端点枚举走 OpenAL Soft 的 `ALC_ENUMERATE_ALL_EXT`，只覆盖 Windows 的 MMDevice / DirectSound 端点。
- `/snd` 需要 `chat-commands` 插件提供路由器；缺失时日志会写一行，插件其余部分照常工作。
- 运行中的客户端无法替换同名类，改完代码要么重启客户端，要么用 `test/live_probe.py` 生成改名探针。
