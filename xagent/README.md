# XAgent — 进程内观测与触发

在 guest 进程内工作，负责三件事：

| 层 | 做什么 | 输出 |
|---|---|---|
| **B2** | 枚举 native 方法，挂锚点 | 收发接口清单 + 原始字节 + 栈 |
| **B1** | 从锚点抓栈，定位业务层方法 | 可调用的方法 + 真实参数模板 |
| **L1** | OkHttp / WebSocket / Gson | URL、POJO、schema |
| **触发** | 按 id 反射调用边界 | 在不懂协议的前提下发出真实请求 |

## 为什么用 adb forward

办公网络通常是受限网络：WiFi ADB、局域网互访、出站端口都可能被封。
`adb forward` 走 USB 上的 adb daemon，**完全不依赖网络**：

```
agent(PC) → localhost:18777 ──adb server──USB──→ device 127.0.0.1:18777
                                                            ↓
                                                 guest 进程内 ServerSocket
```

两个关键设计：

- **ServerSocket 开在 guest 进程内**。只有这样才能直接触达进程内的对象，拿到
  `thisObject`。宿主侧转发会多一次 IPC，B1 就做不了。
- **绑 `127.0.0.1`**。`adb forward` 本来就是连本地回环，绑 `0.0.0.0` 只会让同网段
  能连进来，没有收益。

socket 不受容器 IO 重定向影响：重定向拦的是 `java.io.UnixFileSystem` 的文件路径，
socket 走 `SocketImpl`，不经过那里。

## 安装

```bash
./gradlew :xagent:assembleDebug
adb install -r xagent/build/outputs/apk/debug/xagent-debug.apk

# 推配置
adb push xagent/config.sample.txt \
  /sdcard/Android/data/top.niunaijun.blackboxa64/files/blackbox/storage/emulated/0/xagent/config.txt
```

然后在 BlackBox 里：`⋮ → 软件设置 → 模块管理 → + → XAgent → 点条目启用`。
**必须先打开「启用Xposed框架」开关。** 启用后重启目标应用才生效。

## 使用

```bash
cd xagent

python3 xagent_cli.py forward      # 建立端口转发（USB 断开后需重做）
python3 xagent_cli.py ping         # 确认通了
python3 xagent_cli.py native       # B2: native 方法清单
python3 xagent_cli.py watch        # 实时看事件
```

也可以完全不用 CLI，用 `nc` 手工调试（协议是行分隔 JSON）：

```bash
nc 127.0.0.1 18777
{"id":1,"cmd":"ping"}
```

## 分析流程

### 第 1 步：看 B2 清单

```bash
python3 xagent_cli.py native
```

```
[170] com.x.net.NetCore#nativeSend([BII)V
[140] com.x.net.NetCore#nativeOnRecv([BI)V
[ 70] com.x.net.NetCore#nativeInit(Ljava/lang/String;I)Z
```

排序规则看名字和参数类型（`send`/`recv`/`byte[]` 权重高）。**这一步不需要
IDA，也不需要脱壳**——native 方法名在加固包里通常不被重命名（JNI 静态注册依赖它）。

清单里就能看出通信有几个端口、哪个是出口、哪个是回调入口。

### 第 2 步：真实操作一次，看栈

在应用里手动发一条消息，日志里会出现带栈的 B2 事件：

```
[B2] com.x.net.NetCore#nativeSend([BII)V ([BII)
      stack:
        com.x.net.NetCore#nativeSend:88
        com.x.api.RequestBuilder#execute:142     ← 依赖 HTTP 客户端实例
        com.x.chat.ChatManager#sendMessage:210   ← ★ B1 候选
        com.x.chat.ChatViewModel#onSend:77
        com.x.chat.ChatActivity#onClick:330      ← 依赖 View 树，不可用
```

**选 B1 的四个标准**：参数是 POJO、`this` 能拿到、不依赖 UI 线程、调用后能被观测。
通常是 `XxxManager` / `XxxService` / `XxxApi` 那一层。

### 第 3 步：把 B1 纳入观测

```bash
python3 xagent_cli.py anchor --id 'com.x.chat.ChatManager#sendMessage(Lcom/x/ChatMessage;)V'
```

之后再操作一次，`boundaries` 里就会出现这条，并且带上了**真实参数模板**。

### 第 4 步：触发

```bash
python3 xagent_cli.py boundaries          # 拿到 id 和模板
python3 xagent_cli.py invoke --id '<id>' --set 0 '你好'
```

`--set INDEX VALUE` 按索引覆盖顶层参数。没覆盖的沿用录制模板——
`convId`、`sessionId` 这类构造不出来的值，模板里全都有。

## 为什么"录制"是必需的

`ChatManager.sendMessage(ChatMessage)` 里的 `convId` 你构造不出来。自己 `new` 一个
`ChatManager` 也不行：它是空壳，没有连接池、没有监听注册，调用必然静默失败。

所以：

- **receiver 只能来自 hook 时捕获的 `thisObject`**（应用真实在用的那个实例，状态是活的）
- **参数只能来自真实调用的录制**

这两条决定了必须先发生一次真实操作，之后的触发才有基础。

## 实测结论（Android 14 / API 34，元宝 + F-Droid）

这一节记录实机验证的结果，包括失败的部分 —— 失败比成功更有信息量。

### 已验证可用

| 能力 | 结果 |
|---|---|
| **adb forward 通道** | ✅ `ping` 往返 `elapsedMs: 0`，USB 链路完整 |
| **多进程端口回退** | ✅ 主进程 18777，`:pushservice` 18778，插件 18779，互不冲突 |
| **B2 枚举** | ✅ 元宝 79504 类 → 200 个 native 方法，含电信 SDK 加密函数 |
| **B1 anchor** | ✅ `anchor` 后 `boundaries` 出现 `[OK]`，带 receiver + 模板 |
| **B1 事件** | ✅ 带 `thread:main` 和真实调用栈 |
| **远程触发** | ✅ `invoke` 返回 `ok:true / elapsedMs:16 / thread:main` |

### 发现的限制

**① Pine 无法 hook native 方法（死锁）。**

实测元宝：`anchoring 13 method(s), one by one` 之后**没有任何一条日志**，
anchor 线程永久挂起。应用本身还活着（UI 正常），只是那个线程死了。

两个原因叠加：
- Pine 的 native hook 需要 `ScopedSuspendVM`，容易与正在持有的锁互等
- 元宝集成了 `com.bytedance.shadowhook.ShadowHook`——一个专业 inline hook 框架，
  两个框架在同一进程抢同一段代码必然互相破坏

**所以 `anchor_native` 默认关闭。** 正解是用 `wrappers` 指令找 native 方法的
Java 包装层，或直接用 `anchor` 指定普通 Java 方法——参数/返回值一样能看到。

**② 线程归属不是可选项。**

在主线程录制 `onResume`，从通道线程触发会直接抛：
```
Must be called from main thread of fragment host
```
`invoke` 现在默认投递到主线程并等待结果（15s 超时），
传 `"thread":"current"` 可强制在当前线程执行。

这个失败很有价值：它证明机制确实调到了真实业务方法，只是线程不对。

**③ F-Droid 没有 native 方法，不适合测 B2。**

解析它的两个 dex（111263 个方法），`ACC_NATIVE` 为 0。
之前用 `grep native` 数出来的 224 是字符串常量里的 "native" 字样，不是方法标志。
纯 Java 应用只能测 L1。

### B2 枚举的实际产出（元宝）

```
[ 70] cn.com.chinatelecom.account.api.Helper#dnepmret(byte[],String)
[ 70] cn.com.chinatelecom.account.api.Helper#dneulret(byte[])
[ 30] cn.com.chinatelecom.account.api.Helper#testEncrypt(String,String)
[ 40] com.bytedance.shadowhook.ShadowHook#nativeToErrmsg(int)
[ 40] com.tencent.avlab.sdk.Xcast#errMsg()
```

注意 `ShadowHook` 的出现 —— 这本身就是重要情报：**该应用有主动 inline hook 能力**，
后续任何 hook 方案都要考虑与它共存。

## 已知限制

**① 默认关闭是有意的。** hook 的都是热方法，误开会影响所有 guest。必须显式写包名。

**② 加固壳可能让 B2 枚举为空。** 如果 dex 是运行时解密到内存的，
`DexFile` 枚举拿不到类名，日志会打 `no native methods visible`。
这时靠 L1 的 hook 点做锚点，或先用 `anchor` 手动指定类名。

**③ POJO 参数不做深拷贝。** 模板持有对象引用（原因见 `ArrayCopy` 注释）。
"录制后立即回放"没问题，但如果应用内部改了那个对象，模板会跟着变。
需要稳定模板时，用日志里 `template` 字段的 JSON 描述重新构造。

**④ 只能改顶层参数。** `--set` 按索引替换整个参数。改嵌套字段需要先把顶层参数
换成一个改好的副本——这是刻意的取舍：深层路径修改要求知道对象内部结构，
而那正是这套方案想避免依赖的东西。

**⑤ 依赖 App 在运行且会话有效。** 这既是优势（签名、重连、加密全由 App 负责，
你不用管）也是限制（不能脱离 App 独立调用，频率受限）。

## 代码结构

| 文件 | 职责 |
|---|---|
| `AgentEntry.java` | 入口；指令处理（ping/native/boundaries/invoke/anchor…） |
| `Channel.java` | adb forward 控制通道，NDJSON 协议 |
| `NativeEnumerator.java` | B2 发现：枚举 native 方法并评分排序 |
| `Discover.java` | 锚点：命中即登记 receiver + 参数模板 + 抓栈 |
| `Boundary.java` | 边界表：invoke / 参数覆盖 / 线程记录 |
| `L1Probe.java` | OkHttp 请求/响应、WebSocket 收发、Gson 序列化 |
| `ClassList.java` | 从 ClassLoader 取类名（三级退让，应对加固壳） |
| `AgentConfig.java` | 配置解析 |
| `Logs.java` / `Event.java` | 输出与事件模型 |
| `xagent_cli.py` | agent 侧客户端 |

## 指令集

| cmd | 作用 |
|---|---|
| `ping` | 连通性 + 包名/进程/pid |
| `info` | 配置、native 数量、边界数量、订阅者数量 |
| `native_methods` | B2 清单 |
| `wrappers` | 找 native 方法的 Java 包装层（绕开 native hook 死锁） |
| `boundaries` | 边界表（含是否已录到模板） |
| `events` | 最近事件，支持 `since` 增量 |
| `anchor` | 按 id 把一个 Java 方法纳入观测 |
| `invoke` | 触发调用，支持 `patch` 覆盖参数 |
| `clear` | 清空事件缓冲 |
