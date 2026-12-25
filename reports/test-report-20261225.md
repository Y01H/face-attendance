# face-attendance 软件测试报告

- 报告日期：2026-12-25（Asia/Shanghai）
- 测试对象：`C:\Users\Administrator\Desktop\face-attendance`
- 代码版本：HEAD `700600a` + 未提交工作区改动
- 被测构建：`target/face-attendance.jar`（当前工作区源码 `mvn clean package -DskipTests` 重建）
- 测试角色：软件测试工程师（白盒预检 → 用例设计 → 接口/UI 执行 → 汇总）
- 执行依据：README、`docs/third-party-feedback.md`、当前源码、上一份安全审计报告

## 1. 结论

**总体结论：不通过，当前不建议发布。**

核心功能链路已经跑通：本地 MySQL 8.0 员工管理、真实 YuNet/SFace 模型登记与比对、事件重试与跨重启持久化、管理页和实时页的真实 Chrome UI 流程均通过。当前不满足发布条件的原因是发布门禁存在明确失败项：

1. `mvn test` 退出码 1：52 项中 48 通过、3 失败、1 跳过，3 个失败均指向第三方精简报文中的 `tenantName` 与测试/协议文档不一致。
2. 根目录发行包 `face-attendance.jar` 不是当前源码的构建产物，`start.cmd` 启动的仍是旧包。
3. 两个输入异常场景返回 HTTP 500，而不是 4xx。
4. 全接口无鉴权、CORS 允许任意 Origin 携带凭据的高风险问题仍然存在，与上一份安全审计结论一致。

| 测试层级 | 执行 | 通过 | 失败 | 跳过 | 结论 |
|---|---:|---:|---:|---:|---|
| Maven 单元/集成测试 | 52 | 48 | 3 | 1 | 失败 |
| Node 前端 JS/DOM 逻辑 | 15 | 15 | 0 | 0 | 通过 |
| HTTP API + 本地 MySQL 8.0 | 53 | 51 | 2 | 0 | 失败（2 个异常处理问题） |
| 真实人脸模型登记/比对 | 9 | 9 | 0 | 0 | 通过 |
| 真实 Chrome 浏览器 UI | 21 | 21 | 0 | 0 | 通过 |
| 事件重试与重启持久化 | 3 | 3 | 0 | 0 | 通过 |
| **合计** | **153** | **147** | **5** | **1** | **可执行项通过率 96.7%（147/152）** |

> 合计为各层自动化检查项之和，部分检查点在不同层级有重叠；发布判断以失败项及未覆盖风险为准，不以总通过率代替。

### 发布必须处理

- 用当前源码重新打包并替换根目录 `face-attendance.jar`，同步更新 `SHA256SUMS`，重新做启动冒烟。
- 明确第三方精简报文的租户名称口径，并让代码、协议文档、单元测试保持一致，使 `mvn test` 恢复全绿。
- 为超限上传和非法 JSON 增加 4xx 处理（至少 413/400）。
- 对无鉴权 + 任意 Origin CORS 做出修复或书面风险接受决策；按当前安全审计结论，该项为 High 风险。

### 已通过的核心能力

- 员工查询、状态筛选、分页、改号、停用、重新启用和模板数统计，经真实 MySQL 8.0 验证。
- 真实模型完成照片登记、相同照片识别、亮度变化识别、5 个模板上限、重复模板歧义拦截、停用后立即失效。
- 管理页和实时页在真实 Chrome 中无控制台异常、无异常 4xx/5xx 接口响应。
- 事件失败重试把状态从 `FAILED` 改为 `PENDING`，重启应用后 3 条事件及该状态仍然存在。
- `mvn clean package -DskipTests` 构建成功。

## 2. 测试环境

| 项 | 实际值 |
|---|---|
| 操作系统 | Windows x64 |
| JDK | 1.8.0_241（说明：README 建议 8u452，本次环境低于建议版本） |
| Maven | 3.8.6 |
| 应用框架 | Spring Boot 2.6.6 |
| 人脸引擎 | OpenCV 4.9.0-0，YuNet + SFace |
| 被测数据库 | 本机 MySQL 8.0.30，临时库 `fa_qa_20261225_1315`（测试后已删除） |
| 本地存储 | H2 2.1.214，独立测试数据目录 |
| 浏览器 | Chrome 159.0.8154.59，headless，真实 CDP 交互 |
| Node.js | 22.14.0 |
| 应用端口 | `127.0.0.1:18090`（功能/API/UI/模型）；`127.0.0.1:18091`（事件持久化）；`127.0.0.1:18092`（安全响应头取证） |
| 测试配置 | `CAMERA_ENABLED=false`、`RECOGNITION_ONLY=true`、`THIRD_PARTY_ENABLED=false`；云库连接本机临时 MySQL |
| 云库 TLS | 未启用 TLS，`sslMode=DISABLED`；不等于云端生产环境验证 |

测试数据：14 名合成员工（12 启用、2 停用）；3 条合成考勤事件；真实模型测试使用 OpenCV 公开样例 `lena.jpg` 及亮度 1.04 倍变体，登记员工为 `QA-FACE`，对照员工为 `QA-FACE2`。临时 MySQL 库、H2 数据目录和测试进程均已清理。

## 3. 执行结果

### 3.1 Maven 单元/集成测试

命令：`mvn -B test`，退出码 `1`。

| 测试类 | 执行 | 通过 | 失败 | 跳过 | 覆盖内容 |
|---|---:|---:|---:|---:|---|
| CameraControlTest | 6 | 6 | 0 | 0 | 摄像头启停、停止中阻止重启、资源回收、POST 限制 |
| CameraFrameRateTest | 4 | 4 | 0 | 0 | 帧率统计与配置 |
| RecognitionReportingTest | 2 | 1 | 1 | 0 | 实时识别/上报、仅识别模式跳过本地写入 |
| VideoContinuityTest | 2 | 2 | 0 | 0 | 合成帧持续 MJPEG 传输，覆盖 55 秒与 60 秒边界 |
| VideoTest | 6 | 6 | 0 | 0 | 视频播放器/帧解析相关 |
| IntegrationTest | 9 | 8 | 0 | 1 | Spring 装配、页面/API 无登录访问、摄像头/云库边界、H2 兼容、第三方失败不阻塞 |
| CoreTest | 6 | 6 | 0 | 0 | 特征加解密、连续帧确认、事件去重、跨重启恢复、工位号 |
| ThirdPartyFeedbackTest | 17 | 15 | 2 | 0 | 第三方字段映射、业务确认、失败重试、事件队列 |
| **合计** | **52** | **48** | **3** | **1** | |

失败项（同一根因）：

- `RecognitionReportingTest.sameEmployeePostsOncePerVisitWithoutWritingOrReplayingAttendance`
- `ThirdPartyFeedbackTest.lanReceiverGetsEmployeeNumberResultAndStationWithoutLogin`
- `ThirdPartyFeedbackTest.recognitionOnlySendsCompactResultWithStationAndDeduplicatesContinuousPresence`

实际发送的 `tenantName` 为 `宁波霍科电器有限公司`；测试和协议文档期待 `宁波惟实智能有限公司`，导致 mock 请求断言失败及异步状态超时。

跳过项：`IntegrationTest.optionalRealPhotoExtractsFeaturesAndRejectsAmbiguousEmployees` 需要 `-Dface.testImage=<图片路径>`，本次未通过该参数执行。相同能力已由 HTTP 层真实人脸用例 F01–F09 单独验证。

环境备注：受限命令执行器中 Java 进程对已存在的 H2 文件判定不可写，`CoreTest` 的 3 个重启用例会报 `The database is read only`。在允许正常写本地文件的执行上下文重跑，`CoreTest` 6/6 通过；因此该现象归为执行器文件权限限制，不计为产品缺陷。完整结果以重跑后的 48/52 为准。

### 3.2 前端 JS / DOM 逻辑

`node src/test/preview.test.cjs`：13/13 通过。

- MJPEG 多字节边界、单块多帧、非法长度、损坏 JPEG 拦截。
- 接收/显示帧率、停顿归零、大间隔记录。
- 解码慢时只保留最新帧、停止后不绘制旧帧、服务端结束流后可重连、5 秒看门狗、清理挂起读取器。

`node src/test/live-page.test.cjs`：2/2 通过。

- `face.js` / `app.js` 按摄像头运行状态启停播放、关闭后清空画面与身份、重新开启无需刷新页面。
- 员工分页、筛选、改号冲突、停用后回退上一页、重新启用自动填入登记信息。
- 第三方错误消息仅作文本展示，不解析 HTML。
- 无 `/api/csrf` 请求。

### 3.3 HTTP API + 本地 MySQL 8.0

执行 53 项，51 通过、2 失败。响应证据逐项保存在 `evidence-20261225/api-results.json` 及对应 `Txx_*.txt`。

| 范围 | 结果 | 说明 |
|---|---|---|
| 状态与云库刷新 | 通过 | `/api/status`、`POST /api/gallery/refresh` 返回缓存可用、14 名员工 |
| 员工列表与分页 | 通过 | active/inactive/all、页码/页大小边界、超页码回退末页、非法参数 400 |
| 员工改号 | 通过 | 成功、409 冲突、404 不存在、400 非法编号，缓存实时可见 |
| 停用/启用 | 通过 | 停用后模板为 0；重新启用返回 `requiresEnrollment=true` |
| 摄像头接口 | 通过 | 禁用状态 503、GET 调启动 405 且 `Allow: POST`、帧/流 503 |
| 识别开关 | 通过 | 无认证调用 false/true 均正确返回 `enabled` |
| 登记参数 | 通过 | 空体、非法员工编号、无效图片、空白图均返回 400 |
| 人脸测试 | 通过 | 空白图返回 200、`faceCount=0`、`accepted=false` |
| 事件接口 | 通过 | 空列表、未知事件重试返回 `updated=0` |
| 错误响应 | 失败 2 项 | `T36` 上传超 8MB 返回 500；`T37` 非法 JSON 返回 500 |
| CORS / 安全响应头 | 风险确认 | 任意 Origin 被反射，凭据允许，预检允许 DELETE（见第 4 节） |
| 并发读 | 通过 | 20 个并发员工分页请求全部 200 且结果一致 |

### 3.4 真实人脸模型登记与比对

使用真实 ONNX 模型和本地 MySQL，9/9 通过。

| 编号 | 场景 | 结果 |
|---|---|---|
| F01 | 未登记任何模板时检查真实人脸 | 200，`faceCount=1`，`accepted=false`，提示暂无模板 |
| F02 | 照片登记 `QA-FACE` | 200，模板保存成功 |
| F03 | 员工列表显示登记结果 | 模板数 1，状态启用 |
| F04 | 同一照片再次比对 | 命中 `QA-FACE`，相似度 `1.0` |
| F05 | 亮度 1.04 倍变体比对 | 命中 `QA-FACE`，相似度 `0.9857830812202112` |
| F06 | 连续追加至 5 个模板 | 第 5 个保存成功，模板数 5 |
| F07 | 第 6 个模板 | 400，每人最多保存 5 个模板 |
| F08 | 第二员工登记同一张脸后比对 | 拦截，提示未知人员或匹配不明确（相似度 1、次优 1） |
| F09 | 停用重叠员工后再次比对 | 模板移除后立即恢复命中 `QA-FACE` |

上述结果只证明算法链路和阈值逻辑在该样例上工作，不代表现场识别准确率，也不证明活体或防代打卡能力。

### 3.5 真实 Chrome 浏览器 UI

21/21 通过，无控制台错误、无页面异常、无异常 4xx/5xx API 响应。截图见证据目录。

| 页面/流程 | 验证结果 |
|---|---|
| 管理首页加载 | 标题正确；显示“已连接 · 缓存可用”；显示“0 个 / 14 名员工” |
| 摄像头禁用态 | 画面遮罩显示“摄像头已禁用”，状态行显示禁用与 0 FPS，不发起视频流 |
| 员工分页 | 第 1 页 10 行、第 2 页 2 行，翻页按钮状态正确 |
| 状态筛选 | 停用筛选显示 2 行；全部显示 14 名员工 |
| 每页条数 | 改为 5 后显示 5 行、第 1/3 页 |
| 手动同步云库 | 点击“同步云端模板”，页面提示“云端模板同步完成” |
| UI 改号 | 打开编辑编号弹窗，将 `E10001` 改为 `E30001`，列表刷新；测试后通过接口恢复为 `E10001` |
| 实时识别页 | 无视频时显示“视频已关闭”和“摄像头已禁用”；状态行显示“摄像头已禁用 · 预览不限帧” |
| 画面适配切换 | “完整画面”→“铺满画面”→“完整画面”切换正常，不重启视频流 |

截图：

- [管理首页（员工表区域）](evidence-20261225/index-employee-table.png)
- [管理首页分页第 2 页](evidence-20261225/index-page2.png)
- [停用员工筛选](evidence-20261225/index-filter-inactive.png)
- [云端模板同步完成](evidence-20261225/index-refresh-success.png)
- [UI 改号成功提示](evidence-20261225/index-rename-success.png)
- [实时识别页](evidence-20261225/face-initial.png)

### 3.6 事件重试与跨进程持久化

使用独立 H2 数据目录、3 条合成事件，经本地实例验证，3/3 通过。

- 启动后 `GET /api/events` 返回 3 条事件，字段完整，不包含特征或视频数据。
- 对 `FAILED` 事件 `22222222-2222-4222-8222-222222222222` 调用 `POST /api/events/{id}/retry`，返回 `updated=1`；随后事件变为 `PENDING`、`retryCount=0`、`lastError=null`。
- 停止并重新启动同一数据目录的应用后，3 条事件仍在，已重试事件仍为 `PENDING`，重试结果跨进程保留。

证据：`events-retry.json`、`events-restart.json`。

## 4. 缺陷与风险

### BUG-01｜发布阻塞｜根目录发行 JAR 与当前源码不一致

- 期望：`start.cmd` 使用的 `face-attendance.jar` 应由当前工作区源码构建；`SHA256SUMS` 与该包一致。
- 实际：
  - 根目录 `face-attendance.jar`：`9630DDC72892819EB64FE8C641348779FEF4EDB5D63DF7C8DB9C525C9BDC8A30`，时间 2026-12-22 10:50:11。
  - 当前源码重建包 `target/face-attendance.jar`：`5C6E8BECEF91AAE3D746DD5C86034471357D6580D1D8DA3F3CCD21D27F813715`，时间 2026-12-25 13:12:58。
  - `start.cmd` 与 `scripts/start.ps1`、`scripts/start.sh` 均启动根目录 `face-attendance.jar`。
- 影响：本次通过项基于重建的 `target` 包；用户按 `start.cmd` 启动时运行的仍是旧包，当前修复未到达终端。
- 最短复现：分别对两个 JAR 计算 SHA-256，并查看启动脚本引用路径。
- 证据：`evidence-20261225/jar-hashes.txt`。
- 处理：重新构建、复制到根目录、更新 `SHA256SUMS`，再以根目录包做一次启动冒烟。

### BUG-02｜高｜第三方精简报文的 `tenantName` 与文档/测试不一致，单测红灯

- 期望：协议文档与既有测试约定精简报文包含 `tenantName=\"宁波惟实智能有限公司\"`。
- 实际：`SyncService.send()` 写死为 `宁波霍科电器有限公司`。
- 影响：`mvn test` 退出码 1，CI/发布门禁被阻断；接收端如果校验租户名称会拒收或入错租户。
- 位置：
  - `src/main/java/cn/weishi/attendance/service/SyncService.java:358`
  - `docs/third-party-feedback.md:84`
  - `src/test/java/cn/weishi/attendance/service/ThirdPartyFeedbackTest.java:104,163`
  - `src/test/java/cn/weishi/attendance/camera/RecognitionReportingTest.java:150`
- 复现：`mvn -B test`，3 个断言失败（2 个直接内容不符，1 个因工作线程断言失败导致等待状态超时）。
- 处理：由产品/接口方确认最终租户名；若代码为准，更新协议文档和 3 处测试；若文档为准，改代码。需要两侧同步修改后再宣称全绿。
- 证据：`evidence-20261225/mvn-test-unrestricted.log`。

### BUG-03｜中低｜非法 JSON 与超限上传返回 HTTP 500

- 期望：客户端输入问题应由 4xx 表示；超过 8MB 上传返回 413 或 400，非法 JSON 返回 400。
- 实际：
  - `T36` 上传 8MB+128B JPEG 到 `/api/enroll/photo`：HTTP 500，`{\"message\":\"操作失败，请检查输入或服务配置\"}`。
  - `T37` `PATCH /api/employees/number`，请求体 `{broken`：HTTP 500，同样通用报错。
- 影响：调用方难以区分服务端故障与输入错误；监控误报；自动化重试策略可能错误地重试不可恢复请求。当前管理 UI 不暴露文件上传和手写 JSON 入口，普通页面用户不易触发。
- 原因（读码）：`ApiErrors.other(Exception)` 兜底把 `MaxUploadSizeExceededException`、`HttpMessageNotReadableException` 映射为 500，没有为二者增加专门处理。
- 位置：`src/main/java/cn/weishi/attendance/controller/ApiErrors.java:61-65`。
- 复现：
  - `curl.exe -i -X PATCH http://127.0.0.1:18090/api/employees/number -H \"Content-Type: application/json\" --data \"{broken\"`
  - 使用大于 8MB 的文件调用 multipart `/api/enroll/photo`。
- 处理：增加 413/400 专用异常处理并保持前端的 JSON `message` 结构。
- 证据：`T36_enroll_file_over_8mb.txt`、`T37_malformed_json_patch.txt`、`api-results.json`。

### RISK-01｜高｜接口完全不鉴权且 CORS 允许任意 Origin 携带凭据

这是本轮确认的发布风险，不计入“功能失败”数量；README 与安全审计都指出该行为是当前设计或已知问题。

- 实际：不带 Cookie/Token 可访问 `/api/status`、`/api/employees`、`/api/events` 并调用 `POST /api/recognition/false`；`GET /api/employees` 携带 `Origin: http://evil.example` 返回：
  - `Access-Control-Allow-Origin: http://evil.example`
  - `Access-Control-Allow-Credentials: true`
  - `OPTIONS /api/employees/E10001` 预检允许 `DELETE`。
- 影响：一旦终端端口对浏览器可达，任意网页都可在用户浏览器内跨源读取员工/考勤数据或触发改号、停用、识别开关等状态变更；局域网默认放行时影响面扩大到同网段。
- 位置：`src/main/java/cn/weishi/attendance/config/ResourcesConfig.java:24-31`；`README.md:143-144`；`src/main/java/cn/weishi/attendance/controller/ApiController.java:47-48`。
- 证据：`security-headers-observed.json`；更完整的既有审计见[安全审计报告](security-audit-20261225.md)。
- 处理：启用统一认证/授权，限制 CORS 到可信管理端 Origin，默认仅监听回环地址；局域网部署要求 TLS 反向代理和访问控制。若业务要求保持无鉴权，需由产品/安全负责人书面接受风险，并限制部署网络。

## 5. 未执行与阻塞项

以下项目本轮没有真实环境条件，不按通过计：

| 项目 | 状态 | 原因 / 已做的替代验证 |
|---|---|---|
| DS-UVC-E12 真实 USB 摄像头、拔插恢复、实机驱动 FPS | 未执行 | 无硬件；摄像头启停、限帧、60 秒 MJPEG 连续性由模拟设备/合成帧测试覆盖 |
| 现场光照、多人、遮挡、真实识别准确率/误识率 | 未执行 | 只有 1 张公开样例和亮度变体；阈值需用现场员工样本校准 |
| 活体/防止照片或视频代打卡 | 不适用/未执行 | 项目明确无活体检测 |
| 第三方真实接收端 `192.168.100.202:8888` 与工位接口 `192.168.100.205:5001` | 未执行 | 本轮未访问外部/其他主机；第三方字段与重试由 mock 单测覆盖，但当前 3 个单测失败待修复 |
| 云端 MySQL 8.0 TLS、证书匹配、IP 白名单 | 未执行 | 使用本机 MySQL 8.0.30 且 `sslMode=DISABLED` |
| 跨主机访问局域网地址 `192.168.100.202:8080` | 未执行 | 仅同机验证；子网过滤逻辑由 MockMvc 单测覆盖 |
| 真实摄像头视频流 + UI 同时运行的性能/长时间稳定性 | 未执行 | 摄像头禁用；仅做 20 并发读与 60 秒合成视频管道测试 |
| 通过 `start.cmd` 启动根目录旧包 | 未执行 | 发行包过期，即使运行也不代表当前源码 |
| Maven 可选的 `face.testImage` 照片单测 | 跳过 | 未传 `-Dface.testImage`；HTTP 真实模型用例已在本次通过 |

## 6. 建议的回归顺序

1. 修复 `BUG-01`：重建并替换根目录 JAR，更新 `SHA256SUMS`。
2. 修复 `BUG-02`：确认租户名，统一代码、文档、3 处测试。
3. 修复 `BUG-03`：为上传超限、非法 JSON 增加 4xx 处理与用例。
4. 对 `RISK-01` 做修复或书面风险接受；部署文档补充仅回环、认证、CORS 白名单。
5. 在最终根目录包上复跑：`mvn test` 全绿 → 启动 `start.cmd` → 冒烟 `/api/status`、员工分页、照片登记、`/face.html` → 再执行现场摄像头、第三方、TLS 验收。

## 7. 证据索引

所有路径相对本报告目录：

- 构建与单测：[mvn-clean-package.log](evidence-20261225/mvn-clean-package.log)、[mvn-test-unrestricted.log](evidence-20261225/mvn-test-unrestricted.log)
- 前端逻辑：[node-preview-tests.log](evidence-20261225/node-preview-tests.log)、[node-live-tests.log](evidence-20261225/node-live-tests.log)
- 接口：[api-results.json](evidence-20261225/api-results.json)、[api-run.log](evidence-20261225/api-run.log)、[T36](evidence-20261225/T36_enroll_file_over_8mb.txt)、[T37](evidence-20261225/T37_malformed_json_patch.txt)
- 人脸模型：[face-results.json](evidence-20261225/face-results.json)、[face-run.log](evidence-20261225/face-run.log)
- 浏览器 UI：[ui-results.json](evidence-20261225/ui-results.json)、[browser-run.log](evidence-20261225/browser-run.log)
- 事件持久化：[events-retry.json](evidence-20261225/events-retry.json)、[events-restart.json](evidence-20261225/events-restart.json)
- 安全响应头：[security-headers-observed.json](evidence-20261225/security-headers-observed.json)、[T43](evidence-20261225/T43_cors_evil_origin_read.txt)
- 构建物核对：[jar-hashes.txt](evidence-20261225/jar-hashes.txt)
- 测试脚本：[api-tests.cjs](evidence-20261225/api-tests.cjs)、[browser-tests.cjs](evidence-20261225/browser-tests.cjs)、[face-tests.cjs](evidence-20261225/face-tests.cjs)、[setup-mysql.sql](evidence-20261225/setup-mysql.sql)

## 8. 测试后清理

- 临时 MySQL 数据库 `fa_qa_20261225_1315` 已删除。
- 测试应用进程已停止，`18090`/`18091`/`18092` 端口无监听。
- 临时 H2 数据目录、测试配置和浏览器 profile 已清理。
- 证据已汇总到 `reports/evidence-20261225/`；本报告不包含密码、Token、Cookie 或人脸特征值。
