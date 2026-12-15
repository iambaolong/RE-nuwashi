# RE:女娲石

让微信通知栏变成「会话窗口」的 LSPosed 模块：通知里显示该会话最近的完整消息（包括自己发出的），并且可以直接在通知栏回复，回复按钮可以反复使用。

> 已适配微信 8.0.81（versionCode 3240）与 8.0.80（versionCode 3220）。微信内部类名随版本混淆变化，其它版本可能无法注入；注入失败时不会影响微信本身。

## 功能

- **对话式通知**：同一条通知按时间顺序显示该会话最近的消息，而不是只显示最后一条。
- **包含自己的消息**：在通知栏回复成功后，发出的内容也会出现在通知里。
- **直接回复**：通知上的「回复」按钮复用微信自己的车载回复通道，文字会真正发到微信对话里。
- **可重复回复**：发送后按钮保留，可以连续回复多条。
- **群聊区分**：标题显示群名称，每条消息上方显示发送人昵称。
- **未读通知不被清除**：打开微信只是进入会话列表时，微信会顺手清掉通知栏；模块会保留没点开过的会话通知，只有真正进入该会话才清除。
- **干净的会话边界**：通知被划掉（或在微信里读过被清除）后，历史清空；该联系人再来消息时从新消息开始，不会带入旧记录。

## 实现原理

模块基于 [libxposed](https://github.com/libxposed) API 102，通过 LSPosed 注入微信进程，作用域只有 `com.tencent.mm`。

### 1. 类加载器

微信 8.0.80 使用 Tinker 热修复，运行时类来自 `DelegateLastClassLoader`，而不是 LSPosed 传入的 APK 类加载器。因此：

- 框架类（`Application.onCreate`、`NotificationManager.notify`、`PendingIntent.getActivity` 等）在 base loader 上 hook；
- 微信自身的混淆类必须在 `Application.onCreate` 执行后，用 `application.getClassLoader()` 解析并 hook。

### 2. 回复通道：复用微信的车载回复

微信只在车载模式下才在通知上挂 `CarExtender` 的回复通道。模块把车载模式开关（不同版本的混淆类，如 8.0.81 的 `rv1.a` 的 `b`/`d`/`f`、8.0.80 的 `ys1.a` 的 `c`/`d`/`b`）的返回值固定为 `true`，微信便会自己创建带 `RemoteInput`（结果 key 为 `key_voice_reply_text`）的回复 action。

随后模块用自己的 **mutable 代理 PendingIntent** 替换该 action：

1. SystemUI 把用户输入通过 `RemoteInput` 回填到代理 Intent；
2. 模块的广播接收器取出文字；
3. 把结果转发给微信原本的回复 PendingIntent（`PendingIntent.send(context, 0, fill)`）。

文字最终由微信自己的 `MMAutoMessageReplyReceiver` 处理，和车载回复走同一条路径。

### 3. 没有回复通道时不动通知

如果某条通知没有车载回复通道，模块不会注入回复按钮，也不会去猜会话标识。早期版本会从 `contentIntent` 里挑一个会话标识，再反射调用 `MMAutoMessageReplyReceiver` 合成回复；但多会话共存时挑错标识就会把回复写进别的对话，因此这条路径已移除。这类通知保持微信原样，点开进入会话即可回复。

### 4. 对话式通知重建

- 以 `(tag, id)` 为键维护每个会话的消息列表；
- 新消息从通知的 `EXTRA_TITLE` / `EXTRA_TEXT` 解析：群聊按 `昵称: 内容` 拆分发送人，单聊标题即联系人；
- 自己发送的消息在发送成功后追加；
- 用 `Notification.Builder.recoverBuilder(context, 微信原始通知)` 加上 `MessagingStyle` 重建通知：
  - 头像使用原始通知的 `largeIcon`；
  - 群聊设置 `setGroupConversation(true)` 和群名作为会话标题，避免系统把最后一条消息的发送人当成标题；
  - 单聊标题缺失时从 ticker（`昵称: 内容`）中补全；
  - 显式写入 content title，防止 `MessagingStyle` 抹掉会话名；
- 每次重建前用 `NotificationManager.getActiveNotifications()` 判断原卡片是否还在通知栏：已被划掉或读掉就丢弃历史，避免旧消息泄漏到新通知里。

### 5. 结束转圈与发送失败处理
SystemUI 在应用重发同一条通知之前会一直显示回复的加载动画。模块在用户提交回复后总是重发该通知（带 `FLAG_ONLY_ALERT_ONCE`）：

- 发送成功：把这条消息加入会话历史；
- 发送失败（目标 PendingIntent 失效、接收器异常等）：只重发通知停止转圈，不写入历史，用户可再次点击回复重试；
- 重发时保留回复 action，按钮不会消失。

### 6. 保留未读通知

实测微信 8.0.80 在 `LauncherUI.onResume` 里会遍历自己的通知队列并逐条 `NotificationManager.cancel`，因此只要打开微信（甚至没进任何会话），通知栏就会被清空。模块的处理方式：

- 在 `NotificationManager.notify` 中记录每张会话通知的 `id → talker` 对应关系；
- hook `NotificationManager.cancel(String,int)` / `cancel(int)`，对「还没点开过的会话」的通知直接吞掉这次取消；
- 「已读」信号挂微信自己的两个入口：`com.tencent.mm.booter.notification.x.h(talker)`（会话未读清零时触发）和 `com.tencent.mm.ui.LauncherUI.startChatting(talker, …)`；从列表进入的聊天页不是独立的 Activity，而是 `LauncherUI` 里的一个页面，所以从最近任务回到已打开的会话时，恢复的是 `LauncherUI`。模块在点进会话时记下 talker，在 `LauncherUI` 下一次暂停或恢复时通过 `getCurrentFragmet()` 把当前页面与该 talker 绑定；之后只要 `LauncherUI` 恢复时最上层仍是这个聊天页，就视为正在查看该会话，清除对应通知。命中后按 `talker` 字符串和微信自己的规则（会话通知 id 就是 `talker.hashCode()`）双向匹配，主动取消对应通知；
- 由于通知可能由 `:push` 进程发出、而取消发生在主进程，这份 `id → talker` 状态会写入微信私有目录下的一个小文件，且每次读写都重新读盘，保证跨进程可见。

## 兼容性

| 项目 | 要求 |
| --- | --- |
| 微信 | 8.0.81（versionCode 3240）、8.0.80（versionCode 3220） |
| Android | 13 及以上（minSdk 33） |
| 框架 | LSPosed（libxposed API 102） |

### 版本适配

微信每次更新都可能重命名混淆类。模块把版本相关的类名集中为几组 profile，按顺序尝试，全部方法/字段匹配才启用：

| 用途 | 8.0.81 / 3240 | 8.0.80 / 3220 |
| --- | --- | --- |
| 车载模式开关 | `rv1.a`（`b`/`d`/`f`） | `ys1.a`（`c`/`d`/`b`） |
| RemoteInput 结果包装 | `a3.s1` | `z2.s1` |
| MMKernel / 进程 profile | `jr0.i1` / `nr0.c` | `zp0.j1` / `dq0.c` |
| 服务管理器 / 注册表 / 服务枚举 / holder / provider / holder 接口 | `dn5.n0` / `ct.g` / `ct.o2` / `com.tencent.mm.app.m0` / `dn5.y` / `fn5.a` | `fi5.n0` / `us.g` / `us.n2` / `com.tencent.mm.app.l0` / `fi5.y` / `hi5.a` |

新版本适配时，反编译新版微信，在 `WeChatReplyHook.java` 的 `GATE_PROFILES`、`RESULT_HELPERS`、`KERNEL_PROFILES`、`SERVICE_PROFILES` 顶部追加新条目即可。

## 构建

需要 JDK 17 与 Android SDK（compileSdk 37）。Release 构建前，在项目根目录创建本地 `keystore.properties`：

```properties
storeFile=/path/to/your-release.jks
storePassword=密钥库密码
keyAlias=密钥别名
keyPassword=密钥密码
```

`storeFile` 支持绝对路径或相对于项目根目录的路径。密钥库和配置文件已加入 Git 忽略规则。

```bash
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleRelease
```

产物：`build/outputs/apk/release/RE-nuwashi-release.apk`，已签名，可直接覆盖安装已发布版本。

也可用 Gradle 属性覆盖本地配置：

```bash
./gradlew assembleRelease \
  -PRELEASE_STORE_FILE=/path/to/keystore \
  -PRELEASE_STORE_PASSWORD=... \
  -PRELEASE_KEY_ALIAS=... \
  -PRELEASE_KEY_PASSWORD=...
```

或用 `-PreleaseSigningFile=/path/to/keystore.properties` 指定属性文件，键名为 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`。

## 安装与使用

1. 在 LSPosed 中安装并启用本模块，作用域勾选「微信」；
2. 强制停止微信后重新打开，保持后台；
3. 收到消息后下拉通知，即可看到会话内容与「回复」按钮。

## 已知限制

- 仅针对实测的微信版本适配；微信更新后混淆类名可能变化，此时模块静默失效，微信不受影响。
- 通知表现层由模块重建，个别 ROM 的通知样式可能与原生略有差异。
- 发送是否真正成功以微信接收器是否正常处理为准，模块无法感知微信内部的网络发送结果。

## 免责声明

本项目仅供学习与个人研究使用，与腾讯公司无关。使用第三方模块修改微信行为存在账号风控风险，请自行评估并承担后果。

## License

[MIT](LICENSE)
