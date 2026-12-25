# 第三方考勤反馈协议 1.0

第三方按本协议提供接收接口，考勤终端主动发送 HTTP POST。发送结构由 `model/AttendanceFeedback.java` 定义，HTTP 调用位于 `service/SyncService.java` 的 `send()`。

## 模式与上报

`RecognitionService.tick()` 对同一人进行连续帧确认。只有 `/face.html` 的实时视频连接生效时，识别结果才会触发新打卡或上报。`/index.html` 的登记预览和摄像头登记优先，期间暂停实时考勤。`RECOGNITION_ONLY` 控制是否保存打卡记录，`THIRD_PARTY_ENABLED` 控制是否发送 HTTP 请求。

| RECOGNITION_ONLY | THIRD_PARTY_ENABLED | 确认身份后的行为 |
|---|---|---|
| true | true | 连续帧确认后，`enqueueRecognition()` 立即唤醒独立发送线程。实时页在同一次确认后显示员工身份 |
| true | false | 仅展示识别结果 |
| false | true | 写入本地打卡表，并分别向已配置的云库和第三方同步。`remoteTick()` 每轮结束后间隔 5 秒读取待发打卡 |
| false | false | 写入本地打卡表，可同步到云库，第三方待发记录保留在本地 |

仅识别模式下，同一员工连续在镜头内只生成一个事件。检测到空画面后，同一员工再次入镜并通过连续帧确认，会立即生成并发送新事件。画面仍有人但身份暂未确认时会暂停发送。临时故障会进入退避，只有到期后仍有新帧确认本人，才会用同一事件 ID 重试。空画面、确认换人、暂停识别或关闭视频会结束本次识别。已经发出的请求可能在员工离开后到达或返回应答。进程退出会清空实时上报状态。

## 接口

通用协议建议使用 `POST /api/attendance/feedback`。实际完整地址通过 `THIRD_PARTY_URL` 配置。默认允许远程 HTTPS 和本机回环 HTTP。设备所在内网的私网 IPv4 地址可通过 `THIRD_PARTY_ALLOW_LAN_HTTP=true` 使用 HTTP。

请求头：

```http
Content-Type: application/json
Idempotency-Key: 22a37098-6163-4090-b627-a9bb5d441da4
```

无需登录、Cookie 或 CSRF Token。`THIRD_PARTY_TOKEN` 留空时不发送鉴权头；双方需要静态 Token 时可配置该项，终端会发送 `Authorization: Bearer <token>`。

## 请求体

```json
{
  "schemaVersion": "1.0",
  "eventId": "22a37098-6163-4090-b627-a9bb5d441da4",
  "employeeId": "E10001",
  "employeeName": "张三",
  "deviceId": "terminal-001",
  "occurredAt": "2026-10-29T01:00:00Z",
  "punchType": "PUNCH",
  "attendanceResult": "SUCCESS",
  "recognitionMethod": "FACE",
  "similarity": 0.83
}
```

| 字段 | 类型 | 含义 |
|---|---|---|
| schemaVersion | string | 当前固定为 `1.0` |
| eventId | string | 首次确认生成的事件唯一 ID，重试时保持不变，等于请求头的 Idempotency-Key |
| employeeId | string | 员工工号；登记时应与第三方员工 ID 对齐 |
| employeeName | string | 打卡时保存的员工姓名 |
| deviceId | string | 产生打卡事件的设备 ID |
| occurredAt | string | 原始打卡时间，ISO 8601 UTC；补传时保持原始时间，不使用接收时间替代 |
| punchType | string | 默认 `PUNCH`，表示原始打卡；由终端 PUNCH_TYPE 配置 |
| attendanceResult | string | 固定 `SUCCESS`，表示终端已确认身份 |
| recognitionMethod | string | 当前固定 `FACE` |
| similarity | number | 打卡时的人脸匹配余弦相似度，不是正确概率 |

只反馈已确认的匹配结果。陌生人、无人脸和质量不合格的画面不会生成反馈。默认连续 3 帧确认。仅识别模式每次入镜上报一次。打卡模式下同一员工默认 60 秒内去重。

`SUCCESS` 不表示迟到、早退或旷工，也不表示第三方已经接收。第三方根据员工班次和原始打卡时间计算考勤业务结果。员工其他属性（部门、手机号等）当前未在系统中存储，可由第三方通过 employeeId 查询。请求不包含照片、人脸特征或视频。

## 接收与应答

第三方完成数据库事务提交后返回 HTTP 200 和：

```json
{"success": true, "message": "已接收"}
```

第三方可使用请求头 `Idempotency-Key` 建唯一约束并实现幂等保存。完整报文也提供相同的 `eventId`，精简报文只在请求头中携带该值。第一次接收持久化后返回成功。收到相同事件时不重复入账，仍返回成功。否则网络超时后的补传可能造成重复打卡。相同 ID 携带不同内容应作为冲突核查。

临时存储故障返回 HTTP 503 和 `{"success":false,"message":"暂时无法保存"}`，可重试。无效参数返回 HTTP 400，进入待核查状态。默认必须同时满足 HTTP 2xx 和响应 JSON 的 `success=true` 才标记为已同步；空响应、204、非法 JSON 或 `success=false` 均不会标记成功。

终端连接超时 4 秒、读取超时 6 秒；网络错误、5xx、408 和 429 按退避规则重试，其他 4xx 直接待核查。默认最多 12 次，保持同一 eventId、员工信息和打卡时间。接收端示例见 [AttendanceFeedbackController.java](../examples/third-party/AttendanceFeedbackController.java)，第三方需实现其中的 `ReceiptStore`，以事务和唯一索引完成幂等持久化后再部署。该示例不注册到本地考勤应用。

## 终端配置

当前 Windows 终端使用 `POST http://192.168.100.202:8888/api/face/saveFace`。`THIRD_PARTY_COMPACT_PAYLOAD=true` 时，发送员工编号、考勤结果、租户名称和已配置的工位编号。`Idempotency-Key` 为每条记录的固定事件 ID。

```json
{"employeeId":"E10001","attendanceResult":"SUCCESS","tenantName":"宁波惟实智能有限公司","stationUuId":"178BFBFF00A50F00"}
```

终端收到 HTTP 2xx 应答后，在业务校验前以 INFO 级别打印事件 ID、状态码和响应正文。在 IDEA 控制台或启动窗口搜索“第三方考勤响应”即可查看。响应中的换行会转义，空响应显示“（空）”。响应正文会进入日志，分享日志前请检查并遮盖敏感信息。

```text
第三方考勤响应 eventId=event-001 HTTP 200 响应体={"code":200,"message":"已接收","data":{"id":42}}
```

接收端可用 `@RequestBody String` 接收此次 `application/json` 请求。终端接受 HTTP 2xx 和 `{"success":true}`。若响应省略 `success`，默认接受 `{"code":200}`，可用 `THIRD_PARTY_SUCCESS_CODE` 配置成功码。显式的 `success:false` 和 `code:500` 会按失败处理。其他响应格式可配置 `THIRD_PARTY_SUCCESS_FIELD` 和 `THIRD_PARTY_SUCCESS_VALUE`。

### 实时页的第三方应答

`GET /api/face/live` 在当前员工确认且有对应上报事件时返回 `recognition.thirdPartyResult`。页面只显示当前事件的提示，不会把历史补传或上一次入镜的响应显示给下一位员工。

| 第三方应答 | state | 页面主提示 |
|---|---|---|
| 等待应答 | pending | 等待第三方确认 |
| HTTP 2xx 且业务确认成功，如 `{"code":200,"message":"已成功识别员工：测试员工","data":null}` | success | 已成功识别员工：测试员工 |
| 业务确认成功，`message` 缺失或为空 | success | 匹配成功 |
| `{"code":500,"message":"工位不存在","data":null}` | error | 工位不存在 |
| `code=500` 且消息为空 | error | 匹配失败 |

页面以纯文本显示 `message`。第三方返回的异常详情也会出现在局域网实时页，建议接收端将内部异常写入自身日志，并在 `message` 中提供面向员工的提示。失败事件沿用原有重试策略。

`STATION_UUID_URL` 当前配置为 `http://192.168.100.205:5001/api/device/uuid`。仅识别模式在后台预取工位编号，每次查询结束后间隔 30 秒刷新。首次发送若遇到预取进行中，会等该次查询完成。打卡模式按批查询工位。两种模式都从 HTTP 2xx 且 `code` 为 `200` 的应答中读取非空 `uuid`。接口不可用时使用本机固定的 16 位大写十六进制备用编号，首次生成后保存在本地数据库。获取工位号成功后，新事件使用接口返回值。重试沿用事件首次发送时绑定的工位号。`STATION_UUID_URL` 留空时，沿用原有报文格式。

`THIRD_PARTY_SINCE` 可设为 ISO 8601 时间。终端只上报该时间及之后打卡的记录，避免将旧记录发给新接收端。当前本机配置已指定起点。留空时，仍按原逻辑处理所有待传记录。

用 `start.cmd` 启动会载入 `config/env.ps1`。从 IDEA 启动时需在运行配置中设置同样的环境变量。仅识别并上报时，通过 `GET /api/status` 检查 `recognition.recognitionOnly` 和 `sync.thirdPartyEnabled` 均为 `true`。`sync.recognitionPending` 是内存待发数，`sync.thirdParty` 显示上报状态。

`/face.html` 通过 `/api/face/live` 读取状态，通过 `/api/face/stream.mjpg` 建立实时识别视频连接。断开视频连接后暂停生成新的考勤事件。打卡模式下已落盘的记录仍按补传规则处理。看到“第三方已确认接收”表示终端已经收到成功应答。

### 通用协议配置

使用 start.cmd 启动时，在 `config/env.ps1` 设置：

```powershell
$env:RECOGNITION_ONLY = 'true'
$env:THIRD_PARTY_ENABLED = 'true'
$env:THIRD_PARTY_URL = 'https://你的平台域名/api/attendance/feedback'
$env:THIRD_PARTY_TOKEN = ''
$env:THIRD_PARTY_ALLOW_LAN_HTTP = 'false'
$env:THIRD_PARTY_COMPACT_PAYLOAD = 'false'
$env:THIRD_PARTY_SINCE = ''
$env:THIRD_PARTY_SUCCESS_FIELD = 'success'
$env:THIRD_PARTY_SUCCESS_VALUE = 'true'
```

修改运行配置后重启应用。需保存打卡记录时将 `RECOGNITION_ONLY` 设为 `false`。通用协议可使用默认字段名。

打卡模式下，终端会处理指定时间范围内的待传记录。通过 `GET /api/events` 查看记录的 `remoteStatus`。`PENDING` 表示待发送或重试，`SYNCED` 表示已确认，`FAILED` 表示待核查。通过 `GET /api/status` 的 `sync` 查看队列统计。核查后可用 `POST /api/events/{eventId}/retry` 重试范围内的 FAILED 记录。仅识别模式的结果不会出现在该列表中。
