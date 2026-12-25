# Java USB 人脸视频考勤终端（云端 MySQL）

适配目标：海康威视 **DS-UVC-E12 标准 USB/UVC 摄像头**，JDK **1.8**、Maven **3.8.6**、Spring Boot **2.6.6**、MySQL **8.0**。Java 使用 OpenCV 4.9 的 YuNet 检测与 SFace 特征模型，CPU 离线推理，不需要虹软激活码、Python 服务或云端识别 API。发行包包括可执行 JAR、源码和两个 ONNX 模型。

**程序必须安装在插着 USB 摄像头的现场电脑上。** MySQL 可以位于云端；把整个采集程序放在云服务器上，不能直接访问现场电脑的 USB 摄像头。本项目通过标准 UVC 采集，不调用海康网络摄像机 SDK。

## 数据放在哪里

| 数据 | 主存储 | 现场电脑 |
|---|---|---|
| 员工 ID、姓名、启停状态 | 云端 MySQL 的 `fa_employee` | 同步缓存 |
| 人脸特征模板（每人最多 5 个） | 云端 MySQL 的 `fa_face_template` | 加密缓存及内存检索 |
| 仅识别模式的上报结果 | 已启用的第三方接收端 | 仅使用内存队列，无本地打卡记录 |
| 打卡模式的原始打卡事件 | 云端 `fa_attendance_event` | 先写本地 H2 持久化日志，再补传 |
| 视频帧、登记照片 | 不持久保存 | 在内存中采集、检测和提取特征 |

默认每 30 秒全量刷新人脸库。云端失联时继续使用最近一次完整缓存；缓存超过 24 小时则暂停识别。员工停用在各终端下一次成功刷新后生效，断网终端可能在缓存有效期内继续识别，按你的管理要求调整 `CACHE_TTL_HOURS`。首次启动没有缓存，需要成功同步云端后才能打卡。全量缓存和线性检索适用于小规模部署，员工很多时应按实测扩展增量同步与索引。

**已有云端数据库不一定能直接复用。** 本项目附带独立的 `fa_` 表，不会读取或修改你未知的旧表。如果已有的是照片，可以通过登记接口重新提取特征；如果已有的是虹软、ArcFace 等特征，不能直接当作 SFace 特征使用，需要原始照片重新登记，或按原有引擎改造。已有表结构、特征模型和存储格式需另行映射。

## Windows x64 部署

1. 安装 JDK 1.8（建议使用较新的 8u 更新版本，需支持 AES-256），设置 `JAVA_HOME`。运行发行 JAR 无需安装 Maven。
2. 解压到例如 `D:\face-attendance`，路径尽量使用英文；摄像头插到此电脑。先在系统相机程序验证画面，再关闭系统相机，以免占用设备。
3. 在云端 MySQL 执行 `sql/cloud-mysql.sql`。已有目标数据库时只执行建表部分；不要直接修改未知的旧人脸表。
4. 双击 `start.cmd`。首次运行只生成 `config/env.ps1`。打开该文件，填写 `CLOUD_DB_URL`、`CLOUD_DB_USER`、`CLOUD_DB_PASSWORD`。
5. 云端数据库配置终端出口 IP 白名单或 VPN 私网，并启用 TLS。默认 URL 使用 `sslMode=VERIFY_IDENTITY`，用证书匹配的数据库域名；私有 CA 需要导入运行 JDK 的信任库。
6. 再次运行 `start.cmd`，打开 **http://127.0.0.1:8080**，可直接使用，无需登录。
7. 确认“云端模板已连接”，暂停自动打卡，按第三方系统员工唯一 ID 登记每人 3～5 张正面及轻微角度照片；然后启用自动打卡。

`FEATURE_KEY` 是 32 字节随机密钥的 Base64，模板以 AES-256-GCM 加密并绑定模型版本。**同一云端人脸库的所有终端必须使用同一个 FEATURE_KEY**，第二台终端应复制已有密钥，不要使用其新生成的密钥。管理员密码和 `LOCAL_DB_PASSWORD` 可各终端不同。请安全备份配置和本地 `data/`，丢失密钥会导致原模板不能解密。不要把实际配置和 `data/` 提交到代码仓库。

默认 `CAMERA_INDEX=0`。多摄像头电脑可以改为 1、2；Windows 默认 DirectShow，不兼容时把 `CAMERA_BACKEND` 改为 `msmf` 或 `any`。拔掉摄像头后程序每 3 秒尝试重新连接。实际分辨率由相机驱动协商，默认请求 640×480；默认采用驱动帧率档位，预览不做软件限帧。

### 同一局域网访问全部页面和接口

在项目目录用 IDEA 或 `start.cmd` 启动时，Spring Boot 会读取 `config/application.properties`。当前配置 `app.face-lan-address=192.168.100.202`，同一网段（`192.168.100.0/24`）的电脑可访问 [管理主页](http://192.168.100.202:8080/)、[实时识别页](http://192.168.100.202:8080/face.html) 以及全部接口，包括摄像头启停、识别开关、员工管理、考勤事件、照片登记和比对。[本机入口](http://127.0.0.1:8080/) 仍然可用。局域网用户无需登录即可调用全部接口并修改数据。

页面使用服务器连接的摄像头。局域网内无需登录即可访问全部接口、看到实时画面和识别结果，打开视频流也会启用原有考勤上报逻辑，请只在可信网络使用。服务启动时若网卡没有配置的 IP，则只启用本机入口。IP 变化后修改该值并重启，注释掉该行并重启可关闭局域网入口。

### 不限帧测试

当前默认 `CAMERA_FPS=0`、`PREVIEW_FPS=0`，也可在 `config/env.ps1` 中明确设置：

```powershell
$env:CAMERA_FPS = '0'
$env:PREVIEW_FPS = '0'
```

`CAMERA_FPS=0` 表示不向摄像头驱动写入 FPS 请求，使用驱动协商的档位；`PREVIEW_FPS=0` 表示新帧到达后立即编码，不插入限帧等待。无新帧时编码线程挂起，避免空转及重复编码。设为正数可分别请求硬件帧率、限制预览编码帧率，例如 `CAMERA_FPS=120` 请求 120 FPS 档位，`PREVIEW_FPS=120` 限制编码最多 120 FPS；代码不再将正数封顶到 60。负数无效。修改配置后重启程序。

不指定硬件 FPS 不等于自动选择设备最高档位。若驱动默认档位较低，可将 CAMERA_FPS 设置为设备在当前分辨率/格式下支持的更高帧率，查看 `/api/camera/status` 的 `driverFps`（驱动报告）、`captureFps`（实际读取）确认结果。驱动可能忽略不支持的请求，最终以实测为准。

实时识别页与管理首页均展示四项实测数据：采集 FPS、编码 FPS、当前浏览器接收 FPS、显示 FPS。显示 FPS 统计真正解码并提交 Canvas 的帧，不是定时器次数；浏览器按 requestAnimationFrame 绘制，仍受屏幕刷新和解码能力影响。只保留最新待显示帧，慢客户端不会积压全部帧。

测软件管道上限主要比较采集、编码和接收 FPS；测观看效果再看显示 FPS。相同分辨率、JPEG 质量与运行负载下持续观察，才能进行有效比较。识别任务间隔由 `RECOGNITION_INTERVAL_MS` 独立控制。当前配置中的 1920×1080 等现场分辨率不会被本次限帧修改覆盖；实机最高 FPS 需在现场测量。

## Linux x64 部署

```bash
bash scripts/init.sh
# 编辑 config/env.sh 中的云端连接、设备 ID 等
bash scripts/start.sh
```

使用 JDK 8，授予运行用户 `/dev/videoN` 的读取权限（通常加入 video 组），默认使用 V4L2。可通过 systemd 把 `scripts/start.sh` 设为开机服务，WorkingDirectory 必须是解压目录。程序默认只监听本机；若需要从其他电脑管理，设置 `SERVER_ADDRESS` 并使用带 HTTPS 的反向代理。Mac 和 ARM 设备未作为本次验收目标。

## Maven 构建

```bash
java -version
mvn -version
mvn clean package
# 构建后复制 target/face-attendance.jar 到项目根目录
```

Java 源码兼容 1.8。验证环境使用 JDK 1.8.0_452、Maven 3.8.6。JAR 包含 OpenCV 的平台原生库和 Java 依赖；模型保留为外部文件。源码重新构建第一次需要 Maven 网络下载依赖，运行发行包不需下载模型。

## 第三方考勤联动

在当前 Windows 终端上，`RECOGNITION_ONLY=true` 和 `THIRD_PARTY_ENABLED=true` 同时生效。打开 `/face.html` 并保持实时视频连接后，后台连续确认身份即异步发送，跳过本地打卡和云端打卡备份。`/index.html` 用于登记，登记预览和摄像头登记期间暂停实时上报。两个页面共用摄像头，同时预览时登记优先。同一员工连续在场时只生成一次识别事件，离开镜头后再次入镜并确认时会再次上报。遇到无人、确认换人或暂停时，终端取消上一人的待发任务和重试。退出或重启后，内存中的上报状态会清空。

已定义第三方考勤反馈协议 1.0，包含员工信息、考勤结果、打卡时间和识别相似度。第三方按该结构提供接收接口即可对接。完整字段说明、应答规则、启用配置及接收端示例见 [第三方考勤反馈协议](docs/third-party-feedback.md)。默认 `THIRD_PARTY_ENABLED=false`，配置真实接收地址后启用。

默认请求：

```http
POST https://your-attendance.example.com/api/attendance/feedback
Idempotency-Key: <固定 eventId>
Content-Type: application/json
```

```json
{
  "schemaVersion": "1.0",
  "eventId": "22a37098-6163-4090-b627-a9bb5d441da4",
  "employeeId": "E10001",
  "employeeName": "张三",
  "deviceId": "terminal-001",
  "occurredAt": "2026-10-12T02:00:00Z",
  "punchType": "PUNCH",
  "attendanceResult": "SUCCESS",
  "recognitionMethod": "FACE",
  "similarity": 0.83
}
```

默认要求 HTTP 2xx 且响应 `{"success":true}`，省略 `success` 时接受 `{"code":200}`。实时页在业务成功或 `code=500` 时显示第三方返回的 `message`。消息为空时，成功显示“匹配成功”，失败显示“匹配失败”。无需登录、Cookie 或 CSRF。THIRD_PARTY_TOKEN 非空时附带 Bearer 鉴权头。SUCCESS 表示终端已确认身份，班次结果由第三方计算。可通过下表中的环境变量映射 JSON 字段。

| 环境变量 | 默认值 |
|---|---|
| `THIRD_PARTY_EVENT_ID_FIELD` | `eventId` |
| `THIRD_PARTY_EMPLOYEE_ID_FIELD` | `employeeId` |
| `THIRD_PARTY_DEVICE_ID_FIELD` | `deviceId` |
| `THIRD_PARTY_TIME_FIELD` | `occurredAt` |
| `THIRD_PARTY_TYPE_FIELD` | `punchType` |
| `THIRD_PARTY_SUCCESS_FIELD` | `success`（嵌套结构支持 `/data/code`） |
| `THIRD_PARTY_SUCCESS_VALUE` | `true`（如厂商要求成功码 `0` 则改为 `0`） |
| `THIRD_PARTY_SUCCESS_CODE` | 成功字段缺失时使用的业务码，留空按 `200` 处理 |

如果厂商要求自定义签名、动态 Token 刷新、不同时间格式、额外字段或查询核查接口，需要按接口文档修改 `SyncService.send()`。员工绑定使用第三方员工 ID。默认 `PUNCH_TYPE=PUNCH` 上报原始事件，由第三方计算班次；如果要求上下班标识，终端固定配置为约定值，不能通过人脸判断打卡方向。

需要本地保存和跨重启补传时，设置 `RECOGNITION_ONLY=false`。云端上传和第三方上传分别使用持久化队列，云端按 `event_id` 主键幂等插入。第三方重试保留相同事件 ID 和原始时间，采用指数退避。默认失败 12 次后进入待核查状态，大多数 HTTP 4xx 立即待核查，408/429 可重试。**接收端需要按幂等键或事件 ID 去重，避免已接收但响应丢失时重复入账。** 手动重试前先核查第三方记录。

## 识别规则与设置

| 环境变量 | 默认值 | 含义 |
|---|---|---|
| `FACE_THRESHOLD` | 0.50 | SFace 余弦相似度最低值 |
| `FACE_MARGIN` | 0.08 | 第一名与不同员工第二名的最低差值 |
| `FACE_MIN_SIZE` | 80 | 人脸框最小边长，像素 |
| `FACE_MIN_BLUR` | 45 | Laplacian 方差清晰度门槛 |
| `CONFIRM_FRAMES` | 3 | 同一身份且框重叠的连续确认帧数 |
| `RECOGNITION_INTERVAL_MS` | 350 | 识别间隔 |
| `RECOGNITION_ONLY` | true | 仅识别时跳过本地打卡和云端打卡备份，第三方上报独立控制 |
| `DEDUP_SECONDS` | 60 | 打卡模式下同一员工的去重窗口，跨重启生效 |
| `CLOUD_REFRESH_MS` | 30000 | 云端人脸库刷新间隔 |
| `CACHE_TTL_HOURS` | 24 | 离线缓存最大年龄 |

每次只允许一个人在画面内；无脸、多人、模糊、过暗、过曝或明显偏转会被拒绝。默认阈值是起步配置，须使用现场已登记员工、未登记人员及不同光照样本校准。相似度不是身份正确概率。USB RGB 摄像头 + 本项目**没有活体检测**，不能承诺抵抗照片或手机视频代打卡。需要防代打卡时应接入经过验证的活体方案或升级硬件。

## 管理 API

已移除 Spring Security。所有页面和 API 均可直接访问，POST/DELETE 等写接口不需要登录、Authorization、Cookie 或 CSRF Token；原有 `AUTH_ENABLED`、`ADMIN_USER`、`ADMIN_PASSWORD` 配置不再生效，`/login` 和 `/api/csrf` 接口已移除。

| 方法 | 路径 | 功能 |
|---|---|---|
| GET | `/api/status` | 摄像头、识别、云端、队列状态 |
| GET | `/api/camera/status` | 摄像头运行、关闭中、连接状态及帧率 |
| POST | `/api/camera/start` | 开启摄像头采集和视频编码，重复调用不重复启动 |
| POST | `/api/camera/stop` | 关闭全局视频源并释放摄像头，结束所有观看连接 |
| GET | `/api/camera/frame.jpg` | 当前 USB 视频 JPEG 帧 |
| GET | `/api/camera/stream.mjpg` | MJPEG 视频流，开启并产生首帧后可读取 |
| GET | `/api/enroll/stream.mjpg` | 登记预览，连接期间暂停实时考勤 |
| GET | `/api/face/stream.mjpg` | 实时识别预览，连接期间启用实时考勤，登记优先 |
| GET | `/api/employees` | 员工及模板数，不暴露特征 |
| GET | `/api/employees/page` | 按状态筛选并分页返回员工及模板数 |
| PATCH | `/api/employees/number` | 使用 JSON `employeeId`、`newEmployeeId` 修改单个员工编号 |
| PATCH | `/api/employees/enable` | 使用 JSON `employeeId` 重新启用员工 |
| POST | `/api/enroll/camera` | JSON employeeId/name，登记当前帧 |
| POST | `/api/enroll/photo` | multipart employeeId/name/file，照片登记 |
| POST | `/api/face/check` | multipart file，照片识别测试，不生成考勤 |
| POST | `/api/gallery/refresh` | 主动刷新云端模板 |
| POST | `/api/recognition/false` / `true` | 暂停 / 启用打卡 |
| DELETE | `/api/employees/{id}` | 停用员工并删除模板 |
| GET | `/api/events` | 最近 100 条本地打卡与同步状态 |
| POST | `/api/events/{eventId}/retry` | 核查后重新发送已失败第三方事件 |

员工分页默认查询启用员工，页码从 1 开始，每页 10 条。`status` 可用 `active`、`inactive` 或 `all`，`size` 支持 1 至 100。响应包含 `items`、`page`、`size`、`total` 和 `totalPages`。停用并删除模板后，可从 `/api/employees/page?status=inactive&page=1` 查询员工。

重新启用员工后，响应中的 `requiresEnrollment` 为 `true` 时需重新登记人脸，例如此前执行过“停用并删除模板”。同步待重试时，该字段为 `null`。

改号后，已有模板关联到新编号，识别时使用新编号。已生成的考勤记录保留原始编号。新编号已存在时返回 HTTP 409，原编号找不到时返回 HTTP 404。

### 通过接口开启和关闭视频

默认随应用自动开启摄像头。如果希望应用启动后等待接口控制，设置 `CAMERA_AUTO_START=false`，并保持 `CAMERA_ENABLED=true`。`CAMERA_ENABLED=false` 表示禁用摄像头，调用开启接口会返回 HTTP 503。

在页面中可直接调用，无需预先获取 Token：

```javascript
async function controlCamera(action) {
  const response = await fetch('/api/camera/' + action, {
    method: 'POST'
  });
  const result = await response.json();
  if (!response.ok) throw new Error(result.message || '视频控制失败');
  return result;
}
await controlCamera('start'); // 开启；连接设备和获取首帧在后台完成
// GET /api/camera/status：running=true 表示采集已启动，
// lastFrame > 0 且距当前时间不超过 1500ms 才表示已有可播放画面。
// 就绪后访问 /api/camera/stream.mjpg 播放。
await controlCamera('stop');  // 在需要关闭时调用
```

两个 POST 接口均返回摄像头状态对象，包含 `running`、`stopping`、`state`、`lastFrame` 和帧率等字段；`GET /api/status` 的 `camera` 字段也包含相同信息。`start` 成功表示已启动连接任务，不保证设备已经连接；设备不可用时状态会提示原因并自动重试。

请使用 **POST** 调用开启和关闭接口；浏览器地址栏直接打开 URL 会发送 GET，返回 HTTP 405 和“请使用 POST”的说明，不会改变视频状态。命令行可直接执行：

```powershell
curl.exe -X POST http://127.0.0.1:8080/api/camera/stop
curl.exe -X POST http://127.0.0.1:8080/api/camera/start
```

`stop` 成功后 `running=false`、`stopping=false`、`lastFrame=0`，旧 JPEG 缓存被清除，已有 MJPEG 流结束。HTML 页面会清空并隐藏视频画布，同时清除人脸框和旧身份信息，不保留最后一帧。两个页面都按 `camera.running` 控制播放：实时识别页每 400ms、管理页每 1 秒检查一次状态；收到关闭状态后停止播放，重新开启并收到视频帧后自动恢复显示，无需刷新页面。视频关闭期间没有新帧可供识别或摄像头登记，读取 JPEG 或新建视频流返回 HTTP 503。此操作影响所有观看者；仅关闭单个播放器时，客户端断开自己的流连接即可。

正常的视频流持续使用同一个 HTTP 连接，不再每 55 秒结束，也不受原先 60 秒 Web 异步超时影响。短暂无新帧时继续等待，只在视频源关闭、画面过期或客户端断开时结束。前端连接若连续 5 秒没有收到有效 JPEG，会中止卡住的请求并自动重连；手动调用关闭接口仍会清空画面并停止播放。连续性回归测试使用合成帧通过真实 HTTP 连接持续传输 62 秒，覆盖原先的两个超时点；实机驱动与现场网络仍需现场验证。

若驱动阻塞，关闭接口最多等待约 3 秒，然后返回 HTTP 503，状态为 `running=false`、`stopping=true`。服务会继续等待原采集线程释放设备，并拒绝重启以避免同时占用摄像头。轮询状态直到 `stopping=false` 后，可再次调用开启接口。启停状态只保存在内存中，应用重启后按 `CAMERA_AUTO_START` 配置执行。

## 验证范围与现场验收

附带测试覆盖：加密解密和防篡改、多帧轨迹确认、本地日志跨重启去重、失败后后续事件继续上传、HTTP 200 业务失败处理、云端快照读取/员工停用/幂等事件、缓存过期、无需登录或 Token 的接口调用、视频启停与页面清空恢复、真实模型空白帧推理。

自动化云端测试使用 H2 MySQL 兼容模式，不等于云服务上的 MySQL 8.0 实测。当前运行环境没有你的 DS-UVC-E12 实机、云端数据库地址和第三方接口，不能替你验证 USB 驱动、实际识别准确率、云端 TLS 证书和厂商业务协议。上线前应实测：摄像头索引、登记与识别、陌生人拒绝、多帧及去重、拔插恢复、断网重启补传、员工停用同步、第三方接收与原始时间保存。

## 项目文件

Java 源码位于 `src/main/java/cn/weishi/attendance/`，相应测试位于 `src/test/java` 的同名包。

| 包 | 职责 |
|---|---|
| `utils` | `FaceEngine` 负责模型加载、人脸检测、特征提取与比对，`ConfirmationGate` 负责连续帧确认，`FeatureCodec` 负责特征加解密 |
| `service` | `RecognitionService` 调度识别，`RecognitionQueue` 暂存仅识别模式的上报结果，`Gallery` 管理模板缓存，`SyncService` 负责上报 |
| `camera` | 摄像头采集、预览帧缓冲与 MJPEG 输出 |
| `controller` | HTTP 接口及错误响应 |
| `repository` | 本地 H2 与云端 MySQL 读写 |
| `model` | 员工、模板、打卡事件与第三方报文 |
| `config` | 配置读取与 Web 异步线程配置 |

`src/main/resources/static/` 存放无需 Node 构建的页面。`models/` 包含模型及授权，`sql/` 存放云端建表脚本，`config/` 是配置样例，`scripts/` 是启动和初始化脚本。打卡模式下未补传事件保存在本地 `data/`，排查上传问题时请保留该目录。

模型与依赖官方资料：

- [OpenCV 人脸检测及识别教程](https://docs.opencv.org/4.9.0/d0/dd4/tutorial_dnn_face.html)
- [YuNet 模型与 MIT 授权](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet)
- [SFace 模型与 Apache-2.0 授权](https://github.com/opencv/opencv_zoo/tree/main/models/face_recognition_sface)
- [MySQL Connector/J TLS 配置](https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-security.html)
