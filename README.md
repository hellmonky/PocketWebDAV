# 口袋 WebDAV

Android 手机上的通用只读 WebDAV 服务，通过手机热点或同一局域网共享多个授权目录。面向各类支持 WebDAV 的设备和客户端，可通过播放器、图片查看器、文件管理器或电脑浏览器读取文件。支持 Android 8.0 及以上版本。

## 使用

1. 按下方构建步骤生成 APK 并安装；使用相同签名可覆盖安装旧版并保留目录与账号。
2. 在配置页面点击「添加共享目录」，通过系统文件选择器授权目录；重复操作可添加多个目录。每项显示完整路径和对应的 WebDAV 目录名，可单独移除。
3. 设置用户名、密码和端口，点击标题右侧「开始共享」。首次使用默认账号 `webdav`，密码随机生成，端口为 `8080`；升级保留已有账号。
4. 进入共享页面后查看地址和账号。客户端连接手机热点，或与手机加入同一 Wi-Fi。需要开启热点时可直接打开热点设置，再返回刷新地址。
5. 在支持 WebDAV 的客户端添加服务器，或者点击「连接二维码」供客户端扫描。多个网卡地址可分别选择并生成二维码。

| 配置项 | 填写内容 |
| --- | --- |
| 类型 | WebDAV |
| 协议 / SSL | HTTP / 关闭 SSL |
| 主机 | 应用显示的手机 IPv4 地址 |
| 端口 | 应用设置的端口，默认 `8080` |
| 路径 | `/` |
| 用户名、密码 | 共享页面显示的账号 |

根路径 `/` 下列出所有共享目录，例如 `/Movies/` 和 `/Pictures/`。名称重复时自动加后缀，已有目录名保持稳定。**升级后原有文件的 URL 增加目录前缀，请在客户端重新浏览根目录。**

二维码内容是经过 URL 编码的 `http://用户名:密码@手机IP:端口/`，包含连接地址和认证信息。二维码下方显示同一个完整字符串，可选中复制。扫描器可提取内容；是否自动导入 WebDAV 配置、使用地址中的账号登录取决于客户端。也可使用「复制地址」与「复制配置」手动配置。请仅向可信设备展示二维码。

共享状态以「项目／累计或数量／当前速率」三列表格显示总流量、发送、接收、请求数、进行中的传输和共享目录数，再以独立卡片列出已连接设备，显示设备图标、IP、状态与客户端数量。同一 IP 上的多个应用合并为一台设备。点击整张卡片查看其独立流量表格、客户端标识、请求数量、活跃请求和最近访问，并点击「禁用设备」或「启用设备」。禁用会中断当前传输并拒绝该 IP 的后续访问；禁用设备保留在单独列表中，方便重新启用。禁用设置在重启应用与共享后保留。

详细访问记录通过「详细日志」查看，不在主页直接展示。点击顶部「关闭共享」后返回目录与账号配置页面。服务启动后可以切到其他应用或锁屏；通知栏也可停止共享。部分手机需要允许后台运行并关闭热点自动关闭。开机、强制停止或进程被终止后不自动恢复共享，重新打开应用并开始即可。

## 功能和边界

| 功能 | 实现 |
| --- | --- |
| 多目录授权 | Android SAF 系统选择器逐个授权，保留只读权限 |
| 完整路径 | 本地存储显示真实完整路径；无法提供物理路径的文档提供器显示完整授权 URI |
| 多目录共享 | 虚拟根目录挂载各授权目录；只访问授权目录及其子目录 |
| 目录浏览 | `PROPFIND`，Depth `0` / `1`；支持 `allprop`、`propname`、指定属性及 `include` |
| 播放与拖动 | `GET`、`HEAD`；单个 HTTP 字节范围、后缀和开放范围；64 位偏移 |
| 浏览器访问 | 需账号认证的 HTML 文件列表，支持中文、空格和 `+` 文件名 |
| 鉴权与二维码 | HTTP Basic，必填账号密码；本地 ZXing 生成二维码，无联网依赖 |
| 后台运行 | `connectedDevice` 前台服务、通知停止入口、服务期间的 CPU 唤醒锁 |
| 服务发现 | DNS-SD / mDNS `_webdav._tcp.` 广播，同时提供直接 IP 地址 |
| 设备与流量 | 按 IP 汇总，同 IP 多应用合并；主页显示总量，设备详情显示独立流量 |
| 设备访问控制 | 按 IP 禁用／启用；禁用中断现有连接并拒绝后续访问，规则持久保存 |
| 日志 | 独立页面显示最近 200 条记录；新一轮共享重置记录和统计 |

- WebDAV 使用 HTTP 短连接；「已连接」表示最近 60 秒有获准的已认证访问或仍在传输。设备按服务实际看到的 IP 识别，不查询热点关联设备；IP 变化后按新设备处理。共享同一出口 IP 的客户端会合并。
- 总流量为本轮所有设备获准认证访问的发送正文加接收正文，包含已断开设备的累计值。统计包括目录响应和请求体，不含 HTTP 头及未认证／已禁用请求的提示正文；只读服务的接收量通常较少。每次开始共享重置统计，禁用规则仍保留。
- 自动发现取决于热点的组播转发及客户端支持。手动填写地址是通用连接方式。
- 地址来自实际网卡，不固定假设热点网关。热点隔离、VPN、防火墙策略可能限制客户端访问。
- Android 11 及以上通常不允许授权内部存储根目录、整个 `Download` 根目录、`Android/data`、`Android/obb`；请使用可选位置的子目录。
- 仅支持浏览和读取；`PUT`、`DELETE`、`MOVE`、`COPY`、`MKCOL`、锁定及属性写入返回 `405`，不提供可写 WebDAV。
- Depth 缺省或 `infinity` 返回 RFC 4918 的有限深度错误。客户端应使用 `Depth: 0` 或 `1`。
- 同时最多处理 8 个连接，超过上限关闭连接；单目录最多列出 10,000 个条目。
- 请求头上限 32 KB，请求体上限 64 KB，不接收 chunked 请求体。响应按 128 KB 块传输。
- 60 秒无进展的连接会关闭；正常传输的长视频不受总时长限制。
- 文档提供器无法定位或提供大小时可完整流式读取，但不保证视频拖动。
- 文件不会完整读入内存；Range 使用独立文件描述符定位，共享期间应避免改写或移动正在读取的文件。
- HTTP 不加密，适用于可信热点或局域网。账号保存在应用私有设置中，Android 备份已关闭；日志不记录密码、Authorization 请求头或查询参数。

## 设计框架

### 分层与组件职责

数据路径：局域网 WebDAV 客户端 → 手机 HTTP 服务 → 虚拟根目录中的授权目录 → 原文件字节流。手机负责目录授权和文件访问，客户端负责播放、图片展示与文件使用。

`app` 承担 Android 界面、配置持久化、前台服务和 SAF 存储适配；`core` 承担独立于 Android 框架的 HTTP、WebDAV、目录挂载与传输逻辑。热点配置由系统完成，应用提供设置入口和实际网卡地址；直接 IP 连接与 DNS-SD 广播分别工作。

| 组件 | 职责 |
| --- | --- |
| `MainActivity` / `Ui` | 配置与共享页面、固定共享开关、统一表单和连接信息、流量表格与设备卡片 |
| `DeviceActivity` | 指定 IP 的独立流量、客户端、请求信息与启用／禁用操作 |
| `ShareConfig` / `SharedFolder` | 多目录 URI、完整路径、稳定挂载名、账号保存及旧配置迁移 |
| `ConnectionQr` | 使用本地 ZXing 生成带 URL 编码账号的连接二维码 |
| `LogsActivity` | 独立页面查看最近 200 条访问日志 |
| `WebDavService` | 前台通知、异步启动、唤醒锁、DNS-SD、停止与资源释放 |
| `SafResourceStore` | DocumentsContract 查询、只读文件描述符与定位读取 |
| `ResourceStore` | 协议层节点、元数据和读取接口 |
| `MultiShareStore` | 虚拟根目录挂载与底层节点 ID 隔离 |
| `WebDavServer` | TCP 接入、有限并发、请求解析、响应传输、IP 访问门禁与认证后的流量回调 |
| `DavHandler` / `Propfind` | 鉴权、方法路由、目录协议、Range 和条件请求 |
| `ServerState` | 按 IP 合并的设备快照、流量、日志与持久化禁用规则，不持有 Activity |

### 目录授权与文件传输

所有目录始终挂载到虚拟根目录，即使只选择一个目录。内部 ID 由独立挂载 ID 与提供器节点 ID 组成，底层读取直接委托原存储，不增加文件复制。旧单目录配置迁移为目录列表时保留 URI 权限、账号与挂载 ID。

URL 按组件解码后逐级查询授权目录内的实际子节点，不把客户端输入当作磁盘路径或文档 ID；拒绝父目录、编码分隔符、控制字符和歧义路径。浏览器目录列表转义文件名并限制活动内容；XML 请求拒绝 DTD 和外部实体。

文件描述符可定位且长度已知时使用 `Os.lseek` 定位到 Range 起点，以 64 位偏移读取。每个请求持有独立描述符，最多发送指定范围的字节，并发读取不共享文件位置。不可定位或未知大小的来源使用完整流式响应并声明不支持 Range。条件请求由协议层处理，`If-Range` 决定返回指定范围或完整内容。

`GET`、`HEAD`、`PROPFIND` 和 `OPTIONS` 均要求账号密码。每个连接处理一个请求后关闭；文件按 128 KB 块传输，完成、中断或停止时关闭描述符。

### 设备、流量与访问控制

认证与 IP 门禁通过后记录设备，正文读写按块更新流量。同 IP 的多个 User-Agent 合并在设备详情中，设备统计与总统计共享同一组传输事件。实时速率按相邻快照的字节增量和时间间隔计算。

主页仅列出已连接设备，并单独保留已禁用设备的入口。普通历史设备记录按容量回收，活跃及禁用设备保留；总累计值独立保存，设备记录回收不减少总量。新一轮共享重置流量和日志，保留禁用规则。

禁用列表保存于应用私有设置，服务绑定端口前加载规则。请求认证后检查 IP；禁用请求返回 `403`，不读取正文或打开文件。准入与禁用共用锁，禁用操作关闭该 IP 的现有连接；启用仅放行新请求，已中断传输由客户端重新发起。界面调用传输控制时不持有状态锁，避免与回调互相等待。

日志记录方法、去掉查询参数后的路径、结果与 IP，只在独立日志页面展示。

### 界面设计与生命周期

页面仅展示操作、状态与必要数据，操作说明集中在 README。`Ui` 统一实现表单行、连接信息行、并排操作、返回栏、流量表格和设备卡片，主页与设备详情复用同一套组件。

| 区域 | 设计 |
| --- | --- |
| 固定标题栏 | 标题与状态左对齐，共享开关位于右侧并垂直居中；标题栏位于 ScrollView 外，滑动时保持固定 |
| 配置页面 | 显示目录挂载名和完整路径；用户名、密码、端口的下划线一致，密码图标位于同一输入区，下划线延伸至图标下方 |
| 连接信息 | 地址、网卡、用户名、密码采用统一标签和值列；密码显隐按钮在行内，长地址和账号允许换行 |
| 连接二维码 | 位图与下方可选中的完整连接文本使用同一份 `ConnectionQr.payload`；特殊字符按 URL 编码，弹窗内容可滚动 |
| 热点与后台运行 | 保留区域标题，热点设置与后台设置按钮并排排列 |
| 共享状态 | `TrafficTable` 以「项目／累计或数量／当前速率」三列展示流量和服务计数，主页与设备详情复用并随快照更新 |
| 设备卡片 | 设备图标、IP、状态、客户端数量和进入箭头，统一边缘与间距；整张卡片可点击并提供反馈，以按钮语义支持无障碍操作，列表按 IP 稳定排序 |
| 日志入口 | 「详细日志」使用蓝底白字，进入独立页面查看记录 |

1. 配置目录与账号，点击「开始共享」；运行期间禁止修改连接配置。
2. 启动前台通知，后台线程检查目录权限后绑定端口，获取 CPU 唤醒锁并发布 DNS-SD。
3. 进入共享页面，开关切换为「关闭共享」，状态显示「共享中 · 等待连接」；有设备活动时显示已连接设备数。
4. 切换应用、界面关闭或锁屏不主动停止服务。前台服务类型为 `connectedDevice`，用于向外部网络设备传输文件。
5. 关闭共享时释放监听端口、连接、线程池、广播与唤醒锁，返回配置页面。服务采用 `START_NOT_STICKY`，进程终止后需用户重新开始。

## 项目结构与构建

```text
.github/     GitHub Actions Release 工作流
app/         Android 界面、多目录配置、二维码、目录适配与前台服务
core/        HTTP / WebDAV / Range、虚拟目录挂载与传输控制
gradle/      Gradle Wrapper
README.md    使用说明、能力边界与设计框架
```

准备 JDK 17、Android SDK Platform 36 和 Build Tools 36，设置 `ANDROID_HOME`，执行：

```sh
./gradlew :app:deliverDebug
```

命令构建应用并在 `releases/` 生成 `pocket-webdav-1.0.0-debug.apk` 与 `SHA256SUMS`。构建中间产物与缓存保存在系统临时目录。调试包采用调试签名，可直接安装。

通过 USB 安装到已开启 USB 调试的手机：

```sh
adb install -r releases/pocket-webdav-1.0.0-debug.apk
```

### Release 构建

```sh
./gradlew :app:deliverRelease
```

`deliverRelease` 会先运行协议测试和 Lint，再构建并签名 release 变体，在 `releases/` 生成：

| 文件 | 架构 |
| --- | --- |
| `pocket-webdav-1.0.0-arm64-v8a.apk` | 64 位 ARM |
| `pocket-webdav-1.0.0-armeabi-v7a.apk` | 32 位 ARM |
| `pocket-webdav-1.0.0-universal.apk` | 通用包（全部 ABI） |
| `SHA256SUMS` | 全部 APK 的 SHA-256 校验和 |

当前应用没有 `.so` 原生库，因此各 ABI APK 的内容实际相同；引入 native 依赖后，ABI 拆分会自动裁剪各 APK 的原生库。普通手机优先安装 `universal`，也可按 CPU 架构选择对应包。

### 签名配置

Release 构建优先读取仓库根目录下不提交的 `keystore.properties`：

```properties
storeFile=release.keystore
storePassword=你的密码
keyAlias=pocket-webdav
keyPassword=你的密码
```

也可以使用 `ANDROID_KEYSTORE_FILE`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD` 环境变量。缺少完整配置时构建会回退到 debug 签名并打印警告；debug 签名可以安装测试，但不同环境生成的调试密钥可能不同，不适合长期覆盖升级。

### GitHub Actions 自动发布

推送 `v*` 标签会触发 `.github/workflows/release.yml`：

```sh
git tag v1.0.0
git push origin v1.0.0
```

工作流构建 ARMv7、ARM64 和 universal 三个 APK、校验 `SHA256SUMS`、上传构建产物，并创建或更新对应的 GitHub Release。也可以在 Actions 页面手动运行 `Release APKs`，填写发布标签；标签留空时只生成构建产物，不创建 Release。

正式发布前，在仓库 Secrets 中添加以下四项即可使用自有 release keystore：

| Secret | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | `base64` 编码的 keystore 文件 |
| `ANDROID_KEYSTORE_PASSWORD` | keystore 密码 |
| `ANDROID_KEY_ALIAS` | key alias |
| `ANDROID_KEY_PASSWORD` | key 密码 |

示例（在本地生成并上传，keystore 不要提交）：

```sh
keytool -genkeypair -v -keystore release.keystore -alias pocket-webdav \
  -keyalg RSA -keysize 4096 -validity 10000
base64 < release.keystore | tr -d '\n' | gh secret set ANDROID_KEYSTORE_BASE64
gh secret set ANDROID_KEYSTORE_PASSWORD
gh secret set ANDROID_KEY_ALIAS
gh secret set ANDROID_KEY_PASSWORD
```

未配置 Secrets 时，工作流仍会使用 debug 签名发布，Release 说明中会标记该构建不适合正式分发。

仓库保留源码、构建配置与 README。APK、构建缓存、IDE 设置、本地 SDK 路径、keystore 和 `keystore.properties` 由 `.gitignore` 排除；Gradle Wrapper JAR 必须保留。

## 连接排查

| 现象 | 检查方法 |
| --- | --- |
| 无法自动发现服务器 | 直接添加显示的 IP、端口和 `/` |
| 地址连接超时 | 确认客户端与手机同网段且服务运行；试其他地址；检查 VPN、热点隔离 |
| `401` | 检查 Basic 鉴权支持与账号密码 |
| `403` | 检查设备是否被禁用、目录授权是否有效；PROPFIND 使用 Depth 0 / 1 |
| `404` | 从根目录重新浏览，确认目录前缀和文件是否移动 |
| `503` | 文档提供器不可用或目录过大；优先选择手机本地目录 |
| 图片或文件无法打开 | 检查客户端 WebDAV 与文件格式支持 |
| 能浏览但不能播放 | 检查客户端支持的视频编码；先用普通 MP4 复测 |
| 不能拖动 | 使用支持随机读取的本地文件来源 |
| 锁屏后断开 | 允许后台运行，关闭热点自动停止与省电限制 |
| 扫码没有自动添加服务器 | 从扫码结果提取地址和账号，或使用复制连接配置 |

## 参考

- [Android：目录授权](https://developer.android.com/training/data-storage/shared/documents-files)
- [Android：前台服务类型](https://developer.android.com/develop/background-work/services/fgs/service-types)
- [Android：网络服务发现](https://developer.android.com/develop/connectivity/wifi/use-nsd)
- [RFC 4918：WebDAV](https://www.rfc-editor.org/rfc/rfc4918)
