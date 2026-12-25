# face-attendance 本地项目安全审计报告

- 报告日期：2026-12-25
- 审计对象：`C:\Users\Administrator\Desktop\face-attendance`（Java 8 + Spring Boot 2.6.6，USB 人脸考勤终端；云端 MySQL 人脸库 + 本地 H2 缓存）
- 审计方式：白盒源码审计 + 本机动态验证（`127.0.0.1:18080`、`127.0.0.1:3306`）
- 审计角色：`vuln-scan`
- 范围约束：仅本机项目与 `127.0.0.1` 本地端口；按任务要求**未向 `192.168.100.202` 或任何外网主机发包**，未使用 FOFA/VPS。涉及 `192.168.100.x` 的结论均为代码/配置级。

## 1. 概览

| 项目 | 结果 |
|---|---|
| 审计资产 | `127.0.0.1`（端口 18080 HTTP 应用、3306 MySQL） |
| 确认漏洞 | 4 条：3 High、1 Medium |
| 已落库 HTTP 证据 | 5 条（vuln 1 三条、vuln 2 两条） |
| 已落库攻击步骤 | 6 条 |
| 当前得分 | **50 分**（`db-credential`，MySQL 管理员账号登录，经 `redteam_chain_add` 记分） |
| 业务源码改动 | 无（仅新增 `runs/`、`reports/`；Maven 重新构建到 `target/`） |
| 测试完成状态 | 应用已停止，`127.0.0.1:18080` 无监听 |

**结论：** 该项目在“移除 Spring Security”后，全部管理与数据接口对任何可达客户端完全开放；当前源码的 CORS 又允许任意来源携带凭据跨源读写。默认 `config/application.properties` 还会在 `192.168.100.202:8080` 向同网段开放全部接口。此外，本机云端 MySQL 的 `root` 口令为仓库示例默认弱口令且明文保存在 `config/env.ps1`，实测可管理员登录并看到库内数据。

> **构建物与源码不一致（重要）：** 根目录 `face-attendance.jar` 构建时间为 2026-12-22 10:50:11，而源码在之后仍有修改（`ResourcesConfig.java` 14:07、`FaceLanConfig.java` 14:14、`face.js` 11:49、`SyncService.java` 12-24 15:22 等）。本报告的动态结论基于用当前源码重新构建的 `target/face-attendance.jar`（SHA-256 `36894FA877E892B367EC92027DBEF46C6DC7B9B0C94B16121617BEF652796F8F`）。根目录旧 JAR 的 CORS 行为更严格（预检返回 403、无 ACAO）。详见第 4 节。

## 2. 漏洞清单

| 编号 | 严重级 | 标题 | 位置 | 状态 | 库内 vuln_id |
|---|---|---|---|---|---|
| V-01 | High | 管理 API 完全未鉴权：未授权读取员工/考勤数据并修改识别与上报状态 | `controller/ApiController.java:102-440`、`controller/FaceViewController.java:41`、`README.md:143-144` | confirmed（已实测） | 1 |
| V-02 | Medium | CORS 配置允许任意 Origin 携带凭据跨源读取并调用无鉴权 API | `config/ResourcesConfig.java:22-40` | confirmed（已实测） | 2 |
| V-03 | High | 默认配置将全部无鉴权接口暴露至 `192.168.100.0/24` 同网段 | `config/FaceLanConfig.java:28-70`、`config/application.properties:2` | confirmed（代码/配置级，未向该 IP 发包） | 3 |
| V-04 | High | 云端 MySQL 管理员账号使用示例默认弱口令且凭据明文存放 | `config/env.ps1`、`config/env.ps1.example`、`127.0.0.1:3306` | confirmed（JDBC 实测登录） | 4 |

---

## 3. 漏洞详情

### V-01（High）管理 API 完全未鉴权：未授权读取员工/考勤数据并修改识别与上报状态

**位置**

- `src/main/java/cn/weishi/attendance/controller/ApiController.java:102-440`：`/api/status`、`/api/employees`、`/api/employees/page`、`/api/gallery/refresh`、`/api/recognition/{enabled}`、`/api/events`、`/api/events/{id}/retry`、`DELETE /api/employees/{id}`、`PATCH /api/employees/enable`、`PATCH /api/employees/number`、`POST /api/enroll/camera`、`POST /api/enroll/photo`、`POST /api/face/check` 全部无鉴权注解/拦截器。
- `src/main/java/cn/weishi/attendance/controller/FaceViewController.java:41`：`GET /api/face/live` 无鉴权。
- `README.md:143-144`：作者自述“已移除 Spring Security。所有页面和 API 均可直接访问，POST/DELETE 等写接口不需要登录、Authorization、Cookie 或 CSRF Token”。
- `config/ResourcesConfig.java` 也不存在任何认证过滤器；`FaceLanConfig` 只按来源网段放行，不做身份校验。

**成因**

应用层没有认证/授权与 CSRF 防护，仅以“默认只监听 127.0.0.1”作为隔离手段；在默认 `app.face-lan-address` 配置下同一 `/24` 网段任意主机均可直接调用全部接口。项目 README 明确将其作为设计行为。

**复现（重建后的 JAR，`127.0.0.1:18080`，种子数据见第 4 节）**

1）未授权读取员工列表（无 Cookie、无 Token、无 Authorization）：

```http
GET /api/employees HTTP/1.1
Host: 127.0.0.1:18080
Accept: */*
```

响应（`runs/http/01_employees_no_auth.txt`）：

```http
HTTP/1.1 200 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Fri, 25 Dec 2026 03:03:41 GMT

[{"employeeId":"E10001","name":"张三","active":true,"templates":0},{"employeeId":"E10002","name":"李四","active":true,"templates":0},{"employeeId":"E10003","name":"王五","active":false,"templates":0}]
```

2）未授权读取考勤事件（含姓名、工号、相似度、`lastError`）：

```http
GET /api/events HTTP/1.1
Host: 127.0.0.1:18080
Accept: */*
```

响应摘要（完整见 `runs/http/02_events_no_auth.txt`）：`200`，3 条记录，字段含 `employeeId`、`employeeName`、`occurredAt`、`punchType`、`similarity`、`cloudStatus`、`remoteStatus`、`lastError`。

3）未授权关闭实时识别：

```http
POST /api/recognition/false HTTP/1.1
Host: 127.0.0.1:18080
Content-Length: 0
```

响应（`runs/http/09_recognition_false_no_auth.txt`）：

```http
HTTP/1.1 200 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Fri, 25 Dec 2026 03:03:41 GMT

{"enabled":false,"message":"人脸缓存尚未同步或已过期，请连接云端","recognition":{"faceCount":0,"message":null,"employeeId":null,"employeeName":null,"similarity":0.0,"runnerUp":0.0,"box":null,"accepted":false,"blur":0.0,"brightness":0.0},"confirmed":false,"attendanceActive":false,"enrollmentActive":false,"lastEvent":null,"inferenceMs":0.0,"frameAt":0,"recognitionOnly":true}
```

4）未授权重试第三方上报并修改持久化事件状态：

```http
POST /api/events/22222222-2222-4222-8222-222222222222/retry HTTP/1.1
Host: 127.0.0.1:18080
Content-Length: 0
```

响应（`runs/http/32_retry_failed_event_no_auth.txt`）：

```http
HTTP/1.1 200 
Content-Type: application/json
Transfer-Encoding: chunked
Date: Fri, 25 Dec 2026 03:03:42 GMT

{"updated":1}
```

调用前（`runs/http/31_events_before_retry.txt`）该事件：

```json
{"eventId":"22222222-2222-4222-8222-222222222222","employeeId":"E10002","employeeName":"李四","remoteStatus":"FAILED","retryCount":3,"lastError":"HTTP 500 第三方业务未确认"}
```

调用后（`runs/http/33_events_after_retry.txt`）同一事件：

```json
{"eventId":"22222222-2222-4222-8222-222222222222","employeeId":"E10002","employeeName":"李四","remoteStatus":"PENDING","retryCount":0,"lastError":null}
```

5）其他未授权写接口实测：`POST /api/camera/stop` → `200`，返回 `running:false`（`runs/http/11_camera_stop_no_auth.txt`）。云端数据库未配置时，`DELETE /api/employees/E10002`、`PATCH /api/employees/enable`、`PATCH /api/employees/number` 均无鉴权进入业务层后返回 `503 云端数据库尚未配置`（`runs/http/07`、`28`、`29`）；生产环境启用云库时按代码路径可完成停用员工/删除模板、改号、重新启用（`Gallery.java:110-196`、`CloudStore.java:187-247`）。`POST /api/enroll/photo` 与 `/api/enroll/camera` 同样无鉴权（`runs/http/24`、`27`），生产有摄像头/云库时可登记人脸模板。

**影响**

- 任意可达客户端可读取员工工号/姓名、考勤时间、相似度及第三方上报错误等个人信息与业务数据。
- 任意可达客户端可暂停/恢复识别、停止摄像头、重试上报、修改本地持久化事件状态。
- 云库启用时可停用员工、删除/新增人脸模板、修改员工编号，进而造成考勤数据污染、代打卡/漏打卡等业务风险。
- 与 V-02 组合时，任意网页即可在终端用户浏览器中跨源读取并触发上述操作。

**修复建议**

1. 恢复统一鉴权（Spring Security 或网关认证）：管理页与写接口要求登录，接口按角色授权；`/api/face/live`、`/api/events`、`/api/employees` 等数据接口同样纳入认证。
2. 默认只监听 `127.0.0.1`，局域网访问必须经认证的 TLS 反向代理；不要依赖来源网段作为授权。
3. 启用 CSRF 防护（会话认证场景）；对状态变更接口增加显式确认与审计日志。
4. 不要把 `config/application.properties` 的局域网开放项作为默认发行配置。

---

### V-02（Medium）CORS 配置允许任意 Origin 携带凭据跨源读取并调用无鉴权 API

**位置**

- `src/main/java/cn/weishi/attendance/config/ResourcesConfig.java:22-40`

```java
CorsConfiguration config = new CorsConfiguration();
config.setAllowCredentials(true);
config.addAllowedOriginPattern("*");
config.addAllowedHeader("*");
config.addAllowedMethod("*");
```

**成因**

CORS 允许任意来源（通配 Origin 模式）且允许携带凭据，同时服务没有认证。任何网页（`Origin: http://evil.example`）都可直接跨源读取 `http://127.0.0.1:8080/...`（或局域网地址）上的接口响应，并可对写接口发起预检后调用。由于该 API 不需要 Cookie，即使不依赖凭据也能读取。

**复现（重建后的 JAR，`127.0.0.1:18080`）**

1）跨源读取员工列表：

```http
GET /api/employees HTTP/1.1
Host: 127.0.0.1:18080
Origin: http://evil.example
Accept: */*
```

响应（`runs/http/05_cors_get_evil_origin.txt`）：

```http
HTTP/1.1 200 
Vary: Origin
Vary: Access-Control-Request-Method
Vary: Access-Control-Request-Headers
Access-Control-Allow-Origin: http://evil.example
Access-Control-Allow-Credentials: true
Content-Type: application/json
Transfer-Encoding: chunked
Date: Fri, 25 Dec 2026 03:03:41 GMT

[{"employeeId":"E10001","name":"张三","active":true,"templates":0},{"employeeId":"E10002","name":"李四","active":true,"templates":0},{"employeeId":"E10003","name":"王五","active":false,"templates":0}]
```

2）跨源预检，允许 `DELETE`：

```http
OPTIONS /api/employees/E10001 HTTP/1.1
Host: 127.0.0.1:18080
Origin: http://evil.example
Access-Control-Request-Method: DELETE
Access-Control-Request-Headers: content-type
Accept: */*
```

响应（`runs/http/06_cors_preflight_delete.txt`）：

```http
HTTP/1.1 200 
Vary: Origin
Vary: Access-Control-Request-Method
Vary: Access-Control-Request-Headers
Access-Control-Allow-Origin: http://evil.example
Access-Control-Allow-Methods: DELETE
Access-Control-Allow-Headers: content-type
Access-Control-Allow-Credentials: true
Access-Control-Max-Age: 1800
Content-Length: 0
Date: Fri, 25 Dec 2026 03:03:41 GMT
```

> 说明：根目录旧 JAR 不包含该 `ResourcesConfig` 修改；对旧 JAR 的相同请求预检返回 `403 Invalid CORS request`、GET 无 `Access-Control-Allow-Origin`。本漏洞针对当前源码构建物。

**影响**

任意恶意外部/内网网页在用户浏览器中访问本机或局域网终端时，可跨源读取员工/考勤数据，并可触发无鉴权写接口（关闭识别、重试管摄像头等），造成数据泄露与拒绝服务。若部署在 `192.168.100.202:8080`，恶意网页只需能访问该局域网地址即可利用。

**修复建议**

- 禁止通配来源 + 凭据组合：将 `allowedOriginPatterns` 限制为明确的可信管理端来源（或同源部署，不启用跨域）；确需跨域时不要 `allowCredentials(true)`。
- 与 V-01 的认证改造一起实施；对写接口增加 CSRF/Origin/Referer 校验。
- 修复后重新验证：任意 `Origin` 不再反射 ACAO，预检仅放行白名单来源。

---

### V-03（High）默认配置将全部无鉴权接口暴露至 `192.168.100.0/24` 同网段

**位置**

- `config/application.properties:2`：

```properties
app.face-lan-address=192.168.100.202
```

- `src/main/java/cn/weishi/attendance/config/FaceLanConfig.java:28-33`：要求配置为私有地址并构造 `/24` 子网；`:36-54`：在默认入口为回环地址且本机存在该网卡时，额外新增 Tomcat Connector，监听配置地址与同一端口；`:57-70`：对同 `/24` 的客户端直接放行全部请求，仅按 `getRemoteAddr()` 判断，不校验身份。
- `README.md:35-39`：明确说明 `192.168.100.0/24` 同网段电脑可访问管理页、实时页及全部接口，无需登录。
- `config/env.ps1`：实际配置 `SERVER_ADDRESS=127.0.0.1`、`SERVER_PORT=8080`。

**验证方式（仅静态，按范围未访问该 IP）**

- 本机 .NET 网卡枚举确认 `192.168.100.202` 已分配到 WLAN 且处于 Up 状态，因此按默认配置启动时 `FaceLanConfig.customize()` 会满足条件并新增 `192.168.100.202:8080` 监听。
- 为避免触碰该地址，本次动态验证以 `--app.face-lan-address=10.255.255.254` 覆盖该配置（该地址不在本机网卡上，`FaceLanConfig` 记录“本机未分配…仅启用本机入口”），实际监听仅 `127.0.0.1:18080`（`netstat` 确认）。
- 未向 `192.168.100.202` 发起任何请求，因此该漏洞为代码/配置级确认，不包含运行时证据。

**影响**

同网段任意主机无需凭据即可：读取员工与考勤数据、停用/改号/重新启用员工、登记人脸模板、开关识别、关闭摄像头、重试上报。与 V-01 叠加后，攻击面从本机扩大到整个 `192.168.100.0/24`。此外，`FaceLanConfig` 只校验来源地址属于 `/24`，不区分设备、不做认证，办公网内任意终端（含被入侵终端）均可操作。

**修复建议**

1. 默认发行配置注释或删除 `app.face-lan-address`，仅保留 `127.0.0.1` 入口。
2. 若必须局域网访问，改为经认证的 HTTPS 反向代理，并使用防火墙限制来源 IP；不要在应用层直接开放无鉴权 Connector。
3. 将“局域网开放全部接口”从默认配置改为显式 opt-in，启动日志明确告警。
4. 与应用认证修复（V-01）同步实施后，再验证同网段访问控制。

---

### V-04（High）云端 MySQL 管理员账号使用示例默认弱口令且凭据明文存放

**位置**

- `config/env.ps1`（含实际 `CLOUD_DB_URL`、`CLOUD_DB_USER`、`CLOUD_DB_PASSWORD`、`FEATURE_KEY` 等；本报告不复述值）
- `config/env.ps1.example`（示例默认弱口令模板）
- `scripts/start.ps1:5-10`：启动前点加载 `config/env.ps1` 并传给 JVM 环境变量
- `src/main/java/cn/weishi/attendance/repository/CloudStore.java:51-89`：云库连接池配置

**成因与验证**

- 实际 `config/env.ps1` 中 `CLOUD_DB_USER` 为 `root`，`CLOUD_DB_PASSWORD` 与仓库示例 `config/env.ps1.example` 的默认口令一致（弱口令；按任务要求口令值不写入本报告和数据库）。
- 使用该配置通过 JDBC 连接 `127.0.0.1:3306`（只执行元数据/计数查询，未读取姓名、未修改数据），探针 `runs/DbProbe.java` 输出：

```text
login=OK
version=8.0.30
current_user=root@localhost
database=face_attendance
table=fa_attendance_event
table=fa_employee
table=fa_face_template
count.fa_employee=11
count.fa_face_template=22
count.fa_attendance_event=143
```

- `netstat -ano` 显示 `3306` 同时监听 `0.0.0.0` 与 `[::]`（本机 MySQL 8.0.30）。本次仅经 `127.0.0.1` 登录，登录用户显示 `root@localhost`，未验证跨主机账号授权，也未访问 `192.168.100.202:3306`。
- `FEATURE_KEY` 为独立于示例的 44 字符 Base64（32 字节密钥），不属于默认密钥复用；但同样以明文存于 `config/env.ps1`。

**影响**

- 拥有本机文件读取能力或拿到 `config/env.ps1` 的攻击者可直接以 MySQL 管理员登录云端数据库，读取/篡改员工、考勤和加密人脸模板数据（当前库 11 名员工、22 个人脸模板、143 条考勤事件）。
- 若部署时沿用示例默认口令且 MySQL 允许远程账号，弱口令可被直接利用；即使仅本机可登录，也违背最小权限与凭据轮换要求。
- 终端本地保存云端库管理员凭据，任一终端失陷即导致集中人脸/考勤库失陷（与 V-01 的无鉴权接口可组合放大）。

**修复建议**

1. 立即修改云端 MySQL 口令为强随机值，并仅授予应用所需最小权限账号（禁止使用 `root` 作为应用账号）。
2. `bind-address` 限制为 `127.0.0.1` 或受控私网，并通过防火墙限制 3306 来源；确认不存在 `root@'%'` 等远程管理员账号。
3. 凭据改由操作系统凭据管理器/密钥服务注入，避免长期明文保存于 `config/env.ps1`；不要随安装包分发实际凭据；定期轮换。
4. 同步审计 `config/env.ps1` 的历史副本、备份与安装包，确认未泄露到仓库或外部。

---

## 4. 测试环境说明与可复现性

### 4.1 构建物与启动方式

- **根目录 `face-attendance.jar` 原样保留**（134,750,912 字节，SHA-256 `9630DDC7…DC8A30`，构建时间 2026-12-22 10:50:11）。该 JAR 落后于当前源码。
- 用 `mvn -o -B -DskipTests package` 从当前源码重新构建到 `target/face-attendance.jar`（134,751,286 字节，SHA-256 `36894FA877E892B367EC92027DBEF46C6DC7B9B0C94B16121617BEF652796F8F`），动态验证均针对该重建 JAR。
- 启动：`D:\jdk1.8\jdk\bin\java.exe -Xms256m -Xmx1024m -jar target\face-attendance.jar --app.face-lan-address=10.255.255.254`，工作目录为项目根。
- 环境变量：从 `config/env.ps1` 读取并注入（`FEATURE_KEY`、`LOCAL_DB_PASSWORD` 等实际值未打印、未写入本报告/数据库），随后覆盖：
  - `SERVER_ADDRESS=127.0.0.1`
  - `SERVER_PORT=18080`
  - `CLOUD_ENABLED=false`
  - `CAMERA_ENABLED=false`
  - `CAMERA_AUTO_START=false`
  - `THIRD_PARTY_ENABLED=false`
  - `RECOGNITION_ONLY=true`
  - `DATA_DIR=runs\data-final`
- 测试结束已终止 Java 进程，`127.0.0.1:18080` 无监听。
- 没有修改任何业务源码。

### 4.2 测试数据说明

- 关闭云库后 `gallery` 无员工数据，无法验证数据接口；因此使用 `runs/seed.sql` 在新建的隔离 H2 数据库中灌入 3 名测试员工（E10001 张三、E10002 李四、E10003 王五）和 3 条测试考勤事件。这些为**测试夹具数据**，非真实业务数据。
- 因本机沙箱内 Java `Files.isWritable()` 对已存在的 H2 文件返回 false，H2 会以只读方式打开已有数据库；测试时利用 H2 `INIT=RUNSCRIPT FROM 'runs/seed.sql'` 在首次建库时灌入种子数据（`DATA_DIR` 中以分号和注释构造的测试目录名），仅用于让应用在只读环境下可重复测试；未改动业务代码。
- 未对真实云库执行任何写操作；云端 MySQL 只做了 `SELECT VERSION()/CURRENT_USER()/DATABASE()/SHOW TABLES/COUNT(*)`。

### 4.3 测试脚本与证据

- `runs/verify.ps1`：对 `127.0.0.1:18080` 的未鉴权/CORS/输入校验/暴露面探测脚本（curl 请求原文）。
- `runs/verify.out.txt`：探测脚本完整输出。
- `runs/http/*.txt`：34 个原始响应文件（`-i` 头部 + 响应体），关键文件：
  - `01_employees_no_auth.txt`、`02_events_no_auth.txt`、`03_status_no_auth.txt`、`04_face_live_no_auth.txt`
  - `05_cors_get_evil_origin.txt`、`06_cors_preflight_delete.txt`
  - `09_recognition_false_no_auth.txt`、`11_camera_stop_no_auth.txt`
  - `27_enroll_camera_valid_json.txt`、`28_enable_employee_valid_json.txt`、`29_rename_employee_cloud_off.txt`
  - `31_events_before_retry.txt`、`32_retry_failed_event_no_auth.txt`、`33_events_after_retry.txt`
  - `24_upload_invalid_file.txt`、`34_big_upload.txt`
- `runs/seed.sql`、`runs/Seed.java`、`runs/DbProbe.java`、`runs/Probe*.java`、`runs/h2.jar`、`runs/mysql-connector.jar`：测试夹具与探针（`Probe*.java` 为排查 H2 只读原因的临时探针）。
- `runs/app.log`、`runs/app-rebuilt.log`、`runs/app-final.log`：应用启动/运行日志（含构建版本与 Tomcat 启动信息）。

## 5. 未发现 / 已排除项（不作为漏洞上报）

| 关注点 | 结论与依据 |
|---|---|
| SQL 注入 | **未发现**。`LocalStore.java`、`CloudStore.java`、`Gallery.java` 的所有 SQL 均使用 `?` 占位符；`EmployeePage` 的 `status` 是 `active/inactive/all` 枚举，`page/size` 经 `Integer.parseInt` + 范围校验，排序字段固定。动态：`status=active' OR '1'='1` → `400`（`runs/http/14_page_bad_status.txt`），`page=abc`/`size=0` → `400`。 |
| 路径穿越 / 任意文件读写 | **未发现**。无用户可控路径参数；上传文件名不落盘；`data-dir` 仅来自配置；静态资源穿越 `%2e%2e` → `404`，双重编码 `%2f` → Tomcat `400`；`GET /config/env.ps1` → `404`（`runs/http/21-23`）。 |
| 存储型 / DOM XSS | **未发现**。`app.js` 使用 `textContent`（`:61`、`:99-100`、`:112-114`、`:142`）写员工姓名/编号/消息；`face.js:95-96` 对第三方 `message` 使用 `textContent`；`preview.js` 只绘制到 Canvas，无 `innerHTML`/`document.write` 注入服务端数据。 |
| SSRF | **未发现可远程触发路径**。`third-party.url`、`station-uuid-url` 仅来自环境配置，API 不提供修改入口；`SyncService.endpointUrl()`（`:421-435`）限制 HTTPS，HTTP 仅允许 localhost/显式开启的私网 IPv4。第三方上报本次关闭（`THIRD_PARTY_ENABLED=false`），未做出站测试。 |
| AES-GCM 特征加密 | **实现正确**。`FeatureCodec.java:43-49` 强制 32 字节密钥；`:62-94` 每次加密生成 12 字节随机 Nonce、128-bit 认证标签、以模型版本作为 AAD；`:107-135` 校验密文长度 540 并校验解密结果为有限浮点。未发现 Nonce 复用或密钥硬编码（`FEATURE_KEY` 为独立随机值）。 |
| H2 控制台 / Actuator | **未暴露**。`/h2-console/` → `404`、`/actuator` → `404`（`runs/http/19-20`）；pom 未引入 actuator，未开启 H2 console。 |
| 上传校验 | **基本生效，有错误语义问题**。`application.yml:8-11` 限制单文件 8MB/请求 9MB；`ApiController.decode()`（`:531-570`）限制 8MB、每边 ≤4096px、ImageIO 探测格式；非法文件 → `400 仅支持可解码的 JPEG/PNG 图片`；9MB 上传被拒绝（`9,437,600 > 9,437,184`），但返回通用 `500` 而非 `413`。上传文件名不参与路径，不落盘。 |
| 分页/整数边界 | **处理正确**。`ApiController.employeePage:213-257`：`page` 1..Integer.MAX_VALUE、`size` 1..100，`currentPage` 用 `Math.min` 夹到总页数；`page=2147483647&size=100` → `200`、`page=1`（`runs/http/17_page_boundary.txt`），无溢出/`OutOfBounds`。 |
| 错误处理 / 信息泄漏 | 全局 `ApiErrors`（`:34-65`）对参数/状态异常返回 400/503，对未知异常返回通用 500，未回显堆栈；失败响应不含密钥/配置值；404 只返回 `timestamp/status/error/path`。**小问题**：畸形 JSON、超限上传返回 `500`（`操作失败，请检查输入或服务配置`）而非 `400/413`，属 API 语义改进项。`/api/status` 返回模块状态与模型版本，不含密钥、特征向量或凭据。 |
| HTTP 响应头 | 实测响应无 `X-Content-Type-Options`、`X-Frame-Options`、`Content-Security-Policy`、`Referrer-Policy` 等安全头；因系统无 Cookie 会话，单独风险有限，归为加固项。CORS 问题已单独列为 V-02。 |
| 并发竞态 | 未确认可利用竞态。`Gallery`/`LocalStore.record`/`FaceEngine.analyze` 等关键入口有 `synchronized`；员工改号走同步方法+事务。未做高并发压力下的竞态验证。 |
| DoS（代码级，未动态验证） | `VideoWebConfig.java:23-47`：MJPEG 异步处理仅 4 个线程（无队列）、`defaultTimeout=0`，且 `/api/enroll/stream.mjpg` 连接期间 `enrollmentUsers>0` 会暂停实时考勤（`RecognitionService:73-97`）；无鉴权下长时间占用预览流可能耗尽视频线程并暂停考勤。本机无摄像头且 `CAMERA_ENABLED=false`，未实测。`POST /api/enroll/photo` 可让未鉴权客户端反复触发 8MB 图像解码/人脸检测（`FaceEngine.analyze` 串行），亦未做压测。建议在真实摄像头环境复测并加入鉴权/限流/连接时长限制。 |
| 依赖 Nday | 依赖版本：Spring Boot 2.6.6（Spring 5.3.18、Tomcat 9.0.60、Jackson 2.13.2）、H2 2.1.214、MySQL Connector 8.0.33（见 `pom.xml`）。本环境无 nuclei/无外网目标，未做 CVE 验证。Spring4Shell（CVE-2022-22965）适用条件（JDK9+、WAR、数据绑定 POJO）在本项目（JDK8、可执行 JAR）不满足；其余组件需后续按版本核对并复测。 |
| 发布物一致性 | 根目录 JAR 与源码不一致（见概览与第 4 节）。属发布/构建流程风险，未计入漏洞清单；发布前应重新构建并校验 SHA-256。 |

## 6. 落库清单

| 类型 | ID / 值 | 说明 |
|---|---|---|
| 资产 | `asset_id=1`（`127.0.0.1`，端口 18080/3306） | 发现时间 2026-12-25T02:59Z；`test_status=tested`，`blocked_count=0` |
| 漏洞 | `vuln_id=1`（V-01，High，confirmed） | target `http://127.0.0.1:18080/api` |
| 漏洞 | `vuln_id=2`（V-02，Medium，confirmed） | target `http://127.0.0.1:18080/api/employees` |
| 漏洞 | `vuln_id=3`（V-03，High，confirmed，代码/配置级） | target `http://192.168.100.202:8080`（未发包） |
| 漏洞 | `vuln_id=4`（V-04，High，confirmed，JDBC） | target `127.0.0.1:3306/face_attendance` |
| HTTP 证据 | `http_evidence_id=1..5` | 1: 未授权员工列表；2: 未授权事件重试；3: 未授权识别关闭；4: CORS GET；5: CORS 预检 |
| 攻击链 | `chain_id=1..6` | 1 源码审计/重建启动；2 未授权 API 读写；3 CORS；4 MySQL 登录（记分）；5 局域网暴露静态核对；6 输入校验/排除测试 |
| 得分 | **50 分** `db-credential`（管理员档，target `127.0.0.1:3306`，chain_id=4，vuln_id=4） | 等级分：`db-credential` 管理员 50 分；其余未记分 |
| 资产测试 | `asset_id=1` status=`tested`，surface 已记录 | 见 `redteam_asset_test` 返回值 |

> 按任务要求，`config/env.ps1` 中的真实密钥/口令**未**写入本报告、未写入知识库/漏洞库/凭据库；本报告与库中只保留“使用示例默认弱口令”的结论与无口令的探针输出。

## 7. 后续建议（给指挥/漏洞利用角色）

1. **优先**：修复 V-01 认证与 V-02 CORS；发布前重新构建并使用校验哈希。认证修复前不要把默认配置部署到真实局域网。
2. **立即**：轮换 V-04 的云端 MySQL 口令，禁用 `root` 作为应用账号，限制 3306 监听/访问来源，迁移 `config/env.ps1` 中的明文凭据。
3. **需现场复测**：`192.168.100.202:8080` 局域网入口（仅在授权范围允许时）、有摄像头条件下的 MJPEG 长连接/线程耗尽与登记预览暂停考勤、云端启用后的员工停用/改号/登记写路径。
4. **后续**：对前端页面与接口在浏览器环境做一次带登录态的复测；核对 Spring Boot 2.6.6/Tomcat 9.0.60 等依赖的已知 CVE 并升级。

---

## 8. live 实例只读复核（2026-12-25 补记，exploit 角色）

对用户从 IntelliJ IDEA 启动、当时正在运行的真实实例做了**只读**复核：`http://127.0.0.1:8080`（PID 32332，`target/classes`，连本机 MySQL）。实例同时按默认配置监听 `192.168.100.202:8080`（本次未向该地址发包）。全程只发 GET 与 1 次 OPTIONS 预检，未发任何写请求、未触碰视频流接口、未连 MySQL、未重启进程、未改源码/jar。

**运行态（GET /api/status）：** 摄像头已连接 running=true（1920×1080，driverFps 30）；recognition.enabled=true；gallery 已连接 employees=11、templates=22；sync.counts.TOTAL=143；thirdPartyEnabled=true；模型版本 sface-2021dec-128-v1。

| 请求（均 127.0.0.1:8080，无 Cookie/Authorization） | 状态 | 关键结果（姓名/工号已脱敏） | 对应 |
|---|---|---|---|
| `GET /api/status` | 200 | camera 已连接、recognition enabled、employees=11、templates=22、TOTAL=143 | V-01 |
| `GET /api/camera/status` | 200 | 已连接 running=true，1920×1080，driverFps=30 | V-01 |
| `GET /api/employees` | 200 | 11 条，字段 employeeId/name/active/templates；5 active；模板合计 22；姓名如「梁**」「张*」 | V-01 |
| `GET /api/employees/page?status=all&page=1&size=10` | 200 | items=10，total=11，totalPages=2 | V-01 |
| `GET /api/events` | 200 | 100 条（总量 143）；12 字段含 employeeName、employeeId、similarity(0.5033–0.8606)、lastError；全部 remoteStatus=PENDING、cloudStatus=SYNCED | V-01 |
| `GET /` | 200 | 6401B 管理页「人脸考勤终端」（同步云端模板/登记人脸/员工人脸库/编辑编号），无登录表单 | V-01 |
| `GET /api/employees` + `Origin: http://evil.example` | 200 | `Access-Control-Allow-Origin: http://evil.example`、`Access-Control-Allow-Credentials: true`，返回 11 名员工 | V-02 |
| `OPTIONS /api/employees/E10001`（Origin + ACRM DELETE + ACRH content-type） | 200 | 反射 ACAO；`Allow-Methods: DELETE`、`Allow-Headers: content-type`、`Allow-Credentials: true`、`Max-Age: 1800`。仅预检，未发 DELETE | V-02 |

**与 18080 的对比：** 漏洞行为完全一致（无鉴权 200、CORS 反射 + Allow-Credentials、预检放行 DELETE/content-type；无 401/403、无差异）。差异仅在数据与运行态：18080 是重建 jar + H2 种子（3 员工/3 考勤，cloud/camera 关闭）；live 8080 连真实 MySQL（11 员工、22 模板、143 考勤）、摄像头运行中、recognition 开启、thirdPartyEnabled=true。

**副作用检查：** 无。测试前后 `GET /api/status` 的 TOTAL=143、employees=11、templates=22、camera running=true、recognition.enabled=true 完全一致；仅只读请求。live 实例当前仍保持运行状态，由用户自行管理。

**本次新增落库：**
- HTTP 证据 `id=6..13`（live 8080 只读验证）：6=/api/status、7=/api/camera/status、8=/api/employees、9=/api/employees/page、10=/api/events、11=GET /、12=CORS GET、13=CORS OPTIONS 预检；响应已脱敏。vuln 1 挂 6–11，vuln 2 挂 12–13。
- 攻击链 `id=7`（V-01 复核）、`id=8`（V-02 复核），`stage=vuln`、`stage_code=internet`，含实际 curl 命令与回显摘要。
- 资产 `asset_id=1` 新增 `8080/tcp http face-attendance 1.0.0`（active/curl/live）；`redteam_asset_test` 追加 live 复核记录（status=tested）。
- vuln 1、2 的 evidence 已追加 live 8080 复核结论与证据编号，状态保持 confirmed。

**live 复核证据文件：** `runs/http-live8080/raw/`（原始响应）与 `runs/http-live8080/redacted/`（脱敏全文）：`01_api_status.txt`、`02_camera_status.txt`、`03_employees.txt`、`04_employees_page.txt`、`05_events.txt`、`06_root.txt`、`06_cors_get_employees.txt`、`07_cors_preflight_delete.txt`。

> 说明：按用户选择「不改代码，只要审计报告 + live 验证结果」，本次未对源码、配置或数据库做任何修改。
